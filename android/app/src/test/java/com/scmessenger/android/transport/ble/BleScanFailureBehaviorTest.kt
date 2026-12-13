package com.scmessenger.android.transport.ble

import android.bluetooth.le.ScanCallback
import android.content.Context
import io.mockk.mockk
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FOUR-PASS PLAN Pass 1 (P1-10) — scanner failure behavior, exercised
 * on the real BleScanner (hermetic: no Bluetooth call is made on these
 * paths; the failure callbacks under test touch only state + logging).
 *
 * The Dec 12 field cascade started with ONE call shaped exactly like
 * the first test: a scan-start that raced an already-running scan.
 */
class BleScanFailureBehaviorTest {

    private fun isScanning(scanner: BleScanner): Boolean {
        val field: Field = BleScanner::class.java.getDeclaredField("isScanning")
        field.isAccessible = true
        return field.getBoolean(scanner)
    }

    private fun newScanner(onScanFailure: () -> Unit): BleScanner {
        val ctx = mockk<Context>(relaxed = true)
        return BleScanner(
            context = ctx,
            onPeerDiscovered = {},
            onDataReceived = { _, _ -> },
            onScanFailure = onScanFailure
        )
    }

    @Test
    fun alreadyStartedKeepsScanRunningAndNeverDegrades() {
        val degradationCalls = AtomicInteger(0)
        val scanner = newScanner { degradationCalls.incrementAndGet() }

        scanner.onScanFailed(ScanCallback.SCAN_FAILED_ALREADY_STARTED)

        // The running scan continues (state says scanning), and the
        // degradation path — which stops advertising — is never told.
        assertTrue(isScanning(scanner))
        assertEquals(0, degradationCalls.get())
    }

    @Test
    fun featureUnsupportedIsTerminalAndDegrades() {
        val degradationCalls = AtomicInteger(0)
        val scanner = newScanner { degradationCalls.incrementAndGet() }

        scanner.onScanFailed(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)

        assertEquals(1, degradationCalls.get())
    }
}
