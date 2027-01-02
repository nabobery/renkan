package app.renkan.source

import app.renkan.testing.Gate
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.NetworkHelper
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink

/** An extension's client, its relay and Renkan's side of it, against a server on this machine. */
internal class SourceNetworkTest : SourceNetworkFixture() {
    private fun client(broker: SourceBroker = broker()) = NetworkHelper(FetchPort { request ->
        val exchange = broker.Exchange(FetchRequest.read(request.toBytes())!!)
        val input = PipedInputStream(1 shl 16)
        val output = PipedOutputStream(input)
        workers.execute { output.use { exchange.run(it) } }
        object : PendingFetch {
            override val answer: InputStream = input
            override fun close() {
                exchange.cancel()
                input.close()
            }
        }
    }).client

    private fun get(path: String) = Request.Builder().url(if (path.startsWith("http")) path else address + path)

    private fun Throwable.problem() = generateSequence(this) { it.cause }.filterIsInstance<SourceFailure>().first().problem

    @Test
    fun requestReachesTheServerWithRenkansKeyAndNothingElseAboutSigningIn() {
        val request = get("/api/x?q=1").header("X-API-Key", "placeholder").header("Authorization", "Basic eA==").header("Cookie", "a=b").header("X-Own", "kept")
        client().newCall(request.build()).execute().use { assertEquals("ok", it.body.string()) }
        val received = seen.single()
        assertEquals("/api/x?q=1", received.path)
        assertEquals("the real key", received.headers["x-api-key"])
        assertNull(received.headers["authorization"])
        assertNull(received.headers["cookie"])
        assertEquals("kept", received.headers["x-own"])
    }

    @Test
    fun interceptorsAndAuthenticatorOfTheExtensionSeeTheExchange() {
        respond = { it.answer(if (it.requestHeaders.getFirst("X-Second") == null) 401 else 200, "ok".encodeToByteArray()) }
        val steps = CopyOnWriteArrayList<String>()
        val client = client().newBuilder()
            .addInterceptor { steps += "application"; it.proceed(it.request()) }
            .addNetworkInterceptor { steps += "network"; it.proceed(it.request()) }
            .authenticator { _, response -> response.request.newBuilder().header("X-Second", "1").build() }.build()
        client.newCall(get("/").build()).execute().use { assertEquals(200, it.code) }
        assertEquals(listOf("application", "network", "network"), steps)
    }

    @Test
    fun postedBodyArrivesWhole() {
        val body = ByteArray(100_000) { it.toByte() }
        client().newCall(get("/list").post(body.toRequestBody()).build()).execute().close()
        assertEquals("POST", seen.single().method)
        assertContentEquals(body, seen.single().body)
    }

