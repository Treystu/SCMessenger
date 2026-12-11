package com.scmessenger.android.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.api.MessageDirection
import uniffi.api.MessageRecord
import uniffi.api.MessageStatus

/**
 * FIELD-CURE 2026-12-09 regression guards (E2 thread folding, E3 counters,
 * E4 LAN dial policy). Pure JVM: no native core, no Android runtime.
 */
class FieldCureTest {

    // ---- E4: LanOnlyPolicy -------------------------------------------------

    @Test
    fun lanPolicyAdmitsFarmLanMeshAddresses() {
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.0.136/tcp/9001"))
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.1.20/tcp/9001/p2p/12D3KooWDpJ7As7BWAwRMfu1VU2WCqNjvq387JEYKDBj4kx6nXTN"))
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip4/10.0.2.2/tcp/9001"))
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip6/fe80::1/tcp/9001"))
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip6/fd00::7/tcp/9001"))
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip4/127.0.0.1/tcp/9001"))
        // C-01 cure: the core's adaptive listeners (multiport.rs
        // COMMON_PORTS) are mesh ports. The working build's 2026-12-09
        // field diagnostics showed dials to /tcp/443 — the first E4 cut
        // banned them and silently killed farm discovery (2026-12-10).
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.0.136/tcp/443"))
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.0.136/tcp/80"))
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.0.136/tcp/8080"))
        assertTrue(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.0.136/tcp/9090"))
    }

    @Test
    fun lanPolicyRejectsFieldObservedBadAddresses() {
        // The ephemeral shape in the 2026-12-09 field Diagnostics screenshots.
        assertFalse(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.0.136/tcp/34399"))
        // Port 9002 is the WebSocket listener: not dialable as bare TCP
        // (SubnetProbe.dialCandidateFor returns null for it), in either form.
        assertFalse(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.0.136/tcp/9002"))
        assertFalse(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.0.136/tcp/9002/ws"))
        assertFalse(LanOnlyPolicy.isLanDialAddress("/ip4/172.16.5.4/tcp/9002"))
        // Public internet host even on a mesh port.
        assertFalse(LanOnlyPolicy.isLanDialAddress("/ip4/203.0.113.9/tcp/9001"))
        assertFalse(LanOnlyPolicy.isLanDialAddress("/ip6/2606:4700:4700::1111/tcp/9001"))
        // Relay circuit and DNS forms.
        assertFalse(
            LanOnlyPolicy.isLanDialAddress(
                "/ip4/192.168.0.136/tcp/9001/p2p/12D3KooWDpJ7As7BWAwRMfu1VU2WCqNjvq387JEYKDBj4kx6nXTN/p2p-circuit/p2p/12D3KooWSHj3RRBjD15g6wekV8y3mm57Pobmps2g2WJm6F67Lay"
            )
        )
        assertFalse(LanOnlyPolicy.isLanDialAddress("/dns4/relay.example/tcp/9001"))
        assertFalse(LanOnlyPolicy.isLanDialAddress(""))
        assertFalse(LanOnlyPolicy.isLanDialAddress("/ip4/192.168.0.136/udp/9001"))
    }

    @Test
    fun lanPolicyFilterKeepsOnlyLanAddresses() {
        val mixed = listOf(
            "/ip4/192.168.0.136/tcp/9001",
            "/ip4/192.168.0.136/tcp/443",
            "/ip4/8.8.8.8/tcp/9001",
            "/ip4/10.1.1.5/tcp/9002"
        )
        assertEquals(
            listOf("/ip4/192.168.0.136/tcp/9001", "/ip4/192.168.0.136/tcp/443"),
            LanOnlyPolicy.filterLanDialAddresses(mixed)
        )
    }

    // ---- L5: farm profile settings fence (FIELD-LOG CURE, #831) -----------

    private fun meshSettings(
        internet: Boolean,
        aware: Boolean,
        direct: Boolean
    ) = uniffi.api.MeshSettings(
        relayEnabled = true,
        maxRelayBudget = 200u,
        batteryFloor = 20u,
        bleEnabled = true,
        wifiAwareEnabled = aware,
        wifiDirectEnabled = direct,
        internetEnabled = internet,
        discoveryMode = uniffi.api.DiscoveryMode.NORMAL,
        onionRouting = false,
        coverTrafficEnabled = false,
        messagePaddingEnabled = false,
        timingObfuscationEnabled = false,
        notificationsEnabled = true,
        notifyDmEnabled = true,
        notifyDmRequestEnabled = true,
        notifyDmInForeground = true,
        notifyDmRequestInForeground = true,
        soundEnabled = true,
        badgeEnabled = true,
        requirePq = false
    )

    @Test
    fun farmProfileForcesOutOfProfileTransportsOff() {
        // The field log's loaded settings: internetEnabled=true on the
        // LAN-only build. The fence must clear all three out-of-profile
        // flags while leaving the in-profile settings untouched.
        val fenced = LanOnlyPolicy.farmProfileSettings(
            meshSettings(internet = true, aware = true, direct = true)
        )
        assertFalse(fenced.internetEnabled)
        assertFalse(fenced.wifiAwareEnabled)
        assertFalse(fenced.wifiDirectEnabled)
        assertTrue("BLE is in profile and untouched", fenced.bleEnabled)
        assertTrue(fenced.relayEnabled)
        assertEquals(uniffi.api.DiscoveryMode.NORMAL, fenced.discoveryMode)
    }

    @Test
    fun farmProfileIsIdempotentOnAlreadyFencedSettings() {
        val already = meshSettings(internet = false, aware = false, direct = false)
        val fenced = LanOnlyPolicy.farmProfileSettings(already)
        assertFalse(fenced.internetEnabled)
        assertFalse(fenced.wifiAwareEnabled)
        assertFalse(fenced.wifiDirectEnabled)
        assertEquals(already, fenced)
    }

    // ---- E3: ConversationStats --------------------------------------------

    private fun record(
        direction: MessageDirection,
        delivered: Boolean,
        peer: String = "peer"
    ) = MessageRecord(
        id = java.util.UUID.randomUUID().toString(),
        peerId = peer,
        direction = direction,
        content = "x",
        timestamp = 1u,
        senderTimestamp = 1u,
        delivered = delivered,
        status = if (delivered) MessageStatus.DELIVERED else MessageStatus.QUEUED,
        hidden = false
    )

    @Test
    fun statsDerivedFromSameListTheUiRenders() {
        val messages = listOf(
            record(MessageDirection.SENT, delivered = true),
            record(MessageDirection.SENT, delivered = false),
            record(MessageDirection.RECEIVED, delivered = true),
            record(MessageDirection.RECEIVED, delivered = true)
        )
        val stats = ConversationStats.fromMessages(messages)
        assertEquals(4, stats.total)
        assertEquals(2, stats.sent)
        assertEquals(2, stats.received)
        assertEquals(1, stats.delivered)
        assertEquals(1, stats.undelivered)
        // The field symptom was a header reading all zeros over a non-empty
        // list; derived stats can never do that.
        assertTrue(stats.total > 0)
    }

    @Test
    fun statsOfEmptyListAreZero() {
        val stats = ConversationStats.fromMessages(emptyList())
        assertEquals(0, stats.total)
        assertEquals(0, stats.sent)
        assertEquals(0, stats.received)
        assertEquals(0, stats.delivered)
    }

    // ---- E2: thread key folding -------------------------------------------

    @Test
    fun threadKeyFoldsIdentityIdAndPubkeyFlavorsOfOnePeer() {
        val pubkey = "b52aa8925601" + "0".repeat(52)
        val identityId = "f20d1bc79457" + "1".repeat(52)
        // Canonicalize maps BOTH flavors to the pubkey (what
        // MeshRepository.canonicalContactId does once a contact/ledger
        // record exists). The two stored records must land in ONE group.
        val canonicalize: (String) -> String = { id ->
            if (id.equals(identityId, ignoreCase = true)) pubkey else id
        }
        val keyFromPubkey = PeerIdValidator.threadKey(pubkey, canonicalize)
        val keyFromIdentity = PeerIdValidator.threadKey(identityId, canonicalize)
        assertEquals(keyFromPubkey, keyFromIdentity)
    }

    @Test
    fun threadKeyKeepsUnresolvedPeersSeparate() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        val identity: (String) -> String = { "" }
        assertEquals(a, PeerIdValidator.threadKey(a, identity))
        assertEquals(b, PeerIdValidator.threadKey(b, identity))
    }
}
