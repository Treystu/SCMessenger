package com.scmessenger.shared.platform

/**
 * Expected interface for platform-specific networking.
 *
 * Android: delegates to BLE/WiFi transport managers via MeshRepository.
 * Desktop: delegates to Rust libp2p FFI or libp2p direct.
 */
expect class PlatformNetworking() {
    /**
     * True only when this platform's actual really runs a mesh stack.
     *
     * Both actuals are still stubs that return from `start()` without starting
     * anything, so this is false everywhere today. It exists because the shared
     * layer used to treat "start() returned" as "connected": the shipped UI then
     * showed Connected while no transport existed (#798). A caller must ask this
     * before it reports a running service, and it must flip to true in the same
     * change that wires the actual to the core -- not before.
     */
    val isSupported: Boolean

    /**
     * Start the mesh networking stack.
     * @param storagePath Directory path for persistent storage
     */
    suspend fun start(storagePath: String)

    /**
     * Stop the mesh networking stack.
     */
    suspend fun stop()

    /**
     * Send a message to a peer.
     * @param peerId Target peer identifier
     * @param message Message payload
     * @return true if message was queued for delivery
     */
    suspend fun sendMessage(peerId: String, message: String): Boolean

    /**
     * Get list of discovered peer IDs.
     */
    suspend fun getDiscoveredPeers(): List<String>
}
