package app.renkan.backup

import app.renkan.library.access.syncDirectoryIfSupported
import app.renkan.library.storage.BackupRow
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException

private const val BUFFER_BYTES = 1 shl 16

internal class FailedPublication(val identity: String, val failure: Exception) : IOException(failure)
internal enum class CleanupResult { Complete, Replaced, Retry }
internal class NonRegularCopy : IOException("Not a regular file")
internal class CheckedCopy(val path: Path, val header: CopyHeader, val digest: String, val identity: String?)
internal class CopyScan(val scheduled: Map<Uuid, List<CheckedCopy>>, val manual: List<CheckedCopy>, val problems: Map<Path, CopyProblem>)

internal open class DesktopDestination(val folder: Path) {
    open fun output(path: Path): OutputStream = Files.newOutputStream(path, CREATE_NEW)
    open fun input(path: Path): InputStream = Files.newInputStream(path, NOFOLLOW_LINKS)
    open fun privateOutput(path: Path): OutputStream = Files.newOutputStream(path)
    open fun link(temp: Path, final: Path) {
        Files.createLink(final, temp)
    }

    open fun publish(temp: Path, final: Path, cleanup: Uuid, onCreate: (String?) -> Unit) {
        try {
            link(temp, final)
            return
        } catch (_: UnsupportedOperationException) {
            // The provider does not implement hard links.
        } catch (failure: FileSystemException) {
            if (failure.javaClass != FileSystemException::class.java ||
                failure.reason !in setOf("Operation not supported", "Not supported", "The request is not supported.")
            ) throw failure
        }
        var created: String? = null
        try {
            input(temp).use { source ->
                output(final).use { stream ->
                    created = identity(final)
                    onCreate(created)
                    source.copyTo(stream)
                }
            }
            sync(final)
        } catch (failure: Throwable) {
            val key = created
            if (key != null && failure is Exception && failure !is CancellationException) {
                throw FailedPublication(key, failure)
            }
            discard(final, key, cleanup)
            throw failure
        }
    }

    private fun discard(path: Path, created: String?, cleanup: Uuid) {
        if (created == null) return
        try {
            removeOwned(path, created, cleanup)
        } catch (_: IOException) {
            // Cleanup cannot change the outcome of publication.
        } catch (_: SecurityException) {
            // Access to the folder was revoked.
        }
    }

