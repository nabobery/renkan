package app.renkan.library.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** How the events of Android's default-network callback become the current [NetworkKind]. */
class DefaultNetworkTrackerTest {
    private val wifi = NetworkFacts(internet = true, validated = true, captivePortal = false, notMetered = true, vpn = false)
    private val mobile = wifi.copy(notMetered = false)

    @Test
    fun withoutAnyEventTheTrackerKnowsNothing() {
        assertEquals(NetworkKind.Unknown, DefaultNetworkTracker(sdk = 29).kind)
    }

    @Test
    fun startingWithoutADefaultNetworkIsNone() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        assertEquals(NetworkKind.None, tracker.start(handle = null, facts = null))
        assertEquals(NetworkKind.None, tracker.kind)
    }

    @Test
    fun startingOnANetworkClassifiesIt() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        assertEquals(NetworkKind.Unmetered, tracker.start(handle = 1, facts = wifi))
        assertEquals(NetworkKind.None, tracker.lost(1))
    }

    @Test
    fun startingOnANetworkWithoutCapabilitiesIsUnknown() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        assertEquals(NetworkKind.Unknown, tracker.start(handle = 1, facts = null))
    }

    @Test
    fun losingTheDefaultNetworkIsNone() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        assertEquals(NetworkKind.Unmetered, tracker.changed(1, wifi))
        assertEquals(NetworkKind.None, tracker.lost(1))
        assertEquals(NetworkKind.None, tracker.kind)
    }

    @Test
    fun aLateLossOfTheOldDefaultLeavesTheNewOne() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.changed(1, wifi)
        assertEquals(NetworkKind.Metered, tracker.changed(2, mobile))

        assertNull(tracker.lost(1))
        assertEquals(NetworkKind.Metered, tracker.kind)
        assertEquals(NetworkKind.None, tracker.lost(2))
    }

    @Test
    fun aChangeOnAnotherNetworkMakesItTheDefault() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.changed(1, mobile)
        assertEquals(NetworkKind.Unmetered, tracker.changed(2, wifi))
        assertNull(tracker.lost(1))
        assertEquals(NetworkKind.Unmetered, tracker.kind)
    }

    @Test
    fun capabilitiesThatChangeOnTheDefaultNetworkChangeTheKind() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        tracker.changed(1, wifi.copy(validated = false, captivePortal = true))
        assertEquals(NetworkKind.Unknown, tracker.kind)
        assertEquals(NetworkKind.Unmetered, tracker.changed(1, wifi))
        assertEquals(NetworkKind.Metered, tracker.changed(1, mobile))
    }

    @Test
    fun theTrackerUsesTheApiLevelItWasGiven() {
        val vpn = wifi.copy(vpn = true)
        assertEquals(NetworkKind.Metered, DefaultNetworkTracker(sdk = 28).changed(1, vpn))
        assertEquals(NetworkKind.Unmetered, DefaultNetworkTracker(sdk = 29).changed(1, vpn))
    }
}
