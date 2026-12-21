package app.renkan.library.access

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Picks launch from the window in front and wait for that window's own results, as activities of
 * two tasks, rotated and finished, deliver them on Android's main thread.
 */
class PickOwnersTest {

    private enum class Launcher { Document, Tree }

    private val owners = PickOwners<Launcher, String>()
    private val launched = mutableListOf<String>()

    /** An activity instance: it attaches its launchers when created and detaches them when destroyed. */
    private inner class Window(private val name: String, val owner: PickOwners<Launcher, String>.Owner = owners.open()) {
        private val launch: (Launcher) -> Boolean = { launched += "$name $it"; true }

        init {
            owner.attach(launch)
            owner.focus()
        }

        fun destroy() = owner.detach(launch)
    }

    private fun CoroutineScope.pick(launcher: Launcher): Deferred<String?> =
        async(start = CoroutineStart.UNDISPATCHED) { owners.pick(launcher) }

    @Test
    fun firstWindowLaunchesAgainOnceASecondOneFinished() = runBlocking {
        val first = Window("first")
        val second = Window("second")
        first.owner.focus()
        second.destroy()
        second.owner.retire()

        val pick = pick(Launcher.Document)
        assertEquals(listOf("first Document"), launched)
        first.owner.deliver(Launcher.Document, "chosen")
        assertEquals("chosen", pick.await())
    }

    @Test
    fun firstWindowLaunchesWhenTheSecondFinishedBeforeItCameToTheFront() = runBlocking {
        val first = Window("first")
        val second = Window("second")
        second.destroy()
        second.owner.retire()
        first.owner.focus()

        val pick = pick(Launcher.Tree)
        assertEquals(listOf("first Tree"), launched)
        first.owner.deliver(Launcher.Tree, "a folder")
        assertEquals("a folder", pick.await())
    }

    @Test
    fun outstandingPickKeepsItsResultWhileAnotherWindowComesAndGoes() = runBlocking {
        val first = Window("first")
        val pick = pick(Launcher.Document)
        val second = Window("second")
        second.destroy()
        second.owner.retire()
        first.owner.focus()
        yield()
        assertFalse(pick.isCompleted)

        first.owner.deliver(Launcher.Document, "chosen in the first window's picker")
        assertEquals("chosen in the first window's picker", pick.await())
    }

    @Test
    fun aWindowLaunchesItsOwnPickBehindAnotherOne() = runBlocking {
        val first = Window("first")
        Window("second")
        val pick = async(start = CoroutineStart.UNDISPATCHED) { first.owner.pick(Launcher.Document) }
        assertEquals(listOf("first Document"), launched)
        first.owner.deliver(Launcher.Document, "chosen")
        assertEquals("chosen", pick.await())
    }

    @Test
    fun resultOfAnotherWindowNeverReachesAPick() = runBlocking {
        val first = Window("first")
        val pick = pick(Launcher.Document)
        val second = Window("second")

        second.owner.deliver(Launcher.Document, "chosen in the second window")
        yield()
        assertFalse(pick.isCompleted)
        first.owner.deliver(Launcher.Document, "chosen in the first window")
        assertEquals("chosen in the first window", pick.await())
    }

    @Test
    fun aQueuedPickChecksItsWindowOnlyOnceTheEarlierResultArrives() = runBlocking {
        val window = Window("only")
        val earlier = pick(Launcher.Document)
        var current = true
        var claims = 0
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            window.owner.pick(Launcher.Document) {
                claims++
                current
            }
        }
        assertEquals(0, claims)
        current = false
        window.owner.deliver(Launcher.Document, "first")
        assertEquals("first", earlier.await())
        assertNull(withTimeout(5_000) { queued.await() })
        assertEquals(1, claims)
        assertEquals(listOf("only Document"), launched)

        val next = pick(Launcher.Document)
        window.owner.deliver(Launcher.Document, "next")
        assertEquals("next", withTimeout(5_000) { next.await() })
    }

    @Test
    fun aDetachedWindowCannotClaimAQueuedPick() = runBlocking {
        val window = Window("only")
        val earlier = pick(Launcher.Document)
        var claims = 0
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            window.owner.pick(Launcher.Document) {
                claims++
                true
            }
        }
        window.destroy()
        window.owner.deliver(Launcher.Document, null)
        assertNull(earlier.await())
        assertNull(withTimeout(5_000) { queued.await() })
        assertEquals(0, claims)
    }

    @Test
    fun outstandingPickSurvivesRecreationAndTheNextLaunchesFromTheNewInstance() = runBlocking {
        val before = Window("before rotation")
        val pick = pick(Launcher.Document)
        before.destroy()
        val after = Window("after rotation", before.owner)

        after.owner.deliver(Launcher.Document, "chosen")
        assertEquals("chosen", pick.await())
        val next = pick(Launcher.Tree)
        assertEquals(listOf("before rotation Document", "after rotation Tree"), launched)
        after.owner.deliver(Launcher.Tree, "a folder")
        assertEquals("a folder", next.await())
    }

    @Test
    fun retiredWindowEndsItsPicksDropsLateResultsAndLaunchesNothingMore() = runBlocking {
        val window = Window("only")
        val waiting = pick(Launcher.Tree)
        window.destroy()
        window.owner.retire()

        assertNull(waiting.await())
        window.owner.deliver(Launcher.Tree, "late")
        assertNull(pick(Launcher.Tree).await())
        assertEquals(listOf("only Tree"), launched)
    }

    @Test
    fun pickWithNoWindowReturnsNull() = runBlocking {
        assertNull(pick(Launcher.Document).await())
        assertEquals(emptyList(), launched)
    }
}
