package app.renkan.library.offline

import app.renkan.library.downloads.DesktopNetworkPolicy
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.source.SourceFailure
import app.renkan.source.SourceProblem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadRecoveryTest {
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
        for (chapter in listOf(one, two)) {
            files.corrupt = true
            val (request) = enqueue(chapter)
            withScheduler { queue, calls ->
                assertEquals(DownloadQueueStop.StorageUnavailable, queue.awaitIdle().stopped)
                if (chapter == two) queue.cancel(request.id, DownloadState.Queued)
                files.corrupt = false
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
