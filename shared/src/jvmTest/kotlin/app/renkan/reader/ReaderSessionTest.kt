package app.renkan.reader

import androidx.compose.ui.graphics.asComposeImageBitmap
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import app.renkan.library.index.PageSink
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ChapterKind
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.LocalChapterImport
import app.renkan.library.storage.LocalEditionImport
import app.renkan.library.storage.LocalPageImport
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageFailure
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.PageSize
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPositionUpdate
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import org.jetbrains.skia.Bitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A reading session lays pages out from the saved place, decodes what is visible within limits, and saves only settled movement. */
class ReaderSessionTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val directory = Files.createTempDirectory("renkan-session").toRealPath()
    private val revisionId = ManifestRevisionId("r1")
    private val chapterId = ChapterId("c1")

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.toFile().deleteRecursively()
    }

    private fun page(index: Int, width: Int = 800, height: Int = 1200, failure: PageFailure? = null, digest: String? = "%064x".format(index), sized: Boolean = true) =
        PageReference(PageId("p$index"), index, "$index.png", index, digest, failure, if (sized && failure == null) PageSize(width, height, 1000) else null)

    private fun revision(pages: List<PageReference>) = ManifestRevision(revisionId, chapterId, 1, pages, null)

    private fun resources(decoders: Int = 2, tileBytes: Long = 64L shl 20, tileBytesTarget: Long = 1L shl 20) =
        resources(ReaderLimits(decoders = decoders, inputBytes = 1L shl 20, pageInMemoryBytes = 1L shl 20, tileBytes = tileBytes, tileBytesTarget = tileBytesTarget))

    private fun resources(limits: ReaderLimits) = ReaderResources(limits, ArchiveStaging(directory.resolve("pages"), Long.MAX_VALUE))

    /**
     * Pages whose bytes are their names, and whose images have the recorded sizes unless [actual]
     * says otherwise. A page named in [held] is read once its gate completes.
     */
    private class FakePages(
        private val actual: Map<String, Pair<Int, Int>> = emptyMap(),
        private val changed: Set<String> = emptySet(),
        private val wholeImageBytes: Long = 0,
        private val wholeImageBytesOf: Map<String, Long> = emptyMap(),
        private val held: Map<String, CompletableDeferred<Unit>> = emptyMap(),
        private val closeFailure: Exception? = null,
    ) : ChapterPages {
        val reads: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var closed = false

        override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
            reads += page.entryName
            held[page.entryName]?.await()
            if (page.entryName in changed) throw ChapterChangedException("${page.entryName} changed.")
            val bytes = page.entryName.encodeToByteArray()
            sink.begin(bytes.size.toLong())
            sink.write(bytes, 0, bytes.size)
            val (width, height) = actual[page.entryName] ?: (page.size!!.width to page.size.height)
            return CheckedImage(ImageFormat.Png, width, height, bytes.size.toLong(), wholeImageBytesOf[page.entryName] ?: wholeImageBytes)
        }

        override fun close() {
            closed = true
            closeFailure?.let { throw it }
        }
    }

    /**
     * Decoders that report the checked size and produce blank bands, recording every request. A
     * decode waits for [gate], and for the gate of its page in [pageGates], and calls [during].
     */
    private class FakeImaging(
        private val gate: CountDownLatch? = null,
        private val extraBytes: Int = 0,
        private val pageGates: Map<String, CountDownLatch> = emptyMap(),
        private val during: (Decode) -> Unit = {},
    ) : PageImaging {
        class Decode(val page: String, val top: Int, val bottom: Int, val sample: Int, val width: Int) {
            val pixels: Long get() = ((width + sample - 1) / sample).toLong() * ((bottom - top + sample - 1) / sample)
        }

        val decodes: MutableList<Decode> = Collections.synchronizedList(mutableListOf())
        val open = AtomicInteger()
        val opened = AtomicInteger()
        val mostOpen = AtomicInteger()
        val produced = AtomicInteger()
        val disposed = AtomicInteger()
        val disposedTwice = AtomicInteger()
        val decoding = CompletableDeferred<Unit>()
        val decodingPage: Map<String, CompletableDeferred<Unit>> = pageGates.mapValues { CompletableDeferred() }

        override fun open(bytes: PageBytes, image: CheckedImage): PageDecoder {
            val name = (bytes as PageBytes.InMemory).bytes.decodeToString()
            opened.incrementAndGet()
            mostOpen.accumulateAndGet(open.incrementAndGet(), ::maxOf)
            return object : PageDecoder {
                override val width = image.width
                override val height = image.height
                override val extraBytesPerPixel = extraBytes

                override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
                    val decode = Decode(name, top, bottom, sample, width)
                    decodes += decode
                    decoding.complete(Unit)
                    decodingPage[name]?.complete(Unit)
                    during(decode)
                    gate?.await(10, TimeUnit.SECONDS)
                    pageGates[name]?.await(10, TimeUnit.SECONDS)
                    produced.incrementAndGet()
                    var done = false
                    val image = Bitmap().apply { allocN32Pixels((width + sample - 1) / sample, (bottom - top + sample - 1) / sample) }.asComposeImageBitmap()
                    return DecodedTile(image) {
                        if (done) disposedTwice.incrementAndGet() else disposed.incrementAndGet()
                        done = true
                    }
                }

                override fun close() {
                    open.decrementAndGet()
                }
            }
        }
    }

    private class Saves(private val failWith: Exception? = null) {
        val updates: MutableList<ReadingPositionUpdate> = Collections.synchronizedList(mutableListOf())
        val attempts = AtomicInteger()

        suspend fun save(update: ReadingPositionUpdate) {
            attempts.incrementAndGet()
            failWith?.let { throw it }
            updates += update
        }
    }

    private fun session(
        pages: List<PageReference>,
        start: PageAnchor? = null,
        chapterPages: ChapterPages = FakePages(),
        imaging: PageImaging = FakeImaging(),
        resources: ReaderResources = resources(),
        saves: Saves = Saves(),
        generation: Long = 3,
        load: (suspend () -> LoadedChapter)? = null,
        scope: CoroutineScope = this.scope,
    ) = ReaderSession(
        title = "Chapter",
        resources = resources,
        imaging = imaging,
        scope = scope,
        load = load ?: { LoadedChapter(chapterId, generation, revision(pages), start, chapterPages) },
        save = saves::save,
    )

    private suspend fun ReaderSession.showing(predicate: (ReaderView.Showing) -> Boolean = { true }): ReaderView.Showing =
        withTimeout(10_000) { view.first { it is ReaderView.Showing && predicate(it) } as ReaderView.Showing }

    private suspend fun ReaderSession.drawn(): ReaderView.Showing =
        showing { shown -> shown.pages.all { it.failure != null || it.tiles.isNotEmpty() } }

    /** Waits until bands cover the view of [viewHeight] pixels without failures. */
    private suspend fun ReaderSession.rendered(viewHeight: Int): ReaderView.Showing =
        showing { shown -> shown.pages.all { it.covers(viewHeight.toFloat()) } }

    private fun VisiblePage.covers(viewHeight: Float): Boolean {
        var from = maxOf(0f, -top)
        val to = minOf(height, viewHeight - top)
        for (tile in tiles.sortedBy { it.top }) if (tile.top <= from + 0.5f) from = maxOf(from, tile.top + tile.height)
        return failure == null && from >= to - 0.5f
    }

    private val pages = (0 until 8).map { page(it) }

    @Test
    fun savedPlaceIsShownFirstWithoutReadingTheCover() = runBlocking {
        val pagesObject = FakePages()
        val imaging = FakeImaging()
        val saves = Saves()
        val session = session(pages, start = PageAnchor(PageId("p5"), 0.5), chapterPages = pagesObject, imaging = imaging, saves = saves)

        assertEquals(ReaderView.Opening, session.view.value)
        session.setViewport(400, 600)
        val first = session.showing()

        assertEquals(6, first.pages.first().number)
        assertEquals(-300f, first.pages.first().top)
        session.rendered(600)
        assertTrue("0.png" !in pagesObject.reads, "The cover was read: ${pagesObject.reads}")
        assertTrue(imaging.decodes.none { it.page == "0.png" })
        session.close()
        assertEquals(emptyList(), saves.updates)
    }

    @Test
    fun openingResizingAndSettlingWithoutMovingSaveNothing() = runBlocking {
        val saves = Saves()
        val session = session(pages, start = PageAnchor(PageId("p2"), 0.25), saves = saves)

        session.setViewport(400, 600)
        session.rendered(600)
        session.setViewport(900, 500)
        val resized = session.showing { it.pages.first().height == 1350f }
        session.settle()
        session.close()

        assertEquals(3, resized.pages.first().number)
        assertEquals(-337.5f, resized.pages.first().top)
        assertEquals(0, saves.attempts.get())
    }

    @Test
    fun settledScrollingSavesTheAnchorOnceWithLayoutAndSessionState() = runBlocking {
        val saves = Saves()
        val session = session(pages, saves = saves, generation = 7)
        session.setViewport(400, 600)
        session.rendered(600)

        assertEquals(0f, session.scrollBy(-50f))
        repeat(3) { assertEquals(250f, session.scrollBy(250f)) }
        delay(100)
        assertEquals(0, saves.attempts.get())
        session.settle()
        session.close()

        val update = saves.updates.single()
        assertEquals(ReadingPositionUpdate(chapterId, 7, revisionId, update.position), update)
        assertEquals(PageAnchor(PageId("p1"), 0.25), update.position.anchor)
        assertEquals(ReadingMode.Continuous, update.position.mode)
        assertEquals(ReadingDirection.TopToBottom, update.position.direction)
    }

    @Test
    fun scrollingStopsAtTheEndOfTheChapter() = runBlocking {
        val session = session(pages.take(2))
        session.setViewport(400, 600)
        session.rendered(600)

        assertEquals(600f, session.scrollBy(10_000f))
        assertEquals(0f, session.scrollBy(1f))
        session.close()
    }

    @Test
    fun refusedSaveShowsANoticeAndLaterPlacesAreNotSaved() = runBlocking {
        val saves = Saves(failWith = LibraryStaleStateException("revised"))
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(100f)
        session.settle()
        val refused = session.showing { it.notice != null }
        session.scrollBy(100f)
        session.settle()
        delay(100)
        session.close()

        assertNotNull(refused.notice)
        assertEquals(1, saves.attempts.get())
    }

    @Test
    fun chapterRevisedInTheLibraryStopsSavingWithANotice() = runBlocking {
        val saves = Saves()
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.markChanged()
        val changed = session.showing { it.notice != null }
        session.scrollBy(100f)
        session.settle()
        session.close()

        assertNotNull(changed.notice)
        assertEquals(0, saves.attempts.get())
    }

    @Test
    fun chapterThatCannotBeOpenedShowsWhy() = runBlocking {
        val session = session(pages, load = { throw java.io.FileNotFoundException("gone") })
        session.setViewport(400, 600)

        val failed = withTimeout(10_000) { session.view.first { it is ReaderView.Failed } }
        assertIs<ReaderView.Failed>(failed)
        session.close()
    }

    @Test
    fun pagesThatChangedOrCannotBeShownSayWhyAndTheRestAreDrawn() = runBlocking {
        val shown = listOf(page(0, height = 400), page(1, height = 400), page(2, failure = PageFailure.DamagedImage), page(3, digest = null))
        val session = session(shown, chapterPages = FakePages(changed = setOf("1.png")))
        session.setViewport(800, 2100)

        val drawn = session.drawn()

        assertEquals(listOf(1, 2, 3, 4), drawn.pages.map { it.number })
        assertNull(drawn.pages[0].failure)
        assertTrue(drawn.pages[0].tiles.isNotEmpty())
        drawn.pages.drop(1).forEach { assertNotNull(it.failure, "Page ${it.number} has no failure") }
        session.close()
    }

    @Test
    fun tallStripIsDecodedInBoundedBandsAtTheViewWidth() = runBlocking {
        val imaging = FakeImaging()
        val target = 1L shl 20
        val session = session(listOf(page(0, 1200, 30_000)), imaging = imaging, resources = resources(tileBytesTarget = target))
        session.setViewport(600, 800)
        session.rendered(800)
        session.scrollBy(6_000f)
        session.rendered(800)
        session.close()

        assertTrue(imaging.decodes.isNotEmpty())
        imaging.decodes.forEach { decode ->
            assertEquals(2, decode.sample)
            val bytes = 600L * ((decode.bottom - decode.top) / decode.sample) * 4
            assertTrue(bytes <= target, "A band of ${decode.bottom - decode.top} rows exceeds the tile target.")
        }
        assertTrue(imaging.decodes.none { it.top == 0 && it.bottom == 30_000 })
        assertTrue(imaging.decodes.any { it.top >= 12_000 })
    }

    @Test
    fun closingReleasesEveryBudgetAndDisposesEveryTileOnce() = runBlocking {
        val resources = resources()
        val imaging = FakeImaging()
        val pagesObject = FakePages()
        val session = session(pages, chapterPages = pagesObject, imaging = imaging, resources = resources)
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(2_000f)
        session.rendered(600)

        session.close()

        assertEquals(0, resources.tileBytes.inUse)
        assertEquals(0, resources.inputBytes.inUse)
        assertEquals(0, resources.decoders.inUse)
        assertEquals(0, imaging.open.get())
        assertEquals(imaging.produced.get(), imaging.disposed.get())
        assertEquals(0, imaging.disposedTwice.get())
        assertTrue(pagesObject.closed)
    }

    @Test
    fun closingWhileATileDecodesWaitsForItAndDisposesTheResult() = runBlocking {
        val gate = CountDownLatch(1)
        val resources = resources()
        val imaging = FakeImaging(gate)
        val session = session(pages, imaging = imaging, resources = resources)
        session.setViewport(400, 600)
        withTimeout(10_000) { imaging.decoding.await() }

        val closing = scope.launch { session.close() }
        delay(100)
        assertTrue(closing.isActive, "Closing finished while a decode was running.")
        gate.countDown()
        withTimeout(10_000) { closing.join() }

        assertEquals(0, resources.tileBytes.inUse)
        assertEquals(0, resources.decoders.inUse)
        assertEquals(0, imaging.open.get())
        assertEquals(imaging.produced.get(), imaging.disposed.get())
        assertEquals(0, imaging.disposedTwice.get())
    }

    @Test
    fun decoderSlotsAreSharedByEverySession() = runBlocking {
        val resources = resources(decoders = 1)
        val imaging = FakeImaging()
        val short = (0 until 6).map { page(it, height = 200) }
        val first = session(short, imaging = imaging, resources = resources)
        val second = session(short, imaging = imaging, resources = resources)
        first.setViewport(800, 1200)
        second.setViewport(800, 1200)

        first.rendered(1200)
        second.rendered(1200)
        first.close()
        second.close()

        assertEquals(1, imaging.mostOpen.get())
        assertEquals(0, resources.decoders.inUse)
    }

    @Test
    fun tileLargerThanTheWholeBudgetFailsOnlyItsPage() = runBlocking {
        val resources = resources(tileBytes = 2L shl 20, tileBytesTarget = 1L shl 20)
        val session = session(listOf(page(0, height = 400), page(1, height = 400)), chapterPages = FakePages(wholeImageBytes = 4L shl 20), resources = resources)
        session.setViewport(800, 1000)

        val drawn = session.drawn()

        assertTrue(drawn.pages.all { it.failure != null })
        session.close()
        assertEquals(0, resources.tileBytes.inUse)
    }

    @Test
    fun pageOfUnknownSizeTakesItsDecodedSizeWithoutMovingThePlace() = runBlocking {
        val unsized = listOf(page(0, sized = false), page(1), page(2))
        val session = session(unsized, start = PageAnchor(PageId("p1"), 0.5), chapterPages = FakePages(actual = mapOf("0.png" to (800 to 4000))))
        session.setViewport(400, 600)
        val first = session.showing()
        assertEquals(2, first.pages.first().number)
        assertEquals(-300f, first.pages.first().top)

        session.scrollBy(-400f)
        val revealed = session.showing { shown -> shown.pages.any { it.number == 1 && it.height == 2000f } }
        session.close()

        assertEquals(1, revealed.pages.first().number)
    }

    @Test
    fun decodedSizeDifferentFromTheLibraryFailsThePage() = runBlocking {
        val session = session(listOf(page(0, height = 400)), chapterPages = FakePages(actual = mapOf("0.png" to (800 to 500))))
        session.setViewport(800, 600)

        val drawn = session.drawn()

        assertNotNull(drawn.pages.single().failure)
        session.close()
    }

    @Test
    fun bandDecodedWhileTheViewNarrowsIsKeptWhenItsReductionIsTheSame() = runBlocking {
        val gate = CountDownLatch(1)
        val imaging = FakeImaging(gate)
        val session = session(listOf(page(0, 800, 1200)), imaging = imaging)
        session.setViewport(400, 600)
        withTimeout(10_000) { imaging.decoding.await() }

        session.setViewport(390, 600)
        gate.countDown()

        session.rendered(600)
        session.close()
        assertTrue(imaging.decodes.all { it.sample == 2 })
    }

    @Test
    fun viewTooLargeForThePixelBudgetAtFullWidthIsDecodedSmaller() = runBlocking {
        val resources = resources(tileBytes = 64L shl 20, tileBytesTarget = 2L shl 20)
        val imaging = FakeImaging()
        val session = session(listOf(page(0, 2800, 20_000)), imaging = imaging, resources = resources)
        session.setViewport(1440, 3120)

        session.rendered(3120)
        session.close()

        assertTrue(imaging.decodes.all { it.sample == 2 }, "Samples: ${imaging.decodes.map { it.sample }}")
        assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
    }

    @Test
    fun sessionOpenedWhileAnotherClosesWaitsForItsDecoderSlot() = runBlocking {
        val gate = CountDownLatch(1)
        val resources = resources(decoders = 1)
        val imaging = FakeImaging(gate)
        val closing = session(pages, imaging = imaging, resources = resources)
        closing.setViewport(400, 600)
        withTimeout(10_000) { imaging.decoding.await() }

        val closed = scope.launch { closing.close() }
        val next = session(pages, imaging = imaging, resources = resources)
        next.setViewport(400, 600)
        next.showing()
        delay(200)
        val openedWhileClosing = imaging.mostOpen.get()
        val decodedWhileClosing = imaging.decodes.size
        gate.countDown()
        withTimeout(10_000) { closed.join() }
        next.rendered(600)
        next.close()

        assertEquals(1, openedWhileClosing)
        assertEquals(1, decodedWhileClosing)
        assertEquals(1, imaging.mostOpen.get())
        assertEquals(0, resources.decoders.inUse)
        assertEquals(0, resources.tileBytes.inUse)
    }

    /** Waits until every visible page is covered by bands or says why it cannot be shown, failing the test after [millis]. */
    private suspend fun ReaderSession.coveredOrFailed(viewHeight: Int, millis: Long = 3_000): ReaderView.Showing {
        val shown = withTimeoutOrNull(millis) {
            view.first { it is ReaderView.Showing && it.pages.all { page -> page.failure != null || page.covers(viewHeight.toFloat()) } }
        }
        return assertIs<ReaderView.Showing>(shown, "The view was still incomplete: ${view.value}")
    }

    private fun assertReleased(resources: ReaderResources) {
        assertEquals(0, resources.tileBytes.inUse, "Pixel bytes still reserved")
        assertEquals(0, resources.decoders.inUse, "Decoder slots still reserved")
        assertEquals(0, resources.inputBytes.inUse, "Page bytes still reserved")
    }

    @Test
    fun interlacedStripWhoseDecodingCannotFitBesideTheViewOnAndroidSaysSoInsteadOfWaiting() = runBlocking {
        val resources = resources(ReaderLimits.Android)
        val strip = page(0, 1024, 15_616)
        val session = session(listOf(strip), chapterPages = FakePages(wholeImageBytes = 1024L * 15_616 * 4), resources = resources)
        session.setViewport(1024, 1024)

        val shown = session.coveredOrFailed(1024)
        session.close()

        assertNotNull(shown.pages.single().failure)
        assertReleased(resources)
    }

    @Test
    fun interlacedStripWhoseDecodingCannotFitBesideTheViewOnDesktopSaysSoInsteadOfWaiting() = runBlocking {
        val resources = resources(ReaderLimits.Desktop)
        val strip = page(0, 1024, 30_976)
        val imaging = FakeImaging(extraBytes = 8)
        val session = session(listOf(strip), chapterPages = FakePages(wholeImageBytes = 1024L * 30_976 * 4), imaging = imaging, resources = resources)
        session.setViewport(1024, 1024)

        val shown = session.coveredOrFailed(1024)
        session.close()

        assertNotNull(shown.pages.single().failure)
        assertReleased(resources)
    }

    @Test
    fun interlacedPageThatFitsBesideTheViewIsShownWithinTheBudget() = runBlocking {
        val resources = resources(ReaderLimits.Android)
        val session = session(listOf(page(0, 1024, 4096)), chapterPages = FakePages(wholeImageBytes = 16L shl 20), resources = resources)
        session.setViewport(1024, 1024)

        session.rendered(1024)
        session.close()

        assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        assertReleased(resources)
    }

    @Test
    fun pageWhoseDecodingCannotFitBesideAnotherVisiblePageSaysSoWhileTheOtherIsShown() = runBlocking {
        val resources = resources(ReaderLimits.Android)
        val pages = listOf(page(0, 1024, 8192), page(1, 1024, 8192))
        val chapterPages = FakePages(wholeImageBytesOf = mapOf("1.png" to (59L shl 20)))
        val session = session(pages, start = PageAnchor(PageId("p0"), 0.95), chapterPages = chapterPages, resources = resources)
        session.setViewport(1024, 1024)

        val shown = session.coveredOrFailed(1024)
        session.close()

        assertEquals(listOf(1, 2), shown.pages.map { it.number })
        assertNull(shown.pages[0].failure)
        assertReleased(resources)
    }

    @Test
    fun bandDecodedAheadOfTheViewGivesWayToAVisibleBandWaitingForRoom() = runBlocking {
        val target = 1L shl 20
        val resources = resources(decoders = 2, tileBytes = target * 11 / 2, tileBytesTarget = target)
        val readVisible = CompletableDeferred<Unit>()
        val aheadGate = CountDownLatch(1)
        val imaging = FakeImaging(extraBytes = 8, pageGates = mapOf("0.png" to aheadGate))
        val pages = listOf(page(0, 256, 4096), page(1, 256, 4096))
        val chapterPages = FakePages(wholeImageBytesOf = mapOf("1.png" to 2 * target), held = mapOf("1.png" to readVisible))
        val session = session(pages, start = PageAnchor(PageId("p1"), 0.0), chapterPages = chapterPages, imaging = imaging, resources = resources)
        try {
            session.setViewport(256, 256)
            withTimeout(3_000) { imaging.decodingPage.getValue("0.png").await() }
            readVisible.complete(Unit)
            withTimeout(3_000) { while (!resources.tileBytes.isContended) delay(5) }
            aheadGate.countDown()

            session.coveredOrFailed(256)
            assertTrue(session.view.value.let { it is ReaderView.Showing && it.pages.last().failure == null })
        } finally {
            aheadGate.countDown()
            readVisible.complete(Unit)
            session.close()
        }
        assertReleased(resources)
    }

    @Test
    fun decodingReservesTheBytesTheDecoderWorksWithUntilTheBandIsReady() = runBlocking {
        val resources = resources(ReaderLimits.Desktop)
        val reservedWhileDecoding = Collections.synchronizedList(mutableListOf<Pair<Long, Long>>())
        val imaging = FakeImaging(extraBytes = 12, during = { decode -> reservedWhileDecoding += resources.tileBytes.inUse to decode.pixels * (4 + 12) })
        val session = session(listOf(page(0, 1024, 1024)), imaging = imaging, resources = resources)
        session.setViewport(1024, 1024)

        session.rendered(1024)
        session.close()

        assertTrue(reservedWhileDecoding.isNotEmpty())
        reservedWhileDecoding.forEach { (reserved, needed) -> assertTrue(reserved >= needed, "Reserved $reserved of the $needed bytes a band needs while decoding.") }
    }

    @Test
    fun furthestPlaceSettledWhileASaveWaitsIsStoredWithTheLatestPlace() = runBlocking {
        val path = directory.resolve("library.db").toString()
        val chapter = LocalChapterImport("local/Strip.cbz", "1", null, listOf(LocalPageImport("1.png", 0, "a".repeat(64), size = PageSize(800, 10_000, 100))), kind = ChapterKind.Archive)
        val (id, revision) = LibraryDatabase.open(path).let { db ->
            try {
                val imported = db.write { it.importEdition(LocalEditionImport("Strip", null, null, listOf(chapter))) }.chapters.single()
                imported.chapterId to db.read { it.manifestRevisions(imported.chapterId).last() }
            } finally {
                db.close()
            }
        }
        val db = LibraryDatabase.open(path)
        val saving = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val session = ReaderSession(
            title = "Strip",
            resources = resources(),
            imaging = FakeImaging(),
            scope = scope,
            load = { LoadedChapter(id, 0, revision, null, FakePages()) },
            save = { update ->
                saving.complete(Unit)
                proceed.await()
                db.write { it.saveReadingPosition(update) }
            },
        )
        try {
            session.setViewport(800, 1000)
            session.rendered(1000)
            session.scrollBy(1000f)
            session.settle()
            withTimeout(3_000) { saving.await() }
            session.scrollBy(6000f)
            session.settle()
            session.scrollBy(-4000f)
            session.settle()
        } finally {
            proceed.complete(Unit)
            session.close()
            db.close()
        }

        val stored = LibraryDatabase.open(path).let { reopened ->
            try {
                reopened.read { it.readingProgress(id) }
            } finally {
                reopened.close()
            }
        }
        assertEquals(0.3, assertNotNull(stored.position).anchor.offset, 1e-9)
        assertEquals(0.7, assertNotNull(stored.furthest).offset, 1e-9)
    }

    @Test
    fun closingWaitsForWorkOfPagesThatLeftTheViewAndClearsTheTilesOnShow() = runBlocking {
        val gate = CountDownLatch(1)
        val resources = resources(decoders = 1)
        val imaging = FakeImaging(gate)
        val session = session(pages, imaging = imaging, resources = resources)
        session.setViewport(400, 600)
        withTimeout(3_000) { imaging.decoding.await() }
        session.scrollBy(3_600f)

        val closing = scope.launch { session.close() }
        try {
            delay(300)
            assertTrue(closing.isActive, "Closing returned while ${resources.decoders.inUse} decoders and ${resources.tileBytes.inUse} pixel bytes were held.")
        } finally {
            gate.countDown()
            withTimeout(3_000) { closing.join() }
        }

        assertReleased(resources)
        assertEquals(0, imaging.open.get())
        assertEquals(imaging.produced.get(), imaging.disposed.get())
        assertEquals(0, imaging.disposedTwice.get())
        assertTrue((session.view.value as? ReaderView.Showing)?.pages.orEmpty().all { it.tiles.isEmpty() }, "Closed view still shows tiles: ${session.view.value}")
    }

    @Test
    fun closingAgainWaitsUntilTheSaveInProgressAndTheLastSettledPlaceAreWritten() = runBlocking {
        val saving = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val saved = Collections.synchronizedList(mutableListOf<Double>())
        val session = ReaderSession(
            title = "Chapter",
            resources = resources(),
            imaging = FakeImaging(),
            scope = scope,
            load = { LoadedChapter(chapterId, 0, revision(pages), null, FakePages()) },
            save = { update ->
                saving.complete(Unit)
                proceed.await()
                saved += update.position.anchor.offset
            },
        )
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(150f)
        session.settle()
        withTimeout(3_000) { saving.await() }
        session.scrollBy(300f)
        session.settle()

        val first = scope.launch { session.close() }
        delay(100)
        val second = scope.launch { session.close() }
        try {
            delay(200)
            assertTrue(first.isActive && second.isActive, "A close returned while a save was still waiting.")
        } finally {
            proceed.complete(Unit)
            withTimeout(3_000) { joinAll(first, second) }
        }

        assertEquals(listOf(0.25, 0.75), saved.toList())
    }

    @Test
    fun pagesThatFailToCloseStillLetTheSessionReleaseEverything() = runBlocking {
        val resources = resources()
        val imaging = FakeImaging()
        val chapterPages = FakePages(closeFailure = java.io.IOException("The archive could not be closed."))
        val session = session(pages, chapterPages = chapterPages, imaging = imaging, resources = resources)
        session.setViewport(400, 600)
        session.rendered(600)

        runCatching { session.close() }

        assertTrue(chapterPages.closed)
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
    }

    @Test
    fun viewResizedAwayAndBackWhileABandDecodesEndsFullyCovered() = runBlocking {
        val gate = CountDownLatch(1)
        val imaging = FakeImaging(gate)
        val session = session(listOf(page(0, 1200, 30_000)), imaging = imaging)
        try {
            session.setViewport(1024, 768)
            withTimeout(3_000) { imaging.decoding.await() }
            session.setViewport(480, 768)
            session.setViewport(1024, 768)
            gate.countDown()

            session.coveredOrFailed(768)
            assertTrue((session.view.value as ReaderView.Showing).pages.all { it.failure == null })
        } finally {
            gate.countDown()
            session.close()
        }
    }

    /** An Android-sized strip below a short page, as when a tall interlaced page follows an ordinary one. */
    private val stripAfterAPage = listOf(page(0, 1024, 8192), page(1, 1024, 15_616))

    @Test
    fun visibleBandWaitingForRoomGivesWayWhenABandDecodedAheadComesIntoView() = runBlocking {
        val resources = resources(ReaderLimits.Android)
        val stripRead = CompletableDeferred<Unit>()
        val aheadGate = CountDownLatch(1)
        val imaging = FakeImaging(pageGates = mapOf("0.png" to aheadGate))
        val chapterPages = FakePages(wholeImageBytesOf = mapOf("1.png" to (61L shl 20)), held = mapOf("1.png" to stripRead))
        val session = session(stripAfterAPage, start = PageAnchor(PageId("p1"), 0.0), chapterPages = chapterPages, imaging = imaging, resources = resources)
        try {
            session.setViewport(1024, 256)
            withTimeout(3_000) { imaging.decodingPage.getValue("0.png").await() }
            stripRead.complete(Unit)
            withTimeout(3_000) { while (!resources.tileBytes.isContended) delay(5) }
            assertEquals(-64f, session.scrollBy(-64f))
            session.showing { it.pages.size == 2 && it.pages.last().failure != null }
            aheadGate.countDown()

            val shown = session.coveredOrFailed(256)
            assertEquals(listOf(1, 2), shown.pages.map { it.number })
            assertTrue(shown.pages[0].covers(256f), "The page above is not shown: $shown")
            assertNotNull(shown.pages[1].failure)
            assertTrue(!resources.tileBytes.isContended, "A band still waits for room.")
        } finally {
            aheadGate.countDown()
            stripRead.complete(Unit)
            session.close()
        }
        assertReleased(resources)
    }

    @Test
    fun visibleBandWaitingForRoomGivesWayWhenAnotherPageComesIntoView() = runBlocking {
        val resources = resources(ReaderLimits.Android)
        val elsewhere = assertNotNull(resources.tileBytes.tryReserve(2L shl 20))
        val aboveRead = CompletableDeferred<Unit>()
        val chapterPages = FakePages(wholeImageBytesOf = mapOf("1.png" to (61L shl 20)), held = mapOf("0.png" to aboveRead))
        val session = session(stripAfterAPage, start = PageAnchor(PageId("p1"), 0.0), chapterPages = chapterPages, resources = resources)
        try {
            session.setViewport(1024, 256)
            withTimeout(3_000) { while (!resources.tileBytes.isContended) delay(5) }
            assertEquals(-64f, session.scrollBy(-64f))
            aboveRead.complete(Unit)

            val shown = session.coveredOrFailed(256)
            assertTrue(shown.pages[0].covers(256f), "The page above is not shown: $shown")
            assertNotNull(shown.pages[1].failure)
        } finally {
            aboveRead.complete(Unit)
            session.close()
            elsewhere.release()
        }
        assertReleased(resources)
    }

    @Test
    fun bandScrolledOutOfViewMakesRoomForAVisibleBandWaitingBesideIt() = runBlocking {
        val resources = resources(ReaderLimits.Android)
        val elsewhere = assertNotNull(resources.tileBytes.tryReserve(2L shl 20))
        val stripRead = CompletableDeferred<Unit>()
        val chapterPages = FakePages(wholeImageBytesOf = mapOf("1.png" to (59L shl 20)), held = mapOf("1.png" to stripRead))
        val session = session(stripAfterAPage, start = PageAnchor(PageId("p0"), 8128.0 / 8192), chapterPages = chapterPages, resources = resources)
        try {
            session.setViewport(1024, 128)
            session.showing { it.pages.first().covers(128f) }
            stripRead.complete(Unit)
            withTimeout(3_000) { while (!resources.tileBytes.isContended) delay(5) }
            assertEquals(100f, session.scrollBy(100f))

            val shown = session.coveredOrFailed(128)
            assertEquals(listOf(2), shown.pages.map { it.number })
            assertNull(shown.pages.single().failure)
        } finally {
            stripRead.complete(Unit)
            session.close()
            elsewhere.release()
        }
        assertReleased(resources)
    }

    @Test
    fun closingWhileAVisibleBandWaitsForRoomReleasesEverything() = runBlocking {
        val resources = resources(ReaderLimits.Android)
        val elsewhere = assertNotNull(resources.tileBytes.tryReserve(2L shl 20))
        val session = session(listOf(page(0, 1024, 15_616)), chapterPages = FakePages(wholeImageBytes = 61L shl 20), resources = resources)
        try {
            session.setViewport(1024, 256)
            withTimeout(3_000) { while (!resources.tileBytes.isContended) delay(5) }
            withTimeout(3_000) { session.close() }

            assertTrue(!resources.tileBytes.isContended)
            assertEquals(2L shl 20, resources.tileBytes.inUse)
            assertEquals(0, resources.decoders.inUse)
        } finally {
            elsewhere.release()
        }
        assertReleased(resources)
    }

    /**
     * Runs a session's coroutines one at a time on its own thread. Once the condition given to
     * [parkNextWhen] holds before a task, that task is set aside until [resume] while later tasks
     * still run, so its coroutine misses whatever changes in between.
     */
    private class ParkingDispatcher : CoroutineDispatcher(), AutoCloseable {
        private val thread = Executors.newSingleThreadExecutor { Thread(it, "reader-session-work").apply { isDaemon = true } }
        @Volatile private var condition: (() -> Boolean)? = null
        private var parkedTask: Runnable? = null
        val parked = CompletableDeferred<Unit>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            thread.execute {
                val park = condition
                if (park != null && park()) {
                    condition = null
                    parkedTask = block
                    parked.complete(Unit)
                } else {
                    block.run()
                }
            }
        }

        fun parkNextWhen(condition: () -> Boolean) {
            this.condition = condition
        }

        /** Waits until the tasks dispatched so far have run or been parked. */
        suspend fun settle() {
            val done = CompletableDeferred<Unit>()
            thread.execute { done.complete(Unit) }
            withTimeout(3_000) { done.await() }
        }

        /** Runs the parked task, and parks nothing later, so closing never waits for a parked task. */
        fun resume() {
            condition = null
            thread.execute { parkedTask?.also { parkedTask = null }?.run() }
        }

        override fun close() {
            thread.shutdown()
        }
    }

    @Test
    fun visibleBandWaitingForRoomSeesTheViewMoveAndReturnBeforeItLooks() = runBlocking {
        val work = ParkingDispatcher()
        val workScope = CoroutineScope(SupervisorJob() + work)
        val resources = resources(ReaderLimits.Android)
        val stripRead = CompletableDeferred<Unit>()
        val aboveGate = CountDownLatch(1)
        val imaging = FakeImaging(pageGates = mapOf("0.png" to aboveGate))
        val chapterPages = FakePages(wholeImageBytesOf = mapOf("1.png" to (61L shl 20)), held = mapOf("1.png" to stripRead))
        val session = session(stripAfterAPage, start = PageAnchor(PageId("p1"), 0.0), chapterPages = chapterPages, imaging = imaging, resources = resources, scope = workScope)
        try {
            session.setViewport(1024, 256)
            withTimeout(3_000) { imaging.decodingPage.getValue("0.png").await() }
            // The first step after the strip's band starts waiting for room is its watch for changes of view.
            work.parkNextWhen { resources.tileBytes.isContended }
            stripRead.complete(Unit)
            withTimeout(3_000) { work.parked.await() }
            assertEquals(-64f, session.scrollBy(-64f))
            aboveGate.countDown()
            session.showing { it.pages.size == 2 && it.pages.first().tiles.isNotEmpty() }
            assertEquals(64f, session.scrollBy(64f))
            work.resume()

            val shown = session.coveredOrFailed(256)
            assertEquals(listOf(2), shown.pages.map { it.number })
            assertNull(shown.pages.single().failure)
            assertTrue(!resources.tileBytes.isContended, "A band still waits for room.")
        } finally {
            aboveGate.countDown()
            stripRead.complete(Unit)
            work.resume()
            session.close()
            workScope.cancel()
            work.close()
        }
        assertReleased(resources)
    }

    @Test
    fun bandDroppedWhileTheViewMovedAndReturnedBeforeThePageLookedIsDecodedAgain() = runBlocking {
        val work = ParkingDispatcher()
        val workScope = CoroutineScope(SupervisorJob() + work)
        val resources = resources()
        val gate = CountDownLatch(1)
        val imaging = FakeImaging(gate)
        val session = session(listOf(page(0, 1200, 30_000)), imaging = imaging, resources = resources, scope = workScope)
        try {
            session.setViewport(1024, 768)
            withTimeout(3_000) { imaging.decoding.await() }
            work.settle()
            // The next step is the page noticing that the view moved.
            work.parkNextWhen { true }
            assertEquals(5_000f, session.scrollBy(5_000f))
            withTimeout(3_000) { work.parked.await() }
            gate.countDown()
            withTimeout(3_000) { while (imaging.disposed.get() == 0) delay(5) }
            assertEquals(-5_000f, session.scrollBy(-5_000f))
            work.resume()

            val shown = session.coveredOrFailed(768)
            assertNull(shown.pages.single().failure)
            // Bands near the view may still be decoding.
            assertEquals(2, synchronized(imaging.decodes) { imaging.decodes.count { it.top == 0 } }, "The first band was not decoded once more.")
        } finally {
            gate.countDown()
            work.resume()
            session.close()
            workScope.cancel()
            work.close()
        }
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
        assertEquals(0, imaging.disposedTwice.get())
    }

    @Test
    fun viewThatStaysStillDecodesEveryBandOfAPageWithOneOpening() = runBlocking {
        val imaging = FakeImaging()
        val session = session(listOf(page(0, 1200, 30_000)), imaging = imaging)
        try {
            session.setViewport(1024, 768)
            session.rendered(768)
            withTimeout(3_000) { while (imaging.open.get() > 0) delay(5) }
            delay(200)

            assertEquals(1, imaging.opened.get(), "Decoding restarted ${imaging.opened.get() - 1} times for a view that did not change.")
            assertTrue(imaging.produced.get() > 1)
        } finally {
            session.close()
        }
    }

    @Test
    fun pageThatFailsAfterShowingABandTakesItOffTheViewAndReleasesIt() = runBlocking {
        val resources = resources(ReaderLimits.Android)
        val imaging = FakeImaging()
        val session = session(listOf(page(0, 1024, 15_616)), chapterPages = FakePages(wholeImageBytes = 61L shl 20), imaging = imaging, resources = resources)
        try {
            session.setViewport(1024, 256)
            session.rendered(256)
            assertEquals(400f, session.scrollBy(400f))

            val failed = session.showing { it.pages.single().failure != null }
            assertEquals(emptyList(), failed.pages.single().tiles, "The failed page still shows bands it released.")
            withTimeout(3_000) { while (resources.tileBytes.inUse > 0) delay(5) }
            assertEquals(imaging.produced.get(), imaging.disposed.get())
            assertEquals(emptyList(), session.showing().pages.single().tiles)
        } finally {
            session.close()
        }
        assertReleased(resources)
        assertEquals(0, imaging.disposedTwice.get())
    }
}
