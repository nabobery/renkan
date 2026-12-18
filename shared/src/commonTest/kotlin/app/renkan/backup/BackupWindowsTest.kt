package app.renkan.backup

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class BackupWindowsTest {

    private class Shared : BackupPreviews {
        override val state = MutableStateFlow<BackupState>(BackupState.Idle())
        val calls = mutableListOf<String>()
        override fun choose() { calls += "choose"; state.value = BackupState.Working(PreviewStep.Choosing) }
        override fun readAs(app: AndroidBackupApp) { calls += "read as" }
        override fun select(result: Int, group: PreviewGroup, selected: Boolean) { calls += "select" }
        override fun showPage(index: Int) { calls += "page" }
        override fun close() { calls += "close"; state.value = BackupState.Idle() }
        override fun current() = PreviewWork {}
    }

    private val shared = Shared()
    private val windows = BackupWindows(shared)
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    private fun StateFlow<BackupState>.isIdle() = value == BackupState.Idle()

    @Test
    fun onlyTheWindowThatChoseLastShowsAndClosesTheBackup() {
        val (first, second) = List(2) { windows.open(scope, shared::choose) }
        first.choose()
        assertEquals(BackupState.Working(PreviewStep.Choosing), first.state.value)
        assertEquals(true, second.state.isIdle())
        second.choose()
        assertEquals(true, first.state.isIdle())
        assertEquals(BackupState.Working(PreviewStep.Choosing), second.state.value)

        first.select(1, PreviewGroup.Titles, false); first.showPage(1); first.readAs(AndroidBackupApp.Mihon); first.close()
        assertEquals(listOf("choose", "choose"), shared.calls)
        second.close()
        assertEquals(listOf("choose", "choose", "close"), shared.calls)
        second.close()
        assertEquals(3, shared.calls.size)
    }

    @Test
    fun aWindowNeverShowsWhatAnotherChose() {
        val (first, second) = List(2) { windows.open(scope, shared::choose) }
        val another = BackupState.AppNeeded(setOf(AndroidBackupApp.Mihon))
        first.choose()
        shared.state.value = another
        val seen = mutableListOf<BackupState>()
        scope.launch { second.state.collect(seen::add) }
        second.choose()
        assertEquals(listOf(BackupState.Idle(), BackupState.Working(PreviewStep.Choosing)), seen)
        assertEquals(true, first.state.isIdle())
    }

    @Test
    fun aProblemStaysWithItsWindow() {
        val (first, second) = List(2) { windows.open(scope, shared::choose) }
        first.choose()
        shared.state.value = BackupState.Idle(PreviewProblem.TooLarge)
        assertEquals(BackupState.Idle(PreviewProblem.TooLarge), first.state.value)
        assertEquals(true, second.state.isIdle())
    }
}
