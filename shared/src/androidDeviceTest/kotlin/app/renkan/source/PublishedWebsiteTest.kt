package app.renkan.source

import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.activation.AndroidPackageInspector
import app.renkan.activation.PackageCode
import app.renkan.catalog.SourceId
import app.renkan.library.storage.SiteOrigin
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.CookieJar
import okhttp3.OkHttpClient

/**
 * Replays a published extension against one server on this device that stands in for all its sites,
 * which are never reached. Without the arguments that [docs/building.md] names it checks nothing.
 * Each step is logged, since an extension may load and list and still not read.
 */
class PublishedWebsiteTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val given = InstrumentationRegistry.getArguments()

    private fun argument(name: String): String? = given.getString("renkan.$name")
    private fun say(step: String) = Log.i("RenkanWebsite", step)

    /** Trusts only the certificate given, and takes every connection to the server on this device. */
    private fun client(port: Int, certificate: File): OkHttpClient {
        val trusted = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("replay", certificate.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) })
        }
        val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }.trustManagers.single() as X509TrustManager
        val sockets = object : SocketFactory() {
            override fun createSocket() = object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) = super.connect(InetSocketAddress("127.0.0.1", port), timeout)
            }
            override fun createSocket(host: String, port: Int) = error("unused")
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) = error("unused")
            override fun createSocket(host: InetAddress, port: Int) = error("unused")
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) = error("unused")
        }
        return OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES)
            .socketFactory(sockets).sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }.socketFactory, manager).build()
    }

    @Test
    fun websiteIsListedAndReadThroughRenkan(): Unit = runBlocking {
        val extension = argument("website") ?: return@runBlocking
        val id = SourceId(assertNotNull(argument("websiteSource")).toLong())
        val port = assertNotNull(argument("websitePort")).toInt()
        val sites = assertNotNull(argument("websiteSites")).split(',').map { assertNotNull(SiteOrigin.of(it)) }.toSet()
        val file = File(context.cacheDir, "website.apk").also { File(extension).copyTo(it, overwrite = true) }
        val pages = File(context.filesDir, "website-pages").apply { deleteRecursively(); mkdirs() }
        val code = PackageCode(file.toPath(), assertNotNull(AndroidPackageInspector(context.packageManager).inspect(file.toPath())).entryClasses)
        val client = client(port, File(assertNotNull(argument("websiteCertificate"))))
        val requests = SiteRequests()
        val access = SourceAccess.Sites(sites, SiteSession(SiteCookies.None), requests)
        val sources = IsolatedSources(context, allowLoopbackHttp = false, brokerOf = { SourceBroker(it, false, client, resolve = { listOf(InetAddress.getByName("198.41.0.4")) }) })

        /** Allows what is asked for in vain, as the person would one by one, and asks again. */
        suspend fun <T> step(name: String, ask: suspend () -> T): T {
            while (true) {
                val before = requests.mark()
                try {
                    return ask().also { say("$name: ok") }
                } catch (failure: SourceFailure) {
                    val site = requests.refused.value.firstOrNull { it !in access.origins }
                    if (requests.problemSince(before) != SourceProblem.OriginNotApproved || site == null) {
                        say("$name: failed, ${failure.problem} ${failure.detail}")
                        throw failure
                    }
                    say("$name: needs $site")
                    access.approve(site)
                }
            }
        }
        withTimeout(5.minutes) {
            val source = step("load") { sources.start(SourceStart(code, id, emptyMap(), access)) }
            try {
                val title = step("browse") { source.titles(SourceQuery.Popular, 1) }.titles.first()
                title.cover?.let { cover ->
                    val image = step("cover") { withContext(Dispatchers.IO) { source.cover(cover).bytes.use { it.readBytes() } } }
                    assertNotNull(BitmapFactory.decodeByteArray(image, 0, image.size))
                }
                val chapters = step("chapters") { source.chapters(title) }.chapters
                assertTrue(chapters.isNotEmpty())
                assertEquals(chapters.size, chapters.map { it.key }.toSet().size, "Two chapters share a key.")
                val listed = step("pages") { source.pages(chapters.first()) }
                assertEquals(assertNotNull(argument("websitePages")).toInt(), listed.size)
                for ((index, page) in listed.withIndex()) {
                    val image = step("read $index") { withContext(Dispatchers.IO) { source.image(page).bytes.use { it.readBytes() } } }
                    assertNotNull(BitmapFactory.decodeByteArray(image, 0, image.size), "Page $index is no image.")
                    File(pages, "$index").writeBytes(image)
                    say("page $index: ${MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }.take(16)}")
                }
            } finally {
                source.end()
                file.delete()
            }
        }
    }
}
