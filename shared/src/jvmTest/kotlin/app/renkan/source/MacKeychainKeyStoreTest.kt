package app.renkan.source

import app.renkan.library.storage.SourceInstanceId
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking

/** The keychain's answers as the store reads them, through a binding that never reaches Security.framework. */
class MacKeychainKeyStoreTest {
    private class FakeKeychain : KeychainCalls, KeychainSession {
        var password: ByteArray? = null
        var findStatus: Int? = null
        var addStatus: Int? = null
        var failsToLink = false
        var unusable = false

        /** Whether the keychain is locked, or null when that can't be told. */
        var locked: Boolean? = false

        /** What lookups answer first, one each, before the kept [password] does. */
        val findAnswers = ArrayDeque<KeychainAnswer>()
        val calls = mutableListOf<String>()
        val names = mutableSetOf<Pair<String, String>>()

        /** Items added to the keychain. */
        var writes = 0

        override fun <T> session(use: (KeychainSession) -> T): T {
            if (failsToLink) throw UnsatisfiedLinkError("Security")
            if (unusable) throw KeychainUnusable()
            return use(this)
        }

        override fun find(service: String, account: String): KeychainAnswer {
            names += service to account
            calls += "find"
            findAnswers.removeFirstOrNull()?.let { return it }
            findStatus?.let { return KeychainAnswer(it) }
            return password?.let { KeychainAnswer(SUCCESS, it.copyOf()) } ?: KeychainAnswer(ITEM_NOT_FOUND)
        }

        override fun add(service: String, account: String, password: ByteArray): Int {
            names += service to account
            calls += "add"
            addStatus?.let { return it }
            if (this.password != null) return DUPLICATE_ITEM
            this.password = password.copyOf()
            writes++
            return SUCCESS
        }

        override fun isLocked(): Boolean? {
            calls += "locked"
            return locked
        }
    }

    private val temporary = mutableListOf<Path>()
    private val keychain = FakeKeychain()
    private val store = MacKeychainKeyStore("install", keychain)
    private val key = ByteArray(WrappingKeyLookup.KEY_BYTES) { it.toByte() }

    @AfterTest
    fun deleteFolders() = temporary.forEach { it.toFile().deleteRecursively() }

    @Test
    fun keyIsKeptAndComesBackUnderRenkansNames() {
        assertEquals(WrappingKeyLookup.Missing, store.load())
        store.save(key)
        assertContentEquals(key, assertIs<WrappingKeyLookup.Present>(store.load()).key)
        // A key that is there is never replaced, since every secret encrypted with it would be lost. It is used instead.
        assertContentEquals(key, store.save(ByteArray(WrappingKeyLookup.KEY_BYTES) { 7 }).key)
        assertContentEquals(key, assertIs<WrappingKeyLookup.Present>(store.load()).key)
        assertEquals(1, keychain.writes)
        assertEquals(setOf(MacKeychainKeyStore.SERVICE to "install"), keychain.names)
    }

    @Test
    fun statusesMapToTheThreeAnswers() {
        val expected = mapOf(
            ITEM_NOT_FOUND to WrappingKeyLookup.Missing,
            -25316 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Locked),
            -67869 to WrappingKeyLookup.Unavailable(KeyStoreProblem.Locked),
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
    fun itemThatHoldsNoKeyIsUnavailableAndNeverRepaired() {
        // The person removes it in Keychain Access; Renkan never changes an item it finds.
        keychain.password = ByteArray(16)
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        assertContentEquals(ByteArray(16), keychain.password)
        assertEquals(0, keychain.writes)
    }

    @Test
    fun itemFoundWithoutAPasswordIsUnavailableAndNeverRepaired() {
        val kept = ByteArray(WrappingKeyLookup.KEY_BYTES) { 9 }
        keychain.password = kept.copyOf()
        keychain.findAnswers += KeychainAnswer(SUCCESS, null)
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())

        // Its caller writes nothing either, since it was not told the key is gone.
        keychain.findAnswers += KeychainAnswer(SUCCESS, null)
        val secrets = DesktopSourceSecrets(Files.createTempDirectory("renkan-keychain-fake").also { temporary.add(it) }.resolve("secrets"), store)
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { runBlocking { secrets.write(SourceInstanceId(Uuid.random().toString()), "secret") } }.problem)

        keychain.findAnswers += KeychainAnswer(ITEM_NOT_FOUND)
        keychain.findAnswers += KeychainAnswer(SUCCESS, null)
        assertEquals(WrappingKeyLookup.Missing, store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        assertContentEquals(kept, keychain.password)
        assertEquals(0, keychain.writes)
    }

