package app.renkan.library.offline

import app.renkan.library.downloads.DownloadHold
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadRequest
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class ReaderDownloadRequestsTest {
    private suspend fun QueueFixture.idleQueue(): Downloads {
        val controls = DownloadController(db, gateway, queue, scope)
        grouping = { awaitCancellation() }
        network.value = NetworkKind.Metered
        start()
        queue.state.first { it.hold == DownloadHold.Metered }
        network.value = NetworkKind.Unmetered
        queue.state.first { it.hold == null && it.running == null }
        return Downloads({ db }, { store }, gateway, onRequested = controls::personRequested)
    }

    private suspend fun QueueFixture.changedPages(chapter: ChapterId): DownloadRequest {
        gateway.open(chapter).close()
        val request = enqueue(chapter).single()
        assertTrue(db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.PagesChanged)) })
        gateway.open(chapter, replacing = request.revisionId).close()
        return request
    }

    @Test
    fun downloadAgainWakesAnIdleVisibleQueue() = queueTest {
        val chapter = chapters(source()).first()
        val request = idleQueue().downloadAgain(chapter)
        withTimeout(10.seconds) { queue.state.first { it.running == request.id } }
    }

    @Test
    fun useNewPagesWakesAnIdleVisibleQueue() = queueTest {
        val chapter = chapters(source()).first()
        val request = changedPages(chapter)
        assertEquals(NewDownloadPages.Queued, idleQueue().useNewPages(chapter))
        withTimeout(10.seconds) { queue.state.first { it.running == request.id } }
    }

    @Test
    fun onlyChangesSignalAndAFailedSignalKeepsBothCommittedResults() = queueTest {
        val (one, two) = chapters(source())
        val failed = changedPages(two)
        val seen = mutableListOf<List<DownloadRequest>>()
        val actions = Downloads({ db }, { store }, gateway, onRequested = {
            seen += db.read { it.downloads.requests() }
            error("Could not start the queue")
        })

        val requested = actions.downloadAgain(one)
        assertEquals(requested, request(one))
        assertEquals(requested, seen.single().single { it.chapterId == one })
        assertEquals(requested, actions.downloadAgain(one))
        assertEquals(NewDownloadPages.Stale, actions.useNewPages(one))
        assertEquals(1, seen.size)

        assertEquals(NewDownloadPages.Queued, actions.useNewPages(two))
        val retried = seen.last().single { it.id == failed.id }
        assertEquals(DownloadStatus.Queued(), retried.status)
        assertEquals(retried, request(two))
        assertEquals(2, seen.size)
    }

    @Test
    fun aChangeOfOriginSignalsAndCancellationPropagatesAfterTheCommit() = queueTest {
        val chapter = chapters(source()).first()
        db.write { it.downloads.enqueue(listOf(chapter), DownloadOrigin.Rule, now) }
        val actions = Downloads({ db }, { store }, gateway, onRequested = { throw CancellationException() })
        assertFailsWith<CancellationException> { actions.downloadAgain(chapter) }
        assertEquals(DownloadOrigin.Person, request(chapter)?.origin)
    }
}
