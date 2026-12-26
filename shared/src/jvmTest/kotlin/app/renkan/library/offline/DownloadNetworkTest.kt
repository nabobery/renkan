package app.renkan.library.offline

import app.renkan.library.downloads.DownloadHold
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadOutcome
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait
import app.renkan.source.StreamingFakeSources
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

class DownloadNetworkTest {
    private fun QueueFixture.stallPage(page: Int = 0) = stalled(page).also { body ->
        respond = { _, index ->
            if (index == page && !body.closed.isCompleted) body.image(QueueFixture.IMAGES[index].size.toLong())
            else StreamingFakeSources.whole(QueueFixture.IMAGES[index])
        }
    }

    @Test
    fun unrelatedSettingsOnMeteredLeaveThePageRunningUntilItsOwnRuleTightens() = queueTest {
        val (current, chapters) = edition(source())
        val (other) = edition(source(1))
        db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
        network.value = NetworkKind.Metered
        val body = stallPage()
        enqueue(chapters.first())
        start()
        body.stalled.await()
        db.write { it.settings.setOnlyUnmetered(other, true) }
        queue.settingsChanged()
        body.release()
        untilDownloaded(chapters.first())
        assertEquals(listOf(0, 1, 2), requested.map { it.second })

        val second = stallPage()
        enqueue(chapters[1])
        second.stalled.await()
        db.write { it.settings.setOnlyUnmetered(current, true) }
        queue.settingsChanged()
        queue.state.first { it.hold == DownloadHold.MeteredForTitle }
        assertTrue(second.closed.isCompleted)
        assertEquals(0, request(chapters[1])?.attempts)
    }

    @Test
    fun aTitleTightenedOnUnmeteredContinuesUntilTheNetworkBecomesMetered() = queueTest {
        val (edition, chapters) = edition(source())
        db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
        val body = stallPage()
        enqueue(chapters.first())
        start()
        body.stalled.await()
        db.write { it.settings.setOnlyUnmetered(edition, true) }
        queue.settingsChanged()
        val next = stallPage(1)
        body.release()
        next.stalled.await()
        assertEquals(listOf(0, 1), requested.map { it.second })
        network.value = NetworkKind.Metered
        queue.state.first { it.hold == DownloadHold.MeteredForTitle }
        assertTrue(next.closed.isCompleted)
        assertEquals(0, request(chapters.first())?.attempts)
    }

    @Test
    fun aTitleThatRequiredUnmeteredFromTheStartStopsWithoutAnAttempt() = queueTest {
        val (edition, chapters) = edition(source())
        db.write {
            it.settings[DeviceSetting.UnmeteredOnly] = false
            it.settings.setOnlyUnmetered(edition, true)
        }
        val body = stallPage()
        enqueue(chapters.first())
        start()
        body.stalled.await()
        network.value = NetworkKind.Metered
        queue.state.first { it.hold == DownloadHold.MeteredForTitle }
        assertTrue(body.closed.isCompleted)
        assertEquals(DownloadStatus.Queued(), status(chapters.first()))
        assertEquals(0, request(chapters.first())?.attempts)
    }

    @Test
    fun looseningTheDeviceRuleKeepsThePageOverMeteredUntilTheNetworkIsLostOrUnknown() = queueTest {
        val (one) = chapters(source())
        enqueue(one)
        val body = stallPage()
        start()
        body.stalled.await()
        db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
        queue.settingsChanged()
        network.value = NetworkKind.Metered
        queue.observedNetwork.first { it == NetworkKind.Metered }
        assertFalse(body.closed.isCompleted)
        network.value = NetworkKind.None
        queue.state.first { it.hold == DownloadHold.NoNetwork }
        assertTrue(body.closed.isCompleted)
        assertEquals(0, request(one)?.attempts)

        val second = stallPage()
        network.value = NetworkKind.Unmetered
        second.stalled.await()
        network.value = NetworkKind.Metered
        queue.observedNetwork.first { it == NetworkKind.Metered }
        assertFalse(second.closed.isCompleted)
        network.value = NetworkKind.Unknown
        queue.state.first { it.hold == DownloadHold.UnknownNetwork }
        assertTrue(second.closed.isCompleted)
        assertEquals(0, request(one)?.attempts)
    }

    @Test
    fun cancellingAfterTheReadDiscardsThePickBeforeOpening() = queueTest {
        val (one, two) = chapters(source())
        val (first) = enqueue(one, two)
        queue.afterPick = {
            if (it.id == first.id) assertTrue(queue.cancel(first.id, DownloadState.Queued))
        }
        start()
        untilDownloaded(two)
        assertEquals(1, listings.get())
    }

    @Test
    fun aSettingsChangeAfterTheReadDiscardsThePickBeforeOpening() = queueTest {
        val (one) = chapters(source())
        enqueue(one)
        queue.afterPick = {
            db.write { it.settings[DeviceSetting.DownloadsPaused] = true }
            queue.settingsChanged()
        }
        start()
        queue.state.first { it.hold == DownloadHold.Paused }
        assertEquals(0, listings.get())
    }

    @Test
    fun aFailedResumeClearsAnEarlierNetworkHold() = queueTest {
        val (one) = chapters(source())
        val (request) = enqueue(one)
        network.value = NetworkKind.Metered
        start()
        queue.state.first { it.hold == DownloadHold.Metered }
        db.write { it.downloads.finish(request.id, DownloadState.Queued, DownloadOutcome.Wait(DownloadWait.SignInNeeded)) }
        whenFree("CREATE TRIGGER refuse_resume BEFORE UPDATE ON download_request BEGIN SELECT RAISE(ABORT, 'refused'); END")
        queue.sourcesHaveChanged()
        val stopped = queue.state.first { it.stopped == DownloadQueueStop.StatusNotSaved }
        assertNull(stopped.hold)
    }

