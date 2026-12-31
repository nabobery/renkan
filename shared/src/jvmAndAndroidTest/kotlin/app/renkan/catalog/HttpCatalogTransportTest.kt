package app.renkan.catalog

import app.renkan.library.storage.RefreshProblem
import app.renkan.testing.Gate
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Fetches from real sockets on this machine. */
class HttpCatalogTransportTest {

    /** Accepts connections on loopback, reads each request's head and lets [answer] write to the socket. */
    private class Server(private val answer: (path: String, socket: Socket) -> Unit) : AutoCloseable {
        private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val heads = ConcurrentLinkedQueue<List<String>>()
        private val sockets = ConcurrentLinkedQueue<Socket>()
        val accepted: Int get() = sockets.size

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = try {
                        listener.accept()
                    } catch (_: SocketException) {
                        break
                    }
                    sockets += socket
                    thread(isDaemon = true) {
                        try {
                            val head = head(socket.getInputStream())
                            heads += head
                            answer(head.first().split(' ')[1], socket)
                        } catch (_: SocketException) {
                            // The client closed the connection.
                        } finally {
                            socket.close()
                        }
                    }
                }
            }
        }

        fun address(path: String): CatalogAddress = assertNotNull(CatalogAddress.parse("http://127.0.0.1:${listener.localPort}$path", allowLoopbackHttp = true))

        private fun head(input: InputStream): List<String> = buildList {
            val line = StringBuilder()
            while (true) {
                val byte = input.read()
                if (byte == -1) break
                if (byte == 10) {
                    if (line.isEmpty()) break
                    add(line.toString())
                    line.clear()
                } else if (byte != 13) {
                    line.append(byte.toChar())
                }
            }
        }

        override fun close() {
            listener.close()
            sockets.forEach { it.close() }
        }
    }

    private fun Socket.send(head: String, body: ByteArray = ByteArray(0)) {
        getOutputStream().write((head.trimIndent().lines().joinToString("\r\n") + "\r\n\r\n").encodeToByteArray() + body)
        getOutputStream().flush()
    }

    private val transport = HttpCatalogTransport(timeout = 10.seconds)

    private fun problem(address: CatalogAddress, transport: HttpCatalogTransport = this.transport, maxBytes: Int = 100, publicOnly: Boolean = false) =
        runBlocking { assertFailsWith<CatalogFetchException> { transport.get(address, maxBytes, publicOnly) }.problem }

    @Test
    fun bytesArriveAsPublishedWithNothingAboutThePersonSent() {
        val published = gzip(CatalogFixtures.sample)
        Server { _, socket -> socket.send("HTTP/1.1 200 OK\nSet-Cookie: a=b\nContent-Encoding: gzip\nContent-Length: ${published.size}", published) }.use { server ->
            repeat(2) {
                val body = runBlocking { transport.get(server.address("/index.pb"), 10_000, publicOnly = false) }
                assertContentEquals(published, assertIs<CatalogResponse.Body>(body).bytes)
            }
            val head = server.heads.last()
            assertTrue("User-Agent: Renkan" in head, "$head")
            assertTrue("Accept-Encoding: identity" in head, "$head")
            assertFalse(head.any { it.startsWith("Cookie", ignoreCase = true) || it.startsWith("Authorization", ignoreCase = true) }, "$head")
        }
    }

    @Test
    fun redirectsAreReportedAndNotFollowed() {
        Server { path, socket -> socket.send(if (path == "/none") "HTTP/1.1 302 Found" else "HTTP/1.1 ${path.drop(1)} Moved\nLocation: /elsewhere") }.use { server ->
            for (status in listOf(301, 302, 303, 307, 308)) {
                assertEquals(CatalogResponse.Redirect("/elsewhere"), runBlocking { transport.get(server.address("/$status"), 100, publicOnly = false) })
            }
            assertEquals(CatalogResponse.Redirect(null), runBlocking { transport.get(server.address("/none"), 100, publicOnly = false) })
            assertEquals(6, server.heads.size)
        }
    }

    @Test
    fun onlyACompleteAnswerCounts() {
        Server { path, socket ->
            when (path) {
                "/cut" -> socket.send("HTTP/1.1 200 OK\nContent-Length: 50", ByteArray(20))
                else -> socket.send("HTTP/1.1 ${path.drop(1)} Status\nContent-Length: 2", ByteArray(2))
            }
        }.use { server ->
            for (status in listOf(204, 206, 304, 401, 404, 500, 503)) assertEquals(RefreshProblem.Refused, problem(server.address("/$status")), "$status")
            // A connection that ends early must not pass as a short index.
            assertEquals(RefreshProblem.Unreachable, problem(server.address("/cut")))
        }
    }

    @Test
    fun bodiesAreBoundedWhateverTheServerDeclares() {
        Server { path, socket ->
            val size = path.substringAfterLast('/').toInt()
            if (path.startsWith("/declared")) socket.send("HTTP/1.1 200 OK\nContent-Length: $size", ByteArray(size)) else socket.send("HTTP/1.0 200 OK", ByteArray(size))
        }.use { server ->
            for (kind in listOf("declared", "undeclared")) {
                assertEquals(100, assertIs<CatalogResponse.Body>(runBlocking { transport.get(server.address("/$kind/100"), 100, publicOnly = false) }).bytes.size)
                assertEquals(RefreshProblem.TooLarge, problem(server.address("/$kind/101")), kind)
            }
        }
    }

    @Test
    fun aHostThatLeadsToThisDeviceIsNotContactedForAPublicOne() {
        Server { _, socket -> socket.send("HTTP/1.1 200 OK\nContent-Length: 0") }.use { server ->
            assertEquals(RefreshProblem.LocalAddress, problem(server.address("/"), publicOnly = true))
            // Connections are accepted in order, so one made before this request would be counted by now.
            runBlocking { transport.get(server.address("/"), 100, publicOnly = false) }
            assertEquals(1, server.accepted)
        }
    }

    @Test
    fun silentAndAbsentServersAreToldApart() {
        val release = Gate("the silent server")
        val closed = Server { _, _ -> release.pass(60.seconds) }.use { server ->
            try {
                assertEquals(RefreshProblem.TimedOut, problem(server.address("/"), HttpCatalogTransport(timeout = 200.milliseconds)))
            } finally {
                release.release()
            }
            release.open()
            server.address("/")
        }
        assertEquals(RefreshProblem.Unreachable, problem(closed))
    }

    @Test
    fun aBodyThatStopsArrivingTimesOut() {
        val release = Gate("the stalled body")
        Server { _, socket ->
            socket.send("HTTP/1.1 200 OK\nContent-Length: 50", ByteArray(10))
            release.pass(60.seconds)
        }.use { server ->
            try {
                assertEquals(RefreshProblem.TimedOut, problem(server.address("/"), HttpCatalogTransport(timeout = 200.milliseconds)))
            } finally {
                release.release()
            }
            release.open()
        }
    }

    /** Cancels a fetch the server leaves waiting in [stage], and waits until the server sees the connection close. */
    private fun cancelWhileWaiting(stage: String, transport: HttpCatalogTransport, awaitHangUp: Boolean): Unit = runBlocking(Dispatchers.Default) {
        val waiting = CompletableDeferred<Unit>()
        val hungUp = CompletableDeferred<Unit>()
        Server { _, socket ->
            if (stage == "body") socket.send("HTTP/1.1 200 OK\nContent-Length: 50", ByteArray(10))
            waiting.complete(Unit)
            try {
                socket.getInputStream().read()
            } finally {
                hungUp.complete(Unit)
            }
        }.use { server ->
            val fetch = async(start = CoroutineStart.UNDISPATCHED) { transport.get(server.address("/"), 100, publicOnly = false) }
            withTimeout(30.seconds) {
                waiting.await()
                fetch.cancelAndJoin()
                if (awaitHangUp) hungUp.await()
            }
        }
    }

    @Test
    fun cancellingReturnsLongBeforeTheServerAnswers() {
        val patient = HttpCatalogTransport(timeout = 10.minutes)
        cancelWhileWaiting("head", patient, awaitHangUp = true)
        cancelWhileWaiting("body", patient, awaitHangUp = false)
    }

    @Test
    fun anAbandonedBodyIsHungUpOnSoonAfterTheTimeout() =
        cancelWhileWaiting("body", HttpCatalogTransport(timeout = 500.milliseconds), awaitHangUp = true)
}
