package app.renkan.source

import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceServer
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.UnknownServiceException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Makes the requests of one source instance. It connects only where [access] says: to the server the
 * person set, below its path, or to the websites they approved. Only there it adds how they sign in.
 * What the extension says about signing in is dropped, and so is a header of an answer that repeats
 * the secret. It follows no redirect: the extension asks for the next address, which is checked again.
 *
 * A website's name must lead to the public internet. Behind a proxy that is not known, because the
 * proxy looks names up.
 *
 * Plain HTTP is refused, except to this device when [allowLoopbackHttp] is set.
 */
internal class SourceBroker(
    private val access: SourceAccess,
    private val allowLoopbackHttp: Boolean,
    client: OkHttpClient = sharedClient,
    private val maxBodyBytes: Long = MAX_BODY_BYTES,
    val deadline: Duration = 60.seconds,
    private val resolve: (String) -> List<InetAddress> = Dns.SYSTEM::lookup,
) {
    val requests = (access as? SourceAccess.Sites)?.requests ?: SiteRequests()
    private val target = when (access) {
        is SourceAccess.Server -> Server(access)
        is SourceAccess.Sites -> Sites(access)
    }
    private val client = client.newBuilder().callTimeout(deadline.inWholeMilliseconds, TimeUnit.MILLISECONDS).dns(target).build()

    /** One request. [run] blocks until it was answered into its output, and [cancel] ends that from any thread. */
    inner class Exchange(private val request: FetchRequest) {
        private val checked by lazy { checked(request) }
        private val call by lazy { client.newCall(checked) }

        @Volatile
        private var cancelled = false

        fun cancel() {
            cancelled = true
            runCatching { call.cancel() }
        }

        /** Writes a [FetchHead] and the body, or why there is none. */
        fun run(out: OutputStream) {
            target.started()
            try {
                answer(out)
            } finally {
                target.finished()
            }
        }

        private fun answer(out: OutputStream) {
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
            val reason = failure.asSourceFailure()
            if (reason.problem == SourceProblem.AddressRefused) requests.addressRefused()
            // The extension's end may be gone, which is then why this failed.
            runCatching { section.fail(reason) }
        }
    }

    private fun checked(request: FetchRequest): Request {
        val url = request.url.toHttpUrlOrNull() ?: throw SourceFailure(SourceProblem.AddressRefused)
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) throw SourceFailure(SourceProblem.AddressRefused)
        target.check(url)
        if (request.method !in METHODS) throw SourceFailure(SourceProblem.Unsupported, request.method)
        // OkHttp accepts a colon in a name, after which a server would read another header than the one checked here.
        if (request.headers.any { (name, _) -> !FIELD_NAME.matches(name) }) throw SourceFailure(SourceProblem.Failed, "A header is malformed.")
        val headers = Headers.Builder()
        try {
            for ((name, value) in request.headers) if (name.lowercase() !in DROPPED) headers.add(name, value)
            target.signIn(url, headers)
        } catch (failure: IllegalArgumentException) {
            throw SourceFailure(SourceProblem.Failed, "A header is malformed.", failure)
        }
        val body = if (request.method == "POST") (request.body ?: ByteArray(0)).toRequestBody() else null
        return Request.Builder().url(url).headers(headers.build()).method(request.method, body).build()
    }

    private fun head(response: Response): FetchHead {
        when (response.code) {
            401 -> requests.signInAsked()
            403 -> requests.forbidden()
        }
        target.answered(response)
        val secrets = target.secrets() ?: return FetchHead(response.code, emptyList())
        return FetchHead(response.code, response.headers.filter { (name, value) ->
            name.lowercase() !in UNANSWERED && secrets.none { name.contains(it, ignoreCase = true) || it in value }
        })
    }

    /** The rules for where requests go and what is added to them. */
    private interface Target : Dns {
        /** Throws unless the source may ask for [url]. */
        fun check(url: HttpUrl)

        /** Adds how the person signed in. */
        fun signIn(url: HttpUrl, headers: Headers.Builder)

        /** Takes over what [response] says about signing in. */
        fun answered(response: Response) = Unit

        /** What no header of an answer that arrives now may repeat, or null when it may have no headers at all. */
        fun secrets(): Collection<String>?

        /** Called before and after each request, however it ends. */
        fun started() = Unit
        fun finished() = Unit
    }

    private inner class Server(private val access: SourceAccess.Server) : Target {
        private val server: HttpUrl = requireNotNull(access.server.address.toHttpUrlOrNull()) { "The server has no address." }

        override fun check(url: HttpUrl) {
            if (!isPermitted(url)) throw SourceFailure(SourceProblem.AddressRefused)
        }

        private fun isPermitted(url: HttpUrl): Boolean {
            if (url.scheme != server.scheme || url.host != server.host || url.port != server.port) return false
            if (!url.isHttps && !(allowLoopbackHttp && url.host in LOOPBACK)) return false
            if (!SourceServer.isUnambiguousPath(url.encodedPath)) return false
            // As sent, because servers treat an encoded delimiter unlike a plain one.
            val below = server.encodedPathSegments.dropLastWhile { it.isEmpty() }
            return url.encodedPathSegments.take(below.size) == below
        }

        override fun signIn(url: HttpUrl, headers: Headers.Builder) {
            headers.set(access.header, access.secret)
        }

        override fun secrets() = listOf(access.secret)
        override fun lookup(hostname: String) = resolve(hostname)
    }

    private inner class Sites(private val access: SourceAccess.Sites) : Target {
        /** The hosts of the approved sites that were asked for. Any other name looked up is that of the device's proxy. */
        private val hosts = ConcurrentHashMap.newKeySet<String>()

        private fun origin(url: HttpUrl) = SiteOrigin.of("${url.scheme}://${url.host}:${url.port}", allowLoopbackHttp)

        override fun check(url: HttpUrl) {
            val origin = origin(url) ?: throw SourceFailure(SourceProblem.AddressRefused)
            if (origin in access.origins) {
                hosts += url.host
                return
            }
            access.requests.refused(origin)
            throw SourceFailure(SourceProblem.OriginNotApproved, origin.address)
        }

        private val used = UsedCookies()

        override fun started() = used.started()
        override fun finished() = used.finished()

        override fun signIn(url: HttpUrl, headers: Headers.Builder) {
            val cookies = access.session.cookies
            used.add(cookies.values())
            cookies.header(origin(url)!!)?.let { headers.set("Cookie", it) }
        }

        override fun answered(response: Response) {
            val url = response.request.url
            val now = System.currentTimeMillis()
            for (cookie in Cookie.parseAll(url, response.headers)) {
                if (cookie.path != "/") continue
                used.renew(cookie.value.takeIf { cookie.expiresAt > now }) { value ->
                    access.renew(origin(url)!!, cookie.name, value) { other -> cookie.matches("${other.address}/".toHttpUrl()) }
                }
            }
        }

        override fun secrets(): Collection<String>? {
            used.add(access.session.cookies.values())
            return used.values()
        }

        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = resolve(hostname)
            if (hostname in hosts && !(allowLoopbackHttp && hostname in LOOPBACK) && !addresses.all(::isPublicAddress)) throw SourceFailure(SourceProblem.AddressRefused)
            return addresses
        }
    }

    /**
     * The cookie values used since no request was on its way. Any answer may repeat one, also after
     * another answer replaced it. Too many to remember count as unknown.
     */
    private class UsedCookies {
        private val values = LinkedHashSet<String>()
        private var length = 0
        private var requests = 0

        @Synchronized
        fun started() {
            requests++
        }

        @Synchronized
        fun finished() {
            if (--requests > 0) return
            values.clear()
            length = 0
        }

        /** Adds [cookies], except short ones, which would also be found where nothing repeats them. */
        @Synchronized
        fun add(cookies: List<String>) {
            for (value in cookies) if (value.length >= MIN_RECOGNIZED && length <= MAX_USED && values.add(value)) length += value.length
        }

        /** Adds [value] if [change] takes it over, before anyone can replace it again. Null ends a cookie. */
        @Synchronized
        fun renew(value: String?, change: (String?) -> Boolean) {
            if (change(value) && value != null) add(listOf(value))
        }

        @Synchronized
        fun values(): Collection<String>? = values.toList().takeIf { length <= MAX_USED }
    }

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
        private const val MIN_RECOGNIZED = 8
        private const val MAX_USED = 16 * SiteCookies.MAX_CHARS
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
