package com.scmessenger.android.service

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Census C-04 (#831): writeAnrEvent() was an empty no-op behind a false
 * Paranoid comment — ANR events were never written to file in any mode.
 * These tests pin the real behavior: recording an ANR event writes its
 * file into the monitor's anr_diagnostics store, and clearing removes it.
 */
class PerformanceMonitorAnrWriteTest {

    private val filesDir = File(
        System.getProperty("user.dir") ?: ".",
        "build/tmp/anr-write-tests"
    )

    @Before
    fun setUp() {
        filesDir.deleteRecursively()
        filesDir.mkdirs()
    }

    private fun fakeContext(): Context {
        // Stateful stand-in for the one counter PerformanceMonitor persists.
        var totalAnr = 0
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.edit() } returns editor
        every { prefs.getInt("total_anr_events", any()) } answers { totalAnr }
        every { editor.putInt("total_anr_events", any()) } answers {
            totalAnr = secondArg()
            editor
        }
        // Captured under a different name: inside the mockk builder the
        // receiver's own `filesDir` property would shadow the test's.
        val dir = filesDir
        return mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns dir
            every { getSharedPreferences(any(), any()) } returns prefs
        }
    }

    @Test
    fun `recording an ANR event writes its file to the anr store`() {
        val monitor = PerformanceMonitor(fakeContext())
        monitor.recordAnrEvent(durationMs = 250, context = "ui-freeze-test")

        val anrDir = File(filesDir, "anr_diagnostics")
        val files = anrDir.listFiles().orEmpty()
        assertEquals("exactly one ANR file must be written, found: $files", 1, files.size)
        val text = files.single().readText()
        assertTrue(text.contains("duration_ms=250"))
        assertTrue(text.contains("context=ui-freeze-test"))
        assertTrue(text.contains("event_id=anr_"))
        assertEquals(1, monitor.getAllAnrEvents().size)
        assertTrue(monitor.getAnrStats().contains("Total ANR Events: 1"))
    }

    @Test
    fun `clearing ANR events removes the written files`() {
        val monitor = PerformanceMonitor(fakeContext())
        monitor.recordAnrEvent(durationMs = 90, context = "to-be-cleared")
        val anrDir = File(filesDir, "anr_diagnostics")
        assertEquals(1, anrDir.listFiles().orEmpty().size)

        monitor.clearAnrEvents()
        assertEquals(0, anrDir.listFiles().orEmpty().size)
        assertTrue(monitor.getAllAnrEvents().isEmpty())
    }
}
