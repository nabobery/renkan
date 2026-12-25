package app.renkan.library.downloads

import kotlinx.coroutines.flow.StateFlow

/** The network this device has now, for [NetworkPolicy] to decide on. See ADR 0033. */
interface CurrentNetwork {
    val kind: StateFlow<NetworkKind>
}
