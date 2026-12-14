package app.renkan.reader

import androidx.compose.ui.graphics.ImageBitmap
import app.renkan.library.storage.ChapterId
import kotlinx.coroutines.flow.StateFlow

/**
 * One chapter open for reading in a single scrolling column. The interface reports the view's size,
 * the person's scrolling and each frame it draws, and draws what [view] holds.
 *
 * Only movement the person makes is remembered, and only once it comes to rest: opening the
 * chapter, restoring its place and resizing the view never change the saved position.
 *
 * The chapter counts as read once the person brings the view to its end, a drawn frame shows its
 * last rows there, and every page was read, checked and decoded without failing. Opening, restoring
 * or resizing at the end never counts, nor does decoding the end ahead of the view.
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

    /** What [view] held as [ReaderView.Showing.frame] is now drawn on screen. */
    fun drawn(frame: Long)

    /**
     * Looks the chapter's file up in the library again and reads its pages from it, failed pages
     * included, or opens a chapter that could not be opened. Every page is read and decoded again,
     * so pages on show reappear once decoded. When the library now holds other pages for the
     * chapter, or its reading progress started over, places are no longer saved.
     */
    fun retry()
}

/** What the person can do about a problem the reader shows. */
enum class ReaderAction {
    /** Read the failed pages, or the chapter, again. */
    Retry,

    /** Check the library's files again, which finds changed pages. */
    Rescan,

    /** Choose where the chapter's file or folder is now. */
    Relink,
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
     */
    data class Showing(
        val pages: List<VisiblePage>,
        val notice: String?,
        val problem: ReaderProblem? = null,
        val frame: Long = 0,
    ) : ReaderView
}

/**
 * A page that overlaps the view. [top] is the position of its top edge relative to the view's top
 * edge, which is negative once it has scrolled past, and [height] its full height, in pixels.
 * [tiles] are the decoded parts available so far. [failure] says why the page cannot be shown.
 */
data class VisiblePage(
    val number: Int,
    val top: Float,
    val height: Float,
    val tiles: List<PageTile>,
    val failure: String?,
)

/**
 * A decoded band of a page, drawn across the page's width from [top] to [top] + [height], in view
 * pixels from the page's top edge.
 */
class PageTile(val image: ImageBitmap, val top: Float, val height: Float)
