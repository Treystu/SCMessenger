package com.scmessenger.android.transport.ble

import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.ScanCallback

/**
 * FOUR-PASS PLAN Pass 1 (P1-10): BLE failure classification — which
 * Bluetooth stack failure codes are benign races, which are recoverable
 * transients, and which are terminal.
 *
 * Field evidence (2026-12-12 log, 7,389 lines, lines 7119-7385): after
 * a day of successful advertising starts, an APP_FOREGROUND discovery
 * reset resumed a scan that was already running. The stack answered
 * SCAN_FAILED_ALREADY_STARTED — a benign race: a scan IS running,
 * which is the desired state. The old handler treated it as a
 * transport failure at ERROR level and notified the degradation path,
 * which stopped advertising and cleared peer caches; the restart churn
 * that followed produced SCAN_FAILED_INTERNAL_ERROR and four
 * ADVERTISE_FAILED_FEATURE_UNSUPPORTED results, and BLE stayed degraded
 * for the rest of the session. One benign race, mishandled, degraded
 * the whole BLE lifecycle in-session.
 *
 * The rules this policy encodes:
 *  - ALREADY_STARTED (scan or advertise) is never a failure: the
 *    operation is in effect. No ERROR, no degradation, no stop/restart
 *    churn (the old advertiser code stopped on ALREADY_STARTED and
 *    never restarted — advertising silently dead).
 *  - INTERNAL_ERROR / APPLICATION_REGISTRATION_FAILED (scan) and
 *    TOO_MANY_ADVERTISERS / INTERNAL_ERROR (advertise) are recoverable:
 *    retry with backoff, at warning level, without tearing down the
 *    sibling BLE function (a scanner transient must not stop the
 *    advertiser — that coupling was the degradation mechanism).
 *  - ADVERTISE_FAILED_FEATURE_UNSUPPORTED is classified recoverable
 *    for THIS app: the Dec 12 cluster shows it arriving in a burst
 *    after hours of successful starts with identical settings on the
 *    same device, i.e. a wedged stack state, not a device capability
 *    fact. Bounded retry applies; if the retry budget is exhausted the
 *    advertiser stops retrying and says so at warning level.
 *  - SCAN_FAILED_FEATURE_UNSUPPORTED is terminal (no scan capability
 *    exists to retry into) and ADVERTISE_FAILED_DATA_TOO_LARGE is a
 *    payload fact, handled by the GATT fallback, not by retry.
 *
 * Pure classification (Android callback constants are compile-time
 * inlined ints) so the policy is pinned by hermetic unit tests.
 */
object BleFailurePolicy {

    enum class ScanAction {
        /** A scan is already running: the desired state. Do nothing. */
        IGNORE_BENIGN,

        /** Transient stack failure: retry with backoff, warning level,
         *  no degradation of the wider BLE transport. */
        RETRY_WITH_BACKOFF,

        /** No scan capability to recover into: error level, notify the
         *  transport degradation path. */
        TERMINAL
    }

    enum class AdvertiseAction {
        /** An advertisement is already in effect: treat as running. */
        TREAT_AS_RUNNING,

        /** Transient (or transient-in-this-cluster) failure: bounded
         *  retry with backoff, warning level. */
        RETRY_WITH_BACKOFF,

        /** Payload too large for legacy advertising: the GATT path
         *  carries it; do not retry this payload. */
        FALLBACK_NO_RETRY
    }

    fun scanAction(errorCode: Int): ScanAction = when (errorCode) {
        ScanCallback.SCAN_FAILED_ALREADY_STARTED -> ScanAction.IGNORE_BENIGN
        ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> ScanAction.TERMINAL
        else -> ScanAction.RETRY_WITH_BACKOFF
    }

    fun advertiseAction(errorCode: Int): AdvertiseAction = when (errorCode) {
        AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> AdvertiseAction.TREAT_AS_RUNNING
        AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> AdvertiseAction.FALLBACK_NO_RETRY
        else -> AdvertiseAction.RETRY_WITH_BACKOFF
    }
}
