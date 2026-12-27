package app.renkan.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.backup.AIDOKU_RESTORE_WARNING
import app.renkan.backup.BackupExports
import app.renkan.backup.EXPORT_CATEGORIES_NOTE
import app.renkan.backup.EXPORT_NOTES_WARNING
import app.renkan.backup.EXPORT_PATHS_WARNING
import app.renkan.backup.EXPORT_SEARCHES_WARNING
import app.renkan.backup.ExportProblem
import app.renkan.backup.ExportRequest
import app.renkan.backup.ExportReview
import app.renkan.backup.ExportSource
import app.renkan.backup.ExportState
import app.renkan.backup.ExportStep
import app.renkan.backup.ExportTarget
import app.renkan.backup.FoundCopy
import app.renkan.backup.KOMIKKU_FRESH_LIBRARY_WARNING
import app.renkan.backup.Moment
import app.renkan.backup.ScheduleState
import app.renkan.backup.ScheduledBackups
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalTestApi::class)
class BackupExportScreenTest {
    internal class FakeExports(initial: ExportState) : BackupExports {
        override val state = MutableStateFlow(initial)
        override fun chapterLimit(target: ExportTarget) = if (target == ExportTarget.Aidoku) 200_000 else 20_000
        val calls = mutableListOf<Any>()
        override fun findSources() { calls += "findSources" }
        override fun review(request: ExportRequest) { calls += request }
        override fun save() { calls += "save" }
        override fun cancel() { calls += "cancel" }
        override fun dismiss() { calls += "dismiss" }
    }

    internal class FakeSchedule : ScheduledBackups {
        override val state = MutableStateFlow(ScheduleState(loaded = true))
        override val rowLimit = 50_000
        override fun chooseFolder() = Unit
        override fun turnOn(kept: Int, notes: Boolean, searches: Boolean, acknowledged: Boolean, encrypted: Boolean) = Unit
        override fun secretSaved() = Unit
        override fun unlockCopies(secret: String) = Unit
        override fun keep(kept: Int) = Unit
        override fun turnOff() = Unit
        override fun pause() = Unit
        override fun resume() = Unit
        override fun changeFolder() = Unit
        override fun backUpNow() = Unit
        override fun foreground() = Unit
        override fun findCopies() = Unit
        override fun recover(copy: FoundCopy) = Unit
        override fun dismissRecovery() = Unit
    }

    private val collection = ExportSource.Collection(1, Moment(5, "yesterday"))
    private val loaded = ExportState(loaded = true, sources = listOf(ExportSource.Library, collection))

    private fun ComposeUiTest.openExport() {
        onNodeWithText("More").performClick()
        onNodeWithText("Backups").performClick()
        onNodeWithText("Export a backup").performScrollTo().performClick()
    }

    @Test
    fun restoringExportWithoutItsControllerReturnsToLibrary() = runComposeUiTest {
        val schedule = FakeSchedule()
        val exports = FakeExports(loaded)
        var attached by mutableStateOf(true)
        var available by mutableStateOf(true)
        setContent {
            val saved = rememberSaveableStateHolder()
            if (attached) saved.SaveableStateProvider("app") {
                RenkanApp(schedule = schedule, exports = exports.takeIf { available })
            }
        }
        openExport()
        onNodeWithContentDescription("Back to backups").assertExists()
        attached = false
        waitForIdle()
        attached = true
        onNodeWithContentDescription("Back to backups").assertExists()
        attached = false
        waitForIdle()
        available = false
        attached = true
        onNodeWithText("Your library is empty").assertExists()
        available = true
        onNodeWithText("Your library is empty").assertExists()
    }

