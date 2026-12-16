package app.renkan.source

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** The real web view against servers on this device. Both names lead to the same servers but are different sites. */
class SignInActivityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as SignInTestApplication
    private val pages = app.signInPages

    private class Site(private val answer: (path: String) -> String) {
        val reached = CopyOnWriteArrayList<String>()
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val origin = SiteOrigin.of("http://127.0.0.1:$port", allowLoopback = true)!!
        val named = SiteOrigin.of("http://localhost:$port", allowLoopback = true)!!

        init {
            thread(isDaemon = true) { while (!socket.isClosed) runCatching { socket.accept() }.onSuccess { thread(isDaemon = true) { runCatching { serve(it) } } } }
        }

        private fun serve(connection: Socket) = connection.use {
            val input = it.getInputStream().bufferedReader()
            val lines = input.lineSequence().takeWhile(String::isNotEmpty).toList()
            lines.firstOrNull { line -> line.startsWith("Content-Length: ", ignoreCase = true) }?.substringAfter(": ")?.toInt()?.let { count -> repeat(count) { input.read() } }
            reached += lines.joinToString("\n")
            it.getOutputStream().write(answer(lines.first().split(' ')[1]).encodeToByteArray())
        }

        fun requests(path: String) = reached.filter { it.lineSequence().first().split(' ')[1] == path }
        fun close() = socket.close()
    }

    private fun html(body: String, vararg headers: String) =
        "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.length}\r\nConnection: close\r\n${headers.joinToString("") { "$it\r\n" }}\r\n$body"

    private fun redirect(to: String, status: String = "302 Found") = "HTTP/1.1 $status\r\nLocation: $to\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

    private val account = "recognizable".reversed() + SystemClock.elapsedRealtimeNanos()
    private val other = Site { path ->
        val code = mapOf("/keep" to KEEP, "/look" to LOOK)[path]
        if (code != null) html("<script>$code.then(v => parent.postMessage('yes ' + v, '*'), e => parent.postMessage('no ' + e, '*'))</script>")
        else html("<title>other</title>", "Set-Cookie: other=1; Path=/")
    }
    private val site = Site { path ->
        when (path) {
            "/login" -> html("<title>in</title>", "Set-Cookie: session=secret; Path=/; HttpOnly", "Set-Cookie: deep=1; Path=/account")
            "/away" -> redirect("${other.origin}/redirected")
            "/forward" -> redirect("${other.origin}/forwarded", "307 Temporary Redirect")
            "/account" -> html("<title>account</title>$account", "Cache-Control: max-age=99999")
            "/worker.js" -> "HTTP/1.1 200 OK\r\nContent-Type: text/javascript\r\nContent-Length: 14\r\nConnection: close\r\n\r\nself.kept = 1;"
            else -> html("<title>start</title>")
        }
    }

    @AfterTest
    fun stop() {
        app.websiteData = InstalledWebsiteData
        site.close()
        other.close()
    }

    private fun signingIn(site: SiteOrigin, second: SiteOrigin? = null, body: suspend CoroutineScope.(SignInActivity, Deferred<SiteCookies?>) -> Unit): Unit = runBlocking {
        withTimeout(60.seconds) {
            val (page, asked) = opening { async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { pages.ask(SourceInstanceId("s"), listOfNotNull(site, second)) } }
            try {
                page.awaitTitle("start")
                body(page, asked)
            } finally {
                asked.cancelAndJoin()
                page.awaitEnd()
            }
        }
    }

    private suspend fun <T> opening(open: () -> T): Pair<SignInActivity, T> {
        val monitor = Instrumentation.ActivityMonitor(SignInActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        try {
            val opened = open()
            return assertNotNull(withContext(Dispatchers.IO) { monitor.waitForActivityWithTimeout(OPENS_WITHIN) }) as SignInActivity to opened
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private suspend fun <T> onPage(block: () -> T): T = withContext(Dispatchers.Main) { block() }

    /** Nothing outside the web view is told when a page's own script is done, so this looks until [done]. */
    private suspend fun await(what: String, done: suspend () -> Boolean) {
        val met = runCatching { withTimeout(15.seconds) { while (!done()) delay(50) } }
        assertTrue(met.isSuccess, "Never: $what")
    }

    private suspend fun SignInActivity.awaitTitle(title: String) = await("title $title") { onPage { web?.title } == title }
    private suspend fun Activity.awaitEnd() = await("the page ends") { isDestroyed }

    private suspend fun SignInActivity.script(code: String): String = onPage { web!! }.script(code)
    private suspend fun SignInActivity.outcome(code: String): String = onPage { web!! }.outcome(code)

    private suspend fun WebView.script(code: String): String {
        val result = CompletableDeferred<String>()
        onPage { evaluateJavascript(code) { result.complete(it) } }
        return result.await()
    }

    /** A finger on the middle of the page, since a page may open no window by itself. */
    private suspend fun SignInActivity.tap() {
        val (x, y) = onPage { IntArray(2).also { web!!.getLocationOnScreen(it) }.let { (left, top) -> left + web!!.width / 2f to top + web!!.height / 2f } }
        val at = SystemClock.uptimeMillis()
        withContext(Dispatchers.IO) {
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                instrumentation.sendPointerSync(MotionEvent.obtain(at, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN })
            }
        }
    }

    /** What the promise [code] becomes, as text. */
    private suspend fun WebView.outcome(code: String): String {
        script("window.outcome = null; ($code).then(v => window.outcome = 'yes ' + v, e => window.outcome = 'no')")
        await("an outcome of $code") { script("window.outcome") != "null" }
        return script("window.outcome").trim('"')
    }

    /** Runs [code] in the page of a site, and in a frame there of another that was never allowed. */
    private suspend fun WebView.everywhere(code: String): List<String> {
        val path = if (code == KEEP) "/keep" else "/look"
        val framed = "new Promise(done => { addEventListener('message', e => done(e.data), {once: true}); const f = document.createElement('iframe'); f.src = '${other.named}$path'; document.body.append(f) })"
        return listOf(outcome(code), outcome(framed).removePrefix("yes "))
    }

    /** A page outside the sign-in window, which removes nothing before or after. */
    private suspend fun <T> plainly(body: suspend (WebView) -> T): T {
        val view = onPage {
            WebView(instrumentation.targetContext).apply {
                @SuppressLint("SetJavaScriptEnabled")
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = WebViewClient()
                loadUrl("${site.origin}/")
            }
        }
        try {
            await("a page outside the window") { onPage { view.title } == "start" }
            return body(view)
        } finally {
            onPage { view.destroy() }
        }
    }

    private suspend fun assertNothingIsKept(after: String) {
        assertEquals(listOf("yes ", "yes "), plainly { it.everywhere(LOOK) }, after)
        assertFalse(onPage { CookieManager.getInstance().hasCookies() }, after)
        assertFalse(mark.exists(), after)
    }

    @Test
    fun nothingThatAPageOrAFrameInItKeptIsLeftHoweverItEnds() {
        val ways = mapOf<String, suspend (SignInActivity, Deferred<SiteCookies?>) -> Unit>(
            "done" to { page, _ -> onPage { page.done.performClick() } },
            "back" to { _, _ -> withContext(Dispatchers.IO) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) } },
            "nobody waits" to { _, asked -> asked.cancelAndJoin() },
            "its process ends" to { page, _ -> onPage { page.web!!.loadUrl("chrome://crash") } },
            "made anew" to { page, _ ->
                onPage { page.recreate() }
                page.awaitEnd()
                await("a new page") { onPage { pages.page.let { it != null && it !== page } } }
                val again = onPage { pages.page!! }
                again.awaitTitle("start")
                assertEquals(KEPT, again.web!!.everywhere(LOOK))
                onPage { again.finish() }
            },
        )
        for ((name, leave) in ways) {
            signingIn(site.origin) { page, asked ->
                page.web!!.everywhere(KEEP)
                assertEquals(KEPT, page.web!!.everywhere(LOOK), name)
                leave(page, asked)
                page.awaitEnd()
                runCatching { asked.await() }
                await("$name is cleared") { !mark.exists() }
            }
            runBlocking { assertNothingIsKept(name) }
        }
    }

    @Test
    fun doneReturnsTheCookiesOfTheSitesAndLeavesNoneBehind() = signingIn(site.origin) { page, asked ->
        assertEquals(site.origin.address, onPage { page.shownSite.text.toString() })
        page.script("location.href = '/login'")
        page.awaitTitle("in")
        assertEquals("\"\"", page.script("document.cookie"))
        onPage { page.done.performClick() }
        val cookies = assertNotNull(asked.await())
        assertEquals("session=secret", cookies.header(site.origin))
        page.awaitEnd()
        assertFalse(CookieManager.getInstance().hasCookies())
    }

    @Test
    fun siteAndWhatItMayDoWithAFormAreShownFromTheStartAndStay() = signingIn(site.origin) { page, _ ->
        suspend fun assertTold() = onPage {
            assertEquals(site.origin.address, page.shownSite.text.toString())
            assertTrue(page.shownSite.isShown && page.caution.isShown)
            assertTrue("another site before Renkan can stop it" in page.caution.text)
            assertTrue(page.caution.height > 0 && page.caution.bottom <= page.web!!.top)
        }
        assertTold()
        page.script("location.href = '${other.origin}/script'")
        await("a refusal") { onPage { page.notice.isShown } }
        assertTold()
    }

    @Test
    fun backIsNoSignIn() = signingIn(site.origin) { page, asked ->
        page.script("location.href = '/login'")
        page.awaitTitle("in")
        withContext(Dispatchers.IO) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) }
        assertNull(asked.await())
        page.awaitEnd()
        assertFalse(CookieManager.getInstance().hasCookies())
    }

    @Test
    fun pageNobodyWaitsForIsTakenAway() = signingIn(site.origin) { page, asked ->
        asked.cancelAndJoin()
        page.awaitEnd()
    }

    @Test
    fun noWayLeadsToASiteThatIsNotAllowed() {
        val ways = mapOf(
            "link" to "const a = document.createElement('a'); a.href = '${other.origin}/link'; document.body.append(a); a.click()",
            "script" to "location.href = '${other.origin}/script'",
            "redirect" to "location.href = '/away'",
            "new window" to "document.body.innerHTML = '<a target=_blank href=${other.origin}/window style=\"position:fixed;inset:0\">x</a>'",
            "form" to "document.body.innerHTML = '<form method=post action=${other.origin}/form></form>'; document.forms[0].submit()",
            "form that is redirected" to "document.body.innerHTML = '<form method=post action=/away></form>'; document.forms[0].submit()",
            "other scheme" to "location.href = 'intent://scan/#Intent;scheme=zxing;end'",
        )
        for ((name, way) in ways) signingIn(site.origin) { page, asked ->
            page.script(way)
            if (name == "new window") page.tap()
            await("$name is refused") { onPage { page.notice.text.isNotEmpty() && page.notice.isShown } }
            assertEquals(site.origin.address, onPage { page.shownSite.text.toString() }, name)
            assertFalse(asked.isCompleted)
        }
        assertEquals(emptyList(), other.reached.toList())
    }

    @Test
    fun siteThatAFormIsPassedOnToIsLeftAtOnceAndKeepsNothing() = signingIn(site.origin) { page, asked ->
        page.script("document.body.innerHTML = '<form method=post action=/forward><input name=word value=secret></form>'; document.forms[0].submit()")
        await("it is refused") { onPage { page.notice.text.isNotEmpty() && page.notice.isShown } }
        page.awaitTitle("start")
        assertEquals(site.origin.address, onPage { page.shownSite.text.toString() })
        assertEquals(1, other.requests("/forwarded").size)
        await("the allowed page is back") { onPage { page.web!!.isShown } }
        onPage { page.done.performClick() }
        assertNull(assertNotNull(asked.await()).header(other.origin))
        assertFalse(CookieManager.getInstance().hasCookies())
    }

    @Test
    fun anotherAllowedSiteCanBeOpenedAndIsNamed() = signingIn(site.origin, site.named) { page, asked ->
        page.script("location.href = '${site.named}/login'")
        page.awaitTitle("in")
        assertEquals(site.named.address, onPage { page.shownSite.text.toString() })
        onPage { page.done.performClick() }
        val cookies = assertNotNull(asked.await())
        assertEquals("session=secret", cookies.header(site.named))
        assertNull(cookies.header(site.origin))
    }

    @Test
    fun imageOfAnotherSiteLoadsWithoutItsCookies() = signingIn(site.named) { page, _ ->
        page.outcome("new Promise(done => { const i = new Image(); i.onload = i.onerror = () => done(1); i.src = '${other.origin}/image'; document.body.append(i) })")
        assertEquals(1, other.requests("/image").size)
        assertNull(CookieManager.getInstance().getCookie("${other.origin}/"))
    }

    @Test
    fun nothingOneSignInKeptIsThereForTheNext() {
        val database = "new Promise(done => { let made = false; const o = indexedDB.open('kept'); o.onupgradeneeded = () => made = true; o.onsuccess = () => { o.result.close(); done(made) } })"
        repeat(2) { round ->
            signingIn(site.origin) { page, _ ->
                assertEquals("null", page.script("localStorage.getItem('kept')"), "round $round")
                assertEquals("\"\"", page.script("document.cookie"), "round $round")
                assertEquals("yes true", page.outcome(database), "round $round")
                page.script("localStorage.setItem('kept', 'one'); document.cookie = 'kept=one; max-age=99999'")
                assertEquals("\"one\"", page.script("localStorage.getItem('kept')"))
            }
        }
    }

    @Test
    fun pageThatMayBeCachedIsNeitherKeptNorShownToTheNextSignIn() {
        repeat(2) {
            signingIn(site.origin) { page, _ ->
                page.script("location.href = '/account'")
                page.awaitTitle("account")
            }
        }
        assertEquals(2, site.requests("/account").size)
        runBlocking { await("no file holds the page") { filesWith(account).isEmpty() } }
    }

    @Test
    fun noFileOfTheAppHoldsACookieAfterwards() {
        val value = "recognizable".reversed() + SystemClock.elapsedRealtimeNanos()
        signingIn(site.origin) { page, asked ->
            page.script("document.cookie = 'kept=$value; max-age=99999'; localStorage.setItem('kept', '$value')")
            CookieManager.getInstance().flush()
            assertTrue(filesWith(value).isNotEmpty())
            onPage { page.done.performClick() }
            assertEquals("kept=$value", assertNotNull(asked.await()).header(site.origin))
        }
        assertEquals(emptyList(), filesWith(value))
    }

    @Test
    fun noFileOfTheAppHoldsWhatAPageKeptForItsSessionAfterwards() {
        val value = "recognizable".reversed() + SystemClock.elapsedRealtimeNanos()
        signingIn(site.origin) { page, _ ->
            page.script("sessionStorage.setItem('kept', '$value')")
            await("it is written") { filesWith(value).isNotEmpty() }
        }
        runBlocking { await("no file holds it") { filesWith(value).isEmpty() } }
    }

    private fun filesWith(text: String) = listOf(Charsets.ISO_8859_1, Charsets.UTF_16LE).flatMap { charset ->
        val sought = text.toByteArray(charset).toString(Charsets.ISO_8859_1)
        instrumentation.targetContext.dataDir.walk().filter { it.isFile && sought in runCatching { it.readText(Charsets.ISO_8859_1) }.getOrDefault("") }.map { it.path }.toList()
    }

    @Test
    fun pageCannotKeepAWorkerThatOutlivesIt() = signingIn(site.origin) { page, _ ->
        assertEquals("no", page.outcome("navigator.serviceWorker.register('/worker.js')"))
        assertEquals("yes 0", page.outcome("navigator.serviceWorker.getRegistrations().then(all => all.length)"))
    }

    @Test
    fun pageGetsNothingOfTheAppAndNoFiles() = signingIn(site.origin) { page, _ ->
        onPage {
            val settings = page.web!!.settings
            assertTrue(settings.javaScriptEnabled)
            assertFalse(settings.allowFileAccess || settings.allowContentAccess)
            @Suppress("DEPRECATION")
            assertFalse(settings.allowFileAccessFromFileURLs || settings.allowUniversalAccessFromFileURLs)
            assertFalse(CookieManager.getInstance().acceptThirdPartyCookies(page.web!!))
        }
        assertEquals("no", page.outcome("navigator.mediaDevices.getUserMedia({audio: true})"))
        assertEquals("no", page.outcome("new Promise((yes, no) => navigator.geolocation.getCurrentPosition(yes, no))"))
    }

    @Test
    fun turningTheDeviceKeepsThePage() = signingIn(site.origin) { page, asked ->
        page.script("window.typed = 'half a name'")
        onPage { page.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        await("landscape") { onPage { page.resources.configuration.orientation } == Configuration.ORIENTATION_LANDSCAPE }
        assertEquals("\"half a name\"", page.script("window.typed"))
        assertSame(page, onPage { pages.page })
        assertFalse(asked.isCompleted)
        onPage { page.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        await("portrait") { onPage { page.resources.configuration.orientation } == Configuration.ORIENTATION_PORTRAIT }
    }

    @Test
    fun pageMadeAnewStillAnswersItsRequest() = signingIn(site.origin) { page, asked ->
        page.script("location.href = '/login'")
        page.awaitTitle("in")
        onPage { page.recreate() }
        page.awaitEnd()
        await("a new page") { onPage { pages.page.let { it != null && it !== page } } }
        val again = onPage { pages.page!! }
        assertNotSame(page, again)
        again.awaitTitle("start")
        assertFalse(asked.isCompleted)
        onPage { again.done.performClick() }
        assertEquals("session=secret", assertNotNull(asked.await()).header(site.origin))
        again.awaitEnd()
    }

    @Test
    fun pageWhoseRequestIsGoneClosesAndAsksNothing() = runBlocking {
        val intent = Intent(instrumentation.targetContext, SignInActivity::class.java).putExtra(SignInActivity.REQUEST, "gone").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        opening { instrumentation.targetContext.startActivity(intent) }.first.awaitEnd()
        assertEquals(emptyList(), site.reached.toList())
    }

    @Test
    fun requestLostWhileItsPageIsMadeAnewLeavesNothing() = signingIn(site.origin) { page, asked ->
        page.script("location.href = '/login'")
        page.awaitTitle("in")
        val marked = mark.exists()
        // As between the end of one page and the start of the next, when there is none to take away.
        onPage { pages.page = null }
        asked.cancelAndJoin()
        onPage { page.recreate() }
        page.awaitEnd()
        await("nothing is left") { onPage { !CookieManager.getInstance().hasCookies() } && !mark.exists() }
        assertTrue(marked)
    }

    @Test
    fun nextStartOfTheAppRemovesWhatALostSignInKept() = runBlocking {
        val value = "recognizable".reversed() + SystemClock.elapsedRealtimeNanos()
        CookieManager.getInstance().setCookie("${site.origin}/", "kept=$value; max-age=99999")
        CookieManager.getInstance().flush()
        assertTrue(filesWith(value).isNotEmpty())
        plainly {
            it.everywhere(KEEP)
            assertEquals(KEPT, it.everywhere(LOOK))
        }
        mark.writeText("lost")
        onPage { pages.clearLeftOver() }
        await("it is cleared") { !mark.exists() }
        assertNothingIsKept("the next start")
        assertEquals(emptyList(), filesWith(value))
    }

    @Test
    fun pageOfALostRequestLeavesTheOneThatIsOpenAlone() = signingIn(site.origin) { page, asked ->
        page.script("location.href = '/login'")
        page.awaitTitle("in")
        opening { page.startActivity(Intent(page, SignInActivity::class.java).putExtra(SignInActivity.REQUEST, "gone")) }.first.awaitEnd()
        onPage { page.done.performClick() }
        assertEquals("session=secret", assertNotNull(asked.await()).header(site.origin))
    }

    @Test
    fun clearingForAnEarlierSignInDoesNotForgetANewerOne() = runBlocking {
        CookieManager.getInstance().setCookie("${site.origin}/", "kept=one; max-age=99999")
        onPage {
            mark.writeText("earlier")
            pages.clearLeftOver()
            mark.writeText("newer")
        }
        await("the earlier is cleared") { onPage { !CookieManager.getInstance().hasCookies() } }
        assertEquals("newer", mark.readText())
        assertTrue(mark.delete())
    }

    /** Deletes what there is and says so when [finish] is called, as slow as a web view may be. */
    private class HeldDeletion : WebsiteData {
        val held = CopyOnWriteArrayList<() -> Unit>()

        @Volatile var started = 0
            private set

        override fun delete(then: (Deletion) -> Unit) {
            started++
            InstalledWebsiteData.delete { deletion -> held += { then(deletion) } }
        }

        fun finish() = held.removeAt(0)()
    }

    private suspend fun CoroutineScope.asking(source: String): Pair<SignInActivity, Deferred<SiteCookies?>> =
        opening { async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { pages.ask(SourceInstanceId(source), listOf(site.origin)) } }

    @Test
    fun noPageOpensWhileThatOfAnEarlierRequestIsStillBeingCleared() = runBlocking {
        val held = HeldDeletion()
        val (first, gone) = asking("first")
        first.awaitTitle("start")
        first.script("document.cookie = 'kept=one; max-age=99999'")
        app.websiteData = held
        gone.cancelAndJoin()
        first.awaitEnd()
        val (second, asked) = asking("second")
        await("the first is cleared") { held.held.size == 1 }
        await("the second asks for its own") { onPage { pages.page } === second }
        assertEquals(1, held.started)
        assertNull(onPage { second.web })
        assertTrue(mark.exists())

        onPage { held.finish() }
        await("what there is for the second is cleared") { held.held.size == 1 }
        assertNull(onPage { second.web })
        onPage { held.finish() }
        second.awaitTitle("start")
        second.script("document.cookie = 'kept=two; max-age=99999'")
        assertEquals(2, held.started)
        app.websiteData = InstalledWebsiteData
        onPage { second.done.performClick() }
        assertEquals("kept=two", assertNotNull(asked.await()).header(site.origin))
        second.awaitEnd()
    }

    @Test
    fun pageThatNeverOpenedEndsWithoutWaitingForTheWebView() = runBlocking {
        val held = HeldDeletion()
        app.websiteData = held
        val (page, asked) = asking("first")
        await("it waits") { held.held.size == 1 }
        onPage { page.finish() }
        assertNull(withTimeout(15.seconds) { asked.await() })
        page.awaitEnd()
        onPage { held.finish() }
        assertEquals(0, held.held.size)
    }

    @Test
    fun webViewThatCannotDeleteEverythingShowsNoPageAndKeepsWhatIsLeftToDo() = stayingClosed(Deletion.Unsupported, "Update Android System WebView")

    @Test
    fun failedDeletionShowsNoPageAndKeepsWhatIsLeftToDo() = stayingClosed(Deletion.Incomplete, "couldn't remove")

    private fun stayingClosed(deletion: Deletion, told: String): Unit = runBlocking {
        mark.writeText("lost")
        app.websiteData = WebsiteData { it(deletion) }
        onPage { pages.clearLeftOver() }
        assertEquals("lost", mark.readText())

        val (page, asked) = asking("first")
        await("it says why") { onPage { page.notice.isShown } }
        assertTrue(told in onPage { page.notice.text })
        assertNull(onPage { page.web })
        assertFalse(onPage { page.done.isEnabled })
        onPage { page.finish() }
        assertNull(asked.await())
        page.awaitEnd()
        assertEquals("lost", mark.readText())
        assertEquals(emptyList(), site.reached.toList())

        app.websiteData = InstalledWebsiteData
        onPage { pages.clearLeftOver() }
        await("it is cleared") { !mark.exists() }
    }

    @Test
    fun signInIsKeptWhenWhatItsPageLeftCannotBeRemoved() = signingIn(site.origin) { page, asked ->
        page.script("location.href = '/login'")
        page.awaitTitle("in")
        app.websiteData = WebsiteData { it(Deletion.Incomplete) }
        onPage { page.done.performClick() }
        assertEquals("session=secret", assertNotNull(asked.await()).header(site.origin))
        assertTrue(mark.exists())
        app.websiteData = InstalledWebsiteData
        onPage { pages.clearLeftOver() }
        await("it is cleared") { !mark.exists() }
    }

    @Test
    fun siteThatCannotBeAllowedFromHereIsNotPromised() = signingIn(site.origin) { page, _ ->
        page.script("location.href = 'https://login.example/in'")
        await("a refusal") { onPage { page.notice.isShown } }
        val told = onPage { page.notice.text.toString() }
        assertTrue("https://login.example" in told, told)
        assertTrue("only when the source itself asks for it" in told, told)
    }

    @Test
    fun otherSiteIsChosenFromItsMenu() = signingIn(site.origin, site.named) { page, _ ->
        fun press(text: String): Boolean {
            val found = instrumentation.uiAutomation.windows.mapNotNull { it.root }.flatMap { it.findAccessibilityNodeInfosByText(text) }
            val target = found.mapNotNull { node -> generateSequence(node) { it.parent }.firstOrNull { it.isClickable } }.firstOrNull() ?: return false
            return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        await("the menu") { withContext(Dispatchers.IO) { press("Other site") } }
        await("the site") { withContext(Dispatchers.IO) { press(site.named.address) } }
        await("its page") { onPage { page.shownSite.text.toString() } == site.named.address }
    }

    private val mark get() = File(instrumentation.targetContext.noBackupFilesDir, "sign-in-page")

    private companion object {
        const val OPENS_WITHIN = 20_000L

        /** Uses every kind of storage a page has. A bucket has storage of its own. */
        const val KEEP = """(async () => {
            localStorage.setItem('kept', 'x');
            document.cookie = 'kept=x; max-age=99999';
            await new Promise((done, failed) => { const o = indexedDB.open('kept'); o.onerror = failed; o.onsuccess = () => { o.result.close(); done() } });
            await (await caches.open('kept')).put('/kept', new Response('x'));
            const bucket = await navigator.storageBuckets.open('kept');
            await (await bucket.caches.open('kept')).put('/kept', new Response('x'));
            await (await navigator.storage.getDirectory()).getFileHandle('kept', {create: true});
        })()"""
        const val LOOK = """(async () => {
            const kept = [];
            if (localStorage.length) kept.push('local');
            if (document.cookie) kept.push('cookie');
            if ((await indexedDB.databases()).length) kept.push('database');
            if ((await caches.keys()).length) kept.push('cache');
            if ((await navigator.storageBuckets.keys()).length) kept.push('bucket');
            for await (const name of (await navigator.storage.getDirectory()).keys()) kept.push('file');
            return kept.join(' ');
        })()"""

        /** What [LOOK] finds after [KEEP] in a page and in a frame of another site, whose cookies are refused. */
        val KEPT = listOf("yes local cookie database cache bucket file", "yes local database cache bucket file")
    }
}
