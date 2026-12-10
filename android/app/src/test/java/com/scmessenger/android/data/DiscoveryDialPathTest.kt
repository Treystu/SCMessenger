package com.scmessenger.android.data

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import com.scmessenger.android.transport.MdnsServiceDiscovery
import com.scmessenger.android.transport.SubnetProbe
import com.scmessenger.android.utils.LanOnlyPolicy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hermetic repository: native managers cannot load on the JVM test tier. */
private class HermeticDialRepo(context: Context) : MeshRepository(context) {
    override fun initializeManagers() { /* native managers unavailable on JVM */ }
}

/**
 * Census C-01 (#831) — discovery-to-dial path, exercised end to end at the
 * JVM level: the exact addresses the two LAN discovery feeds produce
 * (subnet-probe candidates, mDNS pinned multiaddrs) must pass the LAN-only
 * dial policy AND reach the SwarmBridge through MeshRepository.dial();
 * non-LAN addresses must be stopped at the gate.
 *
 * Regression history: the first E4 policy admitted only ports {9001, 9002}
 * while the mesh listens on 9001 + COMMON_PORTS {443, 80, 8080, 9090} and
 * 9002 is the undialable WebSocket port — every first-contact dial to an
 * adaptive-listener peer was silently skipped, and the farm phones stopped
 * detecting each other (owner report, 2026-12-10).
 */
class DiscoveryDialPathTest {

    private val peerId = "12D3KooWDpJ7As7BWAwRMfu1VU2WCqNjvq387JEYKDBj4kx6nXTN"
    private val farmHost = "192.168.0.136"

    private val testRoot = File(
        System.getProperty("user.dir") ?: ".",
        "build/tmp/discovery-dial-tests"
    ).apply { mkdirs() }