    @Test
    fun aFailedPickClearsAnEarlierNetworkHold() = queueTest {
        val (one) = chapters(source())
        enqueue(one)
        network.value = NetworkKind.Metered
        start()
        queue.state.first { it.hold == DownloadHold.Metered }
        clock = { error("Cannot check the time") }
        network.value = NetworkKind.Unmetered
        val stopped = queue.state.first { it.stopped == DownloadQueueStop.StatusNotSaved }
        assertNull(stopped.hold)
    }

    @Test
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    fun meteredDuringSourceLookupPreventsOpeningBeforeTheCollectorRuns() = queueTest {
        val (one) = chapters(source())
        // Keep the collector on the previous network while the current value moves ahead.
        networkForQueue = object : StateFlow<NetworkKind> by MutableStateFlow(network.value) {
            override val value get() = network.value
        }
        val lookingUp = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        grouping = {
            lookingUp.complete(Unit)
            release.await()
        }
        val (original) = enqueue(one)
        start()
        lookingUp.await()
        network.value = NetworkKind.Metered
        release.complete(Unit)
        queue.state.first { it.hold == DownloadHold.Metered }
        assertEquals(0, listings.get())
        assertEquals(original, request(one))
    }

    @Test
    fun cancellingWhileFindingTheSourceNeverOpensTheChapter() = queueTest {
        val (one, two) = chapters(source())
        val groupingStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        grouping = {
            if (it == one) {
                groupingStarted.complete(Unit)
                release.await()
            }
        }
        val (first) = enqueue(one, two)
        start()
        groupingStarted.await()
        assertTrue(queue.cancel(first.id, DownloadState.Queued))
        release.complete(Unit)
        untilDownloaded(two)
        assertEquals(1, listings.get())
    }

    @Test
    fun waitsForAKnownUnmeteredNetworkByDefault() = queueTest {
        val (one) = chapters(source())
        val (original) = enqueue(one)
        network.value = NetworkKind.Unknown
        start()
        queue.state.first { it.hold == DownloadHold.UnknownNetwork }
        network.value = NetworkKind.None
        queue.state.first { it.hold == DownloadHold.NoNetwork }
        network.value = NetworkKind.Metered
        queue.state.first { it.hold == DownloadHold.Metered }
        assertEquals(original, request(one))
        assertEquals(0, listings.get())
        network.value = NetworkKind.Unmetered
        untilDownloaded(one)
        assertNull(queue.state.value.hold)
    }

    @Test
    fun meteredDownloadsPassAStricterTitleWithoutChangingItsRequest() = queueTest {
        val (edition, strict) = edition(source())
        val (other) = chapters(source(1))
        db.write {
            it.settings[DeviceSetting.UnmeteredOnly] = false
            it.settings.setOnlyUnmetered(edition, true)
        }
        network.value = NetworkKind.Metered
        val (original) = enqueue(strict.first(), other)
        start()
        untilDownloaded(other)
        assertEquals(original, request(strict.first()))
        queue.state.first { it.hold == DownloadHold.MeteredForTitle }
        db.write { it.settings.setOnlyUnmetered(edition, false) }
        queue.settingsChanged()
        untilDownloaded(strict.first())
        assertNull(queue.state.value.hold)
    }

    @Test
    fun losingAnAllowedNetworkClosesThePageAndResumesFromWhatWasKept() = queueTest {
        val (one) = chapters(source())
        val body = stalled(1)
        respond = { _, index ->
            if (index == 1 && !body.closed.isCompleted) body.image(QueueFixture.IMAGES[index].size.toLong())
            else StreamingFakeSources.whole(QueueFixture.IMAGES[index])
        }
        enqueue(one)
        start()
        body.stalled.await()
        network.value = NetworkKind.Metered
        queue.state.first { it.hold == DownloadHold.Metered }
        assertTrue(body.closed.isCompleted)
        assertEquals(listOf(0), kept(one))
        assertEquals(0, request(one)?.attempts)
        assertEquals(DownloadStatus.Queued(), status(one))
        network.value = NetworkKind.Unmetered
        untilDownloaded(one)
        assertNull(queue.state.value.hold)
        assertEquals(listOf(0, 1, 1, 2), requested.map { it.second })
    }

    @Test
    fun pausingOnTheDeviceEndsTheCurrentPageUntilResumed() = queueTest {
        val (one) = chapters(source())
        val body = stalled(0)
        respond = { _, index ->
            if (!body.closed.isCompleted) body.image(QueueFixture.IMAGES[index].size.toLong())
            else StreamingFakeSources.whole(QueueFixture.IMAGES[index])
        }
        enqueue(one)
        start()
        body.stalled.await()
        db.write { it.settings[DeviceSetting.DownloadsPaused] = true }
        queue.settingsChanged()
        queue.state.first { it.hold == DownloadHold.Paused }
        assertTrue(body.closed.isCompleted)
        assertEquals(0, request(one)?.attempts)
        db.write { it.settings[DeviceSetting.DownloadsPaused] = false }
        queue.settingsChanged()
        untilDownloaded(one)
        assertNull(queue.state.value.hold)
    }
}
