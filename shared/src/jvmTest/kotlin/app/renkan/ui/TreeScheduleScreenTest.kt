package app.renkan.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.backup.CopyLimit
import app.renkan.backup.CopyOutcome
import app.renkan.backup.DailySchedule
import app.renkan.backup.FoundCopy
import app.renkan.backup.ManualCleanup
import app.renkan.backup.Moment
import app.renkan.backup.RecoveryState
import app.renkan.backup.ScheduleCopies
import app.renkan.backup.ScheduleControl
import app.renkan.backup.ScheduleProblem
import app.renkan.backup.ScheduleState
import app.renkan.backup.ScheduledBackups
import app.renkan.backup.UnfinishedCopy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** The screen as a device shows it that offers none of the optional controls and can't remove old copies itself. */
@OptIn(ExperimentalTestApi::class)
class TreeScheduleScreenTest {
    private class OnlyCoreControls(val fake: BackupExportScreenTest.FakeSchedule = BackupExportScreenTest.FakeSchedule()) : ScheduledBackups by fake {
        override val offered = emptySet<ScheduleControl>()
        override val state = fake.state
        var picks = 0
        override fun chooseFolder() { picks++ }
        var calls = 0
        val recovered = mutableListOf<FoundCopy>()
        override fun recover(copy: FoundCopy) { recovered += copy }
        override fun pause() { calls++ }
        override fun changeFolder() { calls++ }
        override fun backUpNow() { calls++ }
        val forgotten = mutableListOf<UnfinishedCopy>()
        override fun forgetUnfinished(copy: UnfinishedCopy) { forgotten += copy }
        var kept = 0
        override fun keepChecking() { kept++ }
    }

    private val backups = OnlyCoreControls()
    private val daily = DailySchedule(7, notes = false, searches = false, Moment(3, "tomorrow"), Moment(1, "Monday"), CopyOutcome.Saved, unfinished = false)
    private val running = ScheduleState(loaded = true, scheduled = true, folder = "Documents/Backups", schedule = daily, manualCleanup = ManualCleanup.Normal)
    private val reminder = "Renkan never deletes copies in this folder. Remove older ones by hand."
    private val unchecked = "Renkan couldn't check how many files this folder holds."
    private val guidance = "To make room, use your file manager to move older copies from this schedule to another folder, or delete them. " +
        "Keep at least the newest 7 here."

    @Test
    fun controlsTheDeviceDoesNotOfferAreNotShown() = runComposeUiTest {
        backups.state.value = running
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Turn off").performScrollTo().assertIsEnabled()
        onNodeWithText("Change target").assertExists()
        onNodeWithText(reminder).performScrollTo().assertIsDisplayed()
        for (label in listOf("Back up now", "Pause", "Resume", "Change folder")) onNodeWithText(label).assertDoesNotExist()
        onNodeWithText("Back up now", substring = true).assertDoesNotExist()
        onNodeWithText("Pausing keeps", substring = true).assertDoesNotExist()
        onNodeWithText("Changing the folder", substring = true).assertDoesNotExist()
        assertEquals(0, backups.calls)
    }

