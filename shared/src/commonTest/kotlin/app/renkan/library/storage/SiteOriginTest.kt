package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class SiteOriginTest {
    private fun origin(address: String, allowLoopback: Boolean = false) = SiteOrigin.of(address, allowLoopback)?.address

    @Test
    fun everyAddressOfOneSiteHasTheSameOrigin() {
        for (address in listOf("https://manga.example", "https://manga.example/", "HTTPS://Manga.Example:443/a/b", "https://manga.example./list?q=a%2Fb&at=x@y#top", "https://manga.example?q=1")) {
            assertEquals("https://manga.example", origin(address), address)
        }
    }

    @Test
    fun addressThatIsEncodedOnlyWhenItIsSentHasItsOrigin() {
        for (address in listOf("https://manga.example/covers/表紙 1.webp", "https://manga.example?q=é", "https://manga.example#é", "https://manga.example/${"a".repeat(10_000)}")) {
            assertEquals("https://manga.example", origin(address), address.take(60))
        }
        for (address in listOf("https://manga.example\\/@other.example", "https://manga.example\u3002other/x", " https://manga.example /x")) assertNull(origin(address), address)
    }

    @Test
    fun otherHostsPortsAndSubdomainsAreOtherOrigins() {
        val site = origin("https://manga.example")
        for (address in listOf("https://img.manga.example", "https://manga.example:8443", "https://manga.example.org", "https://www.manga.example")) {
            assertNotEquals(site, origin(address), address)
        }
        assertEquals("https://manga.example:8443", origin("https://manga.example:8443/x"))
    }

    @Test
    fun addressThatIsNotAPublicHttpsSiteHasNone() {
        val refused = listOf(
            "", "manga.example", "http://manga.example", "ftp://manga.example", "file:///data", "https://", "https:///x", "https://:443", "https://manga.example:0",
            "https://manga.example:65536", "https://manga.example:x", "https://name@manga.example", "https://name:word@manga.example", "https://manga.example\\@other.example",
            "https://manga example", "https://mänga.example", "https://manga..example", "https://.example", "https://${"a".repeat(64)}.example",
        )
        for (address in refused) assertNull(origin(address), address)
    }

    @Test
    fun addressOfThisDeviceOrItsNetworkHasNone() {
        val refused = listOf(
            "https://127.0.0.1", "https://192.168.1.10", "https://8.8.8.8", "https://[::1]", "https://[2001:db8::1]", "https://2130706433", "https://127.1", "https://0x7f.0.0.1",
            "https://0x7f000001", "https://017700000001", "https://localhost", "https://site.localhost", "https://router", "https://nas.local", "https://nas.home.arpa", "https://nas.internal",
        )
        for (address in refused) assertNull(origin(address), address)
    }

    @Test
    fun onlyAFixtureBuildMayNameThisDevice() {
        assertEquals("http://127.0.0.1:8080", origin("http://127.0.0.1:8080/x", allowLoopback = true))
        assertEquals("http://localhost:8080", origin("http://localhost:8080", allowLoopback = true))
        for (address in listOf("http://manga.example", "http://192.168.1.10", "http://127.0.0.2", "http://localhost.example")) assertNull(origin(address, allowLoopback = true), address)
    }
}
