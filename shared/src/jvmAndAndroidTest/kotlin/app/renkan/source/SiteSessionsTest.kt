package app.renkan.source

import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class SiteSessionsTest {
    private class FakeSecrets : SourceSecrets {
        val kept = ConcurrentHashMap<SourceInstanceId, String>()
        @Volatile var writing: suspend () -> Unit = {}

        override suspend fun read(id: SourceInstanceId) = kept[id]
        override suspend fun write(id: SourceInstanceId, secret: String) {
            writing()
            kept[id] = secret
        }
        override suspend fun delete(id: SourceInstanceId) {
            kept.remove(id)
        }
        override suspend fun checkKeyStore() = KeyStoreCheck.Ready
    }

    private val site = SiteOrigin.of("https://manga.example")!!
    private val first = SourceInstanceId("first")
    private val second = SourceInstanceId("second")
    private val secrets = FakeSecrets()
    private val sessions = SiteSessions(secrets)

    private fun signedIn(value: String) = SiteCookies.signedIn(mapOf(site to "session=$value"))
    private suspend fun stored(id: SourceInstanceId) = SiteSessions(secrets).open(id).header(site)

    @Test
    fun twoProfilesOfOneSiteNeverShareASession() = runBlocking {
        sessions.signIn(first, signedIn("one"))
        sessions.signIn(second, signedIn("two"))
        assertEquals("session=one", sessions.open(first).header(site))
        assertEquals("session=two", sessions.open(second).header(site))
        sessions.signOut(first)
        assertNull(stored(first))
        assertEquals("session=two", stored(second))
    }

    @Test
    fun signingInGivesANewAccountThatRenewalsAndRestartsKeep() = runBlocking {
        sessions.signIn(first, signedIn("one"))
        val session = sessions.open(first)
        val token = session.token
        assertTrue(token != AccountToken.None && token != AccountToken.Legacy && token != AccountToken.Unknown, "$token")
        assertEquals(SiteCookies.Stored(signedIn("one"), token), SiteCookies.decodeStored(secrets.kept.getValue(first)))

        assertTrue(session.changed(site, "session", "renewed"))
        assertEquals(token, session.token)
        sessions.save(session)
        assertEquals(SiteCookies.Stored(signedIn("renewed"), token), SiteCookies.decodeStored(secrets.kept.getValue(first)))
        assertEquals(token, SiteSessions(secrets).open(first).token)

        sessions.signIn(first, signedIn("one"))
        val again = sessions.open(first).token
        assertTrue(again != token && again != AccountToken.None, "the same cookies signed in again are another sign-in")
        sessions.signIn(second, signedIn("one"))
        assertTrue(sessions.open(second).token != again)
    }

    @Test
    fun expiringTheLastCookieLeavesNoAccountBeforeItReturns() = runBlocking {
        sessions.signIn(first, SiteCookies.signedIn(mapOf(site to "session=one; theme=dark")))
        val session = sessions.open(first)
        val token = session.token

        assertTrue(session.changed(site, "session", null))
        assertEquals(token, session.token, "another cookie is left")
        assertFalse(session.isTokenUnsaved)

        assertTrue(session.changed(site, "theme", null))
        assertEquals(AccountToken.None, session.token)
        assertTrue(session.isTokenUnsaved)
        assertEquals(token, SiteSessions(secrets).open(first).token, "a restart before it is saved goes on as the account before")

        sessions.save(session)
        assertFalse(session.isTokenUnsaved)
        assertNull(secrets.kept[first])
        assertEquals(AccountToken.None, SiteSessions(secrets).open(first).token)
    }

    @Test
    fun cookiesThatAreMissingCannotBeReadOrAreEmptyAreNoAccount() = runBlocking {
        val token = AccountToken.random()
        assertEquals(AccountToken.None, sessions.open(first).token)
        for (text in listOf("damaged", SiteCookies.None.encode(token), "site cookies 1\nend")) {
            secrets.kept[second] = text
            assertEquals(AccountToken.None, SiteSessions(secrets).open(second).token, text)
        }
        secrets.kept[second] = "site cookies 1\n${site.address}\tsession\tone\nend"
        assertEquals(AccountToken.Legacy, SiteSessions(secrets).open(second).token)
        secrets.kept[second] = signedIn("one").encode(token)
        assertEquals(token, SiteSessions(secrets).open(second).token)
    }

    @Test
    fun signingOutLeavesNoAccountAndStoresNothing() = runBlocking {
        sessions.signIn(first, signedIn("one"))
        sessions.signOut(first)

        assertEquals(AccountToken.None, sessions.open(first).token)
        assertNull(secrets.kept[first])
        assertEquals(AccountToken.None, SiteSessions(secrets).open(first).token)
    }

    @Test
    fun renewalIsKeptForTheNextStart() = runBlocking {
        sessions.signIn(first, signedIn("one"))
        val session = sessions.open(first)
        session.changed(site, "session", "renewed")
        assertEquals("session=renewed", session.header(site))
        sessions.save(session)
        assertEquals("session=renewed", stored(first))
    }

    @Test
    fun signingOutWhileARenewalIsWrittenLeavesNothing() = runBlocking {
        sessions.signIn(first, signedIn("one"))
        val session = sessions.open(first)
        session.changed(site, "session", "renewed")
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        secrets.writing = { writing.complete(Unit); release.await() }
        val saving = launch { sessions.save(session) }
        writing.await()
        val leaving = async(start = CoroutineStart.UNDISPATCHED) { sessions.signOut(first) }
        release.complete(Unit)
        saving.join()
        leaving.await()
        assertNull(stored(first))
    }

    @Test
    fun signingOutBetweenTheCheckOfASignInAndItsStorageWins() = runBlocking {
        val checking = CompletableDeferred<Unit>()
        val checked = CompletableDeferred<Unit>()
        val signingIn = launch { sessions.signIn(first, signedIn("one")) { checking.complete(Unit); checked.await() } }
        checking.await()
        var ended = false
        val leaving = async(start = CoroutineStart.UNDISPATCHED) { sessions.signOut(first) { ended = true } }
        assertFalse(ended)
        checked.complete(Unit)
        signingIn.join()
        leaving.await()
        assertTrue(ended)
        assertNull(stored(first))
        assertFailsWith<IllegalStateException> { sessions.signIn(first, signedIn("two")) { error("ended") } }
        assertNull(stored(first))
    }

    @Test
    fun renewalOfAnEarlierSessionNeitherUndoesSigningOutNorReplacesTheNextOne() = runBlocking {
        sessions.signIn(first, signedIn("one"))
        val earlier = sessions.open(first)
        earlier.changed(site, "session", "renewed")
        sessions.signOut(first)
        sessions.save(earlier)
        assertNull(stored(first))
        sessions.signIn(first, signedIn("another"))
        sessions.save(earlier)
        assertEquals("session=another", stored(first))
    }

    @Test
    fun signInThatCannotBeStoredIsNotUsed() = runBlocking {
        secrets.writing = { throw IOException("full") }
        assertFailsWith<IOException> { sessions.signIn(first, signedIn("one")) }
        assertNull(sessions.open(first).header(site))
    }
}
