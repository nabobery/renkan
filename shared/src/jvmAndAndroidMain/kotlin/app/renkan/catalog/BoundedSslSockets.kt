package app.renkan.catalog

import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** The server sent more than [ReceiveAllowance] left for something else than the body. */
internal class ResponseTooLargeException : ProtocolException("The response is too large.")

/**
 * How many bytes may still arrive before the HTTP client must hand some of the body over. A client
 * keeps headers and trailers whole while it reads them, so this bounds what it holds. Used up, it
 * stays so until renewed, also for a connection the client opens to try again.
 *
 * Belongs to one exchange and the thread that runs it.
 */
internal class ReceiveAllowance(private val limit: Long) {
    private var left = limit

    /** Whether the client ever asked for more. It may have hidden that failure. */
    var isExceeded = false
        private set

    fun renew() {
        left = limit
    }

    /** How many of [wanted] bytes may be read now. */
    fun grant(wanted: Long): Long {
        if (left == 0L) {
            isExceeded = true
            throw ResponseTooLargeException()
        }
        return minOf(wanted, left)
    }

    fun spend(received: Long) {
        left -= received
    }
}

/**
 * Makes the sockets [factory] makes, and takes every byte read from them, after decryption, from [allowance].
 *
 * HTTP clients connect a plain socket and then add TLS to it. This supports only that.
 */
internal class BoundedSslSockets(private val factory: SSLSocketFactory, private val allowance: ReceiveAllowance) : SSLSocketFactory() {
    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        BoundedSslSocket(factory.createSocket(socket, host, port, autoClose) as SSLSocket, allowance)

    override fun getDefaultCipherSuites(): Array<String> = factory.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = factory.supportedCipherSuites

    override fun createSocket(host: String, port: Int): Socket = unsupported()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = unsupported()

    private fun unsupported(): Nothing = throw SocketException("Only adding TLS to a connected socket is supported.")
}

private class BoundedSslSocket(private val socket: SSLSocket, allowance: ReceiveAllowance) : SSLSocket() {
    private val input by lazy { BoundedInputStream(socket.inputStream, allowance) }

    override fun getInputStream(): InputStream = input
    override fun getOutputStream() = socket.outputStream
    override fun close() = socket.close()
    override fun shutdownInput() = socket.shutdownInput()
    override fun shutdownOutput() = socket.shutdownOutput()

    override fun isBound() = socket.isBound
    override fun isConnected() = socket.isConnected
    override fun isClosed() = socket.isClosed
    override fun isInputShutdown() = socket.isInputShutdown
    override fun isOutputShutdown() = socket.isOutputShutdown
    override fun getInetAddress(): InetAddress? = socket.inetAddress
    override fun getLocalAddress(): InetAddress? = socket.localAddress
    override fun getPort() = socket.port
    override fun getLocalPort() = socket.localPort
    override fun getRemoteSocketAddress(): SocketAddress? = socket.remoteSocketAddress
    override fun getLocalSocketAddress(): SocketAddress? = socket.localSocketAddress
    override fun getSoTimeout() = socket.soTimeout
    override fun setSoTimeout(timeout: Int) {
        socket.soTimeout = timeout
    }
    override fun getTcpNoDelay() = socket.tcpNoDelay
    override fun setTcpNoDelay(on: Boolean) {
        socket.tcpNoDelay = on
    }

    override fun startHandshake() = socket.startHandshake()
    override fun getSession(): SSLSession = socket.session
    override fun getHandshakeSession(): SSLSession? = socket.handshakeSession
    // Added in API 29. Only a platform that has it calls it.
    @Suppress("NewApi")
    override fun getApplicationProtocol(): String? = socket.applicationProtocol
    override fun getSSLParameters(): SSLParameters = socket.sslParameters
    override fun setSSLParameters(parameters: SSLParameters) {
        socket.sslParameters = parameters
    }
    override fun getSupportedCipherSuites(): Array<String> = socket.supportedCipherSuites
    override fun getEnabledCipherSuites(): Array<String> = socket.enabledCipherSuites
    override fun setEnabledCipherSuites(suites: Array<String>) {
        socket.enabledCipherSuites = suites
    }
    override fun getSupportedProtocols(): Array<String> = socket.supportedProtocols
    override fun getEnabledProtocols(): Array<String> = socket.enabledProtocols
    override fun setEnabledProtocols(protocols: Array<String>) {
        socket.enabledProtocols = protocols
    }
    override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) = socket.addHandshakeCompletedListener(listener)
    override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) = socket.removeHandshakeCompletedListener(listener)
    override fun getUseClientMode() = socket.useClientMode
    override fun setUseClientMode(mode: Boolean) {
        socket.useClientMode = mode
    }
    override fun getNeedClientAuth() = socket.needClientAuth
    override fun setNeedClientAuth(need: Boolean) {
        socket.needClientAuth = need
    }
    override fun getWantClientAuth() = socket.wantClientAuth
    override fun setWantClientAuth(want: Boolean) {
        socket.wantClientAuth = want
    }
    override fun getEnableSessionCreation() = socket.enableSessionCreation
    override fun setEnableSessionCreation(flag: Boolean) {
        socket.enableSessionCreation = flag
    }
}

private class BoundedInputStream(input: InputStream, private val allowance: ReceiveAllowance) : FilterInputStream(input) {
    override fun read(): Int {
        allowance.grant(1)
        return super.read().also { if (it != -1) allowance.spend(1) }
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
        super.read(bytes, offset, allowance.grant(length.toLong()).toInt()).also { if (it > 0) allowance.spend(it.toLong()) }

    override fun skip(count: Long): Long = super.skip(allowance.grant(count)).also(allowance::spend)

    override fun markSupported() = false
}
