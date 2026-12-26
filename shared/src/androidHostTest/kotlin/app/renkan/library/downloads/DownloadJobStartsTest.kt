package app.renkan.library.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class DownloadJobStartsTest {
    private val execution = DownloadExecution()

    @Test
    fun hidingDoesNotStopAJobAndItsStopGivesUpTheQueueImmediately() = runBlocking {
        withTimeout(5000) {
            execution.shown(true)
            val starts = DownloadJobStarts(this, execution)
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            starts.start(1, {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }) { error("A stopped job finished") }
            entered.await()
            execution.shown(false)
            assertTrue(execution.mayRun.value)
            assertTrue(starts.stop(1))
            assertFalse(execution.mayRun.value)
            cancelled.await()
            assertFalse(starts.stop(1))
            execution.shown(true)
            assertTrue(execution.mayRun.value)
        }
    }

    @Test
    fun stopBeforeDispatchPreventsWorkAndKeepsTheForegroundRunning() = runBlocking {
        execution.shown(true)
        val starts = DownloadJobStarts(this, execution)
        starts.start(1, { error("Started after stop") }) { error("Finished after stop") }
        assertTrue(starts.stop(1))
        assertTrue(execution.mayRun.value)
        execution.shown(false)
        assertFalse(execution.mayRun.value)
    }

    @Test
    fun endingOneJobCannotTakeTheQueueFromAnother() = runBlocking {
        val starts = DownloadJobStarts(this, execution)
        starts.start(1, { awaitCancellation() }) { error("Stopped") }
        starts.start(2, { awaitCancellation() }) { error("Stopped") }
        assertTrue(starts.stop(1))
        assertTrue(execution.mayRun.value)
        starts.close()
        assertFalse(execution.mayRun.value)
    }

    @Test
    fun aStopQueuedBeforeAndroidHandledCompletionGetsThatAnswerOnce() = runBlocking {
        withTimeout(5000) {
            val starts = DownloadJobStarts(this, execution)
            for (answer in listOf(true, false)) {
                val ended = CompletableDeferred<Boolean>()
                starts.start(1, { answer }) { ended.complete(it) }
                assertEquals(answer, ended.await())
                assertFalse(execution.mayRun.value)
                assertEquals(answer, starts.stop(1))
                assertFalse(starts.stop(1))
            }
        }
    }

    @Test
    fun aStopDuringCleanupAlreadyKnowsTheQueueDrained() = runBlocking {
        withTimeout(5000) {
            val starts = DownloadJobStarts(this, execution)
            val cleaning = CompletableDeferred<Unit>()
            val done = CompletableDeferred<Unit>()
            val job = starts.start(1, { false }, release = {
                cleaning.complete(Unit)
                done.await()
            }) { error("Stopped during cleanup") }
            cleaning.await()
            val answer = starts.stop(1)
            done.complete(Unit)
            job.join()
            assertFalse(answer)
            assertFalse(execution.mayRun.value)
        }
    }

    @Test
    fun aStoppedStartReturningLateCannotFinishOrReleaseItsSuccessor() = runBlocking {
        withTimeout(5000) {
            val starts = DownloadJobStarts(this, execution)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val old = starts.start(1, {
                withContext(NonCancellable) {
                    entered.complete(Unit)
                    release.await()
                }
                false
            }) { error("Old completion reached Android") }
            entered.await()
            assertTrue(starts.stop(1))
            starts.start(1, { awaitCancellation() }) { error("New start finished") }
            release.complete(Unit)
            old.join()
            assertTrue(execution.mayRun.value)
            assertTrue(starts.stop(1))
            assertFalse(execution.mayRun.value)
        }
    }
}