    @Test
    fun keyAnotherWriterKeptSinceTheLookupIsUsedAndNeverReplaced() {
        // Another Renkan kept a key since the lookup, which found none.
        val kept = ByteArray(WrappingKeyLookup.KEY_BYTES) { 9 }
        keychain.password = kept.copyOf()
        keychain.findAnswers += KeychainAnswer(ITEM_NOT_FOUND)
        assertEquals(WrappingKeyLookup.Missing, store.load())
        keychain.calls.clear()
        assertContentEquals(kept, store.save(key).key)
        assertEquals(listOf("add", "find"), keychain.calls)
        assertContentEquals(kept, keychain.password)
        assertEquals(0, keychain.writes)
    }

    @Test
    fun secretWrittenAfterAnotherWriterKeptItsKeyIsEncryptedWithThatKey() = runBlocking {
        val kept = ByteArray(WrappingKeyLookup.KEY_BYTES) { 9 }
        keychain.password = kept.copyOf()
        keychain.findAnswers += KeychainAnswer(ITEM_NOT_FOUND)
        val folder = Files.createTempDirectory("renkan-keychain-fake").also { temporary.add(it) }.resolve("secrets")
        val source = SourceInstanceId(Uuid.random().toString())
        DesktopSourceSecrets(folder, store).write(source, "secret")

        // Read by an instance that reads the other writer's key from the store.
        val reread = FakeKeychain().apply { password = kept.copyOf() }
        assertEquals("secret", DesktopSourceSecrets(folder, MacKeychainKeyStore("install", reread)).read(source))
        assertEquals(0, keychain.writes)
    }

