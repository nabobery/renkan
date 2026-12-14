package app.renkan.reader

import app.renkan.library.storage.ReadingDirection
import kotlin.math.floor

/** Where page [page] is drawn in the view, in whole pixels: [width] × [height] from ([left], [top]). */
data class PagePlacement(val page: Int, val left: Int, val top: Int, val width: Int, val height: Int)

/**
 * Pages shown a screen at a time, each screen fitted whole inside the view and centred. A screen
 * holds one page, or with [twoPages] two pages side by side as a spread: the first page, which is
 * usually the cover, and every page wider than it is tall stay alone, and pairing starts again
 * after them, so a chapter's last page may stay alone too. A view less than two pixels long in the
 * direction pages are placed shows every page alone. A page whose size is unknown takes
 * [ContinuousLayout.UNKNOWN_ASPECT] until it is.
 *
 * [direction] places a spread's pages: [ReadingDirection.RightToLeft] puts the earlier page on the
 * right, [ReadingDirection.LeftToRight] on the left, and [ReadingDirection.TopToBottom] stacks it
 * above the later one. Pages next to each other share their edge, so nothing shows between them.
 * Every page takes at least one whole pixel inside the view, which a very narrow page takes from
 * its neighbour, so no page is drawn outside the view or over another.
 *
 * [aspects] are each page's height divided by its width.
 */
class PagedLayout(
    val viewportWidth: Int,
    val viewportHeight: Int,
    aspects: List<Double?>,
    val twoPages: Boolean,
    val direction: ReadingDirection,
) {
    init {
        require(viewportWidth > 0 && viewportHeight > 0) { "The view needs a size." }
        require(aspects.isNotEmpty()) { "A chapter has at least one page." }
    }

    private val aspects = DoubleArray(aspects.size) { aspects[it]?.takeIf { aspect -> aspect > 0 } ?: ContinuousLayout.UNKNOWN_ASPECT }

    /** The view's length in the direction pages of a screen are placed next to each other. */
    private val along = if (direction == ReadingDirection.TopToBottom) viewportHeight else viewportWidth

    /** The pages of each screen, in reading order. */
    val screens: List<IntRange> = buildList {
        val pairs = twoPages && along >= 2
        var page = 0
        while (page < this@PagedLayout.aspects.size) {
            val paired = pairs && page > 0 && page + 1 < this@PagedLayout.aspects.size && !isWide(page) && !isWide(page + 1)
            val last = if (paired) page + 1 else page
            add(page..last)
            page = last + 1
        }
    }

    private val screenOfPage = IntArray(this.aspects.size).also { screenOf ->
        screens.forEachIndexed { screen, pages -> for (page in pages) screenOf[page] = screen }
    }

    val lastScreen: Int get() = screens.lastIndex

    /** The screen that shows [page]. */
    fun screenOf(page: Int): Int = screenOfPage[page.coerceIn(0, screenOfPage.lastIndex)]

    /** Where each page of [screen] is drawn, in reading order. */
    fun placements(screen: Int): List<PagePlacement> {
        val pages = screens[screen]
        val stacked = direction == ReadingDirection.TopToBottom
        // Each page's length along the row or column, for a shared breadth of one pixel.
        val lengths = pages.map { if (stacked) aspects[it] else 1 / aspects[it] }
        val total = lengths.sum()
        val breadth = if (stacked) minOf(viewportWidth.toDouble(), viewportHeight / total) else minOf(viewportHeight.toDouble(), viewportWidth / total)
        val across = if (stacked) viewportWidth else viewportHeight
        val start = (along - breadth * total) / 2
        val order = if (direction == ReadingDirection.RightToLeft) pages.reversed() else pages.toList()
        val edges = wholePixelEdges(order.runningFold(start) { edge, page -> edge + breadth * lengths[page - pages.first] }, along)
        val (near, far) = wholePixelEdges(listOf((across - breadth) / 2, (across + breadth) / 2), across)
        return order.mapIndexed { position, page ->
            val from = edges[position]
            val to = edges[position + 1]
            if (stacked) PagePlacement(page, near, from, far - near, to - from) else PagePlacement(page, from, near, to - from, far - near)
        }.sortedBy { it.page }
    }

    private fun isWide(page: Int) = aspects[page] < 1.0

    /**
     * [positions] in increasing order rounded to whole pixels from 0 to [length], each at least a
     * pixel after the one before. A part that would round to nothing takes a pixel from the parts
     * after it, or before it at the end of the view. [length] holds at least as many pixels as parts.
     */
    private fun wholePixelEdges(positions: List<Double>, length: Int): List<Int> {
        val edges = positions.map { snap(it).coerceIn(0, length) }.toIntArray()
        for (index in 1..edges.lastIndex) edges[index] = maxOf(edges[index], edges[index - 1] + 1)
        edges[edges.lastIndex] = minOf(edges.last(), length)
        for (index in edges.lastIndex - 1 downTo 0) edges[index] = minOf(edges[index], edges[index + 1] - 1)
        return edges.toList()
    }

    private fun snap(position: Double): Int = floor(position + 0.5).toInt()
}
