package app.renkan.library.index

import app.renkan.library.index.ImageFormat.Jpeg
import app.renkan.library.index.ImageFormat.Png
import app.renkan.library.index.TestImages.bytes
import app.renkan.library.index.TestImages.exif
import app.renkan.library.index.TestImages.jpegWith
import app.renkan.library.index.TestImages.chunk
import app.renkan.library.index.TestImages.ihdr
import app.renkan.library.index.TestImages.jpeg
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestImages.pngOf
import app.renkan.library.index.TestImages.segment
import app.renkan.library.index.TestImages.sof
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageFailure.DamagedImage
import app.renkan.library.storage.PageFailure.ImageTooLarge
import app.renkan.library.storage.PageFailure.UnsupportedFormat
import app.renkan.library.storage.PageOrientation
import kotlin.test.Test
import kotlin.test.assertEquals

class PageImageCheckTest {

    private val limits = ChapterIndexLimits()

    private fun check(file: ByteArray, limits: ChapterIndexLimits = this.limits, pieceSize: Int = file.size): PageImageResult {
        val check = PageImageCheck(limits)
        file.toList().chunked(pieceSize.coerceAtLeast(1)).forEach { piece ->
            val bytes = piece.toByteArray()
            check.update(bytes, 0, bytes.size)
        }
        return check.result()
    }

    private fun failure(file: ByteArray, limits: ChapterIndexLimits = this.limits): PageFailure? =
        (check(file, limits) as? PageImageResult.Failed)?.failure

    @Test
    fun crcMatchesTheStandardCheckValue() {
        assertEquals(0xCBF43926L, Crc32.of("123456789".encodeToByteArray()))
    }

    @Test
    fun completePngReportsItsDimensionsInAnyPieceSize() {
        val file = png(800, 1200)
        for (pieceSize in listOf(1, 3, 8, 13, file.size)) {
            assertEquals(PageImageResult.Valid(Png, 800, 1200), check(file, pieceSize = pieceSize), "pieces of $pieceSize")
        }
        assertEquals(PageImageResult.Valid(Png, 1200, 30_000), check(png(1200, 30_000)))
    }

    @Test
    fun bytesAfterTheLastPngChunkAreIgnored() {
        assertEquals(PageImageResult.Valid(Png, 4, 4), check(png(4, 4) + "trailing".encodeToByteArray()))
    }

    @Test
    fun truncatedOrDamagedPngIsReported() {
        val file = png(800, 1200, label = "x".repeat(100))
        val damaged = listOf(
            "cut in the data" to file.copyOf(60),
            "cut before the end chunk" to file.copyOf(file.size - 12),
            "data chunk with a bad CRC" to file.copyOf().also { it[45] = (it[45] + 1).toByte() },
            "header not first" to pngOf(chunk("IDAT", byteArrayOf(1)), ihdr(4, 4), chunk("IEND", ByteArray(0))),
            "no image data" to pngOf(ihdr(4, 4), chunk("IEND", ByteArray(0))),
            "zero width" to png(0, 4),
            "width beyond the PNG range" to png(0x8000_0000L, 4),
            "short header" to pngOf(chunk("IHDR", ByteArray(12)), chunk("IDAT", byteArrayOf(1)), chunk("IEND", ByteArray(0))),
            "chunk length beyond the PNG range" to pngOf(ihdr(4, 4)) + bytes(0x80, 0, 0, 0) + "IDAT".encodeToByteArray(),
        )
        for ((case, bytes) in damaged) {
            assertEquals(DamagedImage, failure(bytes), case)
        }
    }

    @Test
    fun otherContentIsAnUnsupportedFormat() {
        assertEquals(UnsupportedFormat, failure(ByteArray(0)))
        assertEquals(UnsupportedFormat, failure("This is not an image, only text under a .png name.\n".encodeToByteArray()))
        assertEquals(UnsupportedFormat, failure("GIF89a".encodeToByteArray() + ByteArray(20)))
        assertEquals(UnsupportedFormat, failure(png(4, 4).copyOf(5)), "an incomplete signature is not recognized")
    }

    @Test
    fun dimensionsBeyondTheLimitsAreTooLargeWithoutOverflow() {
        val small = ChapterIndexLimits(maxImageSide = 1000, maxImagePixels = 500_000)
        assertEquals(ImageTooLarge, failure(png(1001, 10), small))
        assertEquals(ImageTooLarge, failure(png(10, 1001), small))
        assertEquals(ImageTooLarge, failure(png(1000, 501), small))
        assertEquals(PageImageResult.Valid(Png, 1000, 500), check(png(1000, 500), small))
        assertEquals(ImageTooLarge, failure(png(0x7FFF_FFFFL, 0x7FFF_FFFFL)))
        assertEquals(ImageTooLarge, failure(png(60_000, 60_000)))
        assertEquals(ImageTooLarge, failure(jpeg(65_535, 65_535)))
        assertEquals(ImageTooLarge, failure(jpeg(1001, 10), small))
    }

