package app.renkan.source

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketImpl
import java.security.Principal
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient

/**
 * Makes every connection of this client end at [port] instead of a network. That is below all
 * interceptors, authenticators and redirects an extension adds, so they behave as anywhere else.
 *
 * The client believes in a proxy at an address, which keeps it from looking up names. It also
 * believes in its TLS session, which says nothing: Renkan connects and checks certificates itself.
 */
internal fun OkHttpClient.Builder.connectTo(port: FetchPort): OkHttpClient.Builder = this
    .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 1)))
    .socketFactory(RelaySockets(port))
    .sslSocketFactory(RelayedTls, NoTrust)
    .hostnameVerifier { _, _ -> true }
    .retryOnConnectionFailure(false)
    // Renkan limits each request, so the client only has to outlast that.
    .readTimeout(3, TimeUnit.MINUTES)

private class RelaySockets(private val port: FetchPort) : SocketFactory() {
    override fun createSocket(): Socket = RelaySocket(port)
    override fun createSocket(host: String, port: Int): Socket = throw SocketException("Extensions connect through Renkan.")
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = createSocket(host, port)
    override fun createSocket(host: InetAddress, port: Int): Socket = createSocket("", port)
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = createSocket("", port)
}

/**
 * A connection that takes one HTTP request, after a CONNECT for one to an HTTPS address, and reads
 * the answer as it arrives. Closing it ends the fetch, also while another thread waits for it.
 */
private class RelaySocket(private val port: FetchPort) : Socket(null as SocketImpl?) {
    private val written = ByteArrayOutputStream()
    private var tunnel: String? = null
    private var consented = false
    private var fetch: PendingFetch? = null
    private var closed = false

    private val output = object : OutputStream() {
        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(bytes: ByteArray, offset: Int, length: Int) = synchronized(written) {
            if (written.size() + length > FetchRequest.MAX_BYTES) throw SourceFailure(SourceProblem.TooLarge)
            written.write(bytes, offset, length)
        }
    }

    private val input = object : InputStream() {
        private var answer: InputStream? = null

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            answer?.let { current ->
                val count = current.read(bytes, offset, length)
                // Only the answers to CONNECT and to a request still without its body are followed by another.
                if (count != -1 || fetch != null) return count
            }
            answer = next()
            return answer!!.read(bytes, offset, length)
        }
    }

    private fun next(): InputStream {
        val bytes = synchronized(written) {
            val bytes = written.toByteArray()
            if (consented || !HttpText.awaitsConsent(bytes)) bytes.also { written.reset() } else null
        }
        if (bytes == null) {
            consented = true
            return ByteArrayInputStream("HTTP/1.1 100 Continue\r\n\r\n".encodeToByteArray())
        }
        val request = HttpText.request(bytes)
        if (request.method == "CONNECT") {
            tunnel = "https://${request.target}"
            return ByteArrayInputStream("HTTP/1.1 200 OK\r\n\r\n".encodeToByteArray())
        }
        val url = tunnel?.plus(request.target) ?: request.target
        val started = synchronized(this) {
            if (closed) throw SocketException("Socket closed")
            // The whole body is there, so the server is not asked whether it wants one.
            val headers = request.headers.filterNot { it.first.equals("Expect", ignoreCase = true) }
            port.start(FetchRequest(request.method, url, headers, request.body)).also { fetch = it }
        }
        val head = FetchHead.read(FramedInput(started.answer).readAtMost(FetchRequest.MAX_BYTES)) ?: throw SourceFailure(SourceProblem.Failed)
        return SequenceInputStream(ByteArrayInputStream(HttpText.head(head)), FramedInput(started.answer))
    }

    override fun getInputStream(): InputStream = input
    override fun getOutputStream(): OutputStream = output

    override fun connect(endpoint: SocketAddress?) = Unit
    override fun connect(endpoint: SocketAddress?, timeout: Int) = Unit
    override fun isConnected() = true
    override fun isClosed() = synchronized(this) { closed }
    override fun isInputShutdown() = isClosed
    override fun isOutputShutdown() = isClosed
    override fun shutdownInput() = close()
    override fun shutdownOutput() = Unit
    override fun getSoTimeout() = 0
    override fun setSoTimeout(timeout: Int) = Unit
    override fun setTcpNoDelay(on: Boolean) = Unit
    override fun getInetAddress(): InetAddress? = null

    override fun close() {
        synchronized(this) {
            closed = true
            fetch
        }?.close()
    }
}

/** The bytes of HTTP/1.1 as OkHttp writes and reads them. */
private object HttpText {
    class Request(val method: String, val target: String, val headers: List<Pair<String, String>>, val body: ByteArray?)

    fun request(bytes: ByteArray): Request {
        val end = bytes.indexOfHeadEnd()
        if (end == -1) throw IOException("The request is incomplete.")
        val lines = bytes.decodeToString(0, end).split("\r\n")
        val (method, target) = lines.first().split(' ').also { if (it.size != 3) throw IOException("The request is malformed.") }
        val headers = headers(lines)
        val rest = bytes.copyOfRange(end + HEAD_END.size, bytes.size)
        val body = if (headers.value("Transfer-Encoding") != null) unchunked(rest) else headers.value("Content-Length")?.let { rest }
        return Request(method, target, headers, body)
    }

