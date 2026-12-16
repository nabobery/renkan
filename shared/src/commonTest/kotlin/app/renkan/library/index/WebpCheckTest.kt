package app.renkan.library.index

import app.renkan.library.index.TestImages.bytes
import app.renkan.library.index.TestImages.exif
import app.renkan.library.index.TestWebps.ALPHA
import app.renkan.library.index.TestWebps.ANIMATION
import app.renkan.library.index.TestWebps.EXIF
import app.renkan.library.index.TestWebps.HEIGHT
import app.renkan.library.index.TestWebps.ICCP
import app.renkan.library.index.TestWebps.WIDTH
import app.renkan.library.index.TestWebps.XMP
import app.renkan.library.index.TestWebps.alph
import app.renkan.library.index.TestWebps.chunk
import app.renkan.library.index.TestWebps.le32
import app.renkan.library.index.TestWebps.lossless
import app.renkan.library.index.TestWebps.lossy
import app.renkan.library.index.TestWebps.lossyWithAlpha
import app.renkan.library.index.TestWebps.payload
import app.renkan.library.index.TestWebps.riff
import app.renkan.library.index.TestWebps.tiff
import app.renkan.library.index.TestWebps.vp8
import app.renkan.library.index.TestWebps.vp8l
import app.renkan.library.index.TestWebps.vp8x
import app.renkan.library.index.TestWebps.withExif
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageFailure.DamagedImage
import app.renkan.library.storage.PageFailure.ImageTooLarge
import app.renkan.library.storage.PageFailure.UnsupportedFormat
import app.renkan.library.storage.PageOrientation
import kotlin.test.Test
import kotlin.test.assertEquals

/** The WebP files [PageImageCheck] accepts and refuses. */
class WebpCheckTest {

    private val valid = PageImageResult.Valid(ImageFormat.WebP, WIDTH, HEIGHT)

    private fun checked(file: ByteArray, limits: ChapterIndexLimits = ChapterIndexLimits(), pieceSize: Int = file.size): PageImageCheck {
        val check = PageImageCheck(limits)
        for (at in file.indices step pieceSize.coerceAtLeast(1)) check.update(file, at, minOf(pieceSize, file.size - at))
        return check
    }

    private fun check(file: ByteArray, limits: ChapterIndexLimits = ChapterIndexLimits(), pieceSize: Int = file.size) = checked(file, limits, pieceSize).result()

    private fun assertFailures(expected: PageFailure, cases: List<Pair<String, ByteArray>>) {
        for ((case, file) in cases) for (pieceSize in listOf(1, file.size)) {
            assertEquals(PageImageResult.Failed(expected), check(file, pieceSize = pieceSize), case)
        }
    }

    /** [payload] with the bytes from [at] replaced by [values]. */
    private fun patched(payload: ByteArray, at: Int, vararg values: Int): ByteArray = payload.copyOf().also { values.forEachIndexed { index, value -> it[at + index] = value.toByte() } }

    /** The payload of an `ALPH` chunk that stores every alpha value of [width] × [height] pixels. */
    private fun rawAlpha(width: Int = WIDTH, height: Int = HEIGHT, header: Int = 0) = bytes(header) + ByteArray(width * height)

    @Test
    fun stillImagesOfEveryKindReportTheirSizeInAnyPieceSize() {
        val files = listOf(
            "lossy" to lossy,
            "lossless" to lossless,
            "lossy with compressed alpha" to lossyWithAlpha,
            "lossy with stored alpha" to riff(vp8x(ALPHA), chunk("ALPH", rawAlpha()), vp8),
            "lossless in the extended layout" to riff(vp8x(ALPHA), vp8l),
            "alpha announced but absent" to riff(vp8x(ALPHA), vp8),
        )
        for ((case, file) in files) for (pieceSize in listOf(1, 2, 7, 64, file.size)) {
            assertEquals(valid, check(file, pieceSize = pieceSize), "$case, pieces of $pieceSize")
        }
    }

    @Test
    fun metadataMayStandAnywhereButColorsComeBeforeTheImage() {
        val odd = byteArrayOf(1, 2, 3)
        val files = listOf(
            "profile and metadata" to riff(vp8x(ICCP or XMP), chunk("ICCP", odd), vp8, chunk("XMP ", odd)),
            "metadata before the image" to riff(vp8x(XMP), chunk("XMP ", odd), vp8),
            "unknown chunks" to riff(vp8x(), chunk("abcd", odd), vp8l, chunk("wxyz", ByteArray(0))),
        )
        for ((case, file) in files) assertEquals(valid, check(file), case)
    }

    @Test
    fun everyTruncationIsRefused() {
        for (file in listOf(lossy, lossless, lossyWithAlpha)) for (length in 0 until file.size) {
            val expected = if (length < 12) UnsupportedFormat else DamagedImage
            assertEquals(PageImageResult.Failed(expected), check(file.copyOf(length)), "$length of ${file.size} bytes")
        }
    }

