package app.renkan.library.storage

/**
 * A setting of this device, kept in the library but never backed up or exported. A setting without a row, or whose
 * row cannot be read, has its [default]. See ADR 0031.
 */
sealed class DeviceSetting<T>(internal val key: String, val default: T) {
    internal abstract fun encode(value: T): String

    /** Null when [stored] is not a value of this setting. */
    internal abstract fun decode(stored: String): T?

    sealed class Switch(key: String, default: Boolean) : DeviceSetting<Boolean>(key, default) {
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

    internal companion object {
        val all: List<DeviceSetting<*>> get() = listOf(UnmeteredOnly, DownloadsPaused)
    }
}

interface DeviceSettingsReader {
    operator fun <T> get(setting: DeviceSetting<T>): T

    /** Whether the edition's chapters download on unmetered networks only, whatever [DeviceSetting.UnmeteredOnly] says. */
    fun onlyUnmetered(editionId: EditionId): Boolean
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
}
