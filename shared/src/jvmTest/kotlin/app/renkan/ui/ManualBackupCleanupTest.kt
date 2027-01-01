package app.renkan.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.backup.CopyOutcome
import app.renkan.backup.DailySchedule
import app.renkan.backup.ManualCleanup
import app.renkan.backup.Moment
import app.renkan.backup.ScheduleProblem
import app.renkan.backup.ScheduleState
import app.renkan.backup.backupNotice
import kotlin.test.Test
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class ManualBackupCleanupTest {
    private val backups = BackupExportScreenTest.FakeSchedule()
    private val daily = DailySchedule(7, notes = false, searches = false, Moment(3, "tomorrow"), Moment(1, "Monday"), CopyOutcome.Saved, unfinished = false)
    private val running = ScheduleState(loaded = true, scheduled = true, folder = "Backups", schedule = daily)
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private fun keepsEveryCopy(newest: String) =
        "Renkan keeps every copy it saves in this folder and never deletes one. Remove older copies by hand, and keep $newest."
    private val reminder = "Renkan never deletes copies in this folder. Remove older ones by hand."
    private val makeRoom = "To make room, use your file manager to move older copies from this schedule to another folder, or delete them."
    private val guidance = "$makeRoom Keep at least the newest 7 here."
    private val nearLimit = "This folder is almost at Renkan's file limit, so later copies may not be saved. $guidance"
    private val blocked = "Renkan can't save another copy in this folder because it has too many files. " +
        "The last verified copy was saved Monday. $guidance"
    private val setupBlocked = "Renkan can't save another backup in this folder because it has too many files."
    private val keptOlder = "Older copies stay in this folder."

    @Test
    fun setupExplainsManualCleanupBeforeAndAfterChoosingAFolder() = runComposeUiTest {
        backups.state.value = ScheduleState(loaded = true, manualCleanup = ManualCleanup.Normal)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Choose a folder").performScrollTo().assertIsDisplayed()
        onNodeWithText(keepsEveryCopy("at least the newest 7")).performScrollTo().assertIsDisplayed()
        backups.state.value = backups.state.value.copy(folder = "Backups", manualCleanup = ManualCleanup.Blocked)
        waitForIdle()
        onNodeWithText("Choose another folder").assertExists()
        onAllNodesWithText("never deletes", substring = true).assertCountEquals(1)
        onNodeWithText("$setupBlocked Choose a folder with fewer files.").performScrollTo().assertIsDisplayed().assert(polite)
        backups.state.value = backups.state.value.copy(problem = ScheduleProblem.NoFolder)
        waitForIdle()
        onNode(polite).assert(hasText("Choose a folder first."))
        backups.state.value = backups.state.value.copy(problem = null)
        waitForIdle()
        onNodeWithText("Target number of copies", substring = true).assertExists()
        onNodeWithText("I understand").performScrollTo().performClick()
        onNodeWithText("Back up daily").performScrollTo().assertIsNotEnabled()
        backups.state.value = backups.state.value.copy(manualCleanup = ManualCleanup.Normal)
        waitForIdle()
        onNodeWithText("Back up daily").assertIsEnabled()
    }

    @Test
    fun setupSaysHowManyOfTheNewestCopiesToKeepOnlyWhileTheCountIsValid() = runComposeUiTest {
        backups.state.value = ScheduleState(loaded = true, folder = "Backups", manualCleanup = ManualCleanup.Normal)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText(keepsEveryCopy("at least the newest 7")).performScrollTo().assertIsDisplayed()
        onNode(hasSetTextAction()).performScrollTo().performTextReplacement("3")
        waitForIdle()
        onNodeWithText(keepsEveryCopy("at least the newest 3")).assertExists()
        onNode(hasSetTextAction()).performTextReplacement("1")
        waitForIdle()
        onNodeWithText(keepsEveryCopy("the newest ones")).assertExists()
        onNodeWithText("newest 1", substring = true).assertDoesNotExist()
    }

    @Test
    fun aFolderWarningLeavesTheVerifiedSaveVisibleAndClearsWhenThereIsRoom() = runComposeUiTest {
        backups.state.value = running.copy(manualCleanup = ManualCleanup.NearLimit, schedule = daily.copy(latest = CopyOutcome.CleanupIncomplete))
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Last saved and verified Monday.").performScrollTo().assertIsDisplayed()
        onNodeWithText(nearLimit).performScrollTo().assertIsDisplayed()
        onNode(polite).assert(hasText(nearLimit))
        onNodeWithText("The latest copy was saved and checked. $keptOlder").assertExists()
        onNodeWithText(guidance).assertDoesNotExist()
        onNodeWithText("Renkan checks them again", substring = true).assertDoesNotExist()
        onNodeWithText("Keeps the newest", substring = true).assertDoesNotExist()
        onNodeWithText("Aim to keep 7 copies.").assertExists()
        onNodeWithText(OLD_FOLDER_COPIES).assertDoesNotExist()
        onNodeWithText("Change target").assertExists()

        backups.state.value = running.copy(manualCleanup = ManualCleanup.Blocked, schedule = daily.copy(latest = CopyOutcome.TooLarge))
        waitForIdle()
        onNodeWithText(nearLimit).assertDoesNotExist()
        onNodeWithText(blocked).performScrollTo().assertIsDisplayed()
        onNode(polite).assert(hasText(blocked))
        onNodeWithText(guidance).assertDoesNotExist()
        onNodeWithText("Last saved and verified Monday.").assertExists()
        onNodeWithText(CopyOutcome.TooLarge.text()).assertDoesNotExist()
        onNodeWithText("Back up now").assertIsEnabled()

        backups.state.value = running.copy(manualCleanup = ManualCleanup.Normal, schedule = daily.copy(lastSuccess = Moment(2, "Tuesday")))
        waitForIdle()
        onNodeWithText(blocked).assertDoesNotExist()
        onNodeWithText(nearLimit).assertDoesNotExist()
        onNodeWithText(guidance).assertDoesNotExist()
        onNodeWithText("Last saved and verified Tuesday.").assertExists()
        onNodeWithText("The latest copy was saved and checked.").assertExists()
        onNode(polite).assert(hasText("The latest copy was saved and checked."))
        onNodeWithText(reminder).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aFolderAtItsLimitKeepsWarningWithTheLastVerifiedCopysDate() = runComposeUiTest {
        backups.state.value = running.copy(manualCleanup = ManualCleanup.Blocked)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("The latest copy was saved and checked.").assertExists()
        onNodeWithText(blocked).performScrollTo().assertIsDisplayed()
        backups.state.value = running.copy(manualCleanup = ManualCleanup.Blocked, schedule = daily.copy(lastSuccess = null, kept = null))
        waitForIdle()
        onNodeWithText(
            "Renkan can't save another copy in this folder because it has too many files. " +
                "No verified copy has been saved in this folder yet. $makeRoom",
        ).performScrollTo().assertIsDisplayed()
        onNodeWithText("Keep at least the newest", substring = true).assertDoesNotExist()
    }

    @Test
    fun aVerifiedRunThatKeptOlderCopiesReadsAsSavedAndRaisesNoNotice() = runComposeUiTest {
        val kept = daily.copy(latest = CopyOutcome.CleanupIncomplete, beyondTarget = true)
        assertNull(backupNotice(kept, now = 2))
        backups.state.value = running.copy(manualCleanup = ManualCleanup.Normal, schedule = kept)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("The latest copy was saved and checked. $keptOlder").assertExists()
        onNodeWithText("Some files couldn't be removed.").assertDoesNotExist()
        onNodeWithText("This folder holds more of this schedule's copies than the target.").assertExists()
        onNodeWithText(guidance).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun aPersistentFolderWarningDoesNotSilenceANewFailure() = runComposeUiTest {
        backups.state.value = running.copy(manualCleanup = ManualCleanup.NearLimit)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNode(polite).assert(hasText(nearLimit))
        backups.state.value = backups.state.value.copy(schedule = daily.copy(latest = CopyOutcome.LostAccess))
        waitForIdle()
        onNode(polite).assert(hasText(nearLimit)).assert(hasText(CopyOutcome.LostAccess.text()))
    }

    @Test
    fun aSuccessfulSaveCanAlsoBringTheFolderCloseToItsLimit() = runComposeUiTest {
        backups.state.value = running.copy(manualCleanup = ManualCleanup.NearLimit)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("The latest copy was saved and checked.").assertExists()
        onNodeWithText(nearLimit).assertExists()
        onNodeWithText(blocked).assertDoesNotExist()
        onNodeWithText(keptOlder, substring = true).assertDoesNotExist()
    }

    @Test
    fun cleanupAloneDoesNotImplyASaveOrHideALibrarySizeFailure() = runComposeUiTest {
        val noSave = daily.copy(lastSuccess = null, latest = CopyOutcome.CleanupIncomplete)
        backups.state.value = running.copy(manualCleanup = ManualCleanup.Normal, schedule = noSave)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("No copy has been saved yet.").assertExists()
        onNodeWithText("Last saved and verified", substring = true).assertDoesNotExist()
        onNodeWithText(keptOlder).assertExists()
        onNodeWithText("saved and checked", substring = true).assertDoesNotExist()
        onNodeWithText(guidance).assertExists()
        onNodeWithText("Renkan checks them again", substring = true).assertDoesNotExist()
        backups.state.value = backups.state.value.copy(schedule = noSave.copy(latest = CopyOutcome.TooLarge))
        waitForIdle()
        onNodeWithText(CopyOutcome.TooLarge.text()).assertExists()
        onNodeWithText(setupBlocked, substring = true).assertDoesNotExist()
    }

    @Test
    fun desktopKeepsItsRetentionAndCleanupMessagesByDefault() = runComposeUiTest {
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Copies to keep", substring = true).assertExists()
        onNodeWithText("never deletes one", substring = true).assertDoesNotExist()
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.CleanupIncomplete))
        waitForIdle()
        onNodeWithText("Keeps the newest 7 copies.").assertExists()
        onNodeWithText("Last saved Monday.").assertExists()
        onNodeWithText("Renkan checks them again next time.", substring = true).assertExists()
        onNodeWithText(OLD_FOLDER_COPIES).assertExists()
        onNodeWithText("Change number to keep").assertExists()
        onNodeWithText(reminder).assertDoesNotExist()
    }
}
