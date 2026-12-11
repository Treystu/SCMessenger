package com.scmessenger.android.data

/**
 * U1 — canonical node evidence gate.
 *
 * One device/person is one canonical node, and a node only exists on
 * FIRST-HAND evidence: this device observed it live, connected to it
 * successfully at some point, saved it as a contact, or it is genuinely
 * online right now. A ledger entry learned from another peer's ledger
 * exchange (gossip) is a routing record, never node evidence.
 *
 * The load-bearing asymmetry this encodes: ledger entries created by
 * gossip merges are born with success_count = 0 and failure_count = 0
 * (core store: merge_shared_entries / annotate_identity), and
 * success_count can only be incremented by THIS node's own successful
 * connection (record_connection). "Never failed" is therefore not
 * "proven" — the 2026-12-10 field session marked a peer's gossiped
 * headless nodes online=true on exactly that confusion.
 */
object CanonicalNodeGate {

    /**
     * True only when a ledger entry proves THIS node once held a direct
     * (non-circuit) connection to the entry's peer: a direct address, at
     * least one locally recorded success, no recorded failure, and a
     * recent observation. Gossip entries fail the success test by
     * construction.
     */
    fun isProvenDirectEntry(
        isCircuitAddress: Boolean,
        successCount: UInt,
        failureCount: UInt,
        isRecent: Boolean
    ): Boolean =
        !isCircuitAddress && successCount > 0u && failureCount == 0u && isRecent

    /**
     * True when a presented peer row is a canonical node rather than a
     * gossip-only record: genuinely online, a saved contact, observed
     * live this session, or backed by a proven ledger history from this
     * node's own connections.
     */
    fun isCanonicalNode(
        isOnline: Boolean,
        isContact: Boolean,
        isLiveDiscovered: Boolean,
        hasProvenHistory: Boolean
    ): Boolean = isOnline || isContact || isLiveDiscovered || hasProvenHistory
}
