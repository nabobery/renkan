package app.renkan.library.downloads

import app.renkan.library.storage.DownloadWait
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadJobPolicyTest {
    @Test
    fun aFreshTransferReplacesOtherPendingJobsOnlyAfterAcceptance() {
        val cancelled = mutableSetOf<Int>()
        val person = DownloadJobScheduler.PERSON_ID
        val background = DownloadJobScheduler.JOB_ID
        val continuation = DownloadJobScheduler.CONTINUATION_ID
        assertFalse(scheduleTransfer(Transfer.UserInitiated, { cancelled += it }) { false })
        assertTrue(cancelled.isEmpty())
        assertTrue(scheduleTransfer(Transfer.UserInitiated, { cancelled += it }) { true })
        assertEquals(setOf(background, continuation), cancelled)
        cancelled.clear()
        assertTrue(scheduleTransfer(Transfer.UserInitiated, { cancelled += it }) { it == Transfer.Expedited })
        assertEquals(setOf(person, continuation), cancelled)
    }

    @Test
    fun aSecurityExceptionWhileSchedulingAVisibleTransferUsesTheFallbacks() {
        val tried = mutableListOf<Transfer>()
        assertTrue(scheduleTransfer(Transfer.UserInitiated) {
            tried += it
            if (it == Transfer.UserInitiated) throw SecurityException()
            it == Transfer.Regular
        })
        assertEquals(listOf(Transfer.UserInitiated, Transfer.Expedited, Transfer.Regular), tried)
    }

    @Test
    fun onlyAPersonInTheForegroundCanStartAUserInitiatedJob() {
        assertEquals(Transfer.Regular, transfer(26, person = true, shown = true))
        assertEquals(Transfer.Regular, transfer(30, person = false, shown = false))
        assertEquals(Transfer.Expedited, transfer(31, person = true, shown = true))
        assertEquals(Transfer.Expedited, transfer(33, person = true, shown = true))
        assertEquals(Transfer.UserInitiated, transfer(34, person = true, shown = true))
        assertEquals(Transfer.Expedited, transfer(37, person = false, shown = true))
        assertEquals(Transfer.Expedited, transfer(37, person = true, shown = false))
    }

    @Test
    fun quotaRefusalFallsBackToRegularAndReportsFailureIfBothAreRefused() {
        val tried = mutableListOf<Transfer>()
        assertTrue(scheduleTransfer(Transfer.Expedited) { tried += it; it == Transfer.Regular })
        assertEquals(listOf(Transfer.Expedited, Transfer.Regular), tried)
        assertFalse(scheduleTransfer(Transfer.Expedited) { false })
    }

    @Test
    fun aVisibilityRaceTriesExpeditedAndQuotaLossHandsOffToRegular() {
        val tried = mutableListOf<Transfer>()
        assertTrue(scheduleTransfer(Transfer.UserInitiated) { tried += it; it == Transfer.Expedited })
        assertEquals(listOf(Transfer.UserInitiated, Transfer.Expedited), tried)
        assertFalse(retryAfterStop(retry = true, expeditedQuotaLost = true) { true })
        assertTrue(retryAfterStop(retry = true, expeditedQuotaLost = true) { false })
        assertTrue(retryAfterStop(retry = true, expeditedQuotaLost = false) { error("No quota stop") })
        assertFalse(retryAfterStop(retry = false, expeditedQuotaLost = true) { error("Nothing left") })
    }

    @Test
    fun retryOnlyForQueuedWorkWaitingForTimeOrANetwork() {
        val queued = DownloadCounts(1)
        assertTrue(retryDownloads(queued, DownloadHold.UnknownNetwork, retryDue = false))
        assertTrue(retryDownloads(queued, DownloadHold.MeteredForTitle, retryDue = false))
        assertTrue(retryDownloads(queued, null, retryDue = true))
        assertFalse(retryDownloads(queued, DownloadHold.Paused, retryDue = false))
        assertFalse(retryDownloads(queued, null, retryDue = false))
        assertFalse(retryDownloads(DownloadCounts(), DownloadHold.Metered, retryDue = false))
    }

    @Test
    fun theFirstNoticeDoesNotNeedTheLibrary() {
        assertEquals(DownloadNotice("Downloads", "Preparing downloads", null, true), preparingDownloads)
    }

    @Test
    fun runningAndWaitingNoticesOnlyUseCountsAndFixedWords() {
        val counts = DownloadCounts(queued = 2)
        assertEquals("2 chapters left", jobNotice(counts, null, true)?.text)
        assertEquals("Waiting for Wi-Fi or another unmetered network", jobNotice(counts, DownloadHold.MeteredForTitle, false)?.text)
        assertEquals("1 requires sign-in", jobNotice(DownloadCounts(waiting = mapOf(DownloadWait.SignInNeeded to 1)), null, false)?.text)
        assertEquals(null, jobNotice(DownloadCounts(), null, true))
    }
}