    private fun sync(path: Path) {
        FileChannel.open(path, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
    }

    open fun syncDirectory(directory: Path = folder) = directory.syncDirectoryIfSupported()

    open fun remove(checked: CheckedCopy, cleanup: Uuid): Boolean =
        checked.identity != null && removeOwned(checked.path, checked.identity, cleanup) == CleanupResult.Complete

    private fun cleanupDirectory(cleanup: Uuid) = folder.resolve(".renkan-cleanup-$cleanup")

    private fun removeOwned(path: Path, expected: String, cleanup: Uuid): CleanupResult {
        try {
            val actual = identity(path) ?: return CleanupResult.Retry
            if (actual != expected) return CleanupResult.Replaced
        } catch (_: NoSuchFileException) {
            return CleanupResult.Complete
        } catch (_: NonRegularCopy) {
            return CleanupResult.Replaced
        }
        val directory = Files.createDirectory(cleanupDirectory(cleanup))
        val claimed = directory.resolve(path.fileName)
        try {
            Files.move(path, claimed, ATOMIC_MOVE)
            val owned = try {
                (identity(claimed) ?: return CleanupResult.Retry) == expected
            } catch (_: NonRegularCopy) {
                false
            }
            // Restore a concurrent replacement exclusively. A rename back can overwrite a newer arrival.
            if (!owned) link(claimed, path)
            Files.delete(claimed)
            return if (owned) CleanupResult.Complete else CleanupResult.Replaced
        } catch (failure: UnsupportedOperationException) {
            throw IOException("Cleanup unavailable", failure)
        } finally {
            if (Files.notExists(claimed, NOFOLLOW_LINKS)) Files.delete(directory)
        }
    }

    fun path(id: Uuid): Path = folder.resolve("renkan-$id.rkn")

    private fun stagingPath(id: Uuid): Path = folder.resolve(".$id.partial")

    fun reconcileCleanup(
        cleanup: Uuid,
        id: Uuid,
        staging: String?,
        published: String?,
        restorePublished: Boolean = false,
    ): CleanupResult {
        val directory = cleanupDirectory(cleanup)
        try {
            if (!Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isDirectory) {
                return CleanupResult.Replaced
            }
        } catch (_: NoSuchFileException) {
            return CleanupResult.Complete
        }
        val entries = Files.newDirectoryStream(directory).use { it.take(2) }
        if (entries.size > 1) return CleanupResult.Retry
        val claimed = entries.singleOrNull()
        if (claimed != null) {
            val expected = when (claimed.fileName) {
                stagingPath(id).fileName -> staging
                path(id).fileName -> published
                else -> null
            } ?: return CleanupResult.Retry
            val actual = try {
                identity(claimed)
            } catch (_: NonRegularCopy) {
                return CleanupResult.Replaced
            } ?: return CleanupResult.Retry
            if (actual != expected) return CleanupResult.Replaced
            if (restorePublished) {
                // A newer copy may have broken since pruning started. Recheck retention on the next run.
                val original = path(id)
                if (Files.notExists(original, NOFOLLOW_LINKS)) link(claimed, original)
                if (identity(original) != expected) return CleanupResult.Retry
            }
            Files.delete(claimed)
        }
        Files.delete(directory)
        return CleanupResult.Complete
    }

    fun discardAttempt(id: Uuid, staging: String?, failedPublication: String?, cleanup: Uuid): CleanupResult {
        if (failedPublication != null && removeOwned(path(id), failedPublication, cleanup) == CleanupResult.Retry) {
            return CleanupResult.Retry
        }
        if (staging != null && removeOwned(stagingPath(id), staging, cleanup) == CleanupResult.Retry) {
            return CleanupResult.Retry
        }
        return CleanupResult.Complete
    }

    fun write(
        files: RenkanFiles,
        header: CopyHeader,
        records: CopyRecords,
        protection: CopyProtection,
        cleanup: Uuid,
        staged: (String) -> Unit,
        verified: (CheckedCopy) -> Unit,
    ): CheckedCopy {
        val target = path(header.id)
        val temp = stagingPath(header.id)
        val digest = MessageDigest.getInstance("SHA-256")
        val secret = protection as? RecoverySecret
        val stream = output(temp)
        var created: String? = null
        try {
            DigestOutputStream(stream.buffered(BUFFER_BYTES), digest).use {
                created = identity(temp)
                created?.let(staged)
                files.write(header, records, protection, it)
            }
            sync(temp)
            val expected = digest.digest().toHexString()
            val checked = checkFile(temp, files, secret)
            valid(checked.header == header && checked.digest == expected && checked.identity == created)
            verified(checked)
            var expectedIdentity = created
            publish(temp, target, cleanup) { key ->
                expectedIdentity = key
                verified(CheckedCopy(target, checked.header, checked.digest, key))
            }
            syncDirectory()
            return checkFile(target, files, secret).also {
                valid(it.header == header && it.digest == expected && it.identity == expectedIdentity)
            }
        } catch (failure: Throwable) {
            if (failure !is Exception || failure is CancellationException) discard(temp, created, cleanup)
            throw failure
        }
    }

    /** Reads the whole file at [path] and checks every row, keeping none of them. */
    fun checkFile(path: Path, files: RenkanFiles, secret: RecoverySecret?, active: () -> Unit = {}): CheckedCopy =
        readChecked(path, files, secret, active = active) { }

    fun readSelected(choice: CheckedCopy, files: RenkanFiles, secret: RecoverySecret?): RenkanCopy {
        valid(choice.path.parent == folder)
        val rows = mutableListOf<BackupRow>()
        val checked = readChecked(choice.path, files, secret, visit = rows::add)
        valid(checked.header == choice.header && checked.digest == choice.digest)
        return RenkanCopy(checked.header, rows)
    }

    /**
     * Copies the chosen file to the private file [into] while checking it whole, so that a recovery reads only bytes
     * that were checked and never reads this folder inside a transaction.
     */
    fun stageSelected(choice: CheckedCopy, files: RenkanFiles, secret: RecoverySecret?, into: Path, active: () -> Unit = {}) {
        valid(choice.path.parent == folder)
        val checked = FullAsRefused(privateOutput(into), into).buffered(BUFFER_BYTES).use { copy ->
            readChecked(choice.path, files, secret, copy = copy, active = active) { }
        }
        valid(checked.header == choice.header && checked.digest == choice.digest)
    }

    private fun readChecked(
        path: Path,
        files: RenkanFiles,
        secret: RecoverySecret?,
        copy: OutputStream? = null,
        active: () -> Unit = {},
        visit: (BackupRow) -> Unit,
    ): CheckedCopy {
        val before = identity(path)
        val digest = MessageDigest.getInstance("SHA-256")
        val read = input(path).buffered(BUFFER_BYTES)
        val source = if (copy == null) read else Copying(read, copy)
        val header = DigestInputStream(source, digest).use { files.read(it, secret, active, visit) }
        valid(before == identity(path))
        return CheckedCopy(path, header, digest.digest().toHexString(), before)
    }

    /**
     * Reports a write to the private file [path] that fails on a full disk as [CopyResult.Full], so that it isn't taken
     * for a failure to read the chosen folder. Other failures pass unchanged.
     */
    private class FullAsRefused(output: OutputStream, private val path: Path) : FilterOutputStream(output) {
        override fun write(b: Int) = refusingFull { out.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) = refusingFull { out.write(b, off, len) }

        override fun flush() = refusingFull { out.flush() }

        override fun close() = refusingFull { out.close() }

        private inline fun refusingFull(write: () -> Unit) {
            try {
                write()
            } catch (failure: IOException) {
                if (!diskFull(failure, path.parent)) throw failure
                throw CopyRefused(CopyResult.Full).apply { addSuppressed(failure) }
            }
        }
    }

    /** Writes to [copy] each byte read from [input]. */
    private class Copying(input: InputStream, private val copy: OutputStream) : FilterInputStream(input) {
        override fun read(): Int = super.read().also { if (it >= 0) copy.write(it) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) copy.write(b, off, it) }

        override fun skip(n: Long): Long = throw IOException("Skipping would leave the copy short")
    }

