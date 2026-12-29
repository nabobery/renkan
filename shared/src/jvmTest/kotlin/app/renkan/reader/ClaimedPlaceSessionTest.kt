package app.renkan.reader

import androidx.compose.ui.graphics.asComposeImageBitmap
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.ImageFormat
import app.renkan.library.index.PageSink
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ClaimedPlace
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
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skia.Bitmap

/**
 * A chapter opened with nothing read here, whose other app stopped on a page, offers that page
 * without saving anything, goes there only once the person accepts and the library says it still
 * holds, and never counts the jump as reading or as reaching the chapter's end.
 */
class ClaimedPlaceSessionTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val directory = Files.createTempDirectory("renkan-claimed").toRealPath()
    private val revisionId = ManifestRevisionId("r1")
    private val chapterId = ChapterId("c1")

    /** Twenty pages, so page 11, counted from 0, is the other app's place and is neither the first nor the last. */
    private val chapter = (0 until 20).map { page(it) }

    /** Where the other app stopped, in the pages and generation this session opens. */
    private val claimed = ClaimedPlace(revisionId, 3, 11)

    /** In a view 1200 pixels wide and 900 high, each page of 800 × 1200 is 1800 pixels tall. */
    private val pageHeight = 1800f

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.toFile().deleteRecursively()
    }

    private fun page(index: Int, failure: PageFailure? = null) =
        PageReference(PageId("p$index"), index, "$index.png", index, "%064x".format(index), failure, PageSize(800, 1200, 1000))

    private fun revision(pages: List<PageReference> = chapter) = ManifestRevision(revisionId, chapterId, 1, pages, null)

    private fun resources() = ReaderResources(
        ReaderLimits(decoders = 2, inputBytes = 1L shl 20, pageInMemoryBytes = 1L shl 20, tileBytes = 64L shl 20, tileBytesTarget = 1L shl 20),
        ArchiveStaging(directory.resolve("pages"), Long.MAX_VALUE),
    )

    /** Pages whose bytes are their names and whose images have the recorded sizes. */
    private class FakePages : ChapterPages {
        val reads: MutableList<String> = CopyOnWriteArrayList()
        @Volatile var closed = false

        override suspend fun read(page: PageReference, sink: PageSink): CheckedImage {
            reads += page.entryName
            val bytes = page.entryName.encodeToByteArray()
            sink.begin(bytes.size.toLong())
            sink.write(bytes, 0, bytes.size)
            val size = page.size!!
            return CheckedImage(ImageFormat.Png, size.width, size.height, bytes.size.toLong(), 0, PageOrientation.Normal)
        }

        override fun close() {
            closed = true
        }
    }

    /** Decoders that report the checked size and produce blank bands. */
    private class FakeImaging : PageImaging {
        val decodes: MutableList<String> = CopyOnWriteArrayList()

        override fun open(bytes: PageBytes, image: CheckedImage): PageDecoder {
            val name = (bytes as PageBytes.InMemory).bytes.decodeToString()
            return object : PageDecoder {
                override val width = image.shownWidth
                override val height = image.shownHeight
                override val extraBytesPerPixel = 0

                override fun decode(top: Int, bottom: Int, sample: Int): DecodedTile {
                    decodes += name
                    val image = Bitmap()
                        .apply { allocN32Pixels((width + sample - 1) / sample, (bottom - top + sample - 1) / sample) }
                        .asComposeImageBitmap()
                    return DecodedTile(image)
                }

                override fun close() {}
            }
        }
    }

    private class Saves {
        val updates: MutableList<ReadingPositionUpdate> = CopyOnWriteArrayList()
        val attempts = AtomicInteger()

        suspend fun save(update: ReadingPositionUpdate) {
            attempts.incrementAndGet()
            updates += update
        }

        suspend fun awaitUpdates(count: Int) = withTimeout(5_000) { while (updates.size < count) delay(5) }

        val completions: Int get() = updates.count { it.completed }
    }

    private fun session(
        pages: List<PageReference> = chapter,
        start: PageAnchor? = null,
        atEnd: Boolean = false,
        claimedPlace: ClaimedPlace? = claimed,
        recheck: suspend () -> ClaimedPlace? = { claimedPlace },
        saves: Saves = Saves(),
        mode: ReadingMode = ReadingMode.Continuous,
        direction: ReadingDirection = ReadingDirection.TopToBottom,
        origin: ChapterOrigin = ChapterOrigin.Files,
        imaging: PageImaging = FakeImaging(),
        chapterPages: ChapterPages = FakePages(),
    ) = ReaderSession(
        title = "Chapter",
        chapterId = chapterId,
        resources = resources(),
        imaging = imaging,
        scope = scope,
        load = {
            LoadedChapter(
                chapterId, 3, revision(pages), start, chapterPages,
                mode = mode, direction = direction, atEnd = atEnd, origin = origin, claimedPlace = claimedPlace,
            )
        },
        save = saves::save,
        mark = { _, _, _ -> error("Nothing was marked read.") },
        recheckClaimedPlace = recheck,
    )

    private suspend fun ReaderSession.showing(predicate: (ReaderView.Showing) -> Boolean = { true }): ReaderView.Showing =
        withTimeout(10_000) { view.first { it is ReaderView.Showing && predicate(it) } as ReaderView.Showing }

    private val ReaderView.Showing.numbers: List<Int> get() = pages.map { it.number }

    /** Whether this state shows the offered place's page at the top, which only a jump does. */
    private fun ReaderView.jumped(): Boolean = this is ReaderView.Showing && pages.firstOrNull()?.let { it.number == 12 && it.top == 0f } == true

    /** Waits [millis] for the view to jump, and returns whether it did. Only a negative assertion waits like this. */
    private suspend fun ReaderSession.awaitsJump(millis: Long = 1_000): Boolean =
        withTimeoutOrNull(millis) { view.first { it.jumped() } } != null

    /** Draws the frames the view shows until [done] holds, and returns whether it did within [millis]. */
    private suspend fun ReaderSession.drawFramesUntil(millis: Long = 5_000, done: () -> Boolean): Boolean =
        withTimeoutOrNull(millis) {
            while (!done()) {
                (view.value as? ReaderView.Showing)?.let { drawn(it.frame) }
                delay(5)
            }
            true
        } ?: false

    /** Whether the view on show offers the read mark now. */
    private fun ReaderSession.offersReadMark(): Boolean = (view.value as? ReaderView.Showing)?.offersReadMark == true

    /** Waits until each page on show is drawn, or says why it can't be. */
    private suspend fun ReaderSession.onShowDrawn(): ReaderView.Showing =
        showing { shown -> shown.pages.all { it.failure != null || it.tiles.isNotEmpty() } }

    @Test
    fun openingOffersThePageTheOtherAppStoppedOnWithoutSaving() = runBlocking {
        for ((mode, direction) in listOf(ReadingMode.Continuous to ReadingDirection.TopToBottom, ReadingMode.SinglePage to ReadingDirection.RightToLeft)) {
            val saves = Saves()
            val session = session(saves = saves, mode = mode, direction = direction)
            try {
                session.setViewport(1200, 900)
                val opened = session.showing { it.claimedPage == 12 }
                assertEquals(listOf(1), opened.numbers, "Opening shows the first page in $mode.")
                assertEquals(12, opened.claimedPage)
                delay(300)
                assertEquals(0, saves.attempts.get(), "Opening the chapter saved a place in $mode.")
            } finally {
                session.close()
            }
            assertEquals(0, saves.attempts.get(), "Closing the chapter saved a place in $mode.")
        }
    }

    @Test
    fun acceptingTheOfferShowsItsPageAtTheTopWithoutSaving() = runBlocking {
        val saves = Saves()
        val session = session(saves = saves)
        session.setViewport(1200, 900)
        session.showing { it.claimedPage == 12 }

        session.goToClaimedPlace()
        val jumped = session.showing { it.pages.first().number == 12 && it.pages.first().top == 0f }

        assertNull(jumped.claimedPage, "The offer still shows after the jump.")
        assertEquals(pageHeight, jumped.pages.first().height)
        delay(300)
        assertEquals(0, saves.attempts.get(), "The jump saved a place.")
        session.close()
        assertEquals(0, saves.attempts.get(), "Closing after the jump saved a place.")
    }

    @Test
    fun acceptingTheOfferInAPageAtATimeLayoutShowsTheScreenOfItsPage() = runBlocking {
        val saves = Saves()
        val session = session(saves = saves, mode = ReadingMode.SinglePage, direction = ReadingDirection.RightToLeft)
        session.setViewport(1200, 900)
        session.showing { it.claimedPage == 12 }

        session.goToClaimedPlace()
        val jumped = session.showing { it.pages.first().number == 12 }

        assertEquals(listOf(12), jumped.numbers, "A paged layout shows the screen holding the offered page.")
        assertEquals(0f, jumped.pages.first().top)
        assertNull(jumped.claimedPage)
        delay(300)
        assertEquals(0, saves.attempts.get(), "The jump saved a place.")
        session.close()
        assertEquals(0, saves.attempts.get())
    }

    @Test
    fun closingAfterTheJumpWithoutMovingSavesNothing() = runBlocking {
        val saves = Saves()
        val session = session(saves = saves)
        session.setViewport(1200, 900)
        session.showing { it.claimedPage == 12 }
        session.goToClaimedPlace()
        session.showing { it.pages.first().number == 12 && it.pages.first().top == 0f }

        session.settle()
        session.close()

        assertEquals(0, saves.attempts.get(), "An unmoved jump was saved on close.")
        assertEquals(emptyList(), saves.updates)
    }

    @Test
    fun changingTheLayoutAfterTheJumpKeepsItsPageAndSavesNothing() = runBlocking {
        for (from in listOf(ReadingMode.Continuous, ReadingMode.SinglePage)) {
            val to = if (from == ReadingMode.Continuous) ReadingMode.SinglePage else ReadingMode.Continuous
            val saves = Saves()
            val session = session(saves = saves, mode = from, direction = if (from == ReadingMode.Continuous) ReadingDirection.TopToBottom else ReadingDirection.RightToLeft)
            session.setViewport(1200, 900)
            session.showing { it.claimedPage == 12 }
            session.goToClaimedPlace()
            session.showing { it.pages.first().number == 12 && it.pages.first().top == 0f }

            session.setLayout(to, ReadingDirection.RightToLeft)
            val again = session.showing { it.mode == to }

            assertEquals(to, again.mode, "The layout changed from $from.")
            assertEquals(listOf(12), again.numbers, "From $from to $to the jumped page is no longer on show.")
            assertEquals(0f, again.pages.first().top, "From $from to $to the jumped page moved.")
            session.close()
            assertEquals(0, saves.attempts.get(), "From $from to $to the layout change saved a place.")
        }
    }

    @Test
    fun scrollingAfterTheJumpSavesItsPlaceInTheLoadedGenerationAndRevision() = runBlocking {
        val saves = Saves()
        val session = session(saves = saves)
        session.setViewport(1200, 900)
        session.showing { it.claimedPage == 12 }
        session.goToClaimedPlace()
        session.showing { it.pages.first().number == 12 && it.pages.first().top == 0f }

        assertEquals(300f, session.scrollBy(300f))
        session.settle()
        saves.awaitUpdates(1)
        session.close()

        val update = saves.updates.single()
        assertEquals(chapterId, update.chapterId)
        assertEquals(3L, update.generation)
        assertEquals(revisionId, update.revisionId)
        assertEquals(PageId("p11"), update.position.anchor.pageId, "The place is on the jumped page.")
        assertEquals(300.0 / pageHeight, update.position.anchor.offset, 1e-9)
        assertTrue(!update.completed, "Moving off the jumped place completed the chapter.")
    }

    @Test
    fun recheckThatFindsNoPlaceOrAnotherOneRefusesWithANotice() = runBlocking {
        val refusals: List<suspend () -> ClaimedPlace?> = listOf({ null }, { claimed.copy(page = 5) })
        for (recheck in refusals) {
            val saves = Saves()
            val session = session(saves = saves, recheck = recheck)
            session.setViewport(1200, 900)
            session.showing { it.claimedPage == 12 }

            session.goToClaimedPlace()
            val refused = session.showing { it.notice == CLAIMED_CHANGED }

            assertEquals(CLAIMED_CHANGED, refused.notice)
            assertNull(refused.claimedPage, "The offer still shows after it was refused.")
            assertEquals(listOf(1), refused.numbers, "The view moved although the place was refused.")
            assertTrue(!session.awaitsJump(300), "The view jumped to a place the library no longer holds.")
            session.close()
            assertEquals(0, saves.attempts.get(), "A refused place saved something.")
        }
    }

    @Test
    fun scrollingClearsOnlyTheFailedClaimNotice() = runBlocking {
        for (notice in listOf(CLAIMED_CHANGED, CLAIMED_UNCHECKED)) {
            val session = session(recheck = {
                if (notice == CLAIMED_UNCHECKED) error("The library is busy.")
                null
            })
            try {
                session.setViewport(1200, 900)
                session.showing { it.claimedPage == 12 }
                session.goToClaimedPlace()
                assertEquals(notice, session.showing { it.notice != null }.notice)

                assertEquals(300f, session.scrollBy(300f))
                assertNull(session.showing().notice)

                session.markReset(4)
                assertEquals(300f, session.scrollBy(300f))
                assertEquals(RESET, session.showing().notice)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun recheckThatRacesAScrollDropsTheJump() = runBlocking {
        val barrier = CompletableDeferred<Unit>()
        val rechecked = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val saves = Saves()
        val session = session(
            saves = saves,
            recheck = {
                calls.incrementAndGet()
                barrier.await()
                rechecked.complete(Unit)
                claimed
            },
        )
        session.setViewport(1200, 900)
        session.showing { it.claimedPage == 12 }
        session.goToClaimedPlace()
        session.showing { it.claimedPage == null }

        assertEquals(600f, session.scrollBy(600f))
        session.showing { it.pages.first().top == -600f }
        barrier.complete(Unit)
        withTimeout(5_000) { rechecked.await() }

        assertTrue(!session.awaitsJump(), "The view jumped although the person scrolled while the place was checked.")
        val stayed = session.showing { it.pages.first().top == -600f }
        assertEquals(listOf(1), stayed.numbers, "The view no longer shows where the person scrolled.")
        assertNull(stayed.claimedPage)
        session.close()
        assertEquals(1, calls.get())
        assertEquals(0, saves.attempts.get(), "The dropped jump saved something.")
    }

    @Test
    fun decliningTheOfferHidesItAndAcceptingAfterwardsDoesNothing() = runBlocking {
        val calls = AtomicInteger()
        val saves = Saves()
        val session = session(saves = saves, recheck = { calls.incrementAndGet(); claimed })
        session.setViewport(1200, 900)
        session.showing { it.claimedPage == 12 }

        session.declineClaimedPlace()
        val declined = session.showing { it.claimedPage == null }
        assertEquals(listOf(1), declined.numbers)

        session.goToClaimedPlace()
        assertTrue(!session.awaitsJump(), "The view jumped to a declined place.")
        session.close()
        assertEquals(0, calls.get(), "The library was asked about a declined place.")
        assertEquals(0, saves.attempts.get())
    }

    @Test
    fun scrollingBeforeAcceptingHidesTheOffer() = runBlocking {
        val calls = AtomicInteger()
        val saves = Saves()
        val session = session(saves = saves, recheck = { calls.incrementAndGet(); claimed })
        session.setViewport(1200, 900)
        session.showing { it.claimedPage == 12 }

        assertEquals(100f, session.scrollBy(100f))
        val scrolled = session.showing { it.pages.first().top == -100f }

        assertNull(scrolled.claimedPage, "The offer still shows after the person moved.")
        session.goToClaimedPlace()
        assertTrue(!session.awaitsJump(), "The view jumped after the person moved.")
        session.close()
        assertEquals(0, calls.get(), "The library was asked after the person moved.")
        assertEquals(0, saves.attempts.get())
    }

    @Test
    fun noPlaceIsOfferedAtTheEndOrWhenThePlaceBelongsToOtherPagesOrAnotherGeneration() = runBlocking {
        suspend fun firstShowing(start: PageAnchor? = null, atEnd: Boolean = false, claimedPlace: ClaimedPlace? = claimed): ReaderView.Showing {
            val session = session(start = start, atEnd = atEnd, claimedPlace = claimedPlace)
            try {
                session.setViewport(1200, 900)
                return session.showing()
            } finally {
                session.close()
            }
        }

        assertNull(firstShowing(start = PageAnchor(PageId("p3"), 0.0)).claimedPage, "A chapter opened at a place offers nothing.")
        assertNull(firstShowing(atEnd = true).claimedPage, "A chapter opened at its end offers nothing.")
        assertNull(firstShowing(claimedPlace = claimed.copy(revisionId = ManifestRevisionId("r2"))).claimedPage, "A place in other pages offers nothing.")
        assertNull(firstShowing(claimedPlace = claimed.copy(generation = 4)).claimedPage, "A place from another generation offers nothing.")
        assertNull(firstShowing(claimedPlace = claimed.copy(page = 20)).claimedPage, "A place outside the pages offers nothing.")
        assertNull(firstShowing(claimedPlace = null).claimedPage, "A chapter without a place offers nothing.")
    }

    @Test
    fun jumpingToTheOfferedPlaceNeverCompletesTheChapter() = runBlocking {
        val saves = Saves()
        val session = session(saves = saves)
        session.setViewport(1200, 900)
        session.showing { it.claimedPage == 12 }
        session.goToClaimedPlace()
        val jumped = session.showing { it.pages.first().number == 12 && it.pages.first().top == 0f }

        assertTrue(!jumped.offersReadMark, "The jump offered a read mark.")
        val completed = withTimeoutOrNull(1_000) {
            while (saves.completions == 0) {
                (session.view.value as? ReaderView.Showing)?.let { session.drawn(it.frame) }
                delay(5)
            }
            true
        }
        session.close()

        assertNull(completed, "Drawing the jumped page completed the chapter.")
        assertEquals(0, saves.completions, "A save carried the chapter as completed.")
        assertEquals(emptyList(), saves.updates)
    }

    @Test
    fun reachingTheEndOfAChapterThatFitsOneViewWithdrawsTheOffer() = runBlocking {
        // Three pages 1,800 pixels tall fill a view 5,400 pixels high, so the chapter's end shows on opening.
        val saves = Saves()
        val session = session(pages = (0 until 3).map { page(it) }, claimedPlace = ClaimedPlace(revisionId, 3, 1), saves = saves)
        try {
            session.setViewport(1200, 5400)
            session.showing { it.claimedPage == 2 }
            session.onShowDrawn()

            assertEquals(0f, session.scrollBy(40f))
            session.settle()
            assertNull(session.showing().claimedPage, "The offer still shows after the person reached the chapter's end.")
            assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "Reaching the end did not complete the chapter.")
        } finally {
            session.close()
        }
    }

    @Test
    fun reachingTheEndWhileThePlaceIsCheckedDropsTheJumpAndKeepsTheArrival() = runBlocking {
        val barrier = CompletableDeferred<Unit>()
        val rechecked = CompletableDeferred<Unit>()
        val place = ClaimedPlace(revisionId, 3, 1)
        val saves = Saves()
        val session = session(
            pages = (0 until 3).map { page(it) },
            claimedPlace = place,
            saves = saves,
            recheck = {
                barrier.await()
                rechecked.complete(Unit)
                place
            },
        )
        try {
            session.setViewport(1200, 5400)
            session.showing { it.claimedPage == 2 }
            session.onShowDrawn()
            session.goToClaimedPlace()
            session.showing { it.claimedPage == null }

            assertEquals(0f, session.scrollBy(40f))
            session.settle()
            barrier.complete(Unit)
            withTimeout(5_000) { rechecked.await() }

            assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "The jump checked meanwhile undid the person's arrival at the end.")
        } finally {
            session.close()
        }
    }

    @Test
    fun theFirstForwardTurnAtTheLastSpreadAfterTheJumpDoesNotArriveButTheNextOneDoes() = runBlocking {
        // Page 6, the last page but one, is the one shown beside page 7 on the chapter's last spread.
        val saves = Saves()
        val session = session(
            pages = (0 until 7).map { page(it) },
            claimedPlace = ClaimedPlace(revisionId, 3, 5),
            saves = saves,
            mode = ReadingMode.TwoPages,
            direction = ReadingDirection.RightToLeft,
        )
        try {
            session.setViewport(1200, 900)
            session.showing { it.claimedPage == 6 }
            session.goToClaimedPlace()
            val jumped = session.showing { it.pages.size == 2 && it.pages.first().number == 6 }
            assertEquals(listOf(6, 7), jumped.numbers, "The jump does not show the chapter's last spread.")
            assertNull(jumped.claimedPage)
            session.onShowDrawn()

            assertEquals(PageTurn.None, session.turn(forward = true), "A forward turn at the end after the jump arrives there.")
            assertTrue(!session.drawFramesUntil(1_500) { saves.completions > 0 }, "The first forward turn after the jump completed the chapter.")
            assertEquals(0, saves.completions, "A save carried the chapter as completed.")

            assertEquals(PageTurn.Arrived, session.turn(forward = true), "The person's own forward turn at the end does not arrive.")
            assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "Arriving at the end did not complete the chapter.")
            assertEquals(PageAnchor(PageId("p5"), 0.0), saves.updates.first { it.completed }.position.anchor, "The completed place is not the page the jump showed.")
            assertEquals(PageTurn.PastEnd, session.turn(forward = true))
        } finally {
            session.close()
        }
    }

    @Test
    fun theFirstForwardScrollAtTheEndOfTheColumnAfterTheJumpDoesNotArriveButTheNextOneDoes() = runBlocking {
        // Six pages 1,800 pixels tall: a view 3,600 pixels high stopped at page 5's top shows the last two pages.
        val saves = Saves()
        val session = session(pages = (0 until 6).map { page(it) }, claimedPlace = ClaimedPlace(revisionId, 3, 4), saves = saves)
        try {
            session.setViewport(1200, 3600)
            session.showing { it.claimedPage == 5 }
            session.goToClaimedPlace()
            val jumped = session.showing { it.pages.first().number == 5 && it.pages.first().top == 0f }
            assertEquals(listOf(5, 6), jumped.numbers, "The jump does not show the column's last pages.")
            session.onShowDrawn()

            assertEquals(0f, session.scrollBy(40f))
            session.settle()
            assertTrue(!session.drawFramesUntil(1_500) { saves.completions > 0 }, "The first forward scroll at the end after the jump completed the chapter.")
            assertEquals(0, saves.completions, "A save carried the chapter as completed.")

            assertEquals(0f, session.scrollBy(40f))
            session.settle()
            assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "The person's own forward scroll at the end did not complete the chapter.")
            assertEquals(PageId("p4"), saves.updates.first { it.completed }.position.anchor.pageId, "The completed place is not the page the jump showed.")
        } finally {
            session.close()
        }
    }

    @Test
    fun aJumpWithinAFractionOfTheEndNeedsTwoForwardScrollsToArrive() = runBlocking {
        val pages = listOf(500, 501, 500).mapIndexed { index, height ->
            page(index).copy(size = PageSize(500, height, 1000))
        }
        val saves = Saves()
        val session = session(pages = pages, claimedPlace = ClaimedPlace(revisionId, 3, 1), saves = saves)
        try {
            session.setViewport(100, 200)
            session.showing { it.claimedPage == 2 }
            session.goToClaimedPlace()
            session.showing { it.numbers == listOf(2, 3) && it.pages.first().top == 0f }
            session.onShowDrawn()

            assertEquals(0f, session.scrollBy(40f))
            session.settle()
            assertTrue(!session.drawFramesUntil(1_500) { saves.attempts.get() > 0 }, "The first scroll saved a place or completed the chapter.")

            assertEquals(0.2f, session.scrollBy(40f), 0.0001f)
            session.settle()
            assertTrue(session.drawFramesUntil(20_000) { saves.completions > 0 }, "The second scroll did not complete the chapter.")
            val anchor = saves.updates.first { it.completed }.position.anchor
            assertEquals(PageId("p1"), anchor.pageId)
            assertEquals(0.2 / 100.2, anchor.offset, 1e-9)
        } finally {
            session.close()
        }
    }

    @Test
    fun aSourceChapterOffersNoReadMarkAfterTheFirstForwardScrollAtTheEndAfterTheJump() = runBlocking {
        // A page that cannot be shown keeps the chapter from completing, so only an arrival offers the read mark.
        val saves = Saves()
        val session = session(
            pages = listOf(page(0, failure = PageFailure.DamagedImage)) + (1 until 6).map { page(it) },
            claimedPlace = ClaimedPlace(revisionId, 3, 4),
            saves = saves,
            origin = ChapterOrigin.Source,
        )
        try {
            session.setViewport(1200, 3600)
            session.showing { it.claimedPage == 5 }
            session.goToClaimedPlace()
            session.showing { it.pages.first().number == 5 && it.pages.first().top == 0f }

            assertEquals(0f, session.scrollBy(40f))
            assertTrue(!session.drawFramesUntil(2_000) { session.offersReadMark() }, "The first forward scroll at the end after the jump arrived there.")
            assertEquals(0, saves.completions, "A save carried the chapter as completed.")

            assertEquals(0f, session.scrollBy(40f))
            assertTrue(session.drawFramesUntil(10_000) { session.offersReadMark() }, "The person's own forward scroll at the end did not offer the read mark.")
        } finally {
            session.close()
        }
    }

    @Test
    fun closingStraightAfterTheJumpToTheLastSpreadSavesNothing() = runBlocking {
        val saves = Saves()
        val session = session(
            pages = (0 until 7).map { page(it) },
            claimedPlace = ClaimedPlace(revisionId, 3, 5),
            saves = saves,
            mode = ReadingMode.TwoPages,
            direction = ReadingDirection.RightToLeft,
        )
        session.setViewport(1200, 900)
        session.showing { it.claimedPage == 6 }
        session.goToClaimedPlace()
        assertEquals(listOf(6, 7), session.showing { it.pages.size == 2 && it.pages.first().number == 6 }.numbers)

        session.settle()
        session.close()

        assertEquals(0, saves.attempts.get(), "An unmoved jump to the last spread was saved on close.")
        assertEquals(emptyList(), saves.updates)
    }

    @Test
    fun closingStraightAfterTheJumpToTheEndOfTheColumnSavesNothing() = runBlocking {
        val saves = Saves()
        val session = session(pages = (0 until 6).map { page(it) }, claimedPlace = ClaimedPlace(revisionId, 3, 4), saves = saves)
        session.setViewport(1200, 3600)
        session.showing { it.claimedPage == 5 }
        session.goToClaimedPlace()
        session.showing { it.pages.first().number == 5 && it.pages.first().top == 0f }

        session.settle()
        session.close()

        assertEquals(0, saves.attempts.get(), "An unmoved jump to the column's end was saved on close.")
        assertEquals(emptyList(), saves.updates)
    }

    @Test
    fun aResetWhileThePlaceIsCheckedDropsTheJumpAndKeepsTheResetNotice() = runBlocking {
        val barrier = CompletableDeferred<Unit>()
        val rechecked = CompletableDeferred<Unit>()
        val saves = Saves()
        val session = session(
            saves = saves,
            recheck = {
                barrier.await()
                rechecked.complete(Unit)
                claimed
            },
        )
        try {
            session.setViewport(1200, 900)
            session.showing { it.claimedPage == 12 }
            session.goToClaimedPlace()
            session.showing { it.claimedPage == null }

            session.markReset(4)
            session.showing { it.notice == RESET }
            barrier.complete(Unit)
            withTimeout(5_000) { rechecked.await() }

            assertTrue(!session.awaitsJump(), "The view jumped although the library started the reading over.")
            val stayed = session.showing()
            assertEquals(RESET, stayed.notice, "The reset notice was replaced.")
            assertEquals(listOf(1), stayed.numbers, "The view moved although saving had stopped.")
            assertNull(stayed.claimedPage)
        } finally {
            session.close()
        }
        assertEquals(0, saves.attempts.get(), "The dropped jump saved something.")
    }

    @Test
    fun aChangedChapterWhileThePlaceIsCheckedDropsTheJumpAndKeepsTheChangedNotice() = runBlocking {
        val barrier = CompletableDeferred<Unit>()
        val rechecked = CompletableDeferred<Unit>()
        val saves = Saves()
        val session = session(
            saves = saves,
            recheck = {
                barrier.await()
                rechecked.complete(Unit)
                claimed
            },
        )
        try {
            session.setViewport(1200, 900)
            session.showing { it.claimedPage == 12 }
            session.goToClaimedPlace()
            session.showing { it.claimedPage == null }

            session.markChanged()
            session.showing { it.notice == CHANGED }
            barrier.complete(Unit)
            withTimeout(5_000) { rechecked.await() }

            assertTrue(!session.awaitsJump(), "The view jumped although saving had stopped.")
            val stayed = session.showing()
            assertEquals(CHANGED, stayed.notice, "The changed notice was replaced.")
            assertEquals(listOf(1), stayed.numbers, "The view moved although saving had stopped.")
            assertNull(stayed.claimedPage)
        } finally {
            session.close()
        }
        assertEquals(0, saves.attempts.get(), "The dropped jump saved something.")
    }

    @Test
    fun aLayoutChangeThatSavesWithdrawsTheOffer() = runBlocking {
        val calls = AtomicInteger()
        val saves = Saves()
        val session = session(saves = saves, recheck = { calls.incrementAndGet(); claimed })
        try {
            session.setViewport(1200, 900)
            session.showing { it.claimedPage == 12 }

            session.setLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft)
            val relaid = session.showing { it.mode == ReadingMode.SinglePage }
            saves.awaitUpdates(1)

            assertNull(relaid.claimedPage, "The offer still shows after the layout change saved a place.")
            session.goToClaimedPlace()
            assertTrue(!session.awaitsJump(), "The view jumped to a withdrawn place.")
            assertEquals(0, calls.get(), "The library was asked about a withdrawn place.")
        } finally {
            session.close()
        }
        assertEquals(1, saves.attempts.get(), "The layout change did not save the one place it showed.")
    }

    @Test
    fun aLayoutChangeThatSavesDropsAJumpStillBeingChecked() = runBlocking {
        val barrier = CompletableDeferred<Unit>()
        val rechecked = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val saves = Saves()
        val session = session(
            saves = saves,
            recheck = {
                calls.incrementAndGet()
                barrier.await()
                rechecked.complete(Unit)
                claimed
            },
        )
        try {
            session.setViewport(1200, 900)
            session.showing { it.claimedPage == 12 }
            session.goToClaimedPlace()
            session.showing { it.claimedPage == null }

            session.setLayout(ReadingMode.SinglePage, ReadingDirection.RightToLeft)
            session.showing { it.mode == ReadingMode.SinglePage }
            saves.awaitUpdates(1)
            barrier.complete(Unit)
            withTimeout(5_000) { rechecked.await() }

            assertTrue(!session.awaitsJump(), "The view jumped although the layout change saved a place meanwhile.")
            val stayed = session.showing { it.mode == ReadingMode.SinglePage }
            assertEquals(listOf(1), stayed.numbers, "The view moved although the jump was dropped.")
        } finally {
            session.close()
        }
        assertEquals(1, calls.get())
        assertEquals(1, saves.attempts.get(), "The dropped jump saved another place.")
        assertTrue(saves.updates.none { it.completed }, "The dropped jump completed the chapter.")
    }

    @Test
    fun aPlaceThatCannotBeCheckedSaysSoAndTheViewStays() = runBlocking {
        val saves = Saves()
        val session = session(saves = saves, recheck = { throw IllegalStateException("The library is busy.") })
        try {
            session.setViewport(1200, 900)
            session.showing { it.claimedPage == 12 }

            session.goToClaimedPlace()
            val refused = session.showing { it.notice != null }

            assertEquals(CLAIMED_UNCHECKED, refused.notice)
            assertNull(refused.claimedPage, "The offer still shows after it could not be checked.")
            assertEquals(listOf(1), refused.numbers, "The view moved although the place could not be checked.")
            assertTrue(!session.awaitsJump(300), "The view jumped to a place that could not be checked.")
        } finally {
            session.close()
        }
        assertEquals(0, saves.attempts.get(), "A place that could not be checked saved something.")
    }

    private companion object {
        const val CLAIMED_CHANGED = "This chapter changed, so Renkan can't go to that page."
        const val CLAIMED_UNCHECKED = "Renkan couldn't check that page, so the view stays here."
        const val CHANGED = "This chapter changed in your library, so your place isn't saved. Go back and open it again."
        const val RESET = "Your reading progress for this chapter was reset, so your place isn't saved. Go back and open it again."
    }
}
