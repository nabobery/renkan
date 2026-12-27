package app.renkan.library

import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class SetupState { Loading, Welcome, Bypassed }

/** Keep one controller across recreations of the same launch. Its scope must outlive the welcome. */
class SetupController(
    private val database: suspend () -> LibraryDatabase,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(SetupState.Loading)
    internal val state = mutableState.asStateFlow()

    private val firstRead by lazy {
        scope.launch {
            val next = try {
                if (database().read { it.settings[DeviceSetting.SetupCompleted] }) SetupState.Bypassed else SetupState.Welcome
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                SetupState.Bypassed
            }
            mutableState.compareAndSet(SetupState.Loading, next)
        }
    }

    internal fun load(): Job = firstRead

    internal fun defer() {
        mutableState.value = SetupState.Bypassed
    }

    internal fun dismiss() {
        if (!mutableState.compareAndSet(SetupState.Welcome, SetupState.Bypassed)) return
        scope.launch {
            try {
                database().write { it.settings[DeviceSetting.SetupCompleted] = true }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
    }
}
