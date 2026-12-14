package app.renkan.library.index

import app.renkan.library.index.EncodedPngs.chunk
import app.renkan.library.index.EncodedPngs.header
import app.renkan.library.index.EncodedPngs.interlacedRows
import app.renkan.library.index.EncodedPngs.png
import app.renkan.library.index.EncodedPngs.rows
import app.renkan.library.index.EncodedPngs.scanline
import app.renkan.library.index.EncodedPngs.signature
import app.renkan.library.index.EncodedPngs.zlib
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The image data of a PNG is checked in one streaming pass, whatever a decoder would make of it. */
class PngStreamCheckTest {

    private val width = 120
    private val height = 300
    private val line = scanline(width, 24)
    private val clean = rows(width, height, 24)

    /** Runs the check over [bytes] in pieces of [piece] bytes, as reads deliver them. */
    private fun problem(
        bytes: ByteArray,
        piece: Int = 4096,
        limits: ChapterIndexLimits = ChapterIndexLimits(),
        checkpoint: () -> Unit = {},
    ): String? = PngStreamCheck(limits, checkpoint).use { check ->
        for (start in bytes.indices step piece) check.update(bytes, start, minOf(piece, bytes.size - start))
        check.problem()
    }

    private fun withFilter(row: Int, filter: Int) = clean.copyOf().also { it[row * line] = filter.toByte() }

    @Test
    fun completeImageDataPassesWhicheverWayTheBytesArrive() {
        val file = png(width, height, zlib(clean), chunkSize = 1000)

        assertNull(problem(file))
        assertNull(problem(file, piece = 1))
        assertNull(problem(file, piece = file.size))
    }

    @Test
    fun streamMissingTheLastRowsFails() {
        assertNotNull(problem(png(width, height, zlib(clean.copyOf(clean.size - line * 30)))))
    }

    @Test
    fun streamWithOneRowTooManyFails() {
        assertNotNull(problem(png(width, height, zlib(clean + ByteArray(line)))))
    }

    @Test
    fun secondZlibStreamAfterTheImageDataFails() {
        assertNotNull(problem(png(width, height, zlib(clean) + zlib("ignored".encodeToByteArray()))))
    }

    @Test
    fun anyBytesAfterTheZlibStreamFailEvenInALaterChunk() {
        val data = zlib(clean)
        val file = png(width, height, ByteArray(0), beforeData = listOf(chunk("IDAT", data), chunk("IDAT", byteArrayOf(0))))

        assertNotNull(problem(file))
    }

    @Test
    fun zeroPaddingAfterTheStreamInItsLastImageDataChunkIsAllowedWhereverReadsSplitIt() {
        for (padding in listOf(1, 2, 7)) {
            val file = png(width, height, zlib(clean) + ByteArray(padding))
            for (piece in listOf(1, 3, 4096, file.size)) assertNull(problem(file, piece = piece), "$padding bytes in pieces of $piece")
        }
    }

    @Test
    fun paddingWithAnyOtherByteFails() {
        val file = png(width, height, zlib(clean) + byteArrayOf(0, 0, 1, 0))
        for (piece in listOf(1, 4096)) assertNotNull(problem(file, piece = piece), "pieces of $piece")
    }

    @Test
    fun emptyImageDataChunksAroundTheStreamAndBytesAfterTheEndAreAllowed() {
        val data = zlib(clean)
        val empty = chunk("IDAT", ByteArray(0))
        val file = signature + header(width, height, 8, 2) + empty + chunk("IDAT", data) + empty + chunk("IEND", ByteArray(0)) + "trailer".encodeToByteArray()

        assertNull(problem(file))
    }

    @Test
    fun invalidFilterTypeFailsInTheFirstMiddleOrLastRow() {
        for (row in listOf(0, height / 2, height - 1)) {
            assertNotNull(problem(png(width, height, zlib(withFilter(row, 5)))), "row $row")
        }
        assertNull(problem(png(width, height, zlib(withFilter(height - 1, 4)))))
    }

    @Test
    fun paletteImageNeedsItsPaletteBeforeTheData() {
        val indexes = zlib(rows(width, height, 8) { _, _ -> 0 })
        val palette = chunk("PLTE", byteArrayOf(-32, 32, 32))

        assertNotNull(problem(png(width, height, indexes, colorType = 3)))
        assertNull(problem(png(width, height, indexes, colorType = 3, beforeData = listOf(palette))))
    }

