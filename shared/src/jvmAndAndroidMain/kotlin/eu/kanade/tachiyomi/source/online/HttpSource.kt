package eu.kanade.tachiyomi.source.online

import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import java.security.MessageDigest
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import uy.kohesive.injekt.Injekt

/** A source that reads a website. */
abstract class HttpSource : CatalogueSource {

    protected val network: NetworkHelper by lazy { Injekt.getInstance(NetworkHelper::class.java) }

    abstract val baseUrl: String

    open fun getHomeUrl(): String = baseUrl

    /** Sources that keep their name but not their addresses raise this to become other sources. */
    open val versionId: Int = 1

    /** The first 64 bits of the MD5 digest of the name, language and [versionId], without the sign. */
    override val id: Long by lazy {
        val digest = MessageDigest.getInstance("MD5").digest("${name.lowercase()}/$lang/$versionId".encodeToByteArray())
        digest.take(Long.SIZE_BYTES).fold(0L) { bits, byte -> (bits shl Byte.SIZE_BITS) or (byte.toLong() and 0xff) } and Long.MAX_VALUE
    }

    val headers: Headers by lazy { headersBuilder().build() }

    open val client: OkHttpClient get() = network.client

    protected open fun headersBuilder(): Headers.Builder = Headers.Builder()

    open suspend fun getImageUrl(page: Page): String = throw UnsupportedOperationException("The source names no image for a page.")

    protected open fun imageRequest(page: Page): Request = Request.Builder().url(page.imageUrl!!).headers(headers).build()

    open suspend fun getImage(page: Page): Response = client.newCall(imageRequest(page)).await()

    abstract fun getMangaUrl(manga: SManga): String

    abstract fun getChapterUrl(chapter: SChapter): String

    override fun toString(): String = "$name (${lang.uppercase()})"
}