    @Test
    fun completeJpegReportsItsDimensionsInAnyPieceSize() {
        val file = jpeg(1200, 800)
        for (pieceSize in listOf(1, 2, 7, file.size)) {
            assertEquals(PageImageResult.Valid(Jpeg, 1200, 800), check(file, pieceSize = pieceSize), "pieces of $pieceSize")
        }
    }

    @Test
    fun jpegScansWithStuffedBytesRestartsAndSeveralScansAreComplete() {
        val stuffedAndRestarts = jpeg(10, 20, scan = bytes(0x01, 0xFF, 0x00, 0x02, 0xFF, 0xD0, 0x03, 0xFF, 0xFF, 0xD7, 0x04))
        assertEquals(PageImageResult.Valid(Jpeg, 10, 20), check(stuffedAndRestarts))

        val progressive = bytes(0xFF, 0xD8) + sof(0xC2, 30, 40) +
            segment(0xDA, byteArrayOf(1, 1, 0, 0, 0, 0)) + bytes(0x11, 0x22) +
            segment(0xC4, ByteArray(20)) +
            segment(0xDA, byteArrayOf(1, 1, 0, 1, 63, 0)) + bytes(0x33) +
            bytes(0xFF, 0xD9)
        assertEquals(PageImageResult.Valid(Jpeg, 30, 40), check(progressive))

        val fillBeforeMarkers = bytes(0xFF, 0xD8, 0xFF) + sof(0xC1, 5, 6) + segment(0xDA, bytes(1, 1, 0, 0, 63, 0)) + bytes(0x12, 0xFF, 0xFF, 0xD9)
        assertEquals(PageImageResult.Valid(Jpeg, 5, 6), check(fillBeforeMarkers))
    }

    @Test
    fun everyJpegScanNeedsEntropyData() {
        val firstScan = segment(0xDA, bytes(1, 1, 0, 0, 0, 0)) + bytes(0x12)
        val laterScan = segment(0xDA, bytes(1, 1, 0, 1, 63, 0))
        fun progressive(vararg scans: ByteArray) = scans.fold(bytes(0xFF, 0xD8) + sof(0xC2, 4, 4)) { file, scan -> file + scan } + bytes(0xFF, 0xD9)
        val damaged = listOf(
            "scan followed by the end marker" to jpeg(4, 4, scan = ByteArray(0)),
            "scan of a restart marker" to jpeg(4, 4, scan = bytes(0xFF, 0xD0)),
            "scan of restart markers and fill bytes" to jpeg(4, 4, scan = bytes(0xFF, 0xD0, 0xFF, 0xFF, 0xD1, 0xFF)),
            "empty first scan" to progressive(laterScan, laterScan + bytes(0x34)),
            "empty last scan" to progressive(firstScan, laterScan),
            "empty scan before a table" to progressive(firstScan, laterScan, segment(0xC4, ByteArray(20)), laterScan + bytes(0x34)),
        )
        assertEquals(damaged.associate { it.first to DamagedImage }, damaged.associate { (case, file) -> case to failure(file) })

        for (pieceSize in listOf(1, 2)) {
            assertEquals(PageImageResult.Valid(Jpeg, 4, 4), check(jpeg(4, 4, scan = bytes(0xFF, 0x00)), pieceSize = pieceSize), "a stuffed 0xFF byte is data")
            assertEquals(PageImageResult.Valid(Jpeg, 4, 4), check(jpeg(4, 4, scan = bytes(0xFF, 0xD0, 0x12)), pieceSize = pieceSize), "data after a restart")
        }
    }

    @Test
    fun pngImageDataMayBeSplitButNotEmpty() {
        val empty = chunk("IDAT", ByteArray(0))
        val end = chunk("IEND", ByteArray(0))
        val damaged = listOf("one empty data chunk" to pngOf(ihdr(4, 4), empty, end), "two empty data chunks" to pngOf(ihdr(4, 4), empty, empty, end))
        assertEquals(damaged.associate { it.first to DamagedImage }, damaged.associate { (case, file) -> case to failure(file) })
        assertEquals(PageImageResult.Valid(Png, 4, 4), check(pngOf(ihdr(4, 4), empty, chunk("IDAT", byteArrayOf(1)), empty, end)))
    }

