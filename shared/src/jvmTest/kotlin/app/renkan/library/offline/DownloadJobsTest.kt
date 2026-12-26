package app.renkan.library.offline

import app.renkan.library.downloads.DownloadExecution
import app.renkan.library.downloads.DownloadJobs
import app.renkan.library.downloads.JobNotices
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadState
import app.renkan.source.SourceFailure
import app.renkan.source.SourceProblem
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DownloadJobsTest {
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
        val retry = jobs.run(1) { notice ->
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
        assertEquals(DownloadQueueStop.StatusNotSaved, queue.state.value.stopped)
    }

    private suspend fun QueueFixture.checkJob(retry: Boolean, kept: String? = null) {
        val execution = DownloadExecution()
        execution.acquire(1)
        val jobs = DownloadJobs(execution, { queue }, { db }, {})
        val notices = JobNotices<Int>()
        var shown = notices.start(1, 1)
        start()
        val answer = jobs.run(1) { notice -> notices.update(notice)?.let { shown = it } }
        execution.release(1)
        assertEquals(retry, answer)
        assertEquals(kept, if (notices.end(1)) null else shown.content.text)
    }
}
