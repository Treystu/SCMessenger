package com.scmessenger.android.service

import android.content.Context
import com.scmessenger.android.data.MeshRepository
import com.scmessenger.android.transport.WifiAwareTransport
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NO-STUBS GATE (#831): wifiAwareCreateDataPath() used to return
 * `aware.sendData(peerId, ByteArray(0)) || true` — success reported
 * unconditionally (and the probe itself is a structural always-false, so
 * the forced true was the only live path). The cured implementation
 * reports transport readiness truthfully: it accepts only when the WiFi
 * Aware transport exists, is available on the device, and is started
 * (attached + discovering, which is what establishes data paths
 * automatically). These tests pin every branch and pin that the old
 * probe send is never consulted.
 */
class WifiAwareCreateDataPathTest {

    private val peerId = "12D3KooWTestPeer"
    private val pmk = ByteArray(32) { it.toByte() }

    private fun bridgeWith(transport: WifiAwareTransport?): AndroidPlatformBridge {
        val context = mockk<Context>(relaxed = true)
        val repository = mockk<MeshRepository>(relaxed = true)
        val bridge = AndroidPlatformBridge(context, repository)
        if (transport != null) {
            bridge.setWifiAwareTransport(transport)
        }
        return bridge
    }

    @Test
    fun `no transport wired reports false`() {
        val bridge = bridgeWith(null)
        assertFalse(bridge.wifiAwareCreateDataPath(peerId, pmk))
    }

    @Test
    fun `transport present but WiFi Aware unavailable on device reports false`() {
        val transport = mockk<WifiAwareTransport>()
        every { transport.isAvailable() } returns false
        every { transport.isStarted() } returns true
        val bridge = bridgeWith(transport)
        assertFalse(bridge.wifiAwareCreateDataPath(peerId, pmk))
        verify(exactly = 0) { transport.sendData(any(), any()) }
    }

    @Test
    fun `transport available but not started reports false`() {
        val transport = mockk<WifiAwareTransport>()
        every { transport.isAvailable() } returns true
        every { transport.isStarted() } returns false
        val bridge = bridgeWith(transport)
        assertFalse(bridge.wifiAwareCreateDataPath(peerId, pmk))
        verify(exactly = 0) { transport.sendData(any(), any()) }
    }

    @Test
    fun `transport available and started accepts the data path request`() {
        val transport = mockk<WifiAwareTransport>()
        every { transport.isAvailable() } returns true
        every { transport.isStarted() } returns true
        val bridge = bridgeWith(transport)
        assertTrue(bridge.wifiAwareCreateDataPath(peerId, pmk))
        verify(exactly = 0) { transport.sendData(any(), any()) }
    }
}
