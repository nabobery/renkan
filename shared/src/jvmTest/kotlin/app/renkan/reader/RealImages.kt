package app.renkan.reader

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import javax.imageio.ImageIO
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/** Decodable images whose rows are bands of solid colour, written a row at a time so even a very tall one never exists as a raster. */
object RealImages {

    /** The colour of band [index]: distinct for neighbouring bands, as 0xRRGGBB. */
    fun bandColor(index: Int): Int = ((index * 67 + 40) % 256 shl 16) or ((index * 151 + 90) % 256 shl 8) or ((index * 29 + 160) % 256)

    /** An 8-bit RGB PNG [width] × [height] whose rows from k × [band] on have [bandColor] (k + [first]). */
    fun stripedPng(width: Int, height: Int, band: Int = 1000, first: Int = 0): ByteArray {
        val output = ByteArrayOutputStream()
        val data = DataOutputStream(output)
        data.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
        chunk(data, "IHDR", ByteArrayOutputStream().also { header ->
            DataOutputStream(header).apply {
                writeInt(width)
                writeInt(height)
                write(byteArrayOf(8, 2, 0, 0, 0))
            }
        }.toByteArray())
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed, Deflater(Deflater.BEST_SPEED)).use { deflate ->
            val row = ByteArray(1 + width * 3)
            var rowColor = -1
            for (y in 0 until height) {
                val color = bandColor(first + y / band)
                if (color != rowColor) {
                    rowColor = color
                    for (x in 0 until width) {
                        row[1 + x * 3] = (color shr 16).toByte()
                        row[2 + x * 3] = (color shr 8).toByte()
                        row[3 + x * 3] = color.toByte()
                    }
                }
                deflate.write(row)
            }
        }
        chunk(data, "IDAT", compressed.toByteArray())
        chunk(data, "IEND", ByteArray(0))
        return output.toByteArray()
    }

    /** A baseline JPEG of one [color]. */
    fun solidJpeg(width: Int, height: Int, color: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.color = java.awt.Color(color)
        graphics.fillRect(0, 0, width, height)
        graphics.dispose()
        return ByteArrayOutputStream().also { check(ImageIO.write(image, "jpeg", it)) }.toByteArray()
    }

    /** A lossy WebP of [image] at quality 90. An image with transparency gets an alpha channel. */
    fun webp(image: BufferedImage): ByteArray {
        val pixels = ByteArray(image.width * image.height * 4)
        var at = 0
        for (y in 0 until image.height) for (argb in image.getRGB(0, y, image.width, 1, null, 0, image.width)) {
            for (shift in 0..24 step 8) pixels[at++] = (argb shr shift).toByte()
        }
        val info = ImageInfo(image.width, image.height, ColorType.BGRA_8888, if (image.colorModel.hasAlpha()) ColorAlphaType.UNPREMUL else ColorAlphaType.OPAQUE, ColorSpace.sRGB)
        return Image.makeRaster(info, pixels, info.minRowBytes).use { it.encodeToData(EncodedImageFormat.WEBP, 90)!!.use { data -> data.bytes } }
    }

    /** A WebP like [stripedPng], which WebP limits to a height of 16,383. */
    fun stripedWebp(width: Int, height: Int, band: Int = 1000, first: Int = 0): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        for (index in 0..(height - 1) / band) {
            graphics.color = java.awt.Color(bandColor(first + index))
            graphics.fillRect(0, index * band, width, band)
        }
        graphics.dispose()
        return webp(image)
    }

    /**
     * [webp] without the last bytes of its image data, of which the part [kept] remains, and with
     * the sizes in its headers made to match, so only decoding can tell that something is missing.
     */
    fun shortened(webp: ByteArray, kept: Double): ByteArray {
        var image = 12
        fun size(at: Int) = (0..3).sumOf { (webp[at + 4 + it].toInt() and 0xFF) shl 8 * it }
        while (webp.decodeToString(image, image + 3) != "VP8" || webp[image + 3] == 'X'.code.toByte()) image += 8 + (size(image) + 1 and 1.inv())
        val size = (size(image) * kept).toInt() and 1.inv()
        val result = webp.copyOf(image + 8 + size)
        for (index in 0..3) {
            result[image + 4 + index] = (size shr 8 * index).toByte()
            result[4 + index] = (result.size - 8 shr 8 * index).toByte()
        }
        return result
    }

    /** The colour at ([x], [y]) of [image] as 0xRRGGBB. */
    fun ImageBitmap.colorAt(x: Int, y: Int): Int {
        val color = toPixelMap(x, y, 1, 1)[0, 0]
        return ((color.red * 255 + 0.5f).toInt() shl 16) or ((color.green * 255 + 0.5f).toInt() shl 8) or (color.blue * 255 + 0.5f).toInt()
    }

    /** Whether each channel of [a] and [b] differs by at most [tolerance]. */
    fun close(a: Int, b: Int, tolerance: Int = 6): Boolean =
        (0..2).all { shift -> kotlin.math.abs((a shr (shift * 8) and 0xff) - (b shr (shift * 8) and 0xff)) <= tolerance }

    private fun chunk(output: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.encodeToByteArray()
        output.writeInt(data.size)
        output.write(typeBytes)
        output.write(data)
        output.writeInt(CRC32().apply { update(typeBytes); update(data) }.value.toInt())
    }
}
