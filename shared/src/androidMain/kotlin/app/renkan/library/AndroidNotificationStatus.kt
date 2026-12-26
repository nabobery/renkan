package app.renkan.library

import android.app.NotificationManager
import android.content.Context
import app.renkan.library.AndroidNotificationChannels.DOWNLOADS
import app.renkan.library.AndroidNotificationChannels.LIBRARY_REFRESH

fun androidNotificationStatus(context: Context): NotificationStatus {
    val manager = context.getSystemService(NotificationManager::class.java)
    return notificationStatus(manager.areNotificationsEnabled()) { manager.getNotificationChannel(it)?.importance }
}

internal fun notificationStatus(enabled: Boolean, importance: (String) -> Int?): NotificationStatus {
    if (!enabled) return NotificationStatus.Off
    val downloadsOff = importance(DOWNLOADS) == NotificationManager.IMPORTANCE_NONE
    val refreshOff = importance(LIBRARY_REFRESH) == NotificationManager.IMPORTANCE_NONE
    return when {
        downloadsOff && refreshOff -> NotificationStatus.Off
        downloadsOff -> NotificationStatus.DownloadsOff
        refreshOff -> NotificationStatus.RefreshOff
        else -> NotificationStatus.On
    }
}
