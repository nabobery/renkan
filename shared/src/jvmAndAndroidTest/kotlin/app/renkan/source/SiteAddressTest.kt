package app.renkan.source

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a site's name may resolve to. Every text here is an address already, so nothing is looked up. */
class SiteAddressTest {
    private fun isPublic(address: String) = isPublicAddress(InetAddress.getByName(address))

    @Test
    fun addressesOfThisDeviceItsNetworkAndItsCarrierAreNotPublic() {
        val refused = listOf(
            "0.0.0.0", "0.1.2.3", "10.0.0.1", "100.64.0.1", "100.127.255.255", "127.0.0.1", "127.8.8.8", "169.254.169.254", "172.16.0.1", "172.31.255.255", "192.168.0.1",
            "224.0.0.1", "240.0.0.1", "255.255.255.255", "::", "::1", "fc00::1", "fd12:3456::1", "fe80::1", "fec0::1", "ff02::1",
        )
        for (address in refused) assertFalse(isPublic(address), address)
    }

    @Test
    fun privateAddressInsideAnotherFormIsNotPublic() {
        for (address in listOf("::ffff:10.0.0.1", "::ffff:127.0.0.1", "::10.0.0.1", "64:ff9b::a00:1", "64:ff9b::7f00:1", "64:ff9b:1::808:808", "2002:a00:1::1")) assertFalse(isPublic(address), address)
    }

    @Test
    fun neighboursOfThoseRangesArePublic() {
        val permitted = listOf(
            "8.8.8.8", "9.255.255.255", "11.0.0.1", "100.63.255.255", "100.128.0.1", "126.255.255.255", "128.0.0.1", "169.253.0.1", "172.15.255.255", "172.32.0.1", "192.167.0.1", "192.169.0.1",
            "223.255.255.255", "2606:4700::1111", "::ffff:8.8.8.8",
            // How a network with only IPv6 reaches 8.8.8.8.
            "64:ff9b::808:808",
        )
        for (address in permitted) assertTrue(isPublic(address), address)
    }
}
