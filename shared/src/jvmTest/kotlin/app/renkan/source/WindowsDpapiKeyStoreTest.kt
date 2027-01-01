package app.renkan.source

import app.renkan.backup.DataProtection
import app.renkan.backup.DpapiFailure
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** DPAPI's answers as the store reads them, through a binding that never reaches Windows. Real runs are checked on Windows. */
class WindowsDpapiKeyStoreTest {
    private class FakeDpapi : DataProtection {
        override var available = true
        var unprotectFailure: Int? = null
        var protectFailure: Int? = null
        var unprotected: ByteArray? = null
        val entropies = mutableListOf<String>()

        override fun protect(plain: ByteArray, entropy: ByteArray): ByteArray {
            entropies += entropy.decodeToString()
            protectFailure?.let { throw DpapiFailure(it) }
            return SEAL + plain.reversedArray()
        }

        override fun unprotect(sealed: ByteArray, entropy: ByteArray): ByteArray {
            entropies += entropy.decodeToString()
            unprotectFailure?.let { throw DpapiFailure(it) }
            unprotected?.let { return it.copyOf() }
            return sealed.copyOfRange(SEAL.size, sealed.size).reversedArray()
        }
    }

    private val folder: Path = createTempDirectory("renkan-dpapi")
    private val file = folder.resolve("source-secrets.key")
    private val dpapi = FakeDpapi()
    private val store = WindowsDpapiKeyStore(file, dpapi)
    private val key = ByteArray(WrappingKeyLookup.KEY_BYTES) { (it + 1).toByte() }

    @AfterTest
    fun cleanUp() {
        folder.toFile().deleteRecursively()
    }

    @Test
    fun keyIsSealedForThisUserAndComesBack() {
        assertEquals(WrappingKeyLookup.Missing, store.load())
        store.save(key)
        val sealed = file.readBytes()
        assertFalse(sealed.toList().windowed(key.size).any { it == key.toList() }, "The file holds the key unsealed.")
        assertContentEquals(key, assertIs<WrappingKeyLookup.Present>(store.load()).key)
        assertEquals(setOf("Renkan source secrets wrapping key"), dpapi.entropies.toSet())
        assertEquals(listOf(file.fileName.toString()), Files.list(folder).use { files -> files.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun errorsMapToTheirAnswers() {
        store.save(key)
        val expected = mapOf(
            13 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable),
            0x80090005.toInt() to WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable),
            5 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied),
            1223 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied),
            // NTE_BAD_KEY_STATE: DPAPI can't unlock the user's master key, as after a password reset.
            0x8009000B.toInt() to WrappingKeyLookup.Unavailable(KeyStoreProblem.Unreadable),
            87 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable),
        )
        for ((code, answer) in expected) {
            dpapi.unprotectFailure = code
            assertEquals(answer, store.load(), "code $code")
        }
    }

    @Test
    fun keyOfAnotherLengthOrADamagedFileIsUnavailable() {
        store.save(key)
        dpapi.unprotected = ByteArray(16)
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        dpapi.unprotected = null
        file.writeBytes(ByteArray(WindowsDpapiKeyStore.MAX_SEALED_BYTES + 1))
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        file.writeBytes(ByteArray(0))
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
    }

    @Test
    fun storeThatCannotAnswerIsUnavailableAndChangesNothing() {
        store.save(key)
        val before = file.readBytes()
        dpapi.protectFailure = 5
        assertEquals(KeyStoreProblem.Denied, assertFailsWith<SourceSecretsUnavailableException> { store.save(ByteArray(WrappingKeyLookup.KEY_BYTES)) }.problem)
        dpapi.protectFailure = 13
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(ByteArray(WrappingKeyLookup.KEY_BYTES)) }.problem)
        assertContentEquals(before, file.readBytes())

        dpapi.available = false
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
    }

    @Test
    fun keyAnotherWriterKeptIsUsedAndNeverReplaced() {
        store.save(key)
        val before = file.readBytes()
        val proposed = ByteArray(WrappingKeyLookup.KEY_BYTES) { 7 }
        assertContentEquals(key, store.save(proposed).key)
        assertContentEquals(key, assertIs<WrappingKeyLookup.Present>(store.load()).key)
        assertContentEquals(before, file.readBytes())
        assertEquals(listOf(file.fileName.toString()), files())
    }

    @Test
    fun keptFileThatHoldsNoKeyIsNeverReplaced() {
        val damaged = mapOf(
            "a shorter key" to (SEAL + ByteArray(16)),
            "an empty file" to ByteArray(0),
            "a file too large" to ByteArray(WindowsDpapiKeyStore.MAX_SEALED_BYTES + 1),
        )
        for ((what, bytes) in damaged) {
            file.writeBytes(bytes)
            assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException>(what) { store.save(key) }.problem, what)
            assertContentEquals(bytes, file.readBytes(), what)
            assertEquals(listOf(file.fileName.toString()), files(), what)
        }

        val sealed = SEAL + ByteArray(WrappingKeyLookup.KEY_BYTES) { 9 }
        file.writeBytes(sealed)
        for ((code, problem) in mapOf(13 to KeyStoreProblem.Unavailable, 5 to KeyStoreProblem.Denied, 87 to KeyStoreProblem.Unavailable, 0x8009000B.toInt() to KeyStoreProblem.Unreadable)) {
            dpapi.unprotectFailure = code
            assertEquals(problem, assertFailsWith<SourceSecretsUnavailableException>("code $code") { store.save(key) }.problem, "code $code")
            assertContentEquals(sealed, file.readBytes(), "code $code")
            assertEquals(listOf(file.fileName.toString()), files(), "code $code")
        }
    }

    private fun files(): List<String> = Files.list(folder).use { files -> files.map { it.fileName.toString() }.toList() }

    @Test
    fun somethingOtherThanAFileWhereTheKeyGoesIsUnavailable() {
        Files.createDirectories(file)
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        assertTrue(Files.isDirectory(file))
    }

    private companion object {
        val SEAL = "sealed:".encodeToByteArray()
    }
}
