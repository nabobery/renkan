package app.renkan.reader

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.flow.StateFlow

/**
 * One chapter open for reading in a single scrolling column. The interface reports the view's size
 * and the person's scrolling, and draws what [view] holds.
 *
 * Only movement the person makes is remembered, and only once it comes to rest: opening the
 * chapter, restoring its place and resizing the view never change the saved position.
 */
interface ChapterReader {
    val title: String

    val view: StateFlow<ReaderView>

    /** The size of the area that shows pages, in pixels. Pages are laid out across its width. */
    fun setViewport(width: Int, height: Int)

    /**
     * Moves the pages by [delta] pixels in response to the person's input, positive towards the
     * end of the chapter. Returns how far they moved, which is less at either end.
     */
    fun scrollBy(delta: Float): Float

    /** The person's scrolling came to rest. */
    fun settle()
}

/** What a [ChapterReader] shows. */
sealed interface ReaderView {
    /** The chapter is being opened. Nothing is shown until its saved place is known. */
    data object Opening : ReaderView

    /** The chapter cannot be shown, for the reason in [message]. */
    data class Failed(val message: String) : ReaderView

    /**
     * The pages that overlap the view. [notice] describes a problem that does not stop reading,
     * such as a place that could not be saved.
     */
    data class Showing(val pages: List<VisiblePage>, val notice: String?) : ReaderView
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
