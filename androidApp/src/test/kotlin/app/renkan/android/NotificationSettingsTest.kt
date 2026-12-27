package app.renkan.android

import android.content.ActivityNotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals

class NotificationSettingsTest {
    @Test
    fun openingNotificationsDoesNotAlsoOpenAppDetails() {
        var opened = 0
        openNotificationSettings({ opened++ }, { error("Unexpected fallback") })
        assertEquals(1, opened)
    }

    @Test
    fun missingOrRestrictedSettingsFallBackOnceEvenIfAppDetailsIsUnavailable() {
        for (failure in listOf(ActivityNotFoundException(), SecurityException())) {
            var attempts = 0
            openNotificationSettings(
                notifications = { throw failure },
                appDetails = {
                    attempts++
                    throw failure
                },
            )
            assertEquals(1, attempts)
        }
    }
}
