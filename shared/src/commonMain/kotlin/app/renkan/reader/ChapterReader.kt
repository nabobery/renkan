package app.renkan.reader

import androidx.compose.ui.graphics.ImageBitmap
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import kotlin.math.floor
import kotlinx.coroutines.flow.StateFlow

/**
 * One chapter open for reading, as a single scrolling column or a page or two at a time. The
 * interface reports the view's size, the person's scrolling, page turns and layout choices and each
 * frame it draws, and draws what [view] holds.
 *
 * The place is a page and a part of its height. Changing the layout, its direction or the view's
 * size keeps that page in view, and turning a page shows the next screen from its first page.
 *
 * Only what the person does is remembered: movement once it comes to rest, a page turn, and a
 * layout chosen, which is saved with the place. Opening the chapter, restoring its place, opening
 * it at its end and resizing the view never change the saved position.
 *
 * The chapter counts as read once the person brings the view to its end, a drawn frame shows its
 * last rows there, together with every other page on that screen, and every page was read, checked
 * and decoded without failing. Opening, restoring or resizing at the end never counts, nor does
 * decoding the end ahead of the view. Pages skipped in a chapter with a file are read and checked at
 * its end. Those of a chapter from a source are never asked for just to complete it, and the person
 * can mark it read there instead.
 */
interface ChapterReader {
    val title: String

    /** The chapter of the library this reads. */
    val chapterId: ChapterId

    val view: StateFlow<ReaderView>

    /** The size of the area that shows pages, in pixels. Pages are laid out across its width. */
    fun setViewport(width: Int, height: Int)

    /**
     * Moves the pages by [delta] pixels in response to the person's input, positive towards the
     * end of the chapter. Returns how far they moved, which is less at either end. Moving forward
     * at the end, where nothing moves, still counts as the person reaching it.
     */
    fun scrollBy(delta: Float): Float

    /** The person's scrolling came to rest. */
    fun settle()

    /**
     * Shows the chapter in [mode], placing and turning pages in [direction]. A continuous column
     * always runs from top to bottom. The choice is saved with the place.
     */
    fun setLayout(mode: ReadingMode, direction: ReadingDirection)

    /**
     * Turns to the next screen when [forward], or the previous one, in a page-at-a-time layout,
     * and says what happened. In a continuous column nothing turns.
     */
    fun turn(forward: Boolean): PageTurn

    /** What [view] held as [ReaderView.Showing.frame] is now drawn on screen. */
    fun drawn(frame: Long)

    /**
     * Looks the chapter's file up in the library again and reads its pages from it, failed pages
     * included, or opens a chapter that could not be opened. Every page is read and decoded again,
     * so pages on show reappear once decoded. When the library now holds other pages for the
     * chapter, or its reading progress started over, places are no longer saved. Does nothing unless the problem
     * [view] shows offers [ReaderAction.Retry].
     */
    fun retry()

    /**
     * Records the chapter as read because the person says so, keeping its place and adding nothing
     * to the reading history. Does nothing unless [view] offers it as
     * [ReaderView.Showing.offersReadMark]. When the library holds other pages for the chapter, or
     * its reading progress started over, nothing is recorded and places are no longer saved.
     */
    fun markRead()

    /** Takes back the offer of [markRead] until the person leaves the chapter's end and reaches it again. */
    fun declineReadMark()

    /**
     * Goes to the page the other app stopped on, when [ReaderView.Showing.claimedPage] offers it
     * and it still holds.
     */
    fun goToClaimedPlace() {}

    /** Takes back the offer of [goToClaimedPlace] for the rest of the chapter. */
    fun declineClaimedPlace() {}

    /**
     * Whether nothing of the view can be seen, as while its window is minimized. A hidden reader
     * keeps no decoded pixels and decodes nothing until it shows again, and keeps its place,
     * progress and what it already checked. Hiding ends any gesture under way: movement not yet
     * settled is not saved, and the person must reach the end again after it shows.
     */
    fun setHidden(hidden: Boolean) {}
}

/** What turning a page did. */
enum class PageTurn {
    /** Another screen is shown. */
    Moved,

    /** The last screen was already shown, and now counts as reached by the person. */
    Arrived,

    /** The last screen was shown and reached, so only the next chapter lies further. */
    PastEnd,

    /** The first screen was shown, so only the previous chapter lies before it. */
    PastStart,

    /** Nothing can turn now. */
    None,
}

/** What the person can do about a problem the reader shows. */
enum class ReaderAction {
    /** Read the failed pages, or the chapter, again. */
    Retry,

    /** Check the library's files again, which finds changed pages. */
    Rescan,

    /** Choose where the chapter's file or folder is now. */
    Relink,

    /** Read the pages the chapter's source has now in place of the ones read before. */
    UseNewPages,

    /** Download the damaged pages of the chapter's download again. */
    DownloadAgain,
}

/** A problem with the chapter, whichever page has it, and what can be done about it. */
data class ReaderProblem(val message: String, val actions: Set<ReaderAction>)

/** What a [ChapterReader] shows. */
sealed interface ReaderView {
    /** The chapter is being opened. Nothing is shown until its saved place is known. */
    data object Opening : ReaderView

    /** The chapter cannot be shown, for the reason in [message], and what can be done about it. */
    data class Failed(val message: String, val actions: Set<ReaderAction> = emptySet()) : ReaderView

