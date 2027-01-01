package app.renkan.source

import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import app.renkan.testing.Gate
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class DesktopSourceSecretsTest {
    private val directory: Path = Files.createTempDirectory("source-secrets").resolve("secrets")
    private val store = MemoryWrappingKeyStore()
    private val one = SourceInstanceId(Uuid.random().toString())
    private val two = SourceInstanceId(Uuid.random().toString())

    private fun secrets() = DesktopSourceSecrets(directory, store)

    private fun files(): List<Path> = if (Files.exists(directory)) directory.listDirectoryEntries().sortedBy { it.name } else emptyList()

    /** The one file [write] adds for its source. */
    private suspend fun fileWritten(write: suspend () -> Unit): Path {
        val before = files().toSet()
        write()
        return (files() - before).single()
    }

    @AfterTest
    fun deleteFiles() {
        directory.parent.toFile().deleteRecursively()
    }

    @Test
    fun theLargestServerKeyAndSiteCookiesComeBackWholeAfterARestart() = runBlocking {
        val key = ServerKey((0 until 64 * 1024).map { '!' + it % ('~' - '!' + 1) }.joinToString(""), AccountToken.random()).encode()
        val sites = (0 until 64).map { SiteOrigin.of("https://site$it.${"a".repeat(60)}.${"b".repeat(60)}.example")!! }
        val cookies = SiteCookies.signedIn(sites.associateWith { site -> (0 until 64).joinToString("; ") { "c$it=${site.address.takeLast(8)}${"v".repeat(200)}" } })
        val token = AccountToken.random()
        val encoded = cookies.encode(token)
        assertTrue(encoded.count { it == '\n' } > 64 && encoded.length > SiteCookies.MAX_CHARS, "The cookies fill what one source may keep.")

        secrets().write(one, key)
        secrets().write(two, encoded)

        assertEquals(key, secrets().read(one))
        assertEquals(SiteCookies.Stored(cookies, token), SiteCookies.decodeStored(secrets().read(two)!!))
        assertEquals(1, store.saves.get(), "One install has one key.")
    }

    @Test
    fun filesSwappedBetweenTwoSourcesReadAsNone() = runBlocking {
        val secrets = secrets()
        val first = fileWritten { secrets.write(one, "secret of one") }
        val second = fileWritten { secrets.write(two, "secret of two") }
        val held = first.resolveSibling("held")
        Files.move(first, held)
        Files.move(second, first)
        Files.move(held, second)

        assertNull(secrets().read(one))
        assertNull(secrets().read(two))
    }

    @Test
    fun aFileCopiedToAnotherSourceServesOnlyItsOwn() = runBlocking {
        val secrets = secrets()
        val first = fileWritten { secrets.write(one, "secret of one") }
        val second = fileWritten { secrets.write(two, "secret of two") }
        Files.copy(first, second, REPLACE_EXISTING)

        assertEquals("secret of one", secrets().read(one))
        assertNull(secrets().read(two))
    }

    @Test
    fun twoProfilesOfOneSiteAndIdsThatDifferOnlyInCaseKeepTheirOwnSecrets() = runBlocking {
        // Two profiles of one site are two configured sources, each with an ID the library made.
        val profiles = List(2) { SourceInstanceId(Uuid.random().toString()) }
        val cased = listOf(SourceInstanceId("Source"), SourceInstanceId("source"))
        val ids = profiles + cased
        val secrets = secrets()
        for (id in ids) secrets.write(id, "secret of ${id.value}")
        assertEquals(ids.size, files().size, "A folder that ignores case keeps each apart too.")

        secrets.delete(ids.first())
        for (id in ids.drop(1)) assertEquals("secret of ${id.value}", secrets().read(id))
        assertNull(secrets().read(ids.first()))
    }

    @Test
    fun aSignOutDuringARenewalWaitsForItAndWins() = runBlocking {
        val secrets = secrets()
        val loading = CountDownLatch(1)
        val release = Gate("the renewal's key")
        store.loading = {
            loading.countDown()
            release.pass(10.seconds)
        }
        val renewal = launch(Dispatchers.Default) { secrets.write(one, "renewed") }
        try {
            assertTrue(loading.await(10, TimeUnit.SECONDS))
            // Already on the dispatcher access() switches to, the sign-out reaches the lock the renewal holds before launch returns.
            val signOut = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { secrets.delete(one) }
            delay(200)
            assertFalse(signOut.isCompleted, "The sign-out waits for the renewal that began first.")

            store.loading = {}
            release.open()
            renewal.join()
            signOut.join()
        } finally {
            store.loading = {}
            release.release()
        }
        assertNull(secrets.read(one))
        assertNull(secrets().read(one))
        assertEquals(emptyList(), files())
    }

    @Test
    fun renewalsRacingSignOutsLeaveOneWholeAnswer() = runBlocking {
        val secrets = secrets()
        val written = (0 until 100).map { "renewal $it" }
        (0 until 200).map { step ->
            async(Dispatchers.Default) { if (step % 2 == 0) secrets.write(one, written[step / 2]) else secrets.delete(one) }
        }.awaitAll()

        val left = secrets.read(one)
        assertTrue(left == null || left in written)
        assertEquals(left, secrets().read(one))
        assertTrue(files().none { it.name.endsWith(".new") })
        assertTrue(files().size <= 1)
    }

    @Test
    fun aSaveCutShortKeepsTheSecretBeforeIt() = runBlocking {
        val file = fileWritten { secrets().write(one, "first") }
        val unfinished = file.resolveSibling("${file.name}.new")
        unfinished.writeBytes(file.readBytes().copyOf(7))

        assertEquals("first", secrets().read(one))
        secrets().write(one, "second")
        assertEquals("second", secrets().read(one))
        assertFalse(Files.exists(unfinished))

        unfinished.writeBytes(ByteArray(3))
        secrets().delete(one)
        assertEquals(emptyList(), files())
    }

    @Test
    fun aDamagedOrForeignFileHoldsNoSecret() = runBlocking {
        val file = fileWritten { secrets().write(one, "secret") }
        val whole = file.readBytes()

        file.writeBytes(whole.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() })
        assertNull(secrets().read(one))
        file.writeBytes(whole.copyOf().also { it[4] = (it[4] + 1).toByte() })
        assertNull(secrets().read(one), "A format this version does not know.")
        file.writeBytes(ByteArray(3))
        assertNull(secrets().read(one))
        file.writeBytes(ByteArray(DesktopSourceSecrets.MAX_SECRET_BYTES + 1024))
        assertNull(secrets().read(one))

        file.writeBytes(whole)
        assertEquals("secret", secrets().read(one))
    }

    @Test
    fun aLockedRefusedOrUnreachableStoreFailsAndKeepsTheFile() = runBlocking {
        val file = fileWritten { secrets().write(one, "secret") }
        val kept = file.readBytes()
        for (problem in KeyStoreProblem.entries) {
            store.problem = problem
            val read = assertFailsWith<SourceSecretsUnavailableException> { secrets().read(one) }
            assertEquals(problem, read.problem)
            assertIs<IOException>(read)
            assertEquals(problem, assertFailsWith<SourceSecretsUnavailableException> { secrets().write(one, "other") }.problem)
            assertContentEquals(kept, file.readBytes())
            assertEquals(listOf(file), files())

            store.problem = null
            assertEquals("secret", secrets().read(one))
        }
    }

    @Test
    fun aStoreThatCannotSayNeverGetsANewKey() = runBlocking {
        store.problem = KeyStoreProblem.Locked
        assertFailsWith<SourceSecretsUnavailableException> { secrets().write(one, "secret") }
        assertEquals(0, store.saves.get(), "A key it may hold is never replaced.")
        assertEquals(emptyList(), files())
    }

    @Test
    fun aCheckAsksTheStoreEvenWithNoSecretFileAndTellsItsAnswersApart() = runBlocking {
        val secrets = secrets()
        store.problem = KeyStoreProblem.Unreadable
        assertNull(secrets.read(one), "A source with no file reads as none without asking the store.")
        assertEquals(0, store.loads.get())
        for (problem in KeyStoreProblem.entries) {
            store.problem = problem
            assertEquals(KeyStoreCheck.Waiting(problem), secrets.checkKeyStore())
        }
        assertEquals(KeyStoreProblem.entries.size, store.loads.get(), "Each check asks the store once.")

        store.problem = null
        assertEquals(KeyStoreCheck.NoKey, secrets.checkKeyStore())
        assertEquals(0, store.saves.get(), "A check never makes a key.")
        assertEquals(emptyList(), files())
    }

    @Test
    fun aCheckKeepsTheKeyItFindsAndChangesNoFile() = runBlocking {
        val file = fileWritten { secrets().write(one, "secret") }
        val kept = file.readBytes()
        val secrets = secrets()
        store.problem = KeyStoreProblem.Unreadable
        assertEquals(KeyStoreCheck.Waiting(KeyStoreProblem.Unreadable), secrets.checkKeyStore())
        assertEquals(KeyStoreProblem.Unreadable, assertFailsWith<SourceSecretsUnavailableException> { secrets.read(one) }.problem)

        store.problem = null
        val loads = store.loads.get()
        assertEquals(KeyStoreCheck.Ready, secrets.checkKeyStore())
        store.problem = KeyStoreProblem.Unreadable
        assertEquals(KeyStoreCheck.Ready, secrets.checkKeyStore(), "A key once held is not asked for again.")
        assertEquals("secret", secrets.read(one))
        assertEquals(loads + 1, store.loads.get())
        assertEquals(1, store.saves.get())
        assertContentEquals(kept, file.readBytes())
        assertEquals(listOf(file), files())
    }

    @Test
    fun aSignOutNeedsNoKey() = runBlocking {
        secrets().write(one, "secret")
        store.problem = KeyStoreProblem.Locked
        secrets().delete(one)
        store.problem = null
        assertNull(secrets().read(one))
        assertEquals(emptyList(), files())
    }

    @Test
    fun aLostKeyReadsAsNoSecretAndTheNextSignInStartsAgain() = runBlocking {
        secrets().write(one, "first")
        secrets().write(two, "other")
        store.lose()

        assertNull(secrets().read(one))
        assertEquals(1, store.saves.get(), "A read never makes a key.")
        secrets().write(one, "again")
        assertEquals("again", secrets().read(one))
        assertNull(secrets().read(two))
        assertEquals(2, store.saves.get())
    }

    @Test
    fun noSourceAsksTheStoreUntilItHasAFileAndOneInstanceAsksOnce() = runBlocking {
        val secrets = secrets()
        assertNull(secrets.read(one))
        secrets.delete(one)
        assertEquals(0, store.loads.get())

        secrets.write(one, "secret")
        secrets.read(one)
        secrets.write(two, "other")
        secrets.read(two)
        assertEquals(1, store.loads.get())
    }

    @Test
    fun theStoreIsNeverCalledOnTheCallersThread() {
        val ui = Executors.newSingleThreadExecutor { Thread(it, "ui") }
        try {
            runBlocking(ui.asCoroutineDispatcher()) {
                val secrets = secrets()
                secrets.write(one, "secret")
                assertEquals("secret", DesktopSourceSecrets(directory, store).read(one))
            }
        } finally {
            ui.shutdownNow()
        }
        assertTrue(store.callers.isNotEmpty())
        assertTrue(store.callers.none { it.name == "ui" })
    }

    @Test
    fun noSecretShowsInTheFileTheKeyOrAnyMessage() = runBlocking {
        val secret = "a recognizable secret"
        val secrets = secrets()
        val file = fileWritten { secrets.write(one, secret) }
        assertFalse("recognizable" in file.readBytes().decodeToString(), "The file holds no plain secret.")

        val key = (store.load() as WrappingKeyLookup.Present).key
        val shown = listOf(secrets.toString(), store.load().toString())
        for (text in shown) {
            assertFalse(secret in text)
            assertFalse(Base64.getEncoder().encodeToString(key) in text)
            assertFalse(key.joinToString("") { "%02x".format(it) } in text)
        }

        val tooLarge = "x".repeat(DesktopSourceSecrets.MAX_SECRET_BYTES - 5) + "recognizable"
        val refused = assertFailsWith<IOException> { secrets.write(two, tooLarge) }
        store.problem = KeyStoreProblem.Denied
        val locked = assertFailsWith<IOException> { secrets().read(one) }
        val lockedWrite = assertFailsWith<IOException> { secrets().write(one, secret) }
        for (failure in listOf(refused, locked, lockedWrite)) {
            generateSequence<Throwable>(failure) { it.cause }.forEach {
                assertFalse("recognizable" in it.toString())
                assertFalse(directory.toString() in it.toString())
            }
        }
        assertEquals(listOf(file), files())
    }

    @Test
    fun aSecretLargerThanAFileMayHoldIsRefusedBeforeAnythingIsWritten() = runBlocking {
        assertFailsWith<IOException> { secrets().write(one, "x".repeat(DesktopSourceSecrets.MAX_SECRET_BYTES + 1)) }
        assertEquals(emptyList(), files())
        assertEquals(0, store.loads.get())
        assertFailsWith<IOException> { secrets().write(one, "\u00e9".repeat(DesktopSourceSecrets.MAX_SECRET_BYTES / 2 + 1)) }
        assertEquals(emptyList(), files(), "Fewer characters than bytes are counted as bytes.")
        secrets().write(one, "x".repeat(DesktopSourceSecrets.MAX_SECRET_BYTES))
        assertEquals(DesktopSourceSecrets.MAX_SECRET_BYTES, secrets().read(one)?.length)
    }

    @Test
    fun aSecretWithTooManyCharactersIsRefusedBeforeItWaitsOrIsEncoded() = runBlocking {
        val secrets = secrets()
        val loading = CountDownLatch(1)
        val release = Gate("the first write's key")
        store.loading = {
            loading.countDown()
            release.pass(10.seconds)
        }
        val held = launch(Dispatchers.Default) { secrets.write(one, "secret") }
        try {
            assertTrue(loading.await(10, TimeUnit.SECONDS))
            val tooLong = "x".repeat(DesktopSourceSecrets.MAX_SECRET_BYTES + 1)
            val refused = withTimeoutOrNull(5_000) { runCatching { secrets.write(two, tooLong) }.exceptionOrNull() }
            assertIs<IOException>(refused, "Counting characters needs neither the lock nor an encoded copy.")
        } finally {
            store.loading = {}
            release.release()
            held.join()
        }
        release.open()
        assertEquals("secret", secrets.read(one))
        assertNull(secrets.read(two))
    }

    @Test
    fun theLargestCookieJarALibraryCanHoldFitsExactly() = runBlocking {
        val longestHost = { site: Int -> "s${site.toString().padStart(3, '0')}${"a".repeat(59)}.${"b".repeat(63)}.${"c".repeat(63)}.${"d".repeat(61)}" }
        assertEquals(253, longestHost(0).length)
        assertNull(SiteOrigin.of("https://e${longestHost(0)}:65535"), "No host is longer.")
        val names = ('!'..'~').filter { it !in "=;," }
        val sites = (0 until SiteCookies.MAX_CHARS / names.size + 1).map { SiteOrigin.of("https://${longestHost(it)}:65535")!! }
        assertTrue(sites.all { it.address.length == 267 })
        val cookies = SiteCookies.signedIn(sites.associateWith { names.joinToString("; ") { "$it=" } })
        val encoded = cookies.encode(AccountToken.random())
        assertEquals(SiteCookies.MAX_CHARS, encoded.count { it == '\n' } - 2, "Every character a source may keep is its own cookie.")
        assertEquals(DesktopSourceSecrets.MAX_SECRET_BYTES, encoded.encodeToByteArray().size)

        secrets().write(one, encoded)
        assertEquals(cookies, SiteCookies.decode(secrets().read(one)!!))
    }

    @Test
    fun onlyThisUserCanOpenTheFolderAndItsFiles() = runBlocking {
        if ("posix" !in directory.fileSystem.supportedFileAttributeViews()) return@runBlocking
        val file = fileWritten { secrets().write(one, "secret") }
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun anIdThatWouldNotComeBackWholeIsRefused() = runBlocking {
        val half = SourceInstanceId("source\uD800")
        assertFailsWith<IllegalArgumentException> { secrets().write(half, "secret") }
        assertFailsWith<IllegalArgumentException> { secrets().read(SourceInstanceId(" ")) }
        assertEquals(emptyList(), files())
    }
}
