package com.scmessenger.android.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FARM-PROFILE UNIFICATION (#830 c.7610863756): pins for the policy pieces
 * the F2/F5 cures are built from. Pure JVM.
 */
class FarmProfilePolicyTest {

    // ---- F5: the SubnetProbe target set in the farm profile --------------

    @Test
    fun probePortsAreExactlyTheCuredLanPorts() {
        assertEquals(LanOnlyPolicy.LAN_PORTS, LanOnlyPolicy.LAN_PROBE_PORTS.toSet())
        assertEquals(9001, LanOnlyPolicy.LAN_PROBE_PORTS.first())
    }

    @Test
    fun probePortsExcludeTheWebSocketPort() {
        // 9002 is the WS listener: excluded from the C-01 dial set, so it
        // leaves the probe set too — a probe hit must be bare-TCP dialable.
        assertFalse(9002 in LanOnlyPolicy.LAN_PROBE_PORTS)
        assertFalse(9002 in LanOnlyPolicy.LAN_PORTS)
    }

    // ---- F2: what counts as a LAN host for probing ------------------------

    @Test
    fun lanHostAcceptsLanAddresses() {
        assertTrue(LanOnlyPolicy.isLanHost("192.168.0.136"))
        assertTrue(LanOnlyPolicy.isLanHost("10.0.2.15"))
        assertTrue(LanOnlyPolicy.isLanHost("172.20.0.1"))
        assertTrue(LanOnlyPolicy.isLanHost("169.254.1.1"))
        assertTrue(LanOnlyPolicy.isLanHost("127.0.0.1"))
        assertTrue(LanOnlyPolicy.isLanHost("fe80::1"))
        assertTrue(LanOnlyPolicy.isLanHost("[fd00::7]"))
    }

    @Test
    fun lanHostRejectsOffLanTargets() {
        // The field build's diagnostics stage dialed this on three ports.
        assertFalse(LanOnlyPolicy.isLanHost("8.8.8.8"))
        assertFalse(LanOnlyPolicy.isLanHost("1.1.1.1"))
        // A globally-routable IPv6 (the F1 listener shape) is not a LAN host.
        assertFalse(LanOnlyPolicy.isLanHost("2600:380::1"))
        // CGNAT shared space is a carrier network, not the local LAN.
        assertFalse(LanOnlyPolicy.isLanHost("100.64.0.1"))
        // Hostnames are not LAN-verifiable: they may resolve off-LAN.
        assertFalse(LanOnlyPolicy.isLanHost("google.com"))
        assertFalse(LanOnlyPolicy.isLanHost("relay.example"))
        assertFalse(LanOnlyPolicy.isLanHost(""))
    }
}
