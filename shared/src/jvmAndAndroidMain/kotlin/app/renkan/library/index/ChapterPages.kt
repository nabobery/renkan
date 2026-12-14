package app.renkan.library.index

import app.renkan.library.storage.PageOrientation
import app.renkan.library.storage.PageReference
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.channels.SeekableByteChannel
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Receives the expanded bytes of one page while they are read and checked. A sink sees each byte
 * once, in order, and no byte past the size given to [begin].
 */
interface PageSink {
    /** Called once before any byte, with the entry's recorded size, or null when its source records none. */
    fun begin(declaredBytes: Long?)

    fun write(bytes: ByteArray, offset: Int, length: Int)
}

/**
 * What the checks found in a page image that was read completely. [width] and [height] are as the
 * file stores them, and [orientation] turns the image for display. [byteCount] counts its bytes,
 * and [wholeImageBytes] is as in [PageImageCheck.wholeImageBytes].
 */
data class CheckedImage(
    val format: ImageFormat,
    val width: Int,
    val height: Int,
    val byteCount: Long,
    val wholeImageBytes: Long,
    val orientation: PageOrientation = PageOrientation.Normal,
)

/**
 * The pages of one chapter, read again one at a time while a reader shows them. Closing releases
 * what it holds and ends reads in progress.
 */
interface ChapterPages : Closeable {
    /**
     * Streams [page] into [sink] after checking that the chapter still has it: an archive entry at
     * its source position under its name, or a folder file of its name. The bytes must have the
     * page's digest and pass the checks indexing made. Cancelling the caller stops the read.
     *
     * @throws ChapterChangedException when the page is gone or its bytes changed, or the library
     *   holds no digest or position to check it against.
     * @throws PageReadException when the page fails a check.
     * @throws ChapterContainerException when the archive or folder can no longer be used.
     * @throws IOException when the device fails to read it.
     */
    suspend fun read(page: PageReference, sink: PageSink): CheckedImage
}

/** The digest a page must have. Pages indexed before the library kept digests cannot be checked. */
private fun PageReference.requiredDigest(): String =
    contentSha256 ?: throw ChapterChangedException("$entryName has no digest to check it against.")

/** Checks for cancellation of the read's caller and of the pages object itself. */
private suspend fun checkpoints(owner: Job): () -> Unit {
    val caller = currentCoroutineContext().job
    return {
        caller.ensureActive()
        owner.ensureActive()
    }
}

/**
 * An archive kept open across reads. The first read opens it through [openArchive] and checks its
 * directory as indexing does. Reads take turns. Cancelling a read while it reads the archive closes
 * the archive so the read ends, and the next read opens it again; a read cancelled while it waits
 * for its turn leaves the archive alone. Closing closes the archive, so a read in progress fails.
 */
internal class ArchivePages(
    private val limits: ChapterIndexLimits,
    private val openArchive: suspend () -> SeekableByteChannel,
) : ChapterPages {

    private val owner = Job()
    private val reads = CancellableReads(owner)
    private val turn = Mutex()

    @Volatile
    private var source: ZipChapterSource? = null

    override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
        val digest = page.requiredDigest()
        val ordinal = page.sourceOrdinal ?: throw ChapterChangedException("${page.entryName} has no position to check it against.")
        return turn.withLock {
            owner.ensureActive()
            val archive = source ?: openSource().also { source = it }
            val entry = archive.entries.getOrNull(ordinal)?.takeIf { it.name == page.entryName && it.role == EntryRole.Page }
                ?: throw ChapterChangedException("The archive no longer has ${page.entryName} at position $ordinal.")
            val interrupted = AtomicBoolean()
            try {
                closingOnCancellation(archive, interrupted) { checkpoint -> ChapterScan(limits, checkpoint).readPage(entry, archive, digest, sink) }
            } finally {
                // Settled before the next read takes its turn, since the closer has finished by now.
                if (interrupted.get()) source = null
            }
        }
    }

    private suspend fun openSource(): ZipChapterSource {
        // Kept outside the context switch, so a channel opened just as the caller is cancelled is still closed.
        var channel: SeekableByteChannel? = null
        try {
            withContext(Dispatchers.IO) { channel = reads.guard(openArchive()) }
            val opened = channel!!
            return closingOnCancellation(opened, AtomicBoolean()) { ZipChapterSource.open(opened, limits) }
        } catch (failure: Throwable) {
            channel?.closeQuietly()
            throw failure
        }
    }

    /**
     * Runs the blocking [read] on [Dispatchers.IO] with a checkpoint for cancellation of the caller
     * and of these pages. When the caller is cancelled before [read] returns, [resource] is closed
     * from another thread so that [read] ends, and [interrupted] is set before this returns. A
     * failure after cancellation is reported as the cancellation.
     */
    private suspend fun <T> closingOnCancellation(resource: Closeable, interrupted: AtomicBoolean, read: (checkpoint: () -> Unit) -> T): T =
        withContext(Dispatchers.IO) {
            val finished = AtomicBoolean()
            val closer = launch(Dispatchers.IO.limitedParallelism(1), start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (finished.compareAndSet(false, true)) {
                        interrupted.set(true)
                        resource.closeQuietly()
                    }
                }
            }
            val caller = coroutineContext.job
            try {
                read {
                    caller.ensureActive()
                    owner.ensureActive()
                }
            } catch (failure: Throwable) {
                ensureActive()
                if (failure !is IOException) throw failure
                owner.ensureActive()
                throw failure.sourceFailure() ?: failure
            } finally {
                finished.set(true)
                closer.cancel()
            }
        }

    override fun close() {
        owner.cancel()
        reads.cancel()
        source?.closeQuietly()
    }
}

