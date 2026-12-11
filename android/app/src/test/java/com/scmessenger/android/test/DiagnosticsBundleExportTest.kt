package com.scmessenger.android.test

import com.scmessenger.android.data.MeshRepository
import com.scmessenger.android.data.PreferencesRepository
import com.scmessenger.android.network.DiagnosticsReporter
import com.scmessenger.android.ui.viewmodels.SettingsViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * HONEST-EXPORT CURE (#830): pins the real diagnostics bundle.
 *
 * Before the cure, buildTesterDiagnosticsBundle() returned the literal stub
 * "Paranoid Mode active: Telemetry and diagnostic exports disabled." in
 * EVERY mode. These tests pin: Normal/Cautious export real content,
 * Paranoid without the one-time confirmation produces NO bundle (and never
 * touches the diagnostics machinery), Paranoid with confirmation exports
 * the real bundle.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsBundleExportTest {

    private lateinit var repository: MeshRepository
    private lateinit var preferences: PreferencesRepository
    private lateinit var diagnosticsReporter: DiagnosticsReporter
    private val testDispatcher = StandardTestDispatcher()

    private var currentMode = uniffi.api.DiscoveryMode.NORMAL

    private val diagnosticsJson =
        """{"service_state":"RUNNING","connection_path_state":"CONNECTED","pending_outbox":2}"""
    private val logText = "2026-12-10 08:52:11 I/MeshRepository: swarm listener bound\n" +
        "2026-12-10 08:52:12 I/MeshRepository: peer discovered via mDNS"

    private fun settings(mode: uniffi.api.DiscoveryMode) = uniffi.api.MeshSettings(
        relayEnabled = true,
        maxRelayBudget = 200u,
        batteryFloor = 20u,
        bleEnabled = true,
        wifiAwareEnabled = true,
        wifiDirectEnabled = true,
        internetEnabled = true,
        discoveryMode = mode,
        onionRouting = false,
        coverTrafficEnabled = false,
        messagePaddingEnabled = false,
        timingObfuscationEnabled = false,
        notificationsEnabled = true,
        notifyDmEnabled = true,
        notifyDmRequestEnabled = true,
        notifyDmInForeground = true,
        notifyDmRequestInForeground = true,
        soundEnabled = true,
        badgeEnabled = true,
        requirePq = false
    )

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        repository = mockk(relaxed = true)
        preferences = mockk(relaxed = true)

        every { repository.loadSettings() } answers { settings(currentMode) }
        every { repository.validateSettings(any()) } returns true
        every { repository.getIdentityInfoNonBlocking() } returns null
        every { repository.identityInfo } returns MutableStateFlow(null)
        every { repository.serviceState } returns MutableStateFlow(uniffi.api.ServiceState.STOPPED)
        coEvery { repository.exportDiagnosticsAsync() } returns diagnosticsJson
        coEvery { repository.getPendingOutboxCount() } returns 2
        every { repository.getCompleteDiagnosticsLogs() } returns
            MeshRepository.DiagnosticsLogContent(logText, 2)

        every { preferences.identityNickname } returns kotlinx.coroutines.flow.flowOf(null)
        every { preferences.serviceAutoStart } returns MutableStateFlow(false)
        every { preferences.vpnModeEnabled } returns MutableStateFlow(false)
        every { preferences.themeMode } returns MutableStateFlow(PreferencesRepository.ThemeMode.SYSTEM)
        every { preferences.notificationsEnabled } returns MutableStateFlow(true)
        every { preferences.showPeerCount } returns MutableStateFlow(true)
        every { preferences.autoAdjustEnabled } returns MutableStateFlow(true)
        every { preferences.manualAdjustmentProfile } returns MutableStateFlow("STANDARD")
        every { preferences.bleRotationEnabled } returns MutableStateFlow(true)
        every { preferences.bleRotationIntervalSec } returns MutableStateFlow(900)

        diagnosticsReporter = mockk<DiagnosticsReporter>(relaxed = true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = SettingsViewModel(repository, preferences, diagnosticsReporter)

    @Test
    fun `normal mode bundle contains diagnostics JSON outbox count and logs`() = runTest {
        currentMode = uniffi.api.DiscoveryMode.NORMAL
        val result = viewModel().buildTesterDiagnosticsBundle()
        val ready = result as? SettingsViewModel.DiagnosticsBundleResult.Ready
        assertTrue("Normal mode must produce a Ready bundle, was $result", ready != null)
        val bundle = ready!!.bundleText
        assertTrue(bundle.contains(diagnosticsJson))
        assertTrue(bundle.contains("pending_outbox=2"))
        assertTrue(bundle.contains("peer discovered via mDNS"))
        assertTrue(bundle.contains("Discovery mode: NORMAL"))
        assertFalse(bundle.contains("Paranoid Mode active"))
        assertFalse(bundle == "Paranoid Mode active: Telemetry and diagnostic exports disabled.")
    }

    @Test
    fun `cautious mode exports a real bundle`() = runTest {
        currentMode = uniffi.api.DiscoveryMode.CAUTIOUS
        val result = viewModel().buildTesterDiagnosticsBundle()
        val ready = result as? SettingsViewModel.DiagnosticsBundleResult.Ready
        assertTrue("Cautious mode must produce a Ready bundle, was $result", ready != null)
        assertTrue(ready!!.bundleText.contains(diagnosticsJson))
        assertTrue(ready.bundleText.contains("Discovery mode: CAUTIOUS"))
    }

    @Test
    fun `paranoid mode without confirmation is blocked and builds nothing`() = runTest {
        currentMode = uniffi.api.DiscoveryMode.PARANOID
        val result = viewModel().buildTesterDiagnosticsBundle(exportOnceConfirmed = false)
        val blocked = result as? SettingsViewModel.DiagnosticsBundleResult.Blocked
        assertTrue("Paranoid without confirmation must be Blocked, was $result", blocked != null)
        assertTrue(blocked!!.reason.contains("Paranoid"))
        // A blocked export must not assemble (or fake) a bundle.
        coVerify(exactly = 0) { repository.exportDiagnosticsAsync() }
        coVerify(exactly = 0) { repository.getPendingOutboxCount() }
        verify(exactly = 0) { repository.getCompleteDiagnosticsLogs() }
    }

    @Test
    fun `paranoid mode with export-once confirmation exports the real bundle`() = runTest {
        currentMode = uniffi.api.DiscoveryMode.PARANOID
        val result = viewModel().buildTesterDiagnosticsBundle(exportOnceConfirmed = true)
        val ready = result as? SettingsViewModel.DiagnosticsBundleResult.Ready
        assertTrue("Paranoid with confirmation must produce a Ready bundle, was $result", ready != null)
        val bundle = ready!!.bundleText
        assertTrue(bundle.contains(diagnosticsJson))
        assertTrue(bundle.contains("pending_outbox=2"))
        assertTrue(bundle.contains("Discovery mode: PARANOID"))
        assertFalse(bundle.contains("Paranoid Mode active: Telemetry and diagnostic exports disabled."))
    }

    /**
     * FIELD-LOG CURE L1 (#830): the export is the Lucas-Xander iteration
     * transport, so the bundle must carry the COMPLETE diagnostics log. The
     * pre-cure code path capped the log at 500 lines. A seeded log far
     * longer than the old cap must appear whole: first line, LAST line, and
     * the full line count in the section header — no truncation.
     */
    @Test
    fun `bundle carries the complete log beyond the old 500 line cap`() = runTest {
        currentMode = uniffi.api.DiscoveryMode.NORMAL
        val lineCount = 1200
        val longLog = (1..lineCount).joinToString("\n") { i ->
            "2026-12-10 09:00:%02d I/Mesh: seeded log line %d".format(i % 60, i)
        }
        every { repository.getCompleteDiagnosticsLogs() } returns
            MeshRepository.DiagnosticsLogContent(longLog, lineCount)

        val result = viewModel().buildTesterDiagnosticsBundle()
        val ready = result as? SettingsViewModel.DiagnosticsBundleResult.Ready
        assertTrue("Normal mode must produce a Ready bundle, was $result", ready != null)
        val bundle = ready!!.bundleText
        assertTrue(
            "bundle header must state the complete line count",
            bundle.contains("== Diagnostics Logs (complete: 1200 lines, uncapped) ==")
        )
        assertTrue("first seeded line must be present", bundle.contains("seeded log line 1"))
        assertTrue(
            "LAST seeded line must be present (no truncation at the old cap)",
            bundle.contains("seeded log line 1200")
        )
    }

    /**
     * FIELD-LOG CURE L2/register (#830): the owner's device runs
     * discoveryMode=NORMAL. The Diagnostics screen consults
     * isParanoidExportGateActive() (a fresh persisted-mode read) before
     * sharing: in NORMAL it must report NO gate, so the export proceeds
     * first try with no confirmation; in PARANOID it must report the gate.
     */
    @Test
    fun `paranoid gate is inactive in normal mode and active in paranoid mode`() = runTest {
        currentMode = uniffi.api.DiscoveryMode.NORMAL
        assertFalse(
            "NORMAL mode must have no export gate (first-try export)",
            viewModel().isParanoidExportGateActive()
        )
        currentMode = uniffi.api.DiscoveryMode.PARANOID
        assertTrue(
            "PARANOID mode must report the export gate",
            viewModel().isParanoidExportGateActive()
        )
    }
}
