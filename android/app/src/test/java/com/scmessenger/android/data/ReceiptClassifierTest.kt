package com.scmessenger.android.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * FIELD-RCA3 CURE D1 (#830 c.7635824026) — receipt disposition gate.
 *
 * Field shape (2026-12-11, owner's phone, build #1): 12 delivery
 * receipts arrived from the peer's node and every one was discarded as
 * `delivery_receipt_ignored_non_outbound` / direction=missing. All 12
 * were history_sync protocol messages: prepared through the core only,
 * so they had no Android history record and no pending entry — the only
 * two books the old handler consulted. The core had already authorized
 * each receipt against its own outbox before forwarding it.
 *
 * These tests pin the classification that replaces the discard: a
 * receipt is disposed of by the first book it matches, and a receipt
 * matching no local book is still recorded as delivered (the core's
 * authorization is the evidence), never ignored.
 */
class ReceiptClassifierTest {

    @Test
    fun sentHistoryRecordIsMarkedDelivered() {
        assertEquals(
            ReceiptDisposition.MARK_DELIVERED,
            ReceiptClassifier.classify(
                hasSentHistoryRecord = true,
                hasPendingEntry = false,
                isProtocolMessage = false
            )
        )
    }

    @Test
    fun sentHistoryRecordOutranksPendingAndProtocol() {
        // A user message must never be swallowed as protocol traffic or
        // routed through the recovery path when its record exists.
        assertEquals(
            ReceiptDisposition.MARK_DELIVERED,
            ReceiptClassifier.classify(
                hasSentHistoryRecord = true,
                hasPendingEntry = true,
                isProtocolMessage = true
            )
        )
    }

    @Test
    fun pendingEntryRecoversWithoutHistory() {
        // The D2 shape: the send failed locally (exception path) but the
        // pending entry was written; a later receipt recovers it.
        assertEquals(
            ReceiptDisposition.RECOVER_FROM_PENDING,
            ReceiptClassifier.classify(
                hasSentHistoryRecord = false,
                hasPendingEntry = true,
                isProtocolMessage = false
            )
        )
    }

    @Test
    fun pendingEntryOutranksProtocolRegistry() {
        assertEquals(
            ReceiptDisposition.RECOVER_FROM_PENDING,
            ReceiptClassifier.classify(
                hasSentHistoryRecord = false,
                hasPendingEntry = true,
                isProtocolMessage = true
            )
        )
    }

    @Test
    fun protocolReceiptIsConsumedAsProtocol() {
        // The exact field case: a history_sync message's receipt — no
        // history record, no pending entry, registered at prepare time.
        assertEquals(
            ReceiptDisposition.CONSUME_PROTOCOL,
            ReceiptClassifier.classify(
                hasSentHistoryRecord = false,
                hasPendingEntry = false,
                isProtocolMessage = true
            )
        )
    }

    @Test
    fun unmatchedCoreAuthorizedReceiptIsRecordedNotIgnored() {
        // Prepared in a previous process run: the core outbox (durable)
        // still matched the receipt, but every Android-side book is
        // empty. The delivery is real; the disposition records it and
        // counts the gap instead of discarding the receipt.
        assertEquals(
            ReceiptDisposition.RECORD_CORE_AUTHORIZED_UNMATCHED,
            ReceiptClassifier.classify(
                hasSentHistoryRecord = false,
                hasPendingEntry = false,
                isProtocolMessage = false
            )
        )
    }
}
