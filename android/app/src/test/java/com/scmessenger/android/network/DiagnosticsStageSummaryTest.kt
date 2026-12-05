package com.scmessenger.android.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * #797: a diagnostics stage that probed nothing must be distinguishable from one that passed.
 *
 * Read, not executed on this box (disk verdict BLOCKED, no Android toolchain run); the rail for
 * the android module runs these as JVM unit tests once Android CI executes again (#719).
 */
class DiagnosticsStageSummaryTest {

    @Test
    fun `an unprobed stage is not_probed, not ok`() {
        assertEquals(
            DiagnosticsStageSummary.NOT_PROBED,
            DiagnosticsStageSummary.describe(emptyMap(), probed = false)
        )
    }

    @Test
    fun `an unprobed stage stays not_probed even when outcomes are supplied`() {
        assertEquals(
            DiagnosticsStageSummary.NOT_PROBED,
            DiagnosticsStageSummary.describe(mapOf("node-a" to true), probed = false)
        )
    }

    @Test
    fun `the empty stage and the healthy stage are different strings`() {
        assertNotEquals(
            DiagnosticsStageSummary.describe(emptyMap(), probed = false),
            DiagnosticsStageSummary.describe(emptyMap(), probed = true)
        )
    }

    @Test
    fun `every probed target answering reads ok`() {
        assertEquals(
            DiagnosticsStageSummary.OK,
            DiagnosticsStageSummary.describe(mapOf("node-a" to true, "node-b" to true), probed = true)
        )
    }

    @Test
    fun `failures are listed and a reachable target is not named`() {
        assertEquals(
            "failed:a.example,b.example",
            DiagnosticsStageSummary.describe(
                mapOf("a.example" to false, "b.example" to false, "c.example" to true),
                probed = true
            )
        )
    }

    @Test
    fun `a map-derived stage infers probed from its own key set`() {
        assertEquals(DiagnosticsStageSummary.NOT_PROBED, DiagnosticsStageSummary.describe(emptyMap()))
        assertEquals(
            DiagnosticsStageSummary.OK,
            DiagnosticsStageSummary.describe(mapOf("443" to true))
        )
    }
}
