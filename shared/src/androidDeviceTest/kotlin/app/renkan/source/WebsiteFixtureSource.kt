package app.renkan.source

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.webkit.WebView
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import uy.kohesive.injekt.Injekt

/** Reads a website as published extensions do: from markup, with addresses looked up per page and images put back in order. */
class WebsiteFixtureSource : HttpSource() {
    override val id = ID
    override val name = "Website fixture"
    override val lang = "en"
    override val supportsLatest = false
    override val baseUrl = "https://comics.example"

    override val client: OkHttpClient = network.client.newBuilder().addInterceptor { chain ->
        val answer = chain.proceed(chain.request())
        when (chain.request().url.fragment) {
            "mirrored" -> answer.newBuilder().body(answer.body.use { mirrored(it.bytes()) }.toResponseBody("image/png".toMediaType())).build()
            "endless" -> { val kept = ArrayList<ByteArray>(); while (true) kept += ByteArray(8_000_000) { 1 }; answer }
            else -> answer
        }
    }.build()

    private fun mirrored(bytes: ByteArray): ByteArray {
        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        val whole = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        val strip = image.width / STRIPS
        for (index in 0 until STRIPS) {
            val to = STRIPS - 1 - index
            Canvas(whole).drawBitmap(image, Rect(index * strip, 0, (index + 1) * strip, image.height), Rect(to * strip, 0, (to + 1) * strip, image.height), null)
        }
        return ByteArrayOutputStream().also { whole.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun get(url: String, vararg headers: Pair<String, String>) =
        client.newCall(Request.Builder().url(url).apply { for ((name, value) in headers) header(name, value) }.build()).execute()

    override suspend fun getPopularManga(page: Int) = said("popular")
    override suspend fun getLatestUpdates(page: Int) = said("latest")

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val (what, url) = query.split(": ", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        return said(
            when (what) {
                "heading" -> get(url).use { Jsoup.parse(it.body.string(), url).selectFirst("h1")!!.text() }
                "asset" -> javaClass.getResourceAsStream("/assets/PublicSuffixDatabase.list")!!.use { it.read() }.let { "found" }
                "cookies" -> get(url, "Cookie" to "mine=1").use { answer -> "${answer.headers("Set-Cookie")} ${client.cookieJar.loadForRequest(url.toHttpUrl())}" }
                "web view" -> withContext(Dispatchers.Main) { WebView(Injekt.getInstance<Application>(Application::class.java)).toString() }
                else -> error(what)
            },
        )
    }

    private fun said(text: String) = MangasPage(listOf(SManga.create().apply { url = "/said"; title = text }), hasNextPage = false)

    override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean) = SMangaUpdate(manga, emptyList())

    /** The chapter's address is that of the site. Each page's image is named only on a page of its own. */
    override suspend fun getPageList(chapter: SChapter) = List(PAGES) { Page(it, "${chapter.url}/page/$it") }
    override suspend fun getImageUrl(page: Page): String = get(page.url).use { Jsoup.parse(it.body.string(), page.url).selectFirst("img")!!.absUrl("src") }
    override fun getMangaUrl(manga: SManga) = baseUrl
    override fun getChapterUrl(chapter: SChapter) = baseUrl

    companion object {
        const val ID = 4_243L
        const val PAGES = 14
        const val STRIPS = 4
    }
}
