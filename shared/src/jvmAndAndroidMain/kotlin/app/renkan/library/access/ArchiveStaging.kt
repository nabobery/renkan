package app.renkan.library.access

import app.renkan.library.index.ChapterContainerException
import app.renkan.library.index.ContainerProblem.TotalTooLarge
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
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
                Files.newOutputStream(copy, CREATE_NEW, WRITE).use { output ->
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

    private companion object {
        const val SUFFIX = ".part"
        const val BUFFER_SIZE = 64 * 1024
    }
}
