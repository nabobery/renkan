package app.renkan.fixture.offline

import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Request

class OfflineSource : HttpSource() {
    override val id = -0x52454E4B414E444DL
    override val name = "Renkan offline fixture"
    override val lang = "en"
    override val supportsLatest = false
    override val baseUrl = "http://127.0.0.1:8080"

    private suspend fun fetch(path: String) =
        client.newCall(Request.Builder().url(baseUrl + path).build()).await().use {
            check(it.isSuccessful)
            it.body.string().trim()
        }

    override suspend fun getPopularManga(page: Int) = getSearchManga(page, "", FilterList())
    override suspend fun getLatestUpdates(page: Int) = getPopularManga(page)

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val manga = SManga.create().apply {
            url = "/title"
            title = fetch(url)
        }
        return MangasPage(listOf(manga).filter { it.title.contains(query, ignoreCase = true) }, false)
    }

    override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean) =
        SMangaUpdate(manga, fetch("/chapters").lines().map { number ->
            SChapter.create().apply {
                url = "/chapters/$number"
                name = "Chapter $number"
                chapter_number = number.toFloat()
            }
        })

    override suspend fun getPageList(chapter: SChapter) = fetch(chapter.url).lines().mapIndexed { index, path ->
        Page(index, path, baseUrl + path)
    }

    override fun getMangaUrl(manga: SManga) = baseUrl + manga.url
    override fun getChapterUrl(chapter: SChapter) = baseUrl + chapter.url
}