    @Test
    fun jpegWithThreeComponentsInOneOrSeveralScansIsComplete() {
        val frame = byteArrayOf(8) + bytes(0, 40, 0, 30) + bytes(3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1)
        val interleaved = bytes(0xFF, 0xD8) + segment(0xC0, frame) +
            segment(0xDA, bytes(3, 1, 0, 2, 0x11, 3, 0x11, 0, 63, 0)) + bytes(0x12) + bytes(0xFF, 0xD9)
        assertEquals(PageImageResult.Valid(Jpeg, 30, 40), check(interleaved))

        val progressive = bytes(0xFF, 0xD8) + segment(0xC2, frame) +
            segment(0xDA, bytes(3, 1, 0, 2, 0, 3, 0, 0, 0, 1)) + bytes(0x12) +
            segment(0xDA, bytes(1, 1, 0, 1, 63, 1)) + bytes(0x34) +
            segment(0xDA, bytes(1, 2, 0, 1, 63, 1)) + bytes(0x56) +
            segment(0xDA, bytes(1, 3, 0, 1, 63, 1)) + bytes(0x78) +
            segment(0xDA, bytes(3, 1, 0, 2, 0, 3, 0, 0, 0, 0x10)) + bytes(0x9A) + bytes(0xFF, 0xD9)
        assertEquals(PageImageResult.Valid(Jpeg, 30, 40), check(progressive))
    }

    @Test
    fun jpegFrameAndScanHeadersMustMatchTheirLengthsAndComponents() {
        val scan = segment(0xDA, bytes(1, 1, 0, 0, 63, 0)) + bytes(0x12)
        fun file(vararg segments: ByteArray) = segments.fold(bytes(0xFF, 0xD8)) { file, segment -> file + segment } + bytes(0xFF, 0xD9)
        val damaged = listOf(
            "frame without components" to file(segment(0xC0, byteArrayOf(8) + bytes(0, 4, 0, 4, 0)), scan),
            "frame longer than its components" to file(segment(0xC0, byteArrayOf(8) + bytes(0, 4, 0, 4, 1, 1, 0x11, 0, 0)), scan),
            "frame shorter than its components" to file(segment(0xC0, byteArrayOf(8) + bytes(0, 4, 0, 4, 3, 1, 0x11, 0)), scan),
            "scan without its component count" to file(sof(0xC0, 4, 4), segment(0xDA, ByteArray(0))),
            "scan without components" to file(sof(0xC0, 4, 4), segment(0xDA, bytes(0, 0, 63, 0))),
            "scan longer than its components" to file(sof(0xC0, 4, 4), segment(0xDA, bytes(1, 1, 0, 0, 63, 0, 0))),
            "scan shorter than its components" to file(sof(0xC0, 4, 4), segment(0xDA, bytes(2, 1, 0, 0, 63, 0))),
            "scan with more components than the frame" to file(sof(0xC0, 4, 4), segment(0xDA, bytes(2, 1, 0, 2, 0, 0, 63, 0))),
            "scan with five components" to file(
                segment(0xC0, byteArrayOf(8) + bytes(0, 4, 0, 4, 5) + (1..5).flatMap { listOf(it.toByte(), 0x11, 0) }.toByteArray()),
                segment(0xDA, bytes(5, 1, 0, 2, 0, 3, 0, 4, 0, 5, 0, 0, 63, 0)),
            ),
        )
        assertEquals(damaged.associate { it.first to DamagedImage }, damaged.associate { (case, file) -> case to failure(file) })
    }

    @Test
    fun jpegWithASecondFrameIsUnsupported() {
        val scan = segment(0xDA, bytes(1, 1, 0, 0, 63, 0)) + bytes(0x12)
        val cases = listOf(
            "second frame before the scan" to bytes(0xFF, 0xD8) + sof(0xC0, 4, 4) + sof(0xC0, 8, 8) + scan + bytes(0xFF, 0xD9),
            "second frame after the scan" to bytes(0xFF, 0xD8) + sof(0xC0, 4, 4) + scan + sof(0xC2, 8, 8) + scan + bytes(0xFF, 0xD9),
        )
        assertEquals(cases.associate { it.first to UnsupportedFormat }, cases.associate { (case, file) -> case to failure(file) })
    }

    @Test
    fun truncatedOrDamagedJpegIsReported() {
        val file = jpeg(1200, 800)
        val damaged = listOf(
            "no end marker" to file.copyOf(file.size - 2),
            "cut in the frame header" to file.copyOf(30),
            "only the start marker" to bytes(0xFF, 0xD8),
            "scan before frame" to bytes(0xFF, 0xD8) + segment(0xDA, ByteArray(6)) + bytes(0xFF, 0xD9),
            "end before scan" to bytes(0xFF, 0xD8) + sof(0xC0, 4, 4) + bytes(0xFF, 0xD9),
            "zero height" to jpeg(4, 0),
            "segment length below two" to bytes(0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x01),
            "missing marker prefix" to bytes(0xFF, 0xD8, 0x12, 0x34),
            "second start marker" to bytes(0xFF, 0xD8, 0xFF, 0xD8),
        )
        for ((case, bytes) in damaged) {
            assertEquals(DamagedImage, failure(bytes), case)
        }
    }

