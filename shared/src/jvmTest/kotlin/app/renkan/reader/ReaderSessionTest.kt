package app.renkan.reader

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import app.renkan.catalog.PackageFormat
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import app.renkan.library.index.PageSink
import app.renkan.library.offline.StoredPageException
import app.renkan.library.offline.StoredPageUnreadableException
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
import app.renkan.library.storage.PageOrientation
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.PageSize
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPositionUpdate
import app.renkan.library.storage.ReadingStateResetException
import app.renkan.testing.Gate
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import app.renkan.ui.drawPages
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ImageInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.yield
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import kotlin.time.Duration.Companion.seconds
import kotlin.math.floor
import kotlin.random.Random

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
     * says otherwise, stored the way [orientations] say. A page named in [held] is read once its
     * gate completes. With [turns], reads take turns as an archive's do. [onRead] runs as a read
     * ends, before it returns.
     */
    private class FakePages(
        private val actual: Map<String, Pair<Int, Int>> = emptyMap(),
        private val changed: Set<String> = emptySet(),
        private val wholeImageBytes: Long = 0,
        private val wholeImageBytesOf: Map<String, Long> = emptyMap(),
        private val held: Map<String, CompletableDeferred<Unit>> = emptyMap(),
        private val closeFailure: Exception? = null,
        private val missing: Set<String> = emptySet(),
        private val orientations: Map<String, PageOrientation> = emptyMap(),
        private val turns: Mutex? = null,
        private val damaged: Set<String> = emptySet(),
        private val unreadable: Set<String> = emptySet(),
        private val onRead: (String) -> Unit = {},
    ) : ChapterPages {
        val reads: MutableList<String> = CopyOnWriteArrayList()
        @Volatile var closed = false
        val closes = AtomicInteger()
        val reading = AtomicInteger()
        val mostReading = AtomicInteger()

        override suspend fun read(page: PageReference, sink: PageSink): CheckedImage = turns?.withLock { readNow(page, sink) } ?: readNow(page, sink)

        private suspend fun readNow(page: PageReference, sink: PageSink): CheckedImage {
            reads += page.entryName
            mostReading.accumulateAndGet(reading.incrementAndGet(), ::maxOf)
            try {
                held[page.entryName]?.await()
                if (page.entryName in missing) throw IOException("${page.entryName} is gone.")
                if (page.entryName in changed) throw ChapterChangedException("${page.entryName} changed.")
                if (page.entryName in damaged) throw StoredPageException(null)
                if (page.entryName in unreadable) throw StoredPageUnreadableException(IOException("Too many open files"))
                val bytes = page.entryName.encodeToByteArray()
                sink.begin(bytes.size.toLong())
                sink.write(bytes, 0, bytes.size)
                val (width, height) = actual[page.entryName] ?: (page.size!!.width to page.size.height)
                onRead(page.entryName)
                return CheckedImage(
                    ImageFormat.Png, width, height, bytes.size.toLong(), wholeImageBytesOf[page.entryName] ?: wholeImageBytes,
                    orientations[page.entryName] ?: PageOrientation.Normal,
                )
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
        private val gate: Gate? = null,
        private val extraBytes: Int = 0,
        private val extraBytesPerDecode: Long = 0,
        private val pageGates: Map<String, Gate> = emptyMap(),
        private val onOpen: (String, PageBytes) -> Unit = { _, _ -> },
        private val onWorkingBytes: (String) -> Unit = {},
        private val during: (Decode) -> Unit = {},
    ) : PageImaging {
        /** One decode, by the decoder [opening] counts from 1 in the order they opened. */
        class Decode(val page: String, val top: Int, val bottom: Int, val sample: Int, val width: Int, val opening: Int = 0) {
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
            onOpen(name, bytes)
            val opening = opened.incrementAndGet()
            mostOpen.accumulateAndGet(open.incrementAndGet(), ::maxOf)
            return object : PageDecoder {
                override val width = image.shownWidth
                override val height = image.shownHeight
                override val extraBytesPerPixel = extraBytes
                override val extraBytesPerDecode: Long
                    get() {
                        onWorkingBytes(name)
                        return this@FakeImaging.extraBytesPerDecode
                    }

                override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
                    val decode = Decode(name, top, bottom, sample, width, opening)
                    decodes += decode
                    decoding.complete(Unit)
                    decodingPage[name]?.complete(Unit)
                    during(decode)
                    if (failing(decode)) throw failure("${decode.page} is damaged at rows ${decode.top} to ${decode.bottom}.")
                    gate?.pass(10.seconds)
                    pageGates[name]?.pass(10.seconds)
                    produced.incrementAndGet()
                    var done = false
                    val image = Bitmap().apply { allocN32Pixels((decode.width + sample - 1) / sample, (bottom - top + sample - 1) / sample) }.asComposeImageBitmap()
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

    /** Records what is marked read, once [hold] is released, unless [failWith] says why it cannot be. */
    private class Marks(@Volatile var failWith: Exception? = null, private val hold: CompletableDeferred<Unit>? = null) {
        val attempts = AtomicInteger()
        val marked: MutableList<Triple<ChapterId, ManifestRevisionId, Long>> = CopyOnWriteArrayList()

        suspend fun mark(chapter: ChapterId, revision: ManifestRevisionId, generation: Long) {
            val failure = failWith
            attempts.incrementAndGet()
            hold?.await()
            failure?.let { throw it }
            marked += Triple(chapter, revision, generation)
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
        mode: ReadingMode = ReadingMode.Continuous,
        direction: ReadingDirection = ReadingDirection.TopToBottom,
        atEnd: Boolean = false,
        origin: ChapterOrigin = ChapterOrigin.Files,
        marks: Marks = Marks(),
    ) = ReaderSession(
        title = "Chapter",
        chapterId = chapterId,
        resources = resources,
        imaging = imaging,
        scope = scope,
        load = load ?: { LoadedChapter(chapterId, generation, revision(pages), start, chapterPages, mode = mode, direction = direction, atEnd = atEnd, origin = origin) },
        save = saves::save,
        mark = marks::mark,
    )

    /** Waits for pages on show that match [predicate], failing at once when the chapter fails to open instead. */
    private suspend fun ReaderSession.showing(predicate: (ReaderView.Showing) -> Boolean = { true }): ReaderView.Showing =
        showingUnlessFailed(10.seconds, predicate)

    private suspend fun ReaderSession.drawn(): ReaderView.Showing =
        showing { shown -> shown.pages.all { it.failure != null || it.tiles.isNotEmpty() } }

    /** Waits until bands cover the view of [viewHeight] pixels without failures. */
    private suspend fun ReaderSession.rendered(viewHeight: Int): ReaderView.Showing =
        showing { shown -> shown.pages.all { it.covers(viewHeight.toFloat()) } }

    /** Waits until the problem on show offers [ReaderAction.Retry], which a retry needs. */
    private suspend fun ReaderSession.offeringRetry(): ReaderView.Showing =
        showing { ReaderAction.Retry in it.problem?.actions.orEmpty() }

    private fun VisiblePage.covers(viewHeight: Float): Boolean = coversRows(maxOf(0f, -top), minOf(height, viewHeight - top))

    private fun VisiblePage.coversAllRows(): Boolean = coversRows(0f, height)

    private fun VisiblePage.coversRows(from: Float, to: Float): Boolean {
        var covered = from
        for (tile in tiles.sortedBy { it.top }) if (tile.top <= covered + 0.5f) covered = maxOf(covered, tile.top + tile.height)
        return failure == null && covered >= to - 0.5f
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
        // A page in a column is placed on whole view rows, and an edge half way through a row is drawn on the row below it.
        assertEquals(-337f, resized.pages.first().top)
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
        // Closing saves whatever settling sent, so a later place that was sent counts in the attempts.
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
        val gate = Gate("gate")
        val resources = resources()
        val imaging = FakeImaging(gate)
        val session = session(pages, imaging = imaging, resources = resources)
        try {
            session.setViewport(400, 600)
            withTimeout(10_000) { imaging.decoding.await() }

            // Closing marks the session closed before it first waits, which is for the decode.
            val closing = scope.launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
            delay(100)
            assertTrue(closing.isActive, "Closing finished while a decode was running.")
            gate.open()
            withTimeout(10_000) { closing.join() }
        } finally {
            gate.release()
            session.close()
        }
        gate.open()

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
        val gate = Gate("gate")
        val imaging = FakeImaging(gate)
        val session = session(listOf(page(0, 800, 1200)), imaging = imaging)
        try {
            session.setViewport(400, 600)
            withTimeout(10_000) { imaging.decoding.await() }

            session.setViewport(390, 600)
            gate.open()

            session.rendered(600)
        } finally {
            gate.release()
            session.close()
        }
        gate.open()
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
        val gate = Gate("gate")
        val resources = resources(decoders = 1)
        val imaging = FakeImaging(gate)
        val closing = session(pages, imaging = imaging, resources = resources)
        var next: ReaderSession? = null
        val openedWhileClosing: Int
        val decodedWhileClosing: Int
        try {
            closing.setViewport(400, 600)
            withTimeout(10_000) { imaging.decoding.await() }

            // Closing marks the session closed before it first waits, which is for the decode.
            val closed = scope.launch(start = CoroutineStart.UNDISPATCHED) { closing.close() }
            next = session(pages, imaging = imaging, resources = resources)
            next.setViewport(400, 600)
            next.showing()
            delay(200)
            openedWhileClosing = imaging.mostOpen.get()
            decodedWhileClosing = imaging.decodes.size
            gate.open()
            withTimeout(10_000) { closed.join() }
            next.rendered(600)
        } finally {
            gate.release()
            closing.close()
            next?.close()
        }
        gate.open()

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
    fun decoderThatNeedsAllThatIsLeftForEachBandIsUsedAndOneByteMoreIsTooMuch() = runBlocking {
        // One band of 100 × 100 pixels, four bytes drawn and two worked with for each.
        val band = 100L * 100 * 4
        val wholeImage = 5_000L
        val perDecode = (1L shl 20) - band - 100 * 100 * 2 - wholeImage
        for (more in 0L..1L) {
            val resources = resources(tileBytes = 1L shl 20, tileBytesTarget = band)
            val imaging = FakeImaging(extraBytes = 2, extraBytesPerDecode = perDecode + more)
            val session = session(listOf(page(0, 100, 100)), chapterPages = FakePages(wholeImageBytes = wholeImage), imaging = imaging, resources = resources)
            session.setViewport(100, 100)

            val shown = session.coveredOrFailed(100).pages.single()
            session.close()

            if (more == 0L) {
                assertNull(shown.failure)
                assertEquals(resources.tileBytes.capacity, resources.tileBytes.peak)
            } else {
                assertEquals("This page is too large to show on this device.", shown.failure)
                assertEquals(0, imaging.decodes.size, "Nothing is decoded without room for it.")
            }
            assertReleased(resources)
        }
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
        val aheadGate = Gate("aheadGate")
        val imaging = FakeImaging(extraBytes = 8, pageGates = mapOf("0.png" to aheadGate))
        val pages = listOf(page(0, 256, 4096), page(1, 256, 4096))
        val chapterPages = FakePages(wholeImageBytesOf = mapOf("1.png" to 2 * target), held = mapOf("1.png" to readVisible))
        val session = session(pages, start = PageAnchor(PageId("p1"), 0.0), chapterPages = chapterPages, imaging = imaging, resources = resources)
        try {
            session.setViewport(256, 256)
            withTimeout(3_000) { imaging.decodingPage.getValue("0.png").await() }
            readVisible.complete(Unit)
            withTimeout(3_000) { while (!resources.tileBytes.isContended) delay(5) }
            aheadGate.open()

            session.coveredOrFailed(256)
            assertTrue(session.view.value.let { it is ReaderView.Showing && it.pages.last().failure == null })
        } finally {
            aheadGate.release()
            readVisible.complete(Unit)
            session.close()
        }
        assertReleased(resources)
    }

    @Test
    fun bandsAnotherSessionDecodedAheadOfItsViewGiveWayToAVisibleBandWaitingForRoom() = runBlocking {
        // Each view of 400 × 600 needs about 1 MB of bands, and the column around it about 2 MB of the 2.6 MB budget.
        val resources = resources(decoders = 2, tileBytes = 5L shl 19, tileBytesTarget = 1L shl 17)
        val pages = (0 until 8).map { page(it, 800, 1200) }
        val imaging = FakeImaging()
        // A visible band admitted without room for it drops the bands decoded ahead of the view. The second page is read once the first view is
        // shown and the scroll brings its top rows into view, so its visible band is admitted before its bands ahead are decoded.
        val readSecondPage = CompletableDeferred<Unit>()
        val first = session(pages, chapterPages = FakePages(held = mapOf("1.png" to readSecondPage)), imaging = imaging, resources = resources)
        val second = session(pages, imaging = imaging, resources = resources)
        try {
            first.setViewport(400, 600)
            first.rendered(600)
            first.scrollBy(10f)
            readSecondPage.complete(Unit)
            first.rendered(600)
            val filled = withTimeoutOrNull(5_000) {
                // The second page shows its first rows, and its bands below them are decoded ahead of the view.
                first.view.first { it is ReaderView.Showing && it.pages.single { page -> page.number == 2 }.coversAllRows() }
                while (resources.tileBytes.inUse < 1_800_000 || resources.tileBytes.isContended) delay(5)
            }
            assertNotNull(filled, "Only ${resources.tileBytes.inUse} bytes were decoded, ${resources.tileBytes.peak} at most.")

            second.setViewport(400, 600)
            val shown = second.coveredOrFailed(600)

            assertTrue(shown.pages.all { it.failure == null })
            assertTrue(first.view.value.let { it is ReaderView.Showing && it.pages.all { page -> page.covers(600f) } }, "The first view lost bands it shows.")
            assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        } finally {
            readSecondPage.complete(Unit)
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    @Test
    fun bandsLeftOutsideAViewThatShrinksWhileAnotherWaitsGiveWayToIt() = shrunkViewMakesRoom(shrinkFirst = false)

    @Test
    fun bandsLeftOutsideAViewThatShrankGiveWayToAVisibleBandOfAnotherSession() = shrunkViewMakesRoom(shrinkFirst = true)

    /**
     * A shows the whole of one page, about 1.9 MB of a 4 MiB budget, and B's page needs 2.4 MB to decode beside
     * its bands, which fits only once A's view shrinks to half the page and the other half stays decoded outside it.
     */
    private fun shrunkViewMakesRoom(shrinkFirst: Boolean) = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 16)
        val first = session(listOf(page(0, 400, 1200)), resources = resources)
        val second = session(listOf(page(0, 400, 400)), chapterPages = FakePages(wholeImageBytes = 2_400_000), resources = resources)
        try {
            first.setViewport(400, 1200)
            first.rendered(1200)
            if (shrinkFirst) {
                first.setViewport(400, 600)
                first.rendered(600)
            }
            second.setViewport(400, 400)
            if (!shrinkFirst) {
                // Nothing signals that the band waits in the queue or beside it, so poll until it does either.
                withTimeout(5_000) { while (!resources.tileBytes.isContended && !second.waitsForOtherWindows()) delay(5) }
                first.setViewport(400, 600)
                first.rendered(600)
            }

            val shown = second.coveredOrFailed(400)

            assertTrue(shown.pages.all { it.failure == null })
            assertTrue(first.view.value.let { it is ReaderView.Showing && it.pages.all { page -> page.covers(600f) } }, "The first view lost bands it shows.")
            assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        } finally {
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    private val waitingForOtherWindows = "Waiting for image memory that other reader windows use. Close, minimize or shrink one of them."

    private fun ReaderSession.waitsForOtherWindows(): Boolean = (view.value as? ReaderView.Showing)?.waiting == waitingForOtherWindows

    private suspend fun ReaderSession.drawnWithoutNotice(viewHeight: Int): ReaderView.Showing =
        showing { shown -> shown.notice == null && shown.waiting == null && shown.pages.all { it.covers(viewHeight.toFloat()) } }

    /** Polls until no decoder slot is held, since decoding around a view ends without a signal. */
    private suspend fun ReaderResources.awaitNoDecoderHeld() = withTimeout(5_000) { while (decoders.inUse > 0) delay(5) }

    @Test
    fun aThirdWindowWaitingForPixelsTheOthersShowSaysSoBlocksNoOneAndDrawsOnceOneIsMinimized() = threeWindows(minimizeSecond = true)

    @Test
    fun aThirdWindowWaitingForPixelsTheOthersShowDrawsOnceOneCloses() = threeWindows(minimizeSecond = false)

    /**
     * Three views of 400 × 500 over 560 × 1200 pages each need about 1.7 MB of bands on show, and two fit in 4 MiB
     * beside each other. Every decode checks that its pixels are reserved while it runs.
     */
    private fun threeWindows(minimizeSecond: Boolean) = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val unreserved = AtomicInteger()
        val imaging = FakeImaging(during = { decode -> if (resources.tileBytes.inUse < decode.pixels * 4) unreserved.incrementAndGet() })
        val saves = Saves()
        val marks = Marks()
        val first = session(listOf(page(0, 560, 1200), page(1, 560, 1200)), imaging = imaging, resources = resources, saves = saves, marks = marks)
        val second = session(listOf(page(0, 560, 1200)), imaging = imaging, resources = resources, saves = saves, marks = marks)
        val third = session(listOf(page(0, 560, 1200)), imaging = imaging, resources = resources, saves = saves, marks = marks)
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            second.setViewport(400, 500)
            second.rendered(500)
            third.setViewport(400, 500)

            third.showing { shown -> shown.waiting == waitingForOtherWindows && shown.pages.all { it.tiles.isEmpty() } }
            resources.awaitNoDecoderHeld()
            // The others still decode, and a request of another kind is served at once.
            assertTrue(first.scrollBy(900f) > 0f)
            assertEquals(2, first.rendered(500).pages.last().number)
            withTimeout(3_000) { resources.tileBytes.reserve(4_096) }.release()
            assertTrue(third.waitsForOtherWindows())

            if (minimizeSecond) second.setHidden(true) else second.close()
            third.drawnWithoutNotice(500)
            assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
            assertEquals(0, unreserved.get(), "A band was decoded without its pixels reserved.")
            assertEquals(0, saves.attempts.get(), "Something was saved.")
            assertEquals(0, marks.attempts.get(), "A chapter was marked read.")
        } finally {
            first.close()
            second.close()
            third.close()
        }
        assertReleased(resources)
    }

    /**
     * A shows about 1.7 MB of a 4 MiB budget, and B and C each need 1.5 MB of whole-image decoding beside their own
     * 1.7 MB, so neither fits while A shows and only one of them at a time once A is minimized.
     */
    @Test
    fun twoWindowsWaitingForPixelsTakeTheTurnOneAtATimeOnceTheWindowTheyWaitedOnIsMinimized() = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val blocker = session(listOf(page(0, 560, 1200)), resources = resources)
        val waiting = List(2) { session(listOf(page(0, 560, 1200)), chapterPages = FakePages(wholeImageBytes = 1_500_000), resources = resources) }
        fun ReaderSession.drawnNow() = view.value.let { it is ReaderView.Showing && it.waiting == null && it.pages.all { page -> page.covers(500f) } }
        try {
            blocker.setViewport(400, 500)
            blocker.rendered(500)
            for (reader in waiting) {
                reader.setViewport(400, 500)
                reader.showing { it.waiting == waitingForOtherWindows }
            }

            blocker.setHidden(true)
            // Neither view signals the other, so poll until one of them is drawn.
            val drawn = withTimeout(10_000) {
                while (waiting.none { it.drawnNow() }) delay(5)
                waiting.first { it.drawnNow() }
            }
            assertEquals(waiting.first(), drawn, "The first eligible window in line should draw first.")
            val other = waiting.single { it !== drawn }
            other.showing { shown -> shown.waiting == waitingForOtherWindows && shown.pages.all { it.tiles.isEmpty() } }

            drawn.close()
            other.drawnWithoutNotice(500)
            assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        } finally {
            blocker.close()
            waiting.forEach { it.close() }
        }
        assertReleased(resources)
    }

    /**
     * B shows 0.64 MB and decodes with 2.7 MB of whole-image decoding, which fits in 4 MiB beside A's view of 0.8 MB,
     * but not while A also decodes the band below its view with 1 MB of its own, held by a gate. Once A's view grows
     * to 1.76 MB, B no longer fits beside it.
     */
    @Test
    fun aBandQueuedBesideAnotherWindowLeavesTheQueueWhenThatWindowsViewGrowsAndDrawsOnceItShrinks() = runBlocking {
        val resources = resources(decoders = 3, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val gate = Gate("gate")
        val firstImaging = FakeImaging(pageGates = mapOf("1.png" to gate))
        val firstPages = FakePages(wholeImageBytesOf = mapOf("1.png" to 1_000_000))
        val first = session(listOf(page(0, 400, 500), page(1, 400, 2400)), chapterPages = firstPages, imaging = firstImaging, resources = resources)
        val second = session(listOf(page(0, 400, 400)), chapterPages = FakePages(wholeImageBytes = 2_700_000), resources = resources)
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            withTimeout(5_000) { firstImaging.decodingPage.getValue("1.png").await() }
            second.setViewport(400, 400)
            // Nothing signals that the band queued, so poll until it does.
            withTimeout(5_000) { while (!resources.tileBytes.isContended) delay(5) }

            first.setViewport(400, 1100)
            second.showing { shown -> shown.waiting == waitingForOtherWindows && shown.pages.all { it.tiles.isEmpty() } }
            gate.open()
            first.rendered(1100)
            resources.awaitNoDecoderHeld()
            assertTrue(second.waitsForOtherWindows())

            first.setViewport(400, 500)
            second.drawnWithoutNotice(400)
            first.rendered(500)
            assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        } finally {
            gate.release()
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aWindowWaitingForPixelsWhoseViewGrowsPastTheBudgetSaysItsPageIsTooLarge() = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val first = session(listOf(page(0, 560, 1200)), resources = resources)
        val second = session(listOf(page(0, 400, 4000)), chapterPages = FakePages(wholeImageBytes = 2_600_000), resources = resources)
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            // 0.5 MB of bands and 2.6 MB of decoding fit alone, but not beside the first view's 1.6 MB.
            second.setViewport(400, 300)
            second.showing { it.waiting == waitingForOtherWindows }
            // 1.8 MB of bands, still decoded at full width, and the decoding no longer fit at all.
            second.setViewport(400, 1100)
            val shown = second.showing { shown -> shown.pages.single().failure != null }
            assertEquals("This page is too large to show on this device.", shown.pages.single().failure)
            second.showing { it.notice == null && it.waiting == null }
        } finally {
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aWindowClosedOrMinimizedWhileItWaitsForPixelsIsListedNowhereAndLetsTheOthersDecodeAhead() = runBlocking {
        for (close in listOf(true, false)) {
            val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
            val first = session(listOf(page(0, 560, 1200)), resources = resources)
            val second = session(listOf(page(0, 560, 1200)), chapterPages = FakePages(wholeImageBytes = 1_500_000), resources = resources)
            val third = session((0 until 3).map { page(it, 400, 400) }, resources = resources)
            try {
                first.setViewport(400, 500)
                first.rendered(500)
                second.setViewport(400, 500)
                second.showing { it.waiting == waitingForOtherWindows }
                if (close) second.close() else second.setHidden(true)
                assertTrue(!resources.lists(second), "A window that stopped waiting is still listed.")
                assertTrue(resources.roomState().line.isEmpty())

                // A view of one 400 × 400 page keeps the page below it decoded too.
                third.setViewport(400, 400)
                third.rendered(400)
                // Nothing signals that the page below the view is decoded, so poll until more than the views need is kept.
                val ahead = withTimeoutOrNull(5_000) {
                    while (resources.tileBytes.inUse <= resources.roomState().claims.values.sumOf { it.visible }) delay(5)
                }
                assertNotNull(ahead, "No band was kept ahead of a view.")
            } finally {
                first.close()
                second.close()
                third.close()
            }
            assertReleased(resources)
        }
    }

    /**
     * A shows about 1.7 MB of a 4 MiB budget. B opens at the end of eight 400 × 400 pages and shows about 640 KB, and the
     * check of its skipped fourth page needs 1.9 MB of whole-image decoding beside that, which fits only once A is minimized
     * or B shows fewer pixels.
     */
    private fun checkBesideAnotherWindow(block: suspend (other: ReaderSession, reader: ReaderSession, saves: Saves, resources: ReaderResources) -> Unit) = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val saves = Saves()
        val other = session(listOf(page(0, 560, 1200)), resources = resources)
        val chapter = (0 until 8).map { page(it, 400, 400) }
        val reader = session(chapter, chapterPages = FakePages(wholeImageBytesOf = mapOf("3.png" to 1_900_000)), resources = resources, saves = saves, atEnd = true)
        try {
            other.setViewport(400, 500)
            other.rendered(500)
            reader.setViewport(400, 400)
            reader.rendered(400)
            reader.scrollBy(1f)
            reader.settle()
            assertTrue(reader.drawFramesUntil { reader.waitsForOtherWindows() }, "The check never waited for the other window.")
            block(other, reader, saves, resources)
            assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        } finally {
            other.close()
            reader.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aCheckWaitingForAnotherWindowHoldsNothingKeepsTheViewDrawnAndGoesOnOnceThatWindowIsMinimized() = checkBesideAnotherWindow { other, reader, saves, resources ->
        reader.showing { shown -> shown.waiting == waitingForOtherWindows && shown.pages.all { it.covers(400f) } }
        resources.awaitNoDecoderHeld()
        assertEquals(0, saves.completions)

        other.setHidden(true)
        assertTrue(reader.drawFramesUntil(10_000) { saves.completions > 0 }, "The check did not complete the chapter once the other window was minimized.")
        reader.showing { it.notice == null && it.waiting == null }
    }

    @Test
    fun aCheckWaitingForAnotherWindowGoesOnOnceItsOwnViewShowsFewerPixels() = checkBesideAnotherWindow { _, reader, saves, _ ->
        // Still at the end, and the pages on show are read, so the check goes on rather than starting over.
        reader.setViewport(400, 100)
        assertTrue(reader.drawFramesUntil(10_000) { saves.completions > 0 }, "The check still waited after its own view shrank.")
        reader.showing { it.notice == null && it.waiting == null }
    }

    @Test
    fun aWindowWaitingForPixelsAtTheEndCompletesNothingUntilItsViewIsDrawnAgain() = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val saves = Saves()
        val first = session(listOf(page(0, 560, 1200)), resources = resources)
        val second = session(listOf(page(0, 560, 1200)), chapterPages = FakePages(wholeImageBytes = 1_500_000), resources = resources, saves = saves, atEnd = true)
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            second.setViewport(400, 500)
            second.showing { it.waiting == waitingForOtherWindows }
            second.scrollBy(1f)
            second.settle()
            assertTrue(!second.drawFramesUntil(500) { saves.completions > 0 }, "A view waiting for pixels completed its chapter.")

            first.setHidden(true)
            assertTrue(second.drawFramesUntil(10_000) { saves.completions > 0 }, "The end drawn once the view stopped waiting did not complete the chapter.")
        } finally {
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    /**
     * A shows about 1.6 MB of a 4 MiB budget. B's first page shows 0.64 MB and decodes with 2.6 MB of whole-image
     * decoding, which fits alone but not beside A, and is read only once its gate opens, while the page below the view
     * is already decoding ahead behind a gate of its own.
     */
    @Test
    fun aWindowThatJoinsTheLineWhileItDecodesAheadStopsAndCountsNothingUntilItsTurn() = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val read = CompletableDeferred<Unit>()
        val gate = Gate("gate")
        val imaging = FakeImaging(pageGates = mapOf("1.png" to gate))
        val first = session(listOf(page(0, 560, 1200)), resources = resources)
        val second = session(
            listOf(page(0, 400, 400), page(1, 400, 2400)), resources = resources, imaging = imaging,
            chapterPages = FakePages(wholeImageBytesOf = mapOf("0.png" to 2_600_000), held = mapOf("0.png" to read)),
        )
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            second.setViewport(400, 400)
            withTimeout(5_000) { imaging.decodingPage.getValue("1.png").await() }
            read.complete(Unit)
            second.showing { shown -> shown.waiting == waitingForOtherWindows && shown.pages.all { it.tiles.isEmpty() } }

            gate.open()
            resources.awaitNoDecoderHeld()
            // Nothing signals that no further decode starts, so give one the time to.
            delay(300)
            assertEquals(1, imaging.decodes.count { it.page == "1.png" }, "The waiting window went on decoding ahead.")
            assertTrue(1 !in second.confirmedPages, "A band decoded while the window waited counted for its page.")
            assertTrue(second.waitsForOtherWindows())

            first.setHidden(true)
            second.drawnWithoutNotice(400)
            // Decoding ahead is skipped when no room is left, so the page counts once it is on show.
            second.scrollBy(400f)
            second.rendered(400)
            assertTrue(second.drawFramesUntil { 1 in second.confirmedPages }, "The page below the view did not count once it was drawn.")
            assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        } finally {
            gate.release()
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aBandDecodedAcrossAWholeWaitIsDiscardedAndDecodedAgainWhenShown() = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val read = CompletableDeferred<Unit>()
        val gate = Gate("gate")
        val imaging = FakeImaging(pageGates = mapOf("1.png" to gate))
        val first = session(listOf(page(0, 560, 1200)), resources = resources)
        // The page just below the view has only one band, so no other band can confirm it.
        val second = session(
            listOf(page(0, 400, 400), page(1, 400, 80)), resources = resources, imaging = imaging,
            chapterPages = FakePages(wholeImageBytesOf = mapOf("0.png" to 2_600_000), held = mapOf("0.png" to read)),
        )
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            second.setViewport(400, 400)
            withTimeout(5_000) { imaging.decodingPage.getValue("1.png").await() }
            read.complete(Unit)
            second.showing { it.waiting == waitingForOtherWindows }
            first.setHidden(true)
            second.drawnWithoutNotice(400)

            gate.open()
            resources.awaitNoDecoderHeld()
            assertTrue(1 !in second.confirmedPages, "The decode spanning the wait confirmed the page.")
            assertEquals(400L * 400 * 4, resources.tileBytes.inUse, "The band below the view was kept.")
            second.scrollBy(80f)
            second.rendered(400)
            assertEquals(2, imaging.decodes.count { it.page == "1.png" })
            assertTrue(1 in second.confirmedPages)
        } finally {
            gate.release()
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aCheckDecodedAcrossAWholeWaitMustRunAgainBeforeCompletion() = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val gate = Gate("gate")
        val imaging = FakeImaging(pageGates = mapOf("0.png" to gate))
        val first = session(listOf(page(0, 560, 1200)), resources = resources)
        // Run on the decoder dispatcher so cancellation needs no dispatcher switch on return from decode.
        val second = session(
            listOf(page(0, 400, 400), page(1, 400, 2400)), resources = resources, imaging = imaging, atEnd = true,
            chapterPages = FakePages(wholeImageBytesOf = mapOf("1.png" to 1_500_000)),
            scope = CoroutineScope(scope.coroutineContext + resources.decoding),
        )
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            second.setViewport(400, 200)
            second.rendered(200)
            second.scrollBy(1f)
            second.settle()
            assertTrue(second.drawFramesUntil { imaging.decodingPage.getValue("0.png").isCompleted })

            second.setViewport(400, 1000)
            second.showing { it.waiting == waitingForOtherWindows }
            first.setHidden(true)
            second.drawnWithoutNotice(1000)
            gate.open()
            resources.awaitNoDecoderHeld()
            assertTrue(0 !in second.confirmedPages, "The check spanning the wait confirmed the skipped page.")
            assertTrue(second.drawFramesUntil { 0 in second.confirmedPages })
            assertEquals(2, imaging.decodes.count { it.page == "0.png" })
        } finally {
            gate.release()
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aCheckReservesAndDecodesNoFurtherBandOnceItsWindowJoinsTheLine() = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val firstBandChecked = AtomicBoolean()
        val betweenBands = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        val imaging = FakeImaging(onWorkingBytes = { page ->
            if (page == "0.png" && firstBandChecked.get()) {
                betweenBands.complete(Unit)
                gate.await(10, TimeUnit.SECONDS)
            }
        }, during = { decode ->
            if (decode.page == "0.png" && decode.sample == 1) firstBandChecked.set(true)
        }).apply { failing = { it.page == "0.png" && it.sample == 2 } }
        val first = session(listOf(page(0, 560, 1200)), resources = resources)
        val second = session(
            listOf(page(0, 400, 400), page(1, 400, 2400)), resources = resources, imaging = imaging,
            chapterPages = FakePages(wholeImageBytesOf = mapOf("1.png" to 1_500_000)),
            scope = CoroutineScope(scope.coroutineContext + resources.decoding),
        )
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            // One failed band at half resolution needs several bands on retry at full resolution.
            second.setViewport(200, 200)
            second.offeringRetry()
            second.scrollBy(10_000f)
            second.setViewport(400, 200)
            second.retry()
            second.showing { it.problem == null }
            second.scrollBy(10_000f)
            second.settle()
            assertTrue(second.drawFramesUntil { betweenBands.isCompleted }, "The check never reached its second band.")

            second.setViewport(400, 1000)
            second.showing { it.waiting == waitingForOtherWindows }
            withTimeout(5_000) { while (resources.decoders.inUse != 1L) delay(5) }
            val pixels = resources.tileBytes
            // Leave just one band free so even a transient reservation raises the peak.
            val held = assertNotNull(pixels.tryReserve(pixels.capacity - pixels.inUse - resources.limits.tileBytesTarget))
            try {
                val peak = pixels.peak
                gate.countDown()
                resources.awaitNoDecoderHeld()
                assertTrue(second.waitsForOtherWindows())
                assertEquals(1, imaging.decodes.count { it.page == "0.png" && it.sample == 1 }, "The check decoded another band in line.")
                assertEquals(peak, pixels.peak, "The check reserved another band in line.")
            } finally {
                held.release()
            }
        } finally {
            gate.countDown()
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aPageQueuedForADecoderDoesNotOpenItWhileItsWindowWaitsInLine() = runBlocking {
        val resources = resources(decoders = 1, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val read = CompletableDeferred<Unit>()
        val opened = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        val openings = CopyOnWriteArrayList<String>()
        val imaging = FakeImaging(onOpen = { name, _ ->
            openings += name
            if (name == "0.png") {
                opened.complete(Unit)
                gate.await(10, TimeUnit.SECONDS)
            }
        })
        val first = session(listOf(page(0, 560, 1200)), resources = resources)
        val second = session(
            listOf(page(0, 400, 400), page(1, 400, 80)), resources = resources, imaging = imaging,
            chapterPages = FakePages(wholeImageBytesOf = mapOf("0.png" to 2_600_000), held = mapOf("1.png" to read)),
        )
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            second.setViewport(400, 400)
            withTimeout(5_000) { opened.await() }
            read.complete(Unit)
            withTimeout(5_000) { while (!resources.decoders.isContended) delay(5) }
            gate.countDown()
            second.showing { it.waiting == waitingForOtherWindows }
            resources.awaitNoDecoderHeld()
            assertEquals(listOf("0.png"), openings.toList(), "The queued page opened a decoder while in line.")

            first.setHidden(true)
            second.drawnWithoutNotice(400)
            second.scrollBy(80f)
            second.rendered(400)
            assertTrue("1.png" in openings)
        } finally {
            gate.countDown()
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aWindowWaitingForPixelsWhosePlaceCouldNotBeSavedSaysBoth() = runBlocking {
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val saves = Saves(failWith = IOException("The disk is full."))
        val first = session(listOf(page(0, 560, 1200)), resources = resources)
        val second = session(listOf(page(0, 560, 1200), page(1, 560, 1200)), chapterPages = FakePages(wholeImageBytes = 1_500_000), resources = resources, saves = saves)
        try {
            first.setViewport(400, 500)
            first.rendered(500)
            second.setViewport(400, 500)
            second.showing { it.waiting == waitingForOtherWindows || it.notice == waitingForOtherWindows }
            second.scrollBy(100f)
            second.settle()
            val shown = second.showing { it.notice == "Your place couldn't be saved." }

            assertEquals(waitingForOtherWindows, shown.waiting, "The failed save hid that the window waits for image memory.")
            assertTrue(shown.pages.all { it.tiles.isEmpty() })
            first.setHidden(true)
            val drawn = second.showing { it.waiting == null && it.pages.all { page -> page.covers(500f) } }
            assertEquals("Your place couldn't be saved.", drawn.notice)
        } finally {
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    /**
     * Runs seeded sequences of operations on two or three windows sharing a small pixel budget. After each step the
     * budget was never exceeded. Once nothing changes any more, every window that fits beside the others is drawn,
     * every other one waits and says so, no closed or minimized window is listed anywhere, and no window saved or
     * completed more than the person's input while it showed could earn. RENKAN_READER_MEMORY_SEEDS sets how many
     * seeds run, and RENKAN_READER_MEMORY_SEED runs only that one.
     */
    @Test
    fun windowsSharingASmallPixelBudgetStayWithinItAndEveryWindowThatFitsIsDrawn() {
        val only = System.getenv("RENKAN_READER_MEMORY_SEED")?.toLong()
        val count = System.getenv("RENKAN_READER_MEMORY_SEEDS")?.toLong() ?: 300L
        for (seed in only?.let { listOf(it) } ?: (1L..count).toList()) {
            try {
                runBlocking { windowsWithSeed(seed) }
            } catch (failure: Throwable) {
                throw AssertionError("Seed $seed failed: ${failure.message}", failure)
            }
        }
    }

    /** A window of [windowsWithSeed], and what the person's input while it showed could earn. */
    private class Window(val session: ReaderSession, val saves: Saves, val imaging: FakeImaging, var height: Int) {
        var hidden = false
        var closing: Job? = null

        /** Settles after movement and frames after input, while the window showed, each of which may save once. */
        var earned = 0
        var movedSinceSettle = false
        var inputSinceShown = false
    }

    private suspend fun windowsWithSeed(seed: Long) {
        val random = Random(seed)
        val resources = resources(decoders = 2, tileBytes = 4L shl 20, tileBytesTarget = 1L shl 17)
        val holding = AtomicBoolean()
        val held = Semaphore(0)
        // One opening or decode already admitted can start as the window joins the line. A second cannot.
        val decodedInLine = CopyOnWriteArrayList<String>()
        val sizes = listOf(400 to 400, 560 to 1200, 400 to 2400)
        // A page of 5 MB decoding is too large anywhere, and 2 MB fits only beside little else.
        val wholeImages = listOf(0L, 0L, 1_000_000L, 2_000_000L, 5_000_000L)
        val heights = listOf(300, 500, 900, 1300)
        val windows = ArrayList<Window>()
        val steps = ArrayList<String>()
        fun open() {
            val pages = (0 until random.nextInt(2, 5)).map { index -> sizes.random(random).let { (width, height) -> page(index, width, height) } }
            val saves = Saves()
            val number = windows.size
            val lastWait = ConcurrentHashMap<Int, Any>()
            // A check and the page's own work each read their own bytes and reuse them across openings.
            val openedInWait = ConcurrentHashMap<Pair<String, PageBytes>, Any>()
            lateinit var reader: ReaderSession
            val imaging = FakeImaging(onOpen = { page, bytes ->
                val waitingAt = resources.roomState().claims[reader]?.waitingAt
                if (waitingAt != null && openedInWait.put(page to bytes, waitingAt) === waitingAt) decodedInLine += "window $number opened $page again in line"
            }, during = { decode ->
                val waitingAt = resources.roomState().claims[reader]?.waitingAt
                if (waitingAt != null && lastWait.put(decode.opening, waitingAt) === waitingAt) decodedInLine += "window $number decoded ${decode.page} again in line"
                if (holding.get()) held.tryAcquire(10, TimeUnit.SECONDS)
            })
            val session = session(
                pages, chapterPages = FakePages(wholeImageBytesOf = pages.associate { it.entryName to wholeImages.random(random) }),
                imaging = imaging, resources = resources, saves = saves, atEnd = random.nextInt(4) == 0,
            )
            reader = session
            val window = Window(session, saves, imaging, heights.random(random))
            session.setViewport(400, window.height)
            windows += window
            steps += "open ${windows.size - 1}: ${pages.map { "${it.size!!.width}x${it.size.height}" }} at ${window.height}"
        }
        open()
        open()
        try {
            repeat(30) {
                val open = windows.filter { it.closing == null }
                val window = open.random(random)
                val number = windows.indexOf(window)
                when (random.nextInt(11)) {
                    0 -> if (open.size < 3) open()
                    1 -> {
                        window.height = heights.random(random)
                        window.session.setViewport(400, window.height)
                        steps += "resize $number to ${window.height}"
                    }
                    2 -> {
                        val by = listOf(-600f, -200f, 200f, 600f).random(random)
                        window.session.scrollBy(by)
                        if (!window.hidden) {
                            window.movedSinceSettle = true
                            window.inputSinceShown = true
                        }
                        steps += "scroll $number by $by"
                    }
                    3 -> {
                        window.session.settle()
                        if (!window.hidden && window.movedSinceSettle) window.earned++
                        if (!window.hidden) window.movedSinceSettle = false
                        steps += "settle $number"
                    }
                    4 -> {
                        window.session.setHidden(true)
                        window.hidden = true
                        window.movedSinceSettle = false
                        window.inputSinceShown = false
                        steps += "minimize $number"
                    }
                    5 -> {
                        window.session.setHidden(false)
                        window.hidden = false
                        steps += "restore $number"
                    }
                    6 -> if (open.size > 1) {
                        // Closing waits for decodes, which may be held, so it runs beside the steps.
                        window.closing = scope.launch(start = CoroutineStart.UNDISPATCHED) { window.session.close() }
                        steps += "close $number"
                        assertTrue(!resources.lists(window.session), "A window that began closing is still listed.")
                    }
                    7 -> {
                        holding.set(true)
                        steps += "hold decodes"
                    }
                    8 -> {
                        held.release()
                        steps += "release a decode"
                    }
                    9 -> (window.session.view.value as? ReaderView.Showing)?.let { shown ->
                        window.session.drawn(shown.frame)
                        // Only a frame that draws the whole view, which no wait for memory leaves blank, can complete the chapter.
                        val whole = shown.waiting == null && shown.pages.all { it.failure != null || it.covers(window.height.toFloat()) }
                        if (!window.hidden && window.inputSinceShown && whole) window.earned++
                        steps += "draw $number"
                    }
                    else -> {
                        // Lets the work started so far go on before the next step.
                        yield()
                    }
                }
                assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity, "${resources.tileBytes.peak} bytes were reserved at once after $steps.")
            }
            holding.set(false)
            held.release(10_000)
            awaitSettled(resources, windows, steps)
            assertEquals(emptyList(), decodedInLine.toList(), "after $steps")
        } finally {
            holding.set(false)
            held.release(10_000)
            for (window in windows) if (window.closing == null) window.session.close()
            windows.mapNotNull { it.closing }.joinAll()
        }
        assertReleased(resources)
        windows.forEachIndexed { number, window ->
            assertTrue(window.saves.attempts.get() <= window.earned, "Window $number saved ${window.saves.attempts.get()} times, but input earned ${window.earned}, after $steps.")
        }
    }

    /** Nothing signals that every window stopped changing, so polls until each is as it must be then, or says how one is not. */
    private suspend fun awaitSettled(resources: ReaderResources, windows: List<Window>, steps: List<String>) {
        var problems = ""
        val settled = withTimeoutOrNull(15_000) {
            while (true) {
                problems = unsettled(resources, windows)
                if (problems.isEmpty()) break
                delay(10)
            }
        }
        assertNotNull(settled, "$problems after $steps")
    }

    private fun unsettled(resources: ReaderResources, windows: List<Window>): String {
        val room = resources.roomState()
        val problems = ArrayList<String>()
        if (room.turn != null) problems += "window ${windows.indexOfFirst { it.session === room.turn }} holds the turn"
        windows.forEachIndexed { number, window ->
            val session = window.session
            if (window.closing != null) {
                if (resources.lists(session)) problems += "closed window $number is listed"
                return@forEachIndexed
            }
            val shown = session.view.value as? ReaderView.Showing
            if (shown == null) {
                problems += "window $number shows ${session.view.value}"
                return@forEachIndexed
            }
            val waits = shown.waiting == waitingForOtherWindows
            if (window.hidden) {
                if (resources.lists(session) || waits || shown.pages.any { it.tiles.isNotEmpty() }) problems += "minimized window $number holds or waits"
                return@forEachIndexed
            }
            val claim = room.claims[session]
            val drawn = shown.pages.all { it.failure != null || it.covers(window.height.toFloat()) }
            when {
                claim?.waiting == true -> {
                    if (window.imaging.open.get() > 0) problems += "window $number waits with a decoder open"
                    val others = room.claims.filterKeys { it !== session }.values.sumOf { it.counted }
                    if (claim.needs + others <= resources.tileBytes.capacity) problems += "window $number waits though ${claim.needs} fits beside $others"
                    if (!waits) problems += "window $number waits without saying so"
                }
                !drawn -> problems += "window $number is not drawn: ${shown.pages.map { "${it.number}: ${it.tiles.size} bands, ${it.failure}" }}, notice ${shown.notice}"
                waits && !session.checkWaitsForRoom -> problems += "window $number says it waits without a reason"
            }
        }
        if (problems.isNotEmpty()) {
            problems += "claims ${room.claims.map { (session, claim) -> "${windows.indexOfFirst { it.session === session }}: ${claim.visible}/${claim.needs}${if (claim.waiting) " waiting" else ""}" }}"
            problems += "${resources.tileBytes.inUse} pixel bytes and ${resources.decoders.inUse} decoders in use"
        }
        return problems.joinToString("; ")
    }

    @Test
    fun aMinimizedViewGivesBackEveryBandAndShowsTheSamePlaceAgainOnceRestoredWithoutSaving() = runBlocking {
        val resources = resources()
        val saves = Saves()
        val first = session(listOf(page(0, 400, 400)), resources = resources)
        val second = session(listOf(page(0, 400, 1200), page(1, 400, 1200)), start = PageAnchor(PageId("p0"), 0.25), resources = resources, saves = saves)
        try {
            first.setViewport(400, 400)
            first.rendered(400)
            // The first view shows its whole page and has nothing around it, so it holds the same pixels from now on.
            val firstHolds = resources.tileBytes.inUse
            second.setViewport(400, 400)
            val before = second.rendered(400)

            second.setHidden(true)
            val hidden = second.showing { shown -> shown.pages.all { it.tiles.isEmpty() } }
            // Decodes in progress end without a signal, so poll until their pixels are back.
            withTimeout(5_000) { while (resources.tileBytes.inUse != firstHolds || resources.decoders.inUse > 0) delay(5) }
            assertTrue(!resources.lists(second), "A minimized view is still listed in the shared resources.")
            assertEquals(before.pages.map { it.number to it.top }, hidden.pages.map { it.number to it.top })

            second.setHidden(false)
            val after = second.rendered(400)
            assertEquals(before.pages.map { it.number to it.top }, after.pages.map { it.number to it.top })
            assertEquals(0, saves.attempts.get(), "Minimizing or restoring saved a place.")
        } finally {
            first.close()
            second.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aBandDecodedAcrossAMinimizeIsNeitherKeptNorEvidenceOfItsPage() = runBlocking {
        val gate = Gate("gate")
        val imaging = FakeImaging(pageGates = mapOf("0.png" to gate))
        val resources = resources()
        val session = session(listOf(page(0, 400, 400)), imaging = imaging, resources = resources)
        try {
            session.setViewport(400, 400)
            withTimeout(5_000) { imaging.decodingPage.getValue("0.png").await() }
            session.setHidden(true)
            gate.open()
            // The late band is disposed without a signal, so poll until it is.
            withTimeout(5_000) { while (imaging.produced.get() == 0 || imaging.produced.get() != imaging.disposed.get() || resources.decoders.inUse > 0) delay(5) }
            assertEquals(emptyList(), session.confirmedPages, "A band decoded across the minimize counted for its page.")
            assertTrue(!resources.lists(session), "A band decoded across the minimize listed the view again.")
            assertEquals(0, resources.tileBytes.inUse)

            session.setHidden(false)
            session.rendered(400)
            // Evidence is recorded without a signal, so poll until it is.
            withTimeout(5_000) { while (session.confirmedPages != listOf(0)) delay(5) }
        } finally {
            gate.release()
            session.close()
        }
        assertReleased(resources)
    }

    @Test
    fun aDragAtTheEndThatAMinimizeInterruptsSavesNothingAndOnlyFreshInputAfterRestoreCompletesTheChapter() = runBlocking {
        val saves = Saves()
        val session = session(listOf(page(0, 400, 400), page(1, 400, 400)), saves = saves, atEnd = true)
        try {
            session.setViewport(400, 400)
            session.rendered(400)
            // The person drags back and forward to the end, and a frame draws the end while the drag is held.
            assertTrue(session.scrollBy(-100f) < 0f)
            session.rendered(400)
            assertTrue(session.scrollBy(100f) > 0f)
            session.drawn(session.rendered(400).frame)

            session.setHidden(true)
            assertEquals(0f, session.scrollBy(-50f), "A minimized view moved.")
            session.settle()
            session.setHidden(false)
            session.rendered(400)
            // The release of the drag that began before the minimize comes late.
            session.settle()
            assertTrue(!session.drawFramesUntil(500) { saves.attempts.get() > 0 }, "The interrupted drag saved a place or a completion: ${saves.updates}")

            session.scrollBy(1f)
            session.settle()
            assertTrue(session.drawFramesUntil(10_000) { saves.completions > 0 }, "Moving forward at the end after the restore did not complete the chapter.")
        } finally {
            session.close()
        }
    }

    @Test
    fun turnsAndFramesWhileMinimizedDoNothing() = runBlocking {
        val saves = Saves()
        val session = session(listOf(page(0, 400, 400), page(1, 400, 400)), saves = saves, mode = ReadingMode.SinglePage)
        try {
            session.setViewport(400, 400)
            session.rendered(400)
            session.setHidden(true)
            assertTrue(session.showing().hidden)
            assertEquals(PageTurn.None, session.turn(forward = true), "A minimized view turned.")
            session.setHidden(false)
            val restored = session.showing()
            assertTrue(!restored.hidden)
            assertEquals(1, restored.hides)
            assertEquals(1, session.rendered(400).pages.single().number)
            assertTrue(!session.drawFramesUntil(300) { saves.attempts.get() > 0 }, "A turn while minimized was saved.")
        } finally {
            session.close()
        }
    }

    @Test
    fun aCheckAtTheEndThatAMinimizeStopsCountsNothingAndRunsAgainOnceThePersonReturns() = runBlocking {
        val gate = Gate("gate")
        val imaging = FakeImaging(pageGates = mapOf("1.png" to gate))
        val saves = Saves()
        val resources = resources()
        val session = session((0 until 4).map { page(it, 400, 400) }, imaging = imaging, resources = resources, saves = saves, atEnd = true)
        try {
            session.setViewport(400, 400)
            session.rendered(400)
            session.scrollBy(1f)
            session.settle()
            assertTrue(session.drawFramesUntil { imaging.decodingPage.getValue("1.png").isCompleted }, "The checks did not reach the second page.")

            session.setHidden(true)
            val confirmed = session.confirmedPages
            assertTrue(1 !in confirmed)
            gate.open()
            // The check's decode ends without a signal, so poll until its pixels are back.
            withTimeout(5_000) { while (resources.decoders.inUse > 0 || resources.tileBytes.inUse > 0) delay(5) }
            assertEquals(confirmed, session.confirmedPages, "A check that ended after the minimize, or a later one, counted for its page.")
            assertEquals(0, saves.completions)

            session.setHidden(false)
            session.rendered(400)
            assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 }, "Restoring the view completed the chapter.")
            session.scrollBy(1f)
            session.settle()
            assertTrue(session.drawFramesUntil(10_000) { saves.completions > 0 }, "Returning to the end after the restore did not complete the chapter.")
        } finally {
            gate.release()
            session.close()
        }
        assertReleased(resources)
    }

    /**
     * A's first band is one it decodes ahead while the read of its visible page is held. B's visible band starts to wait,
     * and looks for sessions holding bands, as A's decoding finishes, which A must see or be seen by. Each page is one band
     * of 960,000 bytes, and B's decoding also works with 4.5 MB, which fits the 6 MB budget only without A's band.
     */
    @Test
    fun bandDecodedAheadAsAVisibleBandOfAnotherSessionStartsToWaitGivesWayToIt() = runBlocking {
        val band = 400L * 600 * 4
        val resources = resources(decoders = 2, tileBytes = 6_000_000, tileBytesTarget = band)
        val readVisible = CompletableDeferred<Unit>()
        val firstHolding = AtomicBoolean()
        val holding = CountDownLatch(1)
        val swept = CountDownLatch(1)
        val heldUntilSwept = CompletableDeferred<Boolean>()
        resources.beforeHolding = {
            if (firstHolding.compareAndSet(false, true)) {
                holding.countDown()
                heldUntilSwept.complete(swept.await(10, TimeUnit.SECONDS))
            }
        }
        resources.swept = { swept.countDown() }
        val first = session(listOf(page(0, 400, 600), page(1, 400, 600)), chapterPages = FakePages(held = mapOf("0.png" to readVisible)), resources = resources)
        val second = session(listOf(page(0, 400, 600)), chapterPages = FakePages(wholeImageBytes = 4_500_000), resources = resources)
        try {
            first.setViewport(400, 600)
            assertTrue(withContext(Dispatchers.IO) { holding.await(5, TimeUnit.SECONDS) }, "The band ahead was never decoded.")
            second.setViewport(400, 600)
            assertTrue(withContext(Dispatchers.IO) { swept.await(5, TimeUnit.SECONDS) }, "The visible band never waited for room.")

            val shown = second.coveredOrFailed(600)

            assertTrue(heldUntilSwept.await(), "The band ahead was registered before the visible band looked for room.")
            assertTrue(shown.pages.all { it.failure == null })
            assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        } finally {
            swept.countDown()
            readVisible.complete(Unit)
            first.close()
            second.close()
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
        val (id, revision) = LibraryDatabase.open(path, PackageFormat.Apk).let { db ->
            try {
                val imported = db.write { it.importEdition(LocalEditionImport("Strip", null, null, listOf(chapter))) }.chapters.single()
                imported.chapterId to db.read { it.manifestRevisions(imported.chapterId).last() }
            } finally {
                db.close()
            }
        }
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        val saving = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val session = ReaderSession(
            title = "Strip",
            chapterId = chapterId,
            resources = resources(),
            imaging = FakeImaging(),
            scope = scope,
            load = { LoadedChapter(id, 0, revision, null, FakePages()) },
            mark = { _, _, _ -> error("Nothing was marked read.") },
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

        val stored = LibraryDatabase.open(path, PackageFormat.Apk).let { reopened ->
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
        val gate = Gate("gate")
        val resources = resources(decoders = 1)
        val imaging = FakeImaging(gate)
        val session = session(pages, imaging = imaging, resources = resources)
        session.setViewport(400, 600)
        withTimeout(3_000) { imaging.decoding.await() }
        session.scrollBy(3_600f)

        val closing = scope.launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
        try {
            delay(300)
            assertTrue(closing.isActive, "Closing returned while ${resources.decoders.inUse} decoders and ${resources.tileBytes.inUse} pixel bytes were held.")
        } finally {
            gate.release()
            withTimeout(3_000) { closing.join() }
        }
        gate.open()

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
            mark = { _, _, _ -> error("Nothing was marked read.") },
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

        // Each close runs on this thread until it first waits, so the first has begun before the second.
        val first = scope.launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
        val second = scope.launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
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
        val gate = Gate("gate")
        val imaging = FakeImaging(gate)
        val session = session(listOf(page(0, 1200, 30_000)), imaging = imaging)
        try {
            session.setViewport(1024, 768)
            withTimeout(3_000) { imaging.decoding.await() }
            session.setViewport(480, 768)
            session.setViewport(1024, 768)
            gate.open()

            session.coveredOrFailed(768)
            assertTrue((session.view.value as ReaderView.Showing).pages.all { it.failure == null })
        } finally {
            gate.release()
            session.close()
        }
    }

    /** An Android-sized strip below a short page, as when a tall interlaced page follows an ordinary one. */
    private val stripAfterAPage = listOf(page(0, 1024, 8192), page(1, 1024, 15_616))

    @Test
    fun visibleBandWaitingForRoomGivesWayWhenABandDecodedAheadComesIntoView() = runBlocking {
        val resources = resources(ReaderLimits.Android)
        val stripRead = CompletableDeferred<Unit>()
        val aheadGate = Gate("aheadGate")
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
            aheadGate.open()

            val shown = session.coveredOrFailed(256)
            assertEquals(listOf(1, 2), shown.pages.map { it.number })
            assertTrue(shown.pages[0].covers(256f), "The page above is not shown: $shown")
            assertNotNull(shown.pages[1].failure)
            assertTrue(!resources.tileBytes.isContended, "A band still waits for room.")
        } finally {
            aheadGate.release()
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

    /**
     * A page 400 × 3000 in bands of 100 rows, opened three quarters down a view 400 × 600, which keeps rows 1950 to
     * 3000 decoded. Moved back 450 rows, the view needs the band from row 1800 while rows 2400 to 3000 lie ahead of it.
     */
    private val tallPage = listOf(page(0, 400, 3000))
    private val threeQuartersDown = PageAnchor(PageId("p0"), 0.75)
    private val hundredRows = 400L * 100 * 4

    @Test
    fun bandsDecodedAheadStayWhenABandComesIntoViewWithRoomForIt() = runBlocking {
        val resources = resources(tileBytesTarget = hundredRows)
        val imaging = FakeImaging()
        val session = session(tallPage, start = threeQuartersDown, imaging = imaging, resources = resources)
        try {
            session.setViewport(400, 600)
            session.showing { it.pages.single().coversRows(1950f, 3000f) }
            assertEquals(-450f, session.scrollBy(-450f))

            val shown = session.showing { it.pages.single().coversRows(1500f, 2400f) }.pages.single()
            assertTrue(shown.coversRows(2400f, 3000f), "Bands decoded ahead were dropped: ${shown.tiles.map { it.top to it.bottom }}")
            assertEquals(imaging.decodes.size, imaging.decodes.distinctBy { it.top }.size, "A band was decoded twice.")
        } finally {
            session.close()
        }
        assertReleased(resources)
    }

    @Test
    fun bandsDecodedAheadGiveWayToABandThatComesIntoViewWithoutRoomForIt() = runBlocking {
        val resources = resources(tileBytes = 16 * hundredRows, tileBytesTarget = hundredRows)
        val session = session(tallPage, start = threeQuartersDown, resources = resources)
        var elsewhere: ResourceBudget.Reservation? = null
        try {
            session.setViewport(400, 600)
            session.showing { it.pages.single().coversRows(1950f, 3000f) }
            elsewhere = assertNotNull(resources.tileBytes.tryReserve(resources.tileBytes.capacity - resources.tileBytes.inUse))
            assertEquals(-450f, session.scrollBy(-450f))

            val shown = session.showing { it.pages.single().coversRows(1500f, 2400f) }.pages.single()
            assertTrue(shown.tiles.all { it.bottom <= 2400f }, "Bands decoded ahead kept their room: ${shown.tiles.map { it.top to it.bottom }}")
            assertTrue(resources.tileBytes.peak <= resources.tileBytes.capacity)
        } finally {
            session.close()
            elsewhere?.release()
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
        val aboveGate = Gate("aboveGate")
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
            aboveGate.open()
            session.showing { it.pages.size == 2 && it.pages.first().tiles.isNotEmpty() }
            assertEquals(64f, session.scrollBy(64f))
            work.resume()

            val shown = session.coveredOrFailed(256)
            assertEquals(listOf(2), shown.pages.map { it.number })
            assertNull(shown.pages.single().failure)
            assertTrue(!resources.tileBytes.isContended, "A band still waits for room.")
        } finally {
            aboveGate.release()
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
        val gate = Gate("gate")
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
            gate.open()
            withTimeout(3_000) { while (imaging.disposed.get() == 0) delay(5) }
            assertEquals(-5_000f, session.scrollBy(-5_000f))
            work.resume()

            val shown = session.coveredOrFailed(768)
            assertNull(shown.pages.single().failure)
            // Bands near the view may still be decoding.
            assertEquals(2, synchronized(imaging.decodes) { imaging.decodes.count { it.top == 0 } }, "The first band was not decoded once more.")
        } finally {
            gate.release()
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
        session.settle()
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
    fun endDrawnWhileTheDragIsHeldCompletesTheChapterOnlyOnceItIsReleasedWithoutAnotherFrame() = runBlocking {
        val saves = Saves()
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)

        session.readToTheEnd(600)
        assertTrue(!session.drawFramesUntil(500) { saves.attempts.get() > 0 }, "The end drawn while the drag was held was saved.")
        assertTrue(!session.savedAsRead)
        session.settle()
        saves.awaitUpdates(1)
        session.close()

        val update = saves.updates.single()
        assertTrue(update.completed, "Releasing the drag did not complete the chapter from the frame drawn while it was held.")
        assertEquals(PageAnchor(PageId("p7"), 0.0), update.position.anchor)
        assertEquals(PageAnchor(PageId("p7"), 0.0), update.furthest)
    }

    @Test
    fun dragHeldAtTheEndAndBroughtBackSavesNeitherTheEndNorTheCompletion() = runBlocking {
        val saves = Saves()
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)

        session.readToTheEnd(600)
        assertTrue(!session.drawFramesUntil(500) { saves.attempts.get() > 0 }, "The end drawn while the drag was held was saved.")
        assertEquals(-300f, session.scrollBy(-300f))
        session.settle()
        saves.awaitUpdates(1)
        assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 }, "A frame after the drag came back completed the chapter.")
        session.close()

        val update = saves.updates.single()
        assertTrue(!update.completed, "The end the drag left before its release completed the chapter.")
        assertEquals(PageAnchor(PageId("p6"), 0.5), update.position.anchor)
        assertEquals(PageAnchor(PageId("p6"), 0.5), update.furthest, "The furthest place reached the end the drag left before its release.")
    }

    @Test
    fun completionEarnedWhileTheDragIsHeldThatFailsToSaveIsSentAgainWithTheNextSettle() = runBlocking {
        val saves = Saves(failWith = IOException("The disk is full."))
        val session = session(pages, saves = saves)
        session.setViewport(400, 600)

        session.readToTheEnd(600)
        assertTrue(!session.drawFramesUntil(500) { saves.attempts.get() > 0 }, "The end drawn while the drag was held was saved.")
        session.settle()
        val failed = session.showing { it.notice != null }
        assertEquals(1, saves.attempts.get())
        saves.failWith = null
        session.settle()
        session.showing { it.notice == null }
        val savedAsRead = session.savedAsRead
        session.close()

        assertTrue(notSaved in failed.notice!!, failed.notice)
        val update = saves.updates.single()
        assertTrue(update.completed, "The completion that failed to save was not sent again.")
        assertEquals(PageAnchor(PageId("p7"), 0.0), update.position.anchor)
        assertTrue(savedAsRead)
    }

    @Test
    fun pagesReplacedWhileTheDragIsHeldAtTheEndCompleteTheChapterOnlyOnceTheReplacementDrawsTheEnd() = runBlocking {
        val saves = Saves()
        val gate = CompletableDeferred<Unit>()
        val replacement = FakePages(held = pages.associate { it.entryName to gate })
        val loads = AtomicInteger()
        val session = session(pages, saves = saves, load = {
            LoadedChapter(chapterId, 3, revision(pages), null, if (loads.getAndIncrement() == 0) FakePages() else replacement)
        })
        session.setViewport(400, 600)

        session.readToTheEnd(600)
        assertTrue(!session.drawFramesUntil(500) { saves.attempts.get() > 0 }, "The end drawn while the drag was held was saved.")
        session.reopen()
        withTimeout(5_000) { while (replacement.reads.isEmpty()) delay(5) }
        session.showing { shown -> shown.pages.all { it.tiles.isEmpty() } }
        session.settle()
        saves.awaitUpdates(1)
        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The end drawn before its pages were replaced completed the chapter.")

        gate.complete(Unit)
        assertTrue(session.drawFramesUntil { saves.completions > 0 }, "The replaced pages did not complete the chapter once they drew the end.")
        session.close()

        assertTrue(!saves.updates.first().completed, "The release completed the chapter from the pages that were replaced.")
        assertEquals(PageAnchor(PageId("p7"), 0.0), saves.updates.first { it.completed }.position.anchor)
    }

    @Test
    fun progressResetWhileTheDragIsHeldAtTheEndSavesAndCompletesNothing() = runBlocking {
        val saves = Saves()
        val session = session(pages, saves = saves, generation = 3)
        session.setViewport(400, 600)

        session.readToTheEnd(600)
        assertTrue(!session.drawFramesUntil(500) { saves.attempts.get() > 0 }, "The end drawn while the drag was held was saved.")
        assertTrue(session.markReset(4))
        session.settle()
        val reset = session.showing { it.notice != null }
        assertTrue(!session.drawFramesUntil(300) { saves.attempts.get() > 0 }, "A place was saved after progress started over.")
        session.close()

        assertTrue("reset" in reset.notice!!, reset.notice)
        assertEquals(0, saves.attempts.get())
        assertTrue(!session.savedAsRead)
    }

    @Test
    fun skippedPagesAreCheckedOneAtATimeBeforeTheChapterCompletes() = runBlocking {
        val chapter = (0 until 24).map { page(it) }
        val pagesObject = FakePages()
        val imaging = FakeImaging()
        val resources = resources(decoders = 2)
        val saves = Saves()
        val session = session(chapter, chapterPages = pagesObject, imaging = imaging, resources = resources, saves = saves)
        // Each page is 600 pixels tall. Keep the prefetch window inside the first and last
        // pages so a neighbour's decoder cannot overlap the skipped-page checks.
        val viewHeight = 250
        session.setViewport(400, viewHeight)
        session.rendered(viewHeight)

        session.scrollBy(100_000f)
        session.settle()
        session.rendered(viewHeight)
        withTimeout(3_000) { while (pagesObject.reading.get() > 0 || imaging.open.get() > 0) delay(5) }
        assertEquals(listOf(chapter.first().entryName, chapter.last().entryName), pagesObject.reads.toList())
        pagesObject.mostReading.set(0)
        imaging.mostOpen.set(0)

        assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "Checking the skipped pages did not complete the chapter.")
        session.close()

        val skipped = chapter.subList(1, chapter.lastIndex).map { it.entryName }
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
        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "Moving forward at the end completed the chapter before the movement settled.")
        session.settle()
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
        session.settle()
        session.rendered(600)
        withTimeout(3_000) { while (imaging.decodes.none { it.page == "1.png" && it.bottom == 1200 }) delay(5) }

        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed before the view reached its end.")
        assertEquals(10f, session.scrollBy(50f))
        session.settle()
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
        session.settle()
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
        session.settle()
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
    fun retryThatTheProblemDoesNotOfferLeavesTheSessionAsItIs() = runBlocking {
        val damaged = listOf(page(0), page(1, failure = PageFailure.DamagedImage))
        for (chapter in listOf(damaged, listOf(page(0)), emptyList())) {
            val loads = AtomicInteger()
            val chapterPages = FakePages()
            val session = session(chapter, load = {
                loads.incrementAndGet()
                LoadedChapter(chapterId, 3, revision(chapter), null, chapterPages)
            })
            session.setViewport(400, 600)
            val before = when {
                chapter.isEmpty() -> withTimeout(10_000) { session.view.first { it is ReaderView.Failed } }
                else -> session.rendered(600).also { assertEquals(if (chapter == damaged) setOf(ReaderAction.Rescan) else null, it.problem?.actions) }
            }
            val reads = chapterPages.reads.size

            session.retry()
            delay(200)
            val after = session.view.value
            session.close()

            assertEquals(1, loads.get(), "pages: ${chapter.size}")
            assertEquals(reads, chapterPages.reads.size, "pages: ${chapter.size}")
            assertEquals(before, after, "pages: ${chapter.size}")
        }
    }

    @Test
    fun bandDecodedWhileARetryReplacesThePagesStartsNoWorkOnTheEarlierPages() = runBlocking {
        val gate = Gate("gate")
        val imaging = FakeImaging(pageGates = mapOf("0.png" to gate))
        val resources = resources()
        val earlier = FakePages(missing = setOf("1.png"))
        val later = FakePages()
        val loads = AtomicInteger()
        val session = session(pages, imaging = imaging, resources = resources, load = {
            LoadedChapter(chapterId, 3, revision(pages), null, if (loads.incrementAndGet() == 1) earlier else later)
        })
        var readBefore = -1
        try {
            session.setViewport(400, 600)
            withTimeout(10_000) { imaging.decodingPage.getValue("0.png").await() }
            session.offeringRetry()

            session.retry()
            // Replacing waits for the held decode, so the band is decoded while the pages are being replaced.
            withTimeout(3_000) { while (!session.replacingPagesOnShow) delay(5) }
            readBefore = earlier.reads.size
            gate.open()
            withTimeout(10_000) { while (!earlier.closed) delay(5) }
            session.rendered(600)
        } finally {
            gate.release()
            session.close()
        }
        gate.open()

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
        session.settle()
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
        session.settle()
        session.rendered(600)

        assertTrue(session.drawFramesUntil(5_000) { pagesObject.reads.count { it == "3.png" } == 1 && pagesObject.reading.get() == 1 }, "The checks did not get there.")
        session.scrollBy(-300f)
        session.settle()
        withTimeout(3_000) { while (pagesObject.reading.get() > 0) delay(5) }
        assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 }, "The chapter completed after the person left its end.")

        session.scrollBy(300f)
        session.settle()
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
        session.settle()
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
        session.settle()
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
        val chapter = listOf(page(0), page(1))
        val session = session(chapter, load = {
            if (loads.incrementAndGet() == 1) {
                LoadedChapter(chapterId, 3, revision(chapter), null, FakePages(missing = setOf("1.png")))
            } else {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
                LoadedChapter(chapterId, 3, revision(chapter), null, later)
            }
        })
        session.setViewport(400, 600)
        session.rendered(600)
        session.offeringRetry()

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
        val opening = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val pagesObject = FakePages()
        val resources = resources()
        val session = session(pages, resources = resources, load = {
            opening.complete(Unit)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
            LoadedChapter(chapterId, 3, revision(pages), null, pagesObject)
        })
        session.setViewport(400, 600)
        withTimeout(10_000) {
            opening.await()
            // Closing marks the session closed before it first waits, which is for the opening.
            val closing = scope.launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
            gate.complete(Unit)
            closing.join()
        }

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
            // Closing saves whatever settling sent, so a place that was sent counts in the attempts.
            session.close()

            assertEquals(0, saves.attempts.get(), next)
            assertEquals(1, reloaded.closes.get(), next)
            assertEquals(next == "reset", "reset" in stopped.notice!!, stopped.notice)
        }
    }

    @Test
    fun progressResetWhileTheFirstPageDecodesStopsSavingWithItsOwnNotice() = runBlocking {
        val gate = Gate("gate")
        val imaging = FakeImaging(gate)
        val saves = Saves(failWith = ReadingStateResetException("reset"))
        val session = session(pages, imaging = imaging, saves = saves)
        val reset: ReaderView.Showing
        try {
            session.setViewport(400, 600)
            withTimeout(10_000) { imaging.decoding.await() }

            session.scrollBy(100f)
            session.settle()
            reset = session.showing { it.notice != null }
            gate.open()
            session.rendered(600)
            session.scrollBy(100f)
            session.settle()
            // Closing saves whatever settling sent, so a place that was sent counts in the attempts.
            session.close()
        } finally {
            gate.release()
            session.close()
        }
        gate.open()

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
        val gate = Gate("gate")
        val entered = CompletableDeferred<Unit>()
        val firstPageDecodes = AtomicInteger()
        val imaging = FakeImaging(during = {
            if (it.page == "0.png") {
                firstPageDecodes.incrementAndGet()
                entered.complete(Unit)
                gate.pass(10.seconds)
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
                session.settle()
                assertTrue(!session.drawFramesUntil(300) { firstPageDecodes.get() > 1 || chapterPages.reads.count { it == "0.png" } > 1 }, "Two checks ran at once: ${chapterPages.reads}")
            }
            gate.open()
            assertTrue(session.drawFramesUntil(10_000) { saves.completions > 0 }, "The checks did not resume once the decode finished.")
        } finally {
            gate.release()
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
        val gate = Gate("gate")
        val held = CompletableDeferred<Unit>()
        val imaging = FakeImaging(during = {
            if (it.page == "0.png" && it.top > 0) {
                held.complete(Unit)
                gate.pass(10.seconds)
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
            session.settle()
            assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed while a visible band was still decoding.")

            gate.open()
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
            gate.release()
            session.close()
        }
        assertReleased(resources)
        assertEquals(imaging.produced.get(), imaging.disposed.get())
    }

    @Test
    fun lastBandLessThanAPixelHighMustBeDrawnBeforeTheChapterCompletes() = runBlocking {
        // At 1024 pixels wide with 2 MiB bands, the last of the 1,025 rows is a band of its own, half a pixel on screen.
        val chapter = listOf(page(0, 2048, 1025))
        val gate = Gate("gate")
        val held = CompletableDeferred<Unit>()
        val imaging = FakeImaging(during = {
            if (it.top == 1024) {
                held.complete(Unit)
                gate.pass(10.seconds)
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
            session.settle()
            assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed before its last band was drawn.")

            gate.open()
            assertTrue(ReaderAction.Retry in assertNotNull(session.showing { it.problem != null }.problem).actions)
            imaging.failing = { false }
            session.retry()
            assertTrue(session.drawFramesUntil { saves.completions > 0 }, "A retry at the end did not complete the chapter.")
        } finally {
            gate.release()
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
                session.settle()
                assertTrue(session.drawFramesUntil { saves.completions > 0 }, "Stopping at $steps did not complete the chapter.")

                // The half-pixel last band takes the view's last row, and the band above it ends there.
                val last = (session.view.value as ReaderView.Showing).pages.last()
                val band = last.tiles.maxBy { it.top }
                assertTrue(band.height < 1f, "The last band is ${band.height} pixels high.")
                assertEquals(767..767, last.drawnRows(band), "After $steps the last band is not drawn on the view's last row.")
                assertEquals(767, last.drawnRows(last.tiles.minBy { it.top }).last + 1, "After $steps the bands do not meet at one edge.")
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
            val gate = Gate("gate")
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
                        gate.pass(10.seconds)
                        LoadedChapter(chapterId, 3, revision(pages), null, superseded)
                    }
                    else -> LoadedChapter(chapterId, 3, revision(pages), null, current)
                }
            })
            val shown: ReaderView.Showing
            try {
                session.setViewport(400, 600)
                if (opened) session.showing { it.problem != null } else withTimeout(10_000) { session.view.first { it is ReaderView.Failed } }
                session.retry()
                withTimeout(10_000) { held.await() }
                session.retry()

                session.reopen()
                session.wholeFrame(600)
                gate.open()
                // The held look-up closes what it returned only once it found itself superseded, so nothing can read it after.
                withTimeout(10_000) { while (superseded.closes.get() == 0) delay(5) }
                shown = session.wholeFrame(600)
            } finally {
                gate.release()
                session.close()
            }
            gate.open()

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
            val gate = Gate("gate")
            val held = CompletableDeferred<Unit>()
            // Holds the first decode, which cancellation cannot interrupt, so replacing the pages waits for it.
            val imaging = FakeImaging(during = { if (held.complete(Unit)) gate.pass(10.seconds) })
            val replaced = FakePages(missing = setOf("1.png"))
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
                session.offeringRetry()
                session.retry()
                withTimeout(10_000) { supersededLoaded.await() }
                session.reopen()
                withTimeout(10_000) { latestLoaded.await() }
                withTimeout(10_000) { while (superseded.closes.get() == 0) delay(5) }

                if (closeWhileReplacing) {
                    val closing = launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
                    gate.open()
                    withTimeout(10_000) { closing.join() }
                } else {
                    gate.open()
                    session.wholeFrame(600)
                    session.scrollBy(110f)
                    session.setViewport(401, 600)
                    session.wholeFrame(600)
                    assertTrue(current.reads.isNotEmpty(), "closeWhileReplacing: $closeWhileReplacing")
                }
            } finally {
                gate.release()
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


    private val ReaderView.Showing.numbers: List<Int> get() = pages.map { it.number }

    @Test
    fun pageLayoutsShowTheScreenHoldingThePlaceAndKeepItsPageAndOffsetAcrossLayoutsAndSizes() = runBlocking {
        val saves = Saves()
        val session = session(pages, start = PageAnchor(PageId("p3"), 0.5), saves = saves)
        session.setViewport(1200, 900)
        session.rendered(900)
        assertEquals(PageTurn.None, session.turn(forward = true), "A column does not turn.")

        session.setLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft)
        val single = session.showing { it.mode == ReadingMode.SinglePage }
        assertEquals(listOf(4), single.numbers)
        assertEquals(Triple(300f, 0f, 600f), single.pages.single().let { Triple(it.left, it.top, it.width) })
        assertEquals(900f, single.pages.single().height)
        saves.awaitUpdates(1)

        session.setLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
        val spread = session.showing { it.mode == ReadingMode.TwoPages }
        assertEquals(listOf(4, 5), spread.numbers, "The pages are listed in reading order.")
        assertEquals(listOf(600f, 0f), spread.pages.map { it.left }, "The earlier page is on the right.")
        saves.awaitUpdates(2)

        session.setLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight)
        assertEquals(listOf(0f, 600f), session.showing { it.direction == ReadingDirection.LeftToRight }.pages.map { it.left })
        session.setViewport(900, 1200)
        assertEquals(listOf(4, 5), session.showing { shown -> shown.pages.all { it.width == 450f } }.numbers)
        saves.awaitUpdates(3)

        session.setLayout(ReadingMode.Continuous, ReadingDirection.RightToLeft)
        val column = session.showing { it.mode == ReadingMode.Continuous }
        assertEquals(ReadingDirection.TopToBottom, column.direction, "A column always runs from top to bottom.")
        assertEquals(4, column.numbers.first())
        assertEquals(-675f, column.pages.first().top, "The column shows the place's page from where it was.")
        session.settle()
        session.close()

        assertEquals(
            listOf(
                ReadingMode.SinglePage to ReadingDirection.RightToLeft,
                ReadingMode.TwoPages to ReadingDirection.RightToLeft,
                ReadingMode.TwoPages to ReadingDirection.LeftToRight,
                ReadingMode.Continuous to ReadingDirection.TopToBottom,
            ),
            saves.updates.map { it.position.mode to it.position.direction },
        )
        assertTrue(saves.updates.all { it.position.anchor == PageAnchor(PageId("p3"), 0.5) && !it.completed }, "${saves.updates}")
    }

    @Test
    fun turningShowsTheNextScreenFromItsFirstPageSavesItAndStopsAtTheFirst() = runBlocking {
        val saves = Saves()
        val session = session(pages, start = PageAnchor(PageId("p0"), 0.25), saves = saves, mode = ReadingMode.TwoPages, direction = ReadingDirection.RightToLeft)
        session.setViewport(1200, 900)
        assertEquals(listOf(1), session.showing().numbers)
        assertEquals(0f, session.scrollBy(300f), "A page-at-a-time layout does not scroll.")

        assertEquals(PageTurn.Moved, session.turn(forward = true))
        assertEquals(listOf(2, 3), session.showing { it.numbers == listOf(2, 3) }.numbers)
        saves.awaitUpdates(1)
        assertEquals(PageTurn.Moved, session.turn(forward = true))
        saves.awaitUpdates(2)
        assertEquals(PageTurn.Moved, session.turn(forward = false))
        saves.awaitUpdates(3)
        assertEquals(PageTurn.Moved, session.turn(forward = false))
        assertEquals(listOf(1), session.showing { it.numbers == listOf(1) }.numbers)
        assertEquals(PageTurn.PastStart, session.turn(forward = false))
        saves.awaitUpdates(4)
        session.close()

        assertEquals(
            listOf("p1", "p3", "p1", "p0"),
            saves.updates.map { it.position.anchor.pageId.value },
        )
        assertTrue(saves.updates.all { it.position.anchor.offset == 0.0 }, "A turn shows the screen from its top.")
        assertEquals(PageAnchor(PageId("p3"), 0.0), saves.updates.last().furthest)
        assertTrue(saves.updates.all { it.position.mode == ReadingMode.TwoPages && it.position.direction == ReadingDirection.RightToLeft })
    }

    @Test
    fun savedPageLayoutReopensInItsModeAndDirectionOnTheScreenOfThePlaceWithoutSaving() = runBlocking {
        val saves = Saves()
        val session = session(pages, start = PageAnchor(PageId("p2"), 0.5), saves = saves, mode = ReadingMode.TwoPages, direction = ReadingDirection.LeftToRight)
        session.setViewport(1200, 900)

        val shown = session.rendered(900)
        assertEquals(ReadingMode.TwoPages to ReadingDirection.LeftToRight, shown.mode to shown.direction)
        assertEquals(listOf(2, 3), shown.numbers)
        assertEquals(listOf(0f, 600f), shown.pages.map { it.left })
        session.setViewport(1000, 900)
        session.rendered(900)
        session.settle()
        session.close()
        assertEquals(0, saves.attempts.get())
    }

    @Test
    fun pagesSideBySideAreDecodedForTheirOwnWidth() = runBlocking {
        val big = (0 until 3).map { page(it, 1600, 2400) }
        val imaging = FakeImaging()
        val session = session(big, imaging = imaging, mode = ReadingMode.TwoPages, direction = ReadingDirection.RightToLeft)
        session.setViewport(1200, 900)
        session.rendered(900)
        assertEquals(PageTurn.Moved, session.turn(forward = true))
        session.showing { it.numbers == listOf(2, 3) && it.pages.all { page -> page.covers(900f) } }
        session.close()

        assertEquals(setOf(2), imaging.decodes.filter { it.page == "1.png" || it.page == "2.png" }.map { it.sample }.toSet(), "Each page is 600 pixels wide on screen.")
    }

    @Test
    fun pagedChapterCompletesOnlyOnceThePersonReachesTheLastScreenAndEveryPageOnItIsDrawn() = runBlocking {
        val chapter = (0 until 5).map { page(it) }
        val saves = Saves()
        val imaging = FakeImaging().apply { failing = { it.page == "3.png" } }
        val resources = resources()
        val session = session(chapter, saves = saves, imaging = imaging, resources = resources, mode = ReadingMode.TwoPages, direction = ReadingDirection.RightToLeft)
        session.setViewport(1200, 900)
        session.rendered(900)

        assertEquals(PageTurn.Moved, session.turn(forward = true))
        assertEquals(PageTurn.Moved, session.turn(forward = true))
        val last = session.showing { it.numbers == listOf(4, 5) && it.problem != null }
        assertEquals("This page can't be decoded.", last.pages.first().failure)
        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed while a page beside the last one failed.")

        imaging.failing = { false }
        session.retry()
        assertTrue(session.drawFramesUntil { saves.completions > 0 }, "Retrying the failed partner at the end did not complete the chapter.")
        assertEquals(PageTurn.PastEnd, session.turn(forward = true))
        session.close()
        assertEquals(PageAnchor(PageId("p3"), 0.0), saves.updates.first { it.completed }.position.anchor)
        assertReleased(resources)
    }

    @Test
    fun oneScreenPagedChapterCompletesOnlyWhenThePersonTurnsForwardAndTheNextTurnGoesPastIt() = runBlocking {
        val saves = Saves()
        val session = session(listOf(page(0)), saves = saves, mode = ReadingMode.SinglePage, direction = ReadingDirection.TopToBottom)
        session.setViewport(1200, 900)
        session.rendered(900)
        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "Opening the chapter completed it.")

        assertEquals(PageTurn.PastStart, session.turn(forward = false))
        assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 }, "Turning back completed the chapter.")
        assertEquals(PageTurn.Arrived, session.turn(forward = true))
        assertTrue(session.drawFramesUntil { saves.completions > 0 }, "Turning forward at the end did not complete the chapter.")
        assertEquals(PageTurn.PastEnd, session.turn(forward = true))
        session.close()
        assertEquals(1, saves.completions)
    }

    @Test
    fun chapterOpenedAtItsEndShowsItsLastScreenWithoutSavingOrCompletingUntilThePersonMovesForward() = runBlocking {
        for (mode in listOf(ReadingMode.Continuous, ReadingMode.TwoPages)) {
            val saves = Saves()
            val session = session(pages, start = PageAnchor(PageId("p1"), 0.5), saves = saves, mode = mode, direction = ReadingDirection.RightToLeft, atEnd = true)
            session.setViewport(1200, 900)

            val shown = session.rendered(900)
            assertEquals(8, shown.numbers.last(), "$mode")
            if (mode == ReadingMode.Continuous) assertEquals(900f, shown.pages.last().let { it.top + it.height }, "The column ends at the view's bottom.")
            session.setViewport(1000, 900)
            assertEquals(8, session.rendered(900).numbers.last(), "Resizing keeps the end in view in $mode.")
            assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "Opening at the end completed the chapter in $mode.")
            assertEquals(0, saves.attempts.get(), "Opening at the end saved a place in $mode.")

            if (mode == ReadingMode.Continuous) assertEquals(0f, session.scrollBy(40f)) else assertEquals(PageTurn.Arrived, session.turn(forward = true))
            session.settle()
            assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "Moving forward at the end did not complete the chapter in $mode.")
            session.close()
        }
    }

    @Test
    fun lastBandOnHalfAPixelIsDrawnOnTheViewsLastRowBeforeTheChapterCompletes() = runBlocking {
        // At 1024 × 904 the chapter is 2,048.5 pixels high, so its last band ends the view half a pixel below the previous one.
        val chapter = listOf(page(0, 1024, 1536), page(1, 2048, 1025))
        val saves = Saves()
        val session = session(chapter, saves = saves, resources = resources(ReaderLimits.Android))
        try {
            session.setViewport(1024, 904)
            session.rendered(904)
            assertEquals(1144.5f, session.scrollBy(2_000f))
            session.settle()
            assertTrue(session.drawFramesUntil { saves.completions > 0 }, "Reaching the end did not complete the chapter.")

            val last = (session.view.value as ReaderView.Showing).pages.last()
            val band = last.tiles.single { it.bottom == last.height }
            assertTrue(band.height < 1f, "The last band is ${band.height} pixels high.")
            assertEquals(903..903, last.drawnRows(band), "The last band is not drawn on the view's last row.")
        } finally {
            session.close()
        }
    }

    @Test
    fun changingTheLayoutOfAChapterOpenedAtItsEndShowsAndSavesTheSamePage() = runBlocking {
        val saves = Saves()
        val session = session(List(3) { page(it) }, saves = saves, mode = ReadingMode.TwoPages, direction = ReadingDirection.LeftToRight, atEnd = true)
        try {
            session.setViewport(1200, 900)
            assertEquals(listOf(2, 3), session.rendered(900).numbers)
            session.setLayout(ReadingMode.SinglePage, ReadingDirection.LeftToRight)
            val shown = session.showing { it.mode == ReadingMode.SinglePage }.numbers.single()
            saves.awaitUpdates(1)

            assertEquals(2, shown, "The single page is not the first page of the spread that was shown.")
            assertEquals("p1", saves.updates.single().position.anchor.pageId.value)
            assertEquals(listOf(2), session.rendered(900).numbers)
        } finally {
            session.close()
        }
    }

    @Test
    fun skippedPageCheckedAtTheEndTakesItsTurnedShapeAndTheNewLastSpreadMustBeDrawnBeforeTheChapterCompletes() = runBlocking {
        // Page 2 is stored wide and turned upright when shown, which the library did not record yet, so it first stands alone.
        val chapter = (0 until 7).map { if (it == 1) page(it, 1200, 800) else page(it) }
        val chapterPages = FakePages(orientations = mapOf("1.png" to PageOrientation.Rotate90))
        val gate = Gate("gate")
        val imaging = FakeImaging(pageGates = mapOf("5.png" to gate))
        val saves = Saves()
        val session = session(chapter, chapterPages = chapterPages, imaging = imaging, saves = saves, mode = ReadingMode.TwoPages, direction = ReadingDirection.RightToLeft, atEnd = true)
        try {
            session.setViewport(1200, 900)
            assertEquals(listOf(7), session.rendered(900).numbers)
            assertEquals(PageTurn.Arrived, session.turn(forward = true))

            val numbers = { (session.view.value as? ReaderView.Showing)?.numbers }
            assertTrue(session.drawFramesUntil(10_000) { numbers() == listOf(6, 7) }, "Checking page 2 did not pair pages 6 and 7: ${numbers()}")
            assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed before page 6 was drawn.")
            gate.open()
            assertTrue(session.drawFramesUntil(10_000) { saves.completions > 0 }, "Drawing the last spread did not complete the chapter.")
            assertEquals(PageAnchor(PageId("p5"), 0.0), saves.updates.first { it.completed }.position.anchor)
        } finally {
            gate.release()
            session.close()
        }
    }

    @Test
    fun neighbouringSpreadsWhoseReadsAreHeldDoNotKeepTheSpreadOnShowFromItsTurnToRead() = runBlocking {
        val work = ParkingDispatcher()
        val workScope = CoroutineScope(SupervisorJob() + work)
        val held = mapOf("1.png" to CompletableDeferred<Unit>(), "2.png" to CompletableDeferred<Unit>())
        val chapterPages = FakePages(held = held, turns = Mutex())
        val session = session(
            (0 until 7).map { page(it) }, start = PageAnchor(PageId("p3"), 0.0), chapterPages = chapterPages, resources = resources(ReaderLimits.Android),
            mode = ReadingMode.TwoPages, direction = ReadingDirection.RightToLeft, scope = workScope,
        )
        try {
            session.setViewport(1200, 900)
            assertEquals(listOf(4, 5), session.rendered(900).numbers)
            assertEquals(listOf("3.png", "4.png"), chapterPages.reads.toList().take(2), "Pages of another spread were read first.")
        } finally {
            held.values.forEach { it.complete(Unit) }
            session.close()
            workScope.cancel()
            work.close()
        }
    }

    @Test
    fun neighbouringSpreadsWhoseDecodingIsHeldLeaveTheDecodersToTheSpreadOnShow() = runBlocking {
        val work = ParkingDispatcher()
        val workScope = CoroutineScope(SupervisorJob() + work)
        val gates = mapOf("1.png" to Gate("1.png"), "2.png" to Gate("2.png"), "5.png" to Gate("5.png"), "6.png" to Gate("6.png"))
        val imaging = FakeImaging(pageGates = gates)
        val resources = resources(ReaderLimits.Android)
        val session = session(
            (0 until 7).map { page(it) }, start = PageAnchor(PageId("p3"), 0.0), imaging = imaging, resources = resources,
            mode = ReadingMode.TwoPages, direction = ReadingDirection.RightToLeft, scope = workScope,
        )
        try {
            session.setViewport(1200, 900)
            assertEquals(listOf(4, 5), session.rendered(900).numbers)
            // Each page on show may need more than one band, decoded in any order, but every row of both comes before any other page.
            val onShow = setOf("3.png", "4.png")
            val first = imaging.decodes.toList().takeWhile { it.page in onShow }
            for (name in onShow) {
                assertEquals((0 until 1200).toSet(), first.filter { it.page == name }.flatMapTo(HashSet()) { it.top until it.bottom }, "$name was not decoded before pages of another spread: ${imaging.decodes.map { "${it.page} ${it.top}-${it.bottom}" }}")
            }
        } finally {
            gates.values.forEach { it.release() }
            session.close()
            workScope.cancel()
            work.close()
        }
        gates.values.forEach { it.open() }
        assertReleased(resources)
    }

    @Test
    fun turningAwayFromASpreadWhoseReadIsUnfinishedReadsTheNewSpreadFirstAndTheEarlierOneAgainAfterIt() = runBlocking {
        val work = ParkingDispatcher()
        val workScope = CoroutineScope(SupervisorJob() + work)
        val held = CompletableDeferred<Unit>()
        val chapterPages = FakePages(held = mapOf("1.png" to held), turns = Mutex())
        val resources = resources(ReaderLimits.Android)
        val session = session(
            (0 until 7).map { page(it) }, start = PageAnchor(PageId("p1"), 0.0), chapterPages = chapterPages, resources = resources,
            mode = ReadingMode.TwoPages, direction = ReadingDirection.RightToLeft, scope = workScope,
        )
        try {
            session.setViewport(1200, 900)
            withTimeout(3_000) { while ("1.png" !in chapterPages.reads) delay(5) }
            assertEquals(PageTurn.Moved, session.turn(forward = true))

            val shown = withTimeoutOrNull(3_000) { session.rendered(900).numbers }
            assertEquals(listOf(4, 5), shown, "The spread turned to was not shown while page 2's read was held: ${chapterPages.reads}")
            assertEquals(listOf("1.png", "3.png", "4.png"), chapterPages.reads.toList().take(3), "The spread turned away from was read first.")
            held.complete(Unit)
            withTimeout(5_000) { while (chapterPages.reads.count { it == "1.png" } < 2 || "2.png" !in chapterPages.reads) delay(5) }
            session.rendered(900)
            assertEquals(
                mapOf("1.png" to 2, "2.png" to 1, "3.png" to 1, "4.png" to 1),
                listOf("1.png", "2.png", "3.png", "4.png").associateWith { name -> chapterPages.reads.count { it == name } },
                "Only the unfinished read starts again: ${chapterPages.reads}",
            )
        } finally {
            held.complete(Unit)
            session.close()
            workScope.cancel()
            work.close()
        }
        assertEquals(0, chapterPages.reading.get())
        assertReleased(resources)
    }

    @Test
    fun neighbouringReadStillUnderwayWhenQuickTurnsPassItGivesWayToTheSpreadOnShowAndTheChapterCompletesOnce() = runBlocking {
        val work = ParkingDispatcher()
        val workScope = CoroutineScope(SupervisorJob() + work)
        val held = CompletableDeferred<Unit>()
        val chapterPages = FakePages(held = mapOf("3.png" to held), turns = Mutex())
        val resources = resources(ReaderLimits.Android)
        val saves = Saves()
        val session = session(
            (0 until 7).map { page(it) }, start = PageAnchor(PageId("p1"), 0.0), chapterPages = chapterPages, resources = resources, saves = saves,
            mode = ReadingMode.TwoPages, direction = ReadingDirection.RightToLeft, scope = workScope,
        )
        try {
            session.setViewport(1200, 900)
            assertEquals(listOf(2, 3), session.rendered(900).numbers)
            // Reading ahead starts once the spread on show is drawn, and page 4's read stays underway.
            withTimeout(3_000) { while ("3.png" !in chapterPages.reads) delay(5) }
            assertEquals(PageTurn.Moved, session.turn(forward = true))
            assertEquals(PageTurn.Moved, session.turn(forward = true))

            val shown = withTimeoutOrNull(3_000) { session.rendered(900).numbers }
            assertEquals(listOf(6, 7), shown, "The last spread was not shown while page 4's read was held: ${chapterPages.reads}")
            held.complete(Unit)
            assertTrue(session.drawFramesUntil(10_000) { saves.completions > 0 }, "Reaching the last spread did not complete the chapter.")
            withTimeout(5_000) { while (chapterPages.reads.count { it == "3.png" } < 2) delay(5) }
            assertEquals(1, chapterPages.reads.count { it == "5.png" }, "${chapterPages.reads}")
            assertEquals(1, chapterPages.reads.count { it == "6.png" }, "${chapterPages.reads}")
        } finally {
            held.complete(Unit)
            session.close()
            workScope.cancel()
            work.close()
        }
        assertEquals(1, saves.completions)
        assertEquals(0, chapterPages.reading.get())
        assertReleased(resources)
    }

    @Test
    fun closingAfterQuickTurnsWhileAReadIsHeldReleasesEverythingWithoutWaitingForIt() = runBlocking {
        val work = ParkingDispatcher()
        val workScope = CoroutineScope(SupervisorJob() + work)
        val held = CompletableDeferred<Unit>()
        val chapterPages = FakePages(held = mapOf("1.png" to held), turns = Mutex())
        val resources = resources(ReaderLimits.Android)
        val saves = Saves()
        val session = session(
            (0 until 7).map { page(it) }, start = PageAnchor(PageId("p1"), 0.0), chapterPages = chapterPages, resources = resources, saves = saves,
            mode = ReadingMode.TwoPages, direction = ReadingDirection.LeftToRight, scope = workScope,
        )
        try {
            session.setViewport(1200, 900)
            withTimeout(3_000) { while ("1.png" !in chapterPages.reads) delay(5) }
            for (forward in listOf(true, false, true)) assertEquals(PageTurn.Moved, session.turn(forward))
            assertEquals(listOf(4, 5), withTimeoutOrNull(3_000) { session.rendered(900).numbers }, "${chapterPages.reads}")
            withTimeout(3_000) { session.close() }
        } finally {
            held.complete(Unit)
            session.close()
            workScope.cancel()
            work.close()
        }
        assertTrue(chapterPages.reads.count { it == "3.png" } <= 2 && chapterPages.reads.count { it == "4.png" } <= 2, "${chapterPages.reads}")
        assertEquals(0, chapterPages.reading.get())
        assertEquals(0, saves.completions)
        assertReleased(resources)
    }

    @Test
    fun columnKeepsReadingAPageThatScrollsOutOfViewWhileItIsRead() = runBlocking {
        val held = CompletableDeferred<Unit>()
        val chapterPages = FakePages(held = mapOf("0.png" to held))
        val resources = resources()
        val session = session(pages, chapterPages = chapterPages, resources = resources)
        try {
            session.setViewport(400, 600)
            withTimeout(3_000) { while ("0.png" !in chapterPages.reads) delay(5) }
            assertEquals(700f, session.scrollBy(700f))
            assertEquals(listOf(2, 3), session.rendered(600).numbers)
            held.complete(Unit)
            assertEquals(-700f, session.scrollBy(-700f))
            assertEquals(listOf(1), session.rendered(600).numbers)
            assertEquals(1, chapterPages.reads.count { it == "0.png" }, "The page above the view was read again: ${chapterPages.reads}")
        } finally {
            held.complete(Unit)
            session.close()
        }
        assertReleased(resources)
    }

    @Test
    fun pageEndingLessThanHalfARowIntoTheViewAtTheEndDoesNotKeepTheChapterFromCompleting() = runBlocking {
        // At 1024 × 768 the second page is a quarter of its height, so the first ends 0.25, 0.5, 0.75 or 0 pixels into the view.
        val readings = mutableListOf<String>()
        for (height in listOf(3071, 3070, 3069, 3072)) {
            val saves = Saves()
            val session = session(listOf(page(0, 1024, 1536), page(1, 4096, height)), resources = resources(ReaderLimits.Android), saves = saves)
            try {
                session.setViewport(1024, 768)
                session.rendered(768)
                session.scrollBy(2_000f)
                session.settle()
                val completed = session.drawFramesUntil { saves.completions > 0 }
                val (first, last) = (session.view.value as ReaderView.Showing).pages.let { it.first() to it.last() }
                readings += "$height: completed $completed, first page ends at ${first.top + first.height}, last page from ${last.top}"
                if (!completed) continue
                assertEquals(768f, last.top + last.height)
                if (first !== last) assertEquals(snapEdge(first.top + first.height), snapEdge(last.top), "The pages do not meet at one edge at $height.")
            } finally {
                session.close()
            }
        }
        assertTrue(readings.all { "completed true" in it }, readings.joinToString("\n"))
    }

    @Test
    fun pageEndingLessThanHalfARowIntoTheViewStillNeedsItsBandsWithoutFailing() = runBlocking {
        val lastBand = Gate("lastBand")
        val imaging = FakeImaging(during = { if (it.page == "0.png" && it.bottom == 1536) lastBand.pass(10.seconds) })
            .apply { failing = { it.page == "0.png" && it.bottom == 1536 } }
        val saves = Saves()
        val session = session(listOf(page(0, 1024, 1536), page(1, 4096, 3071)), imaging = imaging, resources = resources(ReaderLimits.Android), saves = saves)
        try {
            session.setViewport(1024, 768)
            session.coveredOrFailed(768)
            session.scrollBy(2_000f)
            session.settle()
            // The first page draws no row at the end, so its last band decodes only as one near the view, and a frame
            // drawn before that decode fails may complete the chapter. The failure is what this test is about.
            lastBand.open()
            session.showing { it.pages.first().number == 1 && it.pages.first().failure != null }
            assertTrue(imaging.decodes.any { imaging.failing(it) }, "The first page's last band never failed to decode.")
            assertTrue(!session.drawFramesUntil(1_000) { saves.completions > 0 }, "The chapter completed although its first page failed.")
        } finally {
            lastBand.release()
            session.close()
        }
    }

    @Test
    fun pageThinnerThanARowTakesARowMeetingItsNeighboursAndTheViewsLastRowAtTheEnd() = runBlocking {
        // A 30,000 × 10 page shown 900 pixels wide would be 0.3 pixels high.
        val saves = Saves()
        val chapter = listOf(page(0, 1024, 1536), page(1, 30_000, 10), page(2, 1024, 1536), page(3, 30_000, 10))
        val session = session(chapter, resources = resources(ReaderLimits.Android), saves = saves)
        try {
            session.setViewport(900, 900)
            session.rendered(900)
            var at = 0f
            for (fraction in listOf(0f, 0.25f, 0.5f, 0.75f)) {
                assertEquals(1_000f + fraction - at, session.scrollBy(1_000f + fraction - at))
                at = 1_000f + fraction
                val (above, thin, below) = session.showing { it.numbers == listOf(1, 2, 3) && it.pages[0].top == snapEdge(-at).toFloat() }.pages
                assertEquals(snapEdge(above.top + above.height), snapEdge(thin.top), "The thin page does not meet the page above at $fraction.")
                assertEquals(snapEdge(thin.top) + 1, snapEdge(thin.top + thin.height), "The thin page does not take one row at $fraction.")
                assertEquals(snapEdge(thin.top + thin.height), snapEdge(below.top), "The thin page does not meet the page below at $fraction.")
            }
            session.scrollBy(1_350.5f - at)
            session.settle()
            saves.awaitUpdates(1)
            assertEquals(PageAnchor(PageId("p1"), 0.5), saves.updates.last().position.anchor, "A place inside the thin page is not kept.")

            session.scrollBy(10_000f)
            session.settle()
            assertTrue(session.drawFramesUntil { saves.completions > 0 }, "Reaching the thin last page did not complete the chapter.")
            val last = (session.view.value as ReaderView.Showing).pages.last()
            assertEquals(900f, last.top + last.height)
            assertEquals(899..899, last.drawnRows(last.tiles.single { it.bottom == last.height }), "The thin last page is not drawn on the view's last row.")
        } finally {
            session.close()
        }
    }

    /** Two chapters whose first page ends half way through a view row 800 wide, and just above one 900 wide, with a page one row high below it. */
    private val roundedEdges = listOf(
        800 to listOf(page(0, 1080, 1920), page(1, 30_000, 10), page(2, 1600, 601)),
        900 to listOf(page(0, 1200, 30_000), page(1, 30_000, 10), page(2, 1201, 800)),
    )

    @Test
    fun pagesMeetingBetweenRowsAtTheEndOfAColumnDrawEveryViewRowOnce() = runBlocking {
        val drawn = roundedEdges.map { (width, chapter) ->
            val session = session(chapter, atEnd = true)
            try {
                session.setViewport(width, 900)
                width to session.rendered(900).pages.map { page -> page.tiles.flatMap { page.drawnRows(it) } }
            } finally {
                session.close()
            }
        }
        // Rows of the view drawn by no page, or by more than one.
        val wrong = drawn.associate { (width, rows) ->
            val counts = rows.flatten().filter { it in 0 until 900 }.groupingBy { it }.eachCount()
            width to (0 until 900).filter { counts[it] != 1 }
        }
        assertEquals(mapOf(800 to emptyList(), 900 to emptyList()), wrong, "Pages draw rows ${drawn.map { (width, rows) -> width to rows.map { it.min()..it.max() } }}")
        assertEquals(listOf(800 to listOf(599), 900 to listOf(299)), drawn.map { (width, rows) -> width to rows[1] }, "The page one row high is not drawn on the row its top rounds to.")
    }

    @Test
    fun narrowPagesDecodeInShortBandsThatStayValidAcrossResizes() = runBlocking {
        for (width in listOf(1, 2, 3)) {
            val imaging = FakeImaging()
            val resources = resources(ReaderLimits.Android)
            val session = session(listOf(page(0, width, 30_000)), imaging = imaging, resources = resources, atEnd = true)
            try {
                for (viewWidth in listOf(800, 1200, 800)) {
                    session.setViewport(viewWidth, 899)
                    val last = session.rendered(899).pages.single()
                    assertEquals(width, last.tiles.last().image.width)
                    assertEquals(898, last.drawnRows(last.tiles.last()).last)
                }
                val band = imaging.decodes.single()
                assertEquals(30_000, band.bottom)
                assertTrue(band.bottom - band.top <= 512 * width, "Decoded rows ${band.top} to ${band.bottom} at width $width")
                assertEquals(band.pixels * 4, resources.tileBytes.inUse)
            } finally {
                session.close()
            }
            assertReleased(resources)
        }
    }

    @Test
    fun anExtremePageHeightKeepsTheSharedRowAtTheEndOfTheColumn() = runBlocking {
        for (height in listOf(299, 301)) {
            val session = session(listOf(page(0, 2, 30_000), page(1, 1200, height)), atEnd = true)
            try {
                session.setViewport(1200, 900)
                val (above, below) = session.rendered(900).pages
                val boundary = 900 - height
                assertEquals(boundary - 1, above.drawnRows(above.tiles.last()).last)
                assertEquals(boundary, below.drawnRows(below.tiles.first()).first)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun anExtremePageHeightCompletesWhenItsLastRowIsShown() = runBlocking {
        val saves = Saves()
        val session = session(listOf(page(0, 2, 30_000)), atEnd = true, saves = saves)
        try {
            session.setViewport(1200, 899)
            session.rendered(899)
            session.scrollBy(1f)
            session.settle()
            assertTrue(session.drawFramesUntil { saves.completions > 0 })
        } finally {
            session.close()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun translucentPagesMeetingBetweenRowsAtTheEndOfAColumnBlendEveryViewRowOnce() {
        val shown = runBlocking {
            val extreme = 1200 to listOf(page(0, 2, 30_000), page(1, 1200, 299))
            (roundedEdges + extreme).map { (width, chapter) ->
                val session = session(chapter, atEnd = true)
                try {
                    session.setViewport(width, 900)
                    width to session.rendered(900).pages
                } finally {
                    session.close()
                }
            }
        }
        // Drawing needs Compose's graphics, which a UI test sets up.
        runComposeUiTest {
            fun translucent(width: Int, height: Int) = Bitmap().apply {
                allocPixels(ImageInfo.makeN32(width, height, ColorAlphaType.UNPREMUL))
                erase(0x80ffccbc.toInt())
            }.asComposeImageBitmap()
            val flat = translucent(8, 8)
            val wrong = shown.associate { (width, pages) ->
                // Every band drawn in one translucent colour over white: a row drawn twice is darker, and one left out stays white.
                val repainted = pages.map { page ->
                    page.copy(tiles = page.tiles.map { tile ->
                        val image = if (width == 1200 && page.number == 1) translucent(tile.image.width, tile.image.height) else flat
                        PageTile(image, tile.top, tile.bottom)
                    })
                }
                val target = Bitmap().apply { allocN32Pixels(width, 900) }
                val canvas = Canvas(target)
                CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas.asComposeCanvas(), Size(width.toFloat(), 900f)) {
                    drawRect(Color.White)
                    drawPages(repainted)
                }
                canvas.close()
                val pixels = IntArray(width * 900).also { target.asComposeImageBitmap().readPixels(it) }
                val once = pixels[450 * width + width / 2]
                assertTrue(once != 0xffffffff.toInt(), "No page was drawn at width $width.")
                width to (0 until 900).filter { y -> pixels[y * width + width / 2] != once }
            }
            assertEquals(mapOf(800 to emptyList(), 900 to emptyList(), 1200 to emptyList()), wrong, "Rows not blended once, of pages at ${shown.map { (width, pages) -> width to pages.map { it.top to it.height } }}")
        }
    }

    @Test
    fun pagesOfAColumnShareEachEdgeAndAPageOneRowHighKeepsItsRowAtEveryFractionOfAPixel() = runBlocking {
        for ((width, chapter) in roundedEdges) {
            val session = session(chapter, atEnd = true)
            try {
                session.setViewport(width, 900)
                session.showing()
                // From the end back by a sixteenth of a pixel at a time, through edges that fall exactly half way through a row.
                for (step in 0..48) {
                    if (step > 0) assertEquals(-0.0625f, session.scrollBy(-0.0625f))
                    val pages = (session.view.value as ReaderView.Showing).pages
                    val rows = pages.map { snapEdge(it.top) until snapEdge(it.top + it.height) }
                    val case = "$width wide, ${step / 16.0} pixels from the end: ${pages.map { it.top to it.height }}"
                    assertTrue(rows.none { it.isEmpty() }, "A page takes no row $case")
                    rows.zipWithNext { above, below -> assertEquals(above.last + 1, below.first, "Pages do not meet $case") }
                    // Within half a pixel of the end, the view shows the end.
                    if (step <= 8) assertEquals(900, rows.last().last + 1, "The last page does not end at the view's last row $case")
                }
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun checkHoldingTheChaptersReadsYieldsThemToThePageANewLayoutShowsAndChecksAgainOnceItIsDrawn() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val chapterPages = FakePages(held = mapOf("0.png" to gate), turns = Mutex())
        val resources = resources()
        val saves = Saves()
        val session = session(List(7) { page(it) }, chapterPages = chapterPages, resources = resources, saves = saves, atEnd = true)
        try {
            session.setViewport(1200, 900)
            assertEquals(listOf(7), session.rendered(900).numbers)
            session.scrollBy(50f)
            assertTrue(session.drawFramesUntil { "0.png" in chapterPages.reads }, "Arriving at the end did not check the first page.")

            session.setLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
            val shown = withTimeoutOrNull(3_000) { session.rendered(900).numbers }
            assertEquals(listOf(6, 7), shown, "Page 6 was not drawn while the check held the chapter's reads: ${chapterPages.reads}")
            assertEquals(0, saves.completions)

            gate.complete(Unit)
            assertTrue(session.drawFramesUntil { saves.completions > 0 }, "Drawing the new layout did not check the chapter again: ${chapterPages.reads}")
            assertTrue(!session.drawFramesUntil(300) { saves.completions > 1 })
            assertEquals(1, saves.completions)
            assertEquals(2, chapterPages.reads.count { it == "0.png" }, "The first page was not read once by each check: ${chapterPages.reads}")
        } finally {
            gate.complete(Unit)
            session.close()
        }
        assertReleased(resources)
        assertEquals(0, chapterPages.reading.get())
    }

    @Test
    fun checkStoppedForThePageANewLayoutShowsKeepsThePagesItAlreadyCheckedAndChecksOnlyTheRest() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val chapterPages = FakePages(held = mapOf("2.png" to gate), turns = Mutex())
        val resources = resources()
        val saves = Saves()
        val session = session(List(7) { page(it) }, chapterPages = chapterPages, resources = resources, saves = saves, atEnd = true)
        try {
            session.setViewport(1200, 900)
            session.rendered(900)
            session.scrollBy(50f)
            assertTrue(session.drawFramesUntil { "2.png" in chapterPages.reads })
            session.setLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
            assertEquals(listOf(6, 7), withTimeoutOrNull(3_000) { session.rendered(900).numbers }, "${chapterPages.reads}")
            gate.complete(Unit)
            assertTrue(session.drawFramesUntil { saves.completions > 0 }, "${chapterPages.reads}")
            assertEquals(
                mapOf("0.png" to 1, "1.png" to 1, "2.png" to 2),
                listOf("0.png", "1.png", "2.png").associateWith { name -> chapterPages.reads.count { it == name } },
                "Pages checked before the check stopped were checked again: ${chapterPages.reads}",
            )
        } finally {
            gate.complete(Unit)
            session.close()
        }
        assertReleased(resources)
    }

    @Test
    fun closingWhileACheckStartedAgainAfterANewLayoutHoldsTheChaptersReadsReleasesEverything() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val chapterPages = FakePages(held = mapOf("0.png" to gate), turns = Mutex())
        val resources = resources()
        val saves = Saves()
        val session = session(List(7) { page(it) }, chapterPages = chapterPages, resources = resources, saves = saves, atEnd = true)
        try {
            session.setViewport(1200, 900)
            session.rendered(900)
            session.scrollBy(50f)
            assertTrue(session.drawFramesUntil { "0.png" in chapterPages.reads })
            session.setLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
            assertEquals(listOf(6, 7), withTimeoutOrNull(3_000) { session.rendered(900).numbers }, "${chapterPages.reads}")
            assertTrue(session.drawFramesUntil { chapterPages.reads.count { it == "0.png" } == 2 }, "The check did not start again: ${chapterPages.reads}")
            // Turning the spread the other way shows the same pages, so the check keeps its read.
            session.setLayout(ReadingMode.TwoPages, ReadingDirection.LeftToRight)
            assertEquals(listOf(6, 7), session.rendered(900).numbers)
            assertTrue(!session.drawFramesUntil(300) { chapterPages.reads.count { it == "0.png" } > 2 })
        } finally {
            withTimeout(3_000) { session.close() }
            gate.complete(Unit)
        }
        assertReleased(resources)
        assertEquals(0, chapterPages.reading.get())
        assertTrue(chapterPages.closed)
        assertEquals(0, saves.completions)
    }

    @Test
    fun checkDecodingWhenANewLayoutShowsAnotherPageLetsThatPageDrawAndCompletesOnceItIsDrawn() = runBlocking {
        val gate = Gate("gate")
        val imaging = FakeImaging(pageGates = mapOf("0.png" to gate))
        val resources = resources()
        val saves = Saves()
        val session = session(List(7) { page(it) }, imaging = imaging, resources = resources, saves = saves, atEnd = true)
        try {
            session.setViewport(1200, 900)
            session.rendered(900)
            session.scrollBy(50f)
            assertTrue(session.drawFramesUntil { imaging.decodingPage.getValue("0.png").isCompleted })

            session.setLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
            assertEquals(listOf(6, 7), withTimeoutOrNull(3_000) { session.rendered(900).numbers })
            assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 }, "The chapter completed while the first page was still decoding.")
            gate.open()
            assertTrue(session.drawFramesUntil { saves.completions > 0 })
            assertEquals(1, saves.completions)
        } finally {
            gate.release()
            session.close()
        }
        assertReleased(resources)
        assertEquals(0, imaging.disposedTwice.get())
        assertEquals(0, imaging.open.get())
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
                val first = loads.incrementAndGet() == 1
                LoadedChapter(chapterId, if (first) 3 else 4, revision(pages), null, FakePages(missing = if (first) setOf("1.png") else emptySet()))
            })
            session.setViewport(400, 600)
            session.rendered(600)
            session.offeringRetry()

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
        // Closing saves whatever settling sent, so a place that was sent again counts in the attempts.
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
        withTimeout(5_000) { while (!stoppedTakingSaves) delay(5) }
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

    private val online = (0 until 12).map { page(it) }

    @Test
    fun endOfAChapterFromASourceOffersAReadMarkAndAsksForNoSkippedPage() = runBlocking {
        val pagesObject = FakePages()
        val saves = Saves()
        val marks = Marks()
        val session = session(online, chapterPages = pagesObject, saves = saves, marks = marks, origin = ChapterOrigin.Source)
        session.setViewport(400, 600)
        session.rendered(600)
        session.markRead()
        session.scrollBy(100_000f)
        session.settle()
        session.showing { it.offersReadMark }

        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed without its skipped pages.")
        // Pages beside the view are drawn by now, so only drawing the same view again could change it.
        val still = session.showing().frame
        assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 })
        assertEquals(still, session.showing().frame, "Drawing the end kept changing what is shown.")
        assertEquals(emptyList(), pagesObject.reads.filter { it in online.subList(3, 9).map(PageReference::entryName) })
        assertEquals(0, marks.attempts.get())

        session.markRead()
        session.showing { !it.offersReadMark }
        session.markRead()
        withTimeout(5_000) { while (!session.savedAsRead) delay(5) }
        session.scrollBy(-300f)
        session.settle()
        session.close()

        assertEquals(listOf(Triple(chapterId, revisionId, 3L)), marks.marked.toList())
        assertTrue(saves.updates.last().completed, "A later place was saved without the mark.")
        assertEquals(listOf(false), saves.updates.dropLast(1).map { it.completed })
    }

    @Test
    fun readMarkIsOfferedOnlyOnceThePersonReachesTheEndAndWhileTheyStay() = runBlocking {
        for (mode in ReadingMode.entries) {
            val session = session(online, origin = ChapterOrigin.Source, mode = mode, atEnd = true)
            session.setViewport(800, 1000)
            session.drawn()
            assertTrue(!session.drawFramesUntil(300) { (session.view.value as ReaderView.Showing).offersReadMark }, "Opening at the end offered it in $mode.")
            session.setViewport(780, 1000)
            session.drawn()
            assertTrue(!session.drawFramesUntil(300) { (session.view.value as ReaderView.Showing).offersReadMark }, "Resizing offered it in $mode.")

            if (mode == ReadingMode.Continuous) session.scrollBy(40f) else assertEquals(PageTurn.Arrived, session.turn(forward = true))
            session.showing { it.offersReadMark }
            if (mode == ReadingMode.Continuous) session.scrollBy(-300f) else session.turn(forward = false)
            session.showing { !it.offersReadMark }
            session.close()
        }
    }

    @Test
    fun chapterRestoredAtItsEndOffersAReadMarkOnTheFirstStepForwardAndTheNextStepStillLeavesIt() = runBlocking {
        for (mode in listOf(ReadingMode.SinglePage, ReadingMode.TwoPages)) {
            val pagesObject = FakePages()
            val saves = Saves()
            val session = session(online, start = PageAnchor(PageId("p11"), 0.0), chapterPages = pagesObject, saves = saves, origin = ChapterOrigin.Source, mode = mode)
            session.setViewport(800, 1000)
            session.drawn()
            assertTrue(!session.drawFramesUntil(300) { (session.view.value as ReaderView.Showing).offersReadMark }, "Restoring offered it in $mode.")

            assertEquals(PageTurn.Arrived, session.turn(forward = true))
            session.showing { it.offersReadMark }
            assertTrue(!session.drawFramesUntil(300) { saves.attempts.get() > 0 })
            assertEquals(PageTurn.PastEnd, session.turn(forward = true))
            session.close()
            assertEquals(emptyList(), pagesObject.reads.filter { it in online.subList(0, 8).map(PageReference::entryName) }, "$mode")
        }
    }

    @Test
    fun chapterWithAFileChecksItsSkippedPagesAndNeverOffersAReadMark() = runBlocking {
        val saves = Saves()
        val marks = Marks()
        val session = session(online, chapterPages = FakePages(missing = setOf("5.png")), saves = saves, marks = marks)
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.settle()
        assertTrue(session.drawFramesUntil { (session.view.value as ReaderView.Showing).problem != null }, "The skipped pages were not checked.")
        assertTrue(!session.drawFramesUntil(300) { (session.view.value as ReaderView.Showing).offersReadMark })
        session.markRead()
        session.close()
        assertEquals(0, marks.attempts.get())
        assertEquals(0, saves.completions)
    }

    @Test
    fun pageStillBeingReadBesideTheEndHoldsBackTheReadMarkUntilTheChapterCompletes() = runBlocking {
        val held = CompletableDeferred<Unit>()
        val pagesObject = FakePages(held = mapOf("0.png" to held))
        val saves = Saves()
        val session = session(online.take(2), start = PageAnchor(PageId("p1"), 0.0), chapterPages = pagesObject, saves = saves, origin = ChapterOrigin.Source)
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(40f)
        session.settle()
        assertTrue(!session.drawFramesUntil(300) { (session.view.value as ReaderView.Showing).offersReadMark }, "It was offered while the page was on its way.")
        held.complete(Unit)
        assertTrue(session.drawFramesUntil { saves.completions > 0 })
        assertTrue(!session.showing().offersReadMark)
        session.close()
        assertEquals(listOf("0.png", "1.png"), pagesObject.reads.sorted())
    }

    @Test
    fun pageBesideTheEndThatNoRoomIsLeftToDecodeLeavesTheReadMarkOffered() = runBlocking {
        val room = 8L shl 20
        val pagesObject = FakePages(wholeImageBytesOf = mapOf("0.png" to room))
        val imaging = FakeImaging()
        val session = session(
            online.take(2), start = PageAnchor(PageId("p1"), 0.0), chapterPages = pagesObject, imaging = imaging, origin = ChapterOrigin.Source,
            resources = resources(tileBytes = room, tileBytesTarget = 1L shl 20),
        )
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(40f)
        session.showing { it.offersReadMark }
        session.close()
        assertEquals(1, pagesObject.reads.count { it == "0.png" })
        assertEquals(setOf("1.png"), imaging.decodes.mapTo(HashSet()) { it.page })
    }

    @Test
    fun retriedPageThatSettlesDuringTheCheckOfAnotherIsCheckedTooAndTheChapterCompletes() = runBlocking {
        val long = listOf(page(0), page(1, height = 12_000), page(2))
        val besideTheEnd = CompletableDeferred<Unit>()
        val opened = CopyOnWriteArrayList<FakePages>()
        val imaging = FakeImaging().apply { failing = { it.page == "0.png" || (it.page == "1.png" && it.top == 0) } }
        val saves = Saves()
        val session = session(long, imaging = imaging, saves = saves, load = {
            val chapterPages = FakePages(held = if (opened.isEmpty()) emptyMap() else mapOf("1.png" to besideTheEnd)).also { opened += it }
            LoadedChapter(chapterId, 3, revision(long), null, chapterPages, origin = ChapterOrigin.Source)
        })
        session.setViewport(400, 600)
        session.showing { "2 pages" in it.problem?.message.orEmpty() }
        session.scrollBy(100_000f)
        session.settle()
        session.showing { it.offersReadMark }

        imaging.failing = { false }
        session.retry()
        // The check listed its pages before it read this one, while the page beside the end was still on its way.
        assertTrue(session.drawFramesUntil { opened.size == 2 && "0.png" in opened[1].reads }, "The skipped failed page was not checked.")
        besideTheEnd.complete(Unit)
        assertTrue(session.drawFramesUntil { saves.completions > 0 }, "The rows that failed in the other page were not checked.")
        assertTrue(!session.showing().offersReadMark)
        session.close()
    }

    @Test
    fun retryAtTheEndOfAChapterFromASourceReadsTheFailedPageAgainAndNoSkippedOne() = runBlocking {
        val opened = CopyOnWriteArrayList<FakePages>()
        val saves = Saves()
        val session = session(online, saves = saves, load = {
            val chapterPages = FakePages(missing = if (opened.isEmpty()) setOf("1.png") else emptySet()).also { opened += it }
            LoadedChapter(chapterId, 3, revision(online), null, chapterPages, origin = ChapterOrigin.Source)
        })
        session.setViewport(400, 600)
        session.showing { it.problem != null }
        session.scrollBy(100_000f)
        session.settle()
        session.showing { it.offersReadMark && it.problem != null }

        session.retry()
        assertTrue(session.drawFramesUntil { opened.size == 2 && "1.png" in opened[1].reads }, "The failed page was not read again.")
        session.showing { it.offersReadMark && it.problem == null }
        assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 })
        session.close()
        assertEquals(emptyList(), opened.flatMap { it.reads }.filter { it in online.subList(3, 9).map(PageReference::entryName) })
        assertEquals(1, opened[1].reads.count { it == "1.png" })
    }

    @Test
    fun retriedPageWhoseCheckAMinimizeStopsAsItsReadEndsIsCheckedAgainOnceThePersonReturns() = runBlocking {
        val opened = CopyOnWriteArrayList<FakePages>()
        lateinit var session: ReaderSession
        // The check reads the page last, so a minimize as that read ends stops the check before it counts anything.
        val minimizeOnce = AtomicBoolean(true)
        val minimized = CompletableDeferred<Unit>()
        session = session(online, load = {
            val chapterPages = when (opened.size) {
                0 -> FakePages(missing = setOf("1.png"))
                else -> FakePages(onRead = { name ->
                    if (name == "1.png" && minimizeOnce.getAndSet(false)) {
                        session.setHidden(true)
                        minimized.complete(Unit)
                    }
                })
            }.also { opened += it }
            LoadedChapter(chapterId, 3, revision(online), null, chapterPages, origin = ChapterOrigin.Source)
        })
        try {
            session.setViewport(400, 600)
            session.showing { it.problem != null }
            session.scrollBy(100_000f)
            session.settle()
            session.showing { it.offersReadMark && it.problem != null }

            session.retry()
            assertTrue(session.drawFramesUntil { minimized.isCompleted }, "The check did not minimize the reader.")
            assertEquals(1, (session.view.value as ReaderView.Showing).hides)
            assertTrue(1 !in session.confirmedPages)

            session.setHidden(false)
            session.rendered(600)
            session.scrollBy(1f)
            session.settle()
            assertTrue(session.drawFramesUntil(10_000) { 1 in session.confirmedPages }, "The page whose check the minimize stopped was never checked again.")
        } finally {
            session.close()
        }
    }

    @Test
    fun retryInAChapterFromASourceKeepsThePagesThatWereRead() = runBlocking {
        val opened = CopyOnWriteArrayList<FakePages>()
        val imaging = FakeImaging()
        val resources = resources()
        val session = session(online, imaging = imaging, resources = resources, load = {
            val chapterPages = FakePages(missing = if (opened.isEmpty()) setOf("5.png") else emptySet()).also { opened += it }
            LoadedChapter(chapterId, 3, revision(online), PageAnchor(PageId("p4"), 0.5), chapterPages, origin = ChapterOrigin.Source)
        })
        session.setViewport(400, 600)
        session.showing { it.problem != null }
        withTimeout(5_000) { while (!imaging.decodes.map { it.page }.containsAll(listOf("4.png", "6.png"))) delay(5) }
        val before = imaging.decodes.count { it.page != "5.png" }

        session.retry()
        session.rendered(600)
        session.close()
        assertEquals(listOf("5.png"), opened[1].reads)
        assertEquals(before, imaging.decodes.count { it.page != "5.png" }, "A page that was read was decoded again.")
        assertEquals(listOf(1, 1), opened.map { it.closes.get() })
        assertEquals(imaging.produced.get(), imaging.disposed.get())
        assertReleased(resources)
    }

    @Test
    fun chapterThatCompletesTakesBackThatItCouldNotBeMarkedRead() = runBlocking {
        val opened = CopyOnWriteArrayList<FakePages>()
        val saves = Saves()
        val session = session(online.take(2), saves = saves, marks = Marks(failWith = IOException("The disk is full.")), load = {
            val chapterPages = FakePages(missing = if (opened.isEmpty()) setOf("1.png") else emptySet()).also { opened += it }
            LoadedChapter(chapterId, 3, revision(online.take(2)), null, chapterPages, origin = ChapterOrigin.Source)
        })
        session.setViewport(400, 600)
        session.showing { it.problem != null }
        session.scrollBy(100_000f)
        session.settle()
        session.showing { it.offersReadMark }
        session.markRead()
        session.showing { it.notice != null }

        session.retry()
        assertTrue(session.drawFramesUntil { saves.completions > 0 }, "The chapter was not completed.")
        session.showing { it.notice == null }
        assertTrue(session.savedAsRead)
        session.close()
    }

    @Test
    fun declinedReadMarkStaysDeclinedAfterARetryUntilTheEndIsReachedAgain() = runBlocking {
        val opened = CopyOnWriteArrayList<FakePages>()
        val session = session(online, load = {
            val chapterPages = FakePages(missing = if (opened.isEmpty()) setOf("11.png") else emptySet()).also { opened += it }
            LoadedChapter(chapterId, 3, revision(online), null, chapterPages, origin = ChapterOrigin.Source)
        })
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.showing { it.offersReadMark && ReaderAction.Retry in it.problem?.actions.orEmpty() }
        session.declineReadMark()
        assertTrue(!session.showing().offersReadMark)

        session.retry()
        withTimeout(10_000) { while (opened.size < 2 || "11.png" !in opened[1].reads) delay(5) }
        session.showing { it.problem == null && it.pages.all { page -> page.tiles.isNotEmpty() } }
        assertTrue(!session.drawFramesUntil(300) { (session.view.value as? ReaderView.Showing)?.offersReadMark == true }, "The declined offer came back.")

        session.scrollBy(-2_000f)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.showing { it.offersReadMark }
        session.close()
        assertEquals(2, opened.size)
    }

    @Test
    fun declinedReadMarkIsOfferedAgainOnlyOnceTheEndIsReachedAgain() = runBlocking {
        val session = session(online, origin = ChapterOrigin.Source)
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.showing { it.offersReadMark }
        session.declineReadMark()
        assertTrue(!session.showing().offersReadMark)
        session.markRead()
        assertTrue(!session.savedAsRead)

        // The end stays on show, though the pages are laid out and read again.
        session.setViewport(500, 700)
        assertTrue(!session.rendered(700).offersReadMark)
        session.setLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft)
        assertTrue(!session.showing { it.mode == ReadingMode.SinglePage && it.pages.all { page -> page.tiles.isNotEmpty() } }.offersReadMark)
        session.setLayout(ReadingMode.Continuous, ReadingDirection.TopToBottom)
        assertTrue(!session.drawFramesUntil(300) { (session.view.value as? ReaderView.Showing)?.offersReadMark == true }, "The declined offer came back.")

        session.scrollBy(-2_000f)
        session.rendered(700)
        session.scrollBy(100_000f)
        session.showing { it.offersReadMark }
        session.close()
    }

    @Test
    fun readMarkThatCannotBeSavedSaysSoAndCanBeAskedForAgain() = runBlocking {
        val marks = Marks(failWith = IOException("The disk is full."))
        val session = session(online, marks = marks, origin = ChapterOrigin.Source)
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.showing { it.offersReadMark }
        session.markRead()
        session.showing { it.notice != null && it.offersReadMark }
        assertTrue(!session.savedAsRead)

        marks.failWith = null
        session.markRead()
        session.showing { it.notice == null && !it.offersReadMark }
        session.close()
        assertEquals(1, marks.marked.size)
    }

    @Test
    fun readMarkOfAChapterThatChangedOrWasResetStopsSavingInstead() = runBlocking {
        for (failure in listOf(LibraryStaleStateException("revised"), ReadingStateResetException("reset"))) {
            val marks = Marks(failWith = failure)
            val saves = Saves()
            val session = session(online, saves = saves, marks = marks, origin = ChapterOrigin.Source)
            session.setViewport(400, 600)
            session.rendered(600)
            session.scrollBy(100_000f)
            session.showing { it.offersReadMark }
            session.markRead()
            session.showing { it.notice != null && !it.offersReadMark }
            session.markRead()
            session.scrollBy(-1_000f)
            session.settle()
            session.close()
            assertEquals(0, saves.attempts.get(), "$failure")
            assertEquals(1, marks.attempts.get(), "$failure")
            assertTrue(!session.savedAsRead, "$failure")
        }
    }

    @Test
    fun closingWaitsForAReadMarkTheMomentAfterItWasAskedFor() = runBlocking {
        val hold = CompletableDeferred<Unit>()
        val marks = Marks(hold = hold)
        val session = session(online, marks = marks, origin = ChapterOrigin.Source)
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.showing { it.offersReadMark }
        session.markRead()
        val closing = scope.launch { session.close() }
        withTimeout(5_000) { while (marks.attempts.get() == 0) delay(5) }
        assertNull(withTimeoutOrNull(200) { closing.join() }, "Closing left the mark behind.")
        hold.complete(Unit)
        withTimeout(5_000) { closing.join() }
        assertEquals(1, marks.marked.size)
        assertTrue(session.savedAsRead)
    }

    /** The pages of a download in its files, which become [later] once looked up again, if given. */
    private class FakeKept(@Volatile var kept: Set<Int>, private val total: Int, @Volatile var later: Set<Int>? = null) : KeptPages {
        val lookups = AtomicInteger()

        /** Completed once a look-up began. */
        val lookingUp = CompletableDeferred<Unit>()

        /** When set, a look-up returns only once it completes. */
        @Volatile var answer: CompletableDeferred<Unit>? = null

        override fun isKept(page: PageId) = page.value.removePrefix("p").toInt() in kept

        override val complete get() = kept.size == total

        override suspend fun lookAgain() {
            lookups.incrementAndGet()
            lookingUp.complete(Unit)
            answer?.await()
            later?.let { kept = it }
        }
    }

    private fun ReaderSession.offersReadMarkNow(): Boolean = (view.value as? ReaderView.Showing)?.offersReadMark == true

    private fun downloaded(kept: Set<Int> = online.indices.toSet(), later: Set<Int>? = null, total: Int = online.size) =
        ChapterOrigin.Download(FakeKept(kept, total, later))

    private val skippedOnline get() = online.subList(3, 9).map(PageReference::entryName)

    @Test
    fun completeDownloadChecksItsSkippedPagesFromItsFilesAndCompletesLikeAFile() = runBlocking {
        val pagesObject = FakePages()
        val imaging = FakeImaging()
        val saves = Saves()
        val session = session(online, chapterPages = pagesObject, imaging = imaging, saves = saves, origin = downloaded())
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.settle()

        assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "Checking the skipped pages did not complete the chapter.")
        assertTrue(!session.showing().offersReadMark)
        session.close()
        // Being kept is no evidence: every skipped page was read and decoded in this visit.
        assertTrue(pagesObject.reads.containsAll(skippedOnline))
        assertTrue(imaging.decodes.map { it.page }.containsAll(skippedOnline), "A skipped page was not decoded.")
    }

    @Test
    fun partialDownloadChecksOnlyItsKeptSkippedPagesAndOffersAReadMarkForTheRest() = runBlocking {
        val pagesObject = FakePages()
        val saves = Saves()
        val marks = Marks()
        val kept = (0..5).toSet()
        val session = session(online, chapterPages = pagesObject, saves = saves, marks = marks, origin = downloaded(kept))
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.settle()
        // The read mark waits for the checks of the kept pages, which the first frame that draws the end starts.
        assertTrue(!session.showing().offersReadMark, "The read mark was offered before the kept pages were checked.")
        assertTrue(
            session.drawFramesUntil(20_000) { (session.view.value as? ReaderView.Showing)?.offersReadMark == true },
            "The read mark was not offered once the kept pages were checked.",
        )

        assertTrue(!session.drawFramesUntil(300) { saves.completions > 0 }, "The chapter completed without its skipped pages.")
        session.close()
        assertTrue(pagesObject.reads.containsAll(online.subList(3, 6).map(PageReference::entryName)), "A kept skipped page was not checked.")
        // Pages that were not downloaded are not asked of the source only to complete the chapter.
        assertEquals(emptyList(), pagesObject.reads.filter { it in online.subList(6, 9).map(PageReference::entryName) })
    }

    @Test
    fun downloadThatCompletesWhileOpenIsCheckedFromItsFilesAtTheEnd() = runBlocking {
        val pagesObject = FakePages()
        val saves = Saves()
        val origin = downloaded(kept = (0..2).toSet(), later = online.indices.toSet())
        val session = session(online, chapterPages = pagesObject, saves = saves, origin = origin)
        session.setViewport(400, 600)
        session.rendered(600)
        session.scrollBy(100_000f)
        session.settle()

        assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "The copy that completed was not checked from its files.")
        assertTrue(!session.showing().offersReadMark)
        session.close()
        assertTrue((origin.kept as FakeKept).lookups.get() > 0)
        assertTrue(pagesObject.reads.containsAll(skippedOnline))
    }

    @Test
    fun downloadThatCompletedWhileOpenOffersNoReadMarkWhenAPageFailed() = runBlocking {
        val saves = Saves()
        // The last page was kept already, so the end draws from its file, and the rest are kept while the chapter is open.
        val origin = downloaded(kept = setOf(0, 1, 2, online.lastIndex), later = online.indices.toSet())
        val kept = origin.kept as FakeKept
        val answer = CompletableDeferred<Unit>().also { kept.answer = it }
        val session = session(online, chapterPages = FakePages(missing = setOf("1.png")), saves = saves, origin = origin)
        try {
            session.setViewport(400, 600)
            session.showing { it.problem != null }
            session.rendered(600)
            session.scrollBy(100_000f)
            session.settle()

            assertTrue(session.drawFramesUntil(20_000) { kept.lookingUp.isCompleted }, "The copy was not looked up again at the end.")
            assertTrue(!session.drawFramesUntil(500) { session.offersReadMarkNow() }, "The read mark was offered while the copy was looked up.")
            answer.complete(Unit)
            assertTrue(!session.drawFramesUntil(500) { session.offersReadMarkNow() }, "A download that completed offered the read mark.")
            assertEquals(0, saves.completions)
        } finally {
            answer.complete(Unit)
            session.close()
        }
    }

    @Test
    fun partialDownloadOffersTheReadMarkWhenAPageFailedOnceItsFilesWereLookedUpAgain() = runBlocking {
        val origin = downloaded(kept = setOf(0, 1, 2))
        val kept = origin.kept as FakeKept
        val answer = CompletableDeferred<Unit>().also { kept.answer = it }
        val session = session(online, chapterPages = FakePages(missing = setOf("11.png")), origin = origin)
        try {
            session.setViewport(400, 600)
            session.rendered(600)
            session.scrollBy(100_000f)
            session.settle()

            assertTrue(session.drawFramesUntil(20_000) { kept.lookingUp.isCompleted }, "The copy was not looked up again at the end.")
            assertTrue(!session.drawFramesUntil(500) { session.offersReadMarkNow() }, "The read mark was offered while the copy was looked up.")
            answer.complete(Unit)
            assertTrue(
                session.drawFramesUntil(20_000) { session.offersReadMarkNow() },
                "The read mark was not offered for a partial download whose last page failed.",
            )
        } finally {
            answer.complete(Unit)
            session.close()
        }
    }

    @Test
    fun damagedDownloadedPageOffersToDownloadItAgainAndBlocksCompletion() = runBlocking {
        val saves = Saves()
        val session = session(online, chapterPages = FakePages(damaged = setOf("1.png")), saves = saves, origin = downloaded())
        session.setViewport(400, 600)
        val problem = session.showing { it.problem != null }.problem!!
        assertEquals(setOf(ReaderAction.DownloadAgain, ReaderAction.Retry), problem.actions)
        assertTrue("source" !in problem.message, problem.message)
        session.scrollBy(100_000f)
        session.settle()
        assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "A damaged page completed the chapter.")
        // A complete copy completes like a file, so the read mark is not offered either.
        assertTrue(!session.showing().offersReadMark)
        session.close()
    }

    @Test
    fun downloadedPageTheDeviceFailedToReadOffersARetryAndNotADownload() = runBlocking {
        val session = session(online, chapterPages = FakePages(unreadable = setOf("1.png")), origin = downloaded())
        session.setViewport(400, 600)
        val problem = session.showing { it.problem != null }.problem!!
        assertEquals(setOf(ReaderAction.Retry), problem.actions)
        assertTrue("source" !in problem.message, problem.message)
        session.close()
    }

    @Test
    fun finalSpreadOfADownloadMustBeDrawnBeforeTheChapterCompletes() = runBlocking {
        // The cover stands alone, so eleven pages end on a spread of pages 10 and 11.
        val chapter = online.take(11)
        val gate = Gate("gate")
        val holdPageTen = AtomicBoolean(false)
        // Page 10 is decoded once, which is its evidence, and its bands for the next size of the view wait.
        val imaging = FakeImaging(during = { if (it.page == "9.png" && holdPageTen.get()) gate.pass(10.seconds) })
        val saves = Saves()
        val session = session(
            chapter, imaging = imaging, saves = saves, mode = ReadingMode.TwoPages, direction = ReadingDirection.RightToLeft, atEnd = true,
            origin = downloaded(kept = chapter.indices.toSet(), total = chapter.size),
        )
        try {
            session.setViewport(1200, 900)
            assertEquals(listOf(10, 11), session.rendered(900).numbers)
            holdPageTen.set(true)
            session.setViewport(400, 300)
            // Only page 11 is drawn at the new size, though both pages have their evidence.
            session.showing { shown -> shown.numbers == listOf(10, 11) && shown.pages.filter { it.covers(300f) }.map { it.number } == listOf(11) }
            assertEquals(PageTurn.Arrived, session.turn(forward = true))
            assertTrue(!session.drawFramesUntil(500) { saves.completions > 0 }, "The chapter completed while only half its last spread was drawn.")
            gate.open()
            assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "Drawing the last spread did not complete the chapter.")
        } finally {
            gate.release()
            session.close()
        }
    }
}
