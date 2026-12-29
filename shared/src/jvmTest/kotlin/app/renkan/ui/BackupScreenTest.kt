package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.BackupEncoding
import app.renkan.backup.BackupEvidence
import app.renkan.backup.BackupGroup
import app.renkan.backup.BackupLoss
import app.renkan.backup.BackupPreview
import app.renkan.backup.BackupPreviews
import app.renkan.backup.BackupState
import app.renkan.backup.BlockReason
import app.renkan.backup.CategoryConflicts
import app.renkan.backup.DefaultGroups
import app.renkan.backup.GroupCount
import app.renkan.backup.LossReason
import app.renkan.backup.Omission
import app.renkan.backup.PreviewGroup
import app.renkan.backup.PreviewProblem
import app.renkan.backup.PreviewSelection
import app.renkan.backup.PreviewStep
import app.renkan.backup.PreviewWork
import app.renkan.backup.RecordCount
import app.renkan.backup.TitlePage
import app.renkan.backup.TitleRow
import app.renkan.backup.androidContents
import app.renkan.backup.category
import app.renkan.backup.chapter
import app.renkan.backup.decoded
import app.renkan.backup.previewOf
import app.renkan.backup.series
import app.renkan.backup.source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

/** Through [RenkanApp], so entering and leaving the screen are covered too. */
@OptIn(ExperimentalTestApi::class)
class BackupScreenTest {

    internal class FakeBackups(state: BackupState = BackupState.Idle()) : BackupPreviews {
        override val state = MutableStateFlow(state)
        val calls = mutableListOf<String>()
        override fun choose() { calls += "choose" }
        override fun readAs(app: AndroidBackupApp) { calls += "read as $app" }
        override fun select(result: Int, group: PreviewGroup, selected: Boolean) { calls += "select $result $group $selected" }
        override fun showPage(index: Int) { calls += "page $index" }
        override fun close() { calls += "close"; state.value = BackupState.Idle() }
        override fun current() = PreviewWork { close() }
    }

    private val none = RecordCount(0, 0, emptyMap())
    private val supported = setOf(PreviewGroup.Titles, PreviewGroup.Categories, PreviewGroup.Reading, PreviewGroup.History)

    private val shown = BackupPreview(
        evidence = BackupEvidence(BackupEncoding.VerifiedGzip, isSizeKnown = true),
        app = AndroidBackupApp.Mihon, hasEarlyRecords = false, selection = PreviewSelection(supported),
        groups = PreviewGroup.entries.map { group ->
            val count = when (group) {
                PreviewGroup.Titles -> RecordCount(5, 2, mapOf(Omission.Unclear to 3))
                PreviewGroup.Trackers -> RecordCount(7, 0, mapOf(Omission.Unsupported to 7))
                else -> none
            }
            GroupCount(group, count, group in supported)
        },
        chapters = none, titleFields = emptyMap(), chapterFields = emptyMap(), unnamedReferences = 0,
        nonmembers = none, blocked = mapOf(BlockReason.SameSeriesKey to 2, BlockReason.SavedFilter to 1), clashesInFile = CategoryConflicts(emptyList(), 0, 0),
        assignments = none, conflicts = CategoryConflicts(listOf("Earlier category"), visible = 1, hidden = 4),
        losses = listOf(BackupLoss(BackupGroup.Settings, "app", LossReason.NotImported, 1)), unusedFields = emptyList(),
        titles = TitlePage(0, listOf(TitleRow(0, "Earlier title", "Earlier source", 1, isMember = true), TitleRow(3, "Earlier title", null, 2, isMember = false)), visible = 101, hidden = 6, blocked = 2),
        unlistedSources = 0,
    )

    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    private fun ComposeUiTest.open(backups: FakeBackups) {
        setContent { RenkanApp(library = null, darkTheme = false, backups = backups) }
        onNodeWithText("Check a backup").performClick()
    }

