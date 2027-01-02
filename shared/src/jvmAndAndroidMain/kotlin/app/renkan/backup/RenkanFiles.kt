package app.renkan.backup

import app.renkan.library.storage.BackupRow
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal sealed interface CopyProtection {
    data object Plain : CopyProtection
}

internal class RecoverySecret private constructor(private val bytes: ByteArray) : CopyProtection {
    fun export(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun legacyCipher(nonce: ByteArray): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(bytes, "AES"), GCMParameterSpec(128, nonce))
    }

    /** HKDF-SHA-256 (RFC 5869), with one 32-byte expand block for the whole file. */
    fun fileKey(salt: ByteArray): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, mac.algorithm))
        val extracted = mac.doFinal(bytes)
        try {
            mac.init(SecretKeySpec(extracted, mac.algorithm))
            mac.update("Renkan copy v2".encodeToByteArray())
            mac.update(1.toByte())
            val key = mac.doFinal()
            return try {
                SecretKeySpec(key, "AES")
            } finally {
                key.fill(0)
            }
        } finally {
            extracted.fill(0)
        }
    }

    companion object {
        fun generate() = RecoverySecret(ByteArray(32).also(SecureRandom()::nextBytes))

        fun parse(text: String): RecoverySecret {
            require(text.length == 43)
            return RecoverySecret(Base64.getUrlDecoder().decode(text)).also { require(it.export() == text) }
        }
    }
}

internal class SecretRequired : Exception()
internal class CopyAuthenticationFailed : Exception()

private val encryptedMagic = "RNKENC\r\n".encodeToByteArray()
private const val LEGACY_VERSION = 1
private const val STREAM_VERSION = 2
private const val LEGACY_LIMIT = 64L * 1024 * 1024
private const val NONCE_BYTES = 12
private const val TAG_BYTES = 16
private const val SALT_BYTES = 32
private const val CHUNK_BYTES = 64 * 1024
private val headerBytes = encryptedMagic.size + 1 + SALT_BYTES + Long.SIZE_BYTES

internal fun encryptedFileBytes(plainBytes: Long): Long {
    val chunks = if (plainBytes == 0L) 0 else 1 + (plainBytes - 1) / CHUNK_BYTES
    return Math.addExact(plainBytes, headerBytes + chunks * TAG_BYTES)
}

private class CopyChunks(secret: RecoverySecret, salt: ByteArray, size: Long) {
    val header: ByteArray = ByteBuffer.allocate(headerBytes)
        .put(encryptedMagic).put(STREAM_VERSION.toByte()).put(salt).putLong(size).array()
    private val key = secret.fileKey(salt)
    private var index = 0L

    fun cipher(mode: Int, last: Boolean): Cipher {
        val nonce = ByteBuffer.allocate(NONCE_BYTES).putLong(3, index++).array()
        if (last) nonce[nonce.lastIndex] = 1
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(header)
        }
    }
}

internal class RenkanFiles(private val limits: CopyLimits) {
    private val format = RenkanFormat(limits, ::JavaDecisionHash)

    /** Checks and encodes every row of [copy] in memory. */
    fun encode(copy: RenkanCopy): CopyRecords = format.encode(copy)

    fun write(copy: RenkanCopy, protection: CopyProtection, output: OutputStream) =
        write(copy.header, format.encode(copy), protection, output)

    fun write(header: CopyHeader, records: CopyRecords, protection: CopyProtection, output: OutputStream) {
        when (protection) {
            CopyProtection.Plain -> format.write(header, records, output::write)
            is RecoverySecret -> writeEncrypted(header, records, protection, output)
        }
    }

