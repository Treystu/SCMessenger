package com.scmessenger.android.data

import java.util.concurrent.ConcurrentHashMap

/**
 * FOUR-PASS PLAN Pass 1 / Pass 3 item 1 (P1-1, P1-2, P1-3): ONE canonical
 * message-state record for every outbound message this node originates.
 *
 * Before this record existed, the send family kept three separate books
 * that never consulted each other:
 *  - the SmartTransportRouter's per-attempt verdict (acked / all-failed),
 *  - the receipt matcher's books (history records + the pending queue),
 *  - the core outbox (durable, core-side only).
 * The 2026-12-11 field log (build #1) shows the split three times over:
 * the router declared message f916284a "all transports failed" at
 * 09:07:48.442 and a delivered receipt for the same ID arrived 0.1 s
 * later and was discarded as non-outbound (P1-3); 12 of 12 receipts for
 * core-prepared protocol messages were discarded because the Android
 * books never registered them (P1-2); two failed user sends vanished
 * from every Android-side book on the exception path (P1-5).
 *
 * This book is the single record the router, the receipt matcher, and
 * the outbox all write to and read from. Its rules are the V1 property
 * (Pass 4), stated once here and proved in proofs/:
 *
 *  - DELIVERED is entered ONLY by a matched receipt ([recordReceipt]).
 *    A transport ACK is not delivery: it moves a record to
 *    [CanonicalMessageState.TRANSPORT_ACKED] and nothing further.
 *  - DELIVERED never regresses. A router verdict recorded after a
 *    receipt cannot move a delivered record, in either direction.
 *  - A router all-failed verdict moves an unreceipted record to
 *    [CanonicalMessageState.FAILED_RETAINED]: failed, and retained in
 *    the outbox for retry — never dropped, never shown delivered.
 *  - A receipt arriving after a failed verdict (the f916284a pattern)
 *    resolves the contradiction in favor of the receipt: the record
 *    ends DELIVERED with the receipt matched. The router's accounting
 *    and the receipt channel can no longer disagree about the same ID,
 *    because both are read off this one record.
 *
 * Pure JVM (no Android dependencies) so the state machine is pinned by
 * hermetic unit tests, including the f916284a fixture.
 */
enum class CanonicalMessageKind {
    /** A user message composed in the UI; lives in history + pending. */
    USER,

    /** Protocol traffic (identity sync, history sync) prepared through
     *  the core only; never becomes a history record or a pending entry. */
    PROTOCOL
}

enum class CanonicalMessageState {
    /** Registered at prepare time; no router verdict, no receipt yet. */
    QUEUED,

    /** A transport acknowledged the attempt; NO receipt yet. This is
     *  not delivery and must never be displayed as delivered. */
    TRANSPORT_ACKED,

    /** The router's verdict was all-failed and no receipt has matched.
     *  The message is retained in the outbox for retry. */
    FAILED_RETAINED,

    /** A delivery receipt matched this record. Terminal. */
    DELIVERED,

    /** A terminal identity failure rejected the send outright.
     *  Terminal unless a receipt already delivered the record. */
    REJECTED
}

class MessageStateBook {

    data class Record(
        val messageId: String,
        val kind: CanonicalMessageKind,
        var state: CanonicalMessageState = CanonicalMessageState.QUEUED,
        var receiptMatched: Boolean = false,
        var routerAcked: Boolean? = null,
        var verdictCount: Int = 0
    )

    private val records = ConcurrentHashMap<String, Record>()

    /** Register an outbound message at prepare time. Idempotent: a
     *  re-prepare of the same ID keeps the existing record (and its
     *  state), so a retry can never reset a delivered record. */
    @Synchronized
    fun registerOutbound(messageId: String, kind: CanonicalMessageKind): Record {
        if (messageId.isBlank()) {
            return Record(messageId, kind)
        }
        return records.getOrPut(messageId) { Record(messageId, kind) }
    }

    /**
     * Record the router's verdict for one delivery attempt.
     * Returns the record, or null when the ID was never registered
     * (relayed/custody traffic for other nodes is not this node's
     * outbound book and is not tracked here).
     */
    @Synchronized
    fun recordRouterVerdict(messageId: String, acked: Boolean): Record? {
        val record = records[messageId] ?: return null
        record.verdictCount++
        record.routerAcked = acked
        if (record.state == CanonicalMessageState.DELIVERED) {
            // A receipt already settled this message. The verdict is
            // recorded for accounting but can never regress the state.
            return record
        }
        record.state = if (acked) {
            CanonicalMessageState.TRANSPORT_ACKED
        } else {
            CanonicalMessageState.FAILED_RETAINED
        }
        return record
    }

    /**
     * Record a matched delivery receipt — the ONLY way a record becomes
     * DELIVERED. Returns the record, or null when the ID was never
     * registered (the caller then falls back to its other books; the
     * core has still authorized the receipt, see ReceiptClassifier).
     */
    @Synchronized
    fun recordReceipt(messageId: String): Record? {
        val record = records[messageId] ?: return null
        record.receiptMatched = true
        record.state = CanonicalMessageState.DELIVERED
        return record
    }

    /** Terminal identity failure: the send was rejected outright.
     *  A delivered record stays delivered. */
    @Synchronized
    fun markRejected(messageId: String): Record? {
        val record = records[messageId] ?: return null
        if (record.state != CanonicalMessageState.DELIVERED) {
            record.state = CanonicalMessageState.REJECTED
        }
        return record
    }

    /** Remove a record (protocol consumption after its receipt, or a
     *  delivered user message whose books are fully reconciled). */
    fun consume(messageId: String): Boolean = records.remove(messageId) != null

    fun record(messageId: String): Record? = records[messageId]

    fun kindOf(messageId: String): CanonicalMessageKind? = records[messageId]?.kind

    fun stateOf(messageId: String): CanonicalMessageState? = records[messageId]?.state

    fun isDelivered(messageId: String): Boolean =
        records[messageId]?.state == CanonicalMessageState.DELIVERED

    /** Records currently retained for retry (failed, unreceipted). */
    fun retainedFailed(): List<Record> =
        records.values.filter { it.state == CanonicalMessageState.FAILED_RETAINED }

    fun size(): Int = records.size
}
