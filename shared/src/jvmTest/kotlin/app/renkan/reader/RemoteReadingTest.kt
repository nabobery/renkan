package app.renkan.reader

import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterIndexLimits
import app.renkan.library.index.PageDigests
import app.renkan.library.index.RemotePageImage
import app.renkan.library.index.RemotePages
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
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
import kotlin.test.assertTrue

/** A chapter whose pages come from a scripted source, read through a real session and the desktop decoders. */
class RemoteReadingTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val directory: Path = Files.createTempDirectory("renkan-remote-reading").toRealPath()
    private val staging = directory.resolve("pages")
    private val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(staging, Long.MAX_VALUE))
    private val images = List(14) { index ->
        if (index % 2 == 0) RealImages.stripedPng(400, 600, band = 600, first = index) else RealImages.solidJpeg(400, 600, bandColor(index))
    }
    private val pages = images.mapIndexed { index, bytes ->
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        PageReference(PageId("p$index"), index, "key-$index", index, digest, null)
    }
    private val saves = CopyOnWriteArrayList<ReadingPositionUpdate>()
    private val marks = AtomicInteger()

    /** The positions of the pages asked for, in order. */
    private val asked = CopyOnWriteArrayList<Int>()
    private val digests = PageDigests { page, _, _ -> page.contentSha256!! }

    /** Pages the source refuses, by position. */
    @Volatile private var denied = emptySet<Int>()

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.toFile().deleteRecursively()
    }

    private fun open(start: PageAnchor? = null) = ReaderSession(
        title = "Remote",
        chapterId = ChapterId("c"),
        resources = resources,
        imaging = DesktopPageImaging(),
        scope = scope,
        load = {
            val remote = RemotePages(
                ChapterIndexLimits(),
                { page ->
                    asked += page.ordinal
                    if (page.ordinal in denied) throw IOException("The source refused the page.")
                    // Even pages state their length, so pages are kept both in memory and in files.
                    val bytes = images[page.ordinal]
                    RemotePageImage(ByteArrayInputStream(bytes), bytes.size.toLong().takeIf { page.ordinal % 2 == 0 })
                },
                digests,
            )
            LoadedChapter(
                ChapterId("c"), 0, ManifestRevision(ManifestRevisionId("r"), ChapterId("c"), 1, pages, null), start, remote,
                mode = ReadingMode.SinglePage, direction = ReadingDirection.RightToLeft, origin = ChapterOrigin.Source,
            )
        },
        save = { saves += it },
        mark = { _, _, _ -> marks.incrementAndGet() },
    ).also { it.setViewport(400, 600) }

    /** Waits until page [number] is the one on show, drawn or failed. */
    private suspend fun ReaderSession.shows(number: Int, failed: Boolean = false): VisiblePage = withTimeout(20_000) {
        val shown = view.first { view ->
            view is ReaderView.Showing && view.pages.singleOrNull()?.let { it.number == number && if (failed) it.failure != null else it.failure == null && it.tiles.isNotEmpty() } == true
        }
        (shown as ReaderView.Showing).pages.single()
    }

    private fun assertDraws(index: Int, page: VisiblePage) {
        val tile = page.tiles.first().image
        assertTrue(close(bandColor(index), tile.colorAt(tile.width / 2, tile.height / 2)), "Page ${index + 1} shows another image.")
    }

    private suspend fun ReaderSession.drawUntilCompleted() = withTimeout(20_000) {
        while (saves.none { it.completed }) {
            (view.value as? ReaderView.Showing)?.let { drawn(it.frame) }
            delay(5)
        }
    }

    private suspend fun ReaderSession.closeAndCheckNothingIsKept() {
        close()
        assertEquals(0, resources.inputBytes.inUse)
        assertEquals(0, resources.decoders.inUse)
        assertEquals(0, resources.tileBytes.inUse)
        assertTrue(!Files.exists(staging) || Files.list(staging).use { it.count() } == 0L, "A page file was left behind.")
    }

    @Test
    fun fourteenPagesAreDrawnInOrderWithARefusedOneRecoveredByRetryBeforeTheChapterCompletes() = runBlocking {
        denied = setOf(4)
        val session = open()
        for (index in images.indices) {
            if (index == 4) {
                session.shows(5, failed = true)
                assertTrue(ReaderAction.Retry in (session.view.value as ReaderView.Showing).problem!!.actions)
                denied = emptySet()
                session.retry()
            }
            assertDraws(index, session.shows(index + 1))
            if (index < images.lastIndex) assertEquals(PageTurn.Moved, session.turn(forward = true))
        }
        session.drawUntilCompleted()
        session.closeAndCheckNothingIsKept()

        assertEquals(PageId("p13"), saves.last().position.anchor.pageId)
        assertTrue(saves.last().completed)
    }

    @Test
    fun chapterReopensAtItsPlaceAndLeavesPagesOfAnEarlierVisitAloneAtItsEnd() = runBlocking {
        val session = open(start = PageAnchor(PageId("p12"), 0.0))
        assertDraws(12, session.shows(13))
        assertTrue(saves.isEmpty(), "Opening saved a place.")
        // Turning sooner could end the work of the page before this one before it asks for anything.
        withTimeout(20_000) { while (11 !in asked) delay(5) }

        session.turn(forward = true)
        assertDraws(13, session.shows(14))
        withTimeout(20_000) { session.view.first { it is ReaderView.Showing && it.offersReadMark } }
        repeat(50) {
            session.drawn((session.view.value as ReaderView.Showing).frame)
            delay(5)
        }
        assertEquals(setOf(11, 12, 13), asked.toSet())
        assertTrue(saves.none { it.completed }, "The chapter completed without its earlier pages.")
        assertEquals(0, marks.get())

        session.markRead()
        session.closeAndCheckNothingIsKept()
        assertEquals(1, marks.get())
    }
}
