package app.renkan.backup

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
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

internal enum class CopyProblem { Damaged, Unsupported, Unreadable, Locked }
internal class NonRegularCopy : IOException("Not a regular file")
internal class CheckedCopy(val path: Path, val header: CopyHeader, val digest: String, val identity: String?)
internal class CopyScan(val scheduled: Map<Uuid, List<CheckedCopy>>, val manual: List<CheckedCopy>, val problems: Map<Path, CopyProblem>)

internal open class DesktopDestination(val folder: Path) {
    open fun output(path: Path): OutputStream = Files.newOutputStream(path, CREATE_NEW)
    open fun input(path: Path): InputStream = Files.newInputStream(path, NOFOLLOW_LINKS)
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
            discard(final, created, cleanup)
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

    open fun syncDirectory() {
        if (System.getProperty("os.name").startsWith("Windows")) return
        try {
            FileChannel.open(folder).use { it.force(true) }
        } catch (_: UnsupportedOperationException) {
            // The provider has no directory channel.
        }
    }

    open fun remove(checked: CheckedCopy, cleanup: Uuid): Boolean =
        checked.identity != null && removeOwned(checked.path, checked.identity, cleanup)

    private fun cleanupDirectory(cleanup: Uuid) = folder.resolve(".renkan-cleanup-$cleanup")

    private fun removeOwned(path: Path, expected: String, cleanup: Uuid): Boolean {
        try {
            if (identity(path) != expected) return false
        } catch (_: NoSuchFileException) {
            return false
        } catch (_: NonRegularCopy) {
            return false
        }
        val directory = Files.createDirectory(cleanupDirectory(cleanup))
        val claimed = directory.resolve(path.fileName)
        try {
            Files.move(path, claimed, ATOMIC_MOVE)
            val owned = try {
                identity(claimed) == expected
            } catch (_: NonRegularCopy) {
                false
            }
            // Restore a concurrent replacement exclusively. A rename back can overwrite a newer arrival.
            if (!owned) link(claimed, path)
            Files.delete(claimed)
            return owned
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
    ): Boolean {
        val directory = cleanupDirectory(cleanup)
        try {
            if (!Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isDirectory) return false
        } catch (_: NoSuchFileException) {
            return true
        }
        val entries = Files.newDirectoryStream(directory).use { it.take(2) }
        if (entries.size > 1) return false
        val claimed = entries.singleOrNull()
        if (claimed != null) {
            val expected = when (claimed.fileName) {
                stagingPath(id).fileName -> staging
                path(id).fileName -> published
                else -> null
            } ?: return false
            try {
                if (identity(claimed) != expected) return false
                if (restorePublished) {
                    // A newer copy may have broken since pruning started. Recheck retention on the next run.
                    val original = path(id)
                    if (Files.notExists(original, NOFOLLOW_LINKS)) link(claimed, original)
                    if (identity(original) != expected) return false
                }
            } catch (_: NonRegularCopy) {
                return false
            } catch (denied: AccessDeniedException) {
                throw denied
            } catch (_: UnsupportedOperationException) {
                return false
            } catch (_: FileSystemException) {
                return false
            }
            Files.delete(claimed)
        }
        Files.delete(directory)
        return true
    }

    fun discardStaging(id: Uuid, expected: String, cleanup: Uuid): Boolean = try {
        removeOwned(stagingPath(id), expected, cleanup)
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun write(
        files: RenkanFiles,
        copy: RenkanCopy,
        protection: CopyProtection,
        cleanup: Uuid,
        staged: (String) -> Unit,
        verified: (CheckedCopy) -> Unit,
    ): CheckedCopy {
        val target = path(copy.header.id)
        val temp = stagingPath(copy.header.id)
        val digest = MessageDigest.getInstance("SHA-256")
        val secret = protection as? RecoverySecret
        val stream = output(temp)
        var created: String? = null
        try {
            DigestOutputStream(stream, digest).use {
                created = identity(temp)
                created?.let(staged)
                files.write(copy, protection, it)
            }
            sync(temp)
            val expected = digest.digest().toHexString()
            val checked = checkFile(temp, files, secret)
            valid(checked.header == copy.header && checked.digest == expected && checked.identity == created)
            verified(checked)
            var expectedIdentity = created
            publish(temp, target, cleanup) { key ->
                expectedIdentity = key
                verified(CheckedCopy(target, checked.header, checked.digest, key))
            }
            syncDirectory()
            return checkFile(target, files, secret).also {
                valid(it.header == copy.header && it.digest == expected && it.identity == expectedIdentity)
            }
        } catch (failure: Throwable) {
            discard(temp, created, cleanup)
            throw failure
        }
    }

    fun checkFile(path: Path, files: RenkanFiles, secret: RecoverySecret?): CheckedCopy {
        val before = identity(path)
        val digest = MessageDigest.getInstance("SHA-256")
        val header = DigestInputStream(input(path), digest).use { files.read(it, secret).header }
        valid(before == identity(path))
        return CheckedCopy(path, header, digest.digest().toHexString(), before)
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

    fun scan(files: RenkanFiles, secret: RecoverySecret?): CopyScan {
        val groups = mutableMapOf<Uuid, MutableList<CheckedCopy>>()
        val manual = mutableListOf<CheckedCopy>()
        val problems = mutableMapOf<Path, CopyProblem>()
        Files.newDirectoryStream(folder, "*.rkn").use { entries ->
            for (path in entries) {
                try {
                    val checked = checkFile(path, files, secret)
                    val run = checked.header.run
                    if (run == null) manual.add(checked) else groups.getOrPut(run.schedule) { mutableListOf() }.add(checked)
                } catch (failure: Exception) {
                    problems[path] = when (failure) {
                        is InvalidCopy -> CopyProblem.Damaged
                        is UnsupportedCopyVersion -> CopyProblem.Unsupported
                        is SecretRequired, is CopyAuthenticationFailed -> CopyProblem.Locked
                        is IOException, is SecurityException, is CopyTooLarge -> CopyProblem.Unreadable
                        else -> throw failure
                    }
                }
            }
        }
        groups.values.forEach { copies -> copies.sortByDescending { it.header.run!!.number } }
        return CopyScan(groups, manual, problems)
    }
}
