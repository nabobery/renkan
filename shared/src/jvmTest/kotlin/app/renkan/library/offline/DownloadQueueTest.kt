package app.renkan.library.offline

import app.renkan.library.downloads.ChapterChoice
import app.renkan.library.storage.AccountConfirmation
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadOrigin
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.rawExecuteBetweenTransactions
import app.renkan.source.DownloadOpening
import app.renkan.source.DownloadSource
import app.renkan.source.SourceFailure
import app.renkan.source.SourcePreemptedException
import app.renkan.source.SourceProblem
import app.renkan.source.StreamingFakeSources
import app.renkan.testing.Gate
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

class DownloadQueueTest {

    /** Runs [action] each time a download closes its opening, which it does after its last page or failure and before the queue records it. */
    private fun QueueFixture.onClose(action: () -> Unit) {
        downloads = object : DownloadSource by gateway {
            override suspend fun openForDownload(chapterId: ChapterId): DownloadOpening {
                val opening = gateway.openForDownload(chapterId)
                return object : DownloadOpening by opening {
                    override fun close() {
                        action()
                        opening.close()
                    }
                }
            }
        }
    }

    @Test
    fun queuedChaptersAreDownloadedOneAtATimeInQueueOrder() = queueTest {
        val (one, two) = chapters(source())
        enqueue(two, one)
        start()

        untilDownloaded(one)
        untilDownloaded(two)

        assertEquals(listOf("/b/2" to 0, "/b/2" to 1, "/b/2" to 2, "/b/1" to 0, "/b/1" to 1, "/b/1" to 2), requested)
        assertEquals(listOf(0, 1, 2), kept(one))
        assertEquals(listOf(0, 1, 2), kept(two))
        assertEquals(DownloadQueueState(), queue.state.value)
        assertEquals(emptyList(), queueWaits)
    }

    @Test
    fun oneQueueRunsOnce() = queueTest {
        start()
        assertFailsWith<IllegalStateException> { queue.start(scope) }
    }

    @Test
    fun aFailedAttemptIsTriedAgainAfterItsWaitAndFailsOnceItsAttemptsAreSpent() = queueTest {
        val (one) = chapters(source())
        respond = { key, index -> if (index == 1) StreamingFakeSources.short(QueueFixture.IMAGES[1]) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        val firstWait = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        queueWait = { if (!waiting.isCompleted) { waiting.complete(Unit); withTimeout(10.seconds) { firstWait.await() } }; now += it }
        enqueue(one)
        start()

        withTimeout(10.seconds) { waiting.await() }
        val first = assertNotNull(request(one))
        assertEquals(1, first.attempts)
        assertEquals(DownloadStatus.Queued(now + 1.minutes), first.status)
        val asked = requested.size
        delay(QueueFixture.QUIET)
        assertEquals(asked, requested.size, "nothing is asked before the wait ends")

        firstWait.complete(Unit)
        untilStatus(one, DownloadStatus.Failed(DownloadFailure.RetriesExhausted))

        assertEquals(listOf(1.minutes, 5.minutes, 30.minutes), queueWaits)
        assertEquals(4, request(one)?.attempts)
        assertEquals(listOf(0), kept(one))
    }

    @Test
    fun aRetryWhoseTimeComesBetweenTwoLooksAtTheClockIsStillTried() = queueTest {
        val (one) = chapters(source())
        enqueue(one)
        val due = now + 1.minutes
        db.write { writer -> writer.downloads.finish(writer.downloads.requestFor(one)!!.id, DownloadState.Queued, DownloadOutcome.RetryAt(due)) }
        // The first look is just before the request is due, every later one at its time.
        val looks = AtomicInteger()
        clock = { if (looks.getAndIncrement() == 0) due - 1.milliseconds else due }
        start()

        untilDownloaded(one)
    }

    @Test
    fun aSourceChangeJustBeforeAPickStillLetsItsWaitingRequestGo() = queueTest {
        val source = source()
        val (one) = chapters(source)
        listed = { throw SourceFailure(SourceProblem.Unavailable) }
        enqueue(one)
        start()
        untilStatus(one, DownloadStatus.Waiting(DownloadWait.SourceUnavailable))

        listed = {}
        val changing = AtomicBoolean(true)
        queue.beforePick = { if (changing.getAndSet(false)) queue.sourcesHaveChanged() }
        queue.wake()

        untilDownloaded(one)
    }

    @Test
    fun aRequestWhoseCopyIsStillBeingDeletedLetsTheNextOnesGo() = queueTest {
        val (one, two) = chapters(source())
        gateway.open(one).close()
        val copy = db.write { it.offline.begin(one, it.manifestRevisions(one).last().id, now) }
        releasingMarked = { throw IOException("interrupted") }
        assertFailsWith<IOException> { store.release(copy.id) }
        releasingMarked = {}
        enqueue(one, two)
        start()

        untilDownloaded(two)
        val picked = queue.picks.get()
        delay(QueueFixture.QUIET)
        assertTrue(queue.picks.get() - picked <= 1, "the queue does not spin")
        assertEquals(DownloadStatus.Queued(), status(one))
        assertEquals(emptyList(), kept(one))
    }

    @Test
    fun beingShownChecksAFullDeviceAgainAlsoWhenTheQueueSawNoChangeOfVisibility() = queueTest {
        val (one) = chapters(source())
        files.free = QueueFixture.HEADROOM
        enqueue(one)
        start()
        withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StorageFull } }

