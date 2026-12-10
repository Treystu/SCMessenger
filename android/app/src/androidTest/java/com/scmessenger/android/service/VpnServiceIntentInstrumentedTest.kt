package com.scmessenger.android.service

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Census C-02 (#831): the Power Settings VPN toggle starts/stops
 * MeshVpnService through MeshVpnService.intent(). Before the cure the
 * toggle only persisted a boolean and no intent for the service existed
 * anywhere in the app — the service was unreachable and the toggle was
 * dead. This pins the intent contract the toggle sends; actually
 * establishing the tunnel needs a device with VPN consent (farm retest).
 */
@RunWith(AndroidJUnit4::class)
class VpnServiceIntentInstrumentedTest {

    @Test
    fun startAndStopIntentsTargetMeshVpnService() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        val start = MeshVpnService.intent(context, MeshVpnService.ACTION_START)
        assertEquals(MeshVpnService::class.java.name, start.component?.className)
        assertEquals(MeshVpnService.ACTION_START, start.action)

        val stop = MeshVpnService.intent(context, MeshVpnService.ACTION_STOP)
        assertEquals(MeshVpnService::class.java.name, stop.component?.className)
        assertEquals(MeshVpnService.ACTION_STOP, stop.action)
    }
}
