package app.renkan.catalog

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CatalogAddressTest {

    private fun parse(text: String, fixtures: Boolean = false) = CatalogAddress.parse(text, fixtures)

    @Test
    fun equalAddressesHaveOneForm() {
        val same = listOf("https://Repo.Example/a/index.pb", "HTTPS://repo.example:443/a/index.pb", "https://repo.example./a/./b/../index.pb")
        for (text in same) assertEquals("https://repo.example/a/index.pb", parse(text)?.text, text)
        assertEquals("https://repo.example/", parse("https://repo.example")?.text)
        assertEquals("https://repo.example:8443", parse("https://repo.example:8443/x?y=%2F")?.origin)
        assertEquals("https://repo.example:8443/x?y=%2F", parse("https://repo.example:8443/x?y=%2F")?.text)
        assertEquals("https://repo.example", parse("https://repo.example/a")?.origin)
    }

    @Test
    fun onlyPlainHttpsAddressesAreAccepted() {
        val refused = listOf(
            "", "repo.example/index.pb", "http://repo.example/index.pb", "http://127.0.0.1/index.pb", "ftp://repo.example/a", "file:///etc/hosts",
            "content://media/1", "javascript:alert(1)", "https:///index.pb", "https://user@repo.example/a", "https://repo.example:pw@evil.example/a",
            "https://repo.example/a#part", "https://repo.example/a b", "https://repo.example:0/a", "https://repo.example:65536/a", "https://2130706433/a",
            "https://127.1/a", "https://1.2.3.256/a", "https://010.0.0.1/a", "https://a.0x7f000001/a", "https://[::g]/a", "https://[fe80::1%25eth0]/a", "https://[fe80::1%1]/a", "https://0x7f.0.0.1/a", "https://répo.example/a", "https://" + "a".repeat(CatalogAddress.MAX_LENGTH),
        )
        for (text in refused) assertNull(parse(text), text)
    }

    @Test
    fun fixtureBuildsAcceptPlainHttpToThisDeviceOnly() {
        for (text in listOf("http://127.0.0.1:8080/a", "http://localhost:8080/a")) assertNotNull(parse(text, fixtures = true), text)
        for (text in listOf("http://repo.example/a", "http://192.168.0.2/a", "http://10.0.2.2/a", "http://127.0.0.2/a", "http://[::1]:8080/a", "http://localhost.repo.example/a")) assertNull(parse(text, fixtures = true), text)
    }

    @Test
    fun localHostsAreRecognizedWithoutALookup() {
        val local = listOf(
            "localhost", "printer", "nas.local", "a.localhost", "127.0.0.1", "10.0.0.1", "192.168.1.1", "172.16.0.1", "169.254.1.1", "100.64.0.1", "0.0.0.0",
            "255.255.255.255", "[::1]", "[::]", "[fe80::1]", "[fd00::1]", "[::ffff:127.0.0.1]", "[64:ff9b::7f00:1]", "[2002:7f00:1::]",
        )
        for (host in local) assertEquals(true, parse("https://$host/a")?.isLocal, host)
        for (host in listOf("repo.example", "8.8.8.8", "100.128.0.1", "172.32.0.1", "[2606:4700::1111]")) assertEquals(false, parse("https://$host/a")?.isLocal, host)
    }

    @Test
    fun lookedUpAddressesAreJudgedTheSameWay() {
        assertEquals(true, InetAddress.getByName("192.168.1.1").isOnLocalNetwork())
        assertEquals(false, InetAddress.getByName("93.184.215.14").isOnLocalNetwork())
    }

    @Test
    fun linksAreReadWhereTheyWereFound() {
        val base = assertNotNull(parse("https://repo.example/a/index.pb"))
        fun resolve(link: String) = CatalogAddress.resolve(base, link, allowLoopbackHttp = false)?.text

        assertEquals("https://repo.example/a/list.pb", resolve("list.pb"))
        assertEquals("https://repo.example/list.pb", resolve("/list.pb"))
        assertEquals("https://other.example/list.pb", resolve("//other.example/list.pb"))
        for (link in listOf("http://repo.example/list.pb", "https://user@repo.example/", "data:,x", "mailto:a@b", "https://repo.example/a#b", "a b")) assertNull(resolve(link), link)
    }
}
