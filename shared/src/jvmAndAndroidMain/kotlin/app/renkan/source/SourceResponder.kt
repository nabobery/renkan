package app.renkan.source

import app.renkan.source.SourceWire.text
import eu.kanade.tachiyomi.network.CallBody
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import okhttp3.Response

/**
 * Answers what Renkan asks of one running [source], in the process its code runs in. Each answer is
 * written to its call's line in [SourceWire]'s forms. The process has no secret, so nothing here guards one.
 */
internal class SourceResponder(private val source: Source) {
    /** Some sources refuse to list the chapters of one title twice at a time. */
    private val listing = Mutex()

    /** A source may offer the same filters each time, which then hold one search's choices at a time. */
    private val filtering = Mutex()

    /** Writes the answer to call [kind] with [argument] to [out]. What it throws is for [failureOf]. */
    suspend fun answer(kind: SourceCall, argument: ByteArray, out: OutputStream) {
        val bytes = when (kind) {
            SourceCall.Popular -> titles(source.getPopularManga(page(argument)))
            SourceCall.Latest -> {
                if (!source.supportsLatest) throw SourceFailure(SourceProblem.Unsupported, "The source does not list what is new.")
                titles(source.getLatestUpdates(page(argument)))
            }
            SourceCall.Search -> {
                val (query, page) = SourceWire.search(argument) ?: throw IOException(UNKNOWN)
                titles(filtering.withLock { SourceFilters.narrowed(source, query.filters) { source.getSearchManga(page, query.text, it) } })
            }
            SourceCall.Abilities -> SourceWire.write(SourceAbilities(source.supportsLatest, filtering.withLock { SourceFilters.describe(source.getFilterList()) }))
            SourceCall.Chapters -> listing.withLock { chapters(argument(argument) { ListedTitle(text(SourceWire.MAX_KEY), text(SourceWire.MAX_KEY)) }) }
            SourceCall.Pages -> {
                val chapter = (SourceWire.chapter(argument) ?: throw IOException(UNKNOWN)).toSource()
                SourceWire.write(source.getPageList(chapter).map { SourcePage(it.index, it.url, it.imageUrl) })
            }
            SourceCall.Image -> return image(SourceWire.pages(argument)!!.single(), out)
            SourceCall.Cover -> return cover(argument(argument) { text(SourceWire.MAX_ADDRESS) }, out)
        }
        FramedOutput(out).run {
            write(bytes)
            finish()
        }
    }

    private fun page(argument: ByteArray): Int = argument(argument) { readInt() }

    private fun <T : Any> argument(bytes: ByteArray, read: DataInputStream.() -> T): T = SourceWire.whole(bytes) { it.run(read) } ?: throw IOException(UNKNOWN)

    private fun titles(found: MangasPage) = SourceWire.write(ListedTitles(found.mangas.map { ListedTitle(it.url, it.title, it.thumbnail_url.address()) }, found.hasNextPage))

