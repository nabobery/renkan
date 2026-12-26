package app.renkan.library

import android.app.NotificationManager
import android.content.Context
import app.renkan.library.refresh.AndroidRefreshNotices

fun androidNotificationStatus(context: Context): NotificationStatus {
    val manager = context.getSystemService(NotificationManager::class.java)
    return notificationStatus(manager.areNotificationsEnabled()) { manager.getNotificationChannel(it)?.importance }
}

internal fun notificationStatus(enabled: Boolean, importance: (String) -> Int?): NotificationStatus {
    if (!enabled || importance("downloads") == NotificationManager.IMPORTANCE_NONE ||
        importance(AndroidRefreshNotices.CHANNEL) == NotificationManager.IMPORTANCE_NONE
    ) return NotificationStatus.Off
    return NotificationStatus.On
}
