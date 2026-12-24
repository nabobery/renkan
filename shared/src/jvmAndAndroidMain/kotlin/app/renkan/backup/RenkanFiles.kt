package app.renkan.backup

import app.renkan.library.storage.BackupRow
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal sealed interface CopyProtection {
    data object Plain : CopyProtection
}

internal class RecoverySecret private constructor(private val bytes: ByteArray) : CopyProtection {
    fun export(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun cipher(mode: Int, nonce: ByteArray): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(bytes, "AES"), GCMParameterSpec(128, nonce))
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
private const val ENVELOPE_VERSION = 1
private const val NONCE_BYTES = 12
private const val TAG_BYTES = 16
internal val encryptedOverhead = encryptedMagic.size.toLong() + Byte.SIZE_BYTES + NONCE_BYTES + TAG_BYTES

internal class RenkanFiles(private val limits: CopyLimits) {
    private val format = RenkanFormat(limits, ::JavaDecisionHash)

    /** Checks and encodes every row of [copy] in memory. */
    fun encode(copy: RenkanCopy): CopyRecords = format.encode(copy)

    fun write(copy: RenkanCopy, protection: CopyProtection, output: OutputStream) =
        write(copy.header, format.encode(copy), protection, output)

    fun write(header: CopyHeader, records: CopyRecords, protection: CopyProtection, output: OutputStream) {
        when (protection) {
            CopyProtection.Plain -> format.write(header, records, output::write)
            is RecoverySecret -> {
                val nonce = ByteArray(NONCE_BYTES).also(SecureRandom()::nextBytes)
                val start = encryptedMagic + ENVELOPE_VERSION.toByte() + nonce
                val cipher = protection.cipher(Cipher.ENCRYPT_MODE, nonce)
                cipher.updateAAD(start)
                output.write(start)
                format.write(header, records) { bytes, offset, length -> cipher.update(bytes, offset, length)?.let(output::write) }
                output.write(cipher.doFinal())
            }
        }
    }

    fun read(input: InputStream, secret: RecoverySecret? = null): RenkanCopy {
        val rows = mutableListOf<BackupRow>()
        val header = read(input, secret, visit = rows::add)
        return RenkanCopy(header, rows)
    }

    /**
     * Reads a copy, giving each checked row to [visit] as [RenkanFormat.read] does. A plain copy streams. An encrypted
     * copy is held in memory until its tag is checked, so it stays within [CopyLimits.encryptedTotal].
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
        if (version != ENVELOPE_VERSION) throw UnsupportedCopyVersion()
        if (secret == null) throw SecretRequired()
        val nonce = source.takeBytes(NONCE_BYTES)
        val cipher = secret.cipher(Cipher.DECRYPT_MODE, nonce)
        cipher.updateAAD(magic + ENVELOPE_VERSION.toByte() + nonce)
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

    private fun InputStream.ciphertext(): ByteArray {
        val bytes = ByteArrayOutputStream()
        val block = ByteArray(8192)
        val max = minOf(limits.encryptedTotal, Int.MAX_VALUE.toLong() - TAG_BYTES) + TAG_BYTES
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

    private fun InputStream.takeBytes(size: Int): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = read(bytes, offset, size - offset)
            if (n <= 0) throw InvalidCopy()
            offset += n
        }
        return bytes
    }
}
