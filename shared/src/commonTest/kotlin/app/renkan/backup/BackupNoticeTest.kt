package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BackupNoticeTest {
    private val day = 86_400_000L
    private val old = BACKUP_GETS_OLD_AFTER_DAYS * day

    private fun schedule(lastSuccess: Long?, latest: CopyOutcome) =
        DailySchedule(7, notes = false, searches = false, Moment(0, ""), lastSuccess?.let { Moment(it, "") }, latest, unfinished = false)

    @Test
    fun aRecentCopyNeedsNoNotice() {
        assertNull(backupNotice(schedule(0, CopyOutcome.Saved), old - 1))
        assertNull(backupNotice(null, old * 10))
        assertNull(backupNotice(schedule(null, CopyOutcome.None), old * 10))
    }

    @Test
    fun theLastSuccessGetsOldAtTheThreshold() {
        assertEquals(BackupNotice.Old, backupNotice(schedule(0, CopyOutcome.Saved), old))
        assertEquals(BackupNotice.Old, backupNotice(schedule(0, CopyOutcome.CapacityUnavailable), old))
    }

    @Test
    fun aFailedLatestCopyIsNamedWhateverTheAge() {
        for (outcome in listOf(CopyOutcome.KeyUnavailable, CopyOutcome.TooLarge, CopyOutcome.Full, CopyOutcome.LostAccess, CopyOutcome.Invalid, CopyOutcome.Failed)) {
            assertEquals(BackupNotice.Failed, backupNotice(schedule(0, outcome), 1), outcome.name)
            assertEquals(BackupNotice.Failed, backupNotice(schedule(null, outcome), 1), outcome.name)
            assertEquals(BackupNotice.Failed, backupNotice(schedule(0, outcome), old), outcome.name)
        }
        for (outcome in listOf(CopyOutcome.None, CopyOutcome.Saved, CopyOutcome.CleanupIncomplete, CopyOutcome.Interrupted, CopyOutcome.CapacityUnavailable)) {
            assertNull(backupNotice(schedule(0, outcome), 1), outcome.name)
        }
    }

    @Test
    fun aCopyThatWaitedForOtherWorkKeepsTheFailureBeforeIt() {
        assertEquals(BackupNotice.Failed, backupNotice(schedule(0, CopyOutcome.CapacityUnavailable), 1, BackupNotice.Failed))
        assertNull(backupNotice(schedule(0, CopyOutcome.Saved), 1, BackupNotice.Failed))
        assertNull(backupNotice(schedule(0, CopyOutcome.Interrupted), 1, BackupNotice.Failed))
        assertNull(backupNotice(schedule(0, CopyOutcome.CapacityUnavailable), 1, BackupNotice.Old))
    }
}
