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
