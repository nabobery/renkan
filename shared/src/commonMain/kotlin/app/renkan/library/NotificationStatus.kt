package app.renkan.library

enum class NotificationStatus {
    NotApplicable, On, DownloadsOff, RefreshOff, Off;

    val downloadsOff get() = this == DownloadsOff || this == Off
    val refreshOff get() = this == RefreshOff || this == Off
}
