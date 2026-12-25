package app.renkan.library.downloads

import app.renkan.library.downloads.DownloadHold.Metered
import app.renkan.library.downloads.DownloadHold.MeteredForTitle
import app.renkan.library.downloads.DownloadHold.NoNetwork
import app.renkan.library.downloads.DownloadHold.Paused
import app.renkan.library.downloads.DownloadHold.UnknownNetwork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NetworkPolicyTest {

    private fun hold(network: NetworkKind, unmeteredOnly: Boolean = true, titleOnlyUnmetered: Boolean = false, paused: Boolean = false) =
        NetworkPolicy.hold(network, unmeteredOnly, titleOnlyUnmetered, paused)

    @Test
    fun unmeteredNetworksDownloadWhateverTheRules() {
        for (unmeteredOnly in listOf(true, false)) {
            for (title in listOf(true, false)) {
                assertNull(hold(NetworkKind.Unmetered, unmeteredOnly, title), "device $unmeteredOnly, title $title")
            }
        }
    }

    @Test
    fun meteredNetworksDownloadOnlyWhenNeitherTheDeviceNorTheTitleForbidsThem() {
        assertEquals(Metered, hold(NetworkKind.Metered, unmeteredOnly = true, titleOnlyUnmetered = false))
        assertEquals(Metered, hold(NetworkKind.Metered, unmeteredOnly = true, titleOnlyUnmetered = true))
        assertEquals(MeteredForTitle, hold(NetworkKind.Metered, unmeteredOnly = false, titleOnlyUnmetered = true))
        assertNull(hold(NetworkKind.Metered, unmeteredOnly = false, titleOnlyUnmetered = false))
    }

    @Test
    fun noNetworkOrAnUnknownOneWaitsWhateverTheRules() {
        for (unmeteredOnly in listOf(true, false)) {
            for (title in listOf(true, false)) {
                assertEquals(NoNetwork, hold(NetworkKind.None, unmeteredOnly, title))
                assertEquals(UnknownNetwork, hold(NetworkKind.Unknown, unmeteredOnly, title))
            }
        }
    }

    @Test
    fun pausingHoldsEveryDownloadBeforeAnyNetworkReason() {
        for (network in NetworkKind.entries) {
            for (unmeteredOnly in listOf(true, false)) {
                for (title in listOf(true, false)) {
                    assertEquals(Paused, hold(network, unmeteredOnly, title, paused = true), "$network, device $unmeteredOnly, title $title")
                }
            }
        }
    }

    @Test
    fun everyCombinationHasOneAnswer() {
        val expected = buildMap {
            for (network in NetworkKind.entries) for (device in listOf(true, false)) for (title in listOf(true, false)) for (paused in listOf(true, false)) {
                put(
                    listOf(network, device, title, paused),
                    when {
                        paused -> Paused
                        network == NetworkKind.None -> NoNetwork
                        network == NetworkKind.Unknown -> UnknownNetwork
                        network == NetworkKind.Unmetered -> null
                        device -> Metered
                        title -> MeteredForTitle
                        else -> null
                    },
                )
            }
        }
        assertEquals(32, expected.size)
        for ((inputs, answer) in expected) {
            val (network, device, title, paused) = inputs
            assertEquals(answer, hold(network as NetworkKind, device as Boolean, title as Boolean, paused as Boolean), "$inputs")
        }
    }
}