    @Test
    fun sizesMustAgreeWithTheBytes() {
        val image = payload(lossy, "VP8 ")
        val stated = { size: Long -> "RIFF".encodeToByteArray() + le32(size) + lossy.copyOfRange(8, lossy.size) }
        assertFailures(
            DamagedImage,
            listOf(
                "bytes after the stated end" to lossy + 0,
                "stated size too small" to stated(lossy.size - 10L),
                "stated size too large" to stated(lossy.size - 6L),
                "stated size odd" to stated(lossy.size - 7L),
                "stated size too small for any chunk" to stated(4),
                "stated size zero" to stated(0),
                "largest stated size" to stated(0xFFFF_FFFFL),
                "chunk longer than the file" to riff(chunk("VP8 ", image, image.size + 2L)),
                "chunk of the largest size" to riff(chunk("VP8 ", image, 0xFFFF_FFFFL)),
                "chunk shorter than its data" to riff(chunk("VP8 ", image, image.size - 2L)),
                "half a chunk header at the end" to riff(vp8x(), vp8, ByteArray(4)),
            ),
        )
    }

    @Test
    fun paddingMustBePresentAndZero() {
        val odd = chunk("XMP ", byteArrayOf(1, 2, 3))
        assertEquals(valid, check(riff(vp8x(XMP), vp8, odd)))
        assertFailures(
            DamagedImage,
            listOf(
                "not zero" to riff(vp8x(XMP), vp8, patched(odd, odd.size - 1, 1)),
                "missing" to riff(vp8x(XMP), vp8, odd.copyOf(odd.size - 1)),
            ),
        )
    }

    @Test
    fun otherFormatsInTheSameContainerAreUnsupported() {
        assertFailures(
            UnsupportedFormat,
            listOf(
                "audio" to "RIFF".encodeToByteArray() + le32(4) + "WAVE".encodeToByteArray(),
                "animation flag" to riff(vp8x(ANIMATION), chunk("ANIM", ByteArray(6)), chunk("ANMF", ByteArray(16) + vp8)),
                "animation header without its flag" to riff(vp8x(), chunk("ANIM", ByteArray(6)), vp8),
                "animation frame without its flag" to riff(vp8x(), chunk("ANMF", ByteArray(16) + vp8)),
                "animation frame after the image" to riff(vp8x(), vp8, chunk("ANMF", ByteArray(16) + vp8)),
            ),
        )
    }

    @Test
    fun chunksOutOfOrderOrRepeatedAreRefused() {
        assertFailures(
            DamagedImage,
            listOf(
                "no image" to riff(vp8x()),
                "only alpha" to riff(vp8x(ALPHA), alph),
                "unknown first chunk" to riff(chunk("abcd", ByteArray(2)), vp8),
                "alpha without the extended header" to riff(alph, vp8),
                "alpha its header does not announce" to riff(vp8x(), alph, vp8),
                "two images" to riff(vp8x(), vp8, vp8),
                "two images in the simple layout" to riff(vp8, vp8),
                "a lossless image after a lossy one" to riff(vp8x(), vp8, vp8l),
                "metadata in the simple layout" to riff(vp8, chunk("EXIF", ByteArray(8))),
                "two extended headers" to riff(vp8x(), vp8x(), vp8),
                "extended header after the image" to riff(vp8, vp8x()),
                "two alpha chunks" to riff(vp8x(ALPHA), alph, alph, vp8),
                "alpha after the image" to riff(vp8x(ALPHA), vp8, alph),
                "alpha for a lossless image" to riff(vp8x(ALPHA), alph, vp8l),
                "another chunk between alpha and its image" to riff(vp8x(ALPHA), alph, chunk("XMP ", ByteArray(2)), vp8),
                "profile after the image" to riff(vp8x(ICCP), vp8, chunk("ICCP", ByteArray(2))),
                "two profiles" to riff(vp8x(ICCP), chunk("ICCP", ByteArray(2)), chunk("ICCP", ByteArray(2)), vp8),
                "extended header too short" to riff(chunk("VP8X", ByteArray(8)), vp8),
                "extended header too long" to riff(chunk("VP8X", ByteArray(12)), vp8),
            ),
        )
    }

    @Test
    fun canvasAndImageMustHaveOneSize() {
        assertFailures(
            DamagedImage,
            listOf(vp8, vp8l).flatMap { image ->
                listOf(
                    "wider" to riff(vp8x(width = WIDTH + 1), image),
                    "narrower" to riff(vp8x(width = WIDTH - 1), image),
                    "taller" to riff(vp8x(height = HEIGHT + 1), image),
                    "shorter" to riff(vp8x(height = HEIGHT - 1), image),
                    "turned" to riff(vp8x(width = HEIGHT, height = WIDTH), image),
                )
            },
        )
    }

