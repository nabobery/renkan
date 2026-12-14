package app.renkan.reader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChapterCompletionTest {
    private val atTop = FrameFacts(terminalDrawn = false, atFinalEdge = false, arrivedByUser = false)
    private val atEnd = FrameFacts(terminalDrawn = true, atFinalEdge = true, arrivedByUser = true)
    private val band0 = SourceRows(0, 512)
    private val band1 = SourceRows(512, 1024)
    private val band2 = SourceRows(1024, 1200)

    private fun ChapterCompletion.verify(page: Int) = onVerified(page, attempt(page))
    private fun ChapterCompletion.decode(page: Int, rows: SourceRows = band0) = onDecoded(page, attempt(page), rows)
    private fun ChapterCompletion.fail(page: Int, rows: SourceRows? = band0) = onFailed(page, attempt(page), rows)

    private fun verified(pages: Int) = ChapterCompletion(pages).apply { repeat(pages) { verify(it) } }
    private fun confirmed(pages: Int) = verified(pages).apply { repeat(pages) { decode(it) } }

    @Test
    fun prefetchingTheTerminalBandWithoutTheViewThereDoesNotComplete() {
        val c = confirmed(3)
        assertFalse(c.onFrame(atTop))
        assertFalse(c.completed)
    }

    @Test
    fun terminalBandDrawnWithoutThePersonArrivingDoesNotComplete() {
        val c = confirmed(1)
        c.onFrame(atEnd.copy(arrivedByUser = false))
        assertFalse(c.completed)
    }

    @Test
    fun personAtTheEndBeforeTheTerminalBandIsDrawnDoesNotComplete() {
        val c = confirmed(1)
        c.onFrame(atEnd.copy(terminalDrawn = false))
        assertFalse(c.completed)
    }

    @Test
    fun confirmedPagesTerminalBandAndArrivalComplete() {
        val c = confirmed(3)
        c.onFrame(atTop)
        assertTrue(c.onFrame(atEnd))
        assertTrue(c.completed)
        assertFalse(c.onFrame(atEnd), "A chapter completes once.")
    }

    @Test
    fun checksAloneDoNotConfirmAPage() {
        val c = verified(3)
        c.decode(0)
        c.decode(2)
        assertEquals(listOf(1), c.unconfirmedPages)
        c.onFrame(atEnd)
        assertFalse(c.completed, "Page 2 passed its checks but no band of it decoded.")
        c.decode(1)
        assertEquals(emptyList(), c.unconfirmedPages)
        assertTrue(c.onFrame(atEnd))
    }

    @Test
    fun decodeBeforeTheChecksIsNotEnoughAndPagesNeverReadAreUnconfirmed() {
        val c = ChapterCompletion(2)
        assertEquals(listOf(0, 1), c.unconfirmedPages)
        c.decode(0)
        c.decode(1)
        c.onFrame(atEnd)
        assertFalse(c.completed)
        c.verify(0)
        c.verify(1)
        assertTrue(c.onFrame(atEnd))
    }

    @Test
    fun failedDecodeLeavesTheChapterUnreadUntilARetryDecodesTheFailedRows() {
        val c = confirmed(3)
        c.fail(1, band0)
        c.onFrame(atEnd)
        assertFalse(c.completed)
        assertEquals(listOf(1), c.failedPages)

        c.onRetry(1)
        assertEquals(emptyList(), c.failedPages)
        c.onFrame(atEnd)
        assertFalse(c.completed, "The retried page is not checked yet.")

        c.verify(1)
        assertEquals(listOf(1), c.unconfirmedPages)
        c.onFrame(atEnd)
        assertFalse(c.completed, "Checks after a retry are not decode evidence.")

        c.decode(1, band0)
        assertTrue(c.onFrame(atEnd))
    }

    @Test
    fun retryOfAStillDamagedPageStaysUnread() {
        val c = confirmed(2)
        c.fail(0, null)
        c.onRetry(0)
        c.fail(0, null)
        c.onFrame(atEnd)
        assertFalse(c.completed)
        assertEquals(listOf(0), c.failedPages)
    }

    @Test
    fun resultsOfASupersededAttemptAreIgnored() {
        val c = confirmed(2)
        c.fail(1, band0)
        val old = c.attempt(1)
        c.onRetry(1)
        c.verify(1)
        assertFalse(c.onDecoded(1, old, band0))
        c.onFrame(atEnd)
        assertFalse(c.completed, "A decode that started before the retry is not evidence for the new attempt.")
        assertFalse(c.onFailed(1, old, band0))
        assertEquals(emptyList(), c.failedPages, "A late failure does not fail the new attempt.")
        assertFalse(c.onVerified(1, old))
        c.decode(1, band0)
        assertTrue(c.onFrame(atEnd))
    }

    @Test
    fun partlySuccessfulRetryCannotHideAFailedLaterBand() {
        val c = verified(1)
        c.decode(0, band0)
        c.fail(0, band1)
        c.onRetry(0)
        c.verify(0)
        c.decode(0, band0)
        c.decode(0, band2)
        assertEquals(listOf(band1), c.outstandingRows(0))
        c.onFrame(atEnd)
        assertFalse(c.completed, "The band that failed has not decoded again.")
        c.decode(0, SourceRows(0, 1024))
        assertEquals(emptyList(), c.outstandingRows(0))
        assertTrue(c.onFrame(atEnd))
    }

    @Test
    fun failedRowsAreClearedByBandsOfAnotherReductionOnlyWhereTheyCoverThem() {
        val c = verified(1)
        // Failed at one reduction, decoded again at another whose bands are cut elsewhere.
        c.fail(0, SourceRows(1024, 1536))
        c.onRetry(0)
        c.verify(0)
        c.decode(0, SourceRows(900, 1300))
        assertEquals(listOf(SourceRows(1300, 1536)), c.outstandingRows(0))
        c.decode(0, SourceRows(1500, 2000))
        assertEquals(listOf(SourceRows(1300, 1500)), c.outstandingRows(0))
        c.onFrame(atEnd)
        assertFalse(c.completed)
        c.decode(0, SourceRows(1300, 1500))
        assertTrue(c.onFrame(atEnd))
    }

    @Test
    fun failuresOfOverlappingRowsAreKeptTogether() {
        val c = verified(1)
        c.fail(0, SourceRows(100, 300))
        c.fail(0, SourceRows(200, 400))
        c.fail(0, SourceRows(600, 700))
        assertEquals(listOf(SourceRows(100, 400), SourceRows(600, 700)), c.outstandingRows(0))
    }

    @Test
    fun decodedBandCannotHideAFailedBandInTheSameAttempt() {
        val c = verified(1)
        c.fail(0, band2)
        c.decode(0, band0)
        c.onFrame(atEnd)
        assertFalse(c.completed)
        assertEquals(listOf(0), c.failedPages)
    }

    @Test
    fun failedChecksWithDecodedPixelsStayUnread() {
        val c = ChapterCompletion(1)
        c.decode(0)
        c.fail(0, null)
        c.onFrame(atEnd)
        assertFalse(c.completed)
        assertEquals(listOf(0), c.failedPages)
    }

    @Test
    fun evidenceArrivingWhileThePersonWaitsAtTheEndCompletesOnTheNextFrame() {
        val c = ChapterCompletion(1)
        c.onFrame(atEnd)
        c.verify(0)
        c.onFrame(atEnd)
        assertFalse(c.completed)
        c.decode(0)
        assertFalse(c.completed, "Completion needs a frame drawn after the evidence.")
        assertTrue(c.onFrame(atEnd))
    }

    @Test
    fun lateFailureAfterCompletionIsRecordedButDoesNotUndoIt() {
        val c = confirmed(1)
        c.onFrame(atEnd)
        c.fail(0, band1)
        assertTrue(c.completed)
        assertEquals(listOf(0), c.failedPages)
    }

    @Test
    fun chapterLoadedAsCompletedStaysCompletedWithoutEvidence() {
        val c = ChapterCompletion(2, completed = true)
        c.fail(0, null)
        assertTrue(c.completed)
        assertFalse(c.onFrame(atEnd))
    }
}
