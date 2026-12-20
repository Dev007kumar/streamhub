package com.example.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Monitors real-time connectivity, transport type, VPN state, metered status, and estimated
 * downstream bandwidth via [ConnectivityManager.NetworkCallback]. Emits reconnect and
 * network-change events so SiteHub can auto-flush stale DNS caches and retry offline tabs.
 */
class NetworkMonitor(context: Context) {

    enum class Transport {
        WIFI,
        CELLULAR,
        ETHERNET,
        OTHER,
        OFFLINE
    }

    data class NetworkStatus(
        val isOnline: Boolean = true,
        val transport: Transport = Transport.OTHER,
        val isMetered: Boolean = false,
        val isVpnActive: Boolean = false,
        val downstreamKbps: Int = 0
    ) {
        fun shortLabel(): String {
            if (!isOnline) return "Offline"
            val parts = mutableListOf<String>()
            parts.add(
                when (transport) {
                    Transport.WIFI -> "Wi-Fi"
                    Transport.CELLULAR -> "Mobile"
                    Transport.ETHERNET -> "Ethernet"
                    Transport.OTHER -> "Online"
                    Transport.OFFLINE -> "Offline"
                }
            )
            if (isVpnActive) parts.add("VPN")
            if (downstreamKbps >= 1000) {
                parts.add("${downstreamKbps / 1000} Mbps")
            }
            return parts.joinToString(" • ")
        }
    }

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _status = MutableStateFlow(readCurrentStatus())
    val status: StateFlow<NetworkStatus> = _status.asStateFlow()

    private val _reconnectedEvents = MutableSharedFlow<NetworkStatus>(extraBufferCapacity = 4)
    val reconnectedEvents: SharedFlow<NetworkStatus> = _reconnectedEvents.asSharedFlow()

    private val _networkChangedEvents = MutableSharedFlow<NetworkStatus>(extraBufferCapacity = 4)
    val networkChangedEvents: SharedFlow<NetworkStatus> = _networkChangedEvents.asSharedFlow()

    private val registered = AtomicBoolean(false)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            publishCurrent()
        }

        override fun onLost(network: Network) {
            publishCurrent()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            publishCurrent()
        }
    }

    fun start() {
        if (!registered.compareAndSet(false, true)) return
        publishCurrent()
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            connectivityManager.registerNetworkCallback(request, callback)
        }.onFailure {
            registered.set(false)
        }
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
    }

    private fun publishCurrent() {
        val prev = _status.value
        val next = readCurrentStatus()
        _status.value = next

        val transportOrVpnChanged = prev.transport != next.transport || prev.isVpnActive != next.isVpnActive
        if (transportOrVpnChanged) {
            _networkChangedEvents.tryEmit(next)
        }
        if (!prev.isOnline && next.isOnline) {
            _reconnectedEvents.tryEmit(next)
        }
    }

    private fun readCurrentStatus(): NetworkStatus {
        return runCatching {
            val active = connectivityManager.activeNetwork
            val caps = active?.let { connectivityManager.getNetworkCapabilities(it) }
            if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                NetworkStatus(isOnline = false, transport = Transport.OFFLINE)
            } else {
                val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                val transport = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Transport.WIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Transport.CELLULAR
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Transport.ETHERNET
                    else -> Transport.OTHER
                }
                val isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                val downKbps = caps.linkDownstreamBandwidthKbps.coerceAtLeast(0)
                NetworkStatus(
                    isOnline = true,
                    transport = transport,
                    isMetered = isMetered,
                    isVpnActive = isVpn,
                    downstreamKbps = downKbps
                )
            }
        }.getOrElse {
            NetworkStatus(isOnline = true, transport = Transport.OTHER)
        }
    }
}
