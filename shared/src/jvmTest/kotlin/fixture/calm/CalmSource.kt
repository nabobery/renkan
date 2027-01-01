package fixture.calm

import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import java.util.Properties
import okhttp3.Request

/**
 * A well-behaved extension that tests build into a signed JAR at run time. It reads where to ask from
 * `calm.properties` beside its classes, creates the one source listed there and lists what its server
 * answers. It touches nothing else.
 */
class CalmFactory : SourceFactory {
    override fun createSources(): List<Source> {
        val settings = Properties().apply { CalmFactory::class.java.getResourceAsStream("/calm.properties")!!.use(::load) }
        return listOf(CalmSource(settings.getProperty("id").toLong(), settings.getProperty("base")))
    }
}

class CalmSource(override val id: Long, override val baseUrl: String) : HttpSource() {
    override val name = "Calm"
    override val lang = "en"
    override val supportsLatest = false

    override suspend fun getPopularManga(page: Int): MangasPage {
        val answer = client.newCall(Request.Builder().url("$baseUrl/popular?page=$page").headers(headers).build()).await()
        val title = answer.use { it.body.string() }
        return MangasPage(listOf(SManga.create().apply { url = "/calm/1"; this.title = title }), hasNextPage = false)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = throw UnsupportedOperationException()
    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage = throw UnsupportedOperationException()
    override suspend fun getMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean): SMangaUpdate = throw UnsupportedOperationException()
    override suspend fun getPageList(chapter: SChapter): List<Page> = throw UnsupportedOperationException()
    override fun getMangaUrl(manga: SManga): String = baseUrl + manga.url
    override fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url
}
