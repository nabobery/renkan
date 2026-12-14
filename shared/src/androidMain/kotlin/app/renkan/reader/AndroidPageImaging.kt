package app.renkan.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Build
import androidx.compose.ui.graphics.asImageBitmap
import app.renkan.library.index.CheckedImage
import app.renkan.library.storage.PageOrientation
import java.io.IOException

/**
 * Decodes bands of pages with [BitmapRegionDecoder], which keeps only each band's pixels for PNG
 * and baseline JPEG pages. Bands are left to the garbage collector rather than recycled, because
 * a frame being drawn may still hold one.
 *
 * A page whose orientation is not upright decodes the stored pixels that hold a band, then copies
 * them oriented into the bitmap that is drawn and recycles the decoded ones, which nothing else
 * holds.
 */
class AndroidPageImaging : PageImaging {

    override fun open(bytes: PageBytes, image: CheckedImage): PageDecoder {
        val decoder = when (bytes) {
            is PageBytes.InMemory -> newDecoder(bytes.bytes)
            is PageBytes.InFile -> newDecoder(bytes.path.toString())
        } ?: throw IOException("The page cannot be decoded.")
        return RegionDecoder(decoder, image.orientation)
    }

    private fun newDecoder(bytes: ByteArray): BitmapRegionDecoder? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
        }

    private fun newDecoder(path: String): BitmapRegionDecoder? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(path)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(path, false)
        }

    private class RegionDecoder(private val decoder: BitmapRegionDecoder, private val orientation: PageOrientation) : PageDecoder {
        override val width: Int = orientation.displayedWidth(decoder.width, decoder.height)
        override val height: Int = orientation.displayedHeight(decoder.width, decoder.height)

        // An upright band is decoded straight into the bitmap that is drawn; any other is decoded, then copied.
        override val extraBytesPerPixel: Int = if (orientation == PageOrientation.Normal) 0 else ORIENTED_COPY_BYTES_PER_PIXEL

        override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val region = orientation.storedRegion(top, bottom, decoder.width, decoder.height)
            val stored = decoder.decodeRegion(Rect(region.x, region.y, region.x + region.width, region.y + region.height), options)
                ?: throw IOException("The page cannot be decoded.")
            if (orientation == PageOrientation.Normal) return DecodedTile(stored.asImageBitmap())
            val band = try {
                Bitmap.createBitmap(stored, 0, 0, stored.width, stored.height, orientation.matrix(), false)
            } finally {
                stored.recycle()
            }
            return DecodedTile(band.asImageBitmap())
        }

        override fun close() = decoder.recycle()
    }

    private companion object {
        /** The stored band an oriented band is copied from. */
        const val ORIENTED_COPY_BYTES_PER_PIXEL = 4

        /** Turns stored pixels into the pixels this orientation shows; drawing places the result at the origin. */
        fun PageOrientation.matrix(): Matrix = Matrix().apply {
            when (this@matrix) {
                PageOrientation.Normal -> Unit
                PageOrientation.MirrorHorizontal -> setScale(-1f, 1f)
                PageOrientation.Rotate180 -> setRotate(180f)
                PageOrientation.MirrorVertical -> setScale(1f, -1f)
                PageOrientation.Transpose -> { setRotate(90f); postScale(-1f, 1f) }
                PageOrientation.Rotate90 -> setRotate(90f)
                PageOrientation.Transverse -> { setRotate(-90f); postScale(-1f, 1f) }
                PageOrientation.Rotate270 -> setRotate(-90f)
            }
        }
    }
}
