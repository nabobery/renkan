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
import app.renkan.library.storage.ReadingStateResetException
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.math.floor
import org.jetbrains.skia.Bitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.SendChannel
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
import kotlin.time.Clock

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
        private val missing: Set<String> = emptySet(),
    ) : ChapterPages {
        val reads: MutableList<String> = CopyOnWriteArrayList()
        @Volatile var closed = false
        val closes = AtomicInteger()
        val reading = AtomicInteger()
        val mostReading = AtomicInteger()

        override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
            reads += page.entryName
            mostReading.accumulateAndGet(reading.incrementAndGet(), ::maxOf)
            try {
                held[page.entryName]?.await()
                if (page.entryName in missing) throw IOException("${page.entryName} is gone.")
                if (page.entryName in changed) throw ChapterChangedException("${page.entryName} changed.")
                val bytes = page.entryName.encodeToByteArray()
                sink.begin(bytes.size.toLong())
                sink.write(bytes, 0, bytes.size)
                val (width, height) = actual[page.entryName] ?: (page.size!!.width to page.size.height)
                return CheckedImage(ImageFormat.Png, width, height, bytes.size.toLong(), wholeImageBytesOf[page.entryName] ?: wholeImageBytes)
            } finally {
                reading.decrementAndGet()
            }
        }

        override fun close() {
            closed = true
            closes.incrementAndGet()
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

        val decodes: MutableList<Decode> = CopyOnWriteArrayList()
        val open = AtomicInteger()
        val opened = AtomicInteger()
        val mostOpen = AtomicInteger()
        val produced = AtomicInteger()
        val disposed = AtomicInteger()
        val disposedTwice = AtomicInteger()
        val decoding = CompletableDeferred<Unit>()
        val decodingPage: Map<String, CompletableDeferred<Unit>> = pageGates.mapValues { CompletableDeferred() }

        /** Decodes for which this returns true fail with [failure], as a damaged image does. */
        @Volatile var failing: (Decode) -> Boolean = { false }

        @Volatile var failure: (String) -> Exception = ::IOException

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
                    if (failing(decode)) throw failure("${decode.page} is damaged at rows ${decode.top} to ${decode.bottom}.")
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

    private class Saves(@Volatile var failWith: Exception? = null) {
        val updates: MutableList<ReadingPositionUpdate> = CopyOnWriteArrayList()
        val attempts = AtomicInteger()

        /** When set, each save takes it and [failWith] before it counts in [attempts], then waits for it before it ends. */
        @Volatile var hold: CompletableDeferred<Unit>? = null

        suspend fun save(update: ReadingPositionUpdate) {
            val failure = failWith
            val gate = hold
            attempts.incrementAndGet()
            gate?.await()
            failure?.let { throw it }
            updates += update
        }

        suspend fun awaitAttempts(count: Int) = withTimeout(5_000) { while (attempts.get() < count) delay(5) }

        suspend fun awaitUpdates(count: Int) = withTimeout(5_000) { while (updates.size < count) delay(5) }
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
        chapterId = chapterId,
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
        val settledFrom = Clock.System.now()
        session.settle()
        val settledBy = Clock.System.now()
        session.close()

        val update = saves.updates.single()
        assertEquals(ReadingPositionUpdate(chapterId, 7, revisionId, update.position, readAt = update.readAt), update)
        assertTrue(update.readAt in settledFrom..settledBy, "The reading time is when scrolling settled.")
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
        assertEquals(setOf(ReaderAction.Retry), session.showing { it.problem != null }.problem?.actions)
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
            chapterId = chapterId,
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
            chapterId = chapterId,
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

    /** Reports every frame the session shows as drawn, as the screen does, until [done] or [millis] pass. Returns whether [done]. */
    private suspend fun ReaderSession.drawFramesUntil(millis: Long = 5_000, done: () -> Boolean): Boolean =
        withTimeoutOrNull(millis) {
            while (!done()) {
                (view.value as? ReaderView.Showing)?.let { drawn(it.frame) }
                delay(5)
            }
            true
        } ?: false

    private val Saves.completions: Int get() = updates.count { it.completed }

    /** Scrolls [by] pixels at a time until the end, waiting at each step until the view is covered or says why not. */
    private suspend fun ReaderSession.readToTheEnd(viewHeight: Int, by: Float = 300f) {
        coveredOrFailed(viewHeight)
        while (scrollBy(by) > 0f) coveredOrFailed(viewHeight)
    }

    @Test
    fun chapterReadToItsEndCompletesOnceAFrameDrawsItsLastRows() = runBlocking {
        val saves = Saves()
        val resources = resources()
        val imaging = FakeImaging()
        val session = session(pages, saves = saves, imaging = imaging, resources = resources)
        session.setViewport(400, 600)

        session.readToTheEnd(600)
        assertTrue(session.drawFramesUntil { saves.completions > 0 }, "Reading to the end did not complete the chapter.")
        session.scrollBy(-300f)
        session.settle()
        session.close()

        val completion = saves.updates.first { it.completed }
        assertEquals(PageAnchor(PageId("p7"), 0.0), completion.position.anchor)
        assertTrue(saves.updates.last().completed, "A later place was saved without the completion.")
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
    }

    @Test
    fun skippedPagesAreCheckedOneAtATimeBeforeTheChapterCompletes() = runBlocking {
        val chapter = (0 until 24).map { page(it) }
        val pagesObject = FakePages()
        val imaging = FakeImaging()
        val resources = resources(decoders = 2)
        val saves = Saves()
        val session = session(chapter, chapterPages = pagesObject, imaging = imaging, resources = resources, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(100_000f)
        session.rendered(600)
        withTimeout(3_000) { while (pagesObject.reading.get() > 0 || imaging.open.get() > 0) delay(5) }
        val readBeforeTheEnd = pagesObject.reads.toSet()
        pagesObject.mostReading.set(0)
        imaging.mostOpen.set(0)

        assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "Checking the skipped pages did not complete the chapter.")
        session.close()

        val skipped = chapter.map { it.entryName } - readBeforeTheEnd
        assertTrue(skipped.size >= 20, "Only ${skipped.size} pages were skipped: $readBeforeTheEnd")
        assertTrue(pagesObject.reads.containsAll(skipped))
        assertTrue(imaging.decodes.map { it.page }.containsAll(skipped), "A skipped page was not decoded.")
        assertEquals(1, pagesObject.mostReading.get(), "Skipped pages were read at the same time.")
        assertEquals(1, imaging.mostOpen.get(), "Skipped pages were decoded at the same time.")
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
        assertEquals(0, imaging.disposedTwice.get())
        assertEquals(1, pagesObject.closes.get())
    }

    @Test
    fun oneScreenChapterCompletesOnlyWhenThePersonMovesForwardAtItsEnd() = runBlocking {
        val short = listOf(page(0, height = 200), page(1, height = 200))
        val saves = Saves()
        val session = session(short, start = PageAnchor(PageId("p1"), 0.5), saves = saves)
        session.setViewport(800, 700)
        session.rendered(700)

        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "Opening the chapter completed it.")
        session.setViewport(800, 650)
        session.rendered(650)
        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "Resizing the view completed the chapter.")
        assertEquals(0f, session.scrollBy(-40f))
        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "Moving back completed the chapter.")

        assertEquals(0f, session.scrollBy(40f))
        assertTrue(session.drawFramesUntil { saves.completions > 0 }, "Moving forward at the end did not complete the chapter.")
        session.close()
        assertEquals(1, saves.completions)
    }

    @Test
    fun endDecodedAheadOfTheViewDoesNotCompleteTheChapterUntilThePersonReachesIt() = runBlocking {
        val saves = Saves()
        val imaging = FakeImaging()
        val session = session(pages.take(2), saves = saves, imaging = imaging)
        session.setViewport(400, 600)
        session.rendered(600)
        assertEquals(590f, session.scrollBy(590f))
        session.rendered(600)
        withTimeout(3_000) { while (imaging.decodes.none { it.page == "1.png" && it.bottom == 1200 }) delay(5) }

        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed before the view reached its end.")
        assertEquals(10f, session.scrollBy(50f))
        assertTrue(session.drawFramesUntil { saves.completions > 0 })
        session.close()
    }

    @Test
    fun laterBandThatFailsKeepsTheChapterUnreadUntilARetryDecodesItsRowsAtAnyReduction() = runBlocking {
        val chapter = listOf(page(0), page(1, 800, 6_000), page(2), page(3), page(4))
        val saves = Saves()
        val imaging = FakeImaging().apply {
            failing = { it.page == "1.png" && it.top >= 5_240 }
            failure = ::IllegalStateException
        }
        val resources = resources()
        val session = session(chapter, saves = saves, imaging = imaging, resources = resources)
        session.setViewport(400, 600)

        session.readToTheEnd(600)
        val failed = session.showing { it.problem != null }
        val problem = assertNotNull(failed.problem)
        assertTrue("Page 2" in problem.message, problem.message)
        assertTrue(ReaderAction.Retry in problem.actions)
        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "A chapter with a page that failed was completed.")
        val failedRows = imaging.decodes.filter { imaging.failing(it) }.map { it.top until it.bottom }
        assertTrue(failedRows.isNotEmpty())

        imaging.failing = { false }
        session.setViewport(200, 600)
        session.retry()
        session.showing { it.problem == null }
        session.scrollBy(100_000f)
        assertTrue(session.drawFramesUntil(10_000) { saves.completions > 0 }, "A retry that read the page did not complete the chapter.")
        session.close()

        val redecoded = imaging.decodes.filter { it.page == "1.png" && it.sample == 4 }
        failedRows.flatten().toSet().let { rows -> assertTrue(rows.all { row -> redecoded.any { row in it.top until it.bottom } }, "Failed rows were not decoded again.") }
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
    }

    @Test
    fun pageThatCannotBeReadOutsideTheViewOffersARetryThatReadsTheChapterAgain() = runBlocking {
        val opened = Collections.synchronizedList(mutableListOf<FakePages>())
        val loads = AtomicInteger()
        val gone = setOf("1.png")
        val session = session(pages, load = {
            val attempt = loads.incrementAndGet()
            if (attempt == 2) throw IOException("The grant was revoked.")
            val chapterPages = FakePages(missing = if (attempt == 1) gone else emptySet()).also { opened += it }
            LoadedChapter(chapterId, 3, revision(pages), null, chapterPages)
        })
        session.setViewport(400, 600)

        val failed = session.showing { it.problem != null }
        assertEquals(listOf(1), failed.pages.map { it.number })
        val problem = assertNotNull(failed.problem)
        assertTrue("Page 2" in problem.message, problem.message)
        assertEquals(setOf(ReaderAction.Retry, ReaderAction.Relink, ReaderAction.Rescan), problem.actions)

        session.retry()
        val unreachable = session.showing { it.problem != null && it.problem != problem }
        assertEquals(setOf(ReaderAction.Retry, ReaderAction.Relink, ReaderAction.Rescan), unreachable.problem?.actions)
        assertEquals(1, opened.size)

        session.retry()
        session.showing { it.problem == null }
        session.scrollBy(600f)
        session.rendered(600)
        session.close()

        assertEquals(3, loads.get())
        assertEquals(listOf(1, 1), opened.map { it.closes.get() })
    }

    @Test
    fun bandDecodedWhileARetryReplacesThePagesStartsNoWorkOnTheEarlierPages() = runBlocking {
        val gate = CountDownLatch(1)
        val imaging = FakeImaging(pageGates = mapOf("0.png" to gate))
        val resources = resources()
        val earlier = FakePages()
        val later = FakePages()
        val loads = AtomicInteger()
        val session = session(pages, imaging = imaging, resources = resources, load = {
            LoadedChapter(chapterId, 3, revision(pages), null, if (loads.incrementAndGet() == 1) earlier else later)
        })
        session.setViewport(400, 600)
        withTimeout(10_000) { imaging.decodingPage.getValue("0.png").await() }

        session.retry()
        withTimeout(3_000) { while (loads.get() < 2) delay(5) }
        delay(100)
        val readBefore = earlier.reads.size
        gate.countDown()
        withTimeout(10_000) { while (!earlier.closed) delay(5) }
        session.rendered(600)
        session.close()

        assertEquals(readBefore, earlier.reads.size, "Pages were read from the chapter the retry replaced: ${earlier.reads}")
        assertTrue("0.png" in later.reads)
        assertEquals(1, earlier.closes.get())
        assertEquals(1, later.closes.get())
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
    }

    @Test
    fun retryAtTheEndCompletesTheChapterOnTheNextFrameWithoutMovingAgain() = runBlocking {
        val loads = AtomicInteger()
        val saves = Saves()
        val session = session(pages, saves = saves, load = {
            LoadedChapter(chapterId, 3, revision(pages), null, FakePages(missing = if (loads.incrementAndGet() == 1) setOf("1.png") else emptySet()))
        })
        session.setViewport(400, 600)
        session.readToTheEnd(600)
        session.showing { it.problem != null }
        assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 })

        session.retry()
        assertTrue(session.drawFramesUntil(10_000) { saves.completions > 0 }, "A retry at the end did not complete the chapter.")
        session.close()
        assertEquals(2, loads.get())
    }

    @Test
    fun checksOfSkippedPagesStopWhenThePersonLeavesTheEndOrTheChapterCloses() = runBlocking {
        val held = CompletableDeferred<Unit>()
        val pagesObject = FakePages(held = mapOf("3.png" to held))
        val imaging = FakeImaging()
        val resources = resources()
        val saves = Saves()
        val session = session(pages, chapterPages = pagesObject, imaging = imaging, resources = resources, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.rendered(600)

        assertTrue(session.drawFramesUntil(5_000) { pagesObject.reads.count { it == "3.png" } == 1 && pagesObject.reading.get() == 1 }, "The checks did not get there.")
        session.scrollBy(-300f)
        withTimeout(3_000) { while (pagesObject.reading.get() > 0) delay(5) }
        assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 }, "The chapter completed after the person left its end.")

        session.scrollBy(300f)
        assertTrue(session.drawFramesUntil(5_000) { pagesObject.reads.count { it == "3.png" } == 2 && pagesObject.reading.get() == 1 }, "The checks did not get there.")
        session.close()

        assertEquals(0, saves.completions)
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
        assertEquals(0, imaging.open.get())
        assertEquals(1, pagesObject.closes.get())
    }

    @Test
    fun skippedPageThatCannotFitBesideTheViewSaysSoAndARetryWithFewerPixelsOnShowCompletesTheChapter() = runBlocking {
        val resources = resources(tileBytes = 8L shl 20, tileBytesTarget = 1L shl 20)
        val pagesObject = FakePages(wholeImageBytesOf = mapOf("3.png" to (7L shl 20)))
        val imaging = FakeImaging()
        val saves = Saves()
        val session = session(pages, chapterPages = pagesObject, imaging = imaging, resources = resources, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.rendered(600)

        assertTrue(session.drawFramesUntil(5_000) { pagesObject.reads.containsAll(pages.map { it.entryName }) && pagesObject.reading.get() == 0 && imaging.open.get() == 0 }, "The checks did not get there.")
        val tooLarge = assertNotNull(session.showing { it.problem != null }.problem)
        assertTrue("Page 4" in tooLarge.message, tooLarge.message)
        assertTrue(ReaderAction.Retry in tooLarge.actions)
        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "A page that was never decoded completed the chapter.")
        assertTrue(imaging.decodes.none { it.page == "3.png" })
        assertTrue(imaging.decodes.any { it.page == "4.png" }, "Checks stopped at the page that did not fit.")

        session.setViewport(100, 100)
        session.retry()
        session.showing { it.problem == null }
        session.scrollBy(100_000f)
        assertTrue(session.drawFramesUntil(10_000) { saves.completions > 0 }, "A retry with fewer pixels on show did not complete the chapter.")
        session.close()

        assertTrue(imaging.decodes.any { it.page == "3.png" })
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
    }

    @Test
    fun retryWhileAnotherRunsLoadsOnceAndClosingDuringItReleasesWhatItLoaded() = runBlocking {
        val loads = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val later = FakePages()
        val chapter = listOf(page(0), page(1, failure = PageFailure.DamagedImage))
        val session = session(chapter, load = {
            if (loads.incrementAndGet() == 1) {
                LoadedChapter(chapterId, 3, revision(chapter), null, FakePages())
            } else {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
                LoadedChapter(chapterId, 3, revision(chapter), null, later)
            }
        })
        session.setViewport(400, 600)
        session.rendered(600)

        session.retry()
        session.retry()
        withTimeout(3_000) { while (loads.get() < 2) delay(5) }
        val closing = scope.launch { session.close() }
        delay(100)
        assertTrue(closing.isActive)
        gate.complete(Unit)
        withTimeout(10_000) { closing.join() }

        assertEquals(2, loads.get())
        assertEquals(1, later.closes.get())
    }

    @Test
    fun closingWhileTheChapterOpensReleasesWhatOpeningReturns() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val pagesObject = FakePages()
        val resources = resources()
        val session = session(pages, resources = resources, load = {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
            LoadedChapter(chapterId, 3, revision(pages), null, pagesObject)
        })
        session.setViewport(400, 600)

        val closing = scope.launch { session.close() }
        delay(100)
        gate.complete(Unit)
        withTimeout(10_000) { closing.join() }

        assertEquals(1, pagesObject.closes.get())
        assertEquals(emptyList(), pagesObject.reads)
        assertReleased(resources)
    }

    @Test
    fun retryThatFindsTheChapterRevisedOrItsProgressResetStopsSaving() = runBlocking {
        for (next in listOf("revised", "reset")) {
            val saves = Saves()
            val loads = AtomicInteger()
            val reloaded = FakePages()
            val session = session(pages, saves = saves, load = {
                if (loads.incrementAndGet() == 1) {
                    LoadedChapter(chapterId, 3, revision(pages), null, FakePages(missing = setOf("0.png")))
                } else if (next == "revised") {
                    LoadedChapter(chapterId, 3, ManifestRevision(ManifestRevisionId("r2"), chapterId, 2, pages, null), null, reloaded)
                } else {
                    LoadedChapter(chapterId, 4, revision(pages), null, reloaded)
                }
            })
            session.setViewport(400, 600)
            session.showing { it.problem != null }

            session.retry()
            val stopped = session.showing { it.notice != null }
            session.scrollBy(100f)
            session.settle()
            delay(100)
            session.close()

            assertEquals(0, saves.attempts.get(), next)
            assertEquals(1, reloaded.closes.get(), next)
            assertEquals(next == "reset", "reset" in stopped.notice!!, stopped.notice)
        }
    }

    @Test
    fun progressResetWhileTheFirstPageDecodesStopsSavingWithItsOwnNotice() = runBlocking {
        val gate = CountDownLatch(1)
        val imaging = FakeImaging(gate)
        val saves = Saves(failWith = ReadingStateResetException("reset"))
        val session = session(pages, imaging = imaging, saves = saves)
        session.setViewport(400, 600)
        withTimeout(10_000) { imaging.decoding.await() }

        session.scrollBy(100f)
        session.settle()
        val reset = session.showing { it.notice != null }
        gate.countDown()
        session.rendered(600)
        session.scrollBy(100f)
        session.settle()
        delay(100)
        session.close()

        assertTrue("reset" in reset.notice!!, reset.notice)
        assertEquals(1, saves.attempts.get())
    }

    @Test
    fun chapterReadBeforeIsNotCheckedAgainAndKeepsItsCompletionWhenReadAgain() = runBlocking {
        val chapterPages = FakePages()
        val saves = Saves()
        val session = session(pages, saves = saves, load = {
            LoadedChapter(chapterId, 3, revision(pages), PageAnchor(PageId("p7"), 0.0), chapterPages, completed = true)
        })
        session.setViewport(400, 600)
        session.rendered(600)

        assertEquals(0f, session.scrollBy(10f))
        assertTrue(!session.drawFramesUntil(600) { "1.png" in chapterPages.reads }, "Pages of a chapter read before were checked: ${chapterPages.reads}")
        session.scrollBy(-300f)
        session.settle()
        withTimeout(5_000) { while (saves.updates.isEmpty()) delay(5) }
        session.close()

        assertTrue(saves.updates.single().completed, "Reading a chapter again dropped its completion.")
        assertEquals(PageAnchor(PageId("p6"), 0.5), saves.updates.single().position.anchor)
    }

    @Test
    fun leavingAndReturningToTheEndWhileASkippedPageDecodesNeverChecksTwoPagesAtOnce() = runBlocking {
        val gate = CountDownLatch(1)
        val entered = CompletableDeferred<Unit>()
        val firstPageDecodes = AtomicInteger()
        val imaging = FakeImaging(during = {
            if (it.page == "0.png") {
                firstPageDecodes.incrementAndGet()
                entered.complete(Unit)
                gate.await(10, TimeUnit.SECONDS)
            }
        })
        val chapterPages = FakePages()
        val resources = resources(decoders = 3)
        val saves = Saves()
        val session = session(pages, start = PageAnchor(PageId("p7"), 0.0), chapterPages = chapterPages, imaging = imaging, resources = resources, saves = saves)
        try {
            session.setViewport(400, 600)
            session.rendered(600)
            session.scrollBy(10f)
            assertTrue(session.drawFramesUntil { entered.isCompleted }, "The checks did not reach the first page.")

            repeat(2) {
                session.scrollBy(-10f)
                session.scrollBy(10f)
                assertTrue(!session.drawFramesUntil(300) { firstPageDecodes.get() > 1 || chapterPages.reads.count { it == "0.png" } > 1 }, "Two checks ran at once: ${chapterPages.reads}")
            }
            gate.countDown()
            assertTrue(session.drawFramesUntil(10_000) { saves.completions > 0 }, "The checks did not resume once the decode finished.")
        } finally {
            gate.countDown()
            session.close()
        }

        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
        assertEquals(0, imaging.disposedTwice.get())
        assertEquals(0, imaging.open.get())
        assertEquals(1, chapterPages.closes.get())
    }

    /** Waits for a frame that draws every visible page whole, with no band missing or failed. */
    private suspend fun ReaderSession.wholeFrame(viewHeight: Int): ReaderView.Showing =
        showing { shown -> shown.problem == null && shown.pages.all { it.covers(viewHeight.toFloat()) } }

    @Test
    fun chapterWaitsForEveryVisibleBandAndCompletesAfterARetryOfOneThatFailedWithoutMovingAgain() = runBlocking {
        val chapter = listOf(page(0, 1024, 768), page(1, 1024, 128))
        val gate = CountDownLatch(1)
        val held = CompletableDeferred<Unit>()
        val imaging = FakeImaging(during = {
            if (it.page == "0.png" && it.top > 0) {
                held.complete(Unit)
                gate.await(10, TimeUnit.SECONDS)
            }
        }).apply { failing = { it.page == "0.png" && it.top > 0 } }
        val resources = resources(ReaderLimits.Android)
        val saves = Saves()
        val session = session(chapter, imaging = imaging, resources = resources, saves = saves)
        try {
            session.setViewport(1024, 1024)
            withTimeout(10_000) { held.await() }
            session.showing { shown -> shown.pages.all { it.tiles.isNotEmpty() } }
            assertEquals(0f, session.scrollBy(100f))
            assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed while a visible band was still decoding.")

            gate.countDown()
            val failed = assertNotNull(session.showing { it.problem != null }.problem)
            assertTrue(ReaderAction.Retry in failed.actions)
            assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 }, "The chapter completed with a visible band that failed.")
            val stale = (session.view.value as ReaderView.Showing).frame

            imaging.failing = { false }
            session.retry()
            session.wholeFrame(1024)
            session.drawn(stale)
            delay(100)
            assertEquals(0, saves.completions, "A frame drawn before the retry completed the chapter.")
            assertTrue(session.drawFramesUntil { saves.completions > 0 }, "A retry at the end did not complete the chapter on the next frame.")
        } finally {
            gate.countDown()
            session.close()
        }
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
    }

    @Test
    fun lastBandLessThanAPixelHighMustBeDrawnBeforeTheChapterCompletes() = runBlocking {
        // At 1024 pixels wide with 2 MiB bands, the last of the 1,025 rows is a band of its own, half a pixel on screen.
        val chapter = listOf(page(0, 2048, 1025))
        val gate = CountDownLatch(1)
        val held = CompletableDeferred<Unit>()
        val imaging = FakeImaging(during = {
            if (it.top == 1024) {
                held.complete(Unit)
                gate.await(10, TimeUnit.SECONDS)
            }
        }).apply { failing = { it.top == 1024 } }
        val resources = resources(ReaderLimits.Android)
        val saves = Saves()
        val session = session(chapter, imaging = imaging, resources = resources, saves = saves)
        try {
            session.setViewport(1024, 768)
            withTimeout(10_000) { held.await() }
            session.showing { shown -> shown.pages.single().tiles.isNotEmpty() }
            assertEquals(0f, session.scrollBy(40f))
            assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed before its last band was drawn.")

            gate.countDown()
            assertTrue(ReaderAction.Retry in assertNotNull(session.showing { it.problem != null }.problem).actions)
            imaging.failing = { false }
            session.retry()
            assertTrue(session.drawFramesUntil { saves.completions > 0 }, "A retry at the end did not complete the chapter.")
        } finally {
            gate.countDown()
            session.close()
        }
        assertTrue(imaging.decodes.any { it.top == 1024 && it.bottom == 1025 })
        assertReleased(resources)
    }

    @Test
    fun chapterEndingLessThanHalfAPixelBelowTheViewCompletesOnceItsLastBandIsDrawnInsideTheView() = runBlocking {
        // The chapter is 2,048.5 pixels high, so the first scroll stops half a pixel short of its end, and the second reaches it.
        for (steps in listOf(listOf(1280f), listOf(1280f, 0.5f))) {
            val chapter = listOf(page(0, 1024, 1536), page(1, 2048, 1025))
            val imaging = FakeImaging()
            val saves = Saves()
            val session = session(chapter, imaging = imaging, resources = resources(ReaderLimits.Android), saves = saves)
            try {
                session.setViewport(1024, 768)
                session.rendered(768)
                assertEquals(steps, steps.map { session.scrollBy(it) })
                assertTrue(session.drawFramesUntil { saves.completions > 0 }, "Stopping at $steps did not complete the chapter.")

                // The screen draws each band from the pixel row its top falls in.
                val last = (session.view.value as ReaderView.Showing).pages.last()
                val band = last.tiles.maxBy { it.top }
                assertEquals(0.5f, band.height)
                assertTrue(floor(last.top + band.top) < 768f, "After $steps the last band is drawn at ${last.top + band.top}, below the view.")
            } finally {
                session.close()
            }
            assertTrue(imaging.decodes.any { it.page == "1.png" && it.top == 1024 })
        }
    }

    @Test
    fun chapterChangedAfterARetryCouldNotReachItOnlySaysToOpenItAgain() = runBlocking {
        val loads = AtomicInteger()
        val session = session(pages, load = {
            if (loads.incrementAndGet() > 1) throw IOException("The file moved.")
            LoadedChapter(chapterId, 3, revision(pages), null, FakePages(missing = setOf("1.png")))
        })
        session.setViewport(400, 600)
        val failed = assertNotNull(session.showing { it.problem != null }.problem)
        session.retry()
        session.showing { it.problem != null && it.problem != failed }

        session.markChanged()
        val changed = session.showing { it.notice != null }
        session.close()

        assertNull(changed.problem, "Actions that no longer help were offered: ${changed.problem}")
        assertTrue("open it again" in changed.notice!!, changed.notice)
    }

    @Test
    fun pageMissingOrChangedOffersARetry() = runBlocking {
        val session = session(pages, chapterPages = FakePages(changed = setOf("1.png")))
        session.setViewport(400, 600)
        val problem = assertNotNull(session.showing { it.problem != null }.problem)
        session.close()

        assertEquals(setOf(ReaderAction.Retry, ReaderAction.Rescan), problem.actions)
    }

    @Test
    fun reopeningWhileALookUpIsHeldReadsTheChapterAgainAtOnceAndReleasesWhatTheHeldOneReturns() = runBlocking {
        for (opened in listOf(true, false)) {
            val loads = AtomicInteger()
            val gate = CountDownLatch(1)
            val held = CompletableDeferred<Unit>()
            val superseded = FakePages()
            val current = FakePages()
            val resources = resources()
            val session = session(pages, resources = resources, load = {
                when (loads.incrementAndGet()) {
                    1 -> if (opened) LoadedChapter(chapterId, 3, revision(pages), null, FakePages(missing = setOf("0.png"))) else throw IOException("The file moved.")
                    2 -> {
                        held.complete(Unit)
                        // Blocks without suspending, as opening a file that does not respond does.
                        gate.await(10, TimeUnit.SECONDS)
                        LoadedChapter(chapterId, 3, revision(pages), null, superseded)
                    }
                    else -> LoadedChapter(chapterId, 3, revision(pages), null, current)
                }
            })
            session.setViewport(400, 600)
            if (opened) session.showing { it.problem != null } else withTimeout(10_000) { session.view.first { it is ReaderView.Failed } }
            session.retry()
            withTimeout(10_000) { held.await() }
            session.retry()

            session.reopen()
            session.wholeFrame(600)
            gate.countDown()
            withTimeout(10_000) { while (superseded.closes.get() == 0) delay(5) }
            delay(100)
            val shown = session.wholeFrame(600)
            session.close()

            assertEquals(3, loads.get(), "opened: $opened")
            assertEquals(emptyList(), superseded.reads, "opened: $opened")
            assertEquals(1, superseded.closes.get(), "opened: $opened")
            assertEquals(1, current.closes.get(), "opened: $opened")
            assertEquals(1, shown.pages.first().number)
            assertReleased(resources)
        }
    }

    @Test
    fun lookUpSupersededWhileReplacedPagesStillDecodeLeavesTheLatestPagesWorkingAndClosingDuringItReleasesEverything() = runBlocking {
        for (closeWhileReplacing in listOf(false, true)) {
            val loads = AtomicInteger()
            val gate = CountDownLatch(1)
            val held = CompletableDeferred<Unit>()
            // Holds the first decode, which cancellation cannot interrupt, so replacing the pages waits for it.
            val imaging = FakeImaging(during = { if (held.complete(Unit)) gate.await(10, TimeUnit.SECONDS) })
            val replaced = FakePages()
            val superseded = FakePages()
            val current = FakePages()
            val supersededLoaded = CompletableDeferred<Unit>()
            val latestLoaded = CompletableDeferred<Unit>()
            val resources = resources()
            val session = session(pages, imaging = imaging, resources = resources, load = {
                when (loads.incrementAndGet()) {
                    1 -> LoadedChapter(chapterId, 3, revision(pages), null, replaced)
                    2 -> LoadedChapter(chapterId, 3, revision(pages), null, superseded).also { supersededLoaded.complete(Unit) }
                    else -> LoadedChapter(chapterId, 3, revision(pages), null, current).also { latestLoaded.complete(Unit) }
                }
            })
            try {
                session.setViewport(400, 600)
                withTimeout(10_000) { held.await() }
                session.retry()
                withTimeout(10_000) { supersededLoaded.await() }
                session.reopen()
                withTimeout(10_000) { latestLoaded.await() }
                withTimeout(10_000) { while (superseded.closes.get() == 0) delay(5) }

                if (closeWhileReplacing) {
                    val closing = launch { session.close() }
                    gate.countDown()
                    withTimeout(10_000) { closing.join() }
                } else {
                    gate.countDown()
                    session.wholeFrame(600)
                    session.scrollBy(110f)
                    session.setViewport(401, 600)
                    session.wholeFrame(600)
                    assertTrue(current.reads.isNotEmpty(), "closeWhileReplacing: $closeWhileReplacing")
                }
            } finally {
                gate.countDown()
                session.close()
            }

            assertEquals(3, loads.get(), "closeWhileReplacing: $closeWhileReplacing")
            assertEquals(emptyList(), superseded.reads, "closeWhileReplacing: $closeWhileReplacing")
            for (pages in listOf(replaced, superseded, current)) assertEquals(1, pages.closes.get(), "closeWhileReplacing: $closeWhileReplacing")
            assertReleased(resources)
            assertEquals(imaging.produced.get(), imaging.disposed.get())
            assertEquals(0, imaging.disposedTwice.get())
        }
    }

    @Test
    fun retryChosenTheMomentALookUpFailsLooksTheChapterUpAgain() = runBlocking {
        for (opened in listOf(true, false)) {
            val loads = AtomicInteger()
            val session = session(pages, load = {
                when (loads.incrementAndGet()) {
                    1 -> if (opened) LoadedChapter(chapterId, 3, revision(pages), null, FakePages(missing = setOf("1.png"))) else throw IOException("Not yet.")
                    2 -> throw IOException("The file moved.")
                    else -> LoadedChapter(chapterId, 3, revision(pages), null, FakePages())
                }
            })
            session.setViewport(400, 600)
            if (opened) session.showing { it.problem != null } else withTimeout(10_000) { session.view.first { it is ReaderView.Failed } }
            val retried = CompletableDeferred<Unit>()
            // Retries on the thread that shows the failure, before the look-up that failed has returned.
            val watching = scope.launch(Dispatchers.Unconfined) {
                session.view.collect { view ->
                    val failed = loads.get() == 2 && (view is ReaderView.Failed || (view as? ReaderView.Showing)?.problem?.message?.startsWith("Renkan can't open") == true)
                    if (failed && retried.complete(Unit)) session.retry()
                }
            }
            session.retry()
            withTimeout(10_000) { retried.await() }
            session.showing { it.problem == null }
            watching.cancel()
            session.close()

            assertEquals(3, loads.get(), "opened: $opened")
        }
    }

    private val notSaved = "couldn't be saved"

    @Test
    fun placeThatCouldNotBeSavedIsSavedOnTheNextSettleWithItsCompletion() = runBlocking {
        val saves = Saves(failWith = IOException("The disk is full."))
        val session = session(pages, saves = saves, load = { LoadedChapter(chapterId, 3, revision(pages), null, FakePages(), completed = true) })
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(150f)
        session.settle()
        val failed = session.showing { it.notice != null }
        saves.failWith = null
        session.settle()
        val saved = session.showing { it.notice == null }
        val savedAsRead = session.savedAsRead
        session.close()

        assertTrue(notSaved in failed.notice!!, failed.notice)
        assertNull(saved.notice)
        val update = saves.updates.single()
        assertEquals(PageAnchor(PageId("p0"), 0.25), update.position.anchor)
        assertTrue(update.completed, "The completion was not saved again.")
        assertTrue(savedAsRead)
    }

    @Test
    fun closingSavesTheSettledPlaceThatCouldNotBeSaved() = runBlocking {
        val saves = Saves(failWith = IOException("The disk is full."))
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(150f)
        session.settle()
        session.showing { it.notice != null }
        saves.failWith = null
        session.close()

        assertEquals(PageAnchor(PageId("p0"), 0.25), saves.updates.single().position.anchor)
    }

    @Test
    fun closingSavesTheLastSettledPlaceThatFailedButNotMovementAfterIt() = runBlocking {
        val saves = Saves(failWith = IOException("The disk is full."))
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(150f)
        session.settle()
        session.showing { it.notice != null }
        saves.failWith = null
        session.scrollBy(600f)
        session.close()

        assertEquals(listOf(PageAnchor(PageId("p0"), 0.25)), saves.updates.map { it.position.anchor })
    }

    @Test
    fun closingDoesNotSaveAPlaceThatNeverSettled() = runBlocking {
        val saves = Saves()
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(150f)
        session.close()

        assertEquals(0, saves.attempts.get())
    }

    @Test
    fun placeThatCouldNotBeSavedIsNotSentAgainOnceTheChapterChangedOrWasReset() = runBlocking {
        for (reset in listOf(false, true)) {
            val loads = AtomicInteger()
            val saves = Saves(failWith = IOException("The disk is full."))
            val session = session(pages, saves = saves, load = {
                LoadedChapter(chapterId, if (loads.incrementAndGet() == 1) 3 else 4, revision(pages), null, FakePages())
            })
            session.setViewport(400, 600)
            session.rendered(600)

            session.scrollBy(150f)
            session.settle()
            session.showing { it.notice?.contains(notSaved) == true }
            if (reset) session.retry() else session.markChanged()
            val stopped = session.showing { it.notice?.contains("open it again") == true }
            saves.failWith = null
            session.settle()
            delay(100)
            val after = session.view.value as ReaderView.Showing
            session.close()

            assertEquals(1, saves.attempts.get(), "reset: $reset")
            assertEquals(emptyList(), saves.updates, "reset: $reset")
            assertEquals(stopped.notice, after.notice, "reset: $reset")
            assertTrue((if (reset) "reset" else "changed") in after.notice!!, after.notice)
        }
    }

    @Test
    fun newerSettledPlaceReplacesOneThatCouldNotBeSaved() = runBlocking {
        val saves = Saves(failWith = IOException("The disk is full."))
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(150f)
        session.settle()
        session.showing { it.notice != null }
        saves.failWith = null
        session.scrollBy(150f)
        session.settle()
        val saved = session.showing { it.notice == null }
        session.settle()
        session.close()

        assertNull(saved.notice)
        assertEquals(listOf(PageAnchor(PageId("p0"), 0.5)), saves.updates.map { it.position.anchor })
        assertEquals(2, saves.attempts.get())
    }

    @Test
    fun saveThatFailsAfterANewerPlaceSettledLeavesTheNewerSaveToDecide() = runBlocking {
        val saves = Saves(failWith = IOException("The disk is full."))
        saves.hold = CompletableDeferred()
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(150f)
        session.settle()
        saves.awaitAttempts(1)
        saves.failWith = null
        session.scrollBy(150f)
        session.settle()
        saves.hold!!.complete(Unit)
        saves.awaitUpdates(1)
        val saved = session.showing { it.notice == null }
        session.settle()
        delay(100)
        session.close()

        assertNull(saved.notice)
        assertEquals(listOf(PageAnchor(PageId("p0"), 0.5)), saves.updates.map { it.position.anchor })
        assertEquals(2, saves.attempts.get())
    }

    @Test
    fun olderPlaceSavedWhileANewerOneFailsKeepsTheNoticeUntilTheNewerOneIsSaved() = runBlocking {
        val saves = Saves(failWith = IOException("The disk is full."))
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(150f)
        session.settle()
        session.showing { it.notice != null }
        saves.failWith = null
        saves.hold = CompletableDeferred()
        session.settle()
        saves.awaitAttempts(2)
        saves.failWith = IOException("The disk is full again.")
        session.scrollBy(150f)
        session.settle()
        saves.hold!!.complete(Unit)
        saves.awaitAttempts(3)
        withTimeout(5_000) { while (!session.placeNotSaved) delay(5) }
        val newerFailed = session.view.value as ReaderView.Showing
        saves.failWith = null
        session.settle()
        val saved = session.showing { it.notice == null }
        session.close()

        assertTrue(newerFailed.notice?.contains(notSaved) == true, newerFailed.notice)
        assertNull(saved.notice)
        assertEquals(listOf(PageAnchor(PageId("p0"), 0.25), PageAnchor(PageId("p0"), 0.5)), saves.updates.map { it.position.anchor })
    }

    /** Waits until [ReaderSession.close] stopped taking saves, so only saves already sent remain. */
    private suspend fun ReaderSession.awaitSavesClosed() {
        val saves = ReaderSession::class.java.getDeclaredField("saves").apply { isAccessible = true }.get(this) as SendChannel<*>
        withTimeout(5_000) { while (!saves.isClosedForSend) delay(5) }
    }

    /** Settles a place whose save then waits on [Saves.hold], and closes the session while it does. */
    private suspend fun CoroutineScope.closeWhileASaveFails(saves: Saves, beforeItFails: () -> Unit = {}): ReaderSession {
        saves.hold = CompletableDeferred()
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)
        session.rendered(600)

        session.scrollBy(150f)
        session.settle()
        saves.awaitAttempts(1)
        beforeItFails()
        val closing = launch { session.close() }
        session.awaitSavesClosed()
        saves.hold!!.complete(Unit)
        withTimeout(5_000) { closing.join() }
        return session
    }

    @Test
    fun closingSendsAgainAPlaceWhoseSaveFailedWhileClosing() = runBlocking {
        val saves = Saves(failWith = IOException("The disk is full."))
        val session = closeWhileASaveFails(saves) { saves.failWith = null }

        assertEquals(2, saves.attempts.get())
        assertEquals(listOf(PageAnchor(PageId("p0"), 0.25)), saves.updates.map { it.position.anchor })
        assertTrue(!session.placeNotSaved)
    }

    @Test
    fun closingSendsAPlaceThatKeepsFailingAgainOnlyOnce() = runBlocking {
        val saves = Saves(failWith = IOException("The disk is full."))
        val session = closeWhileASaveFails(saves)

        assertEquals(2, saves.attempts.get())
        assertEquals(emptyList(), saves.updates)
        assertTrue(session.placeNotSaved)
    }

    @Test
    fun saveThatFindsTheChapterChangedOrResetWhileClosingIsNotSentAgain() = runBlocking {
        for (failure in listOf(LibraryStaleStateException("revised"), ReadingStateResetException("reset"))) {
            val saves = Saves(failWith = failure)
            val session = closeWhileASaveFails(saves)

            assertEquals(1, saves.attempts.get(), "$failure")
            assertEquals(emptyList(), saves.updates, "$failure")
            assertTrue(!session.placeNotSaved, "$failure")
        }
    }
}
