package app.renkan.reader

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.PathDocuments
import app.renkan.library.access.StagedFile
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.PageDigests
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.RemotePages
import app.renkan.library.index.TestWebps
import app.renkan.library.index.TestWebps.ICCP
import app.renkan.library.index.TestWebps.chunk
import app.renkan.library.index.TestWebps.riff
import app.renkan.library.index.TestWebps.vp8x
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPositionUpdate
import app.renkan.reader.RealImages.bandColor
import app.renkan.reader.RealImages.close
import app.renkan.reader.RealImages.colorAt
import app.renkan.reader.RealImages.shortened
import app.renkan.reader.RealImages.stripedWebp
import java.awt.Transparency
import java.awt.color.ColorSpace
import java.awt.color.ICC_ColorSpace
import java.awt.color.ICC_Profile
import java.awt.image.BufferedImage
import java.awt.image.ComponentColorModel
import java.awt.image.DataBuffer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** WebP pages read through the real checks, decoded on the desktop and shown by a real session. */
class DesktopWebpTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val directory: Path = Files.createTempDirectory("renkan-webp").toRealPath()
    private val saves = CopyOnWriteArrayList<ReadingPositionUpdate>()

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.toFile().deleteRecursively()
    }

    private fun resources(limits: ReaderLimits = ReaderLimits.Desktop) = ReaderResources(limits, ArchiveStaging(directory.resolve("pages"), Long.MAX_VALUE))

    private fun reference(index: Int) = PageReference(PageId("p$index"), index, "$index", index, null, null)

    /** Reads [file] as a source's page, kept in memory or in a file. */
    private suspend fun <T> decoding(file: ByteArray, inFile: Boolean = false, block: (PageDecoder, CheckedImage) -> T): T {
        val pages = RemotePages(ChapterIndexLimits(), { RemotePageImage(ByteArrayInputStream(file), file.size.toLong().takeUnless { inFile }) }, { _, sha256, _ -> sha256 })
        val page = resources().readPage(pages, reference(0))
        try {
            if (inFile) assertIs<PageBytes.InFile>(page.bytes) else assertIs<PageBytes.InMemory>(page.bytes)
            return DesktopPageImaging().open(page.bytes, page.image).use { block(it, page.image) }
        } finally {
            page.bytes.close()
        }
    }

    @Test
    fun bandsAnywhereInATallPageHaveItsColorsAtEveryReduction() = runBlocking {
        val tall = stripedWebp(600, 16_383)
        for (inFile in listOf(false, true)) decoding(tall, inFile) { decoder, _ ->
            assertEquals(600 to 16_383, decoder.width to decoder.height)
            for (sample in listOf(1, 2, 4)) for ((top, bottom) in listOf(0 to 436, 8_030 to 8_467, 15_921 to 16_383)) {
                val band = decoder.decode(top, bottom, sample).image
                assertEquals((600 + sample - 1) / sample to (bottom - top + sample - 1) / sample, band.width to band.height)
                for (row in listOf(0, band.height / 2, band.height - 1)) {
                    assertTrue(close(bandColor((top + row * sample) / 1000), band.colorAt(band.width / 2, row)), "row $row of $top at 1/$sample")
                }
            }
        }
    }

    @Test
    fun transparencyIsKeptAcrossBandsOfEveryKindOfFile() = runBlocking {
        for (file in listOf(TestWebps.lossyWithAlpha, TestWebps.lossy, TestWebps.lossless)) decoding(file) { decoder, _ ->
            val half = file === TestWebps.lossyWithAlpha
            for (top in 0 until TestWebps.HEIGHT step 7) {
                val band = decoder.decode(top, top + 7, 1).image
                val pixels = IntArray(band.width * band.height).also { band.readPixels(it) }
                for (y in 0 until 7) for (x in 0 until TestWebps.WIDTH) {
                    val pixel = pixels[y * band.width + x]
                    assertEquals(if (half && x >= 10) 128 else 255, pixel ushr 24, "alpha at ($x, ${top + y})")
                    // Lossy files blend the rows around the edge between the colours.
                    if (top + y !in 14..19) assertTrue(close(if (top + y < 17) 0xCC2222 else 0x2222CC, pixel and 0xFFFFFF, tolerance = 12), "colour at ($x, ${top + y})")
                }
            }
        }
    }

    @Test
    fun dataThatEndsEarlyFailsEveryBandEvenBeforeTheGap() = runBlocking {
        val photo = BufferedImage(320, 480, BufferedImage.TYPE_INT_ARGB).also { image ->
            val random = java.util.Random(1)
            for (y in 0 until 480) for (x in 0 until 320) image.setRGB(x, y, (128 + x / 4 shl 24) or ((y / 2 + random.nextInt(16)) shl 16) or (x / 2 shl 8) or random.nextInt(64))
        }
        val opaque = BufferedImage(320, 480, BufferedImage.TYPE_INT_RGB).also { it.createGraphics().drawImage(photo, 0, 0, null) }
        val files = mapOf("lossy" to RealImages.webp(opaque), "lossy with alpha" to RealImages.webp(photo), "lossless" to TestWebps.exact(320, 480, photo::getRGB))
        for ((kind, file) in files) {
            decoding(file) { decoder, _ -> decoder.decode(0, 40, 1) }
            for (kept in listOf(0.3, 0.5, 0.8, 0.95, 0.99)) decoding(shortened(file, kept)) { decoder, _ ->
                for (top in listOf(0, 200, 440)) assertFailsWith<Exception>("$kind, $kept kept, from row $top") { decoder.decode(top, top + 40, 1) }
            }
        }
    }

    @Test
    fun profileIsAppliedAsForAJpegAndOneThatMeansNothingIsIgnored() = runBlocking {
        val profile = ICC_Profile.getInstance(ColorSpace.CS_LINEAR_RGB)
        val plain = TestWebps.solid(20, 20, 0xFF804020.toInt())
        val image = plain.copyOfRange(12, plain.size)
        fun withProfile(data: ByteArray) = riff(vp8x(ICCP, 20, 20), chunk("ICCP", data), image)
        val model = ComponentColorModel(ICC_ColorSpace(profile), false, false, Transparency.OPAQUE, DataBuffer.TYPE_BYTE)
        val raster = model.createCompatibleWritableRaster(20, 20)
        for (y in 0 until 20) for (x in 0 until 20) raster.setPixel(x, y, intArrayOf(0x80, 0x40, 0x20))
        val jpeg = ByteArrayOutputStream().also { assertTrue(ImageIO.write(BufferedImage(model, raster, false, null), "jpeg", it)) }.toByteArray()

        suspend fun shown(file: ByteArray): Int = decoding(file) { decoder, _ -> decoder.decode(5, 15, 1).image.colorAt(10, 5) }

        assertEquals(0x804020, shown(plain))
        assertEquals(0x804020, shown(withProfile(ByteArray(300))))
        // Linear light of one half is much lighter in sRGB.
        assertTrue(close(0xBC8963, shown(withProfile(profile.data)), tolerance = 2))
        assertTrue(close(0xBC8963, shown(jpeg), tolerance = 4))
    }

    @Test
    fun decoderCountsThePageItDecodesWholeAndItsCopiesOfTheFile() = runBlocking {
        val file = stripedWebp(300, 500)
        for (inFile in listOf(false, true)) decoding(file, inFile) { decoder, _ ->
            assertEquals(300L * 500 * 4 + file.size * (if (inFile) 2 else 1), decoder.extraBytesPerDecode)
        }
    }

    private fun session(references: List<PageReference>, pages: () -> ChapterPages, resources: ReaderResources, mode: ReadingMode, start: PageAnchor? = null) = ReaderSession(
        title = "WebP",
        chapterId = ChapterId("c"),
        resources = resources,
        imaging = DesktopPageImaging(),
        scope = scope,
        load = {
            LoadedChapter(
                ChapterId("c"), 0, ManifestRevision(ManifestRevisionId("r"), ChapterId("c"), 1, references, null), start, pages(),
                mode = mode, direction = ReadingDirection.LeftToRight, origin = if (references.all { it.contentSha256 == null }) ChapterOrigin.Source else ChapterOrigin.Files,
            )
        },
        save = { saves += it },
        mark = { _, _, _ -> error("Nothing was marked read.") },
    )

    private suspend fun ReaderSession.shows(number: Int, failed: Boolean = false): ReaderView.Showing = withTimeout(30_000) {
        view.first { view ->
            view is ReaderView.Showing && view.pages.any { it.number == number && if (failed) it.failure != null else it.failure == null && it.tiles.isNotEmpty() }
        } as ReaderView.Showing
    }

    private suspend fun ReaderSession.drawUntil(done: () -> Boolean) = withTimeout(30_000) {
        while (!done()) {
            (view.value as? ReaderView.Showing)?.let { drawn(it.frame) }
            delay(5)
        }
    }

    private suspend fun ReaderSession.closeAndCheckNothingIsKept(resources: ReaderResources) {
        close()
        assertEquals(listOf(0L, 0L, 0L), listOf(resources.inputBytes, resources.decoders, resources.tileBytes).map { it.inUse })
        assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        val staging = directory.resolve("pages")
        assertTrue(!Files.exists(staging) || Files.list(staging).use { it.count() } == 0L, "A page file was left behind.")
    }

    @Test
    fun archiveOfWebpPagesOpensInTheMiddleOfATallOneWithinTheBudget() = runBlocking {
        val file = directory.resolve("Strip.cbz")
        Files.write(
            file,
            TestZip.archive(listOf(TestZip.Entry("1.png", RealImages.stripedPng(1200, 600)), TestZip.Entry("2.webp", stripedWebp(1200, 16_000)), TestZip.Entry("3.WEBP", stripedWebp(1200, 600, first = 30)))),
        )
        val references = LocalChapterIndexer().indexArchive(file).toImport("chapter", null, null).pages.mapIndexed { ordinal, page ->
            PageReference(PageId("p$ordinal"), ordinal, page.entryName, page.sourceOrdinal, page.contentSha256, page.failure, page.size, page.orientation)
        }
        assertEquals(listOf("1.png", "2.webp", "3.WEBP"), references.map { it.entryName })
        assertTrue(references.all { it.failure == null })
        val resources = resources()
        val pages = PathDocuments().openPages(file.toString(), null, isFolder = false, LocalChapterIndexer())
        val session = session(references, { pages }, resources, ReadingMode.Continuous, PageAnchor(PageId("p1"), 0.5))
        session.setViewport(600, 400)

        val tile = session.shows(2).pages.first().tiles.first()
        assertTrue(close(bandColor(8), tile.image.colorAt(300, tile.image.height - 1)) || close(bandColor(7), tile.image.colorAt(300, 0)))
        session.closeAndCheckNothingIsKept(resources)
    }

    /** Remote pages whose files [files] gives anew for every read. */
    private fun remote(digests: PageDigests = firstDigests(), files: () -> List<ByteArray>) = { RemotePages(ChapterIndexLimits(), { page -> files()[page.ordinal].let { RemotePageImage(ByteArrayInputStream(it), it.size.toLong()) } }, digests) }

    /** Keeps the first digest of each page, as the library does. */
    private fun firstDigests(): PageDigests {
        val kept = ConcurrentHashMap<PageId, String>()
        return PageDigests { page, sha256, _ -> kept.putIfAbsent(page.id, sha256) ?: sha256 }
    }

    @Test
    fun pageWhoseDataEndsEarlyKeepsTheChapterUnreadUntilItsNewImageIsAccepted() = runBlocking {
        val whole = List(4) { stripedWebp(400, 600, band = 60, first = it * 10) }
        var files = whole.mapIndexed { index, file -> if (index == 1) shortened(file, 0.9) else file }
        val resources = resources()
        val digests = firstDigests()
        val session = session(List(4, ::reference), remote(digests) { files }, resources, ReadingMode.SinglePage)
        session.setViewport(400, 600)
        session.shows(1)
        for (number in 2..4) {
            session.turn(forward = true)
            session.shows(number, failed = number == 2)
        }

        session.drawUntil { (session.view.value as ReaderView.Showing).problem != null }
        assertEquals("Page 2: This page can't be decoded.", (session.view.value as ReaderView.Showing).problem!!.message)

        files = whole
        session.retry()
        session.drawUntil { (session.view.value as? ReaderView.Showing)?.problem?.actions?.contains(ReaderAction.UseNewPages) == true }
        assertTrue(saves.none { it.completed }, "The chapter completed without all of a page.")
        session.closeAndCheckNothingIsKept(resources)

        // Accepting the new pages opens them as a revision without digests.
        val accepted = session(List(4, ::reference), remote { files }, resources, ReadingMode.SinglePage)
        accepted.setViewport(400, 600)
        accepted.shows(1)
        for (number in 2..4) {
            accepted.turn(forward = true)
            accepted.shows(number)
        }
        accepted.drawUntil { saves.any { it.completed } }
        accepted.closeAndCheckNothingIsKept(resources)
    }

    @Test
    fun losslessPageThatNeedsMoreThanTheBudgetSaysSoBesideOneThatDoesNot() = runBlocking {
        val large = TestWebps.solid(3_000, 6_000, -1)
        val resources = resources()
        val session = session(List(2, ::reference), remote { listOf(stripedWebp(400, 600), large) }, resources, ReadingMode.SinglePage)
        session.setViewport(400, 600)
        session.shows(1)
        session.turn(forward = true)

        val shown = session.shows(2, failed = true)

        assertEquals("This page is too large to show on this device.", shown.pages.single().failure)
        session.closeAndCheckNothingIsKept(resources)
    }
}
