package app.renkan.library.offline

import java.io.Closeable
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes

/** Why a page could not be kept. */
enum class OfflineStorageFailure {
    /** The device has no room for the page and the margin the library needs. */
    Full,

    /** The device refused the file, or gave back other bytes than were written. */
    Unavailable,
}

/**
 * A page could not be kept in the offline store. A runtime exception, like `PageStorageException`, so that
 * the image checks never report it as a damaged page.
 */
class OfflineStorageException(val failure: OfflineStorageFailure, message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/** The file operations of the offline store that can fail on a device, apart so that tests can make them fail. */
internal interface OfflineFiles {
    /** Creates the file at [path], which must not exist yet, for writing. */
    fun create(path: Path): PartialFile

    /** Moves [from] over [to] in one step. */
    fun moveIntoPlace(from: Path, to: Path)

    /** How many bytes may still be written in [directory]. */
    fun usableSpace(directory: Path): Long

    /** What [path] itself is, without following a link, or null when nothing is there. Throws when that cannot be told. */
    fun attributes(path: Path): BasicFileAttributes?

    /** Opens the file at [path] for reading, without following a link. */
    fun open(path: Path): InputStream

    companion object {
        val System: OfflineFiles = SystemOfflineFiles
    }
}

/** A file being written. */
internal interface PartialFile : Closeable {
    fun write(bytes: ByteArray, offset: Int, length: Int)

    /** Forces what was written to the device. */
    fun force()
}

private object SystemOfflineFiles : OfflineFiles {
    override fun create(path: Path): PartialFile {
        val channel = FileChannel.open(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        return object : PartialFile {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                val buffer = ByteBuffer.wrap(bytes, offset, length)
                while (buffer.hasRemaining()) channel.write(buffer)
            }

            override fun force() = channel.force(true)

            override fun close() = channel.close()
        }
    }

    override fun moveIntoPlace(from: Path, to: Path) {
        Files.move(from, to, ATOMIC_MOVE)
    }

    // Android's allocatable bytes count cache the system clears only for a StorageManager.allocateBytes call, which
    // needs a Context. Pages, SQLite and the reader's spill files are written without one, so the check counts only
    // the space they can use now (ADR 0029).
    @Suppress("UsableSpace")
    override fun usableSpace(directory: Path): Long = directory.toFile().usableSpace

    override fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    override fun open(path: Path): InputStream = Files.newInputStream(path, NOFOLLOW_LINKS)
}