    /** Whether [bytes] are only the head of a request whose body follows once the server agrees to take it. */
    fun awaitsConsent(bytes: ByteArray): Boolean {
        val end = bytes.indexOfHeadEnd()
        if (end == -1 || end + HEAD_END.size != bytes.size) return false
        return headers(bytes.decodeToString(0, end).split("\r\n")).value("Expect").equals("100-continue", ignoreCase = true)
    }

    private fun headers(head: List<String>) = head.drop(1).map { line -> line.substringBefore(':') to line.substringAfter(':').trim() }
    private fun List<Pair<String, String>>.value(name: String) = firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    /** The connection ends with the body, so a length is stated only when the server stated one. */
    fun head(head: FetchHead): ByteArray = buildString {
        append("HTTP/1.1 ${head.status} \r\n")
        head.headers.forEach { (name, value) -> append("$name: $value\r\n") }
        append("Connection: close\r\n\r\n")
    }.encodeToByteArray()

    private fun unchunked(bytes: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        var at = 0
        while (true) {
            val line = generateSequence(at) { it + 1 }.first { if (it + 1 >= bytes.size) throw IOException("The request is incomplete."); bytes[it] == CR && bytes[it + 1] == LF }
            val size = bytes.decodeToString(at, line).substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("The request is malformed.")
            at = line + 2
            if (size == 0) return body.toByteArray()
            if (size < 0 || at + size + 2 > bytes.size) throw IOException("The request is incomplete.")
            body.write(bytes, at, size)
            at += size + 2
        }
    }

    private fun ByteArray.indexOfHeadEnd(): Int = (0..size - HEAD_END.size).firstOrNull { at -> HEAD_END.indices.all { this[at + it] == HEAD_END[it] } } ?: -1

    private const val CR = '\r'.code.toByte()
    private const val LF = '\n'.code.toByte()
    private val HEAD_END = byteArrayOf(CR, LF, CR, LF)
}

/** Never asked, because no certificate reaches an extension's process. */
@Suppress("CustomX509TrustManager")
private object NoTrust : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("Renkan checks certificates.")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("Renkan checks certificates.")
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private object RelayedTls : SSLSocketFactory() {
    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket = RelayedTlsSocket(socket)
    override fun getDefaultCipherSuites() = RelayedSession.suites
    override fun getSupportedCipherSuites() = RelayedSession.suites
    override fun createSocket(host: String, port: Int): Socket = throw SocketException("Extensions connect through Renkan.")
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = createSocket(host, port)
    override fun createSocket(host: InetAddress, port: Int): Socket = createSocket("", port)
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = createSocket("", port)
}

private class RelayedTlsSocket(private val socket: Socket) : SSLSocket() {
    override fun getInputStream(): InputStream = socket.getInputStream()
    override fun getOutputStream(): OutputStream = socket.getOutputStream()
    override fun close() = socket.close()
    override fun isConnected() = true
    override fun isClosed() = socket.isClosed
    override fun isInputShutdown() = socket.isInputShutdown
    override fun isOutputShutdown() = socket.isOutputShutdown
    override fun getSoTimeout() = 0
    override fun setSoTimeout(timeout: Int) = Unit
    override fun startHandshake() = Unit
    override fun getSession(): SSLSession = RelayedSession
    override fun getSupportedCipherSuites() = RelayedSession.suites
    override fun getEnabledCipherSuites() = RelayedSession.suites
    override fun setEnabledCipherSuites(suites: Array<String>) = Unit
    override fun getSupportedProtocols() = RelayedSession.protocols
    override fun getEnabledProtocols() = RelayedSession.protocols
    override fun setEnabledProtocols(protocols: Array<String>) = Unit
    override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) = Unit
    override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) = Unit
    override fun getUseClientMode() = true
    override fun setUseClientMode(mode: Boolean) = Unit
    override fun getNeedClientAuth() = false
    override fun setNeedClientAuth(need: Boolean) = Unit
    override fun getWantClientAuth() = false
    override fun setWantClientAuth(want: Boolean) = Unit
    override fun getEnableSessionCreation() = true
    override fun setEnableSessionCreation(flag: Boolean) = Unit
}

private object RelayedSession : SSLSession {
    val suites get() = arrayOf("TLS_AES_128_GCM_SHA256")
    val protocols get() = arrayOf("TLSv1.3")

    override fun getCipherSuite() = "TLS_AES_128_GCM_SHA256"
    override fun getProtocol() = "TLSv1.3"
    override fun getPeerCertificates(): Array<Certificate> = throw SSLPeerUnverifiedException("Renkan checks certificates.")
    @Deprecated("Android still declares it.")
    override fun getPeerCertificateChain(): Array<javax.security.cert.X509Certificate> = throw SSLPeerUnverifiedException("Renkan checks certificates.")
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getPeerPrincipal(): Principal = throw SSLPeerUnverifiedException("Renkan checks certificates.")
    override fun getLocalPrincipal(): Principal? = null
    override fun getId() = ByteArray(0)
    override fun getSessionContext(): SSLSessionContext? = null
    override fun getCreationTime() = 0L
    override fun getLastAccessedTime() = 0L
    override fun invalidate() = Unit
    override fun isValid() = true
    override fun putValue(name: String, value: Any) = Unit
    override fun getValue(name: String): Any? = null
    override fun removeValue(name: String) = Unit
    override fun getValueNames() = emptyArray<String>()
    override fun getPeerHost(): String? = null
    override fun getPeerPort() = -1
    override fun getPacketBufferSize() = 16 * 1024
    override fun getApplicationBufferSize() = 16 * 1024
}