    @Test
    fun lossyHeaderMustStartAVisibleKeyFrame() {
        val image = payload(lossy, "VP8 ")
        val file = { payload: ByteArray -> riff(chunk("VP8 ", payload)) }
        assertFailures(
            DamagedImage,
            listOf(
                "not a key frame" to file(patched(image, 0, image[0].toInt() or 1)),
                "unknown profile" to file(patched(image, 0, image[0].toInt() or 0x08)),
                "not shown" to file(patched(image, 0, image[0].toInt() and 0x10.inv())),
                "wrong start code" to file(patched(image, 3, 0x9E)),
                "first partition as long as the rest" to file(patched(image, 1, (image.size - 10) shr 3, 0).also { it[0] = ((image.size - 10 and 7 shl 5) or 0x10).toByte() }),
                "first partition empty" to file(patched(image, 0, 0x10, 0, 0)),
                "zero width" to file(patched(image, 6, 0, 0)),
                "zero height" to file(patched(image, 8, 0, 0)),
                "header cut short" to file(image.copyOf(9)),
                "nothing" to file(ByteArray(0)),
            ),
        )
        assertEquals(valid, check(file(patched(image, 7, 0x40, HEIGHT, 0xC0))), "the display scale says nothing about the pixels")
    }

    @Test
    fun losslessStreamMustBeginWell() {
        val image = payload(lossless, "VP8L")
        val file = { payload: ByteArray -> riff(chunk("VP8L", payload)) }
        assertFailures(
            DamagedImage,
            listOf(
                "wrong signature" to file(patched(image, 0, 0x2E)),
                "unknown version" to file(patched(image, 4, image[4].toInt() or 0x20)),
                "only a header" to file(image.copyOf(5)),
                "ends before its codes" to file(image.copyOf(8)),
                "nothing" to file(ByteArray(0)),
                "a transform twice" to file(image.copyOf(5) + bytes(0b00101101, 0, 0, 0)),
                "color cache of no size" to file(image.copyOf(5) + bytes(0b00000010, 0, 0, 0)),
                "color cache too large" to file(image.copyOf(5) + bytes(0b00110010, 0, 0, 0)),
            ),
        )
    }

    @Test
    fun alphaMustBeStoredInAKnownWayAndWhole() {
        val file = { payload: ByteArray -> riff(vp8x(ALPHA), chunk("ALPH", payload), vp8) }
        val compressed = payload(lossyWithAlpha, "ALPH")
        assertEquals(valid, check(file(rawAlpha())))
        assertFailures(
            DamagedImage,
            listOf(
                "nothing" to file(ByteArray(0)),
                "only its header" to file(bytes(0)),
                "one value missing" to file(rawAlpha().copyOf(WIDTH * HEIGHT)),
                "one value too many" to file(rawAlpha() + 0),
                "unknown compression" to file(rawAlpha(header = 2)),
                "unknown preprocessing" to file(rawAlpha(header = 0x20)),
                "reserved bits" to file(rawAlpha(header = 0x40)),
                "compressed stream cut short" to file(compressed.copyOf(4)),
            ),
        )
    }

    @Test
    fun largestImageIsAcceptedAndOnePixelMoreIsRefused() {
        val exact = ChapterIndexLimits(maxImageSide = HEIGHT, maxImagePixels = WIDTH * HEIGHT.toLong())
        for (file in listOf(lossy, lossless, lossyWithAlpha)) {
            assertEquals(valid, check(file, exact))
            assertEquals(PageImageResult.Failed(ImageTooLarge), check(file, exact.copy(maxImageSide = HEIGHT - 1)))
            assertEquals(PageImageResult.Failed(ImageTooLarge), check(file, exact.copy(maxImagePixels = WIDTH * HEIGHT - 1L)))
        }
        assertEquals(PageImageResult.Failed(ImageTooLarge), check(riff(vp8x(width = 1 shl 24, height = 1 shl 24), vp8)))
    }

    @Test
    fun orientationIsReadFromExifOnEitherSideOfTheImageAndWithOrWithoutAnIdentifier() {
        val identifier = "Exif".encodeToByteArray() + bytes(0, 0)
        for (value in 1..8) for (littleEndian in listOf(false, true)) {
            val tiff = tiff(exif(value, littleEndian))
            val expected = valid.copy(orientation = PageOrientation.entries[value - 1])
            assertEquals(expected, check(withExif(tiff)), "value $value")
            assertEquals(expected, check(withExif(identifier + tiff), pieceSize = 1), "value $value with an identifier")
            assertEquals(expected, check(riff(vp8x(EXIF), chunk("EXIF", tiff), vp8)), "value $value before the image")
        }
        val first = riff(vp8x(EXIF), vp8, chunk("EXIF", tiff(exif(3))), chunk("EXIF", tiff(exif(6))))
        assertEquals(valid.copy(orientation = PageOrientation.Rotate180), check(first), "only the first counts")
    }

