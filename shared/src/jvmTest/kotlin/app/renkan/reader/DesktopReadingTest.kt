package app.renkan.reader

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.ChapterIndex
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.TestImages.exif
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageOrientation
import app.renkan.library.storage.PageReference
import app.renkan.reader.RealImages.bandColor
import app.renkan.reader.RealImages.close
import app.renkan.reader.RealImages.colorAt
import java.awt.Rectangle
import java.awt.Transparency
import java.awt.color.ColorSpace
import java.awt.image.BufferedImage
import java.awt.image.ComponentColorModel
import java.awt.image.DataBuffer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Real chapters on disk, read and decoded by the desktop decoders, show the right pixels at the right place. */
class DesktopReadingTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val directory: Path = Files.createTempDirectory("renkan-desktop-reading").toRealPath()
    private val strip = RealImages.stripedPng(1200, 30_000)
    private val cover = RealImages.stripedPng(800, 1200, band = 1200, first = 50)
    private val photo = RealImages.solidJpeg(800, 1200, 0x3366cc)

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.toFile().deleteRecursively()
    }

    private fun resources() = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(directory.resolve("pages"), Long.MAX_VALUE))

    private fun references(index: ChapterIndex, withOrientations: Boolean = true): List<PageReference> =
        index.toImport("chapter", null, null).pages.mapIndexed { ordinal, page ->
            PageReference(PageId("p$ordinal"), ordinal, page.entryName, page.sourceOrdinal, page.contentSha256, page.failure, page.size, page.orientation.takeIf { withOrientations })
        }

    private suspend fun open(pages: List<PageReference>, chapterPages: app.renkan.library.index.ChapterPages, start: PageAnchor?, resources: ReaderResources) =
        ReaderSession(
            title = "Strip",
            chapterId = ChapterId("c1"),
            resources = resources,
            imaging = DesktopPageImaging(),
            scope = scope,
            load = { LoadedChapter(ChapterId("c"), 0, ManifestRevision(ManifestRevisionId("r"), ChapterId("c"), 1, pages, null), start, chapterPages) },
            save = {},
            mark = { _, _, _ -> },
        )

    /** The colour drawn at view row [y], found in the band of the visible page that covers it. */
    private fun ReaderView.Showing.colorAtViewRow(y: Float): Int {
        val page = pages.first { it.top <= y && y < it.top + it.height }
        val inPage = y - page.top
        val tile = page.tiles.first { it.top <= inPage && inPage < it.top + it.height }
        val row = ((inPage - tile.top) / tile.height * tile.image.height).toInt().coerceIn(0, tile.image.height - 1)
        return tile.image.colorAt(tile.image.width / 2, row)
    }

    private suspend fun ReaderSession.covered(viewHeight: Float): ReaderView.Showing = withTimeout(30_000) {
        view.first { view ->
            view is ReaderView.Showing && view.pages.all { page ->
                var from = maxOf(0f, -page.top)
                val to = minOf(page.height, viewHeight - page.top)
                for (tile in page.tiles.sortedBy { it.top }) if (tile.top <= from + 0.5f) from = maxOf(from, tile.top + tile.height)
                page.failure == null && from >= to - 0.5f
            }
        } as ReaderView.Showing
    }

    private fun checkStripMiddle(resources: ReaderResources, chapterPages: app.renkan.library.index.ChapterPages, pages: List<PageReference>) = runBlocking {
        val session = open(pages, chapterPages, PageAnchor(pages[1].id, 0.5), resources)
        session.setViewport(600, 800)

        val shown = session.covered(800f)

        assertEquals(2, shown.pages.first().number)
        assertEquals(-7_500f, shown.pages.first().top)
        assertTrue(close(bandColor(15), shown.colorAtViewRow(10f)), "Expected band 15 at the top of the view.")
        assertTrue(close(bandColor(16), shown.colorAtViewRow(700f)), "Expected band 16 near the bottom of the view.")
        shown.pages.single().tiles.forEach { assertEquals(600, it.image.width) }

        session.scrollBy(-7_600f)
        val top = session.covered(800f)
        assertEquals(1, top.pages.first().number)
        assertTrue(close(bandColor(50), top.colorAtViewRow(50f)), "Expected the first page's colour.")
        assertTrue(close(bandColor(0), top.colorAtViewRow(300f)), "Expected the strip's first band below the first page.")
        session.close()

        assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        assertEquals(0, resources.tileBytes.inUse)
        assertEquals(0, resources.inputBytes.inUse)
        val staging = directory.resolve("pages")
        assertTrue(!Files.exists(staging) || Files.list(staging).use { it.count() } == 0L, "A page file was left behind.")
    }

    @Test
    fun stripInADeflatedArchiveIsDrawnFromItsMiddleWithTheRightPixels() {
        val file = directory.resolve("Strip.cbz")
        Files.write(file, TestZip.archive(listOf(TestZip.Entry("1.png", cover, TestZip.DEFLATED), TestZip.Entry("2.png", strip, TestZip.DEFLATED))))
        val pages = references(runBlocking { LocalChapterIndexer().indexArchive(file) })
        val chapterPages = runBlocking { PathDocuments().openPages(file.toString(), null, isFolder = false, LocalChapterIndexer()) }

        checkStripMiddle(resources(), chapterPages, pages)
    }

    @Test
    fun stripInAStoredArchiveKeptInAFileIsDrawnWithTheRightPixels() {
        val file = directory.resolve("Stored.cbz")
        Files.write(file, TestZip.archive(listOf(TestZip.Entry("1.png", cover), TestZip.Entry("2.png", strip))))
        val pages = references(runBlocking { LocalChapterIndexer().indexArchive(file) })
        val chapterPages = runBlocking { PathDocuments().openPages(file.toString(), null, isFolder = false, LocalChapterIndexer()) }
        val keptInFiles = ReaderResources(
            ReaderLimits(decoders = 2, inputBytes = 64L shl 20, pageInMemoryBytes = 1024, tileBytes = 64L shl 20),
            ArchiveStaging(directory.resolve("pages"), Long.MAX_VALUE),
        )

        checkStripMiddle(keptInFiles, chapterPages, pages)
    }

    @Test
    fun folderWithAJpegPageAndAStripIsDrawnWithTheRightPixels() = runBlocking {
        val folder = Files.createDirectories(directory.resolve("Long folder"))
        Files.write(folder.resolve("1.jpg"), photo)
        Files.write(folder.resolve("2.png"), strip)
        val pages = references(LocalChapterIndexer().indexFolder(folder))
        val chapterPages = PathDocuments().openPages(folder.toString(), null, isFolder = true, LocalChapterIndexer())
        val session = open(pages, chapterPages, null, resources())
        session.setViewport(400, 1000)

        val shown = session.covered(1000f)

        assertEquals(listOf(1, 2), shown.pages.map { it.number })
        assertTrue(close(0x3366cc, shown.colorAtViewRow(300f), tolerance = 12), "Expected the JPEG's colour.")
        assertTrue(close(bandColor(0), shown.colorAtViewRow(650f)), "Expected the strip's first band.")
        session.close()
    }

    /** A baseline JPEG [width] × [height] whose left half is [left] and right half [right], recording EXIF [orientation]. */
    private fun halvesJpeg(width: Int, height: Int, left: Int, right: Int, orientation: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.color = java.awt.Color(left)
        graphics.fillRect(0, 0, width / 2, height)
        graphics.color = java.awt.Color(right)
        graphics.fillRect(width / 2, 0, width - width / 2, height)
        graphics.dispose()
        val plain = ByteArrayOutputStream().also { check(ImageIO.write(image, "jpeg", it)) }.toByteArray()
        val afterJfif = 2 + 2 + ((plain[4].toInt() and 0xff) shl 8 or (plain[5].toInt() and 0xff))
        return plain.copyOfRange(0, afterJfif) + exif(orientation) + plain.copyOfRange(afterJfif, plain.size)
    }

    @Test
    fun jpegTurnedAQuarterByItsExifIsLaidOutAndDrawnUprightWhetherOrNotTheLibraryRecordedItsOrientation() = runBlocking {
        val folder = Files.createDirectories(directory.resolve("Turned"))
        Files.write(folder.resolve("1.jpg"), halvesJpeg(1200, 800, left = 0xcc2222, right = 0x2222cc, orientation = 6))
        val index = LocalChapterIndexer().indexFolder(folder)

        for (recorded in listOf(true, false)) {
            val pages = references(index, withOrientations = recorded)
            assertEquals(if (recorded) PageOrientation.Rotate90 else null, pages.single().orientation)
            val chapterPages = PathDocuments().openPages(folder.toString(), null, isFolder = true, LocalChapterIndexer())
            val session = open(pages, chapterPages, null, resources())
            session.setViewport(400, 1000)

            val shown = withTimeout(30_000) { session.view.first { it is ReaderView.Showing && it.pages.single().height == 600f } }
            assertEquals(600f, (shown as ReaderView.Showing).pages.single().height, "recorded = $recorded")
            val drawn = session.covered(1000f)
            assertTrue(close(0xcc2222, drawn.colorAtViewRow(100f), tolerance = 12), "Expected the stored left half on top, recorded = $recorded.")
            assertTrue(close(0x2222cc, drawn.colorAtViewRow(500f), tolerance = 12), "Expected the stored right half below, recorded = $recorded.")
            drawn.pages.single().tiles.forEach { assertEquals(400, it.image.width, "recorded = $recorded") }
            session.close()
        }
    }

    @Test
    fun bandsOfTheStripDecodeInAHeapFarSmallerThanTheWholeImage() {
        val file = directory.resolve("strip.png")
        Files.write(file, strip)

        val bands = runChild("bands", file)
        val whole = runChild("whole", file)

        assertEquals(0, bands.first, bands.second)
        assertTrue("ok" in bands.second, bands.second)
        assertNotEquals(0, whole.first, "Decoding the whole strip fit in the small heap, so the check proves nothing.")
        assertTrue("OutOfMemoryError" in whole.second, whole.second)
    }

    @Test
    fun decoderCountsTheSamplesTheRuntimeDecodesABandIntoBesideTheConvertedArray() {
        fun rgbaPng(dataType: Int): ByteArray {
            val model = ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_sRGB), true, false, Transparency.TRANSLUCENT, dataType)
            val image = BufferedImage(model, model.createCompatibleWritableRaster(64, 32), false, null)
            return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        }

        /** Bytes a pixel of the image the runtime's reader decodes a band of [png] into. */
        fun decodedBytesPerPixel(png: ByteArray): Int {
            val reader = ImageIO.getImageReadersByFormatName("png").next()
            try {
                ImageIO.createImageInputStream(ByteArrayInputStream(png)).use { input ->
                    reader.setInput(input, false, true)
                    val band = reader.read(0, reader.defaultReadParam.apply { sourceRegion = Rectangle(0, 0, 64, 16) })
                    val buffer = band.raster.dataBuffer
                    return (buffer.size.toLong() * buffer.numBanks * DataBuffer.getDataTypeSize(buffer.dataType) / 8 / (band.width * band.height)).toInt()
                }
            } finally {
                reader.dispose()
            }
        }

        for ((dataType, expected) in listOf(DataBuffer.TYPE_USHORT to 12, DataBuffer.TYPE_BYTE to 8)) {
            val png = rgbaPng(dataType)
            val budget = ResourceBudget(1L shl 20)
            val bytes = PageBytes.InMemory(png, budget.tryReserve(png.size.toLong())!!)
            val extra = DesktopPageImaging().open(bytes, CheckedImage(ImageFormat.Png, 64, 32, png.size.toLong(), 0)).use { it.extraBytesPerPixel }
            bytes.close()

            assertEquals(expected, extra)
            assertTrue(extra >= decodedBytesPerPixel(png) + 4, "A band decodes into ${decodedBytesPerPixel(png)} bytes a pixel, then a four-byte array.")
        }
    }

    /** Runs [StripMemoryChild] in a JVM whose heap is far smaller than the decoded strip. Returns its exit code and output. */
    private fun runChild(mode: String, strip: Path): Pair<Int, String> {
        val arguments = directory.resolve("child-$mode.args")
        Files.writeString(arguments, listOf("-Xmx40m", "-cp", System.getProperty("java.class.path")).joinToString("\n") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" })
        val java = Path.of(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
        val process = ProcessBuilder(java.toString(), "@$arguments", StripMemoryChild::class.java.name, mode, strip.toString())
            .redirectErrorStream(true)
            .start()
        try {
            val reader = process.inputStream.bufferedReader()
            val output = CompletableFuture.supplyAsync { reader.readText() }.get(2, TimeUnit.MINUTES)
            check(process.waitFor(2, TimeUnit.MINUTES)) { "The child did not finish." }
            return process.exitValue() to output
        } finally {
            process.destroyForcibly().waitFor()
        }
    }
}