    @Test
    fun outcomesPointOnlyAtControlsThatAreShown() = runComposeUiTest {
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.KeyUnavailable))
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Renkan tries again while it's open", substring = true).assertExists()
        onNodeWithText("Back up now", substring = true).assertDoesNotExist()
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.LostAccess))
        waitForIdle()
        onNodeWithText("Turn the schedule off, then set it up again with a folder.", substring = true).assertExists()
        onNodeWithText("Change folder", substring = true).assertDoesNotExist()
    }

    @Test
    fun aFolderOrKeyReadAsMissingSaysWhatToDoAndKeepsTheLastSave() = runComposeUiTest {
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.FolderGone))
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("The backup folder no longer exists", substring = true).assertExists()
        onNodeWithText("set it up again with another folder.", substring = true).assertExists()
        onNodeWithText("Last saved and verified Monday.").assertExists()
        onNodeWithText("Change folder", substring = true).assertDoesNotExist()
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.KeyLost))
        waitForIdle()
        onNodeWithText("This schedule's key is gone from the device's secret store", substring = true).assertExists()
        onNodeWithText("Turn the schedule off, then set it up again.", substring = true).assertExists()
        onNodeWithText("Last saved and verified Monday.").assertExists()
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.FolderUnsupported))
        waitForIdle()
        onNodeWithText("on this device's own storage, on Android 11 or later.", substring = true).assertExists()
        backups.state.value = ScheduleState(loaded = true, folder = "A folder from another app", manualCleanup = ManualCleanup.Unknown, problem = ScheduleProblem.FolderUnsupported)
        waitForIdle()
        onNodeWithText("That folder's storage can't say how much space is free", substring = true).assertExists()
    }

    @Test
    fun anUnfinishedCopyInAFolderOrUnderAKeyReadAsMissingIsKeptUntilCheckedOrForgotten() = runComposeUiTest {
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.FolderGone, unfinished = true))
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Renkan can't find the backup folder", substring = true).assertExists()
        onNodeWithText("The unfinished copy there is kept", substring = true).assertExists()
        onNodeWithText("Turning off asks before it forgets that copy.", substring = true).assertExists()
        onNodeWithText("Turn the schedule off", substring = true).assertDoesNotExist()
        onNodeWithText("An unfinished copy is checked before the next one.").assertDoesNotExist()
        onNodeWithText("Last saved and verified Monday.").assertExists()
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.KeyLost, unfinished = true))
        waitForIdle()
        onNodeWithText("This schedule's key is gone from the device's secret store", substring = true).assertExists()
        onNodeWithText("The unfinished copy is kept", substring = true).assertExists()
        onNodeWithText("Turning off asks before it forgets that copy.", substring = true).assertExists()
        onNodeWithText("Turn the schedule off", substring = true).assertDoesNotExist()
        // An answer refused while a copy is checked says only that.
        backups.state.value = backups.state.value.copy(problem = ScheduleProblem.CopyUnfinished)
        waitForIdle()
        onNodeWithText("A copy is still being checked. Try again later.").assertExists()
        onNodeWithText("The schedule stays on until Renkan can check the unfinished copy.").assertDoesNotExist()
    }

    @Test
    fun turningOffAnUnfinishedCopyAsksAndKeepingItIsTheDefault() = runComposeUiTest {
        val copy = UnfinishedCopy(incomplete = true, encrypted = true, attempt = "schedule/attempt")
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.FolderGone, unfinished = true, encrypted = true), forgetUnfinished = copy)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText(FORGET_UNFINISHED_TITLE).assertIsDisplayed()
        onNodeWithText("Turn off backups and stop checking this copy?").assertIsDisplayed()
        onNodeWithText(
            "Renkan will stop scheduled backups and forget the unfinished copy. Files in the folder stay where they are. " +
                "The unfinished file may be incomplete.",
        ).assertIsDisplayed()
        onNodeWithText(
            "This device will also forget the schedule's key. Earlier copies open only with the recovery secret you saved at setup.",
        ).assertIsDisplayed()
        onNodeWithText("Restore folder access").assertDoesNotExist()
        onNodeWithText("Keep checking").assertIsDisplayed().performClick()
        assertEquals(1, backups.kept)
        assertEquals(emptyList(), backups.forgotten)
        onNodeWithText("Turn off and forget it").assertIsDisplayed().performClick()
        assertEquals(listOf(copy), backups.forgotten)
        assertEquals(0, backups.calls)
    }

    @Test
    fun cleanupLeftAfterAVerifiedCopyAsksWithoutCallingTheCopyIncompleteOrPromisingRemoval() = runComposeUiTest {
        val copy = UnfinishedCopy(incomplete = false, encrypted = false, attempt = "schedule/cleanup")
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.KeyUnavailable, unfinished = true), forgetUnfinished = copy)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Turn off backups before the check finishes?").assertIsDisplayed()
        onNodeWithText(
            "The latest copy was saved and checked. Renkan hadn't finished checking the older copies in this folder. " +
                "It never deletes them, so every file stays where it is.",
        ).assertIsDisplayed()
        onNodeWithText("removing", substring = true).assertDoesNotExist()
        onNodeWithText("may be incomplete", substring = true).assertDoesNotExist()
        onNodeWithText(FORGET_UNFINISHED_TITLE).assertDoesNotExist()
        onNodeWithText("forget the schedule's key", substring = true).assertDoesNotExist()
        onNodeWithText("Turn off and forget it").assertDoesNotExist()
        onNodeWithText("Keep checking").assertIsDisplayed()
        onNode(hasText("Turn off") and hasAnyAncestor(isDialog())).assertIsDisplayed().performClick()
        assertEquals(listOf(copy), backups.forgotten)
    }

    @Test
    fun aCopyThatLostFolderAccessOffersTheSameFolderBeforeForgettingIt() = runComposeUiTest {
        val copy = UnfinishedCopy(incomplete = true, encrypted = false, attempt = "schedule/attempt")
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.LostAccess, unfinished = true), forgetUnfinished = copy)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText(FORGET_UNFINISHED_TITLE).assertIsDisplayed()
        onNodeWithText("Restore folder access before turning off the schedule.").assertDoesNotExist()
        onAllNodesWithText("Restore folder access").assertCountEquals(2)
        onNodeWithTag(FORGET_UNFINISHED_FIX_TAG).assertIsDisplayed().performClick()
        assertEquals(1, backups.picks)
        assertEquals(1, backups.kept)
        assertEquals(emptyList(), backups.forgotten)
        assertEquals(0, backups.calls)
    }

    @Test
    fun aFolderThatCouldNotBeListedIsNeverShownAsHavingRoom() = runComposeUiTest {
        backups.state.value = ScheduleState(loaded = true, folder = "Documents/Backups", manualCleanup = ManualCleanup.Unknown)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("$unchecked It checks again before each copy.").performScrollTo().assertIsDisplayed()
        onNodeWithText("I understand").performScrollTo().performClick()
        onNodeWithText("Back up daily").performScrollTo().assertIsEnabled()

        backups.state.value = running.copy(manualCleanup = ManualCleanup.Unknown)
        waitForIdle()
        onNodeWithText(unchecked).performScrollTo().assertIsDisplayed()
        onNodeWithText("The latest copy was saved and checked.").assertExists()
        onNodeWithText("Last saved and verified Monday.").assertExists()
        onNodeWithText(guidance).assertDoesNotExist()
    }

    @Test
    fun aFolderLimitStaysDistinctFromALibraryTooLargeAfterTheFolderClears() = runComposeUiTest {
        val folderFull = daily.copy(latest = CopyOutcome.TooLarge, limit = CopyLimit.FolderFiles)
        backups.state.value = running.copy(schedule = folderFull)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("The latest copy wasn't saved because this folder had too many files.").performScrollTo().assertIsDisplayed()
        onNodeWithText(CopyOutcome.TooLarge.text()).assertDoesNotExist()
        onNodeWithText(guidance).assertExists()
        onNodeWithText("Last saved and verified Monday.").assertExists()

        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.TooLarge, limit = CopyLimit.CopySize))
        waitForIdle()
        onNodeWithText(CopyOutcome.TooLarge.text()).assertExists()
        onNodeWithText("this folder had too many files", substring = true).assertDoesNotExist()
        onNodeWithText(guidance).assertDoesNotExist()
    }

    @Test
    fun aRecordedCauseWinsOverTheFolderRoomShownToday() = runComposeUiTest {
        val blocked = "Renkan can't save another copy in this folder because it has too many files. " +
            "The last verified copy was saved Monday. $guidance"
        backups.state.value = running.copy(manualCleanup = ManualCleanup.Blocked, schedule = daily.copy(latest = CopyOutcome.TooLarge, limit = CopyLimit.CopySize))
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText(CopyOutcome.TooLarge.text()).performScrollTo().assertIsDisplayed()
        onNodeWithText("The latest copy wasn't saved.").assertDoesNotExist()
        onNodeWithText(blocked).assertExists()
        onNodeWithText(guidance).assertDoesNotExist()
        onNodeWithText("Last saved and verified Monday.").assertExists()

        backups.state.value = running.copy(manualCleanup = ManualCleanup.Blocked, schedule = daily.copy(latest = CopyOutcome.TooLarge, limit = CopyLimit.FolderFiles))
        waitForIdle()
        onNodeWithText("The latest copy wasn't saved because this folder had too many files.").assertExists()
        onNodeWithText(CopyOutcome.TooLarge.text()).assertDoesNotExist()
        onNodeWithText(blocked).assertExists()

        backups.state.value = running.copy(manualCleanup = ManualCleanup.Blocked, schedule = daily.copy(latest = CopyOutcome.TooLarge))
        waitForIdle()
        onNodeWithText("The latest copy wasn't saved.").assertExists()
        onNodeWithText(CopyOutcome.TooLarge.text()).assertDoesNotExist()
        onNodeWithText("Last saved and verified Monday.").assertExists()
    }

    @Test
    fun copiesBeyondTheTargetAreShownApartFromTheLastSave() = runComposeUiTest {
        backups.state.value = running.copy(schedule = daily.copy(beyondTarget = true))
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("The latest copy was saved and checked.").assertExists()
        onNodeWithText("This folder holds more of this schedule's copies than the target.").performScrollTo().assertIsDisplayed()
        onNodeWithText(guidance).assertExists()
        backups.state.value = running.copy(schedule = daily.copy(beyondTarget = false))
        waitForIdle()
        onNodeWithText("more of this schedule's copies", substring = true).assertDoesNotExist()
        onNodeWithText(guidance).assertDoesNotExist()
    }

    @Test
    fun aLaterSearchThatLooksTheSameRecoversItsOwnCopy() = runComposeUiTest {
        fun search(offer: Long) = RecoveryState.Found(listOf(ScheduleCopies(FoundCopy("s", 4, Moment(4, "Monday")), null)), emptyMap(), offer = offer)
        backups.state.value = ScheduleState(loaded = true, recovery = search(1))
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Recover the copy from Monday").performScrollTo().assertExists()
        val later = search(2)
        backups.state.value = backups.state.value.copy(recovery = RecoveryState.Checking)
        backups.state.value = backups.state.value.copy(recovery = later)
        onNodeWithText("Recover the copy from Monday").performScrollTo().performClick()
        assertSame(later.schedules.single().newest, backups.recovered.single())
    }
}
