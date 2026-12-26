package app.renkan.library.downloads

import app.renkan.library.offline.DownloadQueueStop
import app.renkan.library.storage.DownloadWait
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking

class DownloadJobPolicyTest {
    @Test
    fun onlyTheDeviceMeteredHoldRetiresAJobThatAllowsMobileData() {
        val queued = DownloadCounts(queued = 1)
        assertFalse(retryDownloads(queued, DownloadHold.Metered, retryDue = false, unmeteredOnly = false))
        assertTrue(retryDownloads(queued, DownloadHold.Metered, retryDue = false, unmeteredOnly = true))
        assertTrue(retryDownloads(queued, DownloadHold.MeteredForTitle, retryDue = false, unmeteredOnly = false))
    }

    @Test
    fun changingTheNetworkRuleReplacesPendingBackgroundWorkInBothDirections() {
        for (sdk in listOf(26, 31, 34)) {
            val execution = DownloadExecution()
            execution.shown(true)
            val pending = mutableMapOf(DownloadJobScheduler.CONTINUATION_ID to true)
            val scheduler = DownloadJobScheduler(sdk, { pending.remove(it) }) { kind, id, strict ->
                assertEquals(if (sdk >= 31) Transfer.Expedited else Transfer.Regular, kind)
                pending[id] = strict
                true
            }
            for (strict in listOf(false, true)) {
                assertTrue(scheduler.backgroundStarted(execution, strict))
                assertEquals(mapOf(DownloadJobScheduler.JOB_ID to strict), pending)
            }
        }
    }

    @Test
    fun aPersonJobStillPendingAfterReleaseKeepsTheBackgroundJob() {
        val execution = DownloadExecution()
        val person = DownloadJobScheduler.PERSON_ID
        execution.acquire(person)
        assertTrue(execution.finishIfUnchanged(person, execution.requestEpoch(person)))
        execution.release(person)
        val pending = mutableMapOf(person to true, DownloadJobScheduler.JOB_ID to false)
        val scheduler = DownloadJobScheduler(34, { pending.remove(it) }, pendingPersonRule = { pending[person] }) { _, _, _ ->
            error("A matching person job is still pending")
        }
        assertTrue(scheduler.backgroundStarted(execution, unmeteredOnly = true))
        assertEquals(mapOf(person to true, DownloadJobScheduler.JOB_ID to false), pending)
    }

    @Test
    fun aPersonOrContinuationJobAcceptingWorkRemovesTheObsoleteBackgroundJob() {
        for (held in listOf(DownloadJobScheduler.PERSON_ID, DownloadJobScheduler.CONTINUATION_ID)) {
            val execution = DownloadExecution()
            execution.shown(true)
            execution.acquire(held, unmeteredOnly = true)
            val pending = mutableMapOf(held to true)
            val scheduler = DownloadJobScheduler(
                34, { pending.remove(it) }, pendingPersonRule = { pending[DownloadJobScheduler.PERSON_ID] },
            ) { _, id, strict ->
                pending[id] = strict
                true
            }
            assertTrue(scheduler.backgroundStarted(execution, unmeteredOnly = false))
            assertEquals(mapOf(held to true, DownloadJobScheduler.JOB_ID to false), pending)
            assertTrue(scheduler.backgroundStarted(execution, unmeteredOnly = true))
            assertEquals(mapOf(held to true), pending)
            assertEquals(1L, execution.requestEpoch(held))
        }
    }

    @Test
    fun backgroundWorkKeepsAWaitingUserInitiatedJobEvenWhenTheNetworkRuleDiffers() {
        val execution = DownloadExecution()
        val submitted = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        val scheduler = DownloadJobScheduler(34, { cancelled += it }, pendingPersonRule = { true }) { _, id, _ ->
            submitted += id
            true
        }
        assertTrue(scheduler.backgroundStarted(execution))
        assertTrue(scheduler.personStarted(execution))
        assertTrue(submitted.isEmpty())
        assertTrue(scheduler.backgroundStarted(execution, unmeteredOnly = false))
        assertEquals(listOf(DownloadJobScheduler.JOB_ID), submitted)
        assertFalse(DownloadJobScheduler.PERSON_ID in cancelled)
    }

