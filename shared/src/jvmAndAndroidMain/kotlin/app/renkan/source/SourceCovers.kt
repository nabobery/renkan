package app.renkan.source

import androidx.compose.ui.graphics.ImageBitmap
import app.renkan.library.index.ChapterPages
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageReference
import app.renkan.reader.DecodedTile
import app.renkan.reader.PageDecoder
import app.renkan.reader.PageReading
import app.renkan.reader.ResourceBudget
import app.renkan.reader.shownHeight
import app.renkan.reader.shownWidth
import app.renkan.reader.workingBytes
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Covers at a size for lists. They are read, checked and decoded within the budgets of [reading], a
 * few at a time so a source can still answer, and the last ones shown stay in memory by the key the
 * caller gives.
 */
internal class SourceCovers(private val reading: PageReading) {
    private val turns = Semaphore(MAX_AT_ONCE)

    /** From the one shown longest ago to the last. Guarded by itself. */
    private val kept = LinkedHashMap<Any, ImageBitmap>()

    /** How often the covers were forgotten. Guarded by [kept]. */
    private var forgotten = 0

    /** The cover named by [key], asked for with [open] unless it is kept. */
    suspend fun cover(key: Any, open: () -> ChapterPages): ImageBitmap {
        val before = synchronized(kept) { forgotten }
        return find(key) ?: turns.withPermit { find(key) ?: open().use { read(it) }.also { keep(key, it, before) } }
    }

    /** Also keeps none of those asked for until now. */
    fun forget() = synchronized(kept) {
        forgotten++
        kept.clear()
    }

    private fun find(key: Any): ImageBitmap? = synchronized(kept) { kept.remove(key)?.also { kept[key] = it } }

    private fun keep(key: Any, cover: ImageBitmap, before: Int) = synchronized(kept) {
        if (forgotten != before) return@synchronized
        kept[key] = cover
        val oldest = kept.entries.iterator()
        var total = kept.values.sumOf { it.byteCount }
        while (total > MAX_KEPT_BYTES) total -= oldest.next().value.byteCount.also { oldest.remove() }
    }

    private suspend fun read(pages: ChapterPages): ImageBitmap {
        val page = reading.resources.readPage(pages, COVER)
        try {
            val image = page.image
            val sample = (image.shownWidth / WIDTH).takeHighestOneBit().coerceAtLeast(1)
            // Of an image that is much taller than a cover, its top.
            val rows = minOf(image.shownHeight.toLong(), image.shownWidth * 2L).toInt()
            return reading.resources.decoders.reserve(1).use {
                var decoder: PageDecoder? = null
                try {
                    withContext(reading.resources.decoding + NonCancellable) { decoder = reading.imaging.open(page.bytes, image) }
                    val pixels = (image.shownWidth / sample + 1L) * (rows / sample + 1L)
                    reading.resources.tileBytes.reserve(pixels * BYTES_PER_PIXEL + decoder!!.workingBytes(image, pixels)).use {
                        var tile: DecodedTile? = null
                        withContext(reading.resources.decoding + NonCancellable) { tile = decoder!!.decode(0, rows, sample) }
                        tile!!.image
                    }
                } finally {
                    withContext(reading.resources.decoding + NonCancellable) { decoder?.close() }
                }
            }
        } finally {
            withContext(NonCancellable) { page.bytes.close() }
        }
    }

    private inline fun <T> ResourceBudget.Reservation.use(block: () -> T): T = try {
        block()
    } finally {
        release()
    }

    private val ImageBitmap.byteCount: Long get() = width.toLong() * height * BYTES_PER_PIXEL

    private companion object {
        /** Wide enough for a list on a dense screen. */
        const val WIDTH = 240
        const val MAX_AT_ONCE = 2
        const val MAX_KEPT_BYTES = 12L * 1024 * 1024
        const val BYTES_PER_PIXEL = 4
        val COVER = PageReference(PageId("cover"), 0, "cover", 0, contentSha256 = null, failure = null)
    }
}
