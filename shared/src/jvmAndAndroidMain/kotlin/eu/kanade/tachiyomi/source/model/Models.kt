package eu.kanade.tachiyomi.source.model

import kotlinx.serialization.json.JsonObject

// Names and signatures are those of extension library 1.6, because compiled extensions refer to them.

class MangasPage(val mangas: List<SManga>, val hasNextPage: Boolean)

open class Page(val index: Int, val url: String = "", var imageUrl: String? = null, var uri: PageUri? = null)

/**
 * What a page's [Page.uri] holds. On Android it is `android.net.Uri`, so compiled extensions find the
 * constructor and accessors they were built against. Renkan never reads it.
 */
expect abstract class PageUri {
    abstract override fun toString(): String
}

enum class UpdateStrategy { ALWAYS_UPDATE, ONLY_FETCH_ONCE }

@Suppress("PropertyName")
interface SManga {
    var url: String
    var title: String
    var artist: String?
    var author: String?
    var description: String?
    var genre: String?
    var genres: List<String>
    var status: Int
    var thumbnail_url: String?
    var update_strategy: UpdateStrategy
    var initialized: Boolean
    var memo: JsonObject

    companion object {
        const val UNKNOWN = 0
        const val ONGOING = 1
        const val COMPLETED = 2
        const val LICENSED = 3
        const val PUBLISHING_FINISHED = 4
        const val CANCELLED = 5
        const val ON_HIATUS = 6

        fun create(): SManga = Manga()
    }
}

@Suppress("PropertyName")
interface SChapter {
    var url: String
    var name: String
    var date_upload: Long
    var chapter_number: Float
    var scanlator: String?
    var scanlators: List<String>
    var thumbnail: Thumbnail?
    var memo: JsonObject

    class Thumbnail(val url: String, val aspectRatio: Double)

    companion object {
        fun create(): SChapter = Chapter()
    }
}

class SMangaUpdate(val manga: SManga, val chapters: List<SChapter>)

@Suppress("PropertyName")
private class Manga : SManga {
    override lateinit var url: String
    override lateinit var title: String
    override var artist: String? = null
    override var author: String? = null
    override var description: String? = null
    override var genre: String? = null
    override var genres: List<String> = emptyList()
    override var status: Int = SManga.UNKNOWN
    override var thumbnail_url: String? = null
    override var update_strategy: UpdateStrategy = UpdateStrategy.ALWAYS_UPDATE
    override var initialized: Boolean = false
    override var memo: JsonObject = JsonObject(emptyMap())
}

@Suppress("PropertyName")
private class Chapter : SChapter {
    override lateinit var url: String
    override lateinit var name: String
    override var date_upload: Long = 0
    override var chapter_number: Float = -1f
    override var scanlator: String? = null
    override var scanlators: List<String> = emptyList()
    override var thumbnail: SChapter.Thumbnail? = null
    override var memo: JsonObject = JsonObject(emptyMap())
}
