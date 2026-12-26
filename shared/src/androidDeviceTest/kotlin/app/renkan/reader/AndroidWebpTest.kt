package app.renkan.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.os.Debug
import android.util.Base64
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.LocalChapterIndexer
import app.renkan.library.index.PageDigests
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.RemotePages
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageOrientation
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPositionUpdate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.PhantomReference
import java.lang.ref.ReferenceQueue
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** WebP pages read through the real checks, decoded by this device and shown by a real session. */
class AndroidWebpTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "webp-${System.nanoTime()}").apply { mkdirs() }
    private val saves = CopyOnWriteArrayList<ReadingPositionUpdate>()
    /** Keeps the first digest of each page, as the library does. */
    private fun firstDigests(): PageDigests {
        val kept = ConcurrentHashMap<PageId, String>()
        return PageDigests { page, sha256, _ -> kept.putIfAbsent(page.id, sha256) ?: sha256 }
    }

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.deleteRecursively()
    }

    private fun resources() = ReaderResources(ReaderLimits.Android, ArchiveStaging(File(directory, "pages").toPath(), Long.MAX_VALUE))

    private fun reference(index: Int) = PageReference(PageId("p$index"), index, "$index", index, null, null)

    /** Reads [file] as a source's page, kept in memory or in a file. */
    private fun <T> decoding(file: ByteArray, inFile: Boolean = false, block: (PageDecoder, CheckedImage) -> T): T = runBlocking {
        val pages = RemotePages(ChapterIndexLimits(), { RemotePageImage(ByteArrayInputStream(file), file.size.toLong().takeUnless { inFile }) }, firstDigests())
        val page = resources().readPage(pages, reference(0))
        try {
            if (inFile) assertIs<PageBytes.InFile>(page.bytes) else assertIs<PageBytes.InMemory>(page.bytes)
            AndroidPageImaging().open(page.bytes, page.image).use { block(it, page.image) }
        } finally {
            page.bytes.close()
        }
    }

    private fun PageDecoder.pixels(top: Int, bottom: Int, sample: Int = 1): Bitmap = decode(top, bottom, sample).image.asAndroidBitmap()

    private fun assertClose(expected: Int, actual: Int, tolerance: Int, where: String) {
        for (shift in 0..24 step 8) {
            assertTrue(abs((expected ushr shift and 0xFF) - (actual ushr shift and 0xFF)) <= tolerance, "$where is ${actual.toUInt().toString(16)}, not ${expected.toUInt().toString(16)}")
        }
    }

    /** A picture whose bands of [band] rows have colours of their own, and whose right half is see-through when [alpha]. */
    private fun striped(width: Int, height: Int, band: Int = 1000, first: Int = 0, alpha: Boolean = false, noise: Boolean = false): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { setHasAlpha(alpha) }
        val canvas = Canvas(bitmap)
        val paint = Paint()
        for (index in 0..(height - 1) / band) {
            paint.color = color(first + index)
            canvas.drawRect(0f, index * band.toFloat(), width.toFloat(), (index + 1) * band.toFloat(), paint)
        }
        if (noise) {
            val random = java.util.Random(1)
            repeat(width * height / 40) {
                paint.color = Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
                canvas.drawPoint(random.nextInt(width).toFloat(), random.nextInt(height).toFloat(), paint)
            }
        }
        if (alpha) {
            val row = IntArray(width)
            for (y in 0 until height) {
                bitmap.getPixels(row, 0, width, 0, y, width, 1)
                for (x in 0 until width) row[x] = (row[x] and 0xFFFFFF) or (alphaAt(x, y, width) shl 24)
                bitmap.setPixels(row, 0, width, 0, y, width, 1)
            }
        }
        return ByteArrayOutputStream().also {
            @Suppress("DEPRECATION")
            check(bitmap.compress(Bitmap.CompressFormat.WEBP, 90, it))
            bitmap.recycle()
        }.toByteArray()
    }

    private fun alphaAt(x: Int, y: Int, width: Int) = if (x < width / 2) 255 else 100 + y % 100

    private fun color(index: Int): Int = Color.rgb(40 + index * 37 % 160, 40 + index * 71 % 160, 40 + index * 113 % 160)

    /** What [rows] stores at ([x], [y]). */
    private fun rowsAt(x: Int, y: Int): Int = Color.rgb(y / 16 % 256, x * 4, y % 16 * 16)

    private fun chunks(file: ByteArray): List<Pair<String, ByteArray>> = buildList {
        var at = 12
        while (at < file.size) {
            val size = (0..3).sumOf { (file[at + 4 + it].toInt() and 0xFF) shl 8 * it }
            add(file.decodeToString(at, at + 4) to file.copyOfRange(at + 8, at + 8 + size))
            at += 8 + size + size % 2
        }
    }

    private fun le(value: Int) = ByteArray(4) { (value shr 8 * it).toByte() }

    private fun webp(chunks: List<Pair<String, ByteArray>>): ByteArray {
        val content = ByteArrayOutputStream().apply {
            write("WEBP".encodeToByteArray())
            for ((name, data) in chunks) {
                write(name.encodeToByteArray())
                write(le(data.size))
                write(data)
                if (data.size % 2 == 1) write(0)
            }
        }.toByteArray()
        return "RIFF".encodeToByteArray() + le(content.size) + content
    }

    /** [file] with only the part [kept] of its chunk [name], and sizes that agree with that. */
    private fun shortened(file: ByteArray, name: String, kept: Double): ByteArray =
        webp(chunks(file).map { (chunk, data) -> chunk to if (chunk == name) data.copyOf((data.size * kept).toInt()) else data })

    private fun turned(orientation: PageOrientation): ByteArray {
        val size = le(WIDTH - 1).copyOf(3) + le(HEIGHT - 1).copyOf(3)
        val exif = "II*\u0000".encodeToByteArray() + le(8) + byteArrayOf(1, 0, 0x12, 1, 3, 0) + le(1) + le(PageOrientation.entries.indexOf(orientation) + 1) + le(0)
        return webp(listOf("VP8X" to le(8) + size) + chunks(rows) + ("EXIF" to exif))
    }

    @Test
    fun losslessBandsHoldExactlyTheirRowsWhereverTheyStart() {
        for (inFile in listOf(false, true)) decoding(rows, inFile) { decoder, _ ->
            assertEquals(WIDTH to HEIGHT, decoder.width to decoder.height)
            for ((top, bottom) in listOf(0 to 101, 1 to 2, 101 to 202, 1999 to 2300, 3899 to 4000, 3999 to 4000)) {
                val band = decoder.pixels(top, bottom)
                assertEquals(WIDTH to bottom - top, band.width to band.height)
                for (y in 0 until band.height) for (x in 0 until WIDTH) assertEquals(rowsAt(x, top + y), band.getPixel(x, y), "($x, ${top + y})")
            }
        }
    }

    @Test
    fun everyOrientationShowsItsPixelsInBandsThatMeet() {
        for (orientation in PageOrientation.entries) decoding(turned(orientation)) { decoder, image ->
            assertEquals(orientation, image.orientation)
            assertEquals(orientation.displayedWidth(WIDTH, HEIGHT) to orientation.displayedHeight(WIDTH, HEIGHT), decoder.width to decoder.height)
            val step = if (decoder.height == HEIGHT) 333 else 13
            for (top in 0 until decoder.height step step) {
                val band = decoder.pixels(top, minOf(top + step, decoder.height))
                assertEquals(decoder.width to minOf(step, decoder.height - top), band.width to band.height)
                for (y in 0 until band.height step 3) for (x in 0 until band.width step 7) {
                    val stored = orientation.storedIndex(x, top + y, WIDTH, HEIGHT)
                    assertEquals(rowsAt(stored % WIDTH, stored / WIDTH), band.getPixel(x, y), "$orientation at ($x, ${top + y})")
                }
            }
        }
    }

    @Test
    fun firstMiddleAndLastBandsOfATallPageThisDeviceEncodedHaveItsColorsAtEveryReduction() {
        val tall = striped(800, 16_383)
        assertEquals("VP8 ", chunks(tall).last().first)
        for (inFile in listOf(false, true)) decoding(tall, inFile) { decoder, _ ->
            for (sample in listOf(1, 2, 4)) for ((top, bottom) in listOf(0 to 655, 8_061 to 8_716, 15_728 to 16_383)) {
                val band = decoder.pixels(top, bottom, sample)
                assertTrue(abs(band.width - 800 / sample) <= 1 && abs(band.height - 655 / sample) <= 1, "${band.width} × ${band.height} at 1/$sample")
                for (row in listOf(0, band.height / 2, band.height - 1)) {
                    val stored = top + row * sample
                    if (stored % 1000 in 16..984) assertClose(color(stored / 1000), band.getPixel(band.width / 2, row), 10, "Row $stored at 1/$sample")
                }
            }
        }
    }

    @Test
    fun transparencyThisDeviceEncodedIsKeptAcrossTheSeamsOfBands() {
        val file = striped(300, 900, band = 300, alpha = true)
        assertTrue(chunks(file).any { it.first == "ALPH" })
        for (step in listOf(100, 101)) decoding(file) { decoder, image ->
            assertTrue(image.wholeImageBytes >= 2L * 300 * 900)
            for (top in 0 until 900 step step) {
                val band = decoder.pixels(top, minOf(top + step, 900))
                for (y in listOf(0, 1, band.height - 2, band.height - 1)) for (x in listOf(0, 100, 149, 150, 200, 299)) {
                    assertEquals(alphaAt(x, top + y, 300), Color.alpha(band.getPixel(x, y)), "Alpha at ($x, ${top + y})")
                }
                val middle = top + band.height / 2
                if (middle % 300 in 16..284) for (x in listOf(40, 260)) {
                    assertClose(color(middle / 300), band.getPixel(x, band.height / 2) or (255 shl 24), 14, "Colour at ($x, $middle)")
                }
            }
        }
    }

    @Test
    fun profileIsAppliedWhenAPageIsDrawnAndOneThatMeansNothingIsIgnored() {
        val wide = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        val profile = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888, true, wide).let { bitmap ->
            @Suppress("DEPRECATION")
            chunks(ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.WEBP, 90, it)) }.toByteArray()).single { it.first == "ICCP" }.second
        }
        fun withProfile(data: ByteArray) = webp(listOf("VP8X" to le(0x20) + le(WIDTH - 1).copyOf(3) + le(HEIGHT - 1).copyOf(3), "ICCP" to data) + chunks(rows))
        fun shown(file: ByteArray): Int = decoding(file) { decoder, _ ->
            val drawn = Bitmap.createBitmap(WIDTH, 100, Bitmap.Config.ARGB_8888)
            Canvas(drawn).drawBitmap(decoder.pixels(1001, 1101), 0f, 0f, null)
            drawn.getPixel(40, 50)
        }
        val stored = rowsAt(40, 1051)
        val converted = ColorSpace.connect(wide, ColorSpace.get(ColorSpace.Named.SRGB)).transform(Color.red(stored) / 255f, Color.green(stored) / 255f, Color.blue(stored) / 255f)
            .map { (it * 255 + 0.5f).toInt().coerceIn(0, 255) }.let { (red, green, blue) -> Color.rgb(red, green, blue) }
        assertTrue((0..16 step 8).any { abs((stored shr it and 0xFF) - (converted shr it and 0xFF)) > 10 }, "The profile changes nothing here.")

        assertEquals(stored, shown(rows))
        assertEquals(stored, shown(withProfile(ByteArray(300))))
        assertClose(converted, shown(withProfile(profile)), 3, "The page with a profile")
    }

    @Test
    fun dataThatEndsEarlyFailsEveryBandEvenBeforeTheGap() {
        val kinds = mapOf(
            "lossy" to (striped(400, 600, noise = true) to "VP8 "),
            "lossy with alpha" to (striped(400, 600, alpha = true, noise = true) to "VP8 "),
            "alpha" to (striped(400, 600, alpha = true, noise = true) to "ALPH"),
            "lossless" to (rows to "VP8L"),
        )
        for ((kind, case) in kinds) {
            val (file, chunk) = case
            decoding(file) { decoder, _ -> decoder.decode(0, 40, 1) }
            for (kept in listOf(0.5, 0.7, 0.8, 0.9, 0.95, 0.99)) {
                // The checks of a lossless file may already find that its codes are cut off.
                val failure = runCatching {
                    decoding(shortened(file, chunk, kept)) { decoder, _ ->
                        for (top in listOf(0, 300, 560)) assertFailsWith<Exception>("$kind, $kept kept, from row $top") { decoder.decode(top, top + 40, 1) }
                    }
                }.exceptionOrNull()
                if (kind != "lossless") assertNull(failure) else if (failure is AssertionError) throw failure
            }
        }
    }

    @Test
    fun nativeMemoryWhileDecodingStaysWithinWhatIsReserved() {
        val manyChunks = webp(listOf("VP8X" to ByteArray(4) + le(WIDTH - 1).copyOf(3) + le(HEIGHT - 1).copyOf(3)) + chunks(rows) + List(400_000) { "NOTE" to ByteArray(0) })
        val files = mapOf("lossy" to striped(2000, 3000), "lossy with alpha" to striped(2000, 3000, alpha = true), "lossless" to solid, "many chunks" to manyChunks)
        for ((kind, file) in files) for (inFile in listOf(false, true)) decoding(file, inFile) { decoder, image ->
            collectGarbage()
            val before = Debug.getNativeHeapAllocatedSize()
            var peak = before
            val watching = AtomicBoolean(true)
            val started = CountDownLatch(1)
            val watcher = thread(isDaemon = true) {
                while (watching.get()) {
                    peak = maxOf(peak, Debug.getNativeHeapAllocatedSize())
                    started.countDown()
                }
            }
            assertTrue(started.await(10, TimeUnit.SECONDS), "Measuring did not start.")
            val band = try {
                decoder.pixels(1501, 1801)
            } finally {
                watching.set(false)
                watcher.join(10_000)
            }
            assertFalse(watcher.isAlive, "Measuring did not end.")
            val pixels = band.width.toLong() * band.height
            band.recycle()
            val reserved = pixels * 4 + decoder.workingBytes(image, pixels)
            assertTrue(peak - before <= reserved + UNRELATED, "$kind took ${peak - before} of $reserved bytes")
        }
    }

    /** Returns once a collection that began after this call is done and what it found was released, so none of it is released later. */
    private fun collectGarbage() {
        val found = ReferenceQueue<Any>()
        fun unreachable() = PhantomReference(Any(), found)
        val sign = unreachable()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            check(System.nanoTime() < end) { "Nothing was collected." }
            Runtime.getRuntime().gc()
        } while (found.remove(100) !== sign)
        // Waits for what the collection handed over for release.
        System.runFinalization()
    }

    /** Keeps the decoder that [imaging] opens from starting to decode until [release]. */
    private class HeldImaging(private val imaging: PageImaging) : PageImaging {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)

        override fun open(bytes: PageBytes, image: CheckedImage): PageDecoder {
            val decoder = imaging.open(bytes, image)
            return object : PageDecoder by decoder {
                override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
                    entered.complete(Unit)
                    check(release.await(30, TimeUnit.SECONDS)) { "Decoding was never let go." }
                    return decoder.decode(top, bottom, sample)
                }
            }
        }
    }

    private fun session(
        references: List<PageReference>, resources: ReaderResources, mode: ReadingMode, start: PageAnchor? = null, origin: ChapterOrigin = ChapterOrigin.Source,
        imaging: PageImaging = AndroidPageImaging(), pages: () -> ChapterPages,
    ) = ReaderSession(
        title = "WebP",
        chapterId = ChapterId("c"),
        resources = resources,
        imaging = imaging,
        scope = scope,
        load = {
            LoadedChapter(
                ChapterId("c"), 0, ManifestRevision(ManifestRevisionId("r"), ChapterId("c"), 1, references, null), start, pages(),
                mode = mode, direction = ReadingDirection.LeftToRight, origin = origin,
            )
        },
        save = { saves += it },
        mark = { _, _, _ -> error("Nothing was marked read.") },
    )

    private suspend fun ReaderSession.shows(number: Int): VisiblePage = withTimeout(30_000) {
        (view.first { view -> view is ReaderView.Showing && view.pages.any { it.number == number && it.failure == null && it.tiles.isNotEmpty() } } as ReaderView.Showing)
            .pages.first { it.number == number }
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
        assertTrue(File(directory, "pages").listFiles().isNullOrEmpty(), "A page file was left behind.")
    }

    @Test
    fun archiveOfWebpPagesOpensInTheMiddleOfATallOne() = runBlocking {
        val archive = File(directory, "Strip.cbz")
        ZipOutputStream(archive.outputStream()).use { zip ->
            for ((name, data) in listOf("1.webp" to striped(800, 600), "2.webp" to striped(800, 16_000), "3.webp" to striped(800, 600, first = 30))) {
                zip.putNextEntry(ZipEntry(name).apply { method = ZipEntry.STORED; size = data.size.toLong(); crc = CRC32().apply { update(data) }.value })
                zip.write(data)
            }
        }
        val indexer = LocalChapterIndexer()
        val references = indexer.indexArchive(archive.toPath()).toImport("chapter", null, null).pages.mapIndexed { ordinal, page ->
            PageReference(PageId("p$ordinal"), ordinal, page.entryName, page.sourceOrdinal, page.contentSha256, page.failure, page.size, page.orientation)
        }
        assertEquals(listOf(null, null, null), references.map { it.failure })
        val resources = resources()
        val session = session(references, resources, ReadingMode.Continuous, PageAnchor(PageId("p1"), 0.45), origin = ChapterOrigin.Files) { indexer.archivePages { FileChannel.open(archive.toPath()) } }
        session.setViewport(400, 500)

        val tile = session.shows(2).tiles.first().image.asAndroidBitmap()

        assertTrue((6..9).any { index -> runCatching { assertClose(color(index), tile.getPixel(tile.width / 2, tile.height / 2), 10, "") }.isSuccess })
        session.closeAndCheckNothingIsKept(resources)
    }

    @Test
    fun pageWhoseDataEndsEarlyKeepsTheChapterUnreadUntilItsNewImageIsAccepted() = runBlocking {
        val whole = List(4) { striped(400, 600, band = 60, first = it * 10, noise = true) }
        var files = whole.mapIndexed { index, file -> if (index == 1) shortened(file, "VP8 ", 0.9) else file }
        val resources = resources()
        fun open(digests: PageDigests) = session(List(4, ::reference), resources, ReadingMode.SinglePage) {
            RemotePages(ChapterIndexLimits(), { page -> files[page.ordinal].let { RemotePageImage(ByteArrayInputStream(it), it.size.toLong()) } }, digests)
        }.apply { setViewport(400, 600) }
        val session = open(firstDigests())
        session.shows(1)
        session.turn(forward = true)
        session.drawUntil { (session.view.value as? ReaderView.Showing)?.pages?.any { it.number == 2 && it.failure != null } == true }
        for (number in 3..4) {
            session.turn(forward = true)
            session.shows(number)
        }

        session.drawUntil { (session.view.value as? ReaderView.Showing)?.problem != null }
        assertEquals("Page 2: This page can't be decoded.", (session.view.value as ReaderView.Showing).problem!!.message)

        files = whole
        session.retry()
        session.drawUntil { (session.view.value as? ReaderView.Showing)?.problem?.actions?.contains(ReaderAction.UseNewPages) == true }
        assertTrue(saves.none { it.completed }, "The chapter completed without all of a page.")
        session.closeAndCheckNothingIsKept(resources)

        // Accepting the new pages opens them as a revision without digests.
        val accepted = open(firstDigests())
        accepted.shows(1)
        for (number in 2..4) {
            accepted.turn(forward = true)
            accepted.shows(number)
        }
        accepted.drawUntil { saves.any { it.completed } }
        accepted.closeAndCheckNothingIsKept(resources)
    }

    @Test
    fun closingWhileATallPageDecodesReleasesEverything() = runBlocking {
        val tall = striped(800, 16_000, noise = true)
        repeat(5) {
            val resources = resources()
            val imaging = HeldImaging(AndroidPageImaging())
            val session = session(listOf(reference(0)), resources, ReadingMode.Continuous, imaging = imaging) { RemotePages(ChapterIndexLimits(), { RemotePageImage(ByteArrayInputStream(tall), tall.size.toLong()) }, firstDigests()) }
            session.setViewport(400, 500)
            withTimeout(30_000) { imaging.entered.await() }
            val closing = async(Dispatchers.Default) { session.close() }
            delay(100)
            assertFalse(closing.isCompleted, "Closing did not wait for the decoder.")
            assertTrue(resources.tileBytes.inUse > 0)
            imaging.release.countDown()
            withTimeout(30_000) { closing.await() }
            session.closeAndCheckNothingIsKept(resources)
        }
    }

    private companion object {
        /** The size of [rows]. */
        const val WIDTH = 64
        const val HEIGHT = 4000

        /** What the rest of the process may allocate while a band decodes. */
        const val UNRELATED = 2L * 1024 * 1024

        /** A lossless page whose every pixel [rowsAt] gives. */
        val rows: ByteArray = Base64.decode(
            "UklGRuYAAABXRUJQVlA4TNoAAAAvP8DnA80BRFL7a+8Q0f/QDiAI/98eouD9DxkUR5ISAZp/4jw9WifgEPyxFG/aLVi+onb8f4f/7/D/Hf6/w/" +
            "93+P8O/9/h/zv8f4f/7/D/Hf6/w/93+P8O/9/h/zv8f4f/7/D/Hf6/w/93+P8O/9/h/zv8f4f/7/D/Hf6/w/93+P8O/9/h/zv8f4f/7/D/Hf6/" +
            "w/93+P8O/9/h/zv8f4f/7/D/Hf6/w/93+P8O/9/h/zv8f4f/7/D/Hf6/w/93+P8O/9/h/zv8f4f/7/D/Hf6/w/93Fv87/H/nAw==",
            Base64.DEFAULT,
        )

        /** A lossless page of 2000 × 3000 pixels of one colour. */
        val solid: ByteArray = Base64.decode(
            "UklGRiIBAABXRUJQVlA4TBYBAAAvz8ftAgdQiirUo/8BBW3bMOUPvzuO6H+G//znP//5z3/+85///Oc///nPf/7zn//85z//+c9//vOf//znP/" +
            "/5z3/+85///Oc///nPf/7zn//85z//+c9//vOf//znP//5z3/+85///Oc///nPf/7zn//85z//+c9//vOf//znP//5z3/+85///Oc///nPf/7z" +
            "n//85z//+c9//vOf//znP//5z3/+85///Oc///nPf/7zn//85z//+c9//vOf//znP//5z3/+85///Oc///nPf/7zn//85z//+c9//vOf//znP/" +
            "/5z3/+85///Oc///nPf/7zn//85z//+c9//vOf//znP//5z3/+85///Oc///nPf/63DA==",
            Base64.DEFAULT,
        )
    }
}
