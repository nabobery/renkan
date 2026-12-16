package app.renkan.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Build
import androidx.compose.ui.graphics.asImageBitmap
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import app.renkan.library.storage.PageOrientation
import java.io.IOException
import java.nio.file.Files

/**
 * Decodes bands of PNG and JPEG pages with [BitmapRegionDecoder], which keeps only each band's pixels for PNG
 * and baseline JPEG pages. Bands are left to the garbage collector rather than recycled, because
 * a frame being drawn may still hold one.
 *
 * A page whose orientation is not upright decodes the stored pixels that hold a band, then copies
 * them oriented into the bitmap that is drawn and recycles the decoded ones, which nothing else
 * holds. [WebpDecoder] decodes bands of WebP pages.
 */
class AndroidPageImaging : PageImaging {

    override fun open(bytes: PageBytes, image: CheckedImage): PageDecoder {
        if (image.format == ImageFormat.WebP) return WebpDecoder(bytes, image)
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

    /**
     * Decodes bands of a WebP page, opening the platform's decoder for each one, because that
     * decoder keeps a copy of the whole file while it is open.
     *
     * The decoder fills rows it found no data for and reports success. Where the data ends before
     * the last rows of the page, it returns nothing for them, so those are decoded once for every
     * [PageBytes], before any band counts.
     */
    private inner class WebpDecoder(private val bytes: PageBytes, private val image: CheckedImage) : PageDecoder {
        private val orientation = image.orientation
        override val width: Int = orientation.displayedWidth(image.width, image.height)
        override val height: Int = orientation.displayedHeight(image.width, image.height)

        // A band that is turned, or starts on an odd row or column, is decoded, then copied.
        override val extraBytesPerPixel: Int = ORIENTED_COPY_BYTES_PER_PIXEL

        // The decoder's copy, and the array a file is read into for it.
        override val extraBytesPerDecode: Long = bytes.size * (if (bytes is PageBytes.InFile) 2 else 1)

        override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
            val file = when (bytes) {
                is PageBytes.InMemory -> bytes.bytes
                is PageBytes.InFile -> Files.readAllBytes(bytes.path)
            }
            val decoder = newDecoder(file) ?: throw IOException("The page cannot be decoded.")
            try {
                if (decoder.width != image.width || decoder.height != image.height) throw IOException("The page decodes to another size than it records.")
                if (!bytes.decodedToTheEnd) {
                    val lastRows = Rect(0, (image.height - 1).evenBelow(), minOf(2, image.width), image.height)
                    decoder.decode(lastRows, sample = 1).recycle()
                    bytes.decodedToTheEnd = true
                }
                return DecodedTile(decoder.band(orientation.storedRegion(top, bottom, image.width, image.height), sample).asImageBitmap())
            } finally {
                decoder.recycle()
            }
        }

        /**
         * Decodes [region] of the stored pixels as shown. The decoder starts only on even rows and
         * columns. A row or column decoded too many is cut off again at full size. A reduced band
         * starts up to one stored pixel early instead, which is at most half of one of its own.
         */
        private fun BitmapRegionDecoder.band(region: StoredRegion, sample: Int): Bitmap {
            val left = region.x.evenBelow()
            val top = region.y.evenBelow()
            val exact = sample == 1
            val stored = decode(
                Rect(left, top, (if (exact) region.x else left) + region.width, (if (exact) region.y else top) + region.height),
                sample,
            )
            val cutLeft = if (exact) region.x - left else 0
            val cutTop = if (exact) region.y - top else 0
            if (orientation == PageOrientation.Normal && cutLeft == 0 && cutTop == 0) return stored
            return try {
                Bitmap.createBitmap(stored, cutLeft, cutTop, stored.width - cutLeft, stored.height - cutTop, orientation.matrix(), false)
            } finally {
                stored.recycle()
            }
        }

        private fun BitmapRegionDecoder.decode(region: Rect, sample: Int): Bitmap {
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            return decodeRegion(region, options) ?: throw IOException("The page cannot be decoded.")
        }

        private fun Int.evenBelow(): Int = this and 1.inv()

        override fun close() = Unit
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
