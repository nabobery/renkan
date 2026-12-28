package app.renkan.source

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The keychain's answers as the store reads them, through a binding that never reaches Security.framework. */
class MacKeychainKeyStoreTest {
    private class FakeKeychain : KeychainCalls {
        var password: ByteArray? = null
        var findStatus: Int? = null
        var addStatus: Int? = null
        var replaceStatus: Int? = null
        var failsToLink = false
        var unusable = false

        /** Whether the keychain is locked, or null when that can't be told. */
        var locked: Boolean? = false

        /** What lookups answer first, one each, before the kept [password] does. */
        val findAnswers = ArrayDeque<KeychainAnswer>()
        val calls = mutableListOf<String>()
        val names = mutableSetOf<Pair<String, String>>()

        override fun find(service: String, account: String): KeychainAnswer {
            names += service to account
            calls += "find"
            if (failsToLink) throw UnsatisfiedLinkError("Security")
            if (unusable) throw KeychainUnusable()
            findAnswers.removeFirstOrNull()?.let { return it }
            findStatus?.let { return KeychainAnswer(it) }
            return password?.let { KeychainAnswer(SUCCESS, it.copyOf()) } ?: KeychainAnswer(ITEM_NOT_FOUND)
        }

        override fun add(service: String, account: String, password: ByteArray): Int {
            names += service to account
            calls += "add"
            if (failsToLink) throw UnsatisfiedLinkError("Security")
            if (unusable) throw KeychainUnusable()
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

        override fun isLocked(): Boolean? {
            calls += "locked"
            return locked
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
        // A key that is there is never replaced, since every secret encrypted with it would be lost.
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(ByteArray(WrappingKeyLookup.KEY_BYTES) { 7 }) }.problem)
        assertContentEquals(key, assertIs<WrappingKeyLookup.Present>(store.load()).key)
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
        assertEquals(listOf("find", "add", "find", "replace"), keychain.calls)
    }

    @Test
    fun itemFoundOnlyWhenAddingIsNeverReplacedWhileItHoldsAKey() {
        // A keychain the lookup skipped, as Apple's search does for one it can't search, holds a key all along.
        val kept = ByteArray(WrappingKeyLookup.KEY_BYTES) { 9 }
        keychain.password = kept.copyOf()
        keychain.findAnswers += KeychainAnswer(ITEM_NOT_FOUND)
        assertEquals(WrappingKeyLookup.Missing, store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        assertContentEquals(kept, keychain.password)
        assertEquals(listOf("find", "add", "find"), keychain.calls)

        keychain.calls.clear()
        keychain.findAnswers += KeychainAnswer(-25308)
        assertEquals(KeyStoreProblem.Locked, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        keychain.findAnswers += KeychainAnswer(ITEM_NOT_FOUND)
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        assertContentEquals(kept, keychain.password)
        assertTrue("replace" !in keychain.calls)
    }

    @Test
    fun answersALockedKeychainSharesWithARefusalAreToldApartByItsLockState() {
        val expected = mapOf(true to KeyStoreProblem.Locked, false to KeyStoreProblem.Denied, null to KeyStoreProblem.Unavailable)
        for ((locked, problem) in expected) {
            keychain.locked = locked
            for (status in listOf(-128, -25293)) {
                keychain.findStatus = status
                assertEquals(WrappingKeyLookup.Unavailable(problem), store.load(), "find $status, locked $locked")
                keychain.addStatus = status
                assertEquals(problem, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem, "add $status, locked $locked")
            }
        }
    }

    @Test
    fun keychainWhosePromptsCannotBeTurnedOffIsUnavailable() {
        keychain.unusable = true
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
    }

    @Test
    fun interactionIsTurnedOffForTheCallAndBackAfterOrTheCallIsRefused() {
        val writes = mutableListOf<Byte>()
        var ran = 0
        assertEquals("done", withInteractionOff(read = { 1 }, write = { writes += it; true }) { ran++; "done" })
        assertEquals(listOf<Byte>(0, 1), writes)

        // An unknown setting is never changed, since it could not be put back.
        writes.clear()
        assertFailsWith<KeychainUnusable> { withInteractionOff(read = { null }, write = { writes += it; true }) { ran++ } }
        assertEquals(emptyList(), writes)
        assertFailsWith<KeychainUnusable> { withInteractionOff(read = { 1 }, write = { writes += it; false }) { ran++ } }
        assertEquals(listOf<Byte>(0), writes)
        assertEquals(1, ran)

        // A setting that could not be put back fails the call, also after it ran.
        writes.clear()
        assertFailsWith<KeychainUnusable> { withInteractionOff(read = { 1 }, write = { writes += it; it == 0.toByte() }) { ran++ } }
        assertEquals(listOf<Byte>(0, 1), writes)
        assertEquals(2, ran)

        writes.clear()
        assertFailsWith<IllegalStateException> { withInteractionOff(read = { 1 }, write = { writes += it; true }) { error("failed") } }
        assertEquals(listOf<Byte>(0, 1), writes)
    }

    @Test
    fun saveThatTheKeychainRefusesThrowsAndNeverReadsAsMissing() {
        keychain.addStatus = -25308
        assertEquals(KeyStoreProblem.Locked, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        keychain.addStatus = -128
        assertEquals(KeyStoreProblem.Denied, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        // An item that is there to add over and gone to replace cannot be told apart from a failing store.
        keychain.password = ByteArray(16)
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
