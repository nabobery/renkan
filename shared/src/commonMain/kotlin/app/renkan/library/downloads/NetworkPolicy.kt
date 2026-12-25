package app.renkan.library.downloads

/** The network the device has now, as its platform reports it. A platform with no metered signal reports [Unmetered]. */
enum class NetworkKind {
    /** Not metered, such as most Wi-Fi and Ethernet. */
    Unmetered,
    Metered,
    None,
    Unknown,
}

/** Why a download may not run now. */
enum class DownloadHold {
    /** The person paused downloads on this device. */
    Paused,
    NoNetwork,
    UnknownNetwork,

    /** The device downloads on unmetered networks only. */
    Metered,

    /** The device allows metered networks, but the title downloads on unmetered networks only. */
    MeteredForTitle,
}

/** Decides whether a download may run now. Reading never asks it. See ADR 0031. */
object NetworkPolicy {
    /** Null when a download may run now, or else the first reason it may not, in the order of [DownloadHold]. */
    fun hold(network: NetworkKind, unmeteredOnly: Boolean, titleOnlyUnmetered: Boolean, paused: Boolean): DownloadHold? = when {
        paused -> DownloadHold.Paused
        network == NetworkKind.None -> DownloadHold.NoNetwork
        network == NetworkKind.Unknown -> DownloadHold.UnknownNetwork
        network == NetworkKind.Unmetered -> null
        unmeteredOnly -> DownloadHold.Metered
        titleOnlyUnmetered -> DownloadHold.MeteredForTitle
        else -> null
    }
}
