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

    /**
     * Version 1 of the encrypted envelope, recorded once: the marker, the version, the nonce `a0` to `ab`, then the
     * frozen version 1 copy of `RenkanCompatibilityTest` sealed with AES-GCM under [frozenSecret]. These bytes are
     * frozen. Never regenerate them, since copies people already hold must keep opening.
     */
    private val frozenEncrypted = (
        "524e4b454e430d0a01" +
        "a0a1a2a3a4a5a6a7a8a9aaab" +
        "b45d326604850fb5626587d2077bc2dd74a95f179abe48679003288980548afe2d89b800af23533d5f9104c8097bf0f9" +
        "471b45aefe7c1a7e415e0bc2a47085b1b4bc856f30a5e4e0f4e2ff188fceccbacd0baba4c5c1997aee753e9ab19a4d94" +
        "8f842bab03ae8f9b9edb06508588ed28245061aede359b3c2fcfdea4b455f24dc511b07fd34280173759fe8b124a91d6" +
        "88d9ad6bbed0fa8cfdcdbdf5afc7342bc6181fb1b66a4016820a2b226fd2b6e17726fd980266ae09b12a77f629ac6322" +
        "96decb0f21165e256b8ea1b6bf8764df45589d0c63581d8b65f2b97cd8601e8a4a19bc48aeca9048"
    ).hexToByteArray()
    private val frozenSecret = RecoverySecret.parse("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")

    @Test
    fun opensTheFrozenVersionOneEnvelopeAndRefusesItChanged() {
        assertEquals(RenkanCopy(manual, listOf(seriesRow)), files.read(frozenEncrypted.inputStream(), frozenSecret))
        assertFailsWith<SecretRequired> { files.read(frozenEncrypted.inputStream()) }
        assertFailsWith<CopyAuthenticationFailed> { files.read(frozenEncrypted.inputStream(), RecoverySecret.generate()) }
        fun changed(index: Int) = frozenEncrypted.copyOf().apply { this[index]++ }
        assertFailsWith<UnsupportedCopyVersion> { files.read(changed(8).inputStream(), frozenSecret) }
        for (index in listOf(9, 20, frozenEncrypted.size - 16, frozenEncrypted.lastIndex)) {
            assertFailsWith<CopyAuthenticationFailed>("byte $index") { files.read(changed(index).inputStream(), frozenSecret) }
        }
    }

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
