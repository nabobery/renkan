package app.renkan.backup

import app.renkan.library.storage.SnapshotLimits
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class RenkanFilesTest {
    private val limits = CopyLimits(4096, 256, SnapshotLimits(10, 1024))
    private val files = RenkanFiles(limits)
    private val copy = RenkanCopy(manual, listOf(seriesRow.copy(values = listOf("s", "Library private title", null))))
    private val key = RecoverySecret.generate()
    private fun write(protection: CopyProtection) = ByteArrayOutputStream().also { files.write(copy, protection, it) }.toByteArray()

    @Test
    fun unencryptedFileIsExactlyThePortableStream() {
        val bytes = write(CopyProtection.Plain)
        assertContentEquals(RenkanFormat(limits, ::JavaDecisionHash).bytesOf(copy), bytes)
        assertEquals(copy, files.read(bytes.inputStream()))
    }

    @Test
    fun opensOnANewDeviceWithOnlyTheExportedSecret() {
        val secret = key.export()
        val first = write(key)
        val second = write(key)
        assertFalse(first.contentEquals(second))
        assertFalse("Library private title" in first.decodeToString())
        assertFalse(secret in first.decodeToString() || secret in key.toString())
        assertNotEquals(key.export(), RecoverySecret.generate().export())
        assertEquals(copy, RenkanFiles(limits).read(first.inputStream(), RecoverySecret.parse(secret)))
        assertEquals(copy, files.read(second.inputStream(), key))
        assertFailsWith<SecretRequired> { files.read(first.inputStream()) }
        assertFailsWith<CopyAuthenticationFailed> { files.read(first.inputStream(), RecoverySecret.generate()) }
        assertFailsWith<IllegalArgumentException> { RecoverySecret.parse("password") }
    }

    @Test
    fun rejectsDamageAndRefusesToRetryInPlaintext() {
        val bytes = write(key)
        for (damaged in listOf(bytes + 1.toByte(), bytes.copyOf(bytes.size - 1), bytes.copyOf().apply { this[lastIndex]++ })) {
            assertFailsWith<CopyAuthenticationFailed> { files.read(damaged.inputStream(), key) }
        }
        val short = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                super.write(b, off, len)
                throw IOException()
            }
        }
        assertFailsWith<IOException> { files.write(copy, key, short) }
        assertFalse("RENKAN\r\n" in short.toByteArray().decodeToString())
        assertFalse("Library private title" in short.toByteArray().decodeToString())
        assertFailsWith<CopyTooLarge> {
            RenkanFiles(limits.copy(totalBytes = 200)).read(bytes.inputStream(), key)
        }
    }

    @Test
    fun anEncryptedCopyIsReadOnlyWithinItsOwnLimit() {
        val plain = write(CopyProtection.Plain)
        val encrypted = write(key)
        val tight = RenkanFiles(limits.copy(encryptedBytes = plain.size.toLong() - 1))
        assertEquals(copy, tight.read(plain.inputStream()))
        assertFailsWith<CopyTooLarge> { tight.read(encrypted.inputStream(), key) }
        assertEquals(copy, RenkanFiles(limits.copy(encryptedBytes = plain.size.toLong())).read(encrypted.inputStream(), key))
        assertEquals(200, limits.copy(totalBytes = 200, encryptedBytes = 300).encryptedTotal)
    }

    @Test
    fun anIncompleteEnvelopeIsDamagedAndANewerEnvelopeIsUnsupported() {
        val bytes = write(key)
        assertFailsWith<InvalidCopy> { files.read(bytes.copyOf(8).inputStream(), key) }
        assertFailsWith<UnsupportedCopyVersion> { files.read(bytes.copyOf().apply { this[8] = 2 }.inputStream(), key) }
        assertFailsWith<CopyAuthenticationFailed> { files.read(bytes.copyOf().apply { this[9]++ }.inputStream(), key) }
        assertFailsWith<InvalidCopy> { files.read(bytes.copyOf().apply { this[0]++ }.inputStream(), key) }
        assertFailsWith<CopyAuthenticationFailed> { files.read(bytes.copyOf(30).inputStream(), key) }
        assertFailsWith<IllegalArgumentException> { RecoverySecret.parse("A".repeat(42) + "B") }
    }
}
