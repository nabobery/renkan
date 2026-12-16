package app.renkan.source

import app.renkan.library.storage.SourceServer
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.UnknownServiceException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Makes the requests of one source instance. It connects only to the server the person set, below
 * its path, and only there adds how they sign in. What the extension says about signing in is
 * dropped, and so is a header of an answer that repeats the secret. It follows no redirect: the extension asks for the next address, which is checked again.
 *
 * Plain HTTP is refused, except to this device when [allowLoopbackHttp] is set.
 */
internal class SourceBroker(
    private val access: SourceAccess,
    private val allowLoopbackHttp: Boolean,
    client: OkHttpClient = sharedClient,
    private val maxBodyBytes: Long = MAX_BODY_BYTES,
    val deadline: Duration = 60.seconds,
) {
    private val server: HttpUrl = requireNotNull(access.server.address.toHttpUrlOrNull()) { "The server has no address." }
    private val client = client.newBuilder().callTimeout(deadline.inWholeMilliseconds, TimeUnit.MILLISECONDS).build()

    /** One request. [run] blocks until it was answered into its output, and [cancel] ends that from any thread. */
    inner class Exchange(private val request: FetchRequest) {
        private val call by lazy { client.newCall(checked(request)) }

        @Volatile
        private var cancelled = false

        fun cancel() {
            cancelled = true
            runCatching { call.cancel() }
        }

        /** Writes a [FetchHead] and the body, or why there is none. */
        fun run(out: OutputStream) {
            var section = FramedOutput(out)
            val failure = try {
                if (cancelled) throw InterruptedIOException("Cancelled.")
                call.execute().use { response ->
                    section.write(head(response).toBytes())
                    section.finish()
                    section = FramedOutput(out)
                    copy(response, section)
                    section.finish()
                }
                return
            } catch (failure: IOException) {
                failure
            }
            // The extension's end may be gone, which is then why this failed.
            runCatching { section.fail(failure.asSourceFailure()) }
        }
    }

    private fun checked(request: FetchRequest): Request {
        val url = request.url.toHttpUrlOrNull()?.takeIf(::isPermitted) ?: throw SourceFailure(SourceProblem.AddressRefused)
        if (request.method !in METHODS) throw SourceFailure(SourceProblem.Unsupported, request.method)
        // OkHttp accepts a colon in a name, after which a server would read another header than the one checked here.
        if (request.headers.any { (name, _) -> !FIELD_NAME.matches(name) }) throw SourceFailure(SourceProblem.Failed, "A header is malformed.")
        val headers = Headers.Builder()
        try {
            for ((name, value) in request.headers) if (name.lowercase() !in DROPPED && !name.equals(access.header, ignoreCase = true)) headers.add(name, value)
            headers.set(access.header, access.secret)
        } catch (failure: IllegalArgumentException) {
            throw SourceFailure(SourceProblem.Failed, "A header is malformed.", failure)
        }
        val body = if (request.method == "POST") (request.body ?: ByteArray(0)).toRequestBody() else null
        return Request.Builder().url(url).headers(headers.build()).method(request.method, body).build()
    }

    private fun isPermitted(url: HttpUrl): Boolean {
        if (url.scheme != server.scheme || url.host != server.host || url.port != server.port) return false
        if (!url.isHttps && !(allowLoopbackHttp && url.host in LOOPBACK)) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if (!SourceServer.isUnambiguousPath(url.encodedPath)) return false
        // As sent, because servers treat an encoded delimiter unlike a plain one.
        val below = server.encodedPathSegments.dropLastWhile { it.isEmpty() }
        return url.encodedPathSegments.take(below.size) == below
    }

    private fun head(response: Response): FetchHead = FetchHead(response.code, response.headers.filter { (name, value) ->
        name.lowercase() !in UNANSWERED && !name.contains(access.secret, ignoreCase = true) && access.secret !in value
    })

    private fun copy(response: Response, out: OutputStream) {
        val body = response.body
        if (body.contentLength() > maxBodyBytes) throw SourceFailure(SourceProblem.TooLarge)
        val input = body.byteStream()
        val chunk = ByteArray(FramedOutput.MAX_CHUNK)
        var total = 0L
        while (true) {
            val count = input.read(chunk)
            if (count == -1) return
            total += count
            if (total > maxBodyBytes) throw SourceFailure(SourceProblem.TooLarge)
            out.write(chunk, 0, count)
        }
    }

    companion object {
        /** More than the reader accepts for a page. */
        const val MAX_BODY_BYTES = 64L * 1024 * 1024
        private val FIELD_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
        private val METHODS = setOf("GET", "HEAD", "POST")
        private val LOOPBACK = setOf("localhost", "127.0.0.1")

        private val DROPPED = setOf(
            "accept-encoding", "authorization", "connection", "content-length", "cookie", "expect", "host", "keep-alive", "proxy-authorization",
            "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade",
        )
        private val UNANSWERED = setOf("connection", "keep-alive", "proxy-authenticate", "proxy-connection", "set-cookie", "trailer", "transfer-encoding", "upgrade")

        private val sharedClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false).followSslRedirects(false)
                .cookieJar(CookieJar.NO_COOKIES).cache(null)
                .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }
}

internal fun IOException.asSourceFailure(): SourceFailure = when (this) {
    is SourceFailure -> this
    is SSLException, is UnknownServiceException -> SourceFailure(SourceProblem.InsecureConnection, cause = this)
    is InterruptedIOException -> SourceFailure(SourceProblem.TimedOut, cause = this)
    else -> SourceFailure(SourceProblem.Unreachable, cause = this)
}
