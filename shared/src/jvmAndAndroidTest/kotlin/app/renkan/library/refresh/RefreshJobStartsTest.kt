package app.renkan.library.refresh

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** A stop and the end of one start of the job: only one of them reports it, and a stop says whether it runs again. */
class RefreshJobStartsTest {
    private val job = Job()
    private val scope = CoroutineScope(job + Dispatchers.Default)
    private val finished = CopyOnWriteArrayList<Pair<Int, Boolean>>()

    @AfterTest
    fun cleanUp() = scope.cancel()

    private suspend fun settled() = withTimeout(10_000) { job.children.toList().joinAll() }

    @Test
    fun aStartThatEndsReportsItsAnswerOnce() = runBlocking {
        val starts = RefreshJobStarts<Int>(scope) { retry -> true.also(retry) }

        starts.start(1) { finished += 1 to it }
        settled()

        assertEquals(listOf(1 to true), finished)
    }

    @Test
    fun aStopThatArrivesAfterTheEndGetsTheAnswerTheEndGave() = runBlocking {
        val answer = CompletableDeferred<Boolean>()
        val starts = RefreshJobStarts<Int>(scope) { retry -> answer.await().also(retry) }

        // Android may deliver a stop queued before it handles the end that was reported first.
        answer.complete(true)
        starts.start(1) { finished += 1 to it }
        settled()

        assertTrue(starts.stop(1))
        // The answer goes to one stop only.
        assertFalse(starts.stop(1))
        assertEquals(listOf(1 to true), finished)
    }

    @Test
    fun aStopAfterAnEndThatAskedForNothingGetsFalse() = runBlocking {
        val starts = RefreshJobStarts<Int>(scope) { retry -> false.also(retry) }

        starts.start(1) { finished += 1 to it }
        settled()

        assertFalse(starts.stop(1))
    }

    @Test
    fun aNewStartForgetsTheAnswerOfTheOneBefore() = runBlocking {
        val again = CompletableDeferred<Unit>()
        var first = true
        val starts = RefreshJobStarts<Int>(scope) { retry ->
            if (first) {
                first = false
                true.also(retry)
            } else {
                retry(false)
                again.complete(Unit)
                awaitCancellation()
            }
        }
        starts.start(1) { finished += 1 to it }
        settled()

        starts.start(1) { finished += 1 to it }
        withTimeout(10_000) { again.await() }

        // The replacement answers, and nothing of the start before it is left for a later stop.
        assertFalse(starts.stop(1))
        settled()
        assertFalse(starts.stop(1))
        assertEquals(listOf(1 to true), finished)
    }

    @Test
    fun aStopAfterTheRunWaitedForItsConditionsAsksToRunAgain() = runBlocking {
        val held = CompletableDeferred<Unit>()
        val starts = RefreshJobStarts<Int>(scope) { retry ->
            retry(true)
            // The run waited, unfinished, and the job still tells of it before it ends.
            retry(true)
            held.complete(Unit)
            awaitCancellation()
        }

        starts.start(1) { finished += 1 to it }
        withTimeout(10_000) { held.await() }

        assertTrue(starts.stop(1))
        settled()
        assertEquals(emptyList(), finished)
    }

    @Test
    fun aStopDuringCleanupIsNotFollowedByTheEnd() = runBlocking {
        val cleaning = CompletableDeferred<Unit>()
        val cleaned = CompletableDeferred<Unit>()
        val starts = RefreshJobStarts<Int>(scope) { retry ->
            retry(false)
            withContext(NonCancellable) {
                cleaning.complete(Unit)
                cleaned.await()
            }
            false
        }

        starts.start(1) { finished += 1 to it }
        withTimeout(10_000) { cleaning.await() }

        assertFalse(starts.stop(1))
        cleaned.complete(Unit)
        settled()
        assertEquals(emptyList(), finished)
    }

    @Test
    fun startsOfTwoJobsAreTheirOwn() = runBlocking {
        val answered = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val starts = RefreshJobStarts<Int>(scope) { retry ->
            retry(true)
            answered.complete(Unit)
            second.await()
            true
        }

        starts.start(1) { finished += 1 to it }
        withTimeout(10_000) { answered.await() }
        starts.start(2) { finished += 2 to it }

        assertTrue(starts.stop(1))
        second.complete(Unit)
        settled()
        assertEquals(listOf(2 to true), finished)
    }
}
