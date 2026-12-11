package com.scmessenger.android.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1 — canonical node evidence gate.
 *
 * Field shape (2026-12-10, owner's two-device session): the phone showed
 * 4 nodes for 2 people. Two "Headless Node" cards were ledger gossip
 * learned from the peer's 0.4.0 node at connection time — entries born
 * with success=0/failure=0 and a gossip-fresh lastSeen, marked online
 * because "never failed" was treated as "proven direct". These tests pin
 * the gate that replaces that reading, including against an old-version
 * peer whose gossip inflow is exactly the field case.
 */
class CanonicalNodeGateTest {

    // --- isProvenDirectEntry ---

    @Test
    fun gossipEntryIsNeverProvenDirect() {
        // The exact field entry shape: direct LAN address, no successes,
        // no failures, fresh lastSeen — straight from a peer's ledger.
        assertFalse(
            CanonicalNodeGate.isProvenDirectEntry(
                isCircuitAddress = false,
                successCount = 0u,
                failureCount = 0u,
                isRecent = true
            )
        )
    }

    @Test
    fun ownSuccessfulConnectionIsProvenDirect() {
        assertTrue(
            CanonicalNodeGate.isProvenDirectEntry(
                isCircuitAddress = false,
                successCount = 2u,
                failureCount = 0u,
                isRecent = true
            )
        )
    }

    @Test
    fun circuitAddressIsNotDirectEvenWithSuccesses() {
        assertFalse(
            CanonicalNodeGate.isProvenDirectEntry(
                isCircuitAddress = true,
                successCount = 3u,
                failureCount = 0u,
                isRecent = true
            )
        )
    }

    @Test
    fun recordedFailureBreaksProvenDirect() {
        assertFalse(
            CanonicalNodeGate.isProvenDirectEntry(
                isCircuitAddress = false,
                successCount = 2u,
                failureCount = 1u,
                isRecent = true
            )
        )
    }

    @Test
    fun staleProvenEntryIsNotRecentEvidence() {
        assertFalse(
            CanonicalNodeGate.isProvenDirectEntry(
                isCircuitAddress = false,
                successCount = 2u,
                failureCount = 0u,
                isRecent = false
            )
        )
    }

    // --- isCanonicalNode ---

    @Test
    fun gossipOnlyRecordIsNotACanonicalNode() {
        assertFalse(
            CanonicalNodeGate.isCanonicalNode(
                isOnline = false,
                isContact = false,
                isLiveDiscovered = false,
                hasProvenHistory = false
            )
        )
    }

    @Test
    fun liveDiscoveredPeerIsACanonicalNode() {
        assertTrue(
            CanonicalNodeGate.isCanonicalNode(
                isOnline = false,
                isContact = false,
                isLiveDiscovered = true,
                hasProvenHistory = false
            )
        )
    }

    @Test
    fun savedContactIsACanonicalNode() {
        assertTrue(
            CanonicalNodeGate.isCanonicalNode(
                isOnline = false,
                isContact = true,
                isLiveDiscovered = false,
                hasProvenHistory = false
            )
        )
    }

    @Test
    fun provenHistoryPeerIsACanonicalNode() {
        assertTrue(
            CanonicalNodeGate.isCanonicalNode(
                isOnline = false,
                isContact = false,
                isLiveDiscovered = false,
                hasProvenHistory = true
            )
        )
    }

    @Test
    fun genuinelyOnlinePeerIsACanonicalNode() {
        assertTrue(
            CanonicalNodeGate.isCanonicalNode(
                isOnline = true,
                isContact = false,
                isLiveDiscovered = false,
                hasProvenHistory = false
            )
        )
    }
}