    @Test
    fun interlacedImageCountsTheScanlinesOfEachPass() {
        for ((w, h) in listOf(width to height, 1 to 1, 3 to 2, 9 to 1, 1 to 9, 33 to 17)) {
            val raw = interlacedRows(w, h, 24)
            assertNull(problem(png(w, h, zlib(raw), interlace = 1)), "$w × $h")
            assertNotNull(problem(png(w, h, zlib(raw.copyOf(raw.size - 1)), interlace = 1)), "$w × $h short")
            assertNotNull(problem(png(w, h, zlib(raw + byteArrayOf(0)), interlace = 1)), "$w × $h long")
        }
        // A non-interlaced image's data has another length.
        assertNotNull(problem(png(width, height, zlib(clean), interlace = 1)))
    }

    @Test
    fun interlacedImageWithABadFilterInALatePassFails() {
        val raw = interlacedRows(width, height, 24)
        val lastPassLine = scanline(width, 24)
        val damaged = raw.copyOf().also { it[raw.size - lastPassLine] = 7 }

        assertNotNull(problem(png(width, height, zlib(damaged), interlace = 1)))
    }

    @Test
    fun subBytePixelsAndSixteenBitSamplesHaveTheirOwnScanlineLengths() {
        assertNull(problem(png(10, 7, zlib(rows(10, 7, 1)), depth = 1, colorType = 0)))
        assertNull(problem(png(10, 7, zlib(rows(10, 7, 64)), depth = 16, colorType = 6)))
        assertNotNull(problem(png(10, 7, zlib(rows(10, 7, 8)), depth = 1, colorType = 0)))
    }

    @Test
    fun damagedChecksumsAndTruncationFail() {
        val data = zlib(clean)
        val badAdler = data.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        val file = png(width, height, data)
        val badCrc = file.copyOf().also { it[it.size - 20] = (it[it.size - 20] + 1).toByte() }

        assertNotNull(problem(png(width, height, badAdler)))
        assertNotNull(problem(badCrc))
        assertNotNull(problem(file.copyOf(file.size - 12)), "no end chunk")
        assertNotNull(problem(png(width, height, data.copyOf(data.size - 4))), "no Adler-32")
    }

    @Test
    fun presetDictionaryFails() {
        val withDictionary = byteArrayOf(0x78, 0xBB.toByte(), 0, 0, 0, 1) + zlib(clean).drop(2)

        assertNotNull(problem(png(width, height, withDictionary)))
    }

    @Test
    fun imageBeyondTheConfiguredLimitsFailsBeforeAnyDataIsInflated() {
        val file = png(width, height, zlib(clean))
        val inflating = { error("Image data was inflated.") }

        assertNotNull(problem(file, limits = ChapterIndexLimits(maxImageSide = width - 1), checkpoint = inflating))
        assertNotNull(problem(file, limits = ChapterIndexLimits(maxImagePixels = width.toLong() * height - 1), checkpoint = inflating))
        assertNull(problem(file, limits = ChapterIndexLimits(maxImageSide = height, maxImagePixels = width.toLong() * height)))
    }

    @Test
    fun cancellationIsCheckedWhileOneReadInflates() {
        val file = png(width, height, zlib(clean), chunkSize = Int.MAX_VALUE)
        val checks = AtomicInteger()
        assertNull(problem(file, piece = file.size, checkpoint = { checks.incrementAndGet() }))
        assertTrue(checks.get() > 1, "Inflating one read was checked ${checks.get()} times.")

        val beforeStopping = AtomicInteger(1)
        assertFailsWith<CancellationException> {
            problem(file, piece = file.size, checkpoint = { if (beforeStopping.getAndDecrement() == 0) throw CancellationException("Stopped.") })
        }
    }

    @Test
    fun otherFilesAreLeftToOtherChecks() {
        PngStreamCheck().use { check ->
            val jpeg = byteArrayOf(-1, -40, -1, -39)
            check.update(jpeg, 0, jpeg.size)
            assertFalse(check.checksPng)
            assertNull(check.problem())
        }
    }

    @Test
    fun tallStripFromTheDecoderTrialsIsCheckedWithoutHoldingItsRows() {
        val stripWidth = 1200
        val stripHeight = 30_000
        val stripLine = scanline(stripWidth, 24)
        val compressed = java.io.ByteArrayOutputStream()
        val deflater = java.util.zip.DeflaterOutputStream(compressed, java.util.zip.Deflater(1))
        val row = ByteArray(stripLine)
        for (y in 0 until stripHeight) {
            row[0] = if (y == 29_999) 5 else 0
            deflater.write(row)
        }
        deflater.close()
        val damaged = png(stripWidth, stripHeight, compressed.toByteArray())

        assertEquals("A scanline has an invalid filter type.", problem(damaged, piece = 64 * 1024))
    }
}