    @Test
    fun malformedExifLeavesTheImageUpright() {
        val cases = listOf(
            "empty" to ByteArray(0),
            "only an identifier" to "Exif".encodeToByteArray() + bytes(0, 0),
            "not TIFF data" to ByteArray(40) { 'x'.code.toByte() },
            "value 9" to tiff(exif(9)),
            "directory past its end" to tiff(exif(6, ifdOffset = 4000)),
        )
        for ((case, tiff) in cases) assertEquals(valid, check(withExif(tiff)), case)
    }

    @Test
    fun onlyTheStartOfLargeExifIsKept() {
        val start = 65_536 - 2 - 24
        val within = tiff(exif(3, padding = start - 8, ifdOffset = start))
        assertEquals(valid.copy(orientation = PageOrientation.Rotate180), check(withExif(within + ByteArray(200_000))))
        val past = tiff(exif(3, padding = start - 6, ifdOffset = start + 2))
        assertEquals(valid, check(withExif(past + ByteArray(200_000))), "a directory beyond what is kept")
    }

    @Test
    fun wholeImageBytesCoverWhatADecoderKeepsForTheWholeImage() {
        val pixels = WIDTH * HEIGHT.toLong()
        val fixed = 64L * 1024 + 256 * WIDTH
        val record = 64L
        val tables = { cacheEntries: Int -> 2 * (2300L + cacheEntries) * 4 + 640 }
        val losslessState = 4 * (pixels + 17 * WIDTH) + tables(654)

        assertEquals(fixed + record, checked(lossy).wholeImageBytes, "Rows of a lossy image are decoded one after another.")
        assertEquals(fixed + record + losslessState + 2 * 4, checked(lossless).wholeImageBytes, "All pixels and a palette of two.")
        assertEquals(fixed + 3 * record + 2 * pixels, checked(riff(vp8x(ALPHA), chunk("ALPH", rawAlpha()), vp8)).wholeImageBytes, "Two planes of alpha.")
        assertEquals(fixed + 3 * record + 2 * pixels + losslessState + 2 * 4, checked(lossyWithAlpha).wholeImageBytes, "Alpha that is itself a lossless image.")
    }

    @Test
    fun fewBytesThatAskForManyTablesCountAllOfThem() {
        val file = TestWebps.manyGroups(1024, 1024)
        val groups = 65_536L
        assertEquals(64L + 64 * 1024 + 256 * 1024 + 4 * (1024 * 1041 + groups) + groups * (2 * (2300 + 654) * 4 + 640), checked(file).wholeImageBytes)
        assertEquals(PageImageResult.Valid(ImageFormat.WebP, 1024, 1024), check(file))
    }

    @Test
    fun losslessFilesOfEveryPixelOrOfOneColorAreWhole() {
        assertEquals(PageImageResult.Valid(ImageFormat.WebP, 9, 5), check(TestWebps.exact(9, 5) { x, y -> x * y }, pieceSize = 1))
        assertEquals(PageImageResult.Valid(ImageFormat.WebP, 16_384, 6_000), check(TestWebps.solid(16_384, 6_000, -1)))
    }

    @Test
    fun chunksBesideTheImageCountWhatADecoderKeepsOfThem() {
        val plain = checked(riff(vp8x(), vp8)).wholeImageBytes
        val noted = riff(vp8x(), vp8, *Array(1000) { chunk("NOTE", ByteArray(0)) })
        val colored = riff(vp8x(ICCP), chunk("ICCP", ByteArray(3000)), vp8)

        assertEquals(valid, check(noted))
        assertEquals(plain + 1000 * 64, checked(noted).wholeImageBytes, "A record of each chunk.")
        assertEquals(plain + 64 + 3000 * 16, checked(colored).wholeImageBytes, "The profile, copied and expanded.")
    }

    @Test
    fun mapsWhosePixelsTakeNoBitsAreReadAtTheirWholeSize() {
        fun groups(file: ByteArray): Long = checked(file).also { assertEquals(PageImageResult.Valid(ImageFormat.WebP, 10_000, 10_000), it.result()) }
            .let { (it.wholeImageBytes - 64 * 1024 - 256 * 10_000 - 64 - 4 * (10_000L * 10_017 + 2500 * 2500)) / (2 * 2954 * 4 + 640) }

        assertEquals(0x0203 + 1L, groups(TestWebps.constantGroup(10_000, 10_000, green = 3, red = 2)), "One literal everywhere.")
        assertFailures(DamagedImage, listOf("copies of nothing" to TestWebps.constantGroup(10_000, 10_000, green = 256 + 3)))
    }
}
