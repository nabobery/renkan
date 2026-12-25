package app.renkan.library.downloads

import kotlin.test.Test
import kotlin.test.assertEquals

/** The order in which the Android policy registers its callback, reads the default network and unregisters. */
class NetworkWatchTest {
    private val wifi = NetworkFacts(internet = true, validated = true, captivePortal = false, notMetered = true, vpn = false)

    @Test
    fun theCallbackIsRegisteredBeforeTheSnapshotIsRead() {
        val calls = mutableListOf<String>()
        val tracker = DefaultNetworkTracker(sdk = 29)
        NetworkWatch(tracker, register = { calls += "register" }, unregister = {}, snapshot = { calls += "snapshot"; 1L to wifi })

        assertEquals(listOf("register", "snapshot"), calls)
        assertEquals(NetworkKind.Unmetered, tracker.kind.value)
    }

    @Test
    fun aLossDeliveredWhileRegisteringIsNotUndoneByTheSnapshot() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        NetworkWatch(
            tracker,
            register = {
                tracker.changed(1, wifi)
                tracker.lost(1)
            },
            unregister = {},
            snapshot = { 1L to wifi },
        )

        assertEquals(NetworkKind.None, tracker.kind.value)
    }

    @Test
    fun closingTwiceUnregistersOnce() {
        var unregistered = 0
        val watch = NetworkWatch(DefaultNetworkTracker(sdk = 28), register = {}, unregister = { unregistered++ }, snapshot = { null to null })

        watch.close()
        watch.close()

        assertEquals(1, unregistered)
    }
}
