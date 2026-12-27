package app.renkan.library.offline

import app.renkan.library.downloads.DesktopNetworkPolicy
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.SiteOrigin
import app.renkan.source.SourceFailure
import app.renkan.source.SourceProblem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class DownloadRecoveryTest {
    @Test
    fun siteApprovalWhileHiddenSchedulesWorkWithoutStartingTheDownload() = queueTest {
        val source = website()
        val (chapter) = chapters(source)
        listed = { throw SourceFailure(SourceProblem.OriginNotApproved) }
        enqueue(chapter)
        val scheduled = CompletableDeferred<Boolean>()
        val runtime = DownloadRuntime(
            { db }, { store }, gateway, visible, DesktopNetworkPolicy(), scope,
            onPersonRequested = { scheduled.complete(it) },
        )
        try {
            val queue = checkNotNull(runtime.open()).queue
            queue.awaitIdle()
            assertEquals(DownloadStatus.Waiting(DownloadWait.SiteNotApproved), status(chapter))
            visible.value = false
            queue.hides.first { it > 0 }
            val picks = queue.picks.get()
            listed = {}
            gateway.approveSite(source, SiteOrigin.of("https://images.example")!!)

            assertTrue(withTimeout(5_000) { scheduled.await() })
            assertEquals(DownloadStatus.Queued(), status(chapter))
            assertEquals(picks, queue.picks.get())
            assertTrue(requested.isEmpty())

            visible.value = true
            queue.awaitIdle()
            assertNull(request(chapter))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aSourceChangeSchedulesOnlyRequestsThatResume() = queueTest {
        val (chapter) = chapters(source())
        listed = { throw SourceFailure(SourceProblem.SignInNeeded) }
        enqueue(chapter)
        withScheduler { queue, calls ->
            queue.awaitIdle()
            assertEquals(DownloadStatus.Waiting(DownloadWait.SignInNeeded), status(chapter))
            assertTrue(calls.isEmpty())
            db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
            listed = {}
            queue.sourcesHaveChanged()
            queue.awaitIdle()
            assertNull(request(chapter))
            queue.sourcesHaveChanged()
            queue.awaitIdle()
            assertEquals(listOf(false to 1), calls)
        }
    }

    @Test
    fun freeingSpaceSchedulesTheQueuedChapterOnlyOnce() = queueTest {
        val (chapter) = chapters(source())
        files.free = QueueFixture.HEADROOM
        enqueue(chapter)
        withScheduler { queue, calls ->
            assertEquals(DownloadQueueStop.StorageFull, queue.awaitIdle().stopped)
            queue.shown()
            assertEquals(DownloadQueueStop.StorageFull, queue.awaitIdle().stopped)
            assertTrue(calls.isEmpty())
            files.free = 1_000_000
            queue.shown()
            queue.awaitIdle()
            assertNull(request(chapter))
            queue.shown()
            queue.awaitIdle()
            assertEquals(listOf(true to 1), calls)
        }
    }

    @Test
    fun availableStorageSchedulesOnlyWhileWorkRemains() = queueTest {
        val (one, two) = chapters(source())
        val free = files.free
        for (chapter in listOf(one, two)) {
            files.corrupt = true
            withScheduler { queue, calls ->
                // A late initial visibility check must still find no room until we restore storage.
                queue.beforeRecord = {
                    queue.beforeRecord = {}
                    files.free = QueueFixture.HEADROOM
                }
                val (request) = enqueue(chapter)
                assertEquals(DownloadQueueStop.StorageUnavailable, queue.awaitIdle().stopped)
                if (chapter == two) queue.cancel(request.id, DownloadState.Queued)
                files.corrupt = false
                files.free = free
                queue.shown()
                assertNull(queue.awaitIdle().stopped)
                assertNull(request(chapter))
                assertEquals(if (chapter == one) listOf(true to 1) else emptyList(), calls)
            }
        }
    }

    private suspend fun QueueFixture.withScheduler(check: suspend (DownloadQueue, List<Pair<Boolean, Int>>) -> Unit) {
        val calls = mutableListOf<Pair<Boolean, Int>>()
        val runtime = DownloadRuntime(
            { db }, { store }, gateway, visible, DesktopNetworkPolicy(), scope,
            onPersonRequested = { strict ->
                calls += strict to db.read { reader -> reader.downloads.requests().count { it.status is DownloadStatus.Queued } }
                error("Scheduling refused")
            },
        )
        try {
            check(checkNotNull(runtime.open()).queue, calls)
        } finally {
            runtime.close()
        }
    }
}
