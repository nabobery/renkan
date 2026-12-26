package app.renkan.library.offline

import app.renkan.library.downloads.DownloadHold
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred

class DownloadJobQueueTest {
    @Test
    fun aFreshIdleCheckWaitsThroughBothChaptersAndTheirCommits() = queueTest {
        val (one, two) = chapters(source())
        start()
        queue.awaitIdle()
        enqueue(one, two)
        val end = queue.awaitIdle()
        assertNull(end.hold)
        assertFalse(end.retryDue)
        assertNull(request(one))
        assertNull(request(two))
        assertEquals(6, requested.size)
    }

    @Test
    fun aJobCanYieldWhileTheQueueWaitsForTimeOrNetwork() = queueTest {
        val (one) = chapters(source())
        val (request) = enqueue(one)
        network.value = NetworkKind.Metered
        start()
        assertEquals(DownloadHold.Metered, queue.awaitIdle().hold)
        val until = CompletableDeferred<Unit>()
        queueWait = { until.await() }
        db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.RetryAt(now + 1.minutes)) }
        network.value = NetworkKind.Unmetered
        assertTrue(queue.awaitIdle().retryDue)
        assertEquals(0, listings.get())
    }
}