    private fun fakeContext(filesDir: File): Context =
        mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns filesDir
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns
                mockk<ConnectivityManager>(relaxed = true)
            every { getSharedPreferences(any(), any()) } returns
                mockk<SharedPreferences>(relaxed = true)
        }

    private fun repoWithBridge(bridge: uniffi.api.SwarmBridge): MeshRepository {
        val repo = HermeticDialRepo(fakeContext(testRoot))
        val field = MeshRepository::class.java.getDeclaredField("swarmBridge")
        field.isAccessible = true
        field.set(repo, bridge)
        return repo
    }

    // ---- Subnet probe candidates -> policy --------------------------------

    @Test
    fun everyProbeDialCandidatePassesTheLanPolicy() {
        for (port in SubnetProbe.RAW_TCP_PORTS) {
            val candidate = SubnetProbe.dialCandidateFor(farmHost, port)
            assertNotNull("probe must synthesize a candidate for raw-TCP port $port", candidate)
            assertTrue(
                "probe candidate $candidate must be admissible in a LAN_ONLY build",
                LanOnlyPolicy.isLanDialAddress(candidate!!)
            )
        }
        // The WebSocket port is not dialable as bare TCP: no candidate.
        assertNull(SubnetProbe.dialCandidateFor(farmHost, SubnetProbe.WEBSOCKET_PORT))
    }

    // ---- mDNS pinned multiaddr -> policy ---------------------------------

    @Test
    fun mdnsMultiaddrUsesTheHostsOwnFamilyAndPassesThePolicy() {
        val v4 = MdnsServiceDiscovery.lanMultiaddrFor(farmHost, 9001, peerId)
        assertEquals("/ip4/$farmHost/tcp/9001/p2p/$peerId", v4)
        assertTrue(LanOnlyPolicy.isLanDialAddress(v4))

        // The C-01 defect shape: an IPv6 literal must NOT be embedded in an
        // /ip4/ multiaddr; the /ip6/ form is well-formed and admissible.
        val v6 = MdnsServiceDiscovery.lanMultiaddrFor("fe80::abcd:1", 9001, peerId)
        assertEquals("/ip6/fe80::abcd:1/tcp/9001/p2p/$peerId", v6)
        assertTrue(LanOnlyPolicy.isLanDialAddress(v6))
    }

    @Test
    fun mdnsHostSelectionPrefersIpv4() {
        val v6 = InetAddress.getByName("fe80::abcd:1")
        val v4 = InetAddress.getByName(farmHost)
        assertEquals(v4, MdnsServiceDiscovery.preferredHostAddress(listOf(v6, v4)))
        assertEquals(v6, MdnsServiceDiscovery.preferredHostAddress(listOf(v6)))
        assertNull(MdnsServiceDiscovery.preferredHostAddress(emptyList()))
    }

    // ---- dial() gate -> SwarmBridge ---------------------------------------

    @Test
    fun dialGateAdmitsMeshListenerPortsToTheBridge() {
        val bridge = mockk<uniffi.api.SwarmBridge>()
        coEvery { bridge.dial(any()) } returns Unit
        val repo = repoWithBridge(bridge)
        runBlocking {
            repo.dial("/ip4/$farmHost/tcp/9001")
            repo.dial("/ip4/$farmHost/tcp/443")
            repo.dial("/ip4/$farmHost/tcp/8080")
            repo.dial("/ip4/$farmHost/tcp/9001/p2p/$peerId")
        }
        coVerify(exactly = 4) { bridge.dial(any()) }
    }

    @Test
    fun dialGateStopsNonLanAddressesBeforeTheBridge() {
        val bridge = mockk<uniffi.api.SwarmBridge>()
        coEvery { bridge.dial(any()) } returns Unit
        val repo = repoWithBridge(bridge)
        runBlocking {
            repo.dial("/ip4/$farmHost/tcp/34399")   // ephemeral, field-observed spam
            repo.dial("/ip4/$farmHost/tcp/9002")    // WebSocket port, not bare-TCP dialable
            repo.dial("/ip4/203.0.113.9/tcp/9001")  // public internet host
            repo.dial("/dns4/relay.example/tcp/9001")
        }
        coVerify(exactly = 0) { bridge.dial(any()) }
    }

    private fun buildCandidates(repo: MeshRepository, addresses: List<String>): List<String> {
        val method = MeshRepository::class.java.getDeclaredMethod(
            "buildDialCandidatesForPeer",
            String::class.java,
            List::class.java,
            Boolean::class.javaPrimitiveType
        )
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return method.invoke(repo, peerId, addresses, false) as List<String>
    }

    // NOTE on builder-level pins: buildDialCandidatesForPeer normalizes
    // candidates through the import-hint validation (isDialableAddress),
    // which by design (anti-smuggling guard for untrusted hints) rejects
    // every private IPv6 form and any IPv4 target outside the host's own
    // /24. The only candidate shape that can survive the builder is a
    // private IPv4 address on the host's own subnet — which is exactly
    // the farm shape, pinned by the test below on hosts that have a
    // private IPv4 interface. The discovery first-contact path itself
    // (mDNS/probe -> dial()) has no such dependency and is pinned
    // unconditionally by the dial() gate tests above.

    @Test
    fun candidateBuilderKeepsFarmIpv4Addresses() {
        // The exact C-01 field shape: a farm peer on the same /24 reachable
        // on an adaptive listener. Requires the host running the tests to
        // have a private IPv4 interface (true on the farm and on dev
        // workstations; this sandbox's only IPv4 is a special-use
        // benchmarking address, so the test reports itself skipped there
        // rather than pretending to exercise the path).
        val repo = HermeticDialRepo(fakeContext(testRoot))
        val local = repo.getLocalIpAddress()
        org.junit.Assume.assumeTrue(
            "host has no private IPv4 interface (local=$local); farm IPv4 candidate path not exercisable here",
            local != null && LanOnlyPolicy.isPrivateOrLocalIpv4(local)
        )
        val octets = local!!.split(".")
        val peer = "${octets[0]}.${octets[1]}.${octets[2]}.136"
        val candidates = buildCandidates(
            repo,
            listOf(
                "/ip4/$peer/tcp/443",
                "/ip4/$peer/tcp/9001",
                "/ip4/$peer/tcp/34399",
                "/ip4/203.0.113.9/tcp/9001"
            )
        )
        assertTrue("443 candidate kept: $candidates", candidates.contains("/ip4/$peer/tcp/443"))
        assertTrue("9001 candidate kept: $candidates", candidates.contains("/ip4/$peer/tcp/9001"))
        assertFalse("ephemeral dropped: $candidates", candidates.any { it.contains("34399") })
        assertFalse("public dropped: $candidates", candidates.any { it.contains("203.0.113.9") })
    }
}
