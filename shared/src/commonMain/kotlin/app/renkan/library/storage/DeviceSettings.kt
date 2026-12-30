package app.renkan.library.storage

import app.renkan.library.downloads.Retention
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * A setting of this device, kept in the library but never backed up or exported. A setting without a row, or whose
 * row cannot be read, has its [default]. See ADR 0031.
 */
sealed class DeviceSetting<T>(internal val key: String, val default: T) {
    internal abstract fun encode(value: T): String

    /** Null when [stored] is not a value of this setting. */
    internal abstract fun decode(stored: String): T?

    /** Settings that can be applied directly. Download retention requires a confirmed preview. */
    sealed class Direct<T>(key: String, default: T) : DeviceSetting<T>(key, default)

    sealed class Switch(key: String, default: Boolean) : Direct<Boolean>(key, default) {
        override fun encode(value: Boolean) = value.toString()

        override fun decode(stored: String) = when (stored) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    /** Downloads run on unmetered networks only. On by default. */
    data object UnmeteredOnly : Switch("unmetered_only", default = true)

    /** No download runs until the person turns this off. Reading is never held. */
    data object DownloadsPaused : Switch("downloads_paused", default = false)

    data object DownloadRetention : DeviceSetting<Retention>("download_retention", Retention.Off) {
        override fun encode(value: Retention) = when (value) {
            Retention.Off -> "off"
            is Retention.AfterDelay -> "after:${value.delay.toIsoString()}"
            is Retention.LastPerTitle -> "last:${value.count}"
        }

        override fun decode(stored: String): Retention? = when (stored.substringBefore(':')) {
            "off" -> Retention.Off
            "after" -> Duration.parseIsoStringOrNull(stored.substringAfter(':'))
                ?.takeIf { it.isFinite() && it.isPositive() }?.let(Retention::AfterDelay)
            "last" -> stored.substringAfter(':').toIntOrNull()?.takeIf { it > 0 }?.let(Retention::LastPerTitle)
            else -> null
        }?.takeIf { encode(it) == stored }
    }

    /** How often the library is refreshed on a schedule. Off by default. See ADR 0035. */
    data object RefreshSchedule : Direct<RefreshInterval>("refresh_interval", default = RefreshInterval.Off) {
        override fun encode(value: RefreshInterval) = value.code

        override fun decode(stored: String) = RefreshInterval.entries.firstOrNull { it.code == stored }
    }

    /** Scheduled refreshes run on unmetered networks only, whatever the download settings say. On by default. */
    data object RefreshUnmeteredOnly : Switch("refresh_unmetered_only", default = true)

    /** Scheduled refreshes wait while the battery is low. On by default. */
    data object RefreshBatteryNotLow : Switch("refresh_battery_not_low", default = true)

    data object SetupCompleted : Switch("setup_completed", default = false)

    data object NotificationsRequested : Switch("notifications_requested", default = false)

    /** Where the desktop opens a reader window, as the last one was placed, or null until one was. See ADR 0046. */
    data object ReaderWindowBounds : DeviceSetting<WindowBounds?>("reader_window_bounds", default = null) {
        override fun encode(value: WindowBounds?) = value?.run { "$x,$y,$width,$height" }.orEmpty()

        override fun decode(stored: String): WindowBounds? {
            val parts = stored.split(',', limit = 5).map { it.toIntOrNull() ?: return null }
            if (parts.size != 4 || parts[2] <= 0 || parts[3] <= 0) return null
            return WindowBounds(parts[0], parts[1], parts[2], parts[3]).takeIf { encode(it) == stored }
        }
    }

    internal companion object {
        val all: List<DeviceSetting<*>>
            get() = listOf(
                UnmeteredOnly, DownloadsPaused, DownloadRetention,
                RefreshSchedule, RefreshUnmeteredOnly, RefreshBatteryNotLow,
                SetupCompleted, NotificationsRequested, ReaderWindowBounds,
            )
    }
}

/** A window's place on the desktop in the window system's units: its top left corner at ([x], [y]), [width] wide and [height] tall. */
data class WindowBounds(val x: Int, val y: Int, val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0) { "A window needs a positive size." }
    }
}

/** How often a scheduled refresh runs. [every] is null when it is off. */
enum class RefreshInterval(internal val code: String, val every: Duration?) {
    Off("off", null),
    TwelveHours("12h", 12.hours),
    Daily("1d", 1.days),
    TwoDays("2d", 2.days),
    ThreeDays("3d", 3.days),
    Weekly("7d", 7.days),
    ;

    companion object {
        /** The interval a schedule gets when the person turns it on. */
        val whenTurnedOn = Daily
    }
}

/** Whether a refresh asks to download the chapters it finds. Off unless the person asks for it per title. */
enum class NewChapterRule(internal val code: String) {
    Off("off"),
    Queue("queue"),
}

interface DeviceSettingsReader {
    operator fun <T> get(setting: DeviceSetting<T>): T

    /** Whether the edition's chapters download on unmetered networks only, whatever [DeviceSetting.UnmeteredOnly] says. */
    fun onlyUnmetered(editionId: EditionId): Boolean

    /** What a refresh does with the edition's new chapters. [NewChapterRule.Off] without a rule. */
    fun newChapters(editionId: EditionId): NewChapterRule
}

interface DeviceSettingsWriter : DeviceSettingsReader {
    operator fun <T> set(setting: DeviceSetting<T>, value: T)

    /**
     * Makes the edition download on unmetered networks only, or, with false, follow [DeviceSetting.UnmeteredOnly]
     * again. A title can only be stricter than the device. Removing the edition keeps its rule.
     *
     * @throws LibraryStaleStateException when the edition is missing or not in the library.
     */
    fun setOnlyUnmetered(editionId: EditionId, onlyUnmetered: Boolean)

    /**
     * Sets what a refresh does with the edition's new chapters. Removing the edition keeps the choice.
     *
     * @throws LibraryStaleStateException when the edition is missing or not in the library.
     */
    fun setNewChapters(editionId: EditionId, rule: NewChapterRule)
}
