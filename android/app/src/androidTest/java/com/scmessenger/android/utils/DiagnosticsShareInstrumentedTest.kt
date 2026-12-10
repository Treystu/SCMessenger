package com.scmessenger.android.utils

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * FIELD-CURE E5 (2026-12-09): the diagnostics export must produce a real
 * shareable file under a configured FileProvider root, and the share
 * chooser intent must carry NEW_TASK (the missing flag that silently
 * killed the export when launched from the application context).
 */
@RunWith(AndroidJUnit4::class)
class DiagnosticsShareInstrumentedTest {

    @Test
    fun resolveShareTargetWritesBundleUnderConfiguredRoot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val target = DiagnosticsShareController.resolveShareTarget(context, "field-cure-export-probe")
        assertNotNull("share target must resolve against file_paths.xml", target)
        target!!
        assertTrue("bundle file must exist", target.file.exists())
        assertEquals("field-cure-export-probe", target.file.readText())
        assertEquals("content", target.uri.scheme)
        assertEquals(
            context.packageName + ".fileprovider",
            target.uri.authority
        )
        // The provider must actually serve the file back.
        val stream = context.contentResolver.openInputStream(target.uri)
        assertNotNull("content resolver must open the shared bundle", stream)
        stream!!.bufferedReader().use { reader ->
            assertEquals("field-cure-export-probe", reader.readText())
        }
        // File must live under one of the two configured shared/ roots.
        val cacheShared = File(context.cacheDir, "shared").canonicalPath
        val filesShared = File(context.filesDir, "shared").canonicalPath
        val filePath = target.file.canonicalPath
        assertTrue(
            "bundle must be under a configured shared/ root",
            filePath.startsWith(cacheShared) || filePath.startsWith(filesShared)
        )
    }
}
