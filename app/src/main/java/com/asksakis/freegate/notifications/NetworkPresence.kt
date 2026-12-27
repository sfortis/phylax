package com.asksakis.freegate.notifications

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks the networks a [ConnectivityManager.NetworkCallback] reports, to tell
 * when the last one that can carry traffic is gone.
 *
 * A socket cannot show this while a VPN is active: the VPN interface stays up without a
 * network below it, so the socket stays open and only a missed ping reveals the loss.
 */
internal class NetworkPresence<N : Any>(private val carriesTraffic: (N) -> Boolean) {

    private val networks = ConcurrentHashMap.newKeySet<N>()

    fun available(network: N) {
        networks.add(network)
    }

    /** Returns true when no usable network is left. */
    fun lost(network: N): Boolean {
        networks.remove(network)
        return isOffline()
    }

    fun isOffline(): Boolean = networks.none(carriesTraffic)
}

/** False for a mobile network that serves only calls and messages: it has no Internet capability. */
internal fun ConnectivityManager.carriesTraffic(network: Network): Boolean {
    val caps = getNetworkCapabilities(network) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
}
