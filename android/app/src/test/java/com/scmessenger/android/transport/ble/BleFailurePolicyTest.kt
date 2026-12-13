package com.scmessenger.android.transport.ble

import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.ScanCallback
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * FOUR-PASS PLAN Pass 1 (P1-10) — BLE failure classification.
 *
 * Field shape (2026-12-12 log, lines 7119-7385): a foreground reset
 * raced an already-running scan; SCAN_FAILED_ALREADY_STARTED was
 * handled as a transport failure, the degradation path stopped
 * advertising, and the restart churn produced INTERNAL_ERROR and a
 * burst of ADVERTISE_FAILED_FEATURE_UNSUPPORTED — BLE degraded for
 * the rest of the session. These tests pin the classification that
 * prevents the cascade: already-started is benign, stack transients
 * retry without degrading siblings, and only a terminal scan
 * capability failure degrades the transport.
 */
class BleFailurePolicyTest {

    @Test
    fun scanAlreadyStartedIsBenign() {
        assertEquals(
            BleFailurePolicy.ScanAction.IGNORE_BENIGN,
            BleFailurePolicy.scanAction(ScanCallback.SCAN_FAILED_ALREADY_STARTED)
        )
    }

    @Test
    fun scanTransientsRetryWithBackoff() {
        assertEquals(
            BleFailurePolicy.ScanAction.RETRY_WITH_BACKOFF,
            BleFailurePolicy.scanAction(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        )
        assertEquals(
            BleFailurePolicy.ScanAction.RETRY_WITH_BACKOFF,
            BleFailurePolicy.scanAction(ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)
        )
    }

    @Test
    fun scanFeatureUnsupportedIsTerminal() {
        assertEquals(
            BleFailurePolicy.ScanAction.TERMINAL,
            BleFailurePolicy.scanAction(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
        )
    }

    @Test
    fun advertiseAlreadyStartedMeansRunning() {
        // The pre-cure advertiser STOPPED on this code and never
        // restarted: advertising silently dead for the session.
        assertEquals(
            BleFailurePolicy.AdvertiseAction.TREAT_AS_RUNNING,
            BleFailurePolicy.advertiseAction(AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED)
        )
    }

    @Test
    fun advertiseDataTooLargeFallsBackWithoutRetry() {
        assertEquals(
            BleFailurePolicy.AdvertiseAction.FALLBACK_NO_RETRY,
            BleFailurePolicy.advertiseAction(AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE)
        )
    }

    @Test
    fun advertiseTransientsRetryWithBackoff() {
        assertEquals(
            BleFailurePolicy.AdvertiseAction.RETRY_WITH_BACKOFF,
            BleFailurePolicy.advertiseAction(AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS)
        )
        assertEquals(
            BleFailurePolicy.AdvertiseAction.RETRY_WITH_BACKOFF,
            BleFailurePolicy.advertiseAction(AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR)
        )
        // Field evidence: FEATURE_UNSUPPORTED arrived in a burst after
        // hours of successful starts with identical settings — a
        // wedged stack state, not a capability fact. Bounded retry.
        assertEquals(
            BleFailurePolicy.AdvertiseAction.RETRY_WITH_BACKOFF,
            BleFailurePolicy.advertiseAction(AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED)
        )
    }
}
