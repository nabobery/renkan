package app.renkan.source

import app.renkan.library.storage.SourceServer
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal abstract class SourceNetworkFixture {
    protected class Seen(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    protected val seen = CopyOnWriteArrayList<Seen>()
    protected val workers = Executors.newCachedThreadPool()
    protected var respond: (HttpExchange) -> Unit = { it.answer(200, "ok".encodeToByteArray()) }
    protected val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = workers
        createContext("/") { exchange ->
            seen += Seen(
                exchange.requestMethod, exchange.requestURI.toString(),
                exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString() }, exchange.requestBody.readBytes(),
            )
            try { respond(exchange) } catch (_: IOException) { } finally { exchange.close() }
        }
        start()
    }
    protected val address = "http://127.0.0.1:${server.address.port}"

    @AfterTest
    fun stop() {
        server.stop(0)
        workers.shutdownNow()
    }

    protected fun HttpExchange.answer(status: Int, body: ByteArray) {
        sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) responseBody.write(body)
    }

    protected fun broker(base: String = address, loopback: Boolean = true, maxBody: Long = 1_000_000, deadline: Duration = 20.seconds, secret: String = "the real key") =
        SourceBroker(SourceAccess.Server(SourceServer.parse(base)!!, "X-API-Key", secret), loopback, maxBodyBytes = maxBody, deadline = deadline)

    protected fun respondWithKey() {
        respond = { exchange ->
            exchange.responseHeaders["X-Seen"] = "you sent the real key"
            exchange.responseHeaders["X-the-real-key"] = "1"
            exchange.responseHeaders["X-Other"] = "kept"
            exchange.answer(200, "ok".encodeToByteArray())
        }
    }
}
