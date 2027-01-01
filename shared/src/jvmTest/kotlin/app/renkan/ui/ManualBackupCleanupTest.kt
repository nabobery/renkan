package app.renkan.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.backup.CopyOutcome
import app.renkan.backup.DailySchedule
import app.renkan.backup.ManualCleanup
import app.renkan.backup.Moment
import app.renkan.backup.ScheduleProblem
import app.renkan.backup.ScheduleState
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class ManualBackupCleanupTest {
    private val backups = BackupExportScreenTest.FakeSchedule()
    private val daily = DailySchedule(7, notes = false, searches = false, Moment(3, "tomorrow"), Moment(1, "Monday"), CopyOutcome.Saved, unfinished = false)
    private val running = ScheduleState(loaded = true, scheduled = true, folder = "Backups", schedule = daily)
    private val limitation = "Renkan removes an older copy only after it moves the copy aside and checks it. Where this folder's storage can't move copies, you'll need to move older copies yourself."
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private val nearLimit = "This folder is close to Renkan's file limit."
    private val blocked = "Renkan can't save another backup in this folder because it has too many files."
    private val guidance = "Keep at least two verified copies from this schedule here. " +
        "Use your file manager to move only older copies from this schedule to another folder. If you're unsure, leave the files in place."

    @Test
    fun setupExplainsManualCleanupBeforeAndAfterChoosingAFolder() = runComposeUiTest {
        backups.state.value = ScheduleState(loaded = true, manualCleanup = ManualCleanup.Normal)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Choose a folder").performScrollTo().assertIsDisplayed()
        onNodeWithText(limitation).performScrollTo().assertIsDisplayed()
        backups.state.value = backups.state.value.copy(folder = "Backups", manualCleanup = ManualCleanup.Blocked)
        waitForIdle()
        onNodeWithText("Choose another folder").assertExists()
        onNodeWithText(limitation).assertExists()
        onNodeWithText("$blocked Choose a folder with fewer files.").performScrollTo().assertIsDisplayed().assert(polite)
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
    fun aFolderWarningLeavesTheVerifiedSaveVisibleAndClearsWhenThereIsRoom() = runComposeUiTest {
        backups.state.value = running.copy(manualCleanup = ManualCleanup.NearLimit, schedule = daily.copy(latest = CopyOutcome.CleanupIncomplete))
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Last saved and verified Monday.").performScrollTo().assertIsDisplayed()
        onNodeWithText(nearLimit).performScrollTo().assertIsDisplayed()
        onNode(polite).assert(hasText(nearLimit))
        onNodeWithText(guidance).performScrollTo().assertIsDisplayed()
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
        onNodeWithText(guidance).performScrollTo().assertIsDisplayed()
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
        onNodeWithText(limitation).assertExists()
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
        onNodeWithText("Some files couldn't be removed.").assertDoesNotExist()
    }

    @Test
    fun cleanupAloneDoesNotImplyASaveOrHideALibrarySizeFailure() = runComposeUiTest {
        val noSave = daily.copy(lastSuccess = null, latest = CopyOutcome.CleanupIncomplete)
        backups.state.value = running.copy(manualCleanup = ManualCleanup.Normal, schedule = noSave)
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("No copy has been saved yet.").assertExists()
        onNodeWithText("Last saved and verified", substring = true).assertDoesNotExist()
        onNodeWithText("Some files couldn't be removed.").assertExists()
        onNodeWithText(guidance).assertExists()
        onNodeWithText("Renkan checks them again", substring = true).assertDoesNotExist()
        backups.state.value = backups.state.value.copy(schedule = noSave.copy(latest = CopyOutcome.TooLarge))
        waitForIdle()
        onNodeWithText(CopyOutcome.TooLarge.text()).assertExists()
        onNodeWithText(blocked).assertDoesNotExist()
    }

    @Test
    fun desktopKeepsItsRetentionAndCleanupMessagesByDefault() = runComposeUiTest {
        setContent { ScheduledBackupsScreen(backups, onBack = {}) }
        onNodeWithText("Copies to keep", substring = true).assertExists()
        onNodeWithText(limitation).assertDoesNotExist()
        backups.state.value = running.copy(schedule = daily.copy(latest = CopyOutcome.CleanupIncomplete))
        waitForIdle()
        onNodeWithText("Keeps the newest 7 copies.").assertExists()
        onNodeWithText("Last saved Monday.").assertExists()
        onNodeWithText("Renkan checks them again next time.", substring = true).assertExists()
        onNodeWithText(OLD_FOLDER_COPIES).assertExists()
        onNodeWithText("Change number to keep").assertExists()
        onNodeWithText(limitation).assertDoesNotExist()
    }
}
