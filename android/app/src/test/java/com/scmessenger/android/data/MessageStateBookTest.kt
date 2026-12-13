package com.scmessenger.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FOUR-PASS PLAN Pass 1 / Pass 3 item 1 — the canonical message-state
 * record (V1 binding tests).
 *
 * The f916284a fixture reproduces the 2026-12-11 field log pattern
 * exactly (FIELD-RCA3 §1, P1-3): the router declared the message
 * all-transports-failed at 09:07:48.442; a delivered receipt for the
 * same ID arrived at 09:07:48.548. Against the old split books the
 * receipt was discarded and the message stood failed. Against this one
 * record the final state is DELIVERED with the receipt matched.
 */
class MessageStateBookTest {

    @Test
    fun f916284a_routerFailThenReceiptDelivered() {
        val book = MessageStateBook()
        val id = "f916284a-8d3a-4013-a9f3-3263dc541f8c"
        book.registerOutbound(id, CanonicalMessageKind.PROTOCOL)

        val afterVerdict = book.recordRouterVerdict(id, acked = false)
        assertEquals(CanonicalMessageState.FAILED_RETAINED, afterVerdict?.state)
        assertFalse(afterVerdict?.receiptMatched ?: true)

        val afterReceipt = book.recordReceipt(id)
        assertEquals(CanonicalMessageState.DELIVERED, afterReceipt?.state)
        assertTrue(afterReceipt?.receiptMatched ?: false)
        assertTrue(book.isDelivered(id))
    }

    @Test
    fun noReceiptFixture_failedAndRetained() {
        // Second annex fixture: no receipt ever arrives. The message
        // must end failed AND retained for retry — never delivered,
        // never dropped from the book.
        val book = MessageStateBook()
        val id = "1de3cf78-user-send"
        book.registerOutbound(id, CanonicalMessageKind.USER)

        book.recordRouterVerdict(id, acked = false)

        assertEquals(CanonicalMessageState.FAILED_RETAINED, book.stateOf(id))
        assertFalse(book.isDelivered(id))
        assertEquals(listOf(id), book.retainedFailed().map { it.messageId })
    }

    @Test
    fun receiptBeforeVerdict_verdictCannotRegressDelivered() {
        val book = MessageStateBook()
        val id = "receipt-first"
        book.registerOutbound(id, CanonicalMessageKind.USER)

        book.recordReceipt(id)
        val after = book.recordRouterVerdict(id, acked = false)

        assertEquals(CanonicalMessageState.DELIVERED, after?.state)
        assertEquals(false, after?.routerAcked) // verdict recorded, state unmoved
    }

    @Test
    fun transportAckIsNotDelivery() {
        // Delivered means a matched receipt (V1). A transport ACK alone
        // must never read as delivered.
        val book = MessageStateBook()
        val id = "acked-only"
        book.registerOutbound(id, CanonicalMessageKind.USER)

        val after = book.recordRouterVerdict(id, acked = true)

        assertEquals(CanonicalMessageState.TRANSPORT_ACKED, after?.state)
        assertFalse(book.isDelivered(id))
        assertFalse(after?.receiptMatched ?: true)
    }

    @Test
    fun retryAfterFailure_canStillDeliver() {
        val book = MessageStateBook()
        val id = "retry-then-delivered"
        book.registerOutbound(id, CanonicalMessageKind.USER)

        book.recordRouterVerdict(id, acked = false)
        assertEquals(CanonicalMessageState.FAILED_RETAINED, book.stateOf(id))
        book.recordRouterVerdict(id, acked = true)
        assertEquals(CanonicalMessageState.TRANSPORT_ACKED, book.stateOf(id))
        book.recordReceipt(id)
        assertEquals(CanonicalMessageState.DELIVERED, book.stateOf(id))
    }

    @Test
    fun unregisteredIdsAreNotTracked() {
        // Relayed/custody traffic for other nodes is not this node's
        // outbound book: verdicts and receipts for unknown IDs return
        // null so callers fall back to their other books.
        val book = MessageStateBook()
        assertNull(book.recordRouterVerdict("someone-elses", acked = true))
        assertNull(book.recordReceipt("someone-elses"))
        assertEquals(0, book.size())
    }

    @Test
    fun reRegisterNeverResetsDelivered() {
        val book = MessageStateBook()
        val id = "reprepared"
        book.registerOutbound(id, CanonicalMessageKind.USER)
        book.recordReceipt(id)

        book.registerOutbound(id, CanonicalMessageKind.USER)

        assertEquals(CanonicalMessageState.DELIVERED, book.stateOf(id))
        assertTrue(book.record(id)?.receiptMatched ?: false)
    }

    @Test
    fun rejectedIsTerminalUnlessDelivered() {
        val book = MessageStateBook()
        book.registerOutbound("rej", CanonicalMessageKind.USER)
        book.markRejected("rej")
        assertEquals(CanonicalMessageState.REJECTED, book.stateOf("rej"))

        book.registerOutbound("rej-delivered", CanonicalMessageKind.USER)
        book.recordReceipt("rej-delivered")
        book.markRejected("rej-delivered")
        assertEquals(CanonicalMessageState.DELIVERED, book.stateOf("rej-delivered"))
    }

    @Test
    fun protocolLifecycle_registerReceiptConsume() {
        val book = MessageStateBook()
        val id = "history-sync-1"
        book.registerOutbound(id, CanonicalMessageKind.PROTOCOL)
        assertEquals(CanonicalMessageKind.PROTOCOL, book.kindOf(id))

        book.recordReceipt(id)
        assertTrue(book.isDelivered(id))

        assertTrue(book.consume(id))
        assertNull(book.record(id))
        assertFalse(book.consume(id))
    }
}
