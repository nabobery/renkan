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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadJobsTest {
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
        val jobs = DownloadJobs(DownloadExecution(), { queue }, { db }, {})
        val notices = JobNotices<Int>()
        var shown = notices.start(1, 1)
        start()
        val answer = jobs.run { notice -> notices.update(notice)?.let { shown = it } }
        assertEquals(retry, answer)
        assertEquals(kept, if (notices.end(1)) null else shown.content.text)
    }
}
