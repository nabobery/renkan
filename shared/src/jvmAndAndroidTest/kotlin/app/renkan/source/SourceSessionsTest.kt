package app.renkan.source

import app.renkan.catalog.SourceId
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    /** A lease of [key] whose start is prepared whole ahead of its turn. */
    private suspend fun SourceSessions.lease(key: Any, priority: SourcePriority, start: suspend () -> SourceStart) =
        acquire(key, priority) { start().let { SourcePreparation { it } } }

    private suspend fun SourceSessions.source(key: String) = lease(key, SourcePriority.Foreground) { sourceStart() }

    @AfterTest
    fun cleanUp() = scope.cancel()

    @Test
    fun cancellationInsideStartDoesNotStartAnotherProcess() = runBlocking {
        var attempts = 0
        runner.starting = { if (++attempts == 1) throw CancellationException("Stopped") }
        val sessions = sessions()
        assertFailsWith<CancellationException> { sessions.source("a") }
        assertEquals(1, attempts)
        assertTrue(runner.started.isEmpty())
        sessions.source("a").close()
    }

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
            sessions.lease("a", SourcePriority.Foreground) {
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
        val lease = async { sessions.lease("a", SourcePriority.Foreground) { sourceStart(id = ++starts) } }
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

    /** Starts "a" for a caller that is cancelled when it already runs, and returns once its teardown is held. */
    private suspend fun CoroutineScope.cancelledOnceItRan(sessions: SourceSessions, teardown: suspend () -> Unit): Job {
        val told = CompletableDeferred<Unit>()
        val caller = Job()
        runner.starting = { caller.cancel() }
        runner.ending = {
            told.complete(Unit)
            teardown()
        }
        val start = launch(caller) { sessions.source("a") }
        withTimeout(10_000) { told.await() }
        runner.starting = {}
        return start
    }

    @Test
    fun endWaitsForTheTeardownOfASourceWhoseCallerWasCancelled() = runBlocking {
        for (fails in listOf(false, true)) {
            runner.started.clear()
            val sessions = sessions()
            val tornDown = CompletableDeferred<Unit>()
            val start = cancelledOnceItRan(sessions) {
                tornDown.await()
                if (fails) throw IllegalStateException("teardown")
            }
            val ending = List(2) { async(start = CoroutineStart.UNDISPATCHED) { sessions.end { it == "a" } } }
            val other = async(start = CoroutineStart.UNDISPATCHED) { sessions.end { it == "b" } }
            val later = async(start = CoroutineStart.UNDISPATCHED) { sessions.source("b") }
            assertFalse(ending.any { it.isCompleted }, "Something of the source was left.")
            assertTrue(other.isCompleted)
            assertEquals(1, runner.started.size)
            runner.ending = {}
            tornDown.complete(Unit)
            withTimeout(10_000) {
                ending.forEach { it.await() }
                start.join()
                later.await()
            }
            assertTrue(start.isCancelled)
            assertEquals(listOf(false, true), runner.started.map { it.alive })
        }
    }

    @Test
    fun teardownOfAnUnwantedStartThatFailsReleasesWhoeverWaitsForIt() = runBlocking {
        val sessions = sessions()
        val starting = CompletableDeferred<Unit>()
        val ran = CompletableDeferred<Unit>()
        runner.starting = { withContext(NonCancellable) { starting.complete(Unit); ran.await() } }
        runner.ending = { throw IllegalStateException("teardown") }
        val start = async(SupervisorJob()) { sessions.source("a") }
        withTimeout(10_000) { starting.await() }
        val ending = async(start = CoroutineStart.UNDISPATCHED) { sessions.end { it == "a" } }
        assertFalse(ending.isCompleted)
        ran.complete(Unit)
        withTimeout(10_000) {
            ending.await()
            assertEquals("teardown", assertFailsWith<IllegalStateException> { start.await() }.message)
        }
        runner.starting = {}
        runner.ending = {}
        withTimeout(10_000) { sessions.source("a") }
        assertEquals(listOf(false, true), runner.started.map { it.alive })
    }

    @Test
    fun runningSourceWhoseTeardownFailsIsToldOnceAndMakesRoomForTheNext() = runBlocking {
        val sessions = sessions()
        runner.ending = { throw IllegalStateException("teardown") }
        sessions.source("a")
        assertFailsWith<IllegalStateException> { sessions.end { it == "a" } }
        sessions.source("a").close()
        assertEquals(2, runner.started.size)
        assertEquals("teardown", assertFailsWith<IllegalStateException> { sessions.source("b") }.message)
        withTimeout(10_000) { sessions.source("b") }
        assertEquals(listOf(false, false, true), runner.started.map { it.alive })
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
        assertFailsWith<SourceFailure> { sessions.lease("b", SourcePriority.Foreground) { throw SourceFailure(SourceProblem.Unavailable) } }
        sessions.source("b")
        assertEquals(2, runner.started.size)
    }

    private suspend fun SourceSessions.background(key: String, id: Long = 1) = lease(key, SourcePriority.Background) { sourceStart(id) }

    /** A call of [lease] that has started and answers only once it is cancelled. */
    private suspend fun CoroutineScope.stalledCall(lease: SourceSessions.Lease): Deferred<Result<Unit>> {
        val asked = CompletableDeferred<Unit>()
        val call = async(SupervisorJob()) {
            runCatching {
                lease.use { it.call { asked.complete(Unit); awaitCancellation() } }
            }
        }
        withTimeout(10_000) { asked.await() }
        return call
    }

    @Test
    fun endingIdleSourcesEndsOneOnlyTheBackgroundUsedOnceNobodyUsesIt() = runBlocking {
        val sessions = sessions()
        sessions.background("a").close()

        assertTrue(withTimeout(10_000) { sessions.endIdle() })

        assertFalse(runner.started.single().alive)
        assertFalse(withTimeout(10_000) { sessions.endIdle() })
    }

    @Test
    fun endingIdleSourcesLeavesOneTheForegroundUsed() = runBlocking {
        val sessions = sessions()
        sessions.source("a").close()

        assertFalse(withTimeout(10_000) { sessions.endIdle() })

        // Its own idle time ends it, as sourceNobodyUsesEnds shows.
        assertTrue(runner.started.single().alive)
    }

    @Test
    fun endingIdleSourcesLeavesOneTheForegroundUses() = runBlocking {
        val sessions = sessions()
        val reading = sessions.source("a")

        assertFalse(withTimeout(10_000) { sessions.endIdle() })

        assertTrue(runner.started.single().alive)
        reading.close()
    }

    @Test
    fun endingIdleSourcesLeavesOneTheBackgroundShares() = runBlocking {
        val sessions = sessions()
        val first = sessions.background("a")
        val second = sessions.background("a")
        first.close()

        assertFalse(withTimeout(10_000) { sessions.endIdle() })

        assertTrue(runner.started.single().alive)
        second.close()
    }

    @Test
    fun endingIdleSourcesWaitsForAForegroundStartAndLeavesWhatItStarted() = runBlocking {
        val sessions = sessions()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        runner.starting = {
            entered.complete(Unit)
            release.await()
        }
        val reading = async(start = CoroutineStart.UNDISPATCHED) { sessions.source("a") }
        withTimeout(10_000) { entered.await() }

        // Undispatched, so it runs until it waits for the gate the start holds, before the start goes on.
        val ending = async(start = CoroutineStart.UNDISPATCHED) { sessions.endIdle() }
        assertFalse(ending.isCompleted)
        release.complete(Unit)

        val lease = withTimeout(10_000) { reading.await() }
        assertFalse(withTimeout(10_000) { ending.await() })
        assertTrue(runner.started.single().alive)
        lease.close()
    }

    @Test
    fun aForegroundRequestRacingTheEndOfAnIdleSourceGetsOneThatRuns() = runBlocking {
        repeat(50) {
            val sessions = sessions()
            sessions.background("a").close()
            val start = CompletableDeferred<Unit>()

            val ending = async(Dispatchers.Default) { start.await(); sessions.endIdle() }
            val reading = async(Dispatchers.Default) { start.await(); sessions.source("a") }
            start.complete(Unit)

            val lease = withTimeout(10_000) { reading.await() }
            withTimeout(10_000) { ending.await() }
            val source = lease.source as FakeRunner.FakeSource
            assertTrue(source.alive, "The source was ended under the foreground.")
            lease.close()
            sessions.end { true }
        }
    }

    @Test
    fun foregroundRequestForAnotherSourceEndsABackgroundCallAtOnce() = runBlocking {
        val sessions = sessions()
        val call = stalledCall(sessions.background("a"))

        val reading = withTimeout(10_000) { sessions.source("b") }

        assertIs<SourcePreemptedException>(withTimeout(10_000) { call.await() }.exceptionOrNull())
        assertEquals(listOf(false, true), runner.started.map { it.alive })
        assertSame<RunningSource>(runner.started.last(), reading.source)
    }

    @Test
    fun backgroundBodyThatStallsIsClosedWhenTheForegroundNeedsAnotherSource() = runBlocking {
        val sessions = sessions()
        val lease = sessions.background("a")
        val body = ScriptedBody(ByteArray(10), tail = ByteArray(10))
        lease.whenPreempted { body.close() }
        val reading = async(Dispatchers.IO) { runCatching { body.readBytes() } }
        withTimeout(10_000) { body.stalled.await() }

        withTimeout(10_000) { sessions.source("b") }

        assertTrue(body.closed.isCompleted)
        assertIs<IOException>(withTimeout(10_000) { reading.await() }.exceptionOrNull())
        assertTrue(lease.preempted)
    }

    @Test
    fun foregroundRequestForTheSameSourceSharesItWithBackgroundCalls() = runBlocking {
        val sessions = sessions()
        val lease = sessions.background("a")
        val answer = CompletableDeferred<String>()
        val call = async { lease.use { it.call { answer.await() } } }

        val reading = withTimeout(10_000) { sessions.source("a") }

        assertSame(lease.source, reading.source)
        answer.complete("answered")
        assertEquals("answered", withTimeout(10_000) { call.await() })
        assertFalse(lease.preempted)
        assertEquals(1, runner.started.size)
    }

    @Test
    fun backgroundRequestWaitsWithoutHoldingUpOthersUntilAForegroundSourceEnded() = runBlocking {
        val sessions = sessions()
        // Between a download's listing and its image, the person reads from another source.
        sessions.background("a").use { lease -> lease.call { } }
        val reading = sessions.source("b")
        val download = async(start = CoroutineStart.UNDISPATCHED) { sessions.background("a", id = 3) }

        // Neither the source in use nor a trial waits for it.
        withTimeout(10_000) { sessions.source("b") }.close()
        reading.close()
        // A source the person used stays theirs while it waits for them to come back.
        delay(100)
        assertFalse(download.isCompleted, "The download took the source the person was using.")
        assertEquals(listOf(false, true), runner.started.map { it.alive })

        sessions.end { it == "b" }

        val lease = withTimeout(10_000) { download.await() }
        assertEquals(SourceId(3), runner.started.last().start.sourceId)
        assertSame<RunningSource>(runner.started.last(), lease.source)
        assertFalse(lease.preempted)
    }

    @Test
    fun backgroundRequestTakesTheTurnOfASourceThePersonUsedOnceItEndedForBeingUnused() = runBlocking {
        val sessions = sessions(idle = 20.milliseconds)
        sessions.source("b").close()
        val lease = withTimeout(10_000) { sessions.background("a", id = 2) }
        assertEquals(listOf(false, true), runner.started.map { it.alive })
        assertSame<RunningSource>(runner.started.last(), lease.source)
    }

    @Test
    fun backgroundLeasesShareASourceAndAnotherSourceStartsOnceTheyAreDone() = runBlocking {
        val sessions = sessions()
        val (first, second) = List(2) { sessions.background("a") }
        assertSame(first.source, second.source)
        val other = async(start = CoroutineStart.UNDISPATCHED) { sessions.background("b", id = 2) }
        first.close()
        delay(50)
        assertFalse(other.isCompleted, "Another source started while one was used.")
        second.close()

        withTimeout(10_000) { other.await() }
        assertEquals(listOf(false, true), runner.started.map { it.alive })
        assertFalse(first.preempted || second.preempted)
    }

    @Test
    fun trialEndsBackgroundCallsAndHoldsBackgroundRequestsBack() = runBlocking {
        val sessions = sessions()
        val call = stalledCall(sessions.background("a"))
        val waiting = withTimeout(10_000) {
            sessions.alone {
                assertFalse(runner.started.single().alive)
                async(start = CoroutineStart.UNDISPATCHED) { sessions.background("a", id = 2) }.also {
                    delay(50)
                    assertFalse(it.isCompleted, "A source started beside a trial.")
                }
            }
        }
        assertIs<SourcePreemptedException>(withTimeout(10_000) { call.await() }.exceptionOrNull())
        withTimeout(10_000) { waiting.await() }
        assertEquals(listOf(SourceId(1), SourceId(2)), runner.started.map { it.start.sourceId })
    }

    @Test
    fun backgroundStartGivesWayToAForegroundRequestForAnotherSourceAndStartsAgainAfter() = runBlocking {
        val sessions = sessions()
        val starting = CompletableDeferred<Unit>()
        runner.starting = { start ->
            if (start.sourceId == SourceId(1)) {
                starting.complete(Unit)
                awaitCancellation()
            }
        }
        var starts = 0L
        val download = async { sessions.lease("a", SourcePriority.Background) { sourceStart(id = if (++starts == 1L) 1 else 3) } }
        withTimeout(10_000) { starting.await() }

        val reading = withTimeout(10_000) { sessions.lease("b", SourcePriority.Foreground) { sourceStart(id = 2) } }
        reading.close()
        assertFalse(download.isCompleted)
        sessions.end { it == "b" }

        val lease = withTimeout(10_000) { download.await() }
        assertEquals(listOf(SourceId(2), SourceId(3)), runner.started.map { it.start.sourceId })
        assertSame<RunningSource>(runner.started.last(), lease.source)
    }

    @Test
    fun foregroundRequestCancelledWhileItWaitedDoesNotHoldBackgroundRequestsBack() = runBlocking {
        val sessions = sessions()
        val user = sessions.source("a")
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { sessions.source("b") }
        waiting.cancelAndJoin()
        user.close()
        val lease = withTimeout(10_000) { sessions.background("a") }
        assertSame(user.source, lease.source)
    }

    @Test
    fun backgroundCallThatEndsAfterItsSourceWasEndedForThePersonSaysSo() = runBlocking {
        val sessions = sessions()
        val lease = sessions.background("a")
        val call = stalledCall(lease)
        withTimeout(10_000) { sessions.source("b") }
        assertIs<SourcePreemptedException>(call.await().exceptionOrNull())
        // Later calls of the same lease are refused before they reach the source.
        var asked = false
        assertFailsWith<SourcePreemptedException> { lease.call { asked = true } }
        assertFalse(asked)
    }

    @Test
    fun backgroundStartGivesWayToAForegroundRequestThatCameWhileTheSourceBeforeEnded() = runBlocking {
        val sessions = sessions()
        sessions.background("a").close()
        val ending = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        runner.ending = {
            ending.complete(Unit)
            ended.await()
        }
        val download = async(start = CoroutineStart.UNDISPATCHED) { sessions.background("b", id = 2) }
        withTimeout(10_000) { ending.await() }
        runner.ending = {}
        val reading = async(start = CoroutineStart.UNDISPATCHED) { sessions.lease("c", SourcePriority.Foreground) { sourceStart(id = 3) } }
        ended.complete(Unit)

        withTimeout(10_000) { reading.await() }.close()
        assertEquals(listOf(SourceId(1), SourceId(3)), runner.started.map { it.start.sourceId })
        assertFalse(download.isCompleted)
        sessions.end { it == "c" }
        withTimeout(10_000) { download.await() }
        assertEquals(listOf(SourceId(1), SourceId(3), SourceId(2)), runner.started.map { it.start.sourceId })
    }

    @Test
    fun backgroundStartThatFailsWhileItGivesWayWaitsInsteadOfFailing() = runBlocking {
        val sessions = sessions()
        val starting = CompletableDeferred<Unit>()
        runner.starting = { start ->
            if (start.sourceId == SourceId(1)) {
                starting.complete(Unit)
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    throw SourceFailure(SourceProblem.Unavailable)
                }
            }
        }
        var starts = 0L
        val download = async { runCatching { sessions.lease("a", SourcePriority.Background) { sourceStart(id = if (++starts == 1L) 1 else 3) } } }
        withTimeout(10_000) { starting.await() }

        withTimeout(10_000) { sessions.lease("b", SourcePriority.Foreground) { sourceStart(id = 2) } }.close()
        sessions.end { it == "b" }

        val lease = withTimeout(10_000) { download.await() }.getOrThrow()
        assertSame<RunningSource>(runner.started.last(), lease.source)
        assertEquals(listOf(SourceId(2), SourceId(3)), runner.started.map { it.start.sourceId })
    }

    @Test
    fun cancelledBackgroundRequestLeavesRoomForTheNextWhileItWaitedOrStarted() = runBlocking {
        val sessions = sessions()
        val reading = sessions.source("b")
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { sessions.background("a", id = 2) }
        waiting.cancelAndJoin()
        reading.close()
        assertSame(reading.source, withTimeout(10_000) { sessions.background("b") }.also { it.close() }.source)

        val starting = CompletableDeferred<Unit>()
        runner.starting = { start ->
            if (start.sourceId == SourceId(3)) {
                starting.complete(Unit)
                awaitCancellation()
            }
        }
        sessions.end { it == "b" }
        val started = launch { sessions.background("a", id = 3) }
        withTimeout(10_000) { starting.await() }
        started.cancelAndJoin()

        val lease = withTimeout(10_000) { sessions.lease("a", SourcePriority.Foreground) { sourceStart(id = 4) } }
        assertSame<RunningSource>(runner.started.last(), lease.source)
        assertEquals(listOf(SourceId(1), SourceId(4)), runner.started.map { it.start.sourceId })
    }

    @Test
    fun backgroundRequestPreparingItsSourceHoldsUpNeitherTheForegroundNorATrial() = runBlocking {
        val sessions = sessions()
        val preparing = CompletableDeferred<Unit>()
        // Reads a file or a key on its own thread, and does not notice that it was cancelled.
        val release = CountDownLatch(1)
        val preparations = AtomicInteger()
        val download = async(Dispatchers.Default) {
            sessions.lease("a", SourcePriority.Background) {
                if (preparations.incrementAndGet() == 1) {
                    preparing.complete(Unit)
                    withContext(Dispatchers.IO) { check(release.await(20, TimeUnit.SECONDS)) }
                }
                sourceStart(id = 3)
            }
        }
        try {
            withTimeout(10_000) { preparing.await() }
            withTimeout(5_000) { sessions.lease("b", SourcePriority.Foreground) { sourceStart(id = 2) } }.close()
            withTimeout(5_000) { sessions.alone { assertTrue(runner.started.none { it.alive }) } }
            // Started for the person meanwhile, so the download shares it and starts nothing it prepared.
            withTimeout(5_000) { sessions.lease("a", SourcePriority.Foreground) { sourceStart(id = 4) } }.close()
        } finally {
            release.countDown()
        }

        val lease = withTimeout(10_000) { download.await() }
        assertSame<RunningSource>(runner.started.last(), lease.source)
        assertEquals(listOf(SourceId(2), SourceId(4)), runner.started.map { it.start.sourceId })
        assertEquals(1, preparations.get())
        lease.close()
    }

    @Test
    fun answerThatArrivesOnceItsBackgroundCallerWasCancelledIsClosed() = runBlocking {
        val sessions = sessions()
        val lease = sessions.background("a")
        val asked = CompletableDeferred<Unit>()
        // An answer the source gives without noticing that it was cancelled.
        val answer = CountDownLatch(1)
        val closed = CompletableDeferred<Unit>()
        val caller = launch(Dispatchers.Default) {
            lease.call<AutoCloseable> {
                asked.complete(Unit)
                check(answer.await(10, TimeUnit.SECONDS))
                AutoCloseable { closed.complete(Unit) }
            }
        }
        withTimeout(10_000) { asked.await() }
        caller.cancel()
        answer.countDown()
        caller.join()
        withTimeout(10_000) { closed.await() }
    }

    @Test
    fun answerThatArrivedWhenItsBackgroundCallerWasCancelledIsClosedOnceAndOneTheCallerGotStaysOpen() = runBlocking {
        val sessions = sessions()
        val lease = sessions.background("a")
        val closes = AtomicInteger()
        lease.call<AutoCloseable> { AutoCloseable { closes.incrementAndGet() } }
        assertEquals(0, closes.get())

        val answer = CompletableDeferred<Unit>()
        val interceptor = CancellingOnResumption()
        val caller = launch(interceptor) {
            lease.call<AutoCloseable> {
                answer.await()
                interceptor.armed.set(true)
                AutoCloseable { closes.incrementAndGet() }
            }
        }
        interceptor.cancelling = caller
        // The call answers, and its caller is cancelled once it got the answer.
        answer.complete(Unit)
        withTimeout(10_000) { caller.join() }

        assertTrue(caller.isCancelled)
        assertEquals(1, closes.get())
    }

    /** Resumes where it is resumed. Once [armed], cancels [cancelling] just before the next resumption goes on with what it got. */
    private class CancellingOnResumption : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor {
        val armed = AtomicBoolean()
        lateinit var cancelling: Job

        override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> = object : Continuation<T> {
            override val context: CoroutineContext get() = continuation.context

            override fun resumeWith(result: Result<T>) {
                if (armed.compareAndSet(true, false)) cancelling.cancel()
                continuation.resumeWith(result)
            }
        }
    }
}
