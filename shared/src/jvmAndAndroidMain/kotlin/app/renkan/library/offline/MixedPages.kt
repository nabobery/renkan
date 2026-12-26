package app.renkan.library.offline

import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.ChapterScan
import app.renkan.library.index.ChapterSource
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.EntryRole
import app.renkan.library.index.PageSink
import app.renkan.library.index.SourceEntry
import app.renkan.library.index.SourceReadException
import app.renkan.library.storage.OfflinePage
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageReference
import app.renkan.reader.KeptPages
import app.renkan.source.ChapterNotListedException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The pages of a downloaded chapter. A page its copy keeps is read from its file, through the checks indexing made and
 * against the digest it was kept with. A page it lacks is looked up again, since a download may have kept it since, and
 * otherwise read from [source], which is opened when the first such page is read. Without a source, or once the source
 * no longer lists the chapter, such a page fails with [PageNotDownloadedException].
 *
 * Holds the copy's [lease] until it is closed and no read of a kept file still runs, so deleting the copy waits for the
 * reader. Pages read meanwhile still come from the files the lease keeps, and nothing is added to the copy.
 */
internal class MixedPages(
    private val store: OfflineStore,
    private val lease: OfflineLease,
    stored: StoredPages,
    private val pageCount: Int,
    private val limits: ChapterIndexLimits,
    private val source: (suspend () -> ChapterPages)?,
) : ChapterPages, KeptPages {

    /** The copy's files with its pages by ID, as last looked up. */
    private class Snapshot(val files: StoredPages) {
        val pages: Map<PageId, OfflinePage> = files.pages.associateBy { it.pageId }
    }

    @Volatile private var snapshot = Snapshot(stored)

    private val owner = Job()
    private val closed = AtomicBoolean(false)

    /** Held while the source's pages are opened, so they are opened once. */
    private val opening = Mutex()

    /** Guards [sourcePages], which [close] closes once it was opened, and [reading]. */
    private val state = Any()
    private var sourcePages: ChapterPages? = null

    /** How many reads of kept files are running. The last to end after [close] ends the lease. */
    private var reading = 0

    override fun isKept(page: PageId): Boolean = page in snapshot.pages

    override val complete: Boolean get() = snapshot.pages.size == pageCount

    override suspend fun lookAgain() {
        if (closed.get()) return
        // A copy being deleted keeps its files until the lease ends, so what was kept before is still read.
        snapshot = Snapshot(store.pages(lease) ?: return)
    }

    override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
        val caller = currentCoroutineContext().job
        owner.ensureActive()
        if (!isKept(page.id)) lookAgainQuietly()
        val current = snapshot
        val kept = current.pages[page.id] ?: return readFromSource(page, sink)
        return readKept(current.files, kept, page, sink, caller)
    }

    /**
     * Reads the file of [kept], whose stream reports a damaged file as [StoredPageException] and not as a failed check. A
     * page downloaded after the chapter opened has a digest only in its copy, so the copy's is checked, and the chapter's
     * too when it had one.
     */
    private suspend fun readKept(files: StoredPages, kept: OfflinePage, page: PageReference, sink: PageSink, caller: Job): CheckedImage {
        val digest = kept.sha256
        if (page.contentSha256 != null && page.contentSha256 != digest) throw StoredPageException(null)
        val entry = SourceEntry(page.entryName, 0, EntryRole.Page, kept.byteCount, crc = null)
        val chapterSource = object : ChapterSource {
            override val entries = listOf(entry)

            override fun open(entry: SourceEntry): InputStream {
                val input = try {
                    files.open(page.id)
                } catch (failure: IOException) {
                    throw SourceReadException(failure)
                }
                return DeviceFailures(input)
            }

            override fun close() = Unit
        }
        synchronized(state) {
            if (closed.get()) throw CancellationException("The pages were closed.")
            reading++
        }
        try {
            return withContext(Dispatchers.IO) {
                ChapterScan(limits) {
                    caller.ensureActive()
                    owner.ensureActive()
                }.readPage(entry, chapterSource, digest, sink)
            }
        } finally {
            // The read's stream is closed once its block ended, even when it was cancelled.
            val last = synchronized(state) { --reading == 0 && closed.get() }
            if (last) lease.close()
        }
    }

    private suspend fun lookAgainQuietly() {
        try {
            lookAgain()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            // The pages kept when the copy was last looked up are still read from their files.
        }
    }

    /** Reads a page the copy lacks from the source, which asks for nothing once it no longer lists the chapter. */
    private suspend fun readFromSource(page: PageReference, sink: PageSink): CheckedImage = try {
        sourcePages().read(page, sink)
    } catch (_: ChapterNotListedException) {
        throw PageNotDownloadedException()
    }

    private suspend fun sourcePages(): ChapterPages {
        val open = source ?: throw PageNotDownloadedException()
        return opening.withLock {
            synchronized(state) { sourcePages }?.let { return@withLock it }
            owner.ensureActive()
            val opened = open()
            val kept = synchronized(state) { if (closed.get()) null else opened.also { sourcePages = it } }
            if (kept == null) {
                opened.close()
                throw CancellationException("The pages were closed.")
            }
            kept
        }
    }

    /** Ends the pages. The lease ends now, or once the last read of a kept file still running closed its file. */
    override fun close() {
        val idle = synchronized(state) {
            if (!closed.compareAndSet(false, true)) return
            reading == 0
        }
        owner.cancel()
        try {
            synchronized(state) { sourcePages }?.close()
        } finally {
            if (idle) lease.close()
        }
    }

    /** Reports a failure to read a kept file as the file's, so the checks never take it for a damaged image. */
    private class DeviceFailures(private val input: InputStream) : InputStream() {
        override fun read(): Int = guarded { input.read() }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = guarded { input.read(bytes, offset, length) }

        override fun close() = input.close()

        private inline fun guarded(read: () -> Int): Int = try {
            read()
        } catch (failure: SourceReadException) {
            throw failure
        } catch (failure: IOException) {
            throw SourceReadException(failure)
        }
    }
}
