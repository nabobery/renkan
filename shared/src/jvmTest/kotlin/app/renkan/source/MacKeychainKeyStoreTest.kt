package app.renkan.source

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** The keychain's answers as the store reads them, through a binding that never reaches Security.framework. */
class MacKeychainKeyStoreTest {
    private class FakeKeychain : KeychainCalls {
        var password: ByteArray? = null
        var findStatus: Int? = null
        var addStatus: Int? = null
        var replaceStatus: Int? = null
        var failsToLink = false
        val calls = mutableListOf<String>()
        val names = mutableSetOf<Pair<String, String>>()

        override fun find(service: String, account: String): KeychainAnswer {
            names += service to account
            calls += "find"
            if (failsToLink) throw UnsatisfiedLinkError("Security")
            findStatus?.let { return KeychainAnswer(it) }
            return password?.let { KeychainAnswer(SUCCESS, it.copyOf()) } ?: KeychainAnswer(ITEM_NOT_FOUND)
        }

        override fun add(service: String, account: String, password: ByteArray): Int {
            names += service to account
            calls += "add"
            if (failsToLink) throw UnsatisfiedLinkError("Security")
            addStatus?.let { return it }
            if (this.password != null) return DUPLICATE_ITEM
            this.password = password.copyOf()
            return SUCCESS
        }

        override fun replace(service: String, account: String, password: ByteArray): Int {
            names += service to account
            calls += "replace"
            if (failsToLink) throw UnsatisfiedLinkError("Security")
            replaceStatus?.let { return it }
            if (this.password == null) return ITEM_NOT_FOUND
            this.password = password.copyOf()
            return SUCCESS
        }
    }

    private val keychain = FakeKeychain()
    private val store = MacKeychainKeyStore("install", keychain)
    private val key = ByteArray(WrappingKeyLookup.KEY_BYTES) { it.toByte() }

    @Test
    fun keyIsKeptAndComesBackUnderRenkansNames() {
        assertEquals(WrappingKeyLookup.Missing, store.load())
        store.save(key)
        assertContentEquals(key, assertIs<WrappingKeyLookup.Present>(store.load()).key)
        val other = ByteArray(WrappingKeyLookup.KEY_BYTES) { 7 }
        store.save(other)
        assertContentEquals(other, assertIs<WrappingKeyLookup.Present>(store.load()).key)
        assertEquals(setOf(MacKeychainKeyStore.SERVICE to "install"), keychain.names)
    }

    @Test
    fun statusesMapToTheThreeAnswers() {
        val expected = mapOf(
            ITEM_NOT_FOUND to WrappingKeyLookup.Missing,
            -25308 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Locked),
            -25315 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Locked),
            -25316 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Locked),
            -67869 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Locked),
            -25293 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied),
            -128 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied),
            -25243 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied),
            -60005 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied),
            -60006 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied),
            -34018 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied),
            -61 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Denied),
            -25291 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable),
            -25294 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable),
            -25307 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable),
            -50 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable),
            12345 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable),
        )
        for ((status, answer) in expected) {
            keychain.findStatus = status
            assertEquals(answer, store.load(), "status $status")
        }
    }

    @Test
    fun keyOfAnotherLengthIsMissingAndIsReplacedInPlace() {
        keychain.password = ByteArray(16)
        assertEquals(WrappingKeyLookup.Missing, store.load())
        store.save(key)
        assertContentEquals(key, keychain.password)
        assertEquals(listOf("find", "add", "replace"), keychain.calls)
    }

    @Test
    fun saveThatTheKeychainRefusesThrowsAndNeverReadsAsMissing() {
        keychain.addStatus = -25308
        assertEquals(KeyStoreProblem.Locked, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        keychain.addStatus = -128
        assertEquals(KeyStoreProblem.Denied, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        // An item that is there to add over and gone to replace cannot be told apart from a failing store.
        keychain.addStatus = DUPLICATE_ITEM
        keychain.replaceStatus = ITEM_NOT_FOUND
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
    }

    @Test
    fun keychainThatCannotBeLoadedIsUnavailable() {
        keychain.failsToLink = true
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
    }

    private companion object {
        const val SUCCESS = 0
        const val ITEM_NOT_FOUND = -25300
        const val DUPLICATE_ITEM = -25299
    }
}
