package app.renkan.library.index

import app.renkan.library.storage.PageFailure.ChecksumMismatch
import app.renkan.library.storage.PageReference
import java.io.Closeable
import java.io.InputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * A source's final image for one page, after any transformation the source applies. [byteCount] is
 * the length the source states for [bytes], and [sha256] a digest it states for them in hexadecimal.
 * Closing [bytes] releases the response, and must also end a read of it blocked on another thread.
 * [readFailed] is called once when reading them failed, other than by being cancelled. Closing
 * this closes [bytes].
 */
internal class RemotePageImage(val bytes: InputStream, val byteCount: Long? = null, val sha256: String? = null, val readFailed: () -> Unit = {}) : Closeable {
    override fun close() = bytes.close()
}

/** Requests final page images from the source a chapter comes from. */
internal fun interface RemotePageSource {
    /**
     * Requests [page] anew and returns once its response starts. Cancelling the caller ends the
     * request, and a response that arrives after that is released here. Called on an IO thread.
     *
     * @throws java.io.IOException when the source refuses the page or cannot be reached.
     */
    suspend fun open(page: PageReference): RemotePageImage
}

/**
 * The digests that every read of a page is compared with, which also says whether it may still be
 * shown. They must outlast the [RemotePages] that use them, since a retry looks the chapter up again
 * and reads through new ones.
 */
internal fun interface PageDigests {
    /**
     * Returns the digest [page] must have: the one established before, or else [sha256] of [image],
     * which this establishes. It says only what the first complete read held, not that the source meant it.
     *
     * @throws java.io.IOException when the source may no longer be used or the chapter got other pages.
     */
    suspend fun establish(page: PageReference, sha256: String, image: CheckedImage): String
}

/**
 * Pages whose images a [source] sends. Every read requests its page anew and streams the response
 * through the checks of a local page, with its stated length and digest, before comparing it with
 * the page's recorded digest and the one in [digests]. A damaged or incomplete response is reported
 * as such and never as changed content, and establishes nothing.
 *
 * Reads do not wait for one another, so the source bounds its own requests and how long they take.
 * Cancelling a read or closing the pages ends its request and closes its response.
 */
internal class RemotePages(
    private val limits: ChapterIndexLimits,
    private val source: RemotePageSource,
    private val digests: PageDigests,
) : ChapterPages {

    private val owner = Job()

    override suspend fun read(page: PageReference, sink: PageSink): CheckedImage = coroutineScope {
        // Started once closing can end it, so closed pages request nothing.
        val reading = async(Dispatchers.IO, CoroutineStart.LAZY) { request(page, sink) }
        val closing = owner.invokeOnCompletion { reading.cancel() }
        try {
            reading.await()
        } finally {
            closing.dispose()
        }
    }

    private suspend fun request(page: PageReference, sink: PageSink): CheckedImage {
        val response = source.open(page)
        try {
            return verify(page, sink, response)
        } catch (failure: Throwable) {
            if (failure !is CancellationException) response.readFailed()
            throw failure
        }
    }

    private suspend fun verify(page: PageReference, sink: PageSink, response: RemotePageImage): CheckedImage {
        val scanned = response.bytes.use {
            withCancellableReads { reads ->
                val entry = SourceEntry(page.entryName, 0, EntryRole.Page, response.byteCount?.takeIf { it >= 0 }, crc = null)
                ChapterScan(limits, reads::checkpoint).scanPage(entry, ResponseSource(entry, reads.guard(response.bytes)), sink)
            }
        }
        val image = scanned.checked()
        val sha256 = scanned.sha256!!
        if (response.sha256?.equals(sha256, ignoreCase = true) == false) throw PageReadException(ChecksumMismatch)
        if (page.contentSha256 != null && page.contentSha256 != sha256 || digests.establish(page, sha256, image) != sha256) throw ChapterChangedException("The source sent other bytes for ${page.entryName} than before.")
        return image
    }

    private class ResponseSource(entry: SourceEntry, private val input: InputStream) : ChapterSource {
        override val entries = listOf(entry)

        override fun open(entry: SourceEntry): InputStream = input

        override fun close() = Unit
    }

    override fun close() {
        owner.cancel()
    }
}
