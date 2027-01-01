package app.renkan.reader

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.StagedFile
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.PageSink
import app.renkan.library.storage.PageReference
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Limits on what reading may hold at once across the whole process, whichever sessions hold it.
 *
 * [decoders] counts pages open for decoding. [inputBytes] counts verified page bytes kept in
 * memory, and a page larger than [pageInMemoryBytes] or one that does not fit in [inputBytes] is
 * kept in a private file instead. [tileBytes] counts decoded pixels, including tiles being decoded,
 * tiles kept for display and any whole-image state a decoder needs. [tileBytesTarget] is the size a
 * tile aims for, so the number of rows in a tile depends on its width.
 */
data class ReaderLimits(
    val decoders: Int,
    val inputBytes: Long,
    val pageInMemoryBytes: Long,
    val tileBytes: Long,
    val tileBytesTarget: Long = 2L * 1024 * 1024,
) {
    init {
        require(decoders > 0 && inputBytes > 0 && pageInMemoryBytes > 0 && tileBytes > 0 && tileBytesTarget > 0)
        require(tileBytesTarget <= tileBytes) { "A tile must fit in the tile budget." }
    }

    companion object {
        /** For phones and tablets, whose apps get a few hundred megabytes. */
        val Android = ReaderLimits(decoders = 2, inputBytes = 48L * MiB, pageInMemoryBytes = 32L * MiB, tileBytes = 64L * MiB)

        /** For desktop computers, where a tile exists in more than one form while it is made ready to draw. */
        val Desktop = ReaderLimits(decoders = 3, inputBytes = 96L * MiB, pageInMemoryBytes = 64L * MiB, tileBytes = 128L * MiB)

        private const val MiB = 1024L * 1024
    }
}

/**
 * What every reading session in the process shares: the budgets of [limits], a private directory
 * for pages kept in files, and the threads that decode. Create one per process. Files an earlier
 * process left in [pageStaging] are deleted before the first page is kept. While a visible band of
 * any session waits for pixel room, no other session keeps bands outside its view.
 */
class ReaderResources(val limits: ReaderLimits, internal val pageStaging: ArchiveStaging) {
    private val leftovers = Mutex()
    @Volatile
    private var leftoversDeleted = false

    val decoders = ResourceBudget(limits.decoders.toLong())
    val inputBytes = ResourceBudget(limits.inputBytes)
    val tileBytes = ResourceBudget(limits.tileBytes)

    /** The sessions that hold bands, which give up those outside their views for a visible band waiting for room. */
    private val holding = CopyOnWriteArraySet<ReaderSession>()

    /** Counts changes to the bands any session's view needs, which a visible band waiting for room watches. */
    private val viewChanges = MutableStateFlow(0L)

    /**
     * Runs first in [holdsBands], with the lock of the session it is given held, before that session
     * counts as holding bands. Does nothing unless a test sets it.
     */
    @Volatile
    internal var beforeHolding: (ReaderSession) -> Unit = {}

    /**
     * Runs after each pass of [makeRoomForVisible] over the sessions holding bands. Does nothing
     * unless a test sets it.
     */
    @Volatile
    internal var swept: () -> Unit = {}

    internal fun holdsBands(session: ReaderSession) {
        beforeHolding(session)
        holding += session
    }

    internal fun closed(session: ReaderSession) {
        holding -= session
    }

    /** The bands a session's view needs changed, so bands may now lie outside its view. */
    internal fun viewChanged() {
        viewChanges.update { it + 1 }
    }

    /**
     * Until cancelled, while a visible band of [waiting] waits for room: now and whenever the bands any view needs
     * change, every other session drops the bands it holds outside its view.
     */
    internal suspend fun makeRoomForVisible(waiting: ReaderSession) {
        viewChanges.collect {
            for (session in holding) if (session !== waiting) session.dropBandsOutsideView()
            swept()
        }
    }

    /** Decoding runs here, one page decoder per thread at most. */
    internal val decoding: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(limits.decoders)