    @Test
    fun aHiddenStartCanJoinAnyAcceptingTransferAndAdvancesItsEpoch() {
        for (id in listOf(DownloadJobScheduler.PERSON_ID, DownloadJobScheduler.CONTINUATION_ID, DownloadJobScheduler.JOB_ID)) {
            val execution = DownloadExecution()
            execution.acquire(id)
            val submitted = mutableListOf<Int>()
            val scheduler = DownloadJobScheduler(34, {}, pendingPersonRule = { if (id == DownloadJobScheduler.PERSON_ID) true else null }) { _, job, _ ->
                submitted += job
                true
            }
            val epoch = execution.requestEpoch(id)
            assertTrue(scheduler.backgroundStarted(execution))
            assertTrue(scheduler.personStarted(execution))
            assertTrue(submitted.isEmpty())
            assertEquals(epoch + 2, execution.requestEpoch(id))
            assertTrue(execution.finishIfUnchanged(id, epoch + 2))
            assertTrue(scheduler.backgroundStarted(execution))
            assertEquals(listOf(DownloadJobScheduler.JOB_ID), submitted)
        }
    }

    @Test
    fun backgroundStartsReuseTheJobWithItsActualNetworkRule() = runBlocking {
        val execution = DownloadExecution()
        val starts = DownloadJobStarts(this, execution)
        val id = DownloadJobScheduler.JOB_ID
        starts.start(id, { awaitCancellation() }, unmeteredOnly = false) { error("Stopped") }
        val submitted = mutableListOf<Boolean>()
        val scheduler = DownloadJobScheduler(34, {}) { _, _, strict ->
            submitted += strict
            true
        }
        try {
            assertTrue(scheduler.backgroundStarted(execution, unmeteredOnly = false))
            assertTrue(submitted.isEmpty())
            assertTrue(scheduler.backgroundStarted(execution, unmeteredOnly = true))
            assertEquals(listOf(true), submitted)
        } finally {
            starts.stop(id)
        }
    }

    @Test
    fun anotherRequestReusesTheRunningJobAndStillCancelsOtherPendingJobs() {
        for (shown in listOf(false, true)) {
            val execution = DownloadExecution()
            execution.shown(shown)
            val held = if (shown) DownloadJobScheduler.PERSON_ID else DownloadJobScheduler.JOB_ID
            val other = if (shown) listOf(DownloadJobScheduler.JOB_ID) else emptyList()
            execution.acquire(held)
            val cancelled = mutableListOf<Int>()
            val submitted = mutableListOf<Int>()
            val scheduler = DownloadJobScheduler(34, { cancelled += it }) { _, id, _ ->
                submitted += id
                true
            }
            assertTrue(scheduler.personStarted(execution))
            assertEquals(other + DownloadJobScheduler.CONTINUATION_ID, cancelled)
            assertTrue(submitted.isEmpty())
            assertTrue(scheduler.personStarted(execution, unmeteredOnly = false))
            assertEquals(listOf(held), submitted)
        }
    }

    @Test
    fun backgroundStartsUseExpeditedWorkWhenAvailableAndKeepTheNetworkOnFallback() {
        for (sdk in listOf(26, 30, 31, 33, 34, 37)) {
            val tries = mutableListOf<Transfer>()
            val scheduler = DownloadJobScheduler(sdk, {}) { kind, id, strict ->
                assertEquals(DownloadJobScheduler.JOB_ID, id)
                assertFalse(strict)
                tries += kind
                kind == Transfer.Regular
            }
            assertTrue(scheduler.backgroundStarted(DownloadExecution(), unmeteredOnly = false))
            val expected = if (sdk >= 31) listOf(Transfer.Expedited, Transfer.Regular) else listOf(Transfer.Regular)
            assertEquals(expected, tries)
        }
    }

