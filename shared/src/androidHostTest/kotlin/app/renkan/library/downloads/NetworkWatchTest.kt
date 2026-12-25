package app.renkan.library.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** The order in which the Android policy registers its callback, reads the default network and unregisters. */
class NetworkWatchTest {
    private val wifi = NetworkFacts(internet = true, validated = true, captivePortal = false, notMetered = true, vpn = false)

    @Test
    fun theCallbackIsRegisteredBeforeTheNetworkIsRead() {
        val calls = mutableListOf<String>()
        val tracker = DefaultNetworkTracker(sdk = 29)
        NetworkWatch(tracker, register = { calls += "register" }, unregister = {}, hasNetwork = { calls += "read"; false })

        assertEquals(listOf("register", "read"), calls)
        assertEquals(NetworkKind.None, tracker.kind.value)
    }

    @Test
    fun aNetworkSeenAtTheStartIsUnknownUntilItsCallback() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        NetworkWatch(tracker, register = {}, unregister = {}, hasNetwork = { true })

        assertEquals(NetworkKind.Unknown, tracker.kind.value)
        tracker.changed(1, wifi)
        assertEquals(NetworkKind.Unmetered, tracker.kind.value)
    }

    @Test
    fun aLossDeliveredWhileRegisteringIsNotUndoneByTheRead() {
        val tracker = DefaultNetworkTracker(sdk = 29)
        NetworkWatch(
            tracker,
            register = {
                tracker.changed(1, wifi)
                tracker.lost(1)
            },
            unregister = {},
            hasNetwork = { true },
        )

        assertEquals(NetworkKind.None, tracker.kind.value)
    }

    @Test
    fun closingTwiceUnregistersOnce() {
        var unregistered = 0
        val watch = NetworkWatch(DefaultNetworkTracker(sdk = 28), register = {}, unregister = { unregistered++ }, hasNetwork = { false })

        watch.close()
        watch.close()

        assertEquals(1, unregistered)
    }

    @Test
    fun aReadThatFailsUnregistersOnceAndRethrows() {
        val failure = SecurityException("read refused")
        var unregistered = 0

        val thrown = assertFailsWith<SecurityException> {
            NetworkWatch(DefaultNetworkTracker(sdk = 29), register = {}, unregister = { unregistered++ }, hasNetwork = { throw failure })
        }

        assertSame(failure, thrown)
        assertEquals(1, unregistered)
    }

    @Test
    fun aFailedUnregisterAfterAFailedReadIsAddedToTheReadsFailure() {
        val failure = SecurityException("read refused")
        val alsoFailed = IllegalArgumentException("not registered")

        val thrown = assertFailsWith<SecurityException> {
            NetworkWatch(DefaultNetworkTracker(sdk = 29), register = {}, unregister = { throw alsoFailed }, hasNetwork = { throw failure })
        }

        assertSame(failure, thrown)
        assertEquals(listOf<Throwable>(alsoFailed), thrown.suppressed.toList())
    }
}
