package app.renkan.library

import android.app.NotificationManager.IMPORTANCE_LOW
import android.app.NotificationManager.IMPORTANCE_NONE
import app.renkan.library.AndroidNotificationChannels.DOWNLOADS
import app.renkan.library.AndroidNotificationChannels.LIBRARY_REFRESH
import kotlin.test.Test
import kotlin.test.assertEquals

class NotificationStatusTest {
    @Test
    fun deniedPermissionOverridesAnEnabledManagerFromAndroid13() {
        val enabled = notificationsEnabled(permissionGranted = false, managerEnabled = { true })
        assertEquals(NotificationStatus.Off, notificationStatus(enabled) { IMPORTANCE_LOW })
    }

    @Test
    fun appSettingsStillApplyWhenPermissionIsGrantedOrNotRequired() {
        for (enabled in listOf(true, false)) {
            assertEquals(enabled, notificationsEnabled(permissionGranted = true, managerEnabled = { enabled }))
        }
    }

    @Test
    fun turningOffAppNotificationsHidesNoticesEvenBeforeChannelsExist() {
        assertEquals(NotificationStatus.Off, notificationStatus(enabled = false) { null })
        assertEquals(NotificationStatus.Off, notificationStatus(enabled = false) { IMPORTANCE_LOW })
    }

    @Test
    fun channelsThatDoNotExistYetAreNotBlocked() {
        assertEquals(NotificationStatus.On, notificationStatus(enabled = true) { null })
        assertEquals(NotificationStatus.On, notificationStatus(enabled = true) { IMPORTANCE_LOW })
        for (channel in listOf(DOWNLOADS, LIBRARY_REFRESH)) {
            assertEquals(NotificationStatus.On, notificationStatus(enabled = true) { if (it == channel) IMPORTANCE_LOW else null })
        }
    }

    @Test
    fun eachChannelCanBeMutedIndependently() {
        assertEquals(NotificationStatus.DownloadsOff, notificationStatus(true) { if (it == DOWNLOADS) IMPORTANCE_NONE else null })
        assertEquals(NotificationStatus.RefreshOff, notificationStatus(true) { if (it == LIBRARY_REFRESH) IMPORTANCE_NONE else IMPORTANCE_LOW })
        assertEquals(NotificationStatus.Off, notificationStatus(true) { IMPORTANCE_NONE })
    }

    @Test
    fun anUnrelatedBlockedChannelDoesNotAffectEitherNotice() {
        assertEquals(NotificationStatus.On, notificationStatus(true) { if (it == "other") IMPORTANCE_NONE else IMPORTANCE_LOW })
    }
}
