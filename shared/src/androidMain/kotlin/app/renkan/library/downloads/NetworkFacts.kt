package app.renkan.library.downloads

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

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

/** From API 29, Android also takes a VPN app's own declaration of whether it is metered, and Renkan follows what Android reports. */
private const val VPN_METERING_SDK = 29

/**
 * The kind of the default network, or [NetworkKind.None] when there is none. A captive portal that has not been validated
 * is unknown. A network that is not validated for another reason is classified like a validated one, since some networks
 * block Android's check and would otherwise never download. Before API 29 a VPN counts as metered by Renkan's own choice,
 * since Android then goes only by the networks the VPN app says it runs over. See ADR 0033.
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
 * Only a callback makes the kind known: Android may still be about to report a change of the network read at the
 * start, so that read can only tell there is none. It counts only until the first event, which always takes precedence.
 */
internal class DefaultNetworkTracker(private val sdk: Int) {
    private var current: Long? = null
    private val firstReport = CompletableDeferred<Unit>()
    private val state = MutableStateFlow(NetworkKind.Unknown)

    val kind: StateFlow<NetworkKind> = state.asStateFlow()

    suspend fun awaitInitialReport() = firstReport.await()

    /** Starts from whether the device had a default network when it was read: none without one, else still unknown. */
    @Synchronized
    fun start(hasNetwork: Boolean): NetworkKind {
        if (!firstReport.isCompleted && !hasNetwork) state.value = NetworkKind.None
        return state.value
    }

    @Synchronized
    fun changed(handle: Long, facts: NetworkFacts): NetworkKind {
        current = handle
        state.value = networkKind(facts, sdk)
        firstReport.complete(Unit)
        return state.value
    }

    /** [NetworkKind.None] when [handle] was the default network, or null when it no longer was. */
    @Synchronized
    fun lost(handle: Long): NetworkKind? {
        val lost = current == handle
        if (lost) {
            current = null
            state.value = NetworkKind.None
        }
        firstReport.complete(Unit)
        return if (lost) state.value else null
    }
}

/**
 * Registers for the default network's events, then reads whether there is a default network at all. It unregisters
 * once however often it is closed, and once when the read fails.
 */
internal class NetworkWatch(
    tracker: DefaultNetworkTracker,
    register: () -> Unit,
    private val unregister: () -> Unit,
    hasNetwork: () -> Boolean,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    init {
        register()
        try {
            tracker.start(hasNetwork())
        } catch (failure: Throwable) {
            try {
                close()
            } catch (unregistering: Throwable) {
                failure.addSuppressed(unregistering)
            }
            throw failure
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) unregister()
    }
}
