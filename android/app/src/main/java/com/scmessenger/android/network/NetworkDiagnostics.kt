package com.scmessenger.android.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.scmessenger.android.BuildConfig
import com.scmessenger.android.transport.NetworkType
import com.scmessenger.android.utils.LanOnlyPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * P0_ANDROID_007: Comprehensive network diagnostics.
 *
 * Performs multi-stage connectivity testing (Internet, DNS, Ports, Relays)
 * to provide detailed failure reasons instead of generic "Network error".
 */
@Singleton
class NetworkDiagnostics @Inject constructor(
    @ApplicationContext private val context: Context
) {
    // Lazy: see NetworkDetector.kt for why this must not resolve during
    // construction (JVM unit tests construct MeshRepository, and therefore
    // this class, with a Context mock that has no getSystemService stub).
    private val connectivityManager: ConnectivityManager by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    data class NetworkTestResults(
        val internetConnectivity: Boolean = false,
        val dnsResolution: Map<String, Boolean> = emptyMap(),
        val portReachability: Map<Int, Boolean> = emptyMap(),
        val relayConnectivity: Map<String, Boolean> = emptyMap(),
        /**
         * Whether the relay stage probed anything at all (#797).
         *
         * An empty [relayConnectivity] with this false means "not measured". It must never be
         * read as a pass: before #797 the summary log rendered an empty stage as `ok`.
         */
        val relayProbed: Boolean = false,
        val networkType: NetworkType = NetworkType.UNKNOWN,
        val restrictions: List<String> = emptyList()
    )

    /**
     * Run every stage.
     *
     * [relayEndpoints] is the store-and-forward probe's target set, fed from live state by the
     * caller (`host -> (host, port)`). It defaults to empty because this class holds no peer
     * knowledge; an empty set is reported as [DiagnosticsStageSummary.NOT_PROBED] rather than
     * silently reading as a pass (#797).
     */
    suspend fun testNetworkConnectivity(
        relayEndpoints: Map<String, Pair<String, Int>> = emptyMap()
    ): NetworkTestResults = withContext(Dispatchers.IO) {
        val relayConnectivity = testRelaySpecificConnectivity(relayEndpoints)
        // FARM-PROFILE CURE F2 (#830 c.7610863756): in a LAN_ONLY build the
        // internet stages do not run AT ALL — no HTTPS probe to a public
        // host, no public DNS lookups, no port tests to 8.8.8.8. The bar is
        // zero non-LAN dials in the farm profile, and a diagnostics probe
        // is still a dial. The stages report as not-measured (empty maps),
        // never as passes; the node stage below still runs, LAN-filtered.
        val results = if (BuildConfig.LAN_ONLY) {
            NetworkTestResults(
                internetConnectivity = false,
                dnsResolution = emptyMap(),
                portReachability = emptyMap(),
                relayConnectivity = relayConnectivity,
                relayProbed = relayEndpoints.isNotEmpty(),
                networkType = detectNetworkType(),
                restrictions = detectNetworkRestrictions()
            )
        } else {
            NetworkTestResults(
                internetConnectivity = testInternetConnectivity(),
                dnsResolution = testDnsResolution(),
                portReachability = testCommonPorts(),
                relayConnectivity = relayConnectivity,
                relayProbed = relayEndpoints.isNotEmpty(),
                networkType = detectNetworkType(),
                restrictions = detectNetworkRestrictions()
            )
        }
        Timber.i("Network Diagnostics complete: internet=%b dns=%s ports=%s relay=%s type=%s",
            results.internetConnectivity,
            DiagnosticsStageSummary.describe(results.dnsResolution),
            DiagnosticsStageSummary.describe(
                results.portReachability.mapKeys { it.key.toString() }
            ),
            DiagnosticsStageSummary.describe(results.relayConnectivity, results.relayProbed),
            results.networkType
        )
        results
    }

    private fun testInternetConnectivity(): Boolean {
        // FIELD-RCA3 CURE D4 (#830 c.7635824026): stage-level refusal.
        // The entry gate in testNetworkConnectivity already skips this
        // stage in LAN_ONLY builds; the stage itself now also refuses,
        // so no future caller or entry refactor can re-arm an off-LAN
        // dial from here. Reports not-measured (false), never a pass.
        if (BuildConfig.LAN_ONLY) return false
        return try {
            val url = URL("https://www.google.com")
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.requestMethod = "HEAD"
            connection.instanceFollowRedirects = true
            val code = connection.responseCode
            connection.disconnect()
            code in 200..399
        } catch (e: Exception) {
            Timber.d("Internet connectivity test failed: %s", e.message)
            false
        }
    }

    private fun testDnsResolution(): Map<String, Boolean> {
        // FIELD-RCA3 CURE D4: stage-level LAN_ONLY refusal (see
        // testInternetConnectivity). Not-measured = empty map.
        if (BuildConfig.LAN_ONLY) return emptyMap()
        val domains = listOf(
            "google.com",
            "cloudflare.com",
            "github.com"
        )
        return domains.associateWith { domain ->
            try {
                InetAddress.getByName(domain)
                true
            } catch (e: Exception) {
                Timber.d("DNS test failed for %s: %s", domain, e.message)
                false
            }
        }
    }

    private fun testCommonPorts(): Map<Int, Boolean> {
        // FIELD-RCA3 CURE D4: stage-level LAN_ONLY refusal (see
        // testInternetConnectivity). This stage dials 8.8.8.8; the one
        // firing in the 2026-12-11 field log came through the export
        // path on the previous build, whose only gate was at the entry.
        // Not-measured = empty map.
        if (BuildConfig.LAN_ONLY) return emptyMap()
        val ports = listOf(80, 443, 9001, 9010)
        return ports.associateWith { port ->
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress("8.8.8.8", port), 3000)
                socket.close()
                true
            } catch (e: Exception) {
                Timber.d("Port test failed for %d: %s", port, e.message)
                false
            }
        }
    }

    private fun testRelaySpecificConnectivity(
        relayEndpoints: Map<String, Pair<String, Int>>
    ): Map<String, Boolean> {
        // FARM-PROFILE CURE F2: in a LAN_ONLY build a node probe target
        // whose host is not a LAN address is not dialed at all (it is
        // dropped from the stage, so it cannot read as a failure either).
        val endpoints = if (BuildConfig.LAN_ONLY) {
            relayEndpoints.filterValues { (host, _) -> LanOnlyPolicy.isLanHost(host) }
        } else {
            relayEndpoints
        }
        return endpoints.mapValues { (_, hostPort) ->
            val (host, port) = hostPort
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress(host, port), 5000)
                socket.close()
                true
            } catch (e: Exception) {
                Timber.d("Relay connectivity test failed for %s:%d: %s", host, port, e.message)
                false
            }
        }
    }

    private fun detectNetworkType(): NetworkType {
        val network = connectivityManager.activeNetwork ?: return NetworkType.UNKNOWN
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return NetworkType.UNKNOWN
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkType.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkType.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkType.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkType.VPN
            else -> NetworkType.UNKNOWN
        }
    }

    private fun detectNetworkRestrictions(): List<String> {
        val restrictions = mutableListOf<String>()
        val network = connectivityManager.activeNetwork ?: return restrictions
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return restrictions

        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            restrictions.add("No internet capability")
        }
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            restrictions.add("Internet not validated by OS")
        }
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            // Heuristic: check if common relay ports are blocked on this cellular network.
            // FARM-PROFILE CURE F2: never in a LAN_ONLY build — the probe
            // dials 8.8.8.8, and the farm profile permits zero non-LAN dials.
            if (!BuildConfig.LAN_ONLY && !isPortOpen("8.8.8.8", 9001)) {
                restrictions.add("Cellular network likely blocking non-standard ports")
            }
        }
        return restrictions
    }

    private fun isPortOpen(host: String, port: Int): Boolean {
        return try {
            val socket = Socket()
            socket.connect(InetSocketAddress(host, port), 2000)
            socket.close()
            true
        } catch (e: Exception) {
            false
        }
    }
}
