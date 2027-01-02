package app.renkan.source

import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.requireIdentity
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Keeps each source's secret as a file in [directory], which must belong to this install alone and be left out of the
 * library folder and every backup. Each file is encrypted with AES-GCM under one key that [keys] protects, and bound to
 * its source and to this purpose, so a file moved to another source's name reads as no secret.
 *
 * A file that is damaged, of a format this version does not know, or encrypted with a key the store no longer holds
 * reads as no secret, so the person signs in again. A store that cannot answer now fails with
 * [SourceSecretsUnavailableException] and changes nothing. There is no fallback that keeps a secret any other way.
 *
 * Exactly one instance owns [directory]: the lock that serializes access and the key read from the store belong to the
 * instance, so a second one on the same folder could interleave with it.
 */
class DesktopSourceSecrets(private val directory: Path, private val keys: WrappingKeyStore) : SourceSecrets {
    private val files = Mutex()
    private val random = SecureRandom()

    /** The store's key once it was read or made, so one run asks the store once. Guarded by [files]. */
    private var key: SecretKeySpec? = null

    override suspend fun read(id: SourceInstanceId): String? = access(id) { name ->
        val stored = stored(directory.resolve(name)) ?: return@access null
        if (stored.size < HEADER.size + IV_BYTES + TAG_BITS / 8 || !stored.startsWith(HEADER)) return@access null
        val key = keptKey() ?: return@access null
        val cipher = cipher(id) { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, stored, HEADER.size, IV_BYTES)) }
        val plain = try {
            cipher.doFinal(stored, HEADER.size + IV_BYTES, stored.size - HEADER.size - IV_BYTES)
        } catch (_: AEADBadTagException) {
            // Damaged, another source's, or encrypted with a key the store lost.
            return@access null
        }
        try {
            plain.decodeToString()
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun write(id: SourceInstanceId, secret: String) {
        // Each character takes a byte or more, so this refuses before anything is encoded or waits for the lock.
        if (secret.length > MAX_SECRET_BYTES) throw tooLarge()
        writeEncoded(id, secret)
    }

    private suspend fun writeEncoded(id: SourceInstanceId, secret: String) = access(id) { name ->
        val plain = secret.encodeToByteArray()
        try {
            if (plain.size > MAX_SECRET_BYTES) throw tooLarge()
            val key = keptKey() ?: newKey()
            val iv = ByteArray(IV_BYTES).also(random::nextBytes)
            val sealed = cipher(id) { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv)) }.doFinal(plain)
            replace(name, HEADER + iv + sealed)
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun delete(id: SourceInstanceId) = access(id) { name ->
        Files.deleteIfExists(directory.resolve("$name$PENDING"))
        Files.deleteIfExists(directory.resolve(name))
        Unit
    }

    /** Answers from the key held, or asks the store once and keeps the key it gives. Reads no file and makes no key. */
    override suspend fun checkKeyStore(): KeyStoreCheck = withContext(Dispatchers.IO) {
        files.withLock {
            try {
                if (keptKey() != null) KeyStoreCheck.Ready else KeyStoreCheck.NoKey
            } catch (failure: SourceSecretsUnavailableException) {
                KeyStoreCheck.Waiting(failure.problem)
            }
        }
    }

    /** The bytes of [file], or null when there is none or it is not one this class could have written. */
    private fun stored(file: Path): ByteArray? {
        val attributes = try {
            Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        }
        if (!attributes.isRegularFile || attributes.size() > MAX_FILE_BYTES) return null
        val bytes = try {
            Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_FILE_BYTES + 1) }
        } catch (_: NoSuchFileException) {
            // Deleted since its attributes were read.
            return null
        }
        return bytes.takeIf { it.size <= MAX_FILE_BYTES }
    }

    /** Writes [content] beside the file [name] and moves it in place, so a save cut short leaves the one before. */
    private fun replace(name: String, content: ByteArray) {
        Files.createDirectories(directory, *ownerOnly(directory, "rwx------"))
        val pending = directory.resolve("$name$PENDING")
        try {
            Files.deleteIfExists(pending)
            FileChannel.open(pending, setOf(CREATE, TRUNCATE_EXISTING, WRITE, NOFOLLOW_LINKS), *ownerOnly(directory, "rw-------")).use { channel ->
                val buffer = ByteBuffer.wrap(content)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(pending, directory.resolve(name), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
        syncDirectory()
    }

    /** Makes the move durable where the system allows a folder to be synced. Windows does not, and moves durably. */
    private fun syncDirectory() {
        try {
            FileChannel.open(directory, READ).use { it.force(true) }
        } catch (_: IOException) {
        } catch (_: UnsupportedOperationException) {
        }
    }

    /** The key the store keeps, or null when it holds none. Called while holding [files]. */
    private fun keptKey(): SecretKeySpec? {
        key?.let { return it }
        return when (val lookup = keys.load()) {
            is WrappingKeyLookup.Present -> SecretKeySpec(lookup.key, "AES").also { key = it }
            WrappingKeyLookup.Missing -> null
            is WrappingKeyLookup.Unavailable -> throw SourceSecretsUnavailableException(lookup.problem)
        }
    }

    /**
     * A new key, kept by the store before anything is encrypted with it, or the key another writer kept meanwhile,
     * which the store gives back in its place. Called while holding [files].
     */
    private fun newKey(): SecretKeySpec {
        val bytes = ByteArray(WrappingKeyLookup.KEY_BYTES).also(random::nextBytes)
        try {
            return SecretKeySpec(keys.save(bytes).key, "AES").also { key = it }
        } finally {
            bytes.fill(0)
        }
    }

    private inline fun cipher(id: SourceInstanceId, init: Cipher.() -> Unit): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init()
        updateAAD(boundTo(id))
    }

    private suspend fun <T> access(id: SourceInstanceId, block: (name: String) -> T): T {
        requireIdentity(id.value, "A source ID")
        val name = nameOf(id)
        return withContext(Dispatchers.IO) {
            files.withLock {
                try {
                    block(name)
                } catch (failure: GeneralSecurityException) {
                    throw IOException("Source secrets could not be encrypted.", failure)
                } catch (failure: ProviderException) {
                    throw IOException("Source secrets could not be encrypted.", failure)
                } catch (_: SecurityException) {
                    throw IOException("Source secrets could not be reached.")
                }
            }
        }
    }

    companion object {
        /** `https://`, a host of 253 characters, which is the longest `SourceServer` reads, and `:65535`. */
        private const val LONGEST_SITE_ADDRESS = 8 + 253 + 6

        /** `site cookies 2` and a newline, a token of 32 characters and a newline, and `end`. */
        private const val COOKIE_FRAME_CHARS = 15 + 33 + 3

        /**
         * The most bytes of one secret, as UTF-8: what [SiteCookies.encode] writes at most. Each of its
         * [SiteCookies.MAX_CHARS] characters may be a cookie of its own, on a line with the longest site address, two
         * tabs and a newline. The header, the longest token and the footer come on top. A server key has no bound of
         * its own and gets this one on the desktop only.
         */
        const val MAX_SECRET_BYTES = SiteCookies.MAX_CHARS * (LONGEST_SITE_ADDRESS + 3) + SiteCookies.MAX_CHARS + COOKIE_FRAME_CHARS

        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val PENDING = ".new"
        private const val PURPOSE = "source sign-in"

        /** `RKSS` and the format's version. */
        private val HEADER = byteArrayOf('R'.code.toByte(), 'K'.code.toByte(), 'S'.code.toByte(), 'S'.code.toByte(), 1)
        private val MAX_FILE_BYTES = HEADER.size + IV_BYTES + MAX_SECRET_BYTES + TAG_BITS / 8

        /** The header, then the purpose and the source's ID, each after its length, so no two of them read alike. */
        private fun boundTo(id: SourceInstanceId): ByteArray {
            val purpose = PURPOSE.encodeToByteArray()
            val source = id.value.encodeToByteArray()
            return ByteBuffer.allocate(HEADER.size + 8 + purpose.size + source.size)
                .put(HEADER).putInt(purpose.size).put(purpose).putInt(source.size).put(source).array()
        }

        /** A name that tells nothing of the ID and differs for IDs that differ only in case. */
        private fun nameOf(id: SourceInstanceId): String =
            MessageDigest.getInstance("SHA-256").digest(id.value.encodeToByteArray()).joinToString("", postfix = ".secret") { "%02x".format(it) }

        private fun ownerOnly(directory: Path, permissions: String): Array<FileAttribute<*>> =
            if ("posix" in directory.fileSystem.supportedFileAttributeViews()) arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))) else emptyArray()

        private fun tooLarge() = IOException("The secret is too large to keep.")

        private fun ByteArray.startsWith(prefix: ByteArray) = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
    }
}
