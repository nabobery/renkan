package app.renkan.reader

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import app.renkan.library.index.TestWebps
import app.renkan.library.storage.PageOrientation
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import org.jetbrains.skia.ColorAlphaType
import kotlin.test.assertEquals

/** The desktop decoder shows a page the way its orientation says, whatever part of it is decoded. */
class DesktopOrientationTest {

    private val storedWidth = 7
    private val storedHeight = 5

    /** A distinct colour, with its own transparency, for each stored pixel. */
    private fun stored(x: Int, y: Int): Int = ((0x30 + x * 20 + y * 3) shl 24) or ((x * 36) shl 16) or ((y * 50) shl 8) or (100 + x + y * 7)

    /** The same pixels in every format that keeps them exactly. */
    private val files: Map<ImageFormat, ByteArray> = run {
        val image = BufferedImage(storedWidth, storedHeight, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until storedHeight) for (x in 0 until storedWidth) image.setRGB(x, y, stored(x, y))
        mapOf(
            ImageFormat.Png to ByteArrayOutputStream().also { check(ImageIO.write(image, "png", it)) }.toByteArray(),
            ImageFormat.WebP to TestWebps.exact(storedWidth, storedHeight, ::stored),
        )
    }

    /** The stored pixels shown at the top-left, top-right and bottom-left corners, as the EXIF specification describes each orientation. */
    private fun corners(orientation: PageOrientation): List<Pair<Int, Int>> {
        val right = storedWidth - 1
        val bottom = storedHeight - 1
        return when (orientation) {
            PageOrientation.Normal -> listOf(0 to 0, right to 0, 0 to bottom)
            PageOrientation.MirrorHorizontal -> listOf(right to 0, 0 to 0, right to bottom)
            PageOrientation.Rotate180 -> listOf(right to bottom, 0 to bottom, right to 0)
            PageOrientation.MirrorVertical -> listOf(0 to bottom, right to bottom, 0 to 0)
            PageOrientation.Transpose -> listOf(0 to 0, 0 to bottom, right to 0)
            PageOrientation.Rotate90 -> listOf(0 to bottom, 0 to 0, right to bottom)
            PageOrientation.Transverse -> listOf(right to bottom, right to 0, 0 to bottom)
            PageOrientation.Rotate270 -> listOf(right to 0, right to bottom, 0 to 0)
        }
    }

    /** The stored pixel shown at ([x], [y]) on a page [width] × [height] as shown, found between its corners. */
    private fun expected(orientation: PageOrientation, x: Int, y: Int, width: Int, height: Int): Int {
        val (topLeft, topRight, bottomLeft) = corners(orientation)
        val storedX = topLeft.first + x * (topRight.first - topLeft.first) / (width - 1) + y * (bottomLeft.first - topLeft.first) / (height - 1)
        val storedY = topLeft.second + x * (topRight.second - topLeft.second) / (width - 1) + y * (bottomLeft.second - topLeft.second) / (height - 1)
        return stored(storedX, storedY)
    }

    private fun ImageBitmap.pixels(): IntArray = IntArray(width * height).also { readPixels(it) }

    private fun <T> decoder(orientation: PageOrientation, format: ImageFormat, block: (PageDecoder) -> T): T {
        val budget = ResourceBudget(1L shl 20)
        val file = files.getValue(format)
        val bytes = PageBytes.InMemory(file, budget.tryReserve(file.size.toLong())!!)
        try {
            return DesktopPageImaging().open(bytes, CheckedImage(format, storedWidth, storedHeight, file.size.toLong(), 0, orientation)).use(block)
        } finally {
            bytes.close()
        }
    }

    @Test
    fun everyOrientationShowsEachPixelWhereItBelongsWithItsTransparency() {
        for (format in files.keys) for (orientation in PageOrientation.entries) {
            val transposed = orientation == PageOrientation.Transpose || orientation == PageOrientation.Rotate90 ||
                orientation == PageOrientation.Transverse || orientation == PageOrientation.Rotate270
            val width = if (transposed) storedHeight else storedWidth
            val height = if (transposed) storedWidth else storedHeight

            decoder(orientation, format) { decoder ->
                assertEquals(width to height, decoder.width to decoder.height, "$format $orientation")
                val whole = decoder.decode(0, height, 1).image
                assertEquals(width to height, whole.width to whole.height, "$orientation")
                val pixels = whole.pixels()
                for (y in 0 until height) for (x in 0 until width) {
                    assertEquals(expected(orientation, x, y, width, height).toUInt().toString(16), pixels[y * width + x].toUInt().toString(16), "$format $orientation at ($x, $y)")
                }

                for ((top, bottom) in listOf(0 to 2, 2 to 3, height - 2 to height)) {
                    val band = decoder.decode(top, bottom, 1).image
                    assertEquals(width to bottom - top, band.width to band.height, "$orientation rows $top to $bottom")
                    val bandPixels = band.pixels()
                    for (y in top until bottom) for (x in 0 until width) {
                        assertEquals(expected(orientation, x, y, width, height), bandPixels[(y - top) * width + x], "$format $orientation band $top to $bottom at ($x, $y)")
                    }
                }
            }
        }
    }

    @Test
    fun reducedBandsKeepTheShownSizeAndCorners() {
        for (format in files.keys) for (orientation in PageOrientation.entries) {
            decoder(orientation, format) { decoder ->
                val band = decoder.decode(0, decoder.height, 2).image
                assertEquals((decoder.width + 1) / 2 to (decoder.height + 1) / 2, band.width to band.height, "$orientation")
                assertEquals(expected(orientation, 0, 0, decoder.width, decoder.height), band.pixels()[0], "$orientation")
            }
        }
    }

    @Test
    fun orientingABandNeedsNoMoreWorkingMemory() {
        for (format in files.keys) {
            val upright = decoder(PageOrientation.Normal, format) { it.extraBytesPerPixel }
            for (orientation in PageOrientation.entries) assertEquals(upright, decoder(orientation, format) { it.extraBytesPerPixel }, "$format $orientation")
        }
    }

    @Test
    fun aBandIsOneTightlyPackedUnpremultipliedBitmapOfItsShownSize() {
        for (format in files.keys) for (orientation in listOf(PageOrientation.Normal, PageOrientation.Rotate90)) {
            decoder(orientation, format) { decoder ->
                val bitmap = decoder.decode(1, 3, 1).image.asSkiaBitmap()
                assertEquals(decoder.width to 2, bitmap.width to bitmap.height, "$orientation")
                assertEquals(decoder.width * 4, bitmap.rowBytes, "$orientation")
                assertEquals(ColorAlphaType.UNPREMUL, bitmap.imageInfo.colorAlphaType, "$orientation")
            }
        }
    }
}
