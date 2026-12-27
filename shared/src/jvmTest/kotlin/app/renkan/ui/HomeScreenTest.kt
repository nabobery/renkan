package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.backup.BackupNotice
import app.renkan.backup.ExportState
import app.renkan.catalog.RepositoriesState
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.SettingsController
import app.renkan.library.offline.DownloadController
import app.renkan.library.offline.RetentionPass
import app.renkan.library.offline.queueTest
import app.renkan.source.SourcesState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class HomeScreenTest {
    private val fixture = LibraryScreenTest()
    private val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
    private val repositories = RepositoriesScreenTest.FakeRepositories(RepositoriesState(loaded = true))
    private val backups = BackupScreenTest.FakeBackups()
    private val schedule = BackupExportScreenTest.FakeSchedule()
    private val exports = BackupExportScreenTest.FakeExports(ExportState(loaded = true))

    private fun library(populated: Boolean = true) = fixture.libraryForHome(
        LibraryState(loaded = true, categoriesCurrent = true, editions = if (populated) listOf(fixture.standard) else emptyList()),
    )

    private fun ComposeUiTest.action(label: String) = onNode(hasText(label) and hasClickAction())

    @Test
    fun emptyLibraryOpensEveryDestination() = destinations(populated = false)

    @Test
    fun populatedLibraryOpensEveryDestination() = destinations(populated = true)

    @Test
    fun compactHistoryKeepsBothNoticesAndBackFromScheduledBackupsReturnsToLibrary() = queueTest {
        val library = library()
        val downloads = DownloadController(db, gateway, queue, scope)
        schedule.state.value = schedule.state.value.copy(notice = BackupNotice.Failed)
        downloads.pauseAll()
        runComposeUiTest {
            setContent {
                Box(Modifier.size(360.dp, 640.dp)) {
                    RenkanApp(library = library, downloads = downloads, schedule = schedule)
                }
            }
            waitUntil(timeoutMillis = 10_000) { downloads.message.value != null }
            val message = checkNotNull(downloads.message.value)
            fun assertNotices() {
                onNodeWithText(message).assertIsDisplayed()
                onNodeWithText("Your latest backup failed.").assertIsDisplayed()
            }
            assertNotices()
            action("History").performClick()
            action("History").assertIsSelected()
            assertNotices()
            action("Open Backups").performClick()
            onNodeWithText("Scheduled backups").assertIsDisplayed()
            onNodeWithContentDescription("Back to library").performClick()
            action("Library").assertIsSelected()
        }
    }

    private fun destinations(populated: Boolean) = queueTest {
        var refreshes = 0
        val library = object : LocalLibrary by library(populated) {
            override val downloadStorage = RetentionPass(db, store)
            override fun retryListing() { refreshes++ }
        }
        val downloads = DownloadController(db, gateway, queue, scope)
        val settings = SettingsController({ db }, scope)
        try {
            runComposeUiTest {
                var back: (() -> Unit)? = null
                fun pressBack() = runOnIdle { checkNotNull(back).invoke() }
                setContent {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        RenkanApp(
                            library = library, sources = sources, repositories = repositories, downloads = downloads,
                            settings = settings, backups = backups, schedule = schedule, exports = exports,
                            backHandler = { enabled, action -> back = action.takeIf { enabled } },
                        )
                    }
                }
                action("Library").assertIsSelected()
                onNodeWithText("Recently read").assertDoesNotExist()
                if (populated) {
                    action("Check a backup").assertDoesNotExist()
                } else {
                    action("Check a backup").performClick()
                    onNodeWithContentDescription("Back to library").performClick()
                    action("Library").assertIsSelected()
                }
                onNodeWithContentDescription("Download queue").performClick()
                onNodeWithText("Download queue").assertExists()
                pressBack()
                action("Library").assertIsSelected()
                assertEquals(1, refreshes)
                action("History").performClick()
                onNodeWithText("Chapters you read appear here.").assertIsDisplayed()
                pressBack()
                action("Library").assertIsSelected()
                action("Browse").performClick()
                for (label in listOf("Sources", "Extension repositories")) {
                    action(label).performClick()
                    onNodeWithContentDescription("Back to Browse").assertExists()
                    pressBack()
                    action("Browse").assertIsSelected()
                }
                pressBack()
                action("Library").assertIsSelected()
                action("More").performClick()
                action("Export a backup").assertDoesNotExist()
                for (label in listOf("Settings", "Download queue", "Download storage", "Check a backup")) {
                    action(label).performClick()
                    onNodeWithContentDescription(if (label == "Check a backup") "Back to More" else "Back").assertExists()
                    onNodeWithText(label).assertExists()
                    pressBack()
                    action("More").assertIsSelected()
                }
                assertEquals(3, refreshes)
                action("Backups").performClick()
                action("Export a backup").performScrollTo().performClick()
                onNodeWithContentDescription("Back to backups").assertExists()
                pressBack()
                onNodeWithContentDescription("Back to More").assertExists()
                pressBack()
                action("More").assertIsSelected()
                pressBack()
                action("Library").assertIsSelected()
                runOnIdle { assertEquals(null, back) }
            }
        } finally {
            settings.close()
        }
    }

    @Test
    fun rootsAndActionsFollowCapabilitiesAndOneDestinationNeedsNoBar() = runComposeUiTest {
        var available by mutableStateOf(true)
        setContent {
            RenkanApp(
                sources = sources.takeIf { available }, schedule = schedule.takeIf { available }, exports = exports,
            )
        }
        action("History").assertDoesNotExist()
        action("Browse").performClick()
        action("Sources").assertExists()
        action("Extension repositories").assertDoesNotExist()
        action("More").performClick()
        action("Backups").assertExists()
        for (label in listOf("Settings", "Download storage", "Download queue", "Check a backup")) action(label).assertDoesNotExist()
        available = false
        onNodeWithText("Your library is empty").assertExists()
        for (label in listOf("Library", "History", "Browse", "More")) action(label).assertDoesNotExist()
        available = true
        action("Library").assertIsSelected()
    }

    @Test
    fun aRootRestoredWithoutItsCapabilityStaysOnLibrary() {
        for (label in listOf("History", "Browse", "More")) runComposeUiTest {
            val library = library()
            var attached by mutableStateOf(true)
            var available by mutableStateOf(true)
            setContent {
                val saved = rememberSaveableStateHolder()
                if (attached) saved.SaveableStateProvider("app") {
                    RenkanApp(
                        library = library.takeIf { available || label != "History" },
                        repositories = repositories.takeIf { available || label != "Browse" },
                        backups = backups.takeIf { available || label != "More" },
                    )
                }
            }
            action(label).performClick()
            action(label).assertIsSelected()
            attached = false
            waitForIdle()
            attached = true
            action(label).assertIsSelected()
            attached = false
            waitForIdle()
            available = false
            attached = true
            action("Library").assertIsSelected()
            action(label).assertDoesNotExist()
            available = true
            action("Library").assertIsSelected()
        }
    }

    @Test
    fun theQueueKeepsItsReturnDestinationAcrossRecreation() = queueTest {
        val library = library()
        val downloads = DownloadController(db, gateway, queue, scope)
        runComposeUiTest {
            var attached by mutableStateOf(true)
            setContent {
                val saved = rememberSaveableStateHolder()
                if (attached) saved.SaveableStateProvider("app") { RenkanApp(library = library, downloads = downloads) }
            }
            for (origin in listOf("Library", "More")) {
                if (origin == "More") {
                    action("More").performClick()
                    action("Download queue").performClick()
                } else onNodeWithContentDescription("Download queue").performClick()
                onNodeWithContentDescription("Back").assertExists()
                attached = false
                waitForIdle()
                attached = true
                onNodeWithContentDescription("Back").performClick()
                action(origin).assertIsSelected()
            }
        }
    }

    @Test
    fun aDelayedChapterTakesPrecedenceAndBackRestoresTheRoot() = runComposeUiTest {
        val library = library()
        lateinit var back: () -> Unit
        setContent { RenkanApp(library = library, sources = sources, backHandler = { enabled, action -> if (enabled) back = action }) }
        action("Browse").performClick()
        val oldBack = runOnIdle { back }
        library.openChapter(fixture.standard.chapters.first().id)
        onNodeWithContentDescription("Back to library").assertExists()
        action("Browse").assertDoesNotExist()
        runOnIdle { oldBack() }
        runOnIdle { back() }
        action("Browse").assertIsSelected()
    }

    @Test
    fun theRailTakesSpaceBeforeTheLibraryDecidesWhetherBothPanesFit() = runComposeUiTest {
        val library = library()
        var width by mutableStateOf(360.dp)
        setContent { Box(Modifier.size(width, 640.dp)) { RenkanApp(library = library) } }
        fun bounds(label: String) = action(label).getUnclippedBoundsInRoot()
        assertTrue(bounds("Library").top >= 540.dp)
        assertTrue(bounds("Library").right <= bounds("History").left)
        width = 880.dp
        assertTrue(bounds("Library").bottom <= bounds("History").top)
        assertTrue(bounds("History").right < 160.dp)
        onNodeWithText("Recently read").assertDoesNotExist()
        width = 1000.dp
        onNodeWithText("Recently read").assertIsDisplayed()
    }

    @Test
    fun rootsAndActionsAreKeyboardReachableWithLargeText() = queueTest {
        val library = object : LocalLibrary by library(false) {
            override val downloadStorage = RetentionPass(db, store)
        }
        val downloads = DownloadController(db, gateway, queue, scope)
        val settings = SettingsController({ db }, scope)
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                        Box(Modifier.size(360.dp, 640.dp)) {
                            RenkanApp(
                                library = library, sources = sources, repositories = repositories, downloads = downloads,
                                settings = settings, backups = backups, schedule = schedule,
                            )
                        }
                    }
                }
                fun traverse(vararg labels: String) {
                    action(labels.first()).requestFocus()
                    for ((index, label) in labels.withIndex()) {
                        if (index > 0) onRoot().performKeyInput { pressKey(Key.Tab) }
                        action(label).assertIsFocused().assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                    }
                }
                traverse("Library", "History", "Browse", "More")
                onRoot().performKeyInput { pressKey(Key.Enter) }
                traverse("Settings", "Download queue", "Download storage", "Check a backup", "Backups")
                action("Browse").requestFocus().performKeyInput { pressKey(Key.Enter) }
                traverse("Sources", "Extension repositories")
                onRoot().performKeyInput { pressKey(Key.Enter) }
                onNodeWithContentDescription("Back to Browse").assertIsDisplayed()
            }
        } finally {
            settings.close()
        }
    }
}
