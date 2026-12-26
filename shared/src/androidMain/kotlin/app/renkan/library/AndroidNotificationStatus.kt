package app.renkan.library

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import app.renkan.library.AndroidNotificationChannels.DOWNLOADS
import app.renkan.library.AndroidNotificationChannels.LIBRARY_REFRESH

fun androidNotificationStatus(context: Context): NotificationStatus {
    val manager = context.getSystemService(NotificationManager::class.java)
    return notificationStatus(context.notificationsEnabled(manager)) { manager.getNotificationChannel(it)?.importance }
}

internal fun Context.notificationsEnabled(manager: NotificationManager): Boolean {
    val permissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    return notificationsEnabled(permissionGranted, manager::areNotificationsEnabled)
}

internal fun notificationsEnabled(permissionGranted: Boolean, managerEnabled: () -> Boolean): Boolean =
    permissionGranted && managerEnabled()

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
