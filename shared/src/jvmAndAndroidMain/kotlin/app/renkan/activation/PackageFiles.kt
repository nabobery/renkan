package app.renkan.activation

import app.renkan.catalog.PackageFormat
import app.renkan.library.access.ArchiveStaging
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Keeps package files in the private [directory], each named by its digest and never changed
 * afterwards, so adding one cannot disturb another that is in use. A file has at most [maxBytes].
 */
class PackageFiles private constructor(private val directory: Path, val maxBytes: Int, val format: PackageFormat) {
    companion object {
        internal const val MAX_PACKAGE_BYTES = 4 * 1024 * 1024

        fun android(directory: Path, maxBytes: Int = MAX_PACKAGE_BYTES): PackageFiles =
            PackageFiles(directory, maxBytes, PackageFormat.Apk)

        fun desktop(privateDirectory: Path): PackageFiles =
            PackageFiles(privateDirectory.resolve("desktop-jars"), MAX_PACKAGE_BYTES, PackageFormat.Jar)
    }

    private val staging = ArchiveStaging(directory, maxBytes.toLong())

    /** Held while replacing a file, so of several calls with the same bytes only the first one does. */
    private val replacing = Mutex()

    /**
     * Copies the stream [open] returns and returns the digest to find it by. The file is on disk when
     * this returns, so the digest can be recorded. A call that fails or is cancelled adds nothing, or
     * at most a complete file that the next [keepOnly] deletes.
     *
     * @throws app.renkan.library.index.ChapterContainerException when the stream has more than the allowed bytes.
     */
    suspend fun add(open: () -> InputStream): Sha256 = staging.withStagedCopy(open) { copy ->
        withContext(Dispatchers.IO) {
            FileChannel.open(copy, WRITE).use { it.force(true) }
            val digest = digestOf(copy)
            replacing.withLock {
                val stored = try {
                    find(digest)
                } catch (_: IOException) {
                    null
                }
                if (stored == null) {
                    val file = fileFor(digest)
                    allowReplacing(file)
                    Files.move(copy, file, ATOMIC_MOVE)
                }
                // Also for a file that was there, because an earlier call may have failed right here.
                syncDirectory()
            }
            digest
        }
    }

    /**
     * The read-only file with this [digest], or null when it is missing or its bytes have changed. Call just before each use.
     *
     * @throws IOException when the file cannot be read now, which says nothing about its bytes.
     */
    suspend fun find(digest: Sha256): Path? = withContext(Dispatchers.IO) {
        val file = fileFor(digest)
        val attributes = try {
            Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return@withContext null
        }
        if (!attributes.isRegularFile || attributes.size() > maxBytes) return@withContext null
        // Read-only first, so the bytes that are checked are the bytes that get used.
        if (!file.toFile().setReadOnly()) throw IOException("The file cannot be protected.")
        file.takeIf { digestWithin(it, maxBytes.toLong()) == digest }
    }

    /** Deletes every file but those in [digests]. Only for startup, before anything is added or in use. */
    suspend fun keepOnly(digests: Set<Sha256>): Unit = withContext(Dispatchers.IO) {
        if (!Files.isDirectory(directory)) return@withContext
        val kept = digests.mapTo(mutableSetOf(), ::fileFor)
        Files.newDirectoryStream(directory).use { files -> files.filterNot(kept::contains).forEach(::delete) }
    }

    private fun fileFor(digest: Sha256): Path = directory.resolve("$digest.${format.name.lowercase()}")

    private fun delete(file: Path) {
        allowReplacing(file)
        Files.deleteIfExists(file)
    }

    /** Windows refuses to delete or replace a read-only file. */
    private fun allowReplacing(file: Path) {
        if (Files.isRegularFile(file, NOFOLLOW_LINKS)) file.toFile().setWritable(true)
    }

    /** Makes the new name survive power loss. Windows refuses to open a directory, so there it is skipped. */
    private fun syncDirectory() {
        try {
            FileChannel.open(directory, READ).use { it.force(true) }
        } catch (_: AccessDeniedException) {
        }
    }
}

/** The digest of everything in [file]. */
internal suspend fun digestOf(file: Path): Sha256 = checkNotNull(digestWithin(file, Long.MAX_VALUE))

private suspend fun digestWithin(file: Path, limit: Long): Sha256? = withContext(Dispatchers.IO) {
    val sha256 = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(file), sha256).use { input ->
        val buffer = ByteArray(64 * 1024)
        var remaining = limit
        while (true) {
            ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            remaining -= count
            if (remaining < 0) return@withContext null
        }
    }
    sha256.result()
}

/** What has been digested so far, after which this starts over. */
internal fun MessageDigest.result(): Sha256 = Sha256(digest().joinToString("") { "%02x".format(Locale.ROOT, it) })