    @Test
    fun aJobHoldAloneDoesNotPermitAUserInitiatedTransfer() {
        val execution = DownloadExecution()
        val tries = mutableListOf<Transfer>()
        val scheduler = DownloadJobScheduler(34, {}) { kind, id, strict ->
            assertTrue(strict)
            assertEquals(if (kind == Transfer.UserInitiated) DownloadJobScheduler.PERSON_ID else DownloadJobScheduler.JOB_ID, id)
            tries += kind
            true
        }
        execution.acquire(1)
        assertTrue(scheduler.personStarted(execution))
        execution.shown(true)
        assertTrue(scheduler.personStarted(execution))
        assertTrue(scheduler.backgroundStarted(execution))
        execution.release(1)
        assertEquals(listOf(Transfer.Expedited, Transfer.UserInitiated, Transfer.Expedited), tries)
    }

    @Test
    fun anEmptyQueueWithdrawsAnEarlierWarningFromAllActiveJobs() {
        val notices = JobNotices<Int>()
        notices.start(1, 1)
        val waiting = DownloadCounts(waiting = mapOf(DownloadWait.SignInNeeded to 1))
        notices.update(JobNotice(checkNotNull(jobNotice(waiting, null, false)), keepNotice(waiting)))
        assertTrue(notices.start(2, 2).keep)
        assertFalse(checkNotNull(notices.update(null)).keep)
        assertEquals(setOf(1, 2), notices.jobs.toSet())
        assertFalse(notices.end(1))
        assertTrue(notices.end(2))
    }

    @Test
    fun aFreshTransferReplacesOtherPendingJobsOnlyAfterAcceptance() {
        val cancelled = mutableSetOf<Int>()
        val background = DownloadJobScheduler.JOB_ID
        val continuation = DownloadJobScheduler.CONTINUATION_ID
        assertFalse(scheduleTransfer(Transfer.UserInitiated, { cancelled += it }) { false })
        assertTrue(cancelled.isEmpty())
        assertTrue(scheduleTransfer(Transfer.UserInitiated, { cancelled += it }) { true })
        assertEquals(setOf(background, continuation), cancelled)
        cancelled.clear()
        assertTrue(scheduleTransfer(Transfer.UserInitiated, { cancelled += it }) { it == Transfer.Expedited })
        assertEquals(setOf(continuation), cancelled)
    }

    @Test
    fun onlyActionableAndFailureNoticesSurviveTheLastJob() {
        assertFalse(keepNotice(DownloadCounts()))
        assertFalse(keepNotice(DownloadCounts(queued = 1)))
        assertFalse(keepNotice(DownloadCounts(queued = 1, failed = 1)))
        assertTrue(keepNotice(DownloadCounts(failed = 1)))
        assertTrue(keepNotice(DownloadCounts(queued = 1, waiting = mapOf(DownloadWait.SignInNeeded to 1))))
        assertFalse(keepNotice(DownloadCounts(queued = 1, waiting = mapOf(DownloadWait.SignInNeeded to 0))))
    }

    @Test
    fun aSecondJobSharesTheLatestNoticeUntilTheLastOneEnds() {
        val notices = JobNotices<Int>()
        assertEquals(preparingDownloads, notices.start(1, 1).content)
        val counts = DownloadCounts(queued = 2)
        val running = JobNotice(checkNotNull(jobNotice(counts, null, true)), keepNotice(counts))
        notices.update(running)
        assertEquals(running, notices.start(2, 2))
        assertFalse(notices.end(1))
        assertTrue(notices.end(2))
        assertEquals(preparingDownloads, notices.start(3, 3).content)
        val failed = DownloadCounts(failed = 1)
        notices.update(JobNotice(checkNotNull(jobNotice(failed, null, false)), keepNotice(failed)))
        assertFalse(notices.end(3))
    }

    @Test
    fun unsavedWorkRetriesWhileStorageAndEmptyQueuesWait() {
        val queued = DownloadCounts(1)
        assertTrue(retryDownloads(queued, null, false, DownloadQueueStop.StatusNotSaved))
        assertFalse(retryDownloads(DownloadCounts(), null, false, DownloadQueueStop.StatusNotSaved))
        assertFalse(retryDownloads(queued, null, false, DownloadQueueStop.StorageFull))
        assertFalse(retryDownloads(queued, null, false, DownloadQueueStop.StorageUnavailable))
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
