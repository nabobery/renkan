package app.renkan.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.renkan.backup.BackupController
import app.renkan.backup.BackupState
import app.renkan.backup.BackupWindows
import app.renkan.backup.PickedBackup
import app.renkan.backup.PreviewStep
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
    fun sharedTextWaitsForThisWindowsCleanupAndLeavesAnotherWindowsChoiceAlone() = runComposeUiTest {
        val window = windows.open(scope) { backups.choose { slowToEnd } }
        val another = windows.open(scope) { backups.choose { awaitCancellation() } }
        val sources = SourcesScreenTest.FakeSources(SourcesState(loaded = true))
        var shared by mutableStateOf<String?>(null)
        setContent { RenkanApp(darkTheme = false, sources = sources, shared = shared, onSharedTaken = { shared = null }, backups = window) }
        onNodeWithText("Check a backup").performClick()
        onNodeWithText("Choose a file").performClick()
        waitUntil(timeoutMillis = 10_000) { reading.isCompleted }

        shared = "hello"
        waitUntil(timeoutMillis = 10_000) { backups.state.value == BackupState.Working(PreviewStep.Closing) }
        waitForIdle()
        assertEquals("hello", shared)
        assertEquals(emptyList(), sources.calls)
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
