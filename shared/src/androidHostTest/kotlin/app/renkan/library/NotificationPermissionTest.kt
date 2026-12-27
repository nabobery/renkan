package app.renkan.library

import android.app.NotificationManager.IMPORTANCE_NONE
import kotlin.test.Test
import kotlin.test.assertEquals

class NotificationPermissionTest {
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
