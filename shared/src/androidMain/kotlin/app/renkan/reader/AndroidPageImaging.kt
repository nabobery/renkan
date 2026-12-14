package app.renkan.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import androidx.compose.ui.graphics.asImageBitmap
import app.renkan.library.index.CheckedImage
import java.io.IOException

/**
 * Decodes bands of pages with [BitmapRegionDecoder], which keeps only each band's pixels for PNG
 * and baseline JPEG pages. Bands are left to the garbage collector rather than recycled, because
 * a frame being drawn may still hold one.
 */
class AndroidPageImaging : PageImaging {

    override fun open(bytes: PageBytes, image: CheckedImage): PageDecoder {
        val decoder = when (bytes) {
            is PageBytes.InMemory -> newDecoder(bytes.bytes)
            is PageBytes.InFile -> newDecoder(bytes.path.toString())
        } ?: throw IOException("The page cannot be decoded.")
        return RegionDecoder(decoder)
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

    private class RegionDecoder(private val decoder: BitmapRegionDecoder) : PageDecoder {
        override val width: Int = decoder.width
        override val height: Int = decoder.height

        // The decoder writes the band's pixels straight into the bitmap that is drawn.
        override val extraBytesPerPixel: Int = 0

        override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val band = decoder.decodeRegion(Rect(0, top, width, bottom), options) ?: throw IOException("The page cannot be decoded.")
            return DecodedTile(band.asImageBitmap())
        }

        override fun close() = decoder.recycle()
    }
}
