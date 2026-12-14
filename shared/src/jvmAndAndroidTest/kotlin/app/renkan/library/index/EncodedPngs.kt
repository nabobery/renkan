package app.renkan.library.index

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * PNG files built from raw scanlines, so tests can damage the image data itself: its filter bytes,
 * its length or the zlib stream around it, with every chunk checksum still correct.
 */
object EncodedPngs {

    val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    /** Bytes per scanline, filter byte included, for [columns] pixels of [bitsPerPixel]. */
    fun scanline(columns: Int, bitsPerPixel: Int): Int = 1 + (columns * bitsPerPixel + 7) / 8

    /** Raw scanlines of a non-interlaced image, each with filter type None and pixels from [pixel]. */
    fun rows(width: Int, height: Int, bitsPerPixel: Int, pixel: (Int, Int) -> Int = { x, y -> (x * 7 + y * 13) and 0xFF }): ByteArray {
        val line = scanline(width, bitsPerPixel)
        val rows = ByteArray(line * height)
        for (y in 0 until height) for (i in 1 until line) rows[y * line + i] = pixel(i, y).toByte()
        return rows
    }

    /** Raw scanlines of an Adam7 interlaced image: those of each pass with pixels, in pass order. */
    fun interlacedRows(width: Int, height: Int, bitsPerPixel: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val passes = listOf(listOf(0, 0, 8, 8), listOf(4, 0, 8, 8), listOf(0, 4, 4, 8), listOf(2, 0, 4, 4), listOf(0, 2, 2, 4), listOf(1, 0, 2, 2), listOf(0, 1, 1, 2))
        for ((x, y, dx, dy) in passes) {
            val columns = if (width > x) (width - x + dx - 1) / dx else 0
            val rows = if (height > y) (height - y + dy - 1) / dy else 0
            if (columns > 0 && rows > 0) output.write(rows(columns, rows, bitsPerPixel))
        }
        return output.toByteArray()
    }

    fun zlib(data: ByteArray, level: Int = 4): ByteArray {
        val deflater = Deflater(level)
        try {
            deflater.setInput(data)
            deflater.finish()
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (!deflater.finished()) output.write(buffer, 0, deflater.deflate(buffer))
            return output.toByteArray()
        } finally {
            deflater.end()
        }
    }

    fun chunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.encodeToByteArray()
        val crc = CRC32().apply { update(typeBytes); update(data) }.value
        return uint32(data.size.toLong()) + typeBytes + data + uint32(crc)
    }

    fun header(width: Int, height: Int, depth: Int, colorType: Int, interlace: Int = 0): ByteArray =
        chunk("IHDR", uint32(width.toLong()) + uint32(height.toLong()) + byteArrayOf(depth.toByte(), colorType.toByte(), 0, 0, interlace.toByte()))

    /**
     * A PNG whose image data is [compressed], split into chunks of [chunkSize] bytes, with
     * [beforeData] chunks between the header and the data.
     */
    fun png(
        width: Int,
        height: Int,
        compressed: ByteArray,
        depth: Int = 8,
        colorType: Int = 2,
        interlace: Int = 0,
        beforeData: List<ByteArray> = emptyList(),
        chunkSize: Int = 16 * 1024,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        output.write(signature)
        output.write(header(width, height, depth, colorType, interlace))
        beforeData.forEach(output::write)
        for (start in compressed.indices step chunkSize) {
            output.write(chunk("IDAT", compressed.copyOfRange(start, minOf(compressed.size, start + chunkSize))))
        }
        if (compressed.isEmpty()) output.write(chunk("IDAT", ByteArray(0)))
        output.write(chunk("IEND", ByteArray(0)))
        return output.toByteArray()
    }

    /** An 8-bit RGB PNG of [width] × [height] with valid image data. */
    fun rgb(width: Int, height: Int): ByteArray = png(width, height, zlib(rows(width, height, 24)))

    fun uint32(value: Long): ByteArray = ByteArray(4) { (value shr (24 - 8 * it) and 0xFF).toByte() }
}
