package app.renkan.source

import android.app.Application
import android.os.Process
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import java.net.Socket
import uy.kohesive.injekt.Injekt

/** Loaded from the test's own package into the isolated process, as an extension would be. Does what its search text says. */
class FixtureSource : HttpSource() {
    override val id = ID
    override val name = "Fixture"
    override val lang = "en"
    override val supportsLatest = false
    private val settings = Injekt.getInstance<Application>(Application::class.java).getSharedPreferences("source_$ID", 0)
    /** The server a test gives it, or the one Renkan sets for a source signed in to a server. */
    override val baseUrl: String get() = settings.getString("server", null) ?: settings.getString("Address", "")!!

    override suspend fun getPopularManga(page: Int) = said("popular $page")
    override suspend fun getLatestUpdates(page: Int) = said("latest")

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage = when (query) {
        "pid" -> said(Process.myPid().toString())
        "uid" -> said(Process.myUid().toString())
        "kept" -> said(kept.toString()).also { kept++ }
        "connect" -> said(runCatching { Socket("127.0.0.1", port()).close() }.exceptionOrNull()?.javaClass?.name ?: "connected")
        "die" -> { Process.killProcess(Process.myPid()); error("unreachable") }
        "reach, then spin" -> { client.newCall(okhttp3.Request.Builder().url("$baseUrl/spinning").build()).execute().close(); while (true) Thread.yield(); error("unreachable") }
        "spin" -> { while (true) Thread.yield(); error("unreachable") }
        "hoard" -> said("${List(HOARDED) { client.newCall(okhttp3.Request.Builder().url("$baseUrl/large").build()).execute() }.also { unread = it }.size}")
        "filters" -> said(filters.joinToString { filter -> (filter as? Filter.Group<*>)?.state?.joinToString { "${(it as Filter<*>).name}=${it.state}" } ?: "${filter.name}=${filter.state}" })
        "throw" -> throw IllegalStateException("as asked")
        else -> said(client.newCall(okhttp3.Request.Builder().url(baseUrl + query).build()).execute().use { it.body.string() })
    }

    override fun getFilterList() = FilterList(Choice(), Nested())
    private class Choice : Filter.Select<String>("In", arrayOf("All", "Seen"))
    private class Ended : Filter.TriState("Ended")
    private class Nested : Filter.Group<Ended>("Status", listOf(Ended()))

    private fun port() = baseUrl.substringAfterLast(':').toInt()
    private fun said(text: String) = MangasPage(listOf(SManga.create().apply { url = "/said"; title = text }), hasNextPage = false)

    override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean) =
        SMangaUpdate(manga, listOf("2", "1").map { SChapter.create().apply { url = "/$it"; name = it } })

    override suspend fun getPageList(chapter: SChapter) = listOf(Page(0, "${chapter.chapter_number}/${chapter.scanlator}", baseUrl + chapter.url))
    override fun getMangaUrl(manga: SManga) = baseUrl
    override fun getChapterUrl(chapter: SChapter) = baseUrl

    companion object {
        const val ID = 4_242L

        /** Survives only as long as the process. */
        private var kept = 0

        /** As many requests as Renkan makes for a source at a time, with answers larger than a line holds. */
        const val HOARDED = 16
        private var unread = emptyList<okhttp3.Response>()
    }
}
