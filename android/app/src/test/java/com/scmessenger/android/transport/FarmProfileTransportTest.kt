package com.scmessenger.android.transport

import android.content.Context
import com.scmessenger.android.BuildConfig
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FARM-PROFILE UNIFICATION (#830 c.7610863756), F3 + the F2 probe choke
 * point: in a LAN_ONLY build the transport priority is the single LAN TCP
 * entry (no quic/wss/ws race for bootstrap to log or follow), and the
 * shared port probe drops non-LAN targets before any socket opens.
 * Assertions are flavor-aware so the suite stays green on both flavors;
 * the drive's suite runs the lanonly flavor.
 */
class FarmProfileTransportTest {

    private val detector = NetworkDetector(mockk<Context>(relaxed = true))

    @Test
    fun transportPriorityMatchesBuildProfile() {
        val priority = detector.getTransportPriority()
        if (BuildConfig.LAN_ONLY) {
            assertEquals(listOf(FallbackTransport.TCP), priority)
        } else {
            // Stock: the internet priority ladder for the default
            // (UNKNOWN) network type — more than the LAN profile's one.
            assertTrue(priority.size > 1)
            assertTrue(priority.contains(FallbackTransport.QUIC))
        }
    }

    @Test
    fun probePortsNeverDialsOffLanInLanOnlyBuild() = runBlocking {
        val targets = listOf("8.8.8.8" to 9001, "127.0.0.1" to 59998)
        val results = detector.probePorts(targets, timeoutMs = 500)
        if (BuildConfig.LAN_ONLY) {
            assertFalse(
                "8.8.8.8 must be dropped before dialing in the farm profile",
                results.containsKey("8.8.8.8:9001")
            )
            // The LAN target is probed (and honestly reported closed).
            assertEquals(false, results["127.0.0.1:59998"])
        } else {
            assertTrue(results.containsKey("127.0.0.1:59998"))
        }
    }
}
