package app.renkan.reader

import app.renkan.library.storage.PageOrientation

/** A rectangle of an image's stored pixels: [width] × [height] from column [x] and row [y]. */
internal data class StoredRegion(val x: Int, val y: Int, val width: Int, val height: Int)

/** The displayed width of an image stored as [storedWidth] × [storedHeight]. */
internal fun PageOrientation.displayedWidth(storedWidth: Int, storedHeight: Int): Int = if (transposes) storedHeight else storedWidth

/** The displayed height of an image stored as [storedWidth] × [storedHeight]. */
internal fun PageOrientation.displayedHeight(storedWidth: Int, storedHeight: Int): Int = if (transposes) storedWidth else storedHeight

/**
 * The stored pixels that hold the displayed rows from [top] up to but excluding [bottom], across
 * the whole displayed width, of an image stored as [storedWidth] × [storedHeight]. For an
 * orientation that [PageOrientation.transposes], displayed rows are stored columns.
 */
internal fun PageOrientation.storedRegion(top: Int, bottom: Int, storedWidth: Int, storedHeight: Int): StoredRegion = when (this) {
    PageOrientation.Normal, PageOrientation.MirrorHorizontal -> StoredRegion(0, top, storedWidth, bottom - top)
    PageOrientation.Rotate180, PageOrientation.MirrorVertical -> StoredRegion(0, storedHeight - bottom, storedWidth, bottom - top)
    PageOrientation.Transpose, PageOrientation.Rotate90 -> StoredRegion(top, 0, bottom - top, storedHeight)
    PageOrientation.Transverse, PageOrientation.Rotate270 -> StoredRegion(storedWidth - bottom, 0, bottom - top, storedHeight)
}

/**
 * The row-by-row index, in stored pixels [width] × [height], of the pixel this orientation
 * displays at ([x], [y]). Applied to the pixels of a [storedRegion], it gives the displayed band.
 */
internal fun PageOrientation.storedIndex(x: Int, y: Int, width: Int, height: Int): Int = when (this) {
    PageOrientation.Normal -> y * width + x
    PageOrientation.MirrorHorizontal -> y * width + (width - 1 - x)
    PageOrientation.Rotate180 -> (height - 1 - y) * width + (width - 1 - x)
    PageOrientation.MirrorVertical -> (height - 1 - y) * width + x
    PageOrientation.Transpose -> x * width + y
    PageOrientation.Rotate90 -> (height - 1 - x) * width + y
    PageOrientation.Transverse -> (height - 1 - x) * width + (width - 1 - y)
    PageOrientation.Rotate270 -> x * width + (width - 1 - y)
}
