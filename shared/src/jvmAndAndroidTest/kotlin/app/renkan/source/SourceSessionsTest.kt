package app.renkan.source

import app.renkan.catalog.SourceId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class SourceSessionsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runner = FakeRunner()

    private fun sessions(idle: Duration = 1.hours) = SourceSessions(runner, scope, idle)

    private suspend fun SourceSessions.source(key: String) = acquire(key) { sourceStart() }

    @AfterTest
    fun cleanUp() = scope.cancel()

    @Test
    fun usersOfOneSourceShareItAndItStaysForTheNext() = runBlocking {
        val sessions = sessions()
        val first = sessions.source("a")
        val second = sessions.source("a")
        assertSame(first.source, second.source)
        first.close()
        second.close()
        sessions.source("a").close()
        assertEquals(1, runner.started.size)
        assertTrue(runner.started.single().alive)
    }

    @Test
    fun anotherSourceStartsOnlyOnceTheUsersOfTheFirstAreDoneAndNobodyJoinsThemMeanwhile() = runBlocking {
        val sessions = sessions()
        val first = sessions.source("a")
        val other = async(start = CoroutineStart.UNDISPATCHED) { sessions.source("b") }
        val late = async(start = CoroutineStart.UNDISPATCHED) { sessions.source("a") }
        assertTrue(runner.started.single().alive)
        assertFalse(other.isCompleted)
        first.close()
        // Closing twice gives up nothing of another user's.
        first.close()
        withTimeout(10_000) { other.await() }.close()
        val restarted = withTimeout(10_000) { late.await() }
        assertNotSame(first.source, restarted.source)
        assertEquals(3, runner.started.size)
    }

    @Test
    fun cancelledRequestDoesNotJoinASourceThatRuns() = runBlocking {
        val sessions = sessions(idle = 20.milliseconds)
        val lease = sessions.source("a")
        var joined = false
        launch {
            cancel()
            sessions.source("a")
            joined = true
        }.join()
        assertFalse(joined)
        // Nor does it count as one that uses it.
        lease.close()
        withTimeout(10_000) { runner.started.single().ending.await() }
    }

    @Test
    fun trialRunsAloneAndHoldsUpSources() = runBlocking {
        val sessions = sessions()
        sessions.source("a").close()
        val source = sessions.alone {
            assertFalse(runner.started.single().alive)
            async(start = CoroutineStart.UNDISPATCHED) { sessions.source("a") }.also { assertEquals(1, runner.started.size) }
        }
        withTimeout(10_000) { source.await() }
        assertEquals(2, runner.started.size)
    }

    @Test
    fun sourceNobodyUsesEnds() = runBlocking {
        val sessions = sessions(idle = 20.milliseconds)
        val lease = sessions.source("a")
        delay(100)
        assertTrue(runner.started.single().alive, "A source in use ended.")
        lease.close()
        withTimeout(10_000) { runner.started.single().ending.await() }
    }

    @Test
    fun sourceThatDiedIsReplacedWithoutWaitingForItsUsers() = runBlocking {
        val sessions = sessions()
        val first = sessions.source("a")
        runner.started.single().crashed = true
        val second = withTimeout(10_000) { sessions.source("a") }
        assertNotSame(first.source, second.source)
        first.close()
        assertTrue(runner.started.last().alive)
    }

    @Test
    fun unwantedSourceEndsWhileItIsUsedAndOthersStay() = runBlocking {
        val sessions = sessions()
        sessions.source("a")
        sessions.end { it == "b" }
        assertTrue(runner.started.single().alive)
        sessions.end { it == "a" }
        assertFalse(runner.started.single().alive)
        withTimeout(10_000) { sessions.source("a") }
        assertEquals(2, runner.started.size)
    }

    @Test
    fun sourceThatBecameUnwantedWhileItWasPreparedIsPreparedAnewBeforeAnyRuns() = runBlocking {
        val sessions = sessions()
        val preparing = CompletableDeferred<Unit>()
        val prepared = CompletableDeferred<Unit>()
        var starts = 0L
        val lease = async {
            sessions.acquire("a") {
                if (++starts == 1L) {
                    preparing.complete(Unit)
                    prepared.await()
                    sourceStart(id = 1)
                } else {
                    sourceStart(id = 2)
                }
            }
        }
        withTimeout(10_000) { preparing.await() }
        sessions.end { it == "b" }
        sessions.end { it == "a" }
        prepared.complete(Unit)
        val source = withTimeout(10_000) { lease.await() }.source
        assertEquals(listOf(SourceId(2)), runner.started.map { it.start.sourceId })
        assertSame<RunningSource>(runner.started.last(), source)
    }

    @Test
    fun sourceThatBecameUnwantedWhileItStartedIsStoppedAtOnceAndStartsAnew() = runBlocking {
        val sessions = sessions()
        val starting = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val cleanedUp = CompletableDeferred<Unit>()
        runner.starting = { start ->
            if (start.sourceId == SourceId(1)) {
                try {
                    starting.complete(Unit)
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                    withContext(NonCancellable) { cleanedUp.await() }
                }
            }
        }
        var starts = 0L
        val lease = async { sessions.acquire("a") { sourceStart(id = ++starts) } }
        withTimeout(10_000) { starting.await() }
        val ending = async { sessions.end { it == "a" } }
        withTimeout(10_000) { stopped.await() }
        delay(50)
        val endedEarly = ending.isCompleted
        cleanedUp.complete(Unit)
        assertFalse(endedEarly, "Something of the source was left.")
        withTimeout(10_000) { ending.await() }
        withTimeout(10_000) { lease.await() }
        assertEquals(listOf(SourceId(2)), runner.started.map { it.start.sourceId })
        assertTrue(runner.started.single().alive)
    }

    @Test
    fun cancelledOrFailedStartLeavesRoomForTheNext() = runBlocking {
        val sessions = sessions()
        val user = sessions.source("a")
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { sessions.source("b") }
        waiting.cancelAndJoin()
        sessions.source("a").close()
        assertEquals(1, runner.started.size)
        user.close()
        assertFailsWith<SourceFailure> { sessions.acquire("b") { throw SourceFailure(SourceProblem.Unavailable) } }
        sessions.source("b")
        assertEquals(2, runner.started.size)
    }
}
