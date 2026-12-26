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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface SettingsState {
    data object Loading : SettingsState
    data object Unavailable : SettingsState
    data class Ready(
        val paused: Boolean,
        val downloadUnmeteredOnly: Boolean,
        val interval: RefreshInterval,
        val refreshUnmeteredOnly: Boolean,
        val batteryNotLow: Boolean,
        val hidden: List<CategoryRecord>,
        val included: Set<CategoryId>,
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

    internal fun load() = update {
        mutableState.value = SettingsState.Loading
        database().read { it.snapshot() }
    }

    internal fun <T> set(setting: DeviceSetting<T>, value: T) = update {
        val (changed, snapshot) = database().write { writer ->
            val changed = writer.settings[setting] != value
            if (changed) writer.settings[setting] = value
            changed to writer.snapshot()
        }
        if (changed) {
            when (setting) {
                DeviceSetting.UnmeteredOnly, DeviceSetting.DownloadsPaused -> onDownloadSettingsChanged()
                DeviceSetting.RefreshSchedule, DeviceSetting.RefreshUnmeteredOnly, DeviceSetting.RefreshBatteryNotLow -> onRefreshScheduleChanged()
            }
        }
        snapshot
    }

    internal fun include(id: CategoryId, included: Boolean) = update {
        database().write { writer ->
            writer.refresh.setHiddenCategoryIncluded(id, included)
            writer.snapshot()
        }
    }

    private fun LibraryReader.snapshot() = SettingsState.Ready(
        paused = settings[DeviceSetting.DownloadsPaused],
        downloadUnmeteredOnly = settings[DeviceSetting.UnmeteredOnly],
        interval = settings[DeviceSetting.RefreshSchedule],
        refreshUnmeteredOnly = settings[DeviceSetting.RefreshUnmeteredOnly],
        batteryNotLow = settings[DeviceSetting.RefreshBatteryNotLow],
        hidden = if (pauseOnly) emptyList() else categories().filter { it.hidden },
        included = if (pauseOnly) emptySet() else refresh.includedHiddenCategories(),
    )

    private fun update(change: suspend () -> SettingsState.Ready) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            serial.withLock {
                mutableState.value = try {
                    change()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    SettingsState.Unavailable
                }
            }
        }
    }
}
