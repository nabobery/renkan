package app.renkan.library.downloads

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.flow.StateFlow

/**
 * Reports the kind of Android's default network, from the moment it is made until it is closed. See ADR 0033.
 */
class AndroidNetworkPolicy @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE) constructor(context: Context) :
    CurrentNetwork, AutoCloseable {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val tracker = DefaultNetworkTracker(Build.VERSION.SDK_INT)
    override val kind: StateFlow<NetworkKind> = tracker.kind

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            tracker.changed(network.networkHandle, capabilities.facts())
        }

        override fun onLost(network: Network) {
            tracker.lost(network.networkHandle)
        }
    }

    private val watch: NetworkWatch

    init {
        watch = NetworkWatch(
            tracker,
            register = { connectivity.registerDefaultNetworkCallback(callback) },
            unregister = { connectivity.unregisterNetworkCallback(callback) },
            snapshot = {
                val active = connectivity.activeNetwork
                active?.networkHandle to active?.let { connectivity.getNetworkCapabilities(it) }?.facts()
            },
        )
    }

    override fun close() = watch.close()

    private fun NetworkCapabilities.facts() = NetworkFacts(
        internet = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        validated = hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        captivePortal = hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
        notMetered = hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        vpn = hasTransport(NetworkCapabilities.TRANSPORT_VPN),
    )
}