    private fun ComposeUiTest.reach(text: String): SemanticsNodeInteraction {
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text, substring = true))
        return onNode(hasText(text, substring = true))
    }

    @Test
    fun withoutBackupsThereIsNoEntry() = runComposeUiTest {
        setContent { RenkanApp(library = null, darkTheme = false) }
        onAllNodesWithText("Check a backup").assertCountEquals(0)
    }

    @Test
    fun missingGroupsCountAsZeroAndEmptyGroupsKeepTheirSelection() = runComposeUiTest {
        val preview = shown.copy(groups = listOf(GroupCount(PreviewGroup.Categories, none, isSupported = true)))
        val backups = FakeBackups(BackupState.Shown(3, preview))
        open(backups)
        onNode(polite).assertTextContains("0 titles, reading progress of 0 chapters, 0 last-read times, 0 saved searches.", substring = true)
            .assertTextContains("A first import needs a title or category.", substring = true)
        reach("None in the file").assertIsOn().performClick()
        assertEquals(listOf("select 3 Categories false"), backups.calls)
    }

    @Test
    fun onlyCountsReachTheScreenForHiddenTitlesAndTheirSources() = runComposeUiTest {
        val preview = runBlocking {
            val contents = androidContents(decoded(AndroidBackupApp.Komikku) {
                category("private-category", 1) { varint(900, 1) }
                source(7, "private-source")
                series(7, "/private-path") { text(3, "private-title"); varint(17, 1) }
                series(0, "/private-file") { text(3, "Visible"); chapter("one") }
            })
            previewOf(contents, PreviewSelection(DefaultGroups), emptyList())
        }
        open(FakeBackups(BackupState.Shown(1, preview)))
        val list = onNode(hasScrollToNodeAction())
        val rows = list.fetchSemanticsNode().config[SemanticsProperties.CollectionInfo].rowCount
        for (index in 0 until rows) {
            list.performScrollToIndex(index)
            onAllNodesWithText("private-", substring = true, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithContentDescription("private-", substring = true, useUnmergedTree = true).assertCountEquals(0)
            onAllNodes(SemanticsMatcher("private state description") {
                it.config.getOrNull(SemanticsProperties.StateDescription)?.contains("private-") == true
            }, useUnmergedTree = true).assertCountEquals(0)
        }
        reach("1 hidden").assertTextContains("1 source that no listed title uses", substring = true)
        reach("Visible").assertTextContains("1 chapter", substring = true)
    }

    @Test
    fun aNewResultOffScreenTakesFocusEvenWhenTheWorkWasTooFastToShow() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        open(backups)
        reach("Next titles").requestFocus().assertIsFocused()
        onAllNodesWithText("What the file holds").assertCountEquals(0)
        backups.state.value = BackupState.Shown(2, shown)
        onNodeWithText("What the file holds").assertIsFocused().assertIsDisplayed()
    }

    @Test
    fun onlyTheOfferedAppsCanBeNamed() = runComposeUiTest {
        val backups = FakeBackups(BackupState.AppNeeded(setOf(AndroidBackupApp.Komikku)))
        open(backups)
        onAllNodesWithText("Mihon").assertCountEquals(0)
        onNodeWithText("Komikku").performClick()
        assertEquals(listOf("read as Komikku"), backups.calls)
    }

    @Test
    fun anUnsupportedFileIsAnnouncedWithoutItsWriterOrTheEarlierPreview() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        open(backups)
        reach("Earlier category").assertExists()
        // Present before its text changes, or a screen reader may not announce the change.
        onNode(polite).assertExists()

        backups.state.value = BackupState.Idle(PreviewProblem.UnsupportedFormat)
        onNode(polite).assertTextContains("Renkan can't check this kind of backup yet. Nothing was imported.")
        for (word in listOf("Earlier", "Aidoku", "Tachiyomi", "Mihon", "Komikku", "JSON", "property list")) {
            onAllNodesWithText(word, substring = true, ignoreCase = true, useUnmergedTree = true).assertCountEquals(0)
            onAllNodesWithContentDescription(word, substring = true, ignoreCase = true, useUnmergedTree = true).assertCountEquals(0)
        }
        onNodeWithText("Choose a file").assertIsEnabled().performClick()
        assertEquals(listOf("choose"), backups.calls)
    }

    @Test
    fun theSameAnnouncementServesEveryProblemAndStep() = runComposeUiTest {
        val backups = FakeBackups()
        open(backups)
        val states = PreviewProblem.entries.map { BackupState.Idle(it) } + PreviewStep.entries.map { BackupState.Working(it) } + BackupState.AppNeeded(AndroidBackupApp.entries.toSet())
        val texts = states.map { state ->
            backups.state.value = state
            waitForIdle()
            onNode(polite).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)!!.joinToString { it.text }
        }
        assertEquals(
            "The library changed after you reviewed this backup. Choose the file again to review it. Nothing was imported.",
            texts[PreviewProblem.LibraryChanged.ordinal],
        )
        assertEquals(texts.size, texts.filter { it.isNotBlank() }.toSet().size)
        assertTrue(texts.take(PreviewProblem.entries.size).all { it.endsWith("Nothing was imported.") })
    }

    @Test
    fun groupsAreCheckboxesThatSayWhatIsLeftOut() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        open(backups)
        onAllNodesWithText("Import", substring = false).assertCountEquals(0)
        onNode(polite).assertTextContains("Nothing was imported.", substring = true)
        val titles = reach("2 of 5").assertIsOn().assertHeightIsAtLeast(48.dp)
        titles.assertTextContains("3 unclear", substring = true)
        assertEquals(Role.Checkbox, titles.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        titles.performClick()
        backups.state.value = BackupState.Shown(1, shown.copy(selection = PreviewSelection(supported - PreviewGroup.Titles)))
        reach("2 of 5").assertIsOff().performClick()
        assertEquals(listOf("select 1 Titles false", "select 1 Titles true"), backups.calls)
    }

    @Test
    fun selectionLossesAreSeparateFromWarningsAboutRetainedValues() = runComposeUiTest {
        val preview = runBlocking {
            val contents = androidContents(decoded(AndroidBackupApp.Komikku) {
                source(7, "bad\u0000label")
                series(7, "a") {
                    varint(109, 0)
                    chapter("c") { text(3, "bad\u0000translation"); varint(6, -1) }
                }
            })
            previewOf(contents, PreviewSelection(DefaultGroups), emptyList())
        }
        open(FakeBackups(BackupState.Shown(1, preview)))
        reach("Chapters · 1 of 1 included").assertExists()
        reach("Title fields left out · 1").assertExists()
        reach("Chapter fields left out · 1").assertExists()
        reach("A warning can describe a value Renkan keeps").assertExists()
        reach("1 source reference without a reliable name").assertExists()
        onNodeWithText("Import").assertDoesNotExist()
    }

    private fun searchPreview(): BackupPreview {
        val groups = shown.groups.map {
            if (it.group == PreviewGroup.SavedSearches) GroupCount(it.group, RecordCount(1, 0, mapOf(Omission.Unstorable to 1)), true) else it
        }
        return shown.copy(groups = groups)
    }

    @Test
    fun aPressStartedOnOneResultCannotSelectSearchesOnAnother() = runComposeUiTest {
        val preview = searchPreview()
        val backups = FakeBackups(BackupState.Shown(7, preview))
        open(backups)
        reach("Saved searches").assertIsOff().performTouchInput { down(center) }
        backups.state.value = BackupState.Shown(8, preview)
        waitForIdle()
        onRoot().performTouchInput { up() }
        waitForIdle()
        assertEquals(emptyList(), backups.calls)
        reach("Saved searches").assertIsOff().performTouchInput { down(center); up() }
        waitForIdle()
        assertEquals(listOf("select 8 SavedSearches true"), backups.calls)
    }

    @Test
    fun savedSearchActionsKeepTheResultThatDisplayedThem() = runComposeUiTest {
        val preview = searchPreview()
        val backups = FakeBackups(BackupState.Shown(7, preview))
        open(backups)
        val searches = reach("Saved searches").assertIsOff().assertTextContains("private text", substring = true)
            .assertTextContains("cannot yet be viewed or used", substring = true).assertTextContains("0 of 1 included", substring = true)
        assertEquals(Role.Checkbox, searches.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        val toggle = searches.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        runOnIdle {
            backups.state.value = BackupState.Shown(8, preview)
            toggle()
        }
        waitForIdle()
        reach("Saved searches").assertIsOff()
        runOnIdle { toggle() }
        assertEquals(listOf("select 7 SavedSearches true", "select 7 SavedSearches true"), backups.calls)
        reach("Saved searches").assertIsOff().performClick()
        assertEquals(listOf("select 7 SavedSearches true", "select 7 SavedSearches true", "select 8 SavedSearches true"), backups.calls)
    }

    @Test
    fun whatRenkanCannotImportHasACountAndNoCheckbox() = runComposeUiTest {
        open(FakeBackups(BackupState.Shown(1, shown)))
        val trackers = reach("Tracker links").fetchSemanticsNode().config
        assertEquals(null, trackers.getOrNull(SemanticsProperties.ToggleableState))
        assertEquals(null, trackers.getOrNull(SemanticsProperties.Role))
        reach("7 in the file").assertTextContains("can't import", substring = true)
    }

    @Test
    fun repeatedTitlesStayApartAndPagesHaveNames() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        open(backups)
        reach("Titles 1–2 of 101").assertExists()
        onNodeWithText("Previous titles").assertIsNotEnabled()
        onNodeWithText("Next titles").performClick()
        assertEquals(listOf("page 1"), backups.calls)
        reach("6 hidden").assertExists()
        reach("Earlier source").assertExists()
        reach("Files on the other device").assertTextContains("not in its library", substring = true)
    }

    @Test
    fun aFileWithoutAChecksumSaysWhatCannotBeKnown() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        open(backups)
        onAllNodesWithText("checksum", substring = true).assertCountEquals(0)
        backups.state.value = BackupState.Shown(1, shown.copy(evidence = BackupEvidence(BackupEncoding.Protobuf, isSizeKnown = false)))
        reach("can't tell whether part of it is missing").assertExists()
        backups.state.value = BackupState.Shown(1, shown.copy(evidence = BackupEvidence(BackupEncoding.Protobuf, isSizeKnown = true)))
        reach("was already incomplete").assertExists()
    }

    @Test
    fun anUnknownLibraryIsNotAnEmptyOne() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown.copy(conflicts = null)))
        open(backups)
        reach("couldn't compare").assertExists()
        onAllNodesWithText("no category with the same name", substring = true).assertCountEquals(0)
        backups.state.value = BackupState.Shown(1, shown.copy(conflicts = CategoryConflicts(emptyList(), 0, 0)))
        reach("no category with the same name").assertExists()
    }

    @Test
    fun theResultTakesTheFocusOnceAndWorkCanBeStopped() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Working(PreviewStep.Reading))
        open(backups)
        onAllNodesWithText("Choose a file").assertCountEquals(0)
        onNodeWithText("Cancel").performClick()
        assertEquals(listOf("close"), backups.calls)
        backups.state.value = BackupState.Shown(1, shown)
        onNodeWithText("What the file holds").assertIsFocused()
    }

    @Test
    fun everyResultTakesTheFocusEvenWhenItEqualsTheOneBefore() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        open(backups)
        val heading = onNodeWithText("What the file holds").assertIsFocused()
        onNodeWithContentDescription("Back to library").requestFocus().assertIsFocused()
        backups.state.value = BackupState.Working(PreviewStep.Choosing)
        waitForIdle()
        backups.state.value = BackupState.Shown(2, shown)
        heading.assertIsFocused()

        // Too fast for the screen to see the work in between.
        onNodeWithContentDescription("Back to library").requestFocus().assertIsFocused()
        backups.state.value = BackupState.Shown(3, shown)
        heading.assertIsFocused()

        // Numbers start again with the app, as after it ended while its screen was saved.
        onNodeWithContentDescription("Back to library").requestFocus().assertIsFocused()
        backups.state.value = BackupState.Idle()
        waitForIdle()
        backups.state.value = BackupState.Shown(3, shown)
        heading.assertIsFocused()
    }

    @Test
    fun scrollingAndCountingAgainLeaveTheFocusWhereItIs() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        open(backups)
        onNodeWithText("What the file holds").assertIsFocused()
        val elsewhere = onNodeWithContentDescription("Back to library").requestFocus().assertIsFocused()
        reach("Next titles").assertExists()
        onAllNodesWithText("What the file holds").assertCountEquals(0)
        backups.state.value = BackupState.Shown(1, shown.copy(selection = PreviewSelection(supported - PreviewGroup.Titles)))
        reach("What the file holds").assertExists()
        elsewhere.assertIsFocused()
    }

    @Test
    fun goingBackClosesTheBackupAndComingBackShowsNothingOfIt() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        open(backups)
        onNodeWithContentDescription("Back to library").performClick()
        assertEquals(listOf("close"), backups.calls)
        onNodeWithText("Check a backup").performClick()
        onNodeWithText("Choose a file").assertExists()
        onAllNodesWithText("Earlier", substring = true).assertCountEquals(0)
    }

    @Test
    fun theSystemsBackActionClosesItToo() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        var back: (() -> Unit)? by mutableStateOf(null)
        setContent { RenkanApp(library = null, darkTheme = false, backups = backups, backHandler = { enabled, onBack -> if (enabled) back = onBack }) }
        onNodeWithText("Check a backup").performClick()
        runOnIdle { back!!() }
        onNodeWithText("Check a backup").assertExists()
        assertEquals(listOf("close"), backups.calls)
    }

    @Test
    fun aLongNoticeLeavesRoomForKeyboardAndTouchAtDoubleFontSize() = runComposeUiTest {
        val backups = FakeBackups()
        var height by mutableStateOf(640.dp)
        var dark by mutableStateOf(false)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                RenkanTheme(darkTheme = dark) {
                    BackupScreen(backups, onBack = {}, modifier = Modifier.size(360.dp, height))
                }
            }
        }
        for (size in listOf(640.dp, 360.dp)) for (theme in listOf(false, true)) {
            height = size
            dark = theme
            backups.state.value = BackupState.Shown(1, searchPreview())
            waitForIdle()
            val heading = onNode(hasText("What the file holds") and isHeading())
            heading.assertIsFocused().assertIsDisplayed()
            backups.state.value = BackupState.Shown(2, searchPreview())
            heading.assertIsFocused().assertIsDisplayed()
            reach("What to include").performScrollTo().assertIsDisplayed()
            onNode(hasText("What to include") and isHeading()).assertExists()
            reach("Saved searches").performScrollTo().requestFocus().assertIsFocused().assertIsDisplayed()
            reach("Next titles").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            onAllNodesWithText("What the file holds").assertCountEquals(0)
            backups.state.value = BackupState.Shown(3, searchPreview())
            heading.assertIsFocused().assertIsDisplayed()
            backups.state.value = BackupState.Working(PreviewStep.Reading)
            reach("Cancel").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        }
        assertEquals(List(4) { "close" }, backups.calls)
    }

    @Test
    fun everythingCanBeReachedInASmallWindowWithLargeText() = runComposeUiTest {
        val backups = FakeBackups(BackupState.Shown(1, shown))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.size(360.dp, 640.dp)) { RenkanApp(library = null, darkTheme = false, backups = backups) }
            }
        }
        onNodeWithText("Check a backup").performClick()
        listOf("2 of 5", "Tracker links", "Titles 1–2 of 101", "Next titles").forEach { reach(it).assertExists() }
    }
}