    @Test
    fun postedBodyThatWaitsForTheServersConsentArrivesWhole() {
        val body = ByteArray(100_000) { it.toByte() }
        val chunked = object : RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) { sink.write(body) }
        }
        val client = client()
        for (sent in listOf(body.toRequestBody(), chunked)) {
            client.newCall(get("/list").header("Expect", "100-continue").post(sent).build()).execute().use { assertEquals("ok", it.body.string()) }
        }
        assertEquals(2, seen.size)
        for (received in seen) {
            assertContentEquals(body, received.body)
            // The body is there already, so nothing is left to wait for.
            assertNull(received.headers["expect"])
        }
    }

    @Test
    fun otherAddressesAreRefusedBeforeAnythingIsSent() {
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val client = client(broker("$address/base"))
        for (url in listOf("http://127.0.0.1:${other.address.port}/base/x", "http://localhost:${server.address.port}/base/x", "$address/basement", "$address/base/../x", "https://127.0.0.1:${server.address.port}/base/x", "https://example.invalid/base")) {
            val failure = assertFailsWith<IOException>(url) { client.newCall(get(url).build()).execute() }
            assertEquals(SourceProblem.AddressRefused, failure.problem(), url)
        }
        client.newCall(get("/base/x").build()).execute().close()
        assertEquals(listOf("/base/x"), seen.map { it.path })
    }

    @Test
    fun answersHeaderThatRepeatsTheKeyIsLeftOut() {
        respondWithKey()
        client().newCall(get("/").build()).execute().use {
            assertNull(it.header("X-Seen"))
            assertEquals("kept", it.header("X-Other"))
        }
    }

    @Test
    fun redirectIsFollowedOnlyOnTheServerItself() {
        respond = { exchange ->
            when (exchange.requestURI.path) {
                "/near" -> { exchange.responseHeaders["Location"] = "/there"; exchange.answer(302, ByteArray(0)) }
                "/far" -> { exchange.responseHeaders["Location"] = "http://localhost:${server.address.port}/there"; exchange.answer(302, ByteArray(0)) }
                else -> exchange.answer(200, "ok".encodeToByteArray())
            }
        }
        client().newCall(get("/near").build()).execute().use { assertEquals("ok", it.body.string()) }
        val failure = assertFailsWith<IOException> { client().newCall(get("/far").build()).execute() }
        assertEquals(SourceProblem.AddressRefused, failure.problem())
        assertEquals(listOf("/near", "/there", "/far"), seen.map { it.path })
    }

    @Test
    fun plainHttpIsRefusedUnlessTheBuildAllowsThisDevice() {
        val failure = assertFailsWith<IOException> { client(broker(loopback = false)).newCall(get("/").build()).execute() }
        assertEquals(SourceProblem.AddressRefused, failure.problem())
        assertTrue(seen.isEmpty())
    }

    @Test
    fun httpsRequestLeavesTheClientAsOneForThatAddress() {
        val asked = CopyOnWriteArrayList<String>()
        val client = NetworkHelper(FetchPort { request ->
            asked += request.url
            val answer = java.io.ByteArrayOutputStream().also { out ->
                FramedOutput(out).run { write(FetchHead(200, listOf("Content-Length" to "2")).toBytes()); finish() }
                FramedOutput(out).run { write("ok".encodeToByteArray()); finish() }
            }
            object : PendingFetch {
                override val answer: InputStream = answer.toByteArray().inputStream()
                override fun close() = Unit
            }
        }).client
        client.newCall(get("https://manga.example/a?b=c").build()).execute().use { assertEquals("ok", it.body.string()) }
        assertEquals(listOf("https://manga.example:443/a?b=c"), asked)
    }

    @Test
    fun bodyBeyondTheLimitAndOneCutShortAreNeverWhole() {
        respond = { it.sendResponseHeaders(200, 0); it.responseBody.write(ByteArray(1_001)); it.responseBody.close() }
        val tooLarge = assertFailsWith<IOException> { client(broker(maxBody = 1_000)).newCall(get("/").build()).execute().use { it.body.bytes() } }
        assertEquals(SourceProblem.TooLarge, tooLarge.problem())
        respond = { it.sendResponseHeaders(200, 100); it.responseBody.write(ByteArray(50)); it.responseBody.flush(); it.close() }
        assertFailsWith<IOException> { client().newCall(get("/").build()).execute().use { it.body.bytes() } }
    }

    @Test
    fun stalledServerEndsAtTheDeadline() {
        val release = Gate("the stalled response")
        respond = { release.pass(20.seconds) }
        try {
            val failure = assertFailsWith<IOException> { client(broker(deadline = 300.milliseconds)).newCall(get("/").build()).execute() }
            assertEquals(SourceProblem.TimedOut, failure.problem())
        } finally {
            release.release()
        }
        release.open()
    }

    @Test
    fun cancellingReleasesAReadOfABodyThatStalls() {
        val release = Gate("the stalled body")
        respond = { it.sendResponseHeaders(200, 0); it.responseBody.write(1); it.responseBody.flush(); release.pass(20.seconds) }
        try {
            val call = client().newCall(get("/").build())
            val reading = CountDownLatch(1)
            var failure: Throwable? = null
            val reader = thread {
                failure = runCatching { call.execute().use { val body = it.body.byteStream(); body.read(); reading.countDown(); body.read() } }.exceptionOrNull()
            }
            assertTrue(reading.await(10, TimeUnit.SECONDS))
            call.cancel()
            reader.join(5_000)
            assertTrue(!reader.isAlive, "The read was not released.")
            assertIs<IOException>(failure)
        } finally {
            release.release()
        }
        release.open()
    }
}
