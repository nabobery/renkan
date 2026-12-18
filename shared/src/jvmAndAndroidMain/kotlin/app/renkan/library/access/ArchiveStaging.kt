package app.renkan.library.access

import app.renkan.library.index.ChapterContainerException
import app.renkan.library.index.ContainerProblem.TotalTooLarge
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Copies archives that cannot be read in place, such as a document provider's pipe, into private
 * files with generated names under [directory]. A copy stops at [maxBytes], and is deleted when
 * its use ends, fails or is cancelled. [clear] removes copies a process left when it ended early.
 */
class ArchiveStaging(private val directory: Path, private val maxBytes: Long) {

    fun clear() {
        if (!Files.isDirectory(directory)) return
        Files.newDirectoryStream(directory, "*$SUFFIX").use { copies -> copies.forEach(Files::deleteIfExists) }
    }

    /**
     * Copies the stream [open] returns and runs [block] with the copy. Cancelling closes the
     * stream, so a read blocked on a stalled provider ends.
     *
     * @throws ChapterContainerException with [TotalTooLarge] when the stream has more than [maxBytes].
     */
    suspend fun <T> withStagedCopy(open: () -> InputStream, block: suspend (Path) -> T): T {
        val copy = directory.resolve("${UUID.randomUUID()}$SUFFIX")
        try {
            withContext(Dispatchers.IO) { copyInto(copy, open) }
            return block(copy)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { Files.deleteIfExists(copy) }
        }
    }

    /**
     * Copies the stream [open] returns like [withStagedCopy] and returns a channel reading the
     * copy, which closing the channel deletes. When copying fails or the caller is cancelled before
     * the channel is returned, including just after it was opened, the channel is closed and the
     * copy deleted.
     */
    suspend fun stagedChannel(open: () -> InputStream): SeekableByteChannel {
        val copy = directory.resolve("${UUID.randomUUID()}$SUFFIX")
        // Kept outside the context switch, whose result cancellation would otherwise discard.
        var channel: FileChannel? = null
        try {
            withContext(Dispatchers.IO) {
                copyInto(copy, open)
                channel = FileChannel.open(copy, READ)
            }
            return StagedChannel(channel!!, copy)
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    channel?.close()
                } finally {
                    Files.deleteIfExists(copy)
                }
            }
            throw failure
        }
    }

    /**
     * Creates an empty private file with a generated name for [StagedFile.write]. Closing the
     * result deletes it. [clear] removes files a process left when it ended early.
     */
    fun newFile(): StagedFile {
        Files.createDirectories(directory)
        val file = directory.resolve("${UUID.randomUUID()}$SUFFIX")
        create(file).close()
        return StagedFile(file)
    }

    private suspend fun copyInto(copy: Path, open: () -> InputStream) = withContext(Dispatchers.IO) {
        Files.createDirectories(directory)
        val input = open()
        val closer = launch(Dispatchers.IO.limitedParallelism(1), start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                input.close()
            }
        }
        try {
            input.use { source ->
                create(copy).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        ensureActive()
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) throw ChapterContainerException(TotalTooLarge)
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (failure: Throwable) {
            ensureActive()
            throw failure
        } finally {
            closer.cancel()
        }
    }

    /** Creates [file] so that from the start no other user of a shared computer can read it, where the file system has such permissions. */
    private fun create(file: Path): OutputStream {
        val hasPermissions = Files.getFileAttributeView(directory, PosixFileAttributeView::class.java) != null
        val attributes = if (hasPermissions) arrayOf<FileAttribute<*>>(PosixFilePermissions.asFileAttribute(setOf(OWNER_READ, OWNER_WRITE))) else emptyArray()
        return Channels.newOutputStream(Files.newByteChannel(file, setOf(CREATE_NEW, WRITE), *attributes))
    }

    private companion object {
        const val SUFFIX = ".part"
        const val BUFFER_SIZE = 64 * 1024
    }
}

/** A private file that closing deletes, once however often it is closed. */
class StagedFile internal constructor(val path: Path) : Closeable {
    private val closed = AtomicBoolean()

    override fun close() {
        if (closed.compareAndSet(false, true)) Files.deleteIfExists(path)
    }
}

/** Reads a staged copy and deletes it on close, after closing the file so the deletion works on every platform. */
private class StagedChannel(private val channel: FileChannel, private val copy: Path) : SeekableByteChannel by channel {
    private val closed = AtomicBoolean()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            channel.close()
        } finally {
            Files.deleteIfExists(copy)
        }
    }
}