    @Test
    fun theBackupsScreenOpensTheExportAndBackReturnsToIt() = runComposeUiTest {
        val exports = FakeExports(loaded)
        setContent { RenkanApp(darkTheme = false, schedule = FakeSchedule(), exports = exports) }
        openExport()
        onNodeWithText("A file for Mihon 0.21.3 holds up to 20,000 chapters. A larger library is refused before anything is written.").performScrollTo().assertExists()
        assertEquals(listOf<Any>("findSources"), exports.calls)
        onNodeWithContentDescription("Back to backups").performClick()
        onNodeWithText("Export a backup").performScrollTo().assertExists()
    }

    @Test
    fun everyAgreementStartsOffAndShowsTheExactWarnings() = runComposeUiTest {
        val exports = FakeExports(loaded)
        setContent { BackupExportScreen(exports, onBack = {}) }
        onNodeWithText(EXPORT_PATHS_WARNING).performScrollTo().assertExists()
        onNodeWithText(EXPORT_NOTES_WARNING).performScrollTo().assertExists()
        onNodeWithText(EXPORT_CATEGORIES_NOTE).performScrollTo().assertExists()
        onNodeWithText(EXPORT_SEARCHES_WARNING).assertDoesNotExist()
        onNodeWithText(KOMIKKU_FRESH_LIBRARY_WARNING).assertDoesNotExist()
        val review = onNodeWithText("Review the export")
        review.performScrollTo().assertIsNotEnabled()
        onNodeWithText("Include title and chapter paths").performScrollTo().performClick()
        review.performScrollTo().assertIsEnabled().performClick()
        assertEquals(ExportRequest(ExportSource.Library, ExportTarget.Mihon, paths = true), exports.calls.last())

        onNodeWithText("Komikku 1.14.2").performScrollTo().performClick()
        onNodeWithText(KOMIKKU_FRESH_LIBRARY_WARNING).performScrollTo().assertExists()
        onNodeWithText(EXPORT_SEARCHES_WARNING).performScrollTo().assertExists()
        review.performScrollTo().assertIsNotEnabled()
        onNodeWithText("Include saved searches").performScrollTo().performClick()
        onNodeWithText("Include notes").performScrollTo().performClick()
        onNodeWithText("I understand").performScrollTo().performClick()
        onNodeWithText("Collection 1, first imported yesterday").performScrollTo().performClick()
        review.performScrollTo().assertIsEnabled().performClick()
        assertEquals(
            ExportRequest(collection, ExportTarget.Komikku, paths = true, notes = true, searches = true, acknowledged = true),
            exports.calls.last(),
        )

        onNodeWithText("Mihon 0.21.3").performScrollTo().performClick()
        review.performScrollTo().performClick()
        assertEquals(ExportRequest(collection, ExportTarget.Mihon, paths = true, notes = true), exports.calls.last())

        onNodeWithText("Aidoku 0.9.1").performScrollTo().performClick()
        onNodeWithText("A file for Aidoku 0.9.1 holds up to 200,000 chapters. A larger library is refused before anything is written.").performScrollTo().assertExists()
        onNodeWithText(AIDOKU_RESTORE_WARNING).performScrollTo().assertExists()
        onNodeWithText(EXPORT_NOTES_WARNING).assertDoesNotExist()
        onNodeWithText(EXPORT_SEARCHES_WARNING).assertDoesNotExist()
        onNodeWithText("Include notes").assertDoesNotExist()
        onNodeWithText("Include saved searches").assertDoesNotExist()
        review.performScrollTo().assertIsNotEnabled()
        onNodeWithText("I understand").performScrollTo().performClick()
        review.performScrollTo().assertIsEnabled().performClick()
        assertEquals(ExportRequest(collection, ExportTarget.Aidoku, paths = true, acknowledged = true), exports.calls.last())
    }

