package app.renkan.library.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** How the events of Android's default-network callback become the current [NetworkKind]. */
class DefaultNetworkTrackerTest {
    private val wifi = NetworkFacts(internet = true, validated = true, captivePortal = false, notMetered = true, vpn = false)
    private val mobile = wifi.copy(notMetered = false)

    @Test
    fun theFirstCallbackCanStillReportUnknown() = runBlocking {
        withTimeout(5000) {
            val tracker = DefaultNetworkTracker(sdk = 29)
            tracker.start(hasNetwork = true)
            val heard = async(start = CoroutineStart.UNDISPATCHED) { tracker.awaitInitialReport() }
            assertFalse(heard.isCompleted)
            tracker.changed(1, wifi.copy(validated = false, captivePortal = true))
            heard.await()
            assertEquals(NetworkKind.Unknown, tracker.kind.value)
        }
    }

    @Test
    fun withoutAnyEventTheTrackerKnowsNothing() {
        assertEquals(NetworkKind.Unknown, DefaultNetworkTracker(sdk = 29).kind.value)
    }

    @Test
    fun startingWithoutADefaultNetworkIsNone() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        assertEquals(NetworkKind.None, tracker.start(hasNetwork = false))
        assertEquals(NetworkKind.None, tracker.kind.value)
    }

    @Test
    fun startingOnANetworkIsUnknownUntilItsFirstCallback() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        assertEquals(NetworkKind.Unknown, tracker.start(hasNetwork = true))
        assertEquals(NetworkKind.Unknown, tracker.kind.value)
        assertEquals(NetworkKind.Unmetered, tracker.changed(1, wifi))
    }

    @Test
    fun aCallbackReplacesAStartWithoutANetwork() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.start(hasNetwork = false)
        assertEquals(NetworkKind.Metered, tracker.changed(1, mobile))
        assertEquals(NetworkKind.Metered, tracker.kind.value)
    }

    @Test
    fun aCallbackBeforeTheStartWins() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.changed(2, mobile)

        assertEquals(NetworkKind.Metered, tracker.start(hasNetwork = false))
        assertEquals(NetworkKind.Metered, tracker.kind.value)
        assertEquals(NetworkKind.None, tracker.lost(2))
    }

    @Test
    fun aLossBeforeTheStartWins() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.changed(1, wifi)
        tracker.lost(1)

        assertEquals(NetworkKind.None, tracker.start(hasNetwork = true))
        assertEquals(NetworkKind.None, tracker.kind.value)
    }

    @Test
    fun aLossOfANetworkNeverReportedLeavesTheKind() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.start(hasNetwork = true)
        assertNull(tracker.lost(7))
        assertEquals(NetworkKind.Unknown, tracker.kind.value)
    }

    @Test
    fun losingTheDefaultNetworkIsNone() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        assertEquals(NetworkKind.Unmetered, tracker.changed(1, wifi))
        assertEquals(NetworkKind.None, tracker.lost(1))
        assertEquals(NetworkKind.None, tracker.kind.value)
    }

    @Test
    fun aLateLossOfTheOldDefaultLeavesTheNewOne() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.changed(1, wifi)
        assertEquals(NetworkKind.Metered, tracker.changed(2, mobile))

        assertNull(tracker.lost(1))
        assertEquals(NetworkKind.Metered, tracker.kind.value)
        assertEquals(NetworkKind.None, tracker.lost(2))
    }

    @Test
    fun aChangeOnAnotherNetworkMakesItTheDefault() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.changed(1, mobile)
        assertEquals(NetworkKind.Unmetered, tracker.changed(2, wifi))
        assertNull(tracker.lost(1))
        assertEquals(NetworkKind.Unmetered, tracker.kind.value)
    }

    @Test
    fun capabilitiesThatChangeOnTheDefaultNetworkChangeTheKind() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.changed(1, wifi.copy(validated = false, captivePortal = true))
        assertEquals(NetworkKind.Unknown, tracker.kind.value)
        assertEquals(NetworkKind.Unmetered, tracker.changed(1, wifi))
        assertEquals(NetworkKind.Metered, tracker.changed(1, mobile))
    }

    @Test
    fun onApi27TheFirstCallbackForTheDefaultNetworkDecides() {
        val tracker = DefaultNetworkTracker(sdk = 27)
        assertEquals(NetworkKind.Unknown, tracker.start(hasNetwork = true))
        assertEquals(NetworkKind.Unmetered, tracker.changed(3, wifi))
    }

    @Test
    fun theTrackerUsesTheApiLevelItWasGiven() {
        val vpn = wifi.copy(vpn = true)
        assertEquals(NetworkKind.Metered, DefaultNetworkTracker(sdk = 28).changed(1, vpn))
        assertEquals(NetworkKind.Unmetered, DefaultNetworkTracker(sdk = 29).changed(1, vpn))
    }
}