    /** Reads [page] through [pages] into private bytes, as [PageBytes] describes. */
    internal suspend fun readPage(pages: ChapterPages, page: PageReference): VerifiedPage {
        if (!leftoversDeleted) {
            // Every first reader waits, so no page file is created while the directory is cleared.
            leftovers.withLock {
                if (!leftoversDeleted) {
                    withContext(Dispatchers.IO) {
                        try {
                            pageStaging.clear()
                        } catch (_: IOException) {
                            // Files that cannot be deleted now are tried again at the next start.
                        }
                    }
                    leftoversDeleted = true
                }
            }
        }
        val sink = PageBytesSink(this)
        try {
            val image = pages.read(page, sink)
            return VerifiedPage(sink.finish(), image)
        } catch (failure: Throwable) {
            withContext(NonCancellable) { sink.discard() }
            throw failure
        }
    }
}

/** A page's bytes as checked, kept privately, and what the checks found. */
internal class VerifiedPage(val bytes: PageBytes, val image: CheckedImage)

/**
 * The verified bytes of one page, kept where no other process can change them, until [close]
 * releases them once. Decoders read from this copy, never from the chapter's file.
 */
sealed class PageBytes : Closeable {
    abstract val size: Long

    /**
     * Whether a decoder already reached the end of the image data in these bytes, so that decoding
     * parts of it need not look for missing data again.
     */
    @Volatile
    internal var decodedToTheEnd: Boolean = false

    /** Bytes held in memory against [ReaderResources.inputBytes]. */
    class InMemory internal constructor(val bytes: ByteArray, private val reservation: ResourceBudget.Reservation) : PageBytes() {
        override val size: Long get() = bytes.size.toLong()

        override fun close() {
            reservation.release()
        }
    }

    /** Bytes in a private file that closing deletes. */
    class InFile internal constructor(private val file: StagedFile, override val size: Long) : PageBytes() {
        val path get() = file.path

        override fun close() = file.close()
    }
}

/**
 * Keeps a page in memory when its recorded size fits [ReaderLimits.pageInMemoryBytes] and the
 * memory budget has room now, and otherwise in a private file, so it never waits for memory.
 * Pages of unknown size go to a file, whose size the read bounds.
 */
private class PageBytesSink(private val resources: ReaderResources) : PageSink {
    private var memory: ByteArray? = null
    private var reservation: ResourceBudget.Reservation? = null
    private var file: StagedFile? = null
    private var output: OutputStream? = null
    private var count = 0L

    override fun begin(declaredBytes: Long?) {
        if (declaredBytes != null && declaredBytes <= resources.limits.pageInMemoryBytes) {
            reservation = resources.inputBytes.tryReserve(declaredBytes)
            if (reservation != null) {
                memory = ByteArray(declaredBytes.toInt())
                return
            }
        }
        keepInFile { resources.pageStaging.newFile().also { file = it; output = Files.newOutputStream(it.path, WRITE) } }
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        memory?.let { bytes.copyInto(it, count.toInt(), offset, offset + length) }
        output?.let { keepInFile { it.write(bytes, offset, length) } }
        count += length
    }

    fun finish(): PageBytes {
        memory?.let { bytes ->
            check(count == bytes.size.toLong()) { "The page ended early." }
            return PageBytes.InMemory(bytes, reservation!!)
        }
        keepInFile { output!!.close() }
        return PageBytes.InFile(file!!, count)
    }

    fun discard() {
        reservation?.release()
        memory = null
        try {
            output?.close()
        } catch (_: IOException) {
            // The file is deleted next.
        }
        file?.close()
    }

    /** Runs [block], reporting a failure of the private file apart from failures reading the page. */
    private inline fun <T> keepInFile(block: () -> T): T =
        try {
            block()
        } catch (failure: IOException) {
            throw PageStorageException(failure)
        }
}

/** A page could not be kept in a private file, as when the device is full. */
class PageStorageException(cause: IOException) : RuntimeException("The page could not be kept.", cause)
