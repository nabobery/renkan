package app.renkan.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.backup.BackupController
import app.renkan.backup.BackupPreviews
import app.renkan.backup.BackupState
import app.renkan.backup.BackupWindows
import app.renkan.backup.PickedBackup
import app.renkan.backup.PreviewStep
import app.renkan.backup.PreviewWork
import app.renkan.library.LibraryState
import app.renkan.source.SourcesState
import java.io.InputStream
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/** Text another app shares takes the place of a backup, through [RenkanApp] and the real controller. */
@OptIn(ExperimentalTestApi::class)
class BackupLeavingTest {
    private val directory = Files.createTempDirectory("renkan-leaving")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val backups = BackupController({ null }, directory, MutableStateFlow(LibraryState(loaded = true)), availableBytes = 1L shl 30, scope)
    private val windows = BackupWindows(backups)
    private val reading = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()

    private val slowToEnd = object : PickedBackup {
        override suspend fun <T> read(block: suspend (stream: InputStream, size: Long?) -> T): T = try {
            reading.complete(Unit)
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { release.await() }
        }
    }

    @AfterTest
    fun tearDown() {
        release.complete(Unit)
        scope.cancel()
        directory.toFile().deleteRecursively()
    }

    @Test
    fun toolbarBackWaitsForThisWindowsCleanup() = back(platform = false, shared = true)

    @Test
    fun platformBackWaitsForThisWindowsCleanup() = back(platform = true, shared = true)

    @Test
    fun toolbarBackWaitsForTheOnlyWindowsCleanup() = back(platform = false, shared = false)

    @Test
    fun platformBackWaitsForTheOnlyWindowsCleanup() = back(platform = true, shared = false)

    /** With [shared] the windows use [BackupWindows] as on Android, and otherwise the controller itself as on the desktop. */
    private fun back(platform: Boolean, shared: Boolean) = runComposeUiTest {
        val window = if (shared) windows.open(scope) { backups.choose { slowToEnd } } else backups
        val another = windows.open(scope) { backups.choose { awaitCancellation() } }
        lateinit var system: () -> Unit
        setContent { RenkanApp(darkTheme = false, backups = window, backHandler = { enabled, action -> if (enabled) system = action }) }
        val toolbar = onNodeWithContentDescription("Back to library")
        fun back() = if (platform) runOnIdle { system() } else toolbar.performClick()

        onNodeWithText("Check a backup").performClick()
        back()
        toolbar.assertDoesNotExist()
        onNodeWithText("Check a backup").performClick()
        if (shared) onNodeWithText("Choose a file").performClick() else backups.choose { slowToEnd }
        waitUntil(timeoutMillis = 10_000) { reading.isCompleted }

        back()
        assertEquals(BackupState.Working(PreviewStep.Closing), backups.state.value)
        onNodeWithText("Closing the backup…").assertExists()
        onAllNodesWithText("Choose a file").assertCountEquals(0)
        another.choose()
        back()
        onNodeWithText("Closing the backup…").assertExists()
        assertEquals(BackupState.Working(PreviewStep.Choosing), backups.state.value)

        release.complete(Unit)
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithContentDescription("Back to library").fetchSemanticsNodes().isEmpty() }
        onNodeWithText("Check a backup").assertExists()
        assertEquals(BackupState.Working(PreviewStep.Choosing), backups.state.value)
        waitUntil(timeoutMillis = 10_000) { another.state.value == BackupState.Working(PreviewStep.Choosing) }
    }

    @Test
    fun backRetainedWhileClosingCannotEndAnotherPreview() = runComposeUiTest {
        var ends = 0
        val window = object : BackupPreviews by backups {
            override fun current() = PreviewWork {
                ends++
                release.await()
            }
        }
        lateinit var back: () -> Unit
        setContent { RenkanApp(backups = window, backHandler = { enabled, action -> if (enabled) back = action }) }
        onNodeWithText("Check a backup").performClick()
        runOnIdle { back() }
        onNodeWithText("Closing the backup…").assertExists()
        val closingBack = runOnIdle { back }
        release.complete(Unit)
        onNodeWithText("Your library is empty").assertExists()
        runOnIdle { closingBack() }
        assertEquals(1, ends)
    }

    @Test
    fun sharedTextJoinsTheAcceptedBackWithoutEndingThePreviewTwice() = runComposeUiTest {
        var ends = 0
        val window = object : BackupPreviews by backups {
            override fun current() = PreviewWork {
                ends++
                release.await()
            }
        }
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
        var shared by mutableStateOf<String?>(null)
        lateinit var back: () -> Unit
        setContent {
            RenkanApp(
                backups = window, sources = sources, shared = shared, onSharedTaken = { shared = null },
                backHandler = { enabled, action -> if (enabled) back = action },
            )
        }
        onNodeWithText("More").performClick()
        onNodeWithText("Check a backup").performClick()
        runOnIdle { back(); back() }
        onNodeWithText("Closing the backup…").assertExists()
        shared = "hello"
        waitForIdle()
        assertEquals("hello", shared)
        assertEquals(emptyList(), sources.calls)
        release.complete(Unit)
        onNodeWithText("hello").assertExists()
        assertEquals(listOf("search "), sources.calls.filter { it.startsWith("search ") })
        assertEquals(1, ends)
    }

    @Test
    fun sharedTextWaitsForThisWindowsCleanupAndLeavesAnotherWindowsChoiceAlone() = share(backFirst = false)

    @Test
    fun sharingWhileBackWaitsForCleanupLeavesTheNewChoiceAlone() = share(backFirst = true)

    private fun share(backFirst: Boolean) = runComposeUiTest {
        val window = windows.open(scope) { backups.choose { slowToEnd } }
        val another = windows.open(scope) { backups.choose { awaitCancellation() } }
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
        var shared by mutableStateOf<String?>(null)
        setContent { RenkanApp(darkTheme = false, sources = sources, shared = shared, onSharedTaken = { shared = null }, backups = window) }
        onNodeWithText("Check a backup").performClick()
        onNodeWithText("Choose a file").performClick()
        waitUntil(timeoutMillis = 10_000) { reading.isCompleted }

        if (backFirst) {
            onNodeWithContentDescription("Back to library").performClick()
            onNodeWithText("Closing the backup…").assertExists()
        }
        shared = "hello"
        waitUntil(timeoutMillis = 10_000) { backups.state.value == BackupState.Working(PreviewStep.Closing) }
        waitForIdle()
        assertEquals("hello", shared)
        assertEquals(emptyList(), sources.calls)
        onAllNodesWithText("Cancel").assertCountEquals(0)
        onAllNodesWithText("Choose a file").assertCountEquals(0)

        another.choose()
        waitForIdle()
        assertEquals("hello", shared)
        release.complete(Unit)
        waitUntil(timeoutMillis = 10_000) { shared == null }
        onNodeWithText("hello").assertExists()
        assertEquals(BackupState.Working(PreviewStep.Choosing), backups.state.value)
        waitUntil(timeoutMillis = 10_000) { another.state.value == BackupState.Working(PreviewStep.Choosing) }
    }
}
