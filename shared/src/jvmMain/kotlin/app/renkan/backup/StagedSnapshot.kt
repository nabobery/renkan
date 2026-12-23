package app.renkan.backup

import app.renkan.library.storage.BackupSelection
import app.renkan.library.storage.LibraryDatabase
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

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
         * Nothing is left in [directory] when this throws, including when the caller is cancelled.
         */
        suspend fun take(directory: Path, database: LibraryDatabase, limits: CopyLimits, selection: BackupSelection): StagedSnapshot {
            val file = privateFile(directory, SNAPSHOT)
            try {
                val (counts, bytes) = Files.newOutputStream(file).buffered(BUFFER_BYTES).use { output ->
                    val encoder = RecordEncoder(limits, copyHeaderBytes(scheduled = true), output::write)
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
         * A new private file in [directory], named for this process. Files with the same [prefix] that a stopped
         * process left, or that this process no longer uses, are deleted first. Files of a running process stay.
         */
        fun privateFile(directory: Path, prefix: String): Path {
            Files.createDirectories(directory)
            Files.newDirectoryStream(directory, "$prefix*.part").use { files ->
                for (path in files) {
                    val owner = path.fileName.toString().removePrefix(prefix).substringBefore('-').toLongOrNull()
                    val running = if (owner == process) path.toAbsolutePath() in open else owner != null && ProcessHandle.of(owner).isPresent
                    if (running) continue
                    try {
                        Files.delete(path)
                    } catch (_: NoSuchFileException) {
                        // Already gone.
                    }
                }
            }
            return Files.createTempFile(directory, "$prefix$process-", ".part").also { open.add(it.toAbsolutePath()) }
        }

        /** Deletes a file from [privateFile]. */
        fun deletePrivate(file: Path) {
            try {
                Files.deleteIfExists(file)
            } finally {
                open.remove(file.toAbsolutePath())
            }
        }
    }
}
