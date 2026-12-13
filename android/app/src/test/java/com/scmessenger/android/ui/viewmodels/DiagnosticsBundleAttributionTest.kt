package com.scmessenger.android.ui.viewmodels

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FIELD-RCA3 CURE D3 (#830 c.7635824026): the diagnostics bundle stamps
 * the build that produced it.
 *
 * The 2026-12-11 field log was read as the newest build's log while the
 * phone was still running the previous build; the export carried no
 * version, no git hash, and no profile flag, so nothing in the evidence
 * itself could correct the attribution. These tests pin the stamp.
 */
class DiagnosticsBundleAttributionTest {

    private fun bundle(
        appVersion: String = "0.5.1-lanonly (17)",
        gitHash: String = "5d8944815ef0b5b03525dc4a9f33e2117f3b12cd",
        buildTime: String = "2026-12-11T11:18:29Z",
        lanOnly: Boolean = true,
        unmatchedCoreReceipts: Int = 3
    ): String = assembleDiagnosticsBundle(
        generatedAtEpochMs = 0L,
        discoveryMode = uniffi.api.DiscoveryMode.NORMAL,
        pendingOutboxCount = 2,
        diagnosticsJson = "{}",
        completeLogs = "log line",
        logLineCount = 1,
        appVersion = appVersion,
        gitHash = gitHash,
        buildTime = buildTime,
        lanOnly = lanOnly,
        unmatchedCoreReceipts = unmatchedCoreReceipts
    )

    @Test
    fun bundleStampsProducingBuild() {
        val text = bundle()
        assertTrue(text.contains("App version: 0.5.1-lanonly (17)"))
        assertTrue(text.contains("Git hash: 5d8944815ef0b5b03525dc4a9f33e2117f3b12cd"))
        assertTrue(text.contains("LAN-only profile: true"))
    }

    @Test
    fun bundleStampsBuildTime() {
        // FOUR-PASS PLAN P1-12 / V6: version, git hash, AND build_time
        // are header fields — the Dec 12 export carried none of them
        // and could not be attributed to any build.
        val text = bundle()
        assertTrue(text.contains("Build time: 2026-12-11T11:18:29Z"))
    }

    @Test
    fun bundleStampsOutboxHonestyCounters() {
        val text = bundle()
        assertTrue(text.contains("pending_outbox=2"))
        assertTrue(text.contains("unmatched_core_receipts=3"))
    }

    @Test
    fun bundleDefaultsAreHonestWhenStampUnknown() {
        val text = assembleDiagnosticsBundle(
            generatedAtEpochMs = 0L,
            discoveryMode = uniffi.api.DiscoveryMode.NORMAL,
            pendingOutboxCount = 0,
            diagnosticsJson = "{}",
            completeLogs = "",
            logLineCount = 0
        )
        // Unknown is stated as unknown, never fabricated.
        assertTrue(text.contains("App version: unknown"))
        assertTrue(text.contains("Git hash: unknown"))
        assertTrue(text.contains("Build time: unknown"))
        assertTrue(text.contains("unmatched_core_receipts=0"))
    }
}
