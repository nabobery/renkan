package app.renkan.source

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.activation.PackageCode
import app.renkan.catalog.SourceId
import app.renkan.library.storage.SiteOrigin
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** The real isolated process with a source that reads a website. The website and its image site are two names of this device. */
class WebsiteSourceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val reached = CopyOnWriteArrayList<String>()
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val site = SiteOrigin.of("http://127.0.0.1:${socket.localPort}", allowLoopback = true)!!
    private val images = SiteOrigin.of("http://localhost:${socket.localPort}", allowLoopback = true)!!
    private val columns = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE)
    private val shuffled = ByteArrayOutputStream().also { out ->
        Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888).apply { for (x in 0 until 80) for (y in 0 until 60) setPixel(x, y, columns[x / 20]) }.compress(Bitmap.CompressFormat.PNG, 100, out)
    }.toByteArray()

    init {
        thread(isDaemon = true) { while (!socket.isClosed) runCatching { socket.accept() }.onSuccess { thread(isDaemon = true) { runCatching { serve(it) } } } }
    }

    private fun serve(connection: Socket) = connection.use {
        val lines = it.getInputStream().bufferedReader().lineSequence().takeWhile(String::isNotEmpty).toList()
        reached += lines.joinToString("\n")
        val path = lines.first().split(' ')[1]
        val number = path.substringAfterLast('/')
        val (status, body) = when {
            path.startsWith("/page/") -> "200 OK" to "<p><img src='${images.address}/image/$number${if (number == "13") "#endless" else "#mirrored"}'>".encodeToByteArray()
            path.startsWith("/image/") -> "200 OK" to shuffled
            path == "/private" -> "401 Unauthorized" to ByteArray(0)
            path == "/forbidden" -> "403 Forbidden" to ByteArray(0)
            else -> "200 OK" to "<title>t</title><h1>Seed &amp; stone</h1>".encodeToByteArray()
        }
        it.getOutputStream().run {
            write("HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nSet-Cookie: tracking=1; Path=/\r\nConnection: close\r\n\r\n".encodeToByteArray())
            write(body)
        }
    }

    @AfterTest
    fun stop() = socket.close()

    private val requests = SiteRequests()

    private fun <T> running(vararg cookies: Pair<SiteOrigin, String>, sites: Set<SiteOrigin> = setOf(site), block: suspend (RunningSource, SourceAccess.Sites) -> T): T = runBlocking {
        withTimeout(90.seconds) {
            val access = SourceAccess.Sites(sites, SiteSession(SiteCookies.signedIn(cookies.toMap())), requests)
            val code = PackageCode(File(context.packageCodePath).toPath(), listOf(WebsiteFixtureSource::class.java.name))
            val source = IsolatedSources(context, allowLoopbackHttp = true).start(SourceStart(code, SourceId(WebsiteFixtureSource.ID), emptyMap(), access))
            try { block(source, access) } finally { source.end() }
        }
    }

    private suspend fun RunningSource.say(text: String) = titles(SourceQuery.Search(text), 1).titles.single().title
    private suspend fun RunningSource.read(page: SourcePage) = withContext(Dispatchers.IO) { image(page).bytes.use { it.readBytes() } }
    private val chapter get() = ListedChapter(site.address, "One", 1f, emptyList())
    private fun paths() = reached.map { it.lineSequence().first().split(' ')[1] }

    @Test
    fun markupIsReadWithTheLibraryExtensionsShareAndTheirOwnFiles() = running { source, _ ->
        assertEquals("Seed & stone", source.say("heading: ${site.address}/"))
        assertEquals("found", source.say("asset"))
    }

    @Test
    fun siteThatWasNotAllowedIsNamedAndNotReachedUntilItIs() = running { source, access ->
        val page = source.pages(chapter).first()
        assertFailsWith<SourceFailure> { source.read(page) }
        assertEquals(listOf(images), requests.refused.value)
        assertEquals(listOf("/page/0"), paths())
        access.approve(images)
        assertTrue(source.read(page).isNotEmpty())
        assertEquals("/image/0", paths().last())
        assertFalse(source.ended)
    }

    @Test
    fun extensionNeitherSendsNorSeesACookie() = running(site to "session=a recognizable secret") { source, _ ->
        assertEquals("[] []", source.say("cookies: ${site.address}/"))
        assertEquals("[] []", source.say("cookies: ${site.address}/"))
        for (request in reached) assertEquals(listOf("Cookie: session=a recognizable secret"), request.lines().filter { it.startsWith("Cookie", ignoreCase = true) })
    }

    @Test
    fun sourceThatNeedsAWebViewOfItsOwnIsUnsupported() = running { source, _ ->
        assertEquals(SourceProblem.Unsupported, assertFailsWith<SourceFailure> { source.say("web view") }.problem)
        assertEquals("found", source.say("asset"))
    }

    @Test
    fun serverRefusalsAreRecordedOnlyForTheirOwnRequests() {
        val port = InstrumentationRegistry.getArguments().getString("renkan.refusalPort")?.toInt() ?: socket.localPort
        val server = requireNotNull(SiteOrigin.of("http://127.0.0.1:$port", allowLoopback = true))
        running(sites = setOf(server)) { source, _ ->
            val before = requests.mark()
            assertFailsWith<SourceFailure> { source.say("heading: ${server.address}/private") }
            assertEquals(SourceProblem.SignInNeeded, requests.problemSince(before))
            assertFalse(requests.acceptsSince(before, SourceProblem.NotPermitted))

            val next = requests.mark()
            assertFailsWith<SourceFailure> { source.say("heading: ${server.address}/forbidden") }
            assertTrue(requests.acceptsSince(next, SourceProblem.NotPermitted))
            assertFalse(requests.acceptsSince(next, SourceProblem.SignInNeeded))
            assertEquals(null, requests.problemSince(next))
        }
    }

    @Test
    fun onlyTheAddressesOfPagesReadAreLookedUp() = running(sites = setOf(site, images)) { source, _ ->
        val pages = source.pages(chapter)
        assertEquals(WebsiteFixtureSource.PAGES, pages.size)
        assertEquals(emptyList(), paths())
        source.read(pages[7])
        assertEquals(listOf("/page/7", "/image/7"), paths())
    }

    @Test
    fun imageTheExtensionPutsInOrderIsTheSameEveryTime() {
        fun read(times: Int) = running(sites = setOf(site, images)) { source, _ -> source.pages(chapter).first().let { page -> List(times) { source.read(page) } } }
        val all = read(5) + read(1)
        for (again in all) assertContentEquals(all.first(), again)
        val image = BitmapFactory.decodeByteArray(all.first(), 0, all.first().size)
        assertEquals(80 to 60, image.width to image.height)
        for (x in 0 until 80) for (y in 0 until 60 step 7) assertEquals(columns.reversed()[x / 20], image.getPixel(x, y))
    }

    @Test
    fun imageThatExhaustsTheExtensionsMemoryEndsOnlyItsSource() {
        running(sites = setOf(site, images)) { source, _ ->
            assertFailsWith<SourceFailure> { source.read(source.pages(chapter)[13]) }
            // Android tells of the end of a process some time after it.
            assertTrue(withTimeoutOrNull(15.seconds) { while (!source.ended) delay(50); true } == true, "It never ended.")
            assertFailsWith<SourceFailure> { source.say("asset") }
        }
        running(sites = setOf(site, images)) { source, _ -> assertTrue(source.read(source.pages(chapter).first()).isNotEmpty()) }
    }
}
