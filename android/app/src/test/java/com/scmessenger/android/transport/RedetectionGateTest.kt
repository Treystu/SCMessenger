package com.scmessenger.android.transport

import com.scmessenger.android.transport.discovery.NetworkSignature
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FIELD-LOG CURE L8 (#831): RedetectionGate pins.
 *
 * Field symptom: "Network change detected, scheduling redetection with
 * 500ms debounce" fired many times per minute on a stable farm LAN, each
 * one re-running the redetect/bootstrap chain, because EVERY
 * ConnectivityManager callback scheduled a redetection — including
 * onCapabilitiesChanged updates that change nothing the classification
 * reads (pure signal-strength class updates).
 */
class RedetectionGateTest {

    private val wifiValidated = NetworkSignature(wifi = true, cellular = false, validated = true)
    private val wifiUnvalidated = NetworkSignature(wifi = true, cellular = false, validated = false)
    private val cellularValidated = NetworkSignature(wifi = false, cellular = true, validated = true)

    @Test
    fun `appearance and disappearance always schedule`() {
        val gate = RedetectionGate()
        assertTrue(gate.onAvailable(1, wifiValidated))
        assertTrue(gate.onLost(1))
        // A network re-appearing after being lost schedules again.
        assertTrue(gate.onAvailable(1, wifiValidated))
    }

    @Test
    fun `capabilities updates with an unchanged signature never schedule`() {
        val gate = RedetectionGate()
        gate.onAvailable(7, wifiValidated)
        // The churn shape: the same signature reported again and again.
        repeat(20) {
            assertFalse(
                "unchanged-signature capabilities update #$it must not schedule a redetection",
                gate.onCapabilitiesChanged(7, wifiValidated)
            )
        }
    }

    @Test
    fun `a signature-changing capabilities update schedules exactly once`() {
        val gate = RedetectionGate()
        gate.onAvailable(3, wifiUnvalidated)
        assertTrue(
            "validation arriving changes the signature and must schedule",
            gate.onCapabilitiesChanged(3, wifiValidated)
        )
        assertFalse(
            "the same new signature repeated must not schedule again",
            gate.onCapabilitiesChanged(3, wifiValidated)
        )
    }

    @Test
    fun `signatures are tracked per network`() {
        val gate = RedetectionGate()
        gate.onAvailable(1, wifiValidated)
        gate.onAvailable(2, cellularValidated)
        assertFalse(gate.onCapabilitiesChanged(1, wifiValidated))
        assertFalse(gate.onCapabilitiesChanged(2, cellularValidated))
        // Network 2 switching transport class is a real change for network 2
        // only; network 1's state is unaffected.
        assertTrue(gate.onCapabilitiesChanged(2, wifiValidated))
        assertFalse(gate.onCapabilitiesChanged(1, wifiValidated))
    }

    @Test
    fun `null signature capabilities updates never schedule`() {
        val gate = RedetectionGate()
        gate.onAvailable(5, wifiValidated)
        assertFalse(gate.onCapabilitiesChanged(5, null))
    }

    @Test
    fun `reset forgets signatures so the next start relearns`() {
        val gate = RedetectionGate()
        gate.onAvailable(9, wifiUnvalidated)
        gate.reset()
        // After a reset, the first capabilities report for a network counts
        // as a change (no remembered signature to compare against).
        assertTrue(gate.onCapabilitiesChanged(9, wifiUnvalidated))
    }
}