private fun Closeable.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
        // A read blocked on it ends either way.
    }
}

/** Page files of a folder with a path, each looked up and opened again for every read. */
internal class FolderPages(private val limits: ChapterIndexLimits, private val folder: Path) : ChapterPages {

    private val owner = Job()

    override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
        val digest = page.requiredDigest()
        require(EntryNames.isFileName(page.entryName)) { "${page.entryName} is not a file name." }
        val stop = checkpoints(owner)
        return withCancellableReads { reads ->
            stop()
            val source = FolderChapterSource.page(folder, page.entryName, reads)
                ?: throw ChapterChangedException("The folder no longer has the page ${page.entryName}.")
            source.use { ChapterScan(limits) { reads.checkpoint(); stop() }.readPage(source.entries.single(), source, digest, sink) }
        }
    }

    override fun close() {
        owner.cancel()
    }
}

/**
 * Page files of a folder a document provider lists. The first read lists the folder once, and
 * each read opens its file by the handle that listing gave, so later reads need no new listing.
 */
internal class DocumentFolderPages(private val limits: ChapterIndexLimits, private val folder: ChapterFolder) : ChapterPages {

    private val owner = Job()
    private val listing = Mutex()
    private var files: Map<String, FolderFile>? = null

    override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
        val digest = page.requiredDigest()
        val stop = checkpoints(owner)
        val byName = listing.withLock {
            files ?: withCancellableReads { reads ->
                stop()
                val listed = DocumentFolderSource.list(folder, limits, reads)
                listed.pageFiles().also { files = it }
            }
        }
        val file = byName[page.entryName] ?: throw ChapterChangedException("The folder no longer has the page ${page.entryName}.")
        return withCancellableReads { reads ->
            stop()
            val entry = SourceEntry(file.name, 0, EntryRole.Page, file.byteCount?.takeIf { it >= 0 }, crc = null)
            val source = object : ChapterSource {
                override val entries = listOf(entry)

                override fun open(entry: SourceEntry): InputStream {
                    val input = try {
                        folder.open(file, reads)
                    } catch (failure: IOException) {
                        throw SourceReadException(failure)
                    }
                    return reads.guard(input)
                }

                override fun close() = Unit
            }
            ChapterScan(limits) { reads.checkpoint(); stop() }.readPage(entry, source, digest, sink)
        }
    }

    override fun close() {
        owner.cancel()
    }
}

/** Keeps a page's bytes in an array of its recorded size, or one that grows when it has none. */
internal class ByteArraySink : PageSink {
    private var exact: ByteArray? = null
    private var growing: ByteArrayOutputStream? = null
    private var count = 0

    override fun begin(declaredBytes: Long?) {
        if (declaredBytes != null) exact = ByteArray(declaredBytes.toInt()) else growing = ByteArrayOutputStream()
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        exact?.let { bytes.copyInto(it, count, offset, offset + length) }
        growing?.write(bytes, offset, length)
        count += length
    }

    fun bytes(): ByteArray = exact ?: growing?.toByteArray() ?: ByteArray(0)
}
