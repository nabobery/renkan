package app.renkan.source

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import app.renkan.activation.ExtensionCode
import app.renkan.activation.ExtensionContext
import app.renkan.activation.OpenedCode
import app.renkan.activation.TrialProtocol
import app.renkan.source.SourceProtocol.Kind
import app.renkan.source.SourceWire.text
import eu.kanade.tachiyomi.network.CallBody
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Response

/**
 * Runs one source in the isolated process and answers what Renkan asks of it. [opened] is the
 * parcel of [SourceProtocol.OPEN]. The process has no secret, so nothing here guards one.
 */
internal class SourceHost(context: Context, opened: Parcel) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val source = CompletableDeferred<Source>()
    private val calls = ConcurrentHashMap<Int, Job>()

    /** Some sources refuse to list the chapters of one title twice at a time. */
    private val listing = Mutex()

    init {
        val code = OpenedCode(opened)
        val sourceId = opened.readLong()
        val settings = opened.createStringArrayList().orEmpty().chunked(2).associate { (key, value) -> key to value }
        val port = RenkanPort(opened.readStrongBinder())
        val line = Line(ParcelFileDescriptor.CREATOR.createFromParcel(opened))
        scope.launch {
            answer(line) { out ->
                try {
                    ExtensionCode.provide(ExtensionContext(context, mapOf("source_$sourceId" to settings)), port)
                    source.complete(
                        code.use { ExtensionCode.start(it, ExtensionCode.library()) }.singleOrNull { it.id == sourceId }
                            ?: throw SourceFailure(SourceProblem.Unavailable, "The extension no longer has this source."),
                    )
                } catch (failure: Throwable) {
                    source.completeExceptionally(failure)
                    throw failure
                }
                FramedOutput(out).finish()
            }
        }
    }

    fun onTransact(code: Int, data: Parcel): Boolean {
        when (code) {
            SourceProtocol.CALL -> {
                val number = data.readInt()
                val kind = Kind.entries[data.readInt()]
                val argument = data.createByteArray() ?: return false
                val line = Line(ParcelFileDescriptor.CREATOR.createFromParcel(data))
                val call = scope.launch(start = CoroutineStart.LAZY) { answer(line) { out -> run(kind, argument, out) } }
                calls[number] = call
                call.invokeOnCompletion {
                    calls -= number
                    // A call cancelled before it ran never used its line.
                    line.close()
                }
                call.start()
            }
            SourceProtocol.CANCEL -> calls[data.readInt()]?.cancel()
            else -> return false
        }
        return true
    }

    /** Lets [write] answer through [line]. What it throws is the answer instead, unless part of one was sent. */
    private suspend fun answer(line: Line, write: suspend (OutputStream) -> Unit) {
        line.use {
            try {
                write(line.output)
            } catch (failure: Throwable) {
                try {
                    FramedOutput(line.output).fail(failure.toSourceFailure())
                } catch (_: IOException) {
                    // Nobody waits for it any more.
                }
            }
        }
    }

    private suspend fun run(kind: Kind, argument: ByteArray, out: OutputStream) {
        val source = source.await()
        val bytes = when (kind) {
            Kind.Popular -> titles(source.getPopularManga(page(argument)))
            Kind.Latest -> {
                if (!source.supportsLatest) throw SourceFailure(SourceProblem.Unsupported, "The source does not list what is new.")
                titles(source.getLatestUpdates(page(argument)))
            }
            Kind.Search -> {
                val (page, text) = argument(argument) { readInt() to text(MAX_SEARCH_TEXT) }
                titles(source.getSearchManga(page, text, FilterList()))
            }
            Kind.Chapters -> listing.withLock { chapters(source, argument(argument) { ListedTitle(text(SourceWire.MAX_KEY), text(SourceWire.MAX_KEY)) }) }
            Kind.Pages -> {
                val chapter = SChapter.create().apply { argument(argument) { url = text(SourceWire.MAX_KEY); name = text(SourceWire.MAX_KEY) } }
                SourceWire.write(source.getPageList(chapter).map { SourcePage(it.index, it.url, it.imageUrl) })
            }
            Kind.Image -> return image(source, SourceWire.pages(argument)!!.single(), out)
        }
        FramedOutput(out).run {
            write(bytes)
            finish()
        }
    }

    private fun page(argument: ByteArray): Int = argument(argument) { readInt() }

    private fun <T : Any> argument(bytes: ByteArray, read: DataInputStream.() -> T): T = SourceWire.whole(bytes) { it.run(read) } ?: throw IOException("Renkan asked for nothing known.")

    private fun titles(found: MangasPage) = SourceWire.write(ListedTitles(found.mangas.map { ListedTitle(it.url, it.title) }, found.hasNextPage))

    /** Sources list the newest chapter first, and Renkan the first one. */
    private suspend fun chapters(source: Source, title: ListedTitle): ByteArray {
        val manga = SManga.create().apply { url = title.key; this.title = title.title }
        val update = source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = true)
        if (update.chapters.any { it.memo.isNotEmpty() }) throw SourceFailure(SourceProblem.Unsupported, "The source keeps data with its chapters.")
        val name = runCatching { update.manga.title }.getOrDefault(title.title)
        return SourceWire.write(
            ListedChapters(name, update.chapters.asReversed().map { chapter ->
                ListedChapter(chapter.url, chapter.name, chapter.chapter_number.takeIf { it >= 0 }, chapter.scanlator?.ifBlank { null })
            }),
        )
    }

    private suspend fun image(source: Source, page: SourcePage, out: OutputStream) {
        if (source !is HttpSource) throw SourceFailure(SourceProblem.Unsupported, "The source does not read over HTTP.")
        val wanted = Page(page.index, page.url, page.imageUrl)
        if (wanted.imageUrl.isNullOrEmpty()) wanted.imageUrl = source.getImageUrl(wanted)
        source.getImage(wanted).use { response ->
            if (!response.isSuccessful) throw HttpException(response.code)
            FramedOutput(out).run {
                write(SourceWire.bytes { writeLong(response.body.contentLength()) })
                finish()
            }
            FramedOutput(out).run {
                try {
                    endingOnCancel(response) { response.body.byteStream().copyTo(this, FramedOutput.MAX_CHUNK) }
                } catch (failure: IOException) {
                    return fail(failure.toSourceFailure())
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

    private fun Throwable.toSourceFailure(): SourceFailure {
        val causes = generateSequence(this) { it.cause }.take(MAX_CAUSES).toList()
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
        return SourceFailure(SourceProblem.Failed, message ?: javaClass.name)
    }

    private companion object {
        const val MAX_CAUSES = 20
    }
}

/** Asks Renkan, on the other side of [renkan], for what the extension requests. */
private class RenkanPort(private val renkan: IBinder) : FetchPort {
    private val numbers = AtomicInteger()

    override fun start(request: FetchRequest): PendingFetch {
        val bytes = request.toBytes()
        if (bytes.size > FetchRequest.MAX_BYTES) throw SourceFailure(SourceProblem.TooLarge)
        val number = numbers.incrementAndGet()
        val (line, theirs) = Line.open()
        try {
            theirs.use {
                TrialProtocol.send(renkan, SourceProtocol.FETCH) { data ->
                    data.writeInt(number)
                    data.writeByteArray(bytes)
                    theirs.writeToParcel(data, 0)
                }
            }
        } catch (failure: Exception) {
            line.close()
            throw SourceFailure(SourceProblem.Unavailable, cause = failure)
        }
        return object : PendingFetch {
            override val answer: InputStream = line.input
            override fun close() {
                line.close()
                runCatching { TrialProtocol.send(renkan, SourceProtocol.ABORT) { it.writeInt(number) } }
            }
        }
    }
}
