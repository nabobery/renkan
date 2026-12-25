package app.renkan.library.downloads

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopNetworkPolicyTest {
    @Test
    fun theDesktopAlwaysReportsAnUnmeteredNetwork() {
        val network: CurrentNetwork = DesktopNetworkPolicy()
        assertEquals(NetworkKind.Unmetered, network.kind.value)
    }
}
