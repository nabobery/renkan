package app.renkan.library

import androidx.lifecycle.Lifecycle
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class NotificationAttempt { Ready, Saving, Recorded, Unavailable }
internal enum class NotificationAction { None, Allow, Settings }

fun canRequestNotifications(
    capturedResumeId: Int,
    currentResumeId: Int,
    state: Lifecycle.State,
    isFinishing: Boolean,
    sharePending: Boolean,
    permissionMissing: Boolean,
): Boolean = capturedResumeId == currentResumeId && state == Lifecycle.State.RESUMED &&
    !isFinishing && !sharePending && permissionMissing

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
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var outcome = NotificationAttempt.Ready
            try {
                ensureActive()
                val db = database()
                val first = try {
                    db.write {
                        val requested = it.settings[DeviceSetting.NotificationsRequested]
                        if (!requested) it.settings[DeviceSetting.NotificationsRequested] = true
                        !requested
                    }
                } catch (_: Exception) {
                    outcome = withContext(NonCancellable) { readAttemptAfterFailure(db) }
                    return@launch
                }
                outcome = NotificationAttempt.Recorded
                ensureActive()
                if (first && state.value == SetupState.Welcome && canRequest()) launch()
            } catch (_: Exception) {
                ensureActive()
                if (outcome == NotificationAttempt.Ready) outcome = NotificationAttempt.Unavailable
            } finally {
                attempt.value = outcome
            }
        }
    }

    private suspend fun readAttemptAfterFailure(db: LibraryDatabase): NotificationAttempt {
        val recorded = try {
            db.read { it.settings[DeviceSetting.NotificationsRequested] }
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
