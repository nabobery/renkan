package app.renkan.source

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
        override suspend fun exists(id: SourceInstanceId) = kept.containsKey(id)
        override suspend fun write(id: SourceInstanceId, secret: String) {
            writing()
            kept[id] = secret
        }
        override suspend fun delete(id: SourceInstanceId) {
            kept.remove(id)
        }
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
    fun anUnconfirmedSignOutIsKeptInPlaceOfTheCookiesAndIsNoCookies() = runBlocking {
        sessions.signIn(first, signedIn("one"))
        sessions.signOutUnconfirmed(first)

        assertEquals(SiteSessions.UNCONFIRMED_SIGN_OUT, secrets.kept[first])
        assertNull(SiteCookies.decode(SiteSessions.UNCONFIRMED_SIGN_OUT), "nothing of it is ever sent")
        assertNull(sessions.open(first).header(site))
        assertFalse(sessions.isSignedIn(first))

        // What a site sets while signed out is used, but does not replace what waits to be held.
        val session = sessions.open(first)
        session.changed(site, "session", "visitor")
        sessions.save(session)
        sessions.signOut(first, unconfirmedKept = true)
        assertEquals(SiteSessions.UNCONFIRMED_SIGN_OUT, secrets.kept[first])

        val restarted = SiteSessions(secrets)
        assertTrue(restarted.isUnconfirmed(first))
        assertNull(restarted.open(first).header(site))
        assertFalse(restarted.isUnconfirmed(second))
        restarted.confirmed(first)
        assertNull(secrets.kept[first])
        assertFalse(SiteSessions(secrets).isUnconfirmed(first))
    }

    @Test
    fun signingInReplacesAnUnconfirmedSignOut() = runBlocking {
        sessions.signOutUnconfirmed(first)
        val restarted = SiteSessions(secrets)
        restarted.signIn(first, signedIn("two"))

        assertFalse(restarted.isUnconfirmed(first))
        assertEquals("session=two", stored(first))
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
