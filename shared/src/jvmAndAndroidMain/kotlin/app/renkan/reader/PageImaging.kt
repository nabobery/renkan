package app.renkan.reader

import androidx.compose.ui.graphics.ImageBitmap
import app.renkan.library.index.CheckedImage
import java.io.Closeable

/** How a platform decodes parts of a page image. Every call blocks, and runs on a decoding thread. */
interface PageImaging {
    /**
     * Opens [bytes], a page that passed the checks of [image], for decoding parts of it as
     * [CheckedImage.orientation] shows them. Opening reads the image's header and never decodes the
     * whole image.
     */
    fun open(bytes: PageBytes, image: CheckedImage): PageDecoder
}

/** One page open for decoding parts of it, until [close]. Calls never overlap. */
interface PageDecoder : Closeable {
    /** The page's width as shown, which is its stored height when its orientation turns it a quarter. */
    val width: Int

    /** The page's height as shown. */
    val height: Int

    /**
     * Bytes for each decoded pixel that exist only while a band is decoded and made ready to draw,
     * beyond the four bytes per pixel of the band that is drawn. Decoding reserves them until the
     * band is ready.
     */
    val extraBytesPerPixel: Int

    /**
     * Decodes the full-width band of rows from [top] up to but excluding [bottom] of the page as
     * shown, keeping every [sample]th pixel in each direction, so the result is about
     * width / [sample] pixels wide and already oriented.
     */
    fun decode(top: Int, bottom: Int, sample: Int): DecodedTile
}

/**
 * A decoded band ready to draw. [dispose] is called once when it is no longer shown, and may free
 * its pixels only where nothing can still draw it.
 */
class DecodedTile(val image: ImageBitmap, val dispose: () -> Unit = {})

/** The width [CheckedImage] is shown at, once its orientation is applied. */
internal val CheckedImage.shownWidth: Int get() = orientation.displayedWidth(width, height)

/** The height [CheckedImage] is shown at, once its orientation is applied. */
internal val CheckedImage.shownHeight: Int get() = orientation.displayedHeight(width, height)

/** What a platform needs to show pages: the process-wide [resources] and its [imaging]. */
class PageReading(val resources: ReaderResources, val imaging: PageImaging)
