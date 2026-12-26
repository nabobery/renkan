package app.renkan.library

import android.app.NotificationManager.IMPORTANCE_LOW
import android.app.NotificationManager.IMPORTANCE_NONE
import kotlin.test.Test
import kotlin.test.assertEquals

class NotificationStatusTest {
    @Test
    fun turningOffAppNotificationsHidesNoticesEvenBeforeChannelsExist() {
        assertEquals(NotificationStatus.Off, notificationStatus(enabled = false) { null })
        assertEquals(NotificationStatus.Off, notificationStatus(enabled = false) { IMPORTANCE_LOW })
    }

    @Test
    fun channelsThatDoNotExistYetAreNotBlocked() {
        assertEquals(NotificationStatus.On, notificationStatus(enabled = true) { null })
        assertEquals(NotificationStatus.On, notificationStatus(enabled = true) { IMPORTANCE_LOW })
        for (channel in listOf("downloads", "library_refresh")) {
            assertEquals(NotificationStatus.On, notificationStatus(enabled = true) { if (it == channel) IMPORTANCE_LOW else null })
        }
    }

    @Test
    fun turningOffEitherChannelHidesNotices() {
        for (channel in listOf("downloads", "library_refresh")) {
            val status = notificationStatus(enabled = true) { if (it == channel) IMPORTANCE_NONE else IMPORTANCE_LOW }
            assertEquals(NotificationStatus.Off, status, channel)
        }
    }
}
