package app.renkan.library.offline

import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.downloads.CurrentNetwork
import app.renkan.library.downloads.DownloadHold
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadRequestStaleException
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.source.AccountChangedException
import app.renkan.source.ListedChapter
import app.renkan.source.ListedChapters
import app.renkan.source.StreamingFakeSources
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first

class ManualDownloadsTest {
    @Test
    fun pausingOneDiscardsAnUnsavedOutcomeBeforeDownloadAgain() = pauseBeforeDownloadAgain(all = false)

    @Test
    fun pausingAllDiscardsAnUnsavedOutcomeBeforeDownloadAgain() = pauseBeforeDownloadAgain(all = true)

    private fun pauseBeforeDownloadAgain(all: Boolean) = queueTest {
        val chapter = chapters(source()).first()
        val original = enqueue(chapter).single()
        val offlineStore = LazyOfflineStore { store }
        val policy = object : CurrentNetwork { override val kind = network }
        val runtime = DownloadRuntime({ db }, offlineStore::get, gateway, visible, policy, scope, remote = gateway)
        whenFree("CREATE TRIGGER refuse_finish BEFORE DELETE ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")
        try {
            val running = checkNotNull(runtime.open()).queue
            running.state.first { it.stopped == DownloadQueueStop.StatusNotSaved && it.running == null }
            visible.value = false
            running.hides.first { it > 0 }
            if (all) assertEquals(1, running.pauseAll()) else assertTrue(running.pause(original.id, DownloadState.Queued))
            assertEquals(DownloadStatus.Paused(DownloadPause.ByPerson), status(chapter))
            // A wake retries the unsaved outcome, which would delete the request before the pause. The pause marks that
            // outcome dropped, so the trigger goes only now, once the queue is not writing.
            whenFree("DROP TRIGGER refuse_finish")
            val resumed = runtime.readerRequests.downloadAgain(chapter)
            assertEquals(original.id, resumed.id)
            assertEquals(DownloadStatus.Queued(), resumed.status)
            network.value = NetworkKind.Metered
            running.observedNetwork.first { it == NetworkKind.Metered }
            visible.value = true
            running.state.first { it.hold == DownloadHold.Metered }
            assertEquals(resumed, request(chapter))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aMeteredNetworkHoldsNewResumedAndRetriedChaptersUntilAllowed() = queueTest {
        val source = source()
        val (edition, chapters) = edition(source)
        network.value = NetworkKind.Metered
        db.write {
            it.settings[DeviceSetting.UnmeteredOnly] = false
            it.settings.setOnlyUnmetered(edition, true)
        }
        start()
        val account = gateway.account(source)
        val first = queue.enqueueNext(source, account, edition, 1).single()
        val second = queue.enqueueNext(source, account, edition, 1).single()
        queue.state.first { it.hold == DownloadHold.MeteredForTitle }
        assertTrue(db.write { it.downloads.finish(second.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)) })
        assertTrue(queue.pause(first.id, DownloadState.Queued))
        queue.state.first { it.hold == null }
        assertTrue(queue.retry(second.id))
        queue.state.first { it.hold == DownloadHold.MeteredForTitle }
        assertEquals(1, queue.pauseAll())
        queue.state.first { it.hold == null }
        assertTrue(queue.moveTo(second.id, DownloadState.Paused, 0))
        assertEquals(2, queue.resumeAll())
        queue.state.first { it.hold == DownloadHold.MeteredForTitle }
        assertNull(queue.state.value.running)
        assertEquals(0, listings.get())
        for (chapter in chapters.take(2)) {
            assertEquals(DownloadStatus.Queued() to 0, request(chapter)?.let { it.status to it.attempts })
        }
        network.value = NetworkKind.Unmetered
        untilDownloaded(chapters.first())
        assertNull(request(chapters[1]))
        assertEquals("/b/2" to 0, requested.first())
    }

    @Test
    fun retryWaitsForAnEarlierAttemptToFinishRecording() = queueTest {
        val (chapter) = chapters(source())
        val (request) = enqueue(chapter)
        respond = { _, _ -> StreamingFakeSources.short(QueueFixture.IMAGES[0]) }
        val ending = CompletableDeferred<Unit>()
        val record = CompletableDeferred<Unit>()
        queue.beforeRecord = {
            ending.complete(Unit)
            record.await()
        }
        start()
        ending.await()
        visible.value = false
        db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)) }
        val retry = scope.async(start = CoroutineStart.UNDISPATCHED) { queue.retry(request.id) }
        record.complete(Unit)
        assertTrue(retry.await())
        queue.state.first { it.running == null }
        assertEquals(DownloadStatus.Queued() to 0, request(chapter)?.let { it.status to it.attempts })
    }

    @Test
    fun retryDiscardsAnEarlierOutcomeThatCouldNotBeStored() = queueTest {
        val (chapter) = chapters(source())
        val (request) = enqueue(chapter)
        respond = { _, _ -> StreamingFakeSources.short(QueueFixture.IMAGES[0]) }
        whenFree("CREATE TRIGGER refuse_retry BEFORE UPDATE OF attempts ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")
        start()
        queue.state.first { it.stopped == DownloadQueueStop.StatusNotSaved && it.running == null }
        whenFree("DROP TRIGGER refuse_retry")
        db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)) }
        val body = stalled(0)
        respond = { _, _ -> body.image(QueueFixture.IMAGES[0].size.toLong()) }
        assertTrue(queue.retry(request.id))
        body.stalled.await()
        assertEquals(DownloadStatus.Queued() to 0, request(chapter)?.let { it.status to it.attempts })
        assertTrue(queueWaits.isEmpty())
    }

    @Test
    fun aCompleteCopyOfEarlierPagesDoesNotSkipTheNewRevision() = queueTest {
        val source = source()
        val (edition, chapters) = edition(source)
        val first = chapters.first()
        assertEquals(ChapterDownloadResult.Complete, ChapterDownloader(gateway, store, db).download(first))
        val old = db.read { it.manifestRevisions(first).single().id }
        gateway.open(first, replacing = old).close()
        val latest = db.read { it.manifestRevisions(first).last().id }
        assertTrue(latest != old)
        val request = queue.enqueueNext(source, gateway.account(source), edition, 1).single()
        assertEquals(first, request.chapterId)
        assertEquals(latest, request.revisionId)
    }

    @Test
    fun noPicksStillRequiresTheSameSourceAndALiveEdition() = queueTest {
        val source = source()
        val other = source(1)
        val (edition, chapters) = edition(source)
        val account = gateway.account(source)
        queue.enqueue(source, account, chapters)
        assertFailsWith<DownloadRequestStaleException> { queue.enqueueNext(other, gateway.account(other), edition, 1) }
        db.write { it.removeEdition(edition, now) }
        assertFailsWith<DownloadRequestStaleException> { queue.enqueueNext(source, account, edition, 1) }
    }

    @Test
    fun repeatedNextFivePreviewsExactlyTheChaptersAdded() = queueTest {
        val source = source()
        server.chapters = { ListedChapters("Seed", List(6) { ListedChapter("/b/${it + 1}", "${it + 1}", it + 1f) }) }
        val (edition, ids) = edition(source)
        val downloads = DownloadController(db, gateway, queue, scope)
        val choice = ChapterChoice.Next(edition, 5)
        val account = gateway.account(source)
        for (expected in listOf(ids.take(5), ids.drop(5), emptyList())) {
            val preview = downloads.preview(source, choice).first()
            assertEquals(expected, preview)
            assertEquals(preview, queue.enqueueNext(source, account, edition, 5).map { it.chapterId })
        }
        assertEquals(ids, db.read { it.downloads.requests().map { request -> request.chapterId } })
    }

    @Test
    fun selectionSkipsDownloadedAndRequestedChaptersButAllowsReadChapters() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val downloads = DownloadController(db, gateway, queue, scope)
        assertEquals(ChapterDownloadResult.Complete, ChapterDownloader(gateway, store, db).download(ids[0]))
        val queued = db.write { it.downloads.enqueue(listOf(ids[1]), DownloadOrigin.Rule, now).single() }
        gateway.openForDownload(ids[2]).use { opening -> db.write { it.markRead(ids[2], opening.revision, 0) } }
        val choice = ChapterChoice.Selected(edition, ids.take(3))
        val preview = checkNotNull(downloads.preview(source, choice).first())
        assertEquals(listOf(ids[2]), preview)
        val added = queue.enqueue(AccountConfirmation(source, gateway.account(source)), choice, preview.size)
        assertEquals(preview, added.map { it.chapterId })
        assertEquals(listOf(queued) + added, db.read { it.downloads.requests() })
        assertEquals(emptyList(), downloads.preview(source, choice).first())
    }

    @Test
    fun selectionSkipsAChapterThatTheSourceStoppedListing() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val choice = ChapterChoice.Selected(edition, ids.take(2))
        val downloads = DownloadController(db, gateway, queue, scope)
        assertEquals(ids.take(2), downloads.preview(source, choice).first())
        server.chapters = { ListedChapters("Seed", listOf(ListedChapter("/b/2", "2", 2f))) }
        gateway.refresh(edition)

        assertEquals(listOf(ids[1]), downloads.preview(source, choice).first())
        val added = queue.enqueue(AccountConfirmation(source, gateway.account(source)), choice, 2)
        assertEquals(listOf(ids[1]), added.map { it.chapterId })
    }

    @Test
    fun aNegativeCountIsRejectedBeforeCheckingTheAccount() = queueTest {
        val source = source()
        val (edition) = edition(source)
        val confirmed = AccountConfirmation(source, gateway.account(source))
        gateway.beforeAccountWrite = { error("A negative count reached the account write") }
        assertFailsWith<IllegalArgumentException> { queue.enqueue(confirmed, ChapterChoice.Next(edition, 1), -1) }
    }

    @Test
    fun oneOfTwoSelectedChaptersIsAlreadyQueuedAtCommit() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val downloads = DownloadController(db, gateway, queue, scope)
        val choice = ChapterChoice.Selected(edition, ids.take(2))
        val preview = checkNotNull(downloads.preview(source, choice).first())
        assertEquals(ids.take(2), preview)
        gateway.beforeAccountWrite = { enqueue(ids.first()) }
        downloads.start(AccountConfirmation(source, gateway.account(source)), choice, preview.size)
        assertEquals("Added 1 chapter instead of 2.", downloads.message.first { it != null })
        assertEquals(ids.take(2), db.read { it.downloads.requests().map { request -> request.chapterId } })
    }

    @Test
    fun aChapterFromAnotherSourceRefusesTheWholeSelection() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val other = chapters(source(1)).first()
        val choice = ChapterChoice.Selected(edition, listOf(ids.first(), other))
        val downloads = DownloadController(db, gateway, queue, scope)
        assertNull(downloads.preview(source, choice).first())
        assertFailsWith<DownloadRequestStaleException> {
            queue.enqueue(AccountConfirmation(source, gateway.account(source)), choice, 2)
        }
        assertTrue(db.read { it.downloads.requests().isEmpty() })
    }

    @Test
    fun aRequestArrivingAfterConfirmationReportsZeroAdded() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val downloads = DownloadController(db, gateway, queue, scope)
        val choice = ChapterChoice.Selected(edition, ids.take(1))
        val preview = checkNotNull(downloads.preview(source, choice).first())
        assertEquals(1, preview.size)
        gateway.beforeAccountWrite = { enqueue(ids.first()) }
        downloads.start(AccountConfirmation(source, gateway.account(source)), choice, preview.size)
        assertEquals("Added 0 chapters instead of 1.", downloads.message.first { it != null })
        assertEquals(ids.first(), db.read { it.downloads.requests().single().chapterId })
    }

    @Test
    fun cancellationAfterConfirmationCannotIncreaseTheShownCount() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val downloads = DownloadController(db, gateway, queue, scope)
        val first = enqueue(ids[0], ids[1]).first()
        enqueue(ids[2])
        val choice = ChapterChoice.Next(edition, 5)
        val preview = checkNotNull(downloads.preview(source, choice).first())
        assertEquals(listOf(ids.last()), preview)
        gateway.beforeAccountWrite = { queue.cancel(first.id, DownloadState.Queued) }
        downloads.start(AccountConfirmation(source, gateway.account(source)), choice, preview.size)
        assertEquals("Added 1 chapter.", downloads.message.first { it != null })
        assertEquals(listOf(ids[1], ids[2], ids[0]), db.read { it.downloads.requests().map { request -> request.chapterId } })
    }

    @Test
    fun nextUnreadSkipsCompleteCopiesAndExistingRequestsWithoutSpendingTheirPlaces() = queueTest {
        val source = source()
        server.chapters = { ListedChapters("Seed", List(9) { ListedChapter("/b/${it + 1}", "${it + 1}", it + 1f) }) }
        val (edition, ids) = edition(source)
        assertEquals(ChapterDownloadResult.Complete, ChapterDownloader(gateway, store, db).download(ids[0]))
        val (existing) = enqueue(ids[1])
        db.write { it.downloads.pause(existing.id, DownloadState.Queued) }

        val downloads = DownloadController(db, gateway, queue, scope)
        val preview = downloads.preview(source, ChapterChoice.Next(edition, 5)).first()
        val picked = queue.enqueueNext(source, gateway.account(source), edition, 5)
        assertEquals(preview, picked.map { it.chapterId })

        assertEquals(ids.drop(2).take(5), picked.map { it.chapterId })
        assertTrue(picked.all { it.origin == DownloadOrigin.Person })
        assertEquals(ids.drop(1).take(6), db.read { it.downloads.requests().map { request -> request.chapterId } })
        assertEquals(DownloadStatus.Paused(DownloadPause.ByPerson), status(ids[1]))
    }

    @Test
    fun aGapBeforeACompletionIsPickedAndLaterReorderingDoesNotChangeTheRequest() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        for (chapter in listOf(ids[0], ids[2])) {
            gateway.openForDownload(chapter).use { opening -> db.write { it.markRead(chapter, opening.revision, 0) } }
        }
        val account = gateway.account(source)
        assertEquals(ids[1], queue.enqueueNext(source, account, edition, 1).single().chapterId)
        server.chapters = { ListedChapters("Seed", listOf(4, 2, 1).map { ListedChapter("/b/$it", "$it", it.toFloat()) }) }
        gateway.refresh(edition)
        db.write { it.resetReading(ids[0], 0) }
        assertEquals(listOf(ids[3], ids[0]), queue.enqueueNext(source, account, edition, 10).map { it.chapterId })
        assertEquals(listOf(ids[1], ids[3], ids[0]), db.read { it.downloads.requests().map { request -> request.chapterId } })
    }

    @Test
    fun bothTranslationsCountAndOnlyTheFirstTenAreStored() = queueTest {
        val source = source()
        server.chapters = {
            ListedChapters("Seed", List(12) {
                ListedChapter("/b/$it", "Part", (it / 2).toFloat(), listOf(if (it % 2 == 0) "A" else "B"))
            })
        }
        val (edition) = edition(source)
        val order = db.read { it.remote.remoteChapters(edition).map { chapter -> chapter.chapterId } }
        assertEquals(order.take(10), queue.enqueueNext(source, gateway.account(source), edition, 10).map { it.chapterId })
    }

    @Test
    fun nothingUnreadAddsNothing() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        for (chapter in ids) {
            gateway.openForDownload(chapter).use { opening -> db.write { it.markRead(chapter, opening.revision, 0) } }
        }
        assertTrue(queue.enqueueNext(source, gateway.account(source), edition, 10).isEmpty())
        assertTrue(db.read { it.downloads.requests().isEmpty() })
    }

    @Test
    fun nextUnreadChecksTheAccountShownToThePerson() = queueTest {
        val source = source()
        val (edition) = edition(source)
        val account = gateway.account(source)
        gateway.changeSecret(source, "different")
        assertFailsWith<AccountChangedException> { queue.enqueueNext(source, account, edition, 1) }
        assertTrue(db.read { it.downloads.requests().isEmpty() })
    }

    @Test
    fun pauseEndsTheRunningPageAndSpendsNoAttempt() = queueTest {
        val (chapter) = chapters(source())
        val body = stalled(1)
        respond = { _, index -> if (index == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        val (request) = enqueue(chapter)
        start()
        body.stalled.await()
        assertTrue(queue.pause(request.id, DownloadState.Queued))
        assertTrue(body.closed.isCompleted)
        assertNull(queue.state.value.running)
        assertEquals(DownloadStatus.Paused(DownloadPause.ByPerson), status(chapter))
        assertEquals(0, request(chapter)?.attempts)
        assertEquals(listOf(0), kept(chapter))
        assertEquals(listOf("0"), names())
    }

    @Test
    fun pauseAllEndsTheAttemptAndResumeAllWakesTheQueueInTheNewOrder() = queueTest {
        val (one, two) = chapters(source())
        val body = stalled(0)
        respond = { _, _ -> body.image(QueueFixture.IMAGES[0].size.toLong()) }
        val (first, second) = enqueue(one, two)
        start()
        body.stalled.await()
        assertEquals(2, queue.pauseAll())
        assertTrue(body.closed.isCompleted)
        assertNull(queue.state.value.running)
        assertFalse(queue.moveTo(second.id, DownloadState.Queued, 0))
        assertTrue(queue.moveTo(second.id, DownloadState.Paused, 0))
        assertEquals(listOf(second.id, first.id), db.read { it.downloads.requests().map { request -> request.id } })
        respond = { _, index -> StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        assertEquals(2, queue.resumeAll())
        untilDownloaded(one)
        assertNull(request(two))
        assertEquals("/b/2" to 0, requested[1])
    }

    @Test
    fun retryClearsSpentAttemptsAndWakesTheQueue() = queueTest {
        val (one) = chapters(source())
        val (request) = enqueue(one)
        db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Fail(DownloadFailure.RetriesExhausted)) }
        val body = stalled(0)
        respond = { _, _ -> body.image(QueueFixture.IMAGES[0].size.toLong()) }
        start()
        assertTrue(queue.retry(request.id))
        body.stalled.await()
        assertEquals(0, request(one)?.attempts)
        assertFalse(queue.retry(request.id))
        assertTrue(queue.cancel(request.id, DownloadState.Queued))
        assertTrue(body.closed.isCompleted)
        assertNull(request(one))
    }
}
