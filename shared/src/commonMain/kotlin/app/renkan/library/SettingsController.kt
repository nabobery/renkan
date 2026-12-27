package app.renkan.library

import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.CategoryRecord
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.RefreshInterval
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface SettingsEdit {
    data class Device(val setting: DeviceSetting<*>) : SettingsEdit
    data class Category(val id: CategoryId) : SettingsEdit
}

internal enum class SettingsNotice { Downloads, Refresh }

internal sealed interface SettingsState {
    data object Loading : SettingsState
    data object Unavailable : SettingsState
    data class Ready(
        val generation: Long,
        val paused: Boolean,
        val downloadUnmeteredOnly: Boolean,
        val interval: RefreshInterval,
        val refreshUnmeteredOnly: Boolean,
        val batteryNotLow: Boolean,
        val hidden: List<CategoryRecord>,
        val included: Set<CategoryId>,
        val saving: Set<SettingsEdit> = emptySet(),
        val notices: Set<SettingsNotice> = emptySet(),
    ) : SettingsState
}

/**
 * Edits the open library's device settings on the application's [scope]. Listeners run after a change
 * commits. Category choices change the contents of a run without changing when it runs.
 */
class SettingsController(
    private val database: suspend () -> LibraryDatabase,
    private val scope: CoroutineScope,
    internal val pauseOnly: Boolean = false,
    private val onRefreshScheduleChanged: suspend () -> Unit = {},
    private val onDownloadSettingsChanged: suspend () -> Unit = {},
) {
    private val mutableState = MutableStateFlow<SettingsState>(SettingsState.Loading)
    internal val state = mutableState.asStateFlow()
    private val serial = Mutex()
    private var closed = false
    private var failureGeneration = 0L

    /** Waits for earlier writes and their listeners. Later requests cannot access the library. */
    suspend fun close() {
        serial.withLock { closed = true }
    }

    internal fun load() = submit {
        mutableState.compareAndSet(SettingsState.Unavailable, SettingsState.Loading)
        publish(database().read { it.snapshot() })
    }

    internal fun dismissNotice(notice: SettingsNotice) = updateReady { copy(notices = notices - notice) }

    internal fun <T> set(setting: DeviceSetting.Direct<T>, value: T) = submit(SettingsEdit.Device(setting)) {
        val (changed, snapshot) = database().write { writer ->
            val changed = writer.settings[setting] != value
            if (changed) writer.settings[setting] = value
            changed to writer.snapshot()
        }
        publish(snapshot)
        if (changed) {
            when (setting) {
                DeviceSetting.UnmeteredOnly, DeviceSetting.DownloadsPaused ->
                    notify(SettingsNotice.Downloads, onDownloadSettingsChanged)
                DeviceSetting.RefreshSchedule, DeviceSetting.RefreshUnmeteredOnly, DeviceSetting.RefreshBatteryNotLow ->
                    notify(SettingsNotice.Refresh, onRefreshScheduleChanged)
                DeviceSetting.SetupCompleted, DeviceSetting.NotificationsRequested -> Unit
            }
        }
    }

    private suspend fun notify(failure: SettingsNotice, listener: suspend () -> Unit) {
        try {
            listener()
            dismissNotice(failure)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            updateReady { copy(notices = notices + failure) }
        }
    }

    internal fun include(id: CategoryId, included: Boolean) = submit(SettingsEdit.Category(id)) {
        val snapshot = database().write { writer ->
            writer.refresh.setHiddenCategoryIncluded(id, included)
            writer.snapshot()
        }
        publish(snapshot)
    }

    private fun LibraryReader.snapshot() = SettingsState.Ready(
        generation = failureGeneration,
        paused = settings[DeviceSetting.DownloadsPaused],
        downloadUnmeteredOnly = settings[DeviceSetting.UnmeteredOnly],
        interval = settings[DeviceSetting.RefreshSchedule],
        refreshUnmeteredOnly = settings[DeviceSetting.RefreshUnmeteredOnly],
        batteryNotLow = settings[DeviceSetting.RefreshBatteryNotLow],
        hidden = if (pauseOnly) emptyList() else categories().filter { it.hidden },
        included = if (pauseOnly) emptySet() else refresh.includedHiddenCategories(),
    )

    private fun publish(snapshot: SettingsState.Ready) {
        mutableState.update { current ->
            if (current is SettingsState.Ready) snapshot.copy(saving = current.saving, notices = current.notices) else snapshot
        }
    }

    private fun updateReady(change: SettingsState.Ready.() -> SettingsState.Ready) {
        mutableState.update { if (it is SettingsState.Ready) it.change() else it }
    }

    private fun begin(edit: SettingsEdit): Long? {
        while (true) {
            val current = mutableState.value as? SettingsState.Ready ?: return null
            if (edit in current.saving) return null
            if (mutableState.compareAndSet(current, current.copy(saving = current.saving + edit))) return current.generation
        }
    }

    private fun submit(edit: SettingsEdit? = null, action: suspend () -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val acceptedGeneration = if (edit == null) null else begin(edit) ?: return@launch
            try {
                serial.withLock {
                    if (closed) return@withLock
                    if (edit != null && (acceptedGeneration != failureGeneration || mutableState.value !is SettingsState.Ready)) return@withLock
                    try {
                        action()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        failureGeneration++
                        mutableState.value = SettingsState.Unavailable
                    }
                }
            } finally {
                if (edit != null) updateReady {
                    if (generation == acceptedGeneration) copy(saving = saving - edit) else this
                }
            }
        }
    }
}
