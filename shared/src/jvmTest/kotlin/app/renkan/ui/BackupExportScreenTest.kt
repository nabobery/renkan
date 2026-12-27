package app.renkan.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import app.renkan.backup.RecoverySecretText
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
        override fun dismiss() {
            calls += "dismiss"
            state.value = state.value.copy(step = ExportStep.Idle)
        }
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

    private val request = ExportRequest(ExportSource.Library, ExportTarget.Mihon, paths = true)
    private val review = ExportReview(request, titles = 1200, chapters = 15_000, titlesLeftOut = 3, searches = 0, searchesLeftOut = 0, datesAtRisk = 0)
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    private fun ComposeUiTest.click(label: String) {
        onNodeWithText(label).performScrollTo().performClick()
    }

    private fun ComposeUiTest.reviewLibrary(exports: FakeExports) {
        click("Include title and chapter paths")
        click("Review the export")
        assertEquals(request, exports.calls.last())
        exports.state.value = loaded.copy(step = ExportStep.Reviewed(review))
        waitForIdle()
        onNodeWithText("Save the file…").assertIsEnabled()
    }

    private fun ComposeUiTest.openBackups() {
        onNodeWithText("More").performClick()
        onNodeWithText("Backups").performClick()
    }

    private fun ComposeUiTest.openExport() {
        openBackups()
        click("Export a backup")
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
        reviewLibrary(exports)
        onNodeWithContentDescription("Back to backups").performClick()
        onNodeWithText("Scheduled backups").assertExists()
        click("Export a backup")
        onNodeWithTag(EXPORT_STATUS_TAG).assertTextEquals("Review the export again.")
        onNodeWithText("Include title and chapter paths").assertIsOff()
        click("Include title and chapter paths")
        onNodeWithText("Save the file…").assertDoesNotExist()
        onNodeWithText("Review the export").assertIsEnabled()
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
        val exports = FakeExports(loaded)
        setContent { BackupExportScreen(exports, onBack = {}) }
        reviewLibrary(exports)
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
    fun withdrawingConsentBeforeTheNextFrameBlocksSave() = runComposeUiTest {
        val exports = FakeExports(loaded)
        setContent { BackupExportScreen(exports, onBack = {}) }
        reviewLibrary(exports)
        val withdraw = onNodeWithText("Include title and chapter paths").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        val save = onNodeWithText("Save the file…").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        runOnIdle {
            withdraw()
            save()
        }
        onNodeWithText("Include title and chapter paths").assertIsOff()
        assertEquals(listOf<Any>("findSources", request), exports.calls)
    }

    @Test
    fun switchingTargetsAndBackRequiresAnotherReviewEvenWhenTheWarningWasDeclined() = runComposeUiTest {
        val exports = FakeExports(loaded)
        setContent { BackupExportScreen(exports, onBack = {}) }
        reviewLibrary(exports)
        click("Komikku 1.14.2")
        onNodeWithText("I understand").assertIsOff()
        onNodeWithText("Review the export").assertIsNotEnabled()
        onNodeWithText("Save the file…").assertDoesNotExist()
        click("Mihon 0.21.3")
        onNodeWithText("Save the file…").assertDoesNotExist()
        onNodeWithText("1,200 titles with 15,000 chapters.").assertDoesNotExist()
        click("Review the export")
        waitForIdle()
        assertEquals(listOf<Any>("findSources", request, "dismiss", request), exports.calls)
        onNodeWithText("Save the file…").assertDoesNotExist()
        runOnIdle {
            exports.state.value = loaded.copy(step = ExportStep.Reading)
            exports.state.value = loaded.copy(step = ExportStep.Reviewed(review.copy()))
        }
        waitForIdle()
        click("Save the file…")
        assertEquals(1, exports.calls.count { it == "save" })
    }

    @Test
    fun withdrawingAndRestoringAnAgreementCannotReviveAReview() = runComposeUiTest {
        val exports = FakeExports(loaded)
        setContent { BackupExportScreen(exports, onBack = {}) }
        reviewLibrary(exports)
        click("Include title and chapter paths")
        onNodeWithText("Review the export").assertIsNotEnabled()
        click("Include title and chapter paths")
        onNodeWithText("Save the file…").assertDoesNotExist()
        onNodeWithText("Review the export").assertIsEnabled()
        assertEquals(listOf<Any>("findSources", request), exports.calls)
    }

    @Test
    fun theKeyboardReachesTheGroupedChoicesAndReviewAtLargeType() = runDesktopComposeUiTest(width = 360, height = 640) {
        val exports = FakeExports(loaded)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                RenkanTheme(darkTheme = false) { BackupExportScreen(exports, onBack = {}) }
            }
        }
        fun tabTo(label: String) {
            onRoot().performKeyInput { pressKey(Key.Tab) }
            onNodeWithText(label).assertIsFocused().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        }
        fun enter() = onRoot().performKeyInput { pressKey(Key.Enter) }

        onNodeWithContentDescription("Back to backups").requestFocus()
        tabTo("Titles added from sources")
        tabTo("Collection 1, first imported yesterday")
        enter()
        tabTo("Mihon 0.21.3")
        tabTo("Komikku 1.14.2")
        enter()
        tabTo("Aidoku 0.9.1")
        tabTo("Include categories")
        tabTo("Include title and chapter paths")
        enter()
        tabTo("Include notes")
        tabTo("Include saved searches")
        enter()
        tabTo("I understand")
        enter()
        tabTo("Review the export")
        enter()
        val chosen = ExportRequest(collection, ExportTarget.Komikku, paths = true, searches = true, acknowledged = true)
        assertEquals(chosen, exports.calls.last())
        exports.state.value = loaded.copy(step = ExportStep.Reviewed(ExportReview(chosen, 1, 2, 0, 1, 2, 1)))
        waitForIdle()
        onAllNodes(polite).assertCountEquals(1)
        onNodeWithTag(EXPORT_STATUS_TAG).assertIsFocused().assertIsDisplayed()
        for (title in listOf("Export from", "For", "What the file holds", "Private information", "Before restoring", "Export review")) {
            onNode(isHeading() and hasText(title)).assertExists()
        }
        onNodeWithText("Collection 1 for Komikku 1.14.2").assertExists()
        onNodeWithText("Includes title and chapter paths, categories and saved searches.").assertExists()
        onNodeWithText("1 saved search.").assertExists()
        onNodeWithText("2 saved searches left out.").assertExists()
        onNodeWithText("Restoring the file can change the add dates of 1 title.").assertExists()
        tabTo("Save the file…")
        enter()
        assertEquals("save", exports.calls.last())
    }

    @Test
    fun readingCanBeCancelledBeforeAnyReviewIsAvailable() = runComposeUiTest {
        val exports = FakeExports(loaded.copy(step = ExportStep.Reading))
        setContent { BackupExportScreen(exports, onBack = {}) }
        onNodeWithTag(EXPORT_STATUS_TAG).assertTextEquals("Reading the library…")
        onNodeWithText("A file can't hold any title without its paths.").assertExists()
        onNodeWithText("Include title and chapter paths").assertIsNotEnabled()
        onNodeWithText("Save the file…").assertDoesNotExist()
        onNodeWithText("Cancel").assertIsDisplayed().performClick()
        assertEquals("cancel", exports.calls.last())
        exports.state.value = loaded
        waitForIdle()
        onNodeWithText("Cancel").assertDoesNotExist()
        onNodeWithText("Review the export").assertIsNotEnabled()
    }

    @Test
    fun workCanBeCancelledAndResultsAreShown() = runComposeUiTest {
        val request = ExportRequest(ExportSource.Library, ExportTarget.Komikku, paths = true, searches = true, acknowledged = true)
        val review = ExportReview(request, 1, 2, 0, searches = 1, searchesLeftOut = 2, datesAtRisk = 1)
        val exports = FakeExports(loaded.copy(step = ExportStep.Saving(review)))
        setContent { BackupExportScreen(exports, onBack = {}) }
        onNodeWithTag(EXPORT_STATUS_TAG).assertTextEquals("Saving and checking the file…")
        onNodeWithText("A file can't hold any title without its paths.").assertExists()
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
        val schedule = FakeSchedule()
        val folder = "private-folder/copies"
        val secret = RecoverySecretText("sample-recovery-secret")
        schedule.state.value = ScheduleState(loaded = true, folder = folder, recoverySecret = secret)
        setContent { RenkanApp(darkTheme = false, schedule = schedule, exports = exports) }
        openBackups()
        onNodeWithText("Folder: $folder").assertExists()
        onNodeWithText(secret.text).assertExists()
        click("Export a backup")
        onNodeWithTag(EXPORT_STATUS_TAG).assertTextEquals(
            "Renkan replaces only an earlier backup of this kind. The file you chose was left alone. Choose another name.",
        )
        onNodeWithText("Dismiss").performScrollTo().assertIsEnabled()
        for (step in listOf(exports.state.value.step, ExportStep.Saved(review))) {
            exports.state.value = loaded.copy(step = step)
            waitForIdle()
            onAllNodes(polite).assertCountEquals(1)
            onNodeWithText(folder, substring = true).assertDoesNotExist()
            onNodeWithText(secret.text, substring = true).assertDoesNotExist()
            onNode(isHeading() and hasText("Export result")).assertExists()
        }
    }
}
