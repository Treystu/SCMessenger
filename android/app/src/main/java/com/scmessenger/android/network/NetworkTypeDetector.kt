package com.scmessenger.android.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.scmessenger.android.transport.NetworkType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * P0_ANDROID_007: Detects current network type and identifies carrier-level restrictions.
 *
 * Used by DiagnosticsReporter to provide actionable recommendations
 * (e.g., suggesting WebSocket fallback if cellular ports are blocked).
 */
@Singleton
class NetworkTypeDetector @Inject constructor(
    @ApplicationContext private val context: Context
) {
    // Lazy: see NetworkDetector.kt for why this must not resolve during
    // construction (JVM unit tests construct MeshRepository, and therefore
    // this class, with a Context mock that has no getSystemService stub).
    private val connectivityManager: ConnectivityManager by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    suspend fun detectNetworkType(): NetworkType {
        val network = connectivityManager.activeNetwork ?: return NetworkType.UNKNOWN
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return NetworkType.UNKNOWN

        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    NetworkType.WIFI_RESTRICTED
                } else {
                    NetworkType.WIFI
                }
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                when {
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ->
                        NetworkType.CELLULAR_NO_INTERNET
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                        isCellularPortRestricted() ->
                        NetworkType.CELLULAR_RESTRICTED
                    else -> NetworkType.CELLULAR
                }
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkType.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkType.VPN
            else -> NetworkType.UNKNOWN
        }
    }

    /** Heuristic: check if the cellular network blocks non-standard ports (9001, 9010). */
    private suspend fun isCellularPortRestricted(): Boolean {
        // FARM-PROFILE CURE F2 (#830 c.7610863756): in a LAN_ONLY build
        // this heuristic never runs — it dials 8.8.8.8, and the farm
        // profile permits zero non-LAN dials. No probe evidence is
        // reported as "not restricted" rather than fabricating a reading.
        if (com.scmessenger.android.BuildConfig.LAN_ONLY) return false
        return isPortBlocked("8.8.8.8", 9001) && isPortBlocked("8.8.8.8", 9010)
    }

    suspend fun isCellularNetwork(): Boolean {
        val type = detectNetworkType()
        return type == NetworkType.CELLULAR || type == NetworkType.CELLULAR_RESTRICTED
    }

    /**
     * Issue 6: pinned to Dispatchers.IO — the connect can block for up to 3s
     * and must never run on the caller's dispatcher thread directly.
     */
    suspend fun isPortBlocked(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        try {
            val socket = java.net.Socket()
            socket.connect(java.net.InetSocketAddress(host, port), 3000)
            socket.close()
            false // Port is open
        } catch (e: Exception) {
            true // Port is blocked
        }
    }
}
