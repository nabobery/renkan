package app.renkan.backup

import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.LibraryDatabase
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The rows of one snapshot, encoded and checked during its single read into a private file in the app's own data on
 * this device. Closing it deletes the file. A file left by a process that stopped is deleted before the next snapshot
 * or recovery in the same directory, by [privateFile].
 */
internal class StagedSnapshot private constructor(
    private val file: Path,
    override val counts: IntArray,
    override val bytes: Long,
) : CopyRecords, AutoCloseable {
    override fun send(output: (ByteArray, Int, Int) -> Unit) {
        val buffer = ByteArray(BUFFER_BYTES)
        var sent = 0L
        Files.newInputStream(file).use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                sent += n
                valid(sent <= bytes)
                output(buffer, 0, n)
            }
        }
        valid(sent == bytes)
    }

    override fun close() = deletePrivate(file)

    companion object {
        private const val BUFFER_BYTES = 1 shl 16

        /**
         * Reads the library once, in one transaction, and stages its rows for a scheduled copy within [limits].
         * When this throws, including when the caller is cancelled, its file is deleted, or left for the next
         * [privateFile] in [directory] if it can't be deleted yet.
         */
        suspend fun take(directory: Path, database: LibraryDatabase, limits: CopyLimits, selection: BackupSelection): StagedSnapshot {
            val file = privateFile(directory, SNAPSHOT)
            try {
                val (counts, bytes) = Files.newOutputStream(file).buffered(BUFFER_BYTES).use { output ->
                    val context = currentCoroutineContext()
                    val encoder = RecordEncoder(limits, copyHeaderBytes(scheduled = true), { context.ensureActive() }, output::write)
                    database.backupSnapshot(limits.snapshot, selection, encoder::add)
                    encoder.finish()
                }
                return StagedSnapshot(file, counts, bytes)
            } catch (failure: Throwable) {
                runCatching { deletePrivate(file) }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }

        const val SNAPSHOT = "snapshot-"
        const val RECOVERY = "recovery-"

        private val open: MutableSet<Path> = ConcurrentHashMap.newKeySet()
        private val process = ProcessHandle.current().pid()

        /**
         * A new private file in [directory], named for this process, after [clean] has run there.
         */
        fun privateFile(directory: Path, prefix: String): Path = synchronized(open) {
            require(prefix == SNAPSHOT || prefix == RECOVERY)
            clean(directory)
            Files.createTempFile(directory, "$prefix$process-", ".part").also { open.add(key(it)) }
        }

        /**
         * Creates [directory] and deletes the private files in it that a stopped process left, or that this process no
         * longer uses, whichever kind they are. Files of a running process stay, and so does a file that can't be
         * deleted now, such as one another program holds open. Runs before free space is checked, so that leftovers
         * never count against a new run.
         */
        fun clean(directory: Path): Unit = synchronized(open) {
            Files.createDirectories(directory)
            Files.newDirectoryStream(directory, "*.part").use { files ->
                for (path in files) {
                    val name = path.fileName.toString()
                    val kind = listOf(SNAPSHOT, RECOVERY).firstOrNull(name::startsWith) ?: continue
                    val owner = name.removePrefix(kind).substringBefore('-').toLongOrNull()
                    val running = if (owner == process) key(path) in open else owner != null && ProcessHandle.of(owner).isPresent
                    if (running) continue
                    try {
                        Files.deleteIfExists(path)
                    } catch (_: IOException) {
                        // Tried again before the next snapshot or recovery.
                    }
                }
            }
        }

        /**
         * Deletes a file from [privateFile]. A file that can't be deleted now, such as one another program holds open,
         * is left for the next [privateFile] in its directory, so that cleanup never replaces the run's own outcome.
         */
        fun deletePrivate(file: Path) {
            try {
                Files.deleteIfExists(file)
            } catch (_: IOException) {
                // Deleted by the next privateFile once this process no longer holds it.
            } finally {
                synchronized(open) { open.remove(key(file)) }
            }
        }

        private fun key(file: Path) = file.toAbsolutePath().normalize()
    }
}
