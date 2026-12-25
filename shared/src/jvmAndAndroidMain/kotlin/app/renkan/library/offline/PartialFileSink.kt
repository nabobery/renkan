package app.renkan.library.offline

import app.renkan.library.index.PageSink
import app.renkan.library.storage.OfflineCopyId
import app.renkan.library.storage.PageId
import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.uuid.Uuid

/**
 * Writes one page of a copy to a private `.partial` file while it is read and checked. Finishing forces it to the
 * device, reads it back, compares it with the digest the library has for the page by then, and moves it over the page's
 * file.
 * Closing the sink deletes what was written unless it was moved into place; while [OfflineStore.keep] runs, that
 * waits for it to end. Made by [OfflineStore.sink]. Call [begin], [write] and [close] from one caller in turn.
 *
 * File errors are [OfflineStorageException]s. Writing stops with [OfflineStorageFailure.Full] before the free space
 * would fall below [headroomBytes].
 */
class PartialFileSink internal constructor(
    internal val store: OfflineStore,
    internal val copy: OfflineCopyId,
    internal val page: PageId,
    internal val ordinal: Int,
    private val folder: Path,
    private val headroomBytes: Long,
    private val files: OfflineFiles,
) : PageSink, Closeable {

    init {
        require(ordinal >= 0)
    }

    private val partial = folder.resolve("$ordinal.${Uuid.random()}$PARTIAL")
    private val target = folder.resolve(ordinal.toString())
    private var file: PartialFile? = null
    private var declared: Long? = null
    private var count = 0L
    internal var moved = false
        private set
    private var claimed = false
    private var keeping = false
    private var closed = false

    override fun begin(declaredBytes: Long?) {
        check(!closed && !claimed && file == null && count == 0L) { "The page was begun already or its sink is closed." }
        declared = declaredBytes
        requireRoom(declaredBytes ?: 0)
        file = storing { files.create(partial) }
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        val output = checkNotNull(file) { "The page was not begun or has ended." }
        if (declared == null) requireRoom(length.toLong())
        storing { output.write(bytes, offset, length) }
        count += length
    }

    /** Lets one [OfflineStore.keep] finish the page. A second one, or one after closing, fails before touching files. */
    internal fun claim() = synchronized(this) {
        check(!closed && !claimed) { "The page was kept already or its sink is closed." }
        claimed = true
        keeping = true
    }

    /** Ends the claimed keep, and finishes closing the sink when it was closed meanwhile. */
    internal fun endKeep() {
        val closedMeanwhile = synchronized(this) {
            keeping = false
            closed
        }
        if (closedMeanwhile) cleanUp()
    }

    /** Puts the page in place, once it reads back as [sha256], and returns its size. Leaves nothing behind when it throws, once the sink is closed. */
    internal fun finish(sha256: String): Long {
        val output = checkNotNull(file) { "The page was not begun or has ended." }
        check(count > 0 && (declared == null || count == declared)) { "The page ended early." }
        storing {
            output.force()
            file = null
            output.close()
        }
        val written = storing { digestOf(partial) }
        if (written != sha256) {
            throw OfflineStorageException(OfflineStorageFailure.Unavailable, "The page read back differently than it was written.")
        }
        storing { files.moveIntoPlace(partial, target) }
        moved = true
        return count
    }

    /** Deletes what was written unless it was moved into place, and lets the store write the next page. */
    override fun close() {
        val keepRunning = synchronized(this) {
            if (closed) return
            closed = true
            keeping
        }
        if (!keepRunning) cleanUp()
    }

    private fun cleanUp() {
        try {
            file?.close()
        } catch (_: IOException) {
            // The file is deleted next.
        }
        file = null
        if (!moved) {
            try {
                Files.deleteIfExists(partial)
            } catch (_: IOException) {
                // The next start deletes it.
            }
        }
        store.endWrite()
    }

    private fun requireRoom(bytes: Long) {
        val free = storing { files.usableSpace(folder) }
        if (free - headroomBytes < bytes) throw OfflineStorageException(OfflineStorageFailure.Full, "The device has no room for the page.")
    }

    /** Runs [block], reporting a file error as full when the room is gone, and as unavailable otherwise. */
    private inline fun <T> storing(block: () -> T): T =
        try {
            block()
        } catch (failure: IOException) {
            val full = try {
                files.usableSpace(folder) < headroomBytes
            } catch (_: IOException) {
                false
            }
            val kind = if (full) OfflineStorageFailure.Full else OfflineStorageFailure.Unavailable
            throw OfflineStorageException(kind, "The page could not be kept.", failure)
        }

    internal companion object {
        const val PARTIAL = ".partial"

        fun digestOf(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().toHex()
        }

        fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }
}
