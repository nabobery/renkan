package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.renkan.backup.BackupNotice
import app.renkan.catalog.PackageFormat
import app.renkan.library.Agreement
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryController
import app.renkan.library.LibraryHistoryEntry
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.NoGrants
import app.renkan.library.access.PathDocuments
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportFixture
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import app.renkan.library.storage.ImportedHistoryFacts
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.reader.DesktopPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.reader.ReaderView
import java.nio.file.Files
import java.nio.file.Paths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class HistoryScreenTest {
    private val zeroOffset = LocalUtcOffset provides { _: Instant -> Duration.ZERO }
    private val fixture = LibraryScreenTest()
    private val at = Instant.parse("2026-12-31T23:59:00Z")
    private val entry = LibraryHistoryEntry(ChapterId("c1"), EditionId("e1"), "First", "Series", "Print", at)

    @Test
    fun oneHeadingPerLocalDayAgesAcrossMidnightWithoutMovingTheReadTime() = runComposeUiTest {
        val offset = 5.hours + 30.minutes
        val at = Instant.parse("2026-12-31T18:29:00Z")
        val clock = object : Clock {
            var time = at
            override fun now() = time
        }
        val entries = listOf(
            entry.copy(chapterId = ChapterId("future"), chapterTitle = "Later", readAt = at + 2.minutes),
            entry.copy(readAt = at),
            entry.copy(chapterId = ChapterId("older"), chapterTitle = "Earlier", readAt = at - 5.minutes),
        )
        setContent {
            CompositionLocalProvider(LocalUtcOffset provides { offset }) {
                History(entries, heading = false, onOpen = {}, clock = clock)
            }
        }
        onNode(isHeading() and hasText("Today · 2026-12-31")).assertIsDisplayed()
        onNode(isHeading() and hasText("2027-01-01")).assertIsDisplayed()
        onNode(hasText("Later") and hasText("00:01 · Future date · 2027-01-01")).assertIsDisplayed()
        onNode(hasText("Series (Print)") and hasText("First") and hasText("23:59 · Just now")).assertIsDisplayed()
        clock.time = at + 1.minutes
        mainClock.advanceTimeBy(60_000)
        onNode(isHeading() and hasText("Yesterday · 2026-12-31")).assertIsDisplayed()
        onNode(isHeading() and hasText("Today · 2027-01-01")).assertIsDisplayed()
        onNodeWithText("23:59 · 1 minute ago").assertIsDisplayed()
    }

    @Test
    fun easternOffsetGroupsALateReadWithTheNextDay() = runComposeUiTest {
        val read = Instant.parse("2026-12-31T23:30:00Z")
        val clock = object : Clock { override fun now() = read + 1.hours }
        val entries = listOf(entry.copy(chapterId = ChapterId("new"), readAt = clock.now()), entry.copy(readAt = read))
        setContent {
            CompositionLocalProvider(LocalUtcOffset provides { 5.hours + 30.minutes }) {
                History(entries, heading = false, onOpen = {}, clock = clock)
            }
        }
        onAllNodes(isHeading()).assertCountEquals(1)
        onNode(isHeading() and hasText("Today · 2027-01-01")).assertIsDisplayed()
        onNodeWithText("05:00 · 1 hour ago").assertIsDisplayed()
    }

    @Test
    fun westernOffsetGroupsAnEarlyReadWithThePreviousDay() = runComposeUiTest {
        val read = Instant.parse("2027-01-01T03:00:00Z")
        val clock = object : Clock { override fun now() = read + 6.hours }
        setContent {
            CompositionLocalProvider(LocalUtcOffset provides { (-8).hours }) {
                History(listOf(entry.copy(readAt = read)), heading = false, onOpen = {}, clock = clock)
            }
        }
        onNode(isHeading() and hasText("Yesterday · 2026-12-31")).assertIsDisplayed()
        onNodeWithText("19:00 · 6 hours ago").assertIsDisplayed()
    }

    @Test
    fun yesterdayIsThePreviousCalendarDayAfterAShortDay() = runComposeUiTest {
        val read = Instant.parse("2026-03-08T08:30:00Z")
        val clock = object : Clock { override fun now() = Instant.parse("2026-03-09T07:30:00Z") }
        val transition = Instant.parse("2026-03-08T10:00:00Z")
        setContent {
            CompositionLocalProvider(LocalUtcOffset provides { if (it < transition) (-8).hours else (-7).hours }) {
                History(listOf(entry.copy(readAt = read)), heading = false, onOpen = {}, clock = clock)
            }
        }
        onNode(isHeading() and hasText("Yesterday · 2026-03-08")).assertIsDisplayed()
        onNodeWithText("00:30 · 23 hours ago").assertIsDisplayed()
    }

    @Test
    fun newEntriesRefreshTheClockAcrossMidnightBeforeTheNextTick() = runComposeUiTest {
        val clock = object : Clock {
            var time = at + 50.seconds
            override fun now() = time
        }
        var entries by mutableStateOf(listOf(entry))
        setContent { CompositionLocalProvider(zeroOffset) { History(entries, heading = false, onOpen = {}, clock = clock) } }
        onNodeWithText("Today · 2026-12-31").assertIsDisplayed()
        runOnIdle {
            clock.time = at + 65.seconds
            entries = listOf(entry.copy(chapterId = ChapterId("new"), chapterTitle = "New", readAt = at + 61.seconds), entry)
        }
        onNodeWithText("Today · 2027-01-01").assertIsDisplayed()
        onNode(hasText("New") and hasText("00:00 · Just now")).assertIsDisplayed()
        onNodeWithText("Yesterday · 2026-12-31").assertIsDisplayed()
    }

    @Test
    fun aReadTwoLocalDatesBackDoesNotSayYesterday() = runComposeUiTest {
        val clock = object : Clock {
            override fun now() = at + 26.hours
        }
        setContent { CompositionLocalProvider(zeroOffset) { History(listOf(entry), heading = false, onOpen = {}, clock = clock) } }
        onNode(isHeading() and hasText("2026-12-31")).assertIsDisplayed()
        onNodeWithText("23:59 · 1 day ago").assertIsDisplayed()
    }

    @Test
    fun hiddenHistoryDoesNotSpendTheLimitOrCreateAHeading() = runComposeUiTest {
        val hidden = List(LibraryState.HISTORY_LENGTH) {
            entry.copy(chapterId = ChapterId("hidden$it"), seriesTitle = "Secret", hidden = true, readAt = at + 2.minutes)
        }
        val library = fixture.libraryForHome(LibraryState(loaded = true, history = hidden + entry))
        setContent { CompositionLocalProvider(zeroOffset) { Box(Modifier.size(360.dp, 640.dp)) { RenkanApp(library = library) } } }
        onNodeWithText("History").performClick()
        onNodeWithText("History").assertIsSelected()
        onNodeWithText("First").assertIsDisplayed()
        onNode(isHeading() and hasText("2026-12-31", substring = true)).assertIsDisplayed()
        onAllNodes(hasText("Secret", substring = true) or hasContentDescription("Secret", substring = true)
            or hasText("2027-01-01", substring = true) or hasText("50"), useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun onlyOneListFitsAtAndAboveTheSplitAfterTheRail() = checkSplit(640.dp)

    @Test
    fun shortWindowsUseTheSameSplitAfterTheRail() = checkSplit(360.dp)

    private fun checkSplit(height: Dp) = runComposeUiTest {
        val library = fixture.libraryForHome(LibraryState(loaded = true, history = listOf(entry)))
        var width by mutableStateOf(919.dp)
        setContent { CompositionLocalProvider(zeroOffset) { Box(Modifier.size(width, height)) { RenkanApp(library = library) } } }
        onNodeWithText("First").assertDoesNotExist()
        for (size in listOf(920.dp, 921.dp)) {
            width = size
            onNode(isHeading() and hasText("Recently read")).assertIsDisplayed()
            onNodeWithText("First").assertIsDisplayed()
        }
        onNodeWithText("History").performClick()
        onNodeWithText("Your library is empty").assertDoesNotExist()
        onNodeWithText("First").assertIsDisplayed().assertWidthIsAtLeast(800.dp)
        onNode(isHeading() and hasText("2026-12-31", substring = true)).assertIsDisplayed()
    }

    @Test
    fun keyboardFocusFollowsHistoryBetweenBarAndRail() = runComposeUiTest {
        val library = fixture.libraryForHome(LibraryState(loaded = true, history = listOf(entry)))
        var width by mutableStateOf(360.dp)
        setContent { Box(Modifier.size(width, 640.dp)) { RenkanApp(library = library) } }
        onNodeWithText("History").requestFocus()
        for (size in listOf(920.dp, 360.dp)) {
            width = size
            onNodeWithText("History").assertIsFocused().assertIsDisplayed()
        }
    }

    @Test
    fun focusAndStatusActionsSurviveResizingHistoryAtLargeText() = runComposeUiTest {
        val library = fixture.libraryForHome(LibraryState(
            loaded = true, history = listOf(entry), activity = LibraryActivity.Checking,
            notice = "Removed", undoableRemoval = EditionId("removed"),
        ))
        var width by mutableStateOf(360.dp)
        var height by mutableStateOf(640.dp)
        setContent {
            CompositionLocalProvider(zeroOffset, LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.size(width, height)) { RenkanApp(library = library) }
            }
        }
        onNodeWithText("History").performClick()
        onNodeWithText("First").requestFocus()
        for ((w, h) in listOf(1000.dp to 360.dp, 360.dp to 640.dp)) {
            width = w
            height = h
            onNodeWithText("First").assertIsFocused().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            onNodeWithText("Cancel").assertIsDisplayed().assertIsEnabled()
            onNodeWithText("Undo").assertIsDisplayed().assertIsNotEnabled()
        }
        onNodeWithText("23:59", substring = true).assertExists()
    }

    @Test
    fun backupAndLibraryNoticesShareOneAnnouncementOnHistory() = checkAnnouncements(history = true)

    @Test
    fun backupAndLibraryNoticesShareOneAnnouncementOnLibrary() = checkAnnouncements(history = false)

    private fun checkAnnouncements(history: Boolean) = runComposeUiTest {
        val rows = MutableStateFlow(LibraryState(loaded = true, notice = "Removed"))
        val library = object : LocalLibrary by fixture.libraryForHome(rows.value) {
            override val state = rows
        }
        val schedule = BackupExportScreenTest.FakeSchedule()
        schedule.state.value = schedule.state.value.copy(notice = BackupNotice.Failed)
        setContent { RenkanApp(library = library, schedule = schedule) }
        if (history) onNodeWithText("History").performClick()
        val live = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        fun checkNotice(message: String) {
            onNodeWithText(message, useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("Your latest backup failed.", useUnmergedTree = true).assertIsDisplayed()
            onAllNodes(live, useUnmergedTree = true).assertCountEquals(1)
            onNode(live).assert(hasText("Your latest backup failed.") and hasText(message))
        }
        checkNotice("Removed")
        rows.value = rows.value.copy(notice = "Restored")
        checkNotice("Restored")
        onNode(live).assert(!hasText("Removed"))
    }

    @Test
    fun disconnectedImportedHistoryWithoutADownloadHasNoReadAction() = withImportedHistory { library, listed ->
        val entry = listed.history.single()
        assertTrue(entry.disconnected)
        assertFalse(entry.downloaded)
        runComposeUiTest {
            setContent { CompositionLocalProvider(zeroOffset) { Box(Modifier.size(360.dp, 640.dp)) { RenkanApp(library = library) } } }
            onNodeWithText("History").performClick()
            val row = hasText(entry.chapterTitle) and hasText("Not connected", substring = true)
            onNode(row).assertIsDisplayed()
            onNode(row and hasClickAction()).assertDoesNotExist()
        }
    }

    @Test
    fun linkingAnImportedChapterLetsHistoryOpenItAndBackReturnsThere() = withImportedHistory { library, listed ->
        val row = listed.editions.single().chapters.single()
        library.linkFile(row, null, listed.listingVersion, Agreement())
        withTimeout(10_000) { library.state.first { it.notice == "Linked 1 chapter." } }
        runComposeUiTest {
            setContent { CompositionLocalProvider(zeroOffset) { Box(Modifier.size(360.dp, 640.dp)) { RenkanApp(library = library) } } }
            onNodeWithText("History").performClick()
            onNode(hasText(row.title) and hasText("In the other app", substring = true)).performClick()
            waitUntil(timeoutMillis = 10_000) { library.reader.value?.view?.value is ReaderView.Showing }
            onNodeWithContentDescription("Back to library").performClick()
            onNodeWithText("History").assertIsSelected()
            onNode(isHeading() and hasText("2023-11-14")).assertIsDisplayed()
        }
    }

    private fun withImportedHistory(block: suspend (LibraryController, LibraryState) -> Unit) = libraryTest { path ->
        val chapter = ImportFixture.chapter("/1", history = ImportedHistoryFacts(1_700_000_000_000, 0))
        val title = ImportFixture.title("/title", chapters = listOf(chapter))
        val counts = listOf(ImportRecord.Title, ImportRecord.Chapter, ImportRecord.History).associateWith { mapOf(ImportOutcome.Stored to 1) }
        withLibrary(path) { db ->
            db.write { it.imports.restoreFresh(ImportFixture.attempt(), ImportFixture.restore(listOf(title), counts, emptyList()), ImportFixture.at) }
        }
        val root = Paths.get(path).parent
        val file = Files.write(root.resolve("pages.cbz"), TestZip.archive(listOf(TestZip.Entry("1.png", png(800, 1200, "Page"), TestZip.DEFLATED))))
        val picker = object : ChapterPicker {
            override suspend fun pickArchive() = PathDocuments.describe(file)
            override suspend fun pickFolder() = null
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val resources = ReaderResources(ReaderLimits.Desktop, ArchiveStaging(root.resolve("pages"), Long.MAX_VALUE))
        val library = LibraryController(path, PackageFormat.Apk, PathDocuments(), picker, NoGrants, scope, reading = PageReading(resources, DesktopPageImaging()))
        try {
            val listed = withTimeout(10_000) { library.state.first { it.loaded && it.categoriesCurrent } }
            block(library, listed)
        } finally {
            library.close()
            scope.cancel()
        }
    }
}
