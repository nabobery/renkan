package app.renkan.reader

/**
 * A point in a page by its position in reading order: [page] is the zero-based index, and
 * [offset] the part of the page's height above the point, from 0 up to but excluding 1.
 */
data class LayoutAnchor(val page: Int, val offset: Double) {
    init {
        require(page >= 0) { "A page index cannot be negative." }
        require(offset >= 0.0 && offset < 1.0) { "An offset in a page is at least 0 and less than 1." }
    }
}

/**
 * Pages stacked in one column as wide as the view, each scaled to that width and at least one pixel
 * high, so a page too wide to fill a row still takes one. Positions are pixels from the top of the
 * first page. A page whose size is unknown takes [UNKNOWN_ASPECT] until it is.
 *
 * [aspects] are each page's height divided by its width.
 */
class ContinuousLayout(val viewportWidth: Int, val viewportHeight: Int, aspects: List<Double?>) {

    init {
        require(viewportWidth > 0 && viewportHeight > 0) { "The view needs a size." }
        require(aspects.isNotEmpty()) { "A chapter has at least one page." }
    }

    val pageCount = aspects.size
    private val heights = DoubleArray(pageCount) { maxOf(1.0, viewportWidth * (aspects[it]?.takeIf { aspect -> aspect > 0 } ?: UNKNOWN_ASPECT)) }
    private val tops = DoubleArray(pageCount).also { tops ->
        for (index in 1 until pageCount) tops[index] = tops[index - 1] + heights[index - 1]
    }

    val contentHeight: Double = tops.last() + heights.last()

    /** The farthest the view can scroll: where the last page's bottom meets the view's bottom. */
    val maxScroll: Double = maxOf(0.0, contentHeight - viewportHeight)

    fun top(page: Int): Double = tops[page]

    fun height(page: Int): Double = heights[page]

    /** Where [page] ends: the very same number as the next page's [top]. */
    fun bottom(page: Int): Double = if (page == pageCount - 1) contentHeight else tops[page + 1]

    /** Where the view's top edge goes to show [anchor] at the top, held within the scrollable range. */
    fun scrollFor(anchor: LayoutAnchor): Double {
        val page = anchor.page.coerceAtMost(pageCount - 1)
        return (tops[page] + anchor.offset * heights[page]).coerceIn(0.0, maxScroll)
    }

    /** The point at position [scroll], in the page that holds it. */
    fun anchorAt(scroll: Double): LayoutAnchor {
        val position = scroll.coerceIn(0.0, contentHeight)
        val page = pageAt(position)
        val offset = ((position - tops[page]) / heights[page]).coerceIn(0.0, LARGEST_OFFSET)
        return LayoutAnchor(page, offset)
    }

    /** The pages that overlap positions from [from] up to [to]. Empty when the range is empty. */
    fun pagesBetween(from: Double, to: Double): IntRange {
        val start = from.coerceAtLeast(0.0)
        val end = to.coerceAtMost(contentHeight)
        if (end <= start) return IntRange.EMPTY
        val first = pageAt(start)
        var last = pageAt(end)
        if (last > first && tops[last] >= end) last--
        return first..last
    }

    /** The last page whose top is at or above [position]. */
    private fun pageAt(position: Double): Int {
        var low = 0
        var high = pageCount - 1
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (tops[middle] <= position) low = middle else high = middle - 1
        }
        return low
    }

    companion object {
        /** The shape assumed for a page whose size is not known yet: a typical manga page. */
        const val UNKNOWN_ASPECT = 1.5
    }
}

/** The largest offset below 1. */
private val LARGEST_OFFSET = Double.fromBits(1.0.toBits() - 1)
