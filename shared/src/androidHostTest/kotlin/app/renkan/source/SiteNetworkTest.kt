package app.renkan.source

import app.renkan.library.storage.SiteOrigin
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.OkHttpClient

/** Renkan's side of a website source's requests, against two sites on this machine. */
class SiteNetworkTest {
    private class Site {
        val seen = CopyOnWriteArrayList<Map<String, String>>()
        var respond: (HttpExchange) -> Unit = { it.answer(200) }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                seen += exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString() } + ("path" to exchange.requestURI.toString())
                exchange.use { respond(it) }
            }
            start()
        }
        val address = "http://127.0.0.1:${server.address.port}"
        val origin = SiteOrigin.of(address, allowLoopback = true)!!
        fun stop() = server.stop(0)

        private inline fun HttpExchange.use(block: (HttpExchange) -> Unit) = try { block(this) } finally { close() }
    }

    private val site = Site()
    private val images = Site()
    private val requests = SiteRequests()

    @AfterTest
    fun stop() {
        site.stop()
        images.stop()
    }

    private fun session(vararg cookies: Pair<Site, String>) = SiteSession(SiteCookies.signedIn(cookies.associate { (at, text) -> at.origin to text }))

    private fun access(vararg approved: Site, session: SiteSession = session()) = SourceAccess.Sites(approved.map { it.origin }.toSet(), session, requests)
    private fun broker(access: SourceAccess) = SourceBroker(access, allowLoopbackHttp = true)
    private fun broker(vararg approved: Site, session: SiteSession = session()) = broker(access(*approved, session = session))

    private fun ask(broker: SourceBroker, url: String, vararg headers: Pair<String, String>): FetchHead {
        val out = ByteArrayOutputStream()
        broker.Exchange(FetchRequest("GET", url, headers.toList(), null)).run(out)
        val answer = out.toByteArray().inputStream()
        return FetchHead.read(FramedInput(answer).readBytes())!!
    }

    private fun refusal(broker: SourceBroker, url: String) = assertFailsWith<SourceFailure>(url) { ask(broker, url) }.problem

    @Test
    fun originThatWasNotApprovedGetsNoConnectionAndIsNamed() {
        val before = requests.mark()
        assertEquals(SourceProblem.OriginNotApproved, refusal(broker(site), "${images.address}/1.png"))
        assertTrue(images.seen.isEmpty())
        assertEquals(listOf(images.origin), requests.refused.value)
        assertEquals(SourceProblem.OriginNotApproved, requests.problemSince(before))
        assertEquals(200, ask(broker(site, images), "${images.address}/1.png").status)
    }

    @Test
    fun addressThatCannotBeApprovedIsRefusedWithoutBeingOffered() {
        for (url in listOf("http://manga.example/", "https://192.168.1.1/", "https://localhost/", "https://name:word@manga.example/")) {
            assertEquals(SourceProblem.AddressRefused, refusal(broker(site), url), url)
        }
        assertEquals(emptyList(), requests.refused.value)
        assertTrue(site.seen.isEmpty())
    }

    @Test
    fun redirectIsHandedBackAndItsTargetNeedsItsOwnApproval() {
        site.respond = { it.responseHeaders["Location"] = "${images.address}/there"; it.answer(302) }
        assertEquals(302, ask(broker(site), "${site.address}/").status)
        assertTrue(images.seen.isEmpty())
        assertEquals(SourceProblem.OriginNotApproved, refusal(broker(site), "${images.address}/there"))
        assertTrue(images.seen.isEmpty())
    }

    @Test
    fun siteMayUsePathsThatAServersBaseCouldNotBeCheckedIn() {
        ask(broker(site), "${site.address}/a%2Fb/%25/c")
        assertEquals("/a%2Fb/%25/c", site.seen.single()["path"])
    }

    @Test
    fun eachOriginGetsOnlyItsOwnCookiesAndNothingTheExtensionSays() {
        val broker = broker(site, images, session = session(site to "session=one"))
        ask(broker, "${site.address}/", "Cookie" to "own=1", "Authorization" to "Basic eA==", "Referer" to "https://manga.example/")
        ask(broker, "${images.address}/", "Cookie" to "own=1")
        assertEquals("session=one", site.seen.single()["cookie"])
        assertNull(site.seen.single()["authorization"])
        assertEquals("https://manga.example/", site.seen.single()["referer"])
        assertNull(images.seen.single()["cookie"])
    }

    @Test
    fun answersCookieRenewsTheSignInAndIsNeverShownToTheExtension() {
        val session = session(site to "session=the-first-value")
        site.respond = {
            it.responseHeaders["Set-Cookie"] = listOf("session=the-second-value; Path=/; Secure; HttpOnly", "cleared=yes; Path=/")
            it.responseHeaders["X-Session"] = "the-first-value"
            it.answer(200)
        }
        val head = ask(broker(site, session = session), "${site.address}/")
        assertTrue(head.headers.none { (name, value) -> name.equals("set-cookie", ignoreCase = true) || "the-first-value" in value }, head.headers.toString())
        assertEquals("session=the-second-value", session.header(site.origin))
    }

    @Test
    fun answerMayNotRepeatTheCookieItsRequestHadAfterAnotherAnswerRenewedIt() {
        val session = session(site to "session=the-first-value")
        site.respond = { it.responseHeaders["X-Session"] = "the-first-value"; session.changed(site.origin, "session", "the-second-value"); it.answer(200) }
        val head = ask(broker(site, session = session), "${site.address}/")
        assertTrue(head.headers.none { (_, value) -> "the-first-value" in value }, head.headers.toString())
    }

    @Test
    fun answerMayNotRepeatACookieItRenewedThatIsReplacedBeforeItIsPassedOn() {
        val session = session(site to "session=the-first-value")
        site.respond = {
            it.responseHeaders["Set-Cookie"] = listOf("session=the-second-value; Path=/", "session=the-third-value; Path=/")
            it.responseHeaders["X-Session"] = "the-second-value"
            it.answer(200)
        }
        val head = ask(broker(site, session = session), "${site.address}/")
        assertEquals("session=the-third-value", session.header(site.origin))
        assertTrue(head.headers.none { (_, value) -> "the-second-value" in value }, head.headers.toString())
    }

    @Test
    fun answerMayNotRepeatACookieThatOtherAnswersSetAndReplacedMeanwhile() {
        val broker = broker(site, images, session = session(site to "session=the-first-value"))
        var renewed = ""
        site.respond = { it.responseHeaders["Set-Cookie"] = "session=$renewed; Path=/"; it.answer(200) }
        images.respond = {
            for (value in listOf("the-second-value", "the-third-value")) {
                renewed = value
                ask(broker, "${site.address}/")
            }
            it.responseHeaders["X-Session"] = "the-second-value"
            it.answer(200)
        }
        val head = ask(broker, "${images.address}/")
        assertTrue(head.headers.none { (_, value) -> "the-second-value" in value }, head.headers.toString())
    }

    @Test
    fun answerGetsNoHeadersWhileMoreCookiesWereReplacedThanAreRemembered() {
        val broker = broker(site, images, session = session(site to "session=the-first-value"))
        val values = List(100) { "$it-".padEnd(4_000, 'x') }
        var renewed = ""
        site.respond = { it.responseHeaders["Set-Cookie"] = "session=$renewed; Path=/"; it.answer(200) }
        images.respond = {
            for (value in values) {
                renewed = value
                ask(broker, "${site.address}/")
            }
            it.responseHeaders["X-Session"] = values[90]
            it.answer(200)
        }
        val head = ask(broker, "${images.address}/")
        assertEquals(200 to emptyList(), head.status to head.headers)
        images.respond = { it.responseHeaders["X-Other"] = "kept"; it.answer(200) }
        assertTrue(ask(broker, "${images.address}/").headers.any { (_, value) -> value == "kept" }, "Nothing is on its way from before.")
    }

    @Test
    fun valueOfACookieThatAnAnswerEndsTakesNoRoomFromThoseToRemember() {
        val broker = broker(site, images, session = session(site to (0 until 100).joinToString("; ") { "c$it=the-value-$it" }))
        var cookie = ""
        site.respond = { it.responseHeaders["Set-Cookie"] = cookie; it.answer(200) }
        images.respond = {
            for (index in 0 until 100) {
                cookie = "c$index=${"$index-".padEnd(4_000, 'x')}; Path=/; Max-Age=0"
                ask(broker, "${site.address}/")
            }
            it.responseHeaders["X-Other"] = "kept"
            it.responseHeaders["X-Session"] = "the-value-7"
            it.answer(200)
        }
        val head = ask(broker, "${images.address}/")
        assertTrue(head.headers.any { (_, value) -> value == "kept" })
        assertTrue(head.headers.none { (_, value) -> "the-value-7" in value }, head.headers.toString())
    }

    @Test
    fun answerOnItsWayWhenItsSiteWasRemovedChangesNoCookie() {
        for (cookie in listOf("session=two; Path=/", "session=; Path=/; Max-Age=0")) {
            val access = access(site, session = session(site to "session=one"))
            site.respond = { access.remove(site.origin); it.responseHeaders["Set-Cookie"] = cookie; it.answer(200) }
            ask(broker(access), "${site.address}/")
            assertEquals("session=one", access.session.header(site.origin), cookie)
        }
    }

    @Test
    fun answersCookieForAnotherPathOrHostChangesNothingAndAnExpiredOneSignsOut() {
        val session = session(site to "session=one")
        site.respond = { it.responseHeaders["Set-Cookie"] = listOf("session=a; Path=/only", "session=b; Domain=other.example; Path=/"); it.answer(200) }
        ask(broker(site, session = session), "${site.address}/")
        assertEquals("session=one", session.header(site.origin))
        site.respond = { it.responseHeaders["Set-Cookie"] = "session=; Path=/; Max-Age=0"; it.answer(200) }
        ask(broker(site, session = session), "${site.address}/")
        assertNull(session.header(site.origin))
    }

    @Test
    fun cookieThatCoversAnotherAllowedSiteIsRenewedAndEndedThereToo() {
        val session = session(site to "session=one; theme=dark", images to "session=one")
        val broker = broker(site, images, session = session)
        site.respond = { it.responseHeaders["Set-Cookie"] = "session=two; Domain=127.0.0.1; Path=/"; it.answer(200) }
        ask(broker, "${site.address}/")
        ask(broker, "${images.address}/")
        assertEquals("session=two", images.seen.single()["cookie"])
        assertEquals("session=two; theme=dark", session.header(site.origin))
        site.respond = { it.responseHeaders["Set-Cookie"] = "session=; Domain=127.0.0.1; Path=/; Max-Age=0"; it.answer(200) }
        ask(broker, "${site.address}/")
        assertNull(session.header(images.origin))
        assertEquals("theme=dark", session.header(site.origin))
    }

    @Test
    fun cookieIsRenewedNowhereElseThanWhereItWasCopiedToAndMayStillGo() {
        val named = SiteOrigin.of(images.address.replace("127.0.0.1", "localhost"), allowLoopback = true)!!
        site.respond = { it.responseHeaders["Set-Cookie"] = "session=two; Domain=127.0.0.1; Path=/"; it.answer(200) }
        fun after(approved: Set<SiteOrigin>, cookies: Map<SiteOrigin, String>): SiteSession {
            val session = SiteSession(SiteCookies.signedIn(cookies + (site.origin to "session=one")))
            ask(broker(SourceAccess.Sites(approved + site.origin, session, requests)), "${site.address}/")
            assertEquals("session=two", session.header(site.origin))
            return session
        }
        assertEquals("session=other", after(setOf(images.origin), mapOf(images.origin to "session=other")).header(images.origin))
        assertEquals("theme=dark", after(setOf(images.origin), mapOf(images.origin to "theme=dark")).header(images.origin))
        assertNull(after(setOf(images.origin), emptyMap()).header(images.origin))
        assertEquals("session=one", after(emptySet(), mapOf(images.origin to "session=one")).header(images.origin))
        assertEquals("session=one", after(setOf(named), mapOf(named to "session=one")).header(named))
    }

    @Test
    fun siteThatAsksForSignInIsRememberedAndOtherRefusalsAreNot() {
        for ((status, expected) in listOf(401 to SourceProblem.SignInNeeded, 403 to null, 404 to null, 429 to null, 503 to null)) {
            site.respond = { it.answer(status) }
            val before = requests.mark()
            assertEquals(status, ask(broker(site), "${site.address}/").status)
            assertEquals(expected, requests.problemSince(before), "$status")
        }
    }

    @Test
    fun nameThatResolvesToThisDeviceOrItsNetworkGetsNoConnection() {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { listener ->
            val connections = CopyOnWriteArrayList<Any>()
            thread(isDaemon = true) { runCatching { while (true) connections += listener.accept() } }
            val origin = SiteOrigin.of("https://manga.example:${listener.localPort}")!!
            val public = InetAddress.getByName("8.8.8.8")
            for (resolved in listOf(listOf("127.0.0.1"), listOf("10.0.0.1"), listOf("8.8.8.8", "127.0.0.1"))) {
                val broker = SourceBroker(
                    SourceAccess.Sites(setOf(origin), session(), requests), allowLoopbackHttp = false,
                    resolve = { name -> if (name == "manga.example") resolved.map(InetAddress::getByName) else listOf(public) },
                )
                assertEquals(SourceProblem.AddressRefused, refusal(broker, "${origin.address}/"), resolved.toString())
            }
            assertTrue(connections.isEmpty())
        }
    }

    @Test
    fun proxyOnTheLocalNetworkIsUsedAndLooksTheSitesNameUp() {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { proxy ->
            val first = CompletableFuture<String>()
            thread(isDaemon = true) { runCatching { proxy.accept().use { first.complete(it.getInputStream().bufferedReader().readLine()) } } }
            val looked = CopyOnWriteArrayList<String>()
            val broker = SourceBroker(
                SourceAccess.Sites(setOf(SiteOrigin.of("https://manga.example")!!), session(), requests), allowLoopbackHttp = false,
                client = OkHttpClient.Builder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.home", proxy.localPort))).build(),
                resolve = { name -> looked += name; listOf(InetAddress.getByName("127.0.0.1")) },
            )
            // This proxy hangs up, after it was told where to connect.
            assertEquals(SourceProblem.Unreachable, refusal(broker, "https://manga.example/"))
            assertEquals("CONNECT manga.example:443 HTTP/1.1", first.get(10, TimeUnit.SECONDS))
            assertEquals(setOf("proxy.home"), looked.toSet())
        }
    }

    private companion object {
        fun HttpExchange.answer(status: Int) {
            val body = if (status == 200) "ok".encodeToByteArray() else ByteArray(0)
            sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
            if (body.isNotEmpty()) responseBody.write(body)
        }
    }
}
