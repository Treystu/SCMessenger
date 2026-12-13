package com.scmessenger.android.data

/**
 * FIELD-RCA3 CURE D1 (#830 c.7635824026): how an inbound delivery receipt
 * is disposed of.
 *
 * The core forwards a positive (Delivered/Read) receipt to Android only
 * after matching it against its own durable outbox — the receipt is the
 * core's attestation that the peer received a message this node sent.
 * The Android layer keeps three of its own books (history records, the
 * pending-outbox queue, and the protocol-message registry), and a receipt
 * can legitimately match any of them: user messages live in history,
 * failed user sends live in the pending queue, and identity/history sync
 * traffic lives ONLY in the core outbox plus the protocol registry (it
 * is prepared core-side and never becomes a history record or a pending
 * entry, by design).
 *
 * The field defect: the receipt handler consulted only the first two
 * books and discarded every protocol receipt as
 * `delivery_receipt_ignored_non_outbound` — 12 of 12 discarded receipts
 * in the 2026-12-11 field log were history_sync messages the peer had
 * received and receipted. A receipt that matches no local book is still
 * core-authorized evidence of delivery; the honest disposition is to
 * record it as delivered and surface the bookkeeping gap, never to deny
 * the delivery.
 */
enum class ReceiptDisposition {
    /** A SENT history record exists: mark it delivered (the normal path). */
    MARK_DELIVERED,

    /** No history record, but a pending-outbox entry exists: the send had
     *  failed locally; the receipt recovers it to delivered. */
    RECOVER_FROM_PENDING,

    /** The ID was registered when a protocol (identity/history sync)
     *  message was prepared: consume the receipt as protocol traffic. */
    CONSUME_PROTOCOL,

    /** No local book matches, but the core authorized the receipt
     *  against its durable outbox (e.g. the message was prepared in a
     *  previous process run): record the delivery honestly and count the
     *  unmatched receipt so the gap is visible in diagnostics. */
    RECORD_CORE_AUTHORIZED_UNMATCHED
}

object ReceiptClassifier {
    /**
     * Pure disposition for one receipt. Precedence: a real user message
     * (history, then pending) outranks the protocol registry, so a user
     * message can never be swallowed as protocol traffic.
     */
    fun classify(
        hasSentHistoryRecord: Boolean,
        hasPendingEntry: Boolean,
        isProtocolMessage: Boolean
    ): ReceiptDisposition = when {
        hasSentHistoryRecord -> ReceiptDisposition.MARK_DELIVERED
        hasPendingEntry -> ReceiptDisposition.RECOVER_FROM_PENDING
        isProtocolMessage -> ReceiptDisposition.CONSUME_PROTOCOL
        else -> ReceiptDisposition.RECORD_CORE_AUTHORIZED_UNMATCHED
    }
}