        files.free = 1_000_000
        // Hidden and shown again so fast that the queue's view of visibility never changed.
        queue.shown()

        untilDownloaded(one)
        assertNull(queue.state.value.stopped)
    }

    @Test
    fun aKeyChangedAfterTheSourceNeededSigningInWakesItsRequests() = queueTest {
        val source = source()
        val (one, two) = chapters(source)
        listed = { throw SourceFailure(SourceProblem.SignInNeeded) }
        enqueue(one, two)
        start()
        untilStatus(one, DownloadStatus.Waiting(DownloadWait.SignInNeeded))
        delay(QueueFixture.QUIET)
        assertEquals(1, listings.get(), "the source's other request waits too")
        assertEquals(DownloadStatus.Queued(), status(two))

        listed = {}
        gateway.changeSecret(source, "another")

        untilDownloaded(one)
        untilDownloaded(two)
    }

    @Test
    fun signingInWakesARequestThatNeededIt() = queueTest {
        val source = website()
        val (one) = chapters(source)
        listed = { throw SourceFailure(SourceProblem.SignInNeeded) }
        enqueue(one)
        start()
        untilStatus(one, DownloadStatus.Waiting(DownloadWait.SignInNeeded))

        listed = {}
        signIn(source)

        untilDownloaded(one)
    }

    @Test
    fun approvingASiteWakesARequestThatNeededIt() = queueTest {
        val source = website()
        val (one) = chapters(source)
        listed = { throw SourceFailure(SourceProblem.OriginNotApproved) }
        enqueue(one)
        start()
        untilStatus(one, DownloadStatus.Waiting(DownloadWait.SiteNotApproved))

        listed = {}
        gateway.approveSite(source, SiteOrigin.of("https://images.example")!!)

        untilDownloaded(one)
    }

    @Test
    fun aSourceTurnedOffWaitsAsTurnedOffAndGoesOnOnceItIsTurnedOnAgain() = queueTest {
        val source = source()
        val (one) = chapters(source)
        db.write { it.remote.setSourceEnabled(source, false) }
        enqueue(one)
        start()
        untilStatus(one, DownloadStatus.Waiting(DownloadWait.SourceTurnedOff))

        db.write { it.remote.setSourceEnabled(source, true) }
        gateway.endWhatIsNotPermitted()

        untilDownloaded(one)
    }

    @Test
    fun anAbsentDesktopHostLeavesAnUnspentSourceWait() = queueTest {
        val (one) = chapters(source())
        downloads = DesktopDownloadSource
        enqueue(one)
        start()
        val waiting = DownloadStatus.Waiting(DownloadWait.SourceUnavailable)
        withTimeout(3.seconds) { untilStatus(one, waiting) }
        assertEquals(waiting to 0, request(one)?.let { it.status to it.attempts })
        assertTrue(pageWaits.isEmpty())
        assertTrue(queueWaits.isEmpty())
    }

    @Test
    fun aSourceWhoseExtensionChangedWaitsAsUnavailable() = queueTest {
        val source = source()
        val (one) = chapters(source)
        listed = { throw SourceFailure(SourceProblem.Unavailable) }
        enqueue(one)
        start()

        untilStatus(one, DownloadStatus.Waiting(DownloadWait.SourceUnavailable))
    }

    @Test
    fun aFullDeviceStopsTheWholeQueueUntilThereIsRoom() = queueTest {
        val (one, two) = chapters(source())
        files.free = QueueFixture.HEADROOM
        enqueue(one, two)
        start()
        withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StorageFull } }
        delay(QueueFixture.QUIET)
        assertEquals(listOf("/b/1" to 0), requested, "nothing else is tried")
        assertEquals(DownloadStatus.Queued(), status(one))
        assertEquals(0, request(one)?.attempts)

        hideAndShow()
        delay(QueueFixture.QUIET)
        assertEquals(DownloadQueueStop.StorageFull, queue.state.value.stopped, "still no room")
        assertEquals(listOf("/b/1" to 0), requested)

        files.free = 1_000_000
        hideAndShow()

        untilDownloaded(one)
        untilDownloaded(two)
        assertNull(queue.state.value.stopped)
    }

    @Test
    fun deletingACopyLetsAFullQueueGoOnOnceThereIsRoom() = queueTest {
        val source = source()
        val (one, other) = chapters(source)
        gateway.open(other).close()
        val copy = db.write { it.offline.begin(other, it.manifestRevisions(other).last().id, now) }
        files.free = QueueFixture.HEADROOM
        enqueue(one)
        start()
        withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StorageFull } }
        files.free = 1_000_000
        store.release(copy.id)

        untilDownloaded(one)
    }

    @Test
    fun aDeviceThatGaveBackOtherBytesStopsTheQueueUntilTheAppIsShownAgain() = queueTest {
        val (one) = chapters(source())
        files.corrupt = true
        enqueue(one)
        start()
        withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StorageUnavailable } }
        assertEquals(DownloadStatus.Queued(), status(one))

        files.corrupt = false
        hideAndShow()

        untilDownloaded(one)
    }

    @Test
    fun anOutcomeThatCannotBeStoredStopsTheQueueAndIsStoredBeforeAnythingElseStarts() = queueTest {
        val (one, two) = chapters(source())
        enqueue(one, two)
        db.rawExecuteBetweenTransactions(path, "CREATE TRIGGER refuse_finish BEFORE DELETE ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")
        start()

        withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StatusNotSaved } }
        delay(QueueFixture.QUIET)
        assertEquals(listOf(0, 1, 2), kept(one))
        assertTrue(requested.none { it.first == "/b/2" }, "nothing else starts")
        assertNotNull(request(one))

        db.rawExecuteBetweenTransactions(path, "DROP TRIGGER refuse_finish")
        queue.wake()

        untilDownloaded(two)
        assertNull(request(one))
        assertEquals(3, requested.count { it.first == "/b/1" })
    }

    @Test
    fun aResultOfARequestPausedWhileItRanChangesNothing() = queueTest {
        val (one) = chapters(source())
        val body = stalled(1)
        respond = { _, index -> if (index == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        val (request) = enqueue(one)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        assertTrue(db.write { it.downloads.pause(request.id, DownloadState.Queued) })
        body.release()
        withTimeout(10.seconds) { queue.state.first { it.running == null } }
        assertEquals(DownloadStatus.Paused(DownloadPause.ByPerson), status(one))
    }

    @Test
    fun aResultOfACancelledRequestLeavesTheNewRequestForTheChapterAlone() = queueTest {
        val (one) = chapters(source())
        val body = stalled(1)
        respond = { _, index -> if (index == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        val (old) = enqueue(one)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        assertTrue(db.write { it.downloads.cancel(old.id, DownloadState.Queued) })
        val (again) = db.write { it.downloads.enqueue(listOf(one), DownloadOrigin.Person, now) }
        assertNotEquals(old.id, again.id)
        assertTrue(db.write { it.downloads.pause(again.id, DownloadState.Queued) })
        body.release()
        withTimeout(10.seconds) { queue.state.first { it.running == null } }
        assertEquals(listOf(0, 1, 2), kept(one))
        assertEquals(again.copy(status = DownloadStatus.Paused(DownloadPause.ByPerson)), request(one))
    }

    @Test
    fun aRequestAskedForBeforeItsPagesWereKnownGetsTheFirstListedOnes() = queueTest {
        val (one) = chapters(source())
        val body = stalled(0)
        respond = { _, index -> if (index == 0) body.image(QueueFixture.IMAGES[0].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        val (request) = enqueue(one)
        assertNull(request.revisionId)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        assertEquals(db.read { it.manifestRevisions(one).single().id }, request(one)?.revisionId)
        body.release()
        untilDownloaded(one)
    }

    @Test
    fun aRequestForPagesTheChapterNoLongerHasFailsAsChangedWithoutAskingForThem() = queueTest {
        val (one) = chapters(source())
        gateway.open(one).close()
        val old = db.read { it.manifestRevisions(one).single().id }
        enqueue(one)
        gateway.open(one, replacing = old).close()
        start()

        untilStatus(one, DownloadStatus.Failed(DownloadFailure.PagesChanged))

        assertEquals(emptyList(), requested)
        assertEquals(old, request(one)?.revisionId)
    }

    @Test
    fun aDownloadWhoseChapterGotOtherPagesMidReadFailsAsChangedAndIsNotTriedAgain() = queueTest {
        val (one) = chapters(source())
        val body = stalled(1)
        respond = { _, index -> if (index == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        enqueue(one)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        gateway.open(one, replacing = db.read { it.manifestRevisions(one).single().id }).close()
        body.release()

        untilStatus(one, DownloadStatus.Failed(DownloadFailure.PagesChanged))
        delay(QueueFixture.QUIET)
        assertEquals(listOf("/b/1" to 0, "/b/1" to 1), requested)
        assertEquals(2, listings.get())
    }

    @Test
    fun aDownloadThatWaitsForTheSourcesTurnSaysSoAndDoesNotSpin() = queueTest {
        val (one) = chapters(source(0))
        val (theirs) = chapters(source(1))
        val body = stalled(1)
        respond = { key, index ->
            if (key == "/b/1" && index == 1 && requested.count { it == key to 1 } == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index])
        }
        // The person's chapter, whose listing keeps the other source in use until the test lets it go. Once nothing uses
        // the source, it would idle out and let the download go on before the test looked.
        val holding = AtomicBoolean(false)
        val listingTheirs = CompletableDeferred<Unit>()
        val theirsListed = CompletableDeferred<Unit>()
        listed = {
            if (holding.compareAndSet(true, false)) {
                listingTheirs.complete(Unit)
                withTimeout(10.seconds) { theirsListed.await() }
            }
        }
        enqueue(one)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        // The person reads a chapter of another source, which needs the process.
        holding.set(true)
        val opening = scope.async { gateway.open(theirs) }
        withTimeout(10.seconds) { listingTheirs.await() }
        withTimeout(10.seconds) { queue.state.first { it.waitingForTurn && it.running != null } }
        val picks = queue.picks.get()
        delay(QueueFixture.QUIET)
        assertEquals(picks, queue.picks.get(), "a preempted download waits for its turn without being picked again")
        assertEquals(DownloadStatus.Queued(), status(one))
        assertEquals(0, request(one)?.attempts)
        assertEquals(listOf(0), kept(one))

        theirsListed.complete(Unit)
        opening.await().close()
        untilDownloaded(one)
        assertEquals(false, queue.state.value.waitingForTurn)
    }

    @Test
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    fun aDownloadThatWaitsAgainSaysSoAlsoWhenTheQueueDidNotHearItsTurnInBetween() = queueTest {
        val (one) = chapters(source())
        // What the queue's collector heard, while what the sessions say now moves on without it.
        val waiting = MutableStateFlow(false)
        val heard = MutableStateFlow(false)
        waitingForQueue = object : StateFlow<Boolean> by heard {
            override val value get() = waiting.value
        }
        val lookups = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
        grouping = { CompletableDeferred<Unit>().also { lookups.send(it) }.await() }
        val preempting = AtomicBoolean(true)
        downloads = object : DownloadSource by gateway {
            override suspend fun openForDownload(chapterId: ChapterId): DownloadOpening =
                if (preempting.get()) throw SourcePreemptedException() else gateway.openForDownload(chapterId)
        }
        enqueue(one)
        start()
        val first = withTimeout(10.seconds) { lookups.receive() }
        waiting.value = true
        heard.value = true
        withTimeout(10.seconds) { queue.state.first { it.waitingForTurn && it.running != null } }

        // The download got its turn, then lost it to the foreground and waits again, all before the collector ran.
        waiting.value = false
        first.complete(Unit)
        val second = withTimeout(10.seconds) { lookups.receive() }
        waiting.value = true
        assertEquals(DownloadStatus.Queued(), status(one))
        assertTrue(queue.state.value.waitingForTurn)

        // The source gets its turn, and then the collector hears of it.
        waiting.value = false
        heard.value = false
        withTimeout(10.seconds) { queue.state.first { !it.waitingForTurn } }
        preempting.set(false)
        second.complete(Unit)
        untilDownloaded(one)
    }

    @Test
    fun aHiddenAppDownloadsNothingAndGoesOnWhenShownAgain() = queueTest {
        val (one) = chapters(source())
        val body = stalled(1)
        var stalling = true
        respond = { _, index -> if (index == 1 && stalling) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        enqueue(one)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        visible.value = false
        withTimeout(10.seconds) { queue.state.first { it.running == null } }
        val picks = queue.picks.get()
        delay(QueueFixture.QUIET)
        assertEquals(picks, queue.picks.get(), "nothing is picked while hidden")
        assertEquals(listOf(0), kept(one))
        assertEquals(DownloadStatus.Queued(), status(one))

        stalling = false
        visible.value = true
        untilDownloaded(one)
        assertEquals(listOf("/b/1" to 0, "/b/1" to 1, "/b/1" to 1, "/b/1" to 2), requested)
    }

    @Test
    fun cancellingARunningRequestEndsItsDownloadBeforeTheRequestIsDeleted() = queueTest {
        val (one) = chapters(source())
        val body = stalled(1)
        respond = { _, index -> if (index == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        val (request) = enqueue(one)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        assertTrue(queue.cancel(request.id, DownloadState.Queued))

        assertNull(request(one))
        assertNull(queue.state.value.running)
        assertEquals(listOf(0), kept(one))
        assertEquals(listOf("0"), names())
    }

    @Test
    fun aRunningDownloadEndsBeforeItsCopyIsDeleted() = queueTest {
        val (one) = chapters(source())
        val body = stalled(1)
        respond = { _, index -> if (index == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        enqueue(one)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        val copy = db.read { it.offline.copyOf(one, it.manifestRevisions(one).single().id)!!.id }

        queue.stopping(one) { store.release(copy) }

        assertNull(db.read { it.offline.copy(copy) })
        // The request is still queued, so a new copy of it may be under way by now.
        assertFalse(Files.exists(root.resolve(copy.value)), "the deleted copy's files are gone")
    }

    @Test
    fun removingTheEditionOfARunningDownloadEndsItAndPausesItsRequest() = queueTest {
        val (edition, chapters) = edition(source())
        val one = chapters[0]
        val body = stalled(1)
        respond = { _, index -> if (index == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        enqueue(one)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        db.write { it.removeEdition(edition, now) }
        queue.editionRemoved(edition)

        assertNull(queue.state.value.running)
        assertEquals(DownloadStatus.Paused(DownloadPause.EditionRemoved), status(one))
        assertEquals(listOf(0), kept(one))
    }

    @Test
    fun resumingARequestPausedWhileItRanEndsTheEarlierAttemptBeforeTheRequestIsQueued() = queueTest {
        val (one) = chapters(source())
        val body = stalled(1)
        val asked = AtomicInteger()
        respond = { _, index ->
            when {
                index == 1 && asked.incrementAndGet() == 1 -> body.image(QueueFixture.IMAGES[1].size.toLong())
                // The earlier attempt, the one that asked for page 1 once, fails on page 2.
                index == 2 && asked.get() == 1 -> StreamingFakeSources.short(QueueFixture.IMAGES[2])
                else -> StreamingFakeSources.whole(QueueFixture.IMAGES[index])
            }
        }
        val (request) = enqueue(one)
        start()
        withTimeout(10.seconds) { body.stalled.await() }
        assertTrue(db.write { it.downloads.pause(request.id, DownloadState.Queued) })

        assertTrue(queue.resume(request.id, DownloadStatus.Paused(DownloadPause.ByPerson)))
        body.release()

        untilDownloaded(one)
        assertEquals(emptyList(), queueWaits, "no outcome of the earlier attempt was stored on the resumed request")
        assertEquals(2, asked.get())
    }

    @Test
    fun aQueueEndedWhileItsDownloadCleansUpStartsNothingElseUntilTheCleanupIsDone() = queueTest {
        val (one) = chapters(source())
        val body = stalled(1)
        respond = { _, index -> if (index == 1) body.image(QueueFixture.IMAGES[1].size.toLong()) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        val closing = CompletableDeferred<Unit>()
        val cleanup = Gate("the download's cleanup")
        onClose {
            closing.complete(Unit)
            cleanup.pass(10.seconds)
        }
        enqueue(one)
        val running = start()
        try {
            withTimeout(10.seconds) { body.stalled.await() }

            running.cancel()
            withTimeout(10.seconds) { closing.await() }
            val ran = CompletableDeferred<Unit>()
            // Stopping takes its hold before it first waits, which is for the download's cleanup.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { queue.stopping(one) { ran.complete(Unit) } }

            delay(QueueFixture.QUIET)
            assertFalse(ran.isCompleted, "the download still holds its opening")
            cleanup.open()
            withTimeout(10.seconds) { ran.await() }
        } finally {
            cleanup.release()
        }
    }

    @Test
    fun roomMadeWhileAFullDeviceIsBeingRecordedLetsTheQueueGoOn() = queueTest {
        val (one) = chapters(source())
        files.free = QueueFixture.HEADROOM
        val first = AtomicBoolean(true)
        // The download saw the device full; room is made and the app shown before the queue records it.
        onClose {
            if (first.getAndSet(false)) {
                files.free = 1_000_000
                queue.shown()
            }
        }
        enqueue(one)
        start()

        untilDownloaded(one)
        assertNull(queue.state.value.stopped)
    }

    @Test
    fun anOutcomeOfAnAttemptThatEndedJustBeforeItsRequestWasPausedAndResumedIsNotStored() = queueTest {
        val (one) = chapters(source())
        val failing = AtomicBoolean(true)
        respond = { _, index -> if (index == 0 && failing.get()) StreamingFakeSources.short(QueueFixture.IMAGES[0]) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        val ended = CompletableDeferred<Unit>()
        val record = CompletableDeferred<Unit>()
        queue.beforeRecord = {
            queue.beforeRecord = {}
            ended.complete(Unit)
            withTimeout(10.seconds) { record.await() }
        }
        val (request) = enqueue(one)
        start()
        withTimeout(10.seconds) { ended.await() }
        failing.set(false)
        visible.value = false
        assertTrue(db.write { it.downloads.pause(request.id, DownloadState.Queued) })

        // Undispatched, it holds the queue before it first waits.
        val resumed = scope.async(start = CoroutineStart.UNDISPATCHED) { queue.resume(request.id, DownloadStatus.Paused(DownloadPause.ByPerson)) }
        record.complete(Unit)

        assertTrue(withTimeout(10.seconds) { resumed.await() })
        assertEquals(DownloadStatus.Queued() to 0, request(one)?.let { it.status to it.attempts }, "no attempt is spent and no retry is set")
    }

    @Test
    fun anOutcomeThatCouldNotBeStoredIsNotStoredOnceItsRequestWasPausedAndResumed() = queueTest {
        val (one) = chapters(source())
        val failing = AtomicBoolean(true)
        val body = stalled(0)
        respond = { _, index ->
            when {
                index == 0 && failing.get() -> StreamingFakeSources.short(QueueFixture.IMAGES[0])
                index == 0 -> body.image(QueueFixture.IMAGES[0].size.toLong())
                else -> StreamingFakeSources.whole(QueueFixture.IMAGES[index])
            }
        }
        whenFree("CREATE TRIGGER refuse_retry BEFORE UPDATE OF attempts ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")
        val (request) = enqueue(one)
        start()
        withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StatusNotSaved } }
        failing.set(false)
        assertTrue(db.write { it.downloads.pause(request.id, DownloadState.Queued) })
        whenFree("DROP TRIGGER refuse_retry")

        assertTrue(queue.resume(request.id, DownloadStatus.Paused(DownloadPause.ByPerson)))

        withTimeout(10.seconds) { body.stalled.await() }
        assertEquals(DownloadStatus.Queued() to 0, request(one)?.let { it.status to it.attempts }, "the resumed request runs with no attempt spent")
        assertNull(queue.state.value.stopped)
    }

    @Test
    fun anOutcomeOfAnAttemptThatEndedJustBeforeThePersonConfirmedItsRequestIsNotStored() = queueTest {
        val source = source()
        val (edition, ids) = edition(source)
        val one = ids.first()
        val failing = AtomicBoolean(true)
        respond = { _, index -> if (index == 0 && failing.get()) StreamingFakeSources.short(QueueFixture.IMAGES[0]) else StreamingFakeSources.whole(QueueFixture.IMAGES[index]) }
        val ended = CompletableDeferred<Unit>()
        val record = CompletableDeferred<Unit>()
        queue.beforeRecord = {
            queue.beforeRecord = {}
            ended.complete(Unit)
            withTimeout(10.seconds) { record.await() }
        }
        val (request) = enqueue(one)
        start()
        withTimeout(10.seconds) { ended.await() }
        failing.set(false)
        visible.value = false
        // As another account of the source makes it wait meanwhile.
        assertTrue(db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) })
        val shown = gateway.account(source)

        val confirmed = scope.async(start = CoroutineStart.UNDISPATCHED) {
            queue.enqueue(AccountConfirmation(source, shown), ChapterChoice.Selected(edition, listOf(one)), 1)
        }
        delay(QueueFixture.QUIET)
        assertFalse(confirmed.isCompleted, "the confirmation waits for the attempt to end")
        record.complete(Unit)

        assertEquals(DownloadStatus.Queued(), withTimeout(10.seconds) { confirmed.await() }.single().status)
        assertEquals(DownloadStatus.Queued() to 0, request(one)?.let { it.status to it.attempts }, "no attempt is spent and no retry is set")
    }

    @Test
    fun anOutcomeThatCouldNotBeStoredIsNotStoredOnceThePersonConfirmedItsRequest() = queueTest {
        val source = source()
        val (one) = chapters(source)
        val failing = AtomicBoolean(true)
        val body = stalled(0)
        respond = { _, index ->
            when {
                index == 0 && failing.get() -> StreamingFakeSources.short(QueueFixture.IMAGES[0])
                index == 0 -> body.image(QueueFixture.IMAGES[0].size.toLong())
                else -> StreamingFakeSources.whole(QueueFixture.IMAGES[index])
            }
        }
        whenFree("CREATE TRIGGER refuse_retry BEFORE UPDATE OF attempts ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")
        val (request) = enqueue(one)
        start()
        withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StatusNotSaved } }
        failing.set(false)
        assertTrue(db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.AccountChanged)) })
        whenFree("DROP TRIGGER refuse_retry")

        queue.enqueue(source, gateway.account(source), listOf(one))

        withTimeout(10.seconds) { body.stalled.await() }
        assertEquals(DownloadStatus.Queued() to 0, request(one)?.let { it.status to it.attempts }, "the confirmed request runs with no attempt spent")
        assertNull(queue.state.value.stopped)
    }

    @Test
    fun aDeletionCancelledJustAfterItForgotTheCopyStillLetsAFullQueueGoOn() = queueTest {
        val source = source()
        val (one, other) = chapters(source)
        gateway.open(other).close()
        val copy = db.write { it.offline.begin(other, it.manifestRevisions(other).last().id, now) }
        files.free = QueueFixture.HEADROOM
        enqueue(one)
        start()
        withTimeout(10.seconds) { queue.state.first { it.stopped == DownloadQueueStop.StorageFull } }
        files.free = 1_000_000
        val deleting = scope.launch(start = CoroutineStart.LAZY) { store.release(copy.id) }
        // The rows are gone and the deletion is cancelled as their write returns.
        forgotten = {
            deleting.cancel()
            yield()
        }

        deleting.join()

        assertNull(db.read { it.offline.copy(copy.id) })
        untilDownloaded(one)
    }
}