    open fun identity(path: Path): String? {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attributes.isRegularFile) throw NonRegularCopy()
        val key = attributes.fileKey() ?: return windowsFileKey(path)
        return "$key/${attributes.creationTime()}"
    }

    fun matches(path: Path, expected: String, size: Long): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        input(path).use { stream ->
            val block = ByteArray(8192)
            var remaining = size
            while (remaining > 0) {
                val count = stream.read(block, 0, minOf(block.size.toLong(), remaining).toInt())
                if (count <= 0) return false
                digest.update(block, 0, count)
                remaining -= count
            }
            return stream.read() == -1 && digest.digest().toHexString() == expected
        }
    }

    fun scan(files: RenkanFiles, secret: RecoverySecret?, maxFiles: Int = Int.MAX_VALUE, active: () -> Unit = {}): CopyScan {
        val groups = mutableMapOf<Uuid, MutableList<CheckedCopy>>()
        val manual = mutableListOf<CheckedCopy>()
        val problems = mutableMapOf<Path, CopyProblem>()
        Files.newDirectoryStream(folder, "*.rkn").use { entries ->
            var remaining = maxFiles
            for (path in entries) {
                if (remaining-- <= 0) throw CopyRefused(CopyResult.TooLarge)
                try {
                    val checked = checkFile(path, files, secret, active)
                    val run = checked.header.run
                    if (run == null) manual.add(checked) else groups.getOrPut(run.schedule) { mutableListOf() }.add(checked)
                } catch (failure: Exception) {
                    problems[path] = copyProblem(failure)
                }
            }
        }
        groups.values.forEach { copies -> copies.sortByDescending { it.header.run!!.number } }
        return CopyScan(groups, manual, problems)
    }
}