    @Test
    fun updatesAfterAFailureAreIgnored() {
        val check = PageImageCheck(limits)
        val text = "plain text".encodeToByteArray()
        check.update(text, 0, text.size)
        val image = png(4, 4)
        check.update(image, 0, image.size)
        assertEquals(PageImageResult.Failed(UnsupportedFormat), check.result())
    }

    @Test
    fun jpegReportsItsExifOrientationInEitherByteOrderAndAnyPieceSize() {
        for (value in 1..8) {
            for (littleEndian in listOf(false, true)) {
                val file = jpegWith(30, 40, exif(value, littleEndian))
                for (pieceSize in listOf(1, 7, file.size)) {
                    assertEquals(
                        PageImageResult.Valid(Jpeg, 30, 40, PageOrientation.entries[value - 1]),
                        check(file, pieceSize = pieceSize),
                        "value $value, little endian $littleEndian, pieces of $pieceSize",
                    )
                }
            }
        }
    }

    @Test
    fun exifAfterAnEarlierXmpSegmentAndBeforeTheJfifSegmentIsRead() {
        val xmp = segment(0xE1, "http://ns.adobe.com/xap/1.0/".encodeToByteArray() + bytes(0) + ByteArray(300) { 'x'.code.toByte() })
        assertEquals(PageOrientation.Rotate90, (check(jpegWith(30, 40, xmp, exif(6))) as PageImageResult.Valid).orientation)
        val exifFirst = bytes(0xFF, 0xD8) + exif(8, littleEndian = true) + jpeg(30, 40).copyOfRange(2, jpeg(30, 40).size)
        assertEquals(PageOrientation.Rotate270, (check(exifFirst) as PageImageResult.Valid).orientation)
    }

    @Test
    fun onlyTheFirstExifSegmentCounts() {
        assertEquals(PageOrientation.MirrorVertical, (check(jpegWith(30, 40, exif(4), exif(6))) as PageImageResult.Valid).orientation)
    }

    @Test
    fun exifAtTheFarEndOfALargestSegmentIsRead() {
        val padding = 65_533 - 6 - 8 - 2 - 24 - 4
        val largest = exif(3, padding = padding, ifdOffset = 8 + padding)
        assertEquals(65_537, largest.size)
        assertEquals(PageOrientation.Rotate180, (check(jpegWith(30, 40, largest), pieceSize = 4096) as PageImageResult.Valid).orientation)
    }

    @Test
    fun malformedOrOutOfRangeExifLeavesTheImageValidAndUpright() {
        val cases = listOf(
            "value 0" to exif(0),
            "value 9" to exif(9),
            "value stored as a long" to exif(6, type = 4),
            "IFD past the segment" to exif(6, ifdOffset = 4000),
            "IFD inside the header" to exif(6, ifdOffset = 4),
            "IFD offset with the sign bit set" to exif(6, ifdOffset = Int.MIN_VALUE + 8),
            "more entries than the segment holds" to exif(6, entries = 900),
            "no orientation entry" to exif(6, entries = 1),
            "unknown byte order" to segment(0xE1, "Exif".encodeToByteArray() + bytes(0, 0) + "XX".encodeToByteArray() + bytes(0, 42, 0, 0, 0, 8)),
            "wrong TIFF magic" to segment(0xE1, "Exif".encodeToByteArray() + bytes(0, 0) + "MM".encodeToByteArray() + bytes(0, 43, 0, 0, 0, 8)),
            "header cut short" to segment(0xE1, "Exif".encodeToByteArray() + bytes(0, 0) + "MM".encodeToByteArray()),
            "only the identifier" to segment(0xE1, "Exif".encodeToByteArray() + bytes(0, 0)),
        )
        for ((case, segment) in cases) {
            assertEquals(PageImageResult.Valid(Jpeg, 30, 40, PageOrientation.Normal), check(jpegWith(30, 40, segment), pieceSize = 3), case)
        }
    }

    @Test
    fun exifAfterTheFirstScanIsIgnored() {
        val plain = jpeg(30, 40)
        val beforeEnd = plain.copyOfRange(0, plain.size - 2) + exif(6) + bytes(0xFF, 0xD9)
        assertEquals(PageImageResult.Valid(Jpeg, 30, 40, PageOrientation.Normal), check(beforeEnd))
    }

    @Test
    fun pngIsAlwaysUpright() {
        assertEquals(PageOrientation.Normal, (check(png(4, 4)) as PageImageResult.Valid).orientation)
    }
}
