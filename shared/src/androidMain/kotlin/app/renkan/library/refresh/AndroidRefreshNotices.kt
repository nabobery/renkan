package app.renkan.library.refresh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import app.renkan.library.AndroidNotificationChannels.LIBRARY_REFRESH
import app.renkan.library.notificationsEnabled

/**
 * Posts refresh notices in one channel of their own, under one notification ID, so each replaces the one before. The
 * job never asks for the permission to post: without it, or with the channel turned off, nothing is posted.
 * [icon] is the small icon of the notice.
 */
class AndroidRefreshNotices(private val context: Context, private val icon: Int) : RefreshNotices {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(NotificationChannel(LIBRARY_REFRESH, "Library refresh", NotificationManager.IMPORTANCE_LOW).apply {
            description = "New chapters and titles that could not be refreshed"
        })
    }

    override fun post(notice: RefreshNotice) {
        if (!mayPost()) return
        val opening = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
            PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val notification = Notification.Builder(context, LIBRARY_REFRESH)
            .setSmallIcon(icon)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setContentIntent(opening)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // The permission was taken back meanwhile. The notice is not posted.
        }
    }

    private fun mayPost(): Boolean = context.notificationsEnabled(manager) &&
        manager.getNotificationChannel(LIBRARY_REFRESH)?.importance != NotificationManager.IMPORTANCE_NONE

    private companion object {
        const val NOTIFICATION_ID = 1_035
    }
}