    @Test
    fun answersALockedKeychainSharesWithARefusalAreToldApartByItsLockState() {
        val expected = mapOf(true to KeyStoreProblem.Locked, false to KeyStoreProblem.Denied, null to KeyStoreProblem.Unavailable)
        for ((locked, problem) in expected) {
            keychain.locked = locked
            for (status in listOf(-128, -25293, -25308, -25315)) {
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
        keychain.addStatus = -67869
        assertEquals(KeyStoreProblem.Locked, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        keychain.addStatus = -128
        assertEquals(KeyStoreProblem.Denied, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        // An item that is there to add over and then can't be read again is never changed.
        keychain.addStatus = DUPLICATE_ITEM
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        keychain.findAnswers += KeychainAnswer(-25316)
        assertEquals(KeyStoreProblem.Locked, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        assertEquals(0, keychain.writes)
    }

    @Test
    fun keychainThatCannotBeLoadedIsUnavailable() {
        keychain.failsToLink = true
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
    }

    /**
     * Security.framework as far as the store uses it: keychains kept at paths, one of them the default the person
     * chose, which they may change at any time.
     */
    private class FakeSecurity(paths: List<String>) : SecurityCalls {
        class Keychain(val path: String) {
            val items = mutableMapOf<String, ByteArray>()
        }

        val keychains = paths.associateWith(::Keychain)
        var default: Keychain = keychains.getValue(paths.first())

        /** What [path] answers for a keychain, when it is set. */
        var pathOf: (Keychain) -> String? = { it.path }

        /** Keychains a session opened and did not release yet. */
        var open = 0
        var adds = 0

        override fun interactionAllowed(): Byte = 1
        override fun setInteractionAllowed(allowed: Byte) = true

        /** Runs as a keychain is opened, before its handle is given back. */
        var onOpen: (String) -> Unit = {}

        override fun open(path: String): Any {
            onOpen(path)
            open++
            return keychains[path] ?: Keychain(path)
        }

        override fun path(keychain: Any) = pathOf(keychain as Keychain)

        override fun status(keychain: Any): Int? = if ((keychain as Keychain).path in keychains) 1 else null

        override fun find(keychain: Any, service: ByteArray, account: ByteArray): KeychainAnswer {
            val password = items(keychain)?.get(name(service, account)) ?: return KeychainAnswer(if (items(keychain) == null) -25294 else ITEM_NOT_FOUND)
            return KeychainAnswer(SUCCESS, password.copyOf())
        }

        override fun add(keychain: Any, service: ByteArray, account: ByteArray, password: ByteArray): Int {
            val items = items(keychain) ?: return -25294
            if (name(service, account) in items) return DUPLICATE_ITEM
            items[name(service, account)] = password.copyOf()
            adds++
            return SUCCESS
        }

        override fun release(keychain: Any) {
            open--
        }

        private fun items(keychain: Any) = keychains[(keychain as Keychain).path]?.items

        private fun name(service: ByteArray, account: ByteArray) = "${service.decodeToString()}/${account.decodeToString()}"
    }

    /** A home folder whose login keychain, and another the person may choose as the default, are files. */
    private fun home(): Pair<Path, List<String>> {
        val home = Files.createTempDirectory("renkan-keychain-home").also { temporary.add(it) }
        val folder = Files.createDirectories(home.resolve("Library/Keychains"))
        val paths = listOf("login.keychain-db", "other.keychain-db").map { Files.createFile(folder.resolve(it)).toRealPath().toString() }
        return home to paths
    }

    @Test
    fun keyStaysInTheLoginKeychainWhicheverKeychainIsTheDefault() {
        keyStaysInTheLoginKeychain(IDENTITY)
        // As the tests run on Windows, whose files have no `fileKey`.
        keyStaysInTheLoginKeychain { IDENTITY(WithoutFileKey(it)) }
    }

    private fun keyStaysInTheLoginKeychain(identify: FileIdentity) = runBlocking {
        val (home, paths) = home()
        val security = FakeSecurity(paths)
        val (login, other) = paths.map(security.keychains::getValue)
        fun secrets() = DesktopSourceSecrets(home.resolve("source-secrets"), MacKeychainKeyStore("install", SecurityKeychain({ loginKeychain(home, identify) }, security)))
        val one = SourceInstanceId(Uuid.random().toString())
        val two = SourceInstanceId(Uuid.random().toString())
        secrets().write(one, "first")
        val file = Files.list(home.resolve("source-secrets")).use { it.toList().single() }
        val before = Files.readAllBytes(file)

        security.default = other
        assertEquals("first", secrets().read(one))
        secrets().write(two, "second")
        security.default = login
        assertEquals("first", secrets().read(one))
        assertEquals("second", secrets().read(two))

        assertEquals(1, security.adds)
        assertEquals(1, login.items.size)
        assertEquals(emptyMap(), other.items)
        assertContentEquals(before, Files.readAllBytes(file))
        assertEquals(0, security.open)
    }

    @Test
    fun loginKeychainThatCannotBeConfirmedIsUnavailable() {
        val (home, paths) = home()
        val security = FakeSecurity(paths)
        val store = MacKeychainKeyStore("install", SecurityKeychain({ loginKeychain(home, IDENTITY) }, security))
        // Another keychain answering for the login keychain's path is not it.
        security.pathOf = { paths[1] }
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        security.pathOf = { it.path }

        // A login keychain file that Security.framework doesn't know as a keychain.
        val unknown = FakeSecurity(paths.drop(1)).apply { default = keychains.values.single() }
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), MacKeychainKeyStore("install", SecurityKeychain({ loginKeychain(home, IDENTITY) }, unknown)).load())

        // No login keychain at all.
        Files.delete(Path.of(paths[0]))
        assertNull(loginKeychain(home, IDENTITY))
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        assertEquals(0, security.adds + unknown.adds)
        assertEquals(0, security.open + unknown.open)
    }

    @Test
    fun loginKeychainThatIsALinkIsUnavailable() {
        val (home, paths) = home()
        val security = FakeSecurity(paths)
        val login = Path.of(paths[0])
        Files.delete(login)
        Files.createSymbolicLink(login, Path.of(paths[1]))
        assertNull(loginKeychain(home, IDENTITY))
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), MacKeychainKeyStore("install", SecurityKeychain({ loginKeychain(home, IDENTITY) }, security)).load())
        assertEquals(0, security.open)
    }

    @Test
    fun loginKeychainSwappedForALinkWhileItOpensIsUnavailable() {
        val (home, paths) = home()
        val security = FakeSecurity(paths)
        val login = Path.of(paths[0])
        security.onOpen = {
            Files.delete(login)
            Files.createSymbolicLink(login, Path.of(paths[1]))
        }
        val store = MacKeychainKeyStore("install", SecurityKeychain({ loginKeychain(home, IDENTITY) }, security))
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(0, security.adds)
        assertEquals(0, security.open)
    }

    @Test
    fun loginKeychainWhoseFileCannotBeToldApartIsUnavailable() {
        // As on Windows, whose files have no `fileKey`.
        val (home, paths) = home()
        val security = FakeSecurity(paths)
        assertNull(loginKeychain(home) { null })
        val store = MacKeychainKeyStore("install", SecurityKeychain({ loginKeychain(home) { null } }, security))
        assertEquals(WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable), store.load())
        assertEquals(KeyStoreProblem.Unavailable, assertFailsWith<SourceSecretsUnavailableException> { store.save(key) }.problem)
        assertEquals(0, security.adds)
        assertEquals(0, security.open)

        // The store's own choice tells files apart by `fileKey`, which macOS always has.
        val fileKey = Files.readAttributes(Path.of(paths[0]), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
        assertEquals(fileKey != null, loginKeychain(home) != null)
    }

    private class WithoutFileKey(attributes: BasicFileAttributes) : BasicFileAttributes by attributes {
        override fun fileKey(): Any? = null
    }

    private companion object {
        const val SUCCESS = 0
        const val ITEM_NOT_FOUND = -25300
        const val DUPLICATE_ITEM = -25299

        /** Windows has no `fileKey`, so these tests, which run there too, fall back to what every platform gives. */
        val IDENTITY: FileIdentity = { it.fileKey() ?: it.creationTime() }
    }
}
