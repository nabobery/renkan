package app.renkan.library.access

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Results of the system pickers reach only the pick that launched them, on one thread as on Android's main thread. */
class PickResultsTest {

    private enum class Launcher { Document, Tree }

    private val results = PickResults<Launcher, String>()
    private val launched = mutableListOf<Launcher>()

    private fun CoroutineScope.pick(launcher: Launcher, launches: Boolean = true): Deferred<String?> =
        async(start = CoroutineStart.UNDISPATCHED) {
            results.pick(launcher) {
                if (launches) launched += launcher
                launches
            }
        }

    @Test
    fun resultReachesThePickThatLaunchedIt() = runBlocking {
        val pick = pick(Launcher.Document)
        results.deliver(Launcher.Document, "chosen")

        assertEquals("chosen", pick.await())
        assertEquals(listOf(Launcher.Document), launched)
    }

    @Test
    fun nextPickLaunchesOnlyOnceTheCancelledPicksPickerReturnedAndGetsItsOwnResult() = runBlocking {
        val cancelled = pick(Launcher.Document)
        cancelled.cancel()
        yield()
        val next = pick(Launcher.Document)
        yield()

        assertEquals(listOf(Launcher.Document), launched, "a second picker of one launcher may return first, so none is stacked")
        assertFalse(next.isCompleted)
        results.deliver(Launcher.Document, "chosen in the cancelled pick's picker")
        yield()
        assertEquals(listOf(Launcher.Document, Launcher.Document), launched)
        assertFalse(next.isCompleted)
        results.deliver(Launcher.Document, "chosen for the next pick")

        assertEquals("chosen for the next pick", next.await())
    }

    @Test
    fun pickWaitingForAnEarlierPickerCanBeCancelledWithoutLaunching() = runBlocking {
        pick(Launcher.Document).cancel()
        yield()
        val waiting = pick(Launcher.Document)
        yield()
        waiting.cancel()
        yield()

        results.deliver(Launcher.Document, "chosen in the first picker")
        yield()
        assertEquals(listOf(Launcher.Document), launched)
        val next = pick(Launcher.Document)
        results.deliver(Launcher.Document, "chosen")
        assertEquals("chosen", next.await())
    }

    @Test
    fun resultOfOneLauncherNeverReachesAPickOfTheOther() = runBlocking {
        val tree = pick(Launcher.Tree)
        results.deliver(Launcher.Document, "a file")
        yield()
        assertFalse(tree.isCompleted)

        results.deliver(Launcher.Tree, "a folder")
        assertEquals("a folder", tree.await())
    }

    @Test
    fun pickThatCannotLaunchReturnsNullAndLeavesNoPlaceForAResult() = runBlocking {
        assertNull(pick(Launcher.Document, launches = false).await())

        val next = pick(Launcher.Document)
        results.deliver(Launcher.Document, "chosen")
        assertEquals("chosen", next.await())
    }

    @Test
    fun resultWithoutAWaitingPickIsDropped() = runBlocking {
        results.deliver(Launcher.Document, "restored after the process ended")

        val next = pick(Launcher.Document)
        yield()
        assertFalse(next.isCompleted)
        results.deliver(Launcher.Document, "chosen")
        assertEquals("chosen", next.await())
    }

    @Test
    fun closeEndsWaitingPicksDropsLateResultsAndLaunchesNothingMore() = runBlocking {
        val waiting = pick(Launcher.Tree)
        val cancelled = pick(Launcher.Document)
        cancelled.cancel()
        yield()
        val queued = pick(Launcher.Document)
        yield()

        results.close()
        yield()
        assertEquals(listOf(Launcher.Tree, Launcher.Document), launched, "the queued pick launches nothing")
        assertNull(waiting.await())
        assertTrue(cancelled.isCancelled)
        assertNull(queued.await())

        results.deliver(Launcher.Tree, "late")
        assertNull(pick(Launcher.Tree).await())
        assertEquals(listOf(Launcher.Tree, Launcher.Document), launched)
    }
}
