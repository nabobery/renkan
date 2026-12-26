package app.renkan.library.offline

import app.renkan.library.downloads.DownloadHold
import app.renkan.library.downloads.NetworkKind
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus
import app.renkan.source.StreamingFakeSources
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first

class DownloadNetworkTest {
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
    }
}
