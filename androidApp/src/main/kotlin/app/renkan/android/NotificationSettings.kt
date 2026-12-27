package app.renkan.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings

internal fun Activity.openNotificationSettings() {
    openNotificationSettings(
        notifications = {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        },
        appDetails = {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        },
    )
}

internal fun openNotificationSettings(notifications: () -> Unit, appDetails: () -> Unit) {
    if (!tryOpen(notifications)) tryOpen(appDetails)
}

private fun tryOpen(open: () -> Unit) = try {
    open()
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
