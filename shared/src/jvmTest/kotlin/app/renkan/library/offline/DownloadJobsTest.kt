package app.renkan.library.offline

import app.renkan.library.downloads.DesktopNetworkPolicy
import app.renkan.library.downloads.DownloadExecution
import app.renkan.library.downloads.DownloadJobs
import app.renkan.library.downloads.JobNotices
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadState
import app.renkan.source.SourceFailure
import app.renkan.source.SourceProblem
import app.renkan.testing.Gate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class DownloadJobsTest {
    @Test
    fun aJobThatAllowsMobileDataHandsOffToUnmeteredWorkInsteadOfRetrying() = queueTest {
        network.value = NetworkKind.Metered
        enqueue(chapters(source()).first())
        val execution = DownloadExecution()
        var replacements = 0
        val jobs = DownloadJobs(execution, { queue }, { db }, {}, onUnmeteredRequired = { replacements++ })
        start()
        execution.acquire(1, unmeteredOnly = false)
        assertFalse(jobs.run(1, unmeteredOnly = false) {})
        execution.release(1)
        assertEquals(1, replacements)
        execution.acquire(2, unmeteredOnly = true)
        assertTrue(jobs.run(2, unmeteredOnly = true) {})
        execution.release(2)
        assertEquals(1, replacements)
        assertTrue(requested.isEmpty())
    }

    @Test
    fun stoppingTheLastJobWaitsForTheActiveDownloadToCloseBeforeReleasingItsSource() = stoppingDownload { execution, active, close ->
        val released = scope.async(start = CoroutineStart.UNDISPATCHED) {
            execution.releaseAfterStop(active) { assertNull(active.state.value.running) }
        }
        assertFalse(released.isCompleted)
        close.complete(Unit)
        released.await()
    }

    @Test
    fun returningToTheForegroundEndsTheWaitForACancelledAttempt() = stoppingDownload { execution, active, _ ->
        val released = scope.async(start = CoroutineStart.UNDISPATCHED) {
            execution.releaseAfterStop(active) { assertTrue(active.state.value.running != null) }
        }
        assertFalse(released.isCompleted)
        execution.shown(true)
        withTimeout(1_000) { released.await() }
    }

    @Test
    fun aStuckAttemptCannotPreventSourceCleanup() = stoppingDownload { execution, active, _ ->
        var released = false
        withTimeout(10_000) {
            execution.releaseAfterStop(active) { released = true }
        }
        assertTrue(released)
    }

    private fun stoppingDownload(
        check: suspend QueueFixture.(DownloadExecution, DownloadQueue, CompletableDeferred<Unit>) -> Unit,
    ) = queueTest {
        val (chapter) = chapters(source())
        enqueue(chapter)
        val execution = DownloadExecution()
        val runtime = DownloadRuntime({ db }, { store }, gateway, execution.mayRun, DesktopNetworkPolicy(), scope)
        val reading = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        val close = CompletableDeferred<Unit>()
        respond = { _, _ ->
            reading.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    closing.complete(Unit)
                    close.await()
                }
            }
        }
        try {
            val active = checkNotNull(runtime.open()).queue
            execution.acquire(1)
            reading.await()
            execution.release(1)
            closing.await()
            check(execution, active, close)
            assertTrue(request(chapter) != null)
        } finally {
            close.complete(Unit)
            runtime.close()
        }
    }

    @Test
    fun aRequestAtTheFinalNoticeGetsAnotherDrainBeforeTheJobFinishes() = queueTest {
        val (chapter) = chapters(source())
        val execution = DownloadExecution()
        execution.acquire(1)
        val jobs = DownloadJobs(execution, { queue }, { db }, {})
        // Hold the first empty pick until the observer has shown its initial state.
        val observing = CountDownLatch(1)
        queue.beforePick = { check(observing.await(5, TimeUnit.SECONDS)) }
        start()
        var empty = 0
        val retry = jobs.run(1, unmeteredOnly = true) { notice ->
            if (notice == null) {
                when (++empty) {
                    1 -> observing.countDown()
                    2 -> {
                        runBlocking { enqueue(chapter) }
                        assertTrue(execution.requestIfHeld(1, unmeteredOnly = true))
                    }
                }
            }
        }
        assertFalse(retry)
        assertTrue(empty >= 3)
        assertNull(request(chapter))
        assertEquals(3, requested.size)
        assertFalse(execution.requestIfHeld(1, unmeteredOnly = true))
        execution.release(1)
    }

    @Test
    fun drainedRemovesTheNoticeAndFinishes() = queueTest {
        val (chapter) = chapters(source())
        enqueue(chapter)
        checkJob(retry = false)
        assertNull(request(chapter))
        assertEquals(3, requested.size)
    }

    @Test
    fun signInKeepsTheNoticeWithoutRetrying() = queueTest {
        listed = { throw SourceFailure(SourceProblem.SignInNeeded) }
        enqueue(chapters(source()).first())
        checkJob(retry = false, kept = "1 requires sign-in")
    }

    @Test
    fun failedOnlyKeepsTheNoticeWithoutRetrying() = queueTest {
        val (request) = enqueue(chapters(source()).first())
        db.write {
            assertTrue(it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)))
        }
        checkJob(retry = false, kept = "1 chapter could not be downloaded")
    }

    @Test
    fun meteredRemovesTheNoticeAndRetries() = queueTest {
        network.value = NetworkKind.Metered
        enqueue(chapters(source()).first())
        checkJob(retry = true)
    }

    @Test
    fun fullStorageRemovesTheNoticeWithoutRetrying() = queueTest {
        files.free = QueueFixture.HEADROOM
        enqueue(chapters(source()).first())
        checkJob(retry = false)
        assertEquals(DownloadQueueStop.StorageFull, queue.state.value.stopped)
    }

    @Test
    fun unsavedStatusRemovesTheNoticeAndRetries() = queueTest {
        clock = { error("Cannot check the time") }
        enqueue(chapters(source()).first())
        checkJob(retry = true)
        // A wake after the job's last check starts another turn, which stores the unsaved check and clears the stop
        // before its pick fails again, so the queue's state can show no stop. An idle check says why it stopped.
        val picking = CompletableDeferred<Unit>()
        val pick = Gate("the next pick")
        queue.beforePick = {
            picking.complete(Unit)
            pick.pass(10.seconds)
        }
        try {
            queue.wake()
            picking.await()
            val idle = scope.async(start = CoroutineStart.UNDISPATCHED) { queue.awaitIdle() }
            pick.release()
            assertEquals(DownloadQueueStop.StatusNotSaved, idle.await().stopped)
        } finally {
            pick.release()
        }
        pick.open()
    }

    private suspend fun QueueFixture.checkJob(retry: Boolean, kept: String? = null) {
        val execution = DownloadExecution()
        execution.acquire(1)
        val jobs = DownloadJobs(execution, { queue }, { db }, {})
        val notices = JobNotices<Int>()
        var shown = notices.start(1, 1)
        start()
        val answer = jobs.run(1, unmeteredOnly = true) { notice -> notices.update(notice)?.let { shown = it } }
        execution.release(1)
        assertEquals(retry, answer)
        assertEquals(kept, if (notices.end(1)) null else shown.content.text)
    }
}
