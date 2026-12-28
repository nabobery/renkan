package app.renkan.source

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.nio.file.Path
import java.security.SecureRandom
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import org.junit.Assume.assumeTrue

/**
 * The real Security.framework, against a keychain file this test makes in a temporary folder and deletes. It never
 * reaches the login keychain or the search list, and runs only with `-Prenkan.realKeychain=true` on macOS.
 */
class MacKeychainKeyStoreRealTest {
    @Suppress("FunctionName")
    private interface TestSecurity : Library {
        fun SecKeychainCreate(pathName: String, passwordLength: Int, password: ByteArray, promptUser: Byte, initialAccess: Pointer?, keychain: PointerByReference): Int
        fun SecKeychainLock(keychain: Pointer): Int
        fun SecKeychainUnlock(keychain: Pointer, passwordLength: Int, password: ByteArray, usePassword: Byte): Int
        fun SecKeychainDelete(keychain: Pointer): Int
    }

    @Suppress("FunctionName")
    private interface TestCoreFoundation : Library {
        fun CFRelease(reference: Pointer)
    }

    private lateinit var folder: Path
    private lateinit var security: TestSecurity
    private var keychain: Pointer? = null
    private lateinit var path: String
    private val password = ByteArray(24).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }.encodeToByteArray()

    @BeforeTest
    fun createKeychain() {
        assumeTrue("Runs only with -Prenkan.realKeychain=true.", System.getProperty("renkan.realKeychain") == "true")
        assumeTrue("Needs macOS.", System.getProperty("os.name").orEmpty().startsWith("Mac"))
        folder = createTempDirectory("renkan-keychain")
        security = Native.load("Security", TestSecurity::class.java)
        val created = PointerByReference()
        val file = folder.toRealPath().resolve("test.keychain-db")
        val status = security.SecKeychainCreate(file.toString(), password.size, password, 0, null, created)
        assertEquals(0, status, "SecKeychainCreate")
        keychain = checkNotNull(created.value) { "SecKeychainCreate gave no keychain." }
        path = file.toRealPath().toString()
    }

    @AfterTest
    fun deleteKeychain() {
        try {
            keychain?.let {
                try {
                    assertEquals(0, security.SecKeychainDelete(it), "SecKeychainDelete")
                } finally {
                    Native.load("CoreFoundation", TestCoreFoundation::class.java).CFRelease(it)
                }
            }
        } finally {
            if (::folder.isInitialized) folder.toFile().deleteRecursively()
        }
    }

    /** The store, pointed at this test's keychain in place of the login keychain. */
    private fun store(account: String = "real-keychain-test") = MacKeychainKeyStore(account, SecurityKeychain({ path }))

    @Test
    fun keyIsMissingThenKeptAndNeverReplaced() {
        assertEquals(WrappingKeyLookup.Missing, store().load())
        val key = ByteArray(WrappingKeyLookup.KEY_BYTES).also(SecureRandom()::nextBytes)
        store().save(key)
        assertContentEquals(key, assertIs<WrappingKeyLookup.Present>(store().load()).key)
        val other = ByteArray(WrappingKeyLookup.KEY_BYTES).also(SecureRandom()::nextBytes)
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store().save(other) }.problem)
        assertContentEquals(key, assertIs<WrappingKeyLookup.Present>(store().load()).key)
    }

    @Test
    fun lockedKeychainIsLockedWithoutAPromptAndKeepsTheKey() {
        val key = ByteArray(WrappingKeyLookup.KEY_BYTES).also(SecureRandom()::nextBytes)
        store().save(key)
        assertEquals(0, security.SecKeychainLock(checkNotNull(keychain)))
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Locked), store().load())
        // Its attributes can be read while it is locked, so an item that was never made is still missing.
        assertEquals(WrappingKeyLookup.Missing, store("never-made").load())
        assertEquals(KeyStoreProblem.Locked, assertFailsWith<SourceSecretsUnavailableException> { store().save(ByteArray(WrappingKeyLookup.KEY_BYTES)) }.problem)
        assertEquals(0, security.SecKeychainUnlock(checkNotNull(keychain), password.size, password, 1))
        assertContentEquals(key, assertIs<WrappingKeyLookup.Present>(store().load()).key)
    }

    @Test
    fun pathWithNoKeychainIsUnavailable() {
        // Security.framework gives a handle for any path, so only the keychain's status tells that none is there.
        val nowhere = MacKeychainKeyStore("real-keychain-test", SecurityKeychain({ folder.toRealPath().resolve("none.keychain-db").toString() }))
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), nowhere.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { nowhere.save(ByteArray(WrappingKeyLookup.KEY_BYTES)) }.problem)
    }
}
