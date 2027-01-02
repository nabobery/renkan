package app.renkan.backup

import app.renkan.library.storage.SnapshotLimits
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.cancellation.CancellationException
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
        assertFailsWith<CopyAuthenticationFailed> { files.read(frozenEncrypted.copyOf(30).inputStream(), frozenSecret) }
        fun changed(index: Int) = frozenEncrypted.copyOf().apply { this[index]++ }
        assertFailsWith<UnsupportedCopyVersion> { files.read(frozenEncrypted.copyOf().apply { this[8] = 3 }.inputStream()) }
        for (index in listOf(9, 20, frozenEncrypted.size - 16, frozenEncrypted.lastIndex)) {
            assertFailsWith<CopyAuthenticationFailed>("byte $index") { files.read(changed(index).inputStream(), frozenSecret) }
        }
    }

    @Test
    fun opensTheFrozenVersionTwoEnvelopeWithTheSameSecret() {
        // The same portable stream sealed independently with Node's hkdfSync and aes-256-gcm, salt 20..3f.
        val frozen = (
            "524e4b454e430d0a02202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f00000000000000" +
            "d8566ee5eff1d3d932c74664984cc386a30370e2fdf1dcdd6998bb600d5fb744f0e5bc06ef2028def65667bbd2cf03bb" +
            "751b0f0d4a70df15d791f6f92c3b3eb57debad9d4a2771924ecf7766d5382c19996b5d93f9ed4d0375304409761c657c" +
            "3ce97659e5cc909759ca0ab070098af851998b9bd591a6d3b6f3b5931484b2b3730f2d6738aa4d33ef82ebc3cb5f4116" +
            "5f5dbdef0b811a75768f034564c792ff3963ca9da6ad193402d983b8b886529d76fa24a83d45bf11943513a38f58fb19" +
            "1c2be823faafe0d8f9038c2eb66586f46f531c4b55c24476395cd8d4e720e63f09bfa8bf44e9e69b53"
        ).hexToByteArray()
        assertEquals(RenkanCopy(manual, listOf(seriesRow)), files.read(frozen.inputStream(), frozenSecret))
        val limited = RenkanFiles(limits.copy(encryptedBytes = 215))
        assertFailsWith<CopyTooLarge> { limited.read(frozenEncrypted.inputStream(), frozenSecret) }
        assertFailsWith<CopyTooLarge> { limited.read(frozen.inputStream(), frozenSecret) }
    }

    @Test
    fun exactAndPartialChunksCountOnlyPlainBytesAgainstTheLimit() {
        for (size in listOf(65535, 65536, 65537)) {
            val row = seriesRow.copy(values = listOf("s", "a".repeat(size - 213), null))
            val value = RenkanCopy(manual, listOf(row))
            val exact = CopyLimits(size.toLong(), 65536, SnapshotLimits(1, 65536))
            val codec = RenkanFiles(exact)
            val output = ByteArrayOutputStream()
            codec.write(value, key, output)
            val bytes = output.toByteArray()
            assertEquals(2, bytes[8].toInt())
            assertEquals(size + 49 + if (size > 65536) 32 else 16, bytes.size)
            assertEquals(value, codec.read(bytes.inputStream(), key))
            val smaller = RenkanFiles(exact.copy(encryptedBytes = size - 1L))
            assertFailsWith<CopyTooLarge> { smaller.read(bytes.inputStream(), key) }
            output.reset()
            assertFailsWith<CopyTooLarge> { smaller.write(value, key, output) }
            assertEquals(0, output.size())
        }
    }

    @Test
    fun eachChunkMustAuthenticateInPlaceAndTheLastMustEndTheFile() {
        val codec = RenkanFiles(CopyLimits(300_000, 65536, SnapshotLimits(4, 300_000)))
        val value = RenkanCopy(manual, List(4) { seriesRow.copy(values = listOf("s$it", "a".repeat(50000), null)) })
        fun encrypted() = ByteArrayOutputStream().apply { codec.write(value, key, this) }.toByteArray()
        val bytes = encrypted()
        val first = 49
        val second = first + 65536 + 16
        val third = second + 65536 + 16
        val fourth = third + 65536 + 16
        val secondNonce = "000000000000000000000100".hexToByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key.fileKey(bytes.copyOfRange(9, 41)), GCMParameterSpec(128, secondNonce))
        cipher.updateAAD(bytes, 0, first)
        val portable = ByteArrayOutputStream().apply { codec.write(value, CopyProtection.Plain, this) }.toByteArray()
        assertContentEquals(portable.copyOfRange(65536, 2 * 65536), cipher.doFinal(bytes, second, third - second))

        val input = bytes.inputStream()
        var visited = 0
        codec.read(input, key) {
            if (visited++ == 0) assertEquals(bytes.size - second, input.available())
        }
        assertEquals(4, visited)
        fun rejected(changed: ByteArray, rows: Int) {
            var seen = 0
            assertFailsWith<CopyAuthenticationFailed> { codec.read(changed.inputStream(), key) { seen++ } }
            assertEquals(rows, seen)
        }
        for (i in listOf(9, 48, first, second - 1)) rejected(bytes.copyOf().apply { this[i]-- }, 0)
        rejected(bytes.copyOf().apply { this[second]++ }, 1)
        rejected(bytes.copyOf().apply { bytes.copyInto(this, second, first, second) }, 1)
        rejected(bytes.copyOf().apply { encrypted().copyInto(this, second, second, third) }, 1)
        rejected(bytes.copyOf().apply {
            bytes.copyInto(this, second, third, fourth)
            bytes.copyInto(this, third, second, third)
        }, 1)
        rejected(bytes.copyOfRange(0, second) + bytes.copyOfRange(third, bytes.size), 1)
        rejected(bytes.copyOf(fourth), 3)
        rejected(bytes.copyOf(bytes.lastIndex), 3)
        rejected(bytes.copyOf().apply { this[lastIndex]++ }, 3)
        assertFailsWith<CopyAuthenticationFailed> { codec.read((bytes + bytes).inputStream(), key) }
        val shortReads = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(31, len))
        }
        assertEquals(value, codec.read(shortReads, key))
        val cancelled = bytes.inputStream()
        var stop = false
        assertFailsWith<CancellationException> {
            codec.read(cancelled, key, active = { if (stop) throw CancellationException() }) { stop = true }
        }
        assertEquals(bytes.size - second, cancelled.available())
    }

    @Test
    fun rejectsInvalidOrExcessiveLengthsBeforeReadingTheFirstChunk() {
        val bytes = write(key)
        for (length in listOf(0L, -1L, Long.MAX_VALUE)) {
            ByteBuffer.wrap(bytes).putLong(41, length)
            val stream = bytes.inputStream()
            if (length > limits.totalBytes) {
                assertFailsWith<CopyTooLarge> { files.read(stream, key) }
            } else {
                assertFailsWith<InvalidCopy> { files.read(stream, key) }
            }
            assertEquals(bytes.size - 49, stream.available())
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
        assertFailsWith<UnsupportedCopyVersion> { files.read(bytes.copyOf().apply { this[8] = 3 }.inputStream()) }
        assertFailsWith<CopyAuthenticationFailed> { files.read(bytes.copyOf().apply { this[9]++ }.inputStream(), key) }
        assertFailsWith<InvalidCopy> { files.read(bytes.copyOf().apply { this[0]++ }.inputStream(), key) }
        assertFailsWith<InvalidCopy> { files.read(bytes.copyOf(30).inputStream(), key) }
        assertFailsWith<IllegalArgumentException> { RecoverySecret.parse("A".repeat(42) + "B") }
    }
}
