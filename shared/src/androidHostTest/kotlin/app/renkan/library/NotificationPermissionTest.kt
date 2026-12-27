package app.renkan.library

import android.app.NotificationManager.IMPORTANCE_NONE
import androidx.lifecycle.Lifecycle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NotificationPermissionTest {
    @Test
    fun onlyTheResumedActivityMayLaunch() {
        for (state in Lifecycle.State.entries) {
            assertEquals(state == Lifecycle.State.RESUMED, eligible(state = state), state.name)
        }
    }

    @Test
    fun aLaterResumeInvalidatesTheTap() {
        assertTrue(eligible())
        assertFalse(eligible(currentResumeId = 4))
    }

    @Test
    fun aFinishingActivityCannotLaunch() {
        assertFalse(eligible(isFinishing = true))
    }

    @Test
    fun aPendingShareTakesPriority() {
        assertFalse(eligible(sharePending = true))
    }

    @Test
    fun grantedOrUnnecessaryPermissionCannotBeRequested() {
        assertFalse(eligible(permissionMissing = false))
    }

    private fun eligible(
        currentResumeId: Int = 3,
        state: Lifecycle.State = Lifecycle.State.RESUMED,
        isFinishing: Boolean = false,
        sharePending: Boolean = false,
        permissionMissing: Boolean = true,
    ) = canRequestNotifications(3, currentResumeId, state, isFinishing, sharePending, permissionMissing)

    @Test
    fun onlyMissingRuntimePermissionOffersAllow() {
        val off = notificationStatus(enabled = false) { null }
        assertEquals(NotificationAction.Allow, notificationAction(off, permissionMissing = true, NotificationAttempt.Ready))
        assertEquals(NotificationAction.Settings, notificationAction(off, permissionMissing = false, NotificationAttempt.Ready))
        assertEquals(NotificationAction.None, notificationAction(NotificationStatus.NotApplicable, true, NotificationAttempt.Ready))
    }

    @Test
    fun aMutedChannelWithPermissionUsesSettings() {
        for (muted in listOf(AndroidNotificationChannels.DOWNLOADS, AndroidNotificationChannels.LIBRARY_REFRESH)) {
            val status = notificationStatus(true) { if (it == muted) IMPORTANCE_NONE else null }
            assertEquals(NotificationAction.Settings, notificationAction(status, false, NotificationAttempt.Ready))
        }
    }

    @Test
    fun returningFromSettingsAndLaterRevocationUseCurrentStatus() {
        val attempt = NotificationAttempt.Recorded
        assertEquals(NotificationAction.Settings, notificationAction(NotificationStatus.Off, true, attempt))
        assertEquals(NotificationAction.None, notificationAction(notificationStatus(true) { null }, false, attempt))
        assertEquals(NotificationAction.Settings, notificationAction(NotificationStatus.Off, true, attempt))
    }

    @Test
    fun anInterruptedOrFailedAttemptOffersSettingsWithoutAssumingDenial() {
        for (attempt in listOf(NotificationAttempt.Recorded, NotificationAttempt.Unavailable)) {
            assertEquals(NotificationAction.Settings, notificationAction(NotificationStatus.Off, true, attempt))
        }
    }
}
