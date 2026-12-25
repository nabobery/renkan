package app.renkan.library.downloads

/** What Android reports of a network, without its platform types. */
internal data class NetworkFacts(
    /** `NET_CAPABILITY_INTERNET`. */
    val internet: Boolean,
    /** `NET_CAPABILITY_VALIDATED`. */
    val validated: Boolean,
    /** `NET_CAPABILITY_CAPTIVE_PORTAL`. */
    val captivePortal: Boolean,
    /** `NET_CAPABILITY_NOT_METERED`, which Ethernet has too. */
    val notMetered: Boolean,
    /** `TRANSPORT_VPN`. */
    val vpn: Boolean,
)

/** From API 29, Android counts a VPN as metered unless it says otherwise, or takes metering from the networks under it. */
private const val VPN_METERING_SDK = 29

/**
 * The kind of the default network, or [NetworkKind.None] when there is none. A captive portal that has not been validated
 * is unknown. A network that is not validated for another reason is classified like a validated one, since some networks
 * block Android's check and would otherwise never download. Before API 29 a VPN can't tell whether the network under it
 * is metered, so it counts as metered. See ADR 0033.
 */
internal fun networkKind(facts: NetworkFacts?, sdk: Int): NetworkKind = when {
    facts == null || !facts.internet -> NetworkKind.None
    facts.captivePortal && !facts.validated -> NetworkKind.Unknown
    facts.vpn && sdk < VPN_METERING_SDK -> NetworkKind.Metered
    facts.notMetered -> NetworkKind.Unmetered
    else -> NetworkKind.Metered
}

/**
 * Follows the events of the default-network callback. A change names the default network, so it replaces the one before.
 * A loss counts only for the current default, because the loss of an old default can arrive after the new one's change.
 */
internal class DefaultNetworkTracker(private val sdk: Int) {
    private var current: Long? = null

    @Volatile
    var kind: NetworkKind = NetworkKind.Unknown
        private set

    /** Starts from the default network as it is now: [handle] null when there is none, [facts] null when it can't be read. */
    @Synchronized
    fun start(handle: Long?, facts: NetworkFacts?): NetworkKind {
        current = handle
        kind = when {
            handle == null -> NetworkKind.None
            facts == null -> NetworkKind.Unknown
            else -> networkKind(facts, sdk)
        }
        return kind
    }

    @Synchronized
    fun changed(handle: Long, facts: NetworkFacts): NetworkKind {
        current = handle
        kind = networkKind(facts, sdk)
        return kind
    }

    /** [NetworkKind.None] when [handle] was the default network, or null when it no longer was. */
    @Synchronized
    fun lost(handle: Long): NetworkKind? {
        if (current != handle) return null
        current = null
        kind = NetworkKind.None
        return kind
    }
}