    /**
     * The pages that overlap the view. [notice] describes a problem that does not stop reading,
     * such as a place that could not be saved. [problem] describes pages that cannot be shown,
     * including pages outside the view. [frame] identifies this state, and changes whenever a
     * drawing of it would show something else or say something new about the chapter's end.
     * [mode] and [direction] are the layout pages are shown in, and [pages] are in reading order.
     * [offersReadMark] says that the person reached the end of a chapter from a source, and that it
     * does not count as read by itself because some of its pages were not read in this visit.
     * [claimedPage] is the page, counted from 1, where the other app stopped, while the reader
     * offers to go there. [waiting] says, beside any [notice], that the view waits for image memory
     * other reader windows use. [hides] counts the times the reader was hidden. Input gathered
     * before the last hide or while [hidden] no longer counts when the reader returns.
     */
    data class Showing(
        val pages: List<VisiblePage>,
        val notice: String?,
        val problem: ReaderProblem? = null,
        val frame: Long = 0,
        val mode: ReadingMode = ReadingMode.Continuous,
        val direction: ReadingDirection = ReadingDirection.TopToBottom,
        val offersReadMark: Boolean = false,
        val claimedPage: Int? = null,
        val waiting: String? = null,
        val hides: Int = 0,
        val hidden: Boolean = false,
    ) : ReaderView
}

/**
 * A page that overlaps the view. [top] is the position of its top edge relative to the view's top
 * edge, which is negative once it has scrolled past, and [height] its full height, in pixels. A
 * reader places both on whole pixels. [bottom] is the exclusive edge relative to the view,
 * shared with the next page's top in a column. Adding [top] and [height] after conversion
 * to Float can lose whole rows on a tall page. [left] is the position of its left edge,
 * and [width] its width, or null when it spans the view.
 * [tiles] are the decoded parts available so far. [failure] says why the page cannot be shown.
 */
data class VisiblePage(
    val number: Int,
    val top: Float,
    val height: Float,
    val tiles: List<PageTile>,
    val failure: String?,
    val left: Float = 0f,
    val width: Float? = null,
    val bottom: Float = top + height,
)

/**
 * A decoded band of a page, drawn across the page's width from [top] down to [bottom], in view
 * pixels from the page's top edge. A band's [bottom] is the very same number as the next band's
 * [top], and the last band's is the page's height, so the bands meet at one rounded edge.
 */
class PageTile(val image: ImageBitmap, val top: Float, val bottom: Float) {
    val height: Float get() = bottom - top
}

/**
 * The whole view pixel an edge at [position] is drawn at. Every edge goes through this one
 * rounding, so two parts that share an edge meet without a gap or a row drawn twice.
 */
internal fun snapEdge(position: Float): Int = floor(position + 0.5f).toInt()

/**
 * The view rows [tile] of this page is drawn on, from the first up to but excluding the last.
 *
 * Every edge goes through [snapEdge], so bands meet without a gap or a row drawn twice. An edge
 * between bands stays at least a row above the page's bottom edge, so the band holding the page's
 * last rows always takes its last view row, however thin it is there. Another band thinner than a
 * pixel may be empty.
 */
internal fun VisiblePage.drawnRows(tile: PageTile): IntRange = drawnEdge(tile.top) until drawnEdge(tile.bottom)

/** The view row an edge [position] pixels below this page's top is drawn at, as [drawnRows] describes. */
private fun VisiblePage.drawnEdge(position: Float): Int {
    val pageTop = snapEdge(top)
    val pageBottom = snapEdge(bottom)
    if (position >= height) return pageBottom
    return snapEdge(top + position).coerceAtMost(pageBottom - 1).coerceAtLeast(pageTop)
}

/** The view columns this page is drawn on in a view [viewWidth] wide, through the same rounding as its rows. */
internal fun VisiblePage.drawnColumns(viewWidth: Int): IntRange = snapEdge(left) until snapEdge(left + (width ?: viewWidth.toFloat()))

/**
 * Whether the band holding this page's last rows is drawn at least a pixel in size, with its last
 * row inside a view [viewWidth] × [viewHeight] and its columns over the view. Another band ending
 * near the bottom never stands in for it.
 */
internal fun VisiblePage.drawsItsLastBandInside(viewWidth: Int, viewHeight: Int): Boolean {
    val last = tiles.lastOrNull { it.bottom >= height } ?: return false
    val rows = drawnRows(last)
    val columns = drawnColumns(viewWidth)
    return !rows.isEmpty() && rows.last in 0 until viewHeight && !columns.isEmpty() && columns.first < viewWidth && columns.last >= 0
}

/** Whether none of this page's rows is drawn inside a view [viewHeight] high, though its edges overlap the view by less than a row. */
internal fun VisiblePage.drawsNoRowsInside(viewHeight: Int): Boolean = snapEdge(bottom) <= 0 || snapEdge(top) >= viewHeight

/** Whether some of this page is drawn inside a view [viewWidth] × [viewHeight], and none of it beside the view. */
internal fun VisiblePage.isDrawnInside(viewWidth: Int, viewHeight: Int): Boolean {
    val columns = drawnColumns(viewWidth)
    return !columns.isEmpty() && columns.first >= 0 && columns.last < viewWidth && snapEdge(top) < viewHeight && snapEdge(bottom) > 0
}