    @Test
    fun onlyTheReviewOfTheCurrentChoicesCanBeSaved() = runComposeUiTest {
        val request = ExportRequest(ExportSource.Library, ExportTarget.Mihon, paths = true)
        val review = ExportReview(request, titles = 1200, chapters = 15_000, titlesLeftOut = 3, searches = 0, searchesLeftOut = 0, datesAtRisk = 0)
        val exports = FakeExports(loaded.copy(step = ExportStep.Reviewed(review)))
        setContent { BackupExportScreen(exports, onBack = {}) }
        onNodeWithText("Include title and chapter paths").performScrollTo().performClick()
        onNodeWithText("1,200 titles with 15,000 chapters.").performScrollTo().assertExists()
        onNodeWithText("3 titles left out: removed, hidden, or not safe to write for Mihon 0.21.3.").performScrollTo().assertExists()
        onNodeWithText("Save the file…").performScrollTo().performClick()
        assertEquals("save", exports.calls.last())

        onNodeWithText("Include categories").performScrollTo().performClick()
        onNodeWithText("Save the file…").assertDoesNotExist()
        onNodeWithTag(EXPORT_STATUS_TAG).assertTextEquals("The choices changed after the review. Review the export again.")
        onNodeWithText("Review the export").performScrollTo().assertIsEnabled()
    }

    @Test
    fun workCanBeCancelledAndResultsAreShown() = runComposeUiTest {
        val request = ExportRequest(ExportSource.Library, ExportTarget.Komikku, paths = true, searches = true, acknowledged = true)
        val review = ExportReview(request, 1, 2, 0, searches = 1, searchesLeftOut = 2, datesAtRisk = 1)
        val exports = FakeExports(loaded.copy(step = ExportStep.Saving(review)))
        setContent { BackupExportScreen(exports, onBack = {}) }
        onNodeWithTag(EXPORT_STATUS_TAG).assertTextEquals("Saving and checking the file…")
        onNodeWithText("Review the export").assertDoesNotExist()
        for (choice in listOf("Include categories", "Include title and chapter paths", "Include notes", "Komikku 1.14.2")) {
            onNodeWithText(choice).performScrollTo().assertIsNotEnabled()
        }
        onNodeWithText("Cancel").performScrollTo().performClick()
        assertEquals("cancel", exports.calls.last())

        exports.state.value = loaded.copy(step = ExportStep.Refused(ExportProblem.TooLarge))
        waitForIdle()
        onNodeWithTag(EXPORT_STATUS_TAG).assertTextEquals("The library is larger than an export can hold on this device. Nothing was written.")
        onNodeWithText("Dismiss").performScrollTo().performClick()
        assertEquals("dismiss", exports.calls.last())
        val agreements = listOf("Include title and chapter paths", "Include notes", "Include saved searches", "I understand")
        onNodeWithText("Komikku 1.14.2").performScrollTo().performClick()
        for (agreement in agreements) onNodeWithText(agreement).performScrollTo().performClick().assertIsOn()
        onNodeWithText("Review the export").performScrollTo().assertIsEnabled()

        exports.state.value = loaded.copy(step = ExportStep.Saved(review))
        waitForIdle()
        onNodeWithTag(EXPORT_STATUS_TAG).assertTextEquals("The file was saved and checked.")
        assertTrue(exports.calls.none { it is ExportRequest })
        // The saved file stays described, and the next export asks for every agreement again.
        onNodeWithText("1 title with 2 chapters.").performScrollTo().assertExists()
        onNodeWithText("A file can't hold any title without its paths.").assertDoesNotExist()
        for (agreement in agreements) onNodeWithText(agreement).performScrollTo().assertIsOff()
        onNodeWithText("Review the export").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun aNameTakenByAnotherKindOfFileIsExplainedWithoutNamingIt() = runComposeUiTest {
        val exports = FakeExports(loaded.copy(step = ExportStep.Refused(ExportProblem.NotABackup)))
        setContent { BackupExportScreen(exports, onBack = {}) }
        onNodeWithTag(EXPORT_STATUS_TAG).assertTextEquals(
            "Renkan replaces only an earlier backup of this kind. The file you chose was left alone. Choose another name.",
        )
        onNodeWithText("Dismiss").performScrollTo().assertIsEnabled()
    }
}
