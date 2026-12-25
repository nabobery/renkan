package app.renkan.library.downloads

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The desktop has no metered signal, so it always reports an unmetered network and offers only pausing. See ADR 0031. */
class DesktopNetworkPolicy : CurrentNetwork {
    override val kind: StateFlow<NetworkKind> = MutableStateFlow(NetworkKind.Unmetered).asStateFlow()
}
