package app.renkan.reader

/** Rows from [top] up to but excluding [bottom] of a page image, in its own pixels, whatever reduction they were decoded at. */
internal data class SourceRows(val top: Int, val bottom: Int) {
    init {
        require(top in 0 until bottom) { "Rows run from a top row to a later bottom." }
    }
}

/**
 * What one frame on screen showed. [terminalDrawn]: every band the view needs from every visible
 * page was drawn without a failure, down to the band holding the last row of the last page, inside
 * the view. [atFinalEdge]: the view's bottom was at the end of the chapter.
 * [arrivedByUser]: the person's own input brought the view there, or advanced while it was there.
 */
internal data class FrameFacts(val terminalDrawn: Boolean, val atFinalEdge: Boolean, val arrivedByUser: Boolean)

/**
 * Decides when a chapter was read to its end, from evidence about each page and the frames shown.
 *
 * A page is confirmed in its current attempt once reading it passed every check, at least one band
 * of it decoded, and every row that failed to decode in this or an earlier attempt decoded again
 * since. Failed rows are kept in the image's own pixels, so a band decoded at another reduction
 * still counts for the rows it covers. Pages start unconfirmed, including those never read.
 *
 * The chapter completes on a frame that drew its terminal band with the view at the end, brought
 * there by the person, once every page is confirmed. Results carry the attempt they started in, and
 * [onRetry] starts a new attempt, so results of a superseded attempt are ignored. A failure after
 * completion is recorded but does not undo it, and a chapter loaded as [completed], or marked by
 * the person, stays so.
 */
internal class ChapterCompletion(private val pageCount: Int, completed: Boolean = false) {

    private enum class Status { Pending, Verified, Failed }

    private val statuses = Array(pageCount) { Status.Pending }
    private val attempts = IntArray(pageCount)
    private val decoded = BooleanArray(pageCount)
    private val failedRows = Array(pageCount) { emptyList<SourceRows>() }

    var completed: Boolean = completed
        private set

    fun attempt(page: Int): Int = attempts[page]

    fun isConfirmed(page: Int): Boolean = statuses[page] == Status.Verified && decoded[page] && failedRows[page].isEmpty()

    fun isFailed(page: Int): Boolean = statuses[page] == Status.Failed

    /** Pages that failed in their current attempt. */
    val failedPages: List<Int> get() = (0 until pageCount).filter { statuses[it] == Status.Failed }

    /** Pages that have not failed and still lack evidence, including pages never read. */
    val unconfirmedPages: List<Int> get() = (0 until pageCount).filter { statuses[it] != Status.Failed && !isConfirmed(it) }

    /** Rows that failed and have not decoded since. A confirming decode must cover them. */
    fun outstandingRows(page: Int): List<SourceRows> = failedRows[page]

    /** Reading [page] in [attempt] passed every check. Returns whether the result is current. */
    fun onVerified(page: Int, attempt: Int): Boolean {
        if (attempt != attempts[page]) return false
        if (statuses[page] == Status.Pending) statuses[page] = Status.Verified
        return true
    }

    /** [rows] of [page] decoded in [attempt]. Returns whether the result is current. */
    fun onDecoded(page: Int, attempt: Int, rows: SourceRows): Boolean {
        if (attempt != attempts[page]) return false
        decoded[page] = true
        failedRows[page] = failedRows[page].flatMap { it.without(rows) }
        return true
    }

    /**
     * [page] failed in [attempt]: its read or checks failed when [rows] is null, and otherwise
     * decoding [rows] failed. Returns whether the result is current.
     */
    fun onFailed(page: Int, attempt: Int, rows: SourceRows? = null): Boolean {
        if (attempt != attempts[page]) return false
        statuses[page] = Status.Failed
        if (rows != null) failedRows[page] = (failedRows[page] + rows).merged()
        return true
    }

    /** Starts a new attempt for [page], which must be read, checked and decoded again. Failed rows stay. */
    fun onRetry(page: Int): Int {
        attempts[page]++
        statuses[page] = Status.Pending
        decoded[page] = false
        return attempts[page]
    }

    /** Returns true when this frame completes the chapter. */
    fun onFrame(facts: FrameFacts): Boolean {
        if (completed) return false
        if (!facts.terminalDrawn || !facts.atFinalEdge || !facts.arrivedByUser) return false
        if ((0 until pageCount).any { !isConfirmed(it) }) return false
        completed = true
        return true
    }

    /** The person marked the chapter read, whatever evidence its pages have. */
    fun onMarkedRead() {
        completed = true
    }

    private fun SourceRows.without(other: SourceRows): List<SourceRows> {
        if (other.bottom <= top || other.top >= bottom) return listOf(this)
        return listOfNotNull(
            if (other.top > top) SourceRows(top, other.top) else null,
            if (other.bottom < bottom) SourceRows(other.bottom, bottom) else null,
        )
    }

    private fun List<SourceRows>.merged(): List<SourceRows> {
        val merged = ArrayList<SourceRows>()
        for (rows in sortedBy { it.top }) {
            val last = merged.lastOrNull()
            if (last != null && rows.top <= last.bottom) {
                merged[merged.lastIndex] = SourceRows(last.top, maxOf(last.bottom, rows.bottom))
            } else {
                merged += rows
            }
        }
        return merged
    }
}
