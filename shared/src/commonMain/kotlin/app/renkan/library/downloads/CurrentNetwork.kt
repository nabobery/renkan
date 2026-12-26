package app.renkan.library.downloads

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/** The network this device has now, for [NetworkPolicy] to decide on. See ADR 0033. */
interface CurrentNetwork {
    val kind: StateFlow<NetworkKind>

    /** Wait for the first report, which can itself be unknown on a platform with callbacks. */
    suspend fun awaitInitialReport() {
        kind.first { it != NetworkKind.Unknown }
    }
}