    /** Sources list the newest chapter first, and Renkan the first one. */
    private suspend fun chapters(title: ListedTitle): ByteArray {
        val manga = SManga.create().apply { url = title.key; this.title = title.title }
        val update = source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = true)
        if (update.chapters.any { it.memo.isNotEmpty() }) throw SourceFailure(SourceProblem.Unsupported, "The source keeps data with its chapters.")
        val name = runCatching { update.manga.title }.getOrDefault(title.title)
        return SourceWire.write(
            ListedChapters(name, update.chapters.asReversed().map { chapter ->
                chapter.toListed()
            }, details(update.manga)),
        )
    }

    private fun details(manga: SManga) = TitleDetails(
        manga.author.said(), manga.artist.said(), manga.description.said(SourceWire.MAX_DESCRIPTION),
        manga.genres.ifEmpty { manga.genre.orEmpty().split(',') }.mapNotNull { it.said() }.distinct().take(SourceWire.MAX_GENRES),
        when (manga.status) {
            SManga.ONGOING -> TitleStatus.Ongoing
            SManga.COMPLETED -> TitleStatus.Completed
            SManga.LICENSED -> TitleStatus.Licensed
            SManga.PUBLISHING_FINISHED -> TitleStatus.PublishingFinished
            SManga.CANCELLED -> TitleStatus.Cancelled
            SManga.ON_HIATUS -> TitleStatus.OnHiatus
            else -> null
        },
        manga.thumbnail_url.address(),
        (source as? HttpSource)?.let { runCatching { it.getMangaUrl(manga) }.getOrNull() }.address(),
    )

    private fun String?.said(limit: Int = SourceWire.MAX_TEXT): String? = this?.trim()?.take(limit)?.ifEmpty { null }
    private fun String?.address(): String? = takeUnless { it.isNullOrBlank() || it.length > SourceWire.MAX_ADDRESS }

    private suspend fun cover(address: String, out: OutputStream) {
        if (source !is HttpSource) throw SourceFailure(SourceProblem.Unsupported, "The source does not read over HTTP.")
        send(source.client.newCall(Request.Builder().url(address).headers(source.headers).build()).await(), out)
    }

    private suspend fun image(page: SourcePage, out: OutputStream) {
        if (source !is HttpSource) throw SourceFailure(SourceProblem.Unsupported, "The source does not read over HTTP.")
        val wanted = Page(page.index, page.url, page.imageUrl)
        if (wanted.imageUrl.isNullOrEmpty()) wanted.imageUrl = source.getImageUrl(wanted)
        send(source.getImage(wanted), out)
    }

    private suspend fun send(image: Response, out: OutputStream) {
        image.use { response ->
            if (!response.isSuccessful) throw HttpException(response.code)
            FramedOutput(out).run {
                write(SourceWire.bytes { writeLong(response.body.contentLength()) })
                finish()
            }
            FramedOutput(out).run {
                try {
                    endingOnCancel(response) { response.body.byteStream().copyTo(this, FramedOutput.MAX_CHUNK) }
                } catch (failure: IOException) {
                    return fail(failureOf(failure))
                }
                finish()
            }
        }
    }

    /** Runs [read], which blocks, and ends the request behind [response] when the caller is cancelled. */
    private suspend fun endingOnCancel(response: Response, read: () -> Unit) = coroutineScope {
        val reading = AtomicBoolean(true)
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (reading.get()) (response.body as? CallBody)?.call?.cancel()
            }
        }
        try {
            read()
        } finally {
            reading.set(false)
            cancelled.cancel()
        }
    }

    companion object {
        private const val MAX_CAUSES = 20
        private const val UNKNOWN = "Renkan asked for nothing known."

        /** What Renkan is told of [failure], which the extension's code threw while it answered. */
        fun failureOf(failure: Throwable): SourceFailure {
            val causes = generateSequence(failure) { it.cause }.take(MAX_CAUSES).toList()
            causes.firstNotNullOfOrNull { it as? SourceFailure }?.let { return it }
            causes.firstNotNullOfOrNull { it as? HttpException }?.let { refused ->
                return when (refused.code) {
                    401 -> SourceFailure(SourceProblem.SignInNeeded)
                    403 -> SourceFailure(SourceProblem.NotPermitted)
                    404 -> SourceFailure(SourceProblem.NotFound)
                    429 -> SourceFailure(SourceProblem.TooManyRequests)
                    in 500..599 -> SourceFailure(SourceProblem.ServerFailed)
                    else -> SourceFailure(SourceProblem.Failed, "HTTP ${refused.code}")
                }
            }
            causes.lastOrNull { it is LinkageError || it is ClassNotFoundException }?.let { return SourceFailure(SourceProblem.Unsupported, it.message) }
            // An isolated process has no window system for a web view, which then fails in ways of its own.
            if (causes.any { cause -> cause.stackTrace.any { it.className.startsWith("android.webkit.") } }) return SourceFailure(SourceProblem.Unsupported, "A web view of the extension's own.")
            return SourceFailure(SourceProblem.Failed, failure.message ?: failure.javaClass.name)
        }
    }
}
