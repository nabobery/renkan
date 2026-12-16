package app.renkan.source

import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/** Which answer of the sign-in page counts. The page itself is checked on a device. */
class SignInRequestsTest {
    private val site = SiteOrigin.of("https://manga.example")!!
    private val cookies = SiteCookies.signedIn(mapOf(site to "session=one"))
    private val shown = mutableListOf<SignInRequest>()
    private val dismissed = mutableListOf<SignInRequest>()
    private val requests = SignInRequests(show = { shown += it; true }, dismiss = { dismissed += it })

    private fun CoroutineScope.ask(source: String = "first") =
        async(start = CoroutineStart.UNDISPATCHED) { requests.ask(SourceInstanceId(source), listOf(site)) }

    @Test
    fun answerOfThePageShownIsTakenOnce() = runBlocking {
        val asked = ask()
        requests.answer(shown.single().id, cookies)
        requests.answer(shown.single().id, null)
        assertEquals(cookies, asked.await())
    }

    @Test
    fun leavingThePageIsNoSignIn() = runBlocking {
        val asked = ask()
        requests.answer(shown.single().id, null)
        assertNull(asked.await())
    }

    @Test
    fun secondRequestShowsNothingWhileOneIsOpen() = runBlocking {
        val asked = ask()
        assertNull(ask("second").await())
        assertEquals(1, shown.size)
        assertFalse(asked.isCompleted)
        requests.answer(shown.single().id, cookies)
        assertEquals(cookies, asked.await())
    }

    @Test
    fun answerOfAnEarlierPageNeverReachesALaterRequest() = runBlocking {
        ask().cancelAndJoin()
        assertEquals(shown, dismissed)
        val later = ask()
        assertNotEquals(shown[0].id, shown[1].id)
        requests.answer(shown[0].id, cookies)
        yield()
        assertFalse(later.isCompleted)
        requests.answer(shown[1].id, null)
        assertNull(later.await())
    }

    @Test
    fun pageNobodyWaitsForIsTakenAwayBeforeAnotherCanBeShown() = runBlocking {
        val openMeanwhile = mutableListOf<Boolean>()
        lateinit var requests: SignInRequests
        requests = SignInRequests(show = { true }, dismiss = { openMeanwhile += requests.isOpen })
        async(start = CoroutineStart.UNDISPATCHED) { requests.ask(SourceInstanceId("first"), listOf(site)) }.cancelAndJoin()
        assertEquals(listOf(true), openMeanwhile)
        assertFalse(requests.isOpen)
    }

    @Test
    fun requestWithoutAWindowIsNoSignInAndHoldsUpNoOther() = runBlocking {
        val hidden = SignInRequests(show = { false }, dismiss = {})
        repeat(2) { assertNull(hidden.ask(SourceInstanceId("first"), listOf(site))) }
    }
}
