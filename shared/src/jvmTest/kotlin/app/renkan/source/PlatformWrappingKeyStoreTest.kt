package app.renkan.source

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/** Which store each system gets. Picking one reaches no store. */
class PlatformWrappingKeyStoreTest {
    private val folder = Path.of("data", "source-secrets").toAbsolutePath()

    @Test
    fun macGetsTheKeychainUnderANameOfThisInstall() {
        val store = assertIs<MacKeychainKeyStore>(platformWrappingKeyStore(folder, "Mac OS X"))
        assertEquals(store.account, assertIs<MacKeychainKeyStore>(platformWrappingKeyStore(folder, "Mac OS X")).account)
        assertEquals(store.account, assertIs<MacKeychainKeyStore>(platformWrappingKeyStore(folder.resolve("..").resolve("source-secrets"), "Mac OS X")).account)
        val other = assertIs<MacKeychainKeyStore>(platformWrappingKeyStore(Path.of("other", "source-secrets").toAbsolutePath(), "Mac OS X"))
        assertNotEquals(store.account, other.account)
        assertEquals(64, store.account.length)
    }

    @Test
    fun windowsGetsDpapiBesideTheFolder() {
        val store = assertIs<WindowsDpapiKeyStore>(platformWrappingKeyStore(folder, "Windows 11"))
        assertEquals(folder.resolveSibling("source-secrets.key"), store.file)
    }

    @Test
    fun otherSystemsHaveNoStore() {
        for (os in listOf("Linux", "FreeBSD", "")) {
            val store = platformWrappingKeyStore(folder, os)
            assertSame(NoWrappingKeyStore, store)
            assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
            assertFailsWith<SourceSecretsUnavailableException> { store.save(ByteArray(WrappingKeyLookup.KEY_BYTES)) }
        }
    }
}
