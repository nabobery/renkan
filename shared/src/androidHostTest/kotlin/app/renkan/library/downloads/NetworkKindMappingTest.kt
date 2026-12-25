package app.renkan.library.downloads

import kotlin.test.Test
import kotlin.test.assertEquals

/** How the capabilities of Android's default network become the [NetworkKind] that downloads go by. */
class NetworkKindMappingTest {
    private val beforeVpnMetering = 28
    private val vpnMetering = 29

    private fun facts(
        internet: Boolean = true,
        validated: Boolean = true,
        captivePortal: Boolean = false,
        notMetered: Boolean = true,
        vpn: Boolean = false,
    ) = NetworkFacts(internet = internet, validated = validated, captivePortal = captivePortal, notMetered = notMetered, vpn = vpn)

    @Test
    fun noDefaultNetworkIsNone() {
        for (sdk in listOf(beforeVpnMetering, vpnMetering)) assertEquals(NetworkKind.None, networkKind(null, sdk))
    }

    @Test
    fun aNetworkWithoutInternetIsNone() {
        for (sdk in listOf(beforeVpnMetering, vpnMetering)) {
            for (notMetered in listOf(true, false)) {
                assertEquals(NetworkKind.None, networkKind(facts(internet = false, notMetered = notMetered), sdk))
                assertEquals(NetworkKind.None, networkKind(facts(internet = false, validated = false, captivePortal = true), sdk))
            }
        }
    }

    @Test
    fun anUnmeteredNetworkSuchAsEthernetIsUnmetered() {
        for (sdk in listOf(beforeVpnMetering, vpnMetering)) {
            assertEquals(NetworkKind.Unmetered, networkKind(facts(notMetered = true), sdk))
            assertEquals(NetworkKind.Metered, networkKind(facts(notMetered = false), sdk))
        }
    }

    @Test
    fun aCaptivePortalThatIsNotValidatedIsUnknown() {
        for (sdk in listOf(beforeVpnMetering, vpnMetering)) {
            for (vpn in listOf(true, false)) {
                for (notMetered in listOf(true, false)) {
                    assertEquals(NetworkKind.Unknown, networkKind(facts(validated = false, captivePortal = true, notMetered = notMetered, vpn = vpn), sdk), "sdk $sdk, vpn $vpn")
                }
            }
        }
    }

    @Test
    fun anUnvalidatedNetworkThatIsNoCaptivePortalIsClassifiedLikeAValidatedOne() {
        for (sdk in listOf(beforeVpnMetering, vpnMetering)) {
            for (vpn in listOf(true, false)) {
                for (notMetered in listOf(true, false)) {
                    assertEquals(
                        networkKind(facts(validated = true, notMetered = notMetered, vpn = vpn), sdk),
                        networkKind(facts(validated = false, notMetered = notMetered, vpn = vpn), sdk),
                        "sdk $sdk, vpn $vpn, not metered $notMetered",
                    )
                }
            }
        }
        assertEquals(NetworkKind.Unmetered, networkKind(facts(validated = false, notMetered = true), vpnMetering))
        assertEquals(NetworkKind.Metered, networkKind(facts(validated = false, notMetered = false), vpnMetering))
        assertEquals(NetworkKind.Metered, networkKind(facts(validated = false, notMetered = true, vpn = true), beforeVpnMetering))
    }

    @Test
    fun aVpnBeforeApi29IsMeteredWhateverItReports() {
        for (notMetered in listOf(true, false)) {
            for (validated in listOf(true, false)) {
                assertEquals(NetworkKind.Metered, networkKind(facts(validated = validated, notMetered = notMetered, vpn = true), beforeVpnMetering))
            }
        }
    }

    @Test
    fun aVpnFromApi29FollowsItsMeteredCapability() {
        for (sdk in listOf(vpnMetering, 37)) {
            assertEquals(NetworkKind.Unmetered, networkKind(facts(notMetered = true, vpn = true), sdk))
            assertEquals(NetworkKind.Metered, networkKind(facts(notMetered = false, vpn = true), sdk))
        }
    }

    @Test
    fun everyCombinationHasOneAnswer() {
        val flags = listOf(true, false)
        for (sdk in listOf(beforeVpnMetering, vpnMetering)) for (internet in flags) for (validated in flags) for (captive in flags) for (notMetered in flags) for (vpn in flags) {
            val expected = when {
                !internet -> NetworkKind.None
                captive && !validated -> NetworkKind.Unknown
                vpn && sdk < vpnMetering -> NetworkKind.Metered
                notMetered -> NetworkKind.Unmetered
                else -> NetworkKind.Metered
            }
            val case = NetworkFacts(internet, validated, captive, notMetered, vpn)
            assertEquals(expected, networkKind(case, sdk), "sdk $sdk, $case")
        }
    }
}
