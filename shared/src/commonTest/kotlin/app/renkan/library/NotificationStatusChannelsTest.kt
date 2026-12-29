package app.renkan.library

import kotlin.test.Test
import kotlin.test.assertEquals

class NotificationStatusChannelsTest {
    @Test
    fun eachNoticeIsOffOnlyWhenItsChannelOrAllNotificationsAreOff() {
        val expected = mapOf(
            NotificationStatus.NotApplicable to (false to false),
            NotificationStatus.On to (false to false),
            NotificationStatus.DownloadsOff to (true to false),
            NotificationStatus.RefreshOff to (false to true),
            NotificationStatus.Off to (true to true),
        )
        assertEquals(NotificationStatus.entries.toSet(), expected.keys)
        for ((status, off) in expected) {
            assertEquals(off, status.downloadsOff to status.refreshOff, "$status")
        }
    }
}
