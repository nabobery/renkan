package app.renkan.catalog

import app.renkan.library.storage.RefreshProblem
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Fetches over the platform's HTTP client. It sends no cookies, credentials or stored responses, and
 * asks for the bytes as published, so nothing is decompressed before its size is checked. Over TLS
 * headers and trailers are bounded too, because Android's client keeps any number of them.
 *
 * Blocking work runs on its own thread. Cancelling the caller returns at once, and its result is
 * dropped. The thread closes the connection as soon as the platform lets go of it: at once while it
 * waits for the answer, and within [timeout] and a few seconds while it connects or waits for more of a body.
 */
internal class HttpCatalogTransport(
    private val timeout: Duration = 15.seconds,
    private val sockets: SSLSocketFactory? = null,
) : CatalogTransport {

    private val workers = CoroutineScope(Dispatchers.IO)

    override suspend fun get(address: CatalogAddress, maxBytes: Int, publicOnly: Boolean): CatalogResponse =
        suspendCancellableCoroutine { caller ->
            val exchange = Exchange(address, maxBytes, publicOnly)
            caller.invokeOnCancellation { exchange.abandon() }
            workers.launch {
                val answer = runCatching { exchange.run() }
                if (caller.isActive) answer.fold(caller::resume) { caller.resumeWithException(it.asFetchFailure()) }
            }
        }

    private inner class Exchange(private val address: CatalogAddress, private val maxBytes: Int, private val publicOnly: Boolean) {
        @Volatile
        private var abandoned = false
        private var connection: HttpURLConnection? = null
        private val allowance = ReceiveAllowance(MAX_UNSEEN_BYTES)

        fun abandon() {
            abandoned = true
            workers.launch { synchronized(this@Exchange) { connection }?.disconnect() }
        }

        fun run(): CatalogResponse {
            if (publicOnly && InetAddress.getAllByName(address.host).any { it.isOnLocalNetwork() }) {
                throw CatalogFetchException(RefreshProblem.LocalAddress)
            }
            val opened = open()
            synchronized(this) { connection = opened }
            try {
                requireWanted()
                val status = opened.responseCode
                // The JDK may answer with what it read of the headers before it failed.
                if (allowance.isExceeded) throw ResponseTooLargeException()
                return when {
                    status == HttpURLConnection.HTTP_OK -> CatalogResponse.Body(body(opened))
                    status in REDIRECTS -> CatalogResponse.Redirect(opened.getHeaderField("Location"))
                    else -> throw CatalogFetchException(RefreshProblem.Refused)
                }
            } catch (failure: IOException) {
                throw if (allowance.isExceeded) CatalogFetchException(RefreshProblem.TooLarge, failure) else failure
            } finally {
                opened.disconnect()
            }
        }

        private fun open(): HttpURLConnection {
            val connection = URI(address.text).toURL().openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = timeout.inWholeMilliseconds.toInt()
            connection.readTimeout = timeout.inWholeMilliseconds.toInt()
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", "Renkan")
            connection.setRequestProperty("Connection", "close")
            if (connection is HttpsURLConnection) {
                connection.sslSocketFactory = BoundedSslSockets(sockets ?: connection.sslSocketFactory, allowance)
            }
            return connection
        }

        private fun body(connection: HttpURLConnection): ByteArray {
            val declared = connection.contentLengthLong
            if (declared > maxBytes) throw CatalogFetchException(RefreshProblem.TooLarge)
            val received = ByteArrayOutputStream()
            val chunk = ByteArray(CHUNK_BYTES)
            connection.inputStream.use { input ->
                while (true) {
                    requireWanted()
                    allowance.renew()
                    val count = input.read(chunk, 0, minOf(chunk.size, maxBytes - received.size() + 1))
                    if (count == -1) break
                    if (count > maxBytes - received.size()) throw CatalogFetchException(RefreshProblem.TooLarge)
                    received.write(chunk, 0, count)
                }
            }
            // The JDK reports an early end of the connection as the end of the body.
            if (declared != -1L && received.size().toLong() != declared) throw CatalogFetchException(RefreshProblem.Unreachable)
            return received.toByteArray()
        }

        private fun requireWanted() {
            if (abandoned) throw InterruptedIOException("The caller no longer waits.")
        }
    }

    private fun Throwable.asFetchFailure(): Throwable = when (this) {
        is CatalogFetchException -> this
        is InterruptedIOException -> CatalogFetchException(RefreshProblem.TimedOut, this)
        is SSLException -> CatalogFetchException(RefreshProblem.InsecureConnection, this)
        is IOException -> CatalogFetchException(RefreshProblem.Unreachable, this)
        // A platform policy refuses the connection, such as one without the network permission.
        is SecurityException -> CatalogFetchException(RefreshProblem.Unreachable, this)
        else -> this
    }

    private companion object {
        const val CHUNK_BYTES = 16 * 1024

        /** Room for the headers, or for one read of the body with what the client reads ahead. */
        const val MAX_UNSEEN_BYTES = 128 * 1024L
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
    }
}