    private fun writeEncrypted(header: CopyHeader, records: CopyRecords, secret: RecoverySecret, output: OutputStream) {
        val size = copyBytes(records, header.run != null)
        if (size <= 0 || size > limits.encryptedTotal) throw CopyTooLarge()
        val chunks = CopyChunks(secret, ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes), size)
        val plain = ByteArray(CHUNK_BYTES)
        var remaining = size
        var used = 0
        output.write(chunks.header)
        try {
            format.write(header, records) { bytes, offset, length ->
                valid(length <= remaining)
                var pos = offset
                while (pos < offset + length) {
                    val count = minOf(plain.size - used, offset + length - pos)
                    bytes.copyInto(plain, used, pos, pos + count)
                    used += count
                    pos += count
                    remaining -= count
                    if (used == plain.size || remaining == 0L) {
                        val cipher = chunks.cipher(Cipher.ENCRYPT_MODE, remaining == 0L)
                        output.write(cipher.doFinal(plain, 0, used))
                        used = 0
                    }
                }
            }
            valid(remaining == 0L)
        } finally {
            plain.fill(0)
        }
    }

    fun read(input: InputStream, secret: RecoverySecret? = null): RenkanCopy {
        val rows = mutableListOf<BackupRow>()
        val header = read(input, secret, visit = rows::add)
        return RenkanCopy(header, rows)
    }

    /**
     * Each row comes from checked bytes, but only a successful return proves the whole copy is intact.
     * As with [RenkanFormat.read], callers must roll back the effects of [visit] on failure.
     */
    fun read(input: InputStream, secret: RecoverySecret?, active: () -> Unit = {}, visit: (BackupRow) -> Unit): CopyHeader {
        val source = PushbackInputStream(input, encryptedMagic.size)
        val magic = source.takeBytes(encryptedMagic.size)
        if (!magic.contentEquals(encryptedMagic)) {
            source.unread(magic)
            return format.read(source::read, active, visit)
        }
        val version = source.read()
        if (version < 0) throw InvalidCopy()
        if (version != LEGACY_VERSION && version != STREAM_VERSION) throw UnsupportedCopyVersion()
        if (secret == null) throw SecretRequired()
        if (version == STREAM_VERSION) return readChunks(source, secret, active, visit)
        val nonce = source.takeBytes(NONCE_BYTES)
        val cipher = secret.legacyCipher(nonce)
        cipher.updateAAD(magic + LEGACY_VERSION.toByte() + nonce)
        val encrypted = source.ciphertext()
        val plain = try {
            cipher.doFinal(encrypted)
        } catch (_: BadPaddingException) {
            throw CopyAuthenticationFailed()
        }
        return try {
            format.read(plain.inputStream()::read, active, visit)
        } finally {
            plain.fill(0)
        }
    }

    private fun readChunks(input: InputStream, secret: RecoverySecret, active: () -> Unit, visit: (BackupRow) -> Unit): CopyHeader {
        val salt = input.takeBytes(SALT_BYTES)
        val size = ByteBuffer.wrap(input.takeBytes(Long.SIZE_BYTES)).long
        valid(size > 0)
        if (size > limits.encryptedTotal) throw CopyTooLarge()
        val chunks = CopyChunks(secret, salt, size)
        var remaining = size
        var plain = ByteArray(0)
        var position = 0
        val source = BackupInput { into, offset, count ->
            if (position == plain.size) {
                if (remaining == 0L) return@BackupInput -1
                active()
                val length = minOf(remaining, CHUNK_BYTES.toLong()).toInt()
                remaining -= length
                val encrypted = input.takeBytes(length + TAG_BYTES, authenticated = true)
                plain.fill(0)
                plain = try {
                    chunks.cipher(Cipher.DECRYPT_MODE, remaining == 0L).doFinal(encrypted)
                } catch (_: BadPaddingException) {
                    throw CopyAuthenticationFailed()
                }
                if (remaining == 0L && input.read() != -1) throw CopyAuthenticationFailed()
                position = 0
            }
            val n = minOf(count, plain.size - position)
            plain.copyInto(into, offset, position, position + n)
            position += n
            n
        }
        return try {
            format.read(source, active, visit)
        } finally {
            plain.fill(0)
        }
    }

    private fun InputStream.ciphertext(): ByteArray {
        val bytes = ByteArrayOutputStream()
        val block = ByteArray(8192)
        val max = minOf(limits.encryptedTotal, LEGACY_LIMIT) + TAG_BYTES
        while (true) {
            val n = read(block, 0, minOf(block.size.toLong(), max - bytes.size() + 1).toInt())
            if (n == -1) break
            if (n == 0) throw InvalidCopy()
            if (n > max - bytes.size()) throw CopyTooLarge()
            bytes.write(block, 0, n)
        }
        if (bytes.size() < TAG_BYTES) throw CopyAuthenticationFailed()
        return bytes.toByteArray()
    }

    private fun InputStream.takeBytes(size: Int, authenticated: Boolean = false): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = read(bytes, offset, size - offset)
            if (n <= 0) {
                if (authenticated) throw CopyAuthenticationFailed()
                throw InvalidCopy()
            }
            offset += n
        }
        return bytes
    }
}
