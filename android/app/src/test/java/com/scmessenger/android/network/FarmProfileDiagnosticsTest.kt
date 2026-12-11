package com.scmessenger.android.network

import android.content.Context
import android.net.ConnectivityManager
import com.scmessenger.android.BuildConfig
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * FARM-PROFILE UNIFICATION (#830 c.7610863756), F2: the field build's
 * Network Diagnostics stage ran port tests to 8.8.8.8 (80, 9001, 9010)
 * plus internet/DNS stages on a farm LAN with no internet. In a LAN_ONLY
 * build those stages must not run at all: they report not-measured
 * (empty), and the node stage keeps only LAN targets. This test runs
 * only where the profile is compiled in (the drive's suite is the
 * lanonly flavor); the standard flavor keeps the stock stages.
 */
class FarmProfileDiagnosticsTest {

    @Before
    fun onlyInLanOnlyBuilds() {
        assumeTrue(BuildConfig.LAN_ONLY)
    }

    @Test
    fun connectivityStagesDoNotRunOffLan() = runBlocking {
        // No active network: type/restriction reads settle locally, so the
        // only sockets this test can open are the node-stage probes.
        val connectivityManager = mockk<ConnectivityManager>(relaxed = true)
        every { connectivityManager.activeNetwork } returns null
        val context = mockk<Context>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        val diagnostics = NetworkDiagnostics(context)
        val results = diagnostics.testNetworkConnectivity(
            relayEndpoints = mapOf(
                "public-dns" to ("8.8.8.8" to 9001),
                "loopback-node" to ("127.0.0.1" to 59998)
            )
        )
        // Internet stages: not run, reported as not-measured.
        assertTrue(results.portReachability.isEmpty())
        assertTrue(results.dnsResolution.isEmpty())
        assertEquals(false, results.internetConnectivity)
        // Node stage: the off-LAN target is dropped before dialing; the
        // LAN target is probed and honestly reported unreachable.
        assertEquals(setOf("loopback-node"), results.relayConnectivity.keys)
        assertEquals(false, results.relayConnectivity["loopback-node"])
    }
}
