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

internal enum class NotificationAttempt { Ready, Saving, Recorded, Unavailable }
internal enum class NotificationAction { None, Allow, Settings }

internal fun notificationAction(
    status: NotificationStatus,
    permissionMissing: Boolean,
    attempt: NotificationAttempt,
): NotificationAction = when (status) {
    NotificationStatus.NotApplicable, NotificationStatus.On -> NotificationAction.None
    NotificationStatus.DownloadsOff, NotificationStatus.RefreshOff -> NotificationAction.Settings
    NotificationStatus.Off -> if (permissionMissing && (attempt == NotificationAttempt.Ready || attempt == NotificationAttempt.Saving)) {
        NotificationAction.Allow
    } else {
        NotificationAction.Settings
    }
}

internal enum class SetupState { Loading, Welcome, Bypassed }

/** Keep one controller across recreations of the same launch. Its scope must outlive the welcome. */
class SetupController(
    private val database: suspend () -> LibraryDatabase,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(SetupState.Loading)
    internal val state = mutableState.asStateFlow()

    private val attempt = MutableStateFlow(NotificationAttempt.Ready)
    internal val notificationAttempt = attempt.asStateFlow()

    private val firstRead by lazy {
        scope.launch {
            val next = try {
                val (completed, requested) = database().read {
                    it.settings[DeviceSetting.SetupCompleted] to it.settings[DeviceSetting.NotificationsRequested]
                }
                if (requested) attempt.value = NotificationAttempt.Recorded
                if (completed) SetupState.Bypassed else SetupState.Welcome
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                SetupState.Bypassed
            }
            mutableState.compareAndSet(SetupState.Loading, next)
        }
    }

    internal fun load(): Job = firstRead

    internal fun requestNotifications(canRequest: () -> Boolean, launch: () -> Unit): Job? {
        if (state.value != SetupState.Welcome || !canRequest()) return null
        if (!attempt.compareAndSet(NotificationAttempt.Ready, NotificationAttempt.Saving)) return null
        return scope.launch {
            val first = try {
                database().write {
                    val requested = it.settings[DeviceSetting.NotificationsRequested]
                    if (!requested) it.settings[DeviceSetting.NotificationsRequested] = true
                    !requested
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                attempt.value = readAttemptAfterFailure()
                return@launch
            }
            try {
                if (first && state.value == SetupState.Welcome && canRequest()) launch()
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            } finally {
                attempt.value = NotificationAttempt.Recorded
            }
        }
    }

    private suspend fun readAttemptAfterFailure(): NotificationAttempt {
        val recorded = try {
            database().read { it.settings[DeviceSetting.NotificationsRequested] }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }
        return if (recorded) NotificationAttempt.Recorded else NotificationAttempt.Unavailable
    }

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
