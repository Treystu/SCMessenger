package com.scmessenger.android.test

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import com.scmessenger.android.data.MeshRepository
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FOUR-PASS PLAN Pass 1 item 2 (P1-5) + Pass 2 item P2-12 — the outbox
 * retention fixtures from the execution annex:
 *
 *  - a failed send remains in the pending outbox after a RESTART
 *    (a fresh repository instance over the same filesDir — the state
 *    lives in pending_outbox.json, not in process memory);
 *  - the same entry survives an UPGRADE: a pending file written in
 *    the previous build's format (without the newer optional keys)
 *    parses intact under the current loader, with defaults, never
 *    dropped;
 *  - the diagnostics count (getPendingOutboxCount) equals the retained
 *    set's cardinality — the count that read 0 in the 2026-12-11 field
 *    bundle eleven seconds after two failed sends.
 *
 * Hermetic: pure JVM + MockK, native managers stubbed out via the
 * HermeticRepo pattern from ReceiptUnificationTest.
 */
class OutboxRetentionFixtureTest {

    private val testRoot = File(
        System.getProperty("user.dir") ?: ".",
        "build/tmp/outbox-retention-tests"
    ).apply { mkdirs() }

    private val activeRepos = mutableListOf<MeshRepository>()

    @After
    fun tearDown() {
        activeRepos.forEach { repo ->
            val field = MeshRepository::class.java.getDeclaredField("repoScope")
            field.isAccessible = true
            (field.get(repo) as? CoroutineScope)?.cancel()
        }
        activeRepos.clear()
    }

    private fun freshFilesDir(): File {
        val dir = File(testRoot, "test-${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }

    private fun fakeContext(filesDir: File): Context {
        return mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns filesDir
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns
                mockk<ConnectivityManager>(relaxed = true)
            every { getSharedPreferences(any(), any()) } returns
                mockk<SharedPreferences>(relaxed = true)
        }
    }

    private fun newRepo(filesDir: File): MeshRepository {
        val repo = HermeticRepo(fakeContext(filesDir))
        activeRepos += repo
        return repo
    }

    /** The current format, exactly as savePendingOutbox writes it for a
     *  failed user send (attempt_count=1, as the exception path and the
     *  returned-failure path both enqueue). */
    private fun writeCurrentFormatOutbox(filesDir: File) {
        File(filesDir, "pending_outbox.json").writeText(
            """
            [{
                "queue_id": "q-failed-1",
                "history_record_id": "1de3cf78-failed-send",
                "peer_id": "6b7417547a224e7fa2b85c6b79810100fb8677cfc3cf6350b7c5b5187b9f0c5a",
                "route_peer_id": "",
                "listeners": [],
                "envelope_b64": "eA==",
                "created_at": 1765496444,
                "attempt_count": 1,
                "next_attempt_at": 1765496444,
                "strict_ble_only_mode": false,
                "recipient_identity_id": "6b7417547a224e7fa2b85c6b79810100fb8677cfc3cf6350b7c5b5187b9f0c5a",
                "intended_device_id": "",
                "terminal_failure_code": "",
                "acked_without_receipt_count": 0
            }]
            """.trimIndent()
        )
    }

    /** The previous build's format: the same entry without the optional
     *  keys added since (strict_ble_only_mode, recipient_identity_id,
     *  intended_device_id, terminal_failure_code,
     *  acked_without_receipt_count). An upgrade must read it intact. */
    private fun writePreviousBuildFormatOutbox(filesDir: File) {
        File(filesDir, "pending_outbox.json").writeText(
            """
            [{
                "queue_id": "q-failed-1",
                "history_record_id": "1de3cf78-failed-send",
                "peer_id": "6b7417547a224e7fa2b85c6b79810100fb8677cfc3cf6350b7c5b5187b9f0c5a",
                "route_peer_id": null,
                "listeners": [],
                "envelope_b64": "eA==",
                "created_at": 1765496444,
                "attempt_count": 1,
                "next_attempt_at": 1765496444
            }]
            """.trimIndent()
        )
    }

    @Test
    fun failedSendIsRetainedAcrossRestart() {
        val filesDir = freshFilesDir()
        writeCurrentFormatOutbox(filesDir)

        val beforeRestart = newRepo(filesDir)
        val retained = beforeRestart.loadPendingOutbox()
        assertEquals(1, retained.size)
        assertEquals("1de3cf78-failed-send", retained.single().historyRecordId)
        assertEquals(1, retained.single().attemptCount)

        // Restart: a brand-new repository over the same filesDir. The
        // entry must still be there — retention is a property of the
        // durable file, not of the process that wrote it.
        val afterRestart = newRepo(filesDir)
        val after = afterRestart.loadPendingOutbox()
        assertEquals(1, after.size)
        assertEquals("1de3cf78-failed-send", after.single().historyRecordId)

        // The diagnostics count is the retained set's cardinality.
        assertEquals(1, runBlocking { afterRestart.getPendingOutboxCount() })
    }

    @Test
    fun previousBuildOutboxFormatSurvivesUpgrade() {
        val filesDir = freshFilesDir()
        writePreviousBuildFormatOutbox(filesDir)

        val repo = newRepo(filesDir)
        val loaded = repo.loadPendingOutbox()

        assertEquals(1, loaded.size)
        val entry = loaded.single()
        assertEquals("1de3cf78-failed-send", entry.historyRecordId)
        assertEquals(
            "6b7417547a224e7fa2b85c6b79810100fb8677cfc3cf6350b7c5b5187b9f0c5a",
            entry.peerId
        )
        assertEquals(1, entry.attemptCount)
        // Newer optional fields default honestly, never fabricated.
        assertNull(entry.terminalFailureCode)
        assertEquals(0, entry.ackedWithoutReceiptCount)
    }

    @Test
    fun currentFormatRoundTripsAllFields() {
        val filesDir = freshFilesDir()
        writeCurrentFormatOutbox(filesDir)

        val repo = newRepo(filesDir)
        val entry = repo.loadPendingOutbox().single()

        assertEquals("q-failed-1", entry.queueId)
        assertEquals(
            "6b7417547a224e7fa2b85c6b79810100fb8677cfc3cf6350b7c5b5187b9f0c5a",
            entry.recipientIdentityId
        )
        assertEquals(1765496444L, entry.createdAtEpochSec)
        assertTrue(entry.envelopeBase64.isNotEmpty())
    }
}
