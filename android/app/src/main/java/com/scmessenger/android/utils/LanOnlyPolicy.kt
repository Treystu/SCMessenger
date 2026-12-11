package com.scmessenger.android.utils

/**
 * FIELD-CURE 2026-12-09 (E4): the single LAN-only dial policy.
 *
 * In a LAN_ONLY build the mesh lives on one farm LAN. The field diagnostics
 * showed the dialer attempting relay/internet/ephemeral addresses learned
 * from the ledger (e.g. /tcp/34399) and failing noisily on each.
 * In LAN-only mode a dial target is admissible only if it is a plain TCP
 * address on a private / link-local / loopback host at one of the mesh's
 * own listener ports. Everything else is not dialed at all, so it never
 * reaches the swarm, never fails, and never spams Diagnostics.
 *
 * Pure Kotlin (no Android imports) so the policy is JVM-unit-testable.
 */
object LanOnlyPolicy {

    /**
     * The mesh's real raw-TCP listener ports: 9001 is the dedicated swarm
     * listener; 443, 80, 8080 and 9090 are the core's adaptive listeners
     * (core/src/transport/multiport.rs COMMON_PORTS, mirrored by
     * SubnetProbe.RAW_TCP_PORTS). Port 9002 is deliberately NOT admissible:
     * it is the WebSocket listener, which this client cannot dial as bare
     * TCP (SubnetProbe.dialCandidateFor returns null for it).
     *
     * HISTORY (census C-01 on #831): the first E4 cut admitted only
     * {9001, 9002} — it banned the very ports the mesh listens on (the
     * working build's field diagnostics showed successful dials to
     * /tcp/443) and admitted the one port that is not dialable. On the
     * farm every first-contact dial to a peer reachable on an adaptive
     * listener was silently skipped at MeshRepository.dial() and filtered
     * at candidate construction — the owner-reported 2026-12-10 discovery
     * regression ("new version isn't detecting each other at all"). The
     * port set below is the cure: exactly the mesh's listener set.
     */
    val LAN_PORTS: Set<Int> = setOf(9001, 443, 80, 8080, 9090)

    /**
     * FARM-PROFILE CURE F5 (#830 c.7610863756): the SubnetProbe target set
     * in the farm profile — exactly [LAN_PORTS], the dedicated swarm port
     * first. The upstream default probes [9001, 9002]; 9002 is the
     * WebSocket port, excluded from the cured LAN_PORTS dial set (C-01),
     * so the probe set is aligned with the dial set: a probe hit is
     * dialable as bare TCP, and no probe is spent on a port the dialer
     * would refuse.
     */
    val LAN_PROBE_PORTS: List<Int> = listOf(9001, 443, 80, 8080, 9090)

    /**
     * Whether a probe target host is a LAN host. Only IP literals can be
     * verified: a hostname is not LAN-verifiable (it may resolve off-LAN),
     * so hostnames are NOT LAN hosts for probing purposes. Used by the
     * F2 cure: in a LAN_ONLY build no diagnostics or port probe may dial
     * a non-LAN target (the field build probed 8.8.8.8).
     */
    fun isLanHost(host: String): Boolean {
        val h = host.trim().trim('[', ']')
        if (h.isEmpty()) return false
        return if (h.contains(':')) {
            isPrivateOrLocalIpv6(h)
        } else {
            isPrivateOrLocalIpv4(h)
        }
    }

    private val IPV4_PART = Regex("^/ip4/([0-9.]+)/tcp/(\\d+)(/.*)?$")
    private val IPV6_PART = Regex("^/ip6/([^/]+)/tcp/(\\d+)(/.*)?$")

    fun isLanDialAddress(multiaddr: String): Boolean {
        val addr = multiaddr.trim()
        if (addr.isEmpty()) return false
        // No relay circuits, no DNS names, no QUIC in LAN-only mode.
        if (addr.contains("/p2p-circuit")) return false
        if (addr.contains("/dns")) return false
        if (addr.contains("/quic")) return false

        IPV4_PART.matchEntire(addr)?.let { m ->
            val port = m.groupValues[2].toIntOrNull() ?: return false
            if (port !in LAN_PORTS) return false
            return isPrivateOrLocalIpv4(m.groupValues[1])
        }
        IPV6_PART.matchEntire(addr)?.let { m ->
            val port = m.groupValues[2].toIntOrNull() ?: return false
            if (port !in LAN_PORTS) return false
            return isPrivateOrLocalIpv6(m.groupValues[1])
        }
        return false
    }

    fun filterLanDialAddresses(addresses: List<String>): List<String> =
        addresses.filter { isLanDialAddress(it) }

    /**
     * FIELD-LOG CURE L5 (#831, register item L5): the farm profile, fixed by
     * the owner's word — LAN only + BLE. Internet transport, cellular
     * transport, WiFi Direct and WiFi Aware are OUT of profile for the
     * lanonly flavor: they do not start, are not advertised, and their
     * settings are off. This is a profile exclusion applied at the settings
     * layer (not a deletion of upstream code): the effective settings a
     * LAN_ONLY build loads, presents, and acts on always carry these three
     * flags off, whatever a persisted file from a pre-profile build says.
     * BLE and the LAN transports are untouched.
     */
    fun farmProfileSettings(settings: uniffi.api.MeshSettings): uniffi.api.MeshSettings {
        if (!settings.internetEnabled && !settings.wifiAwareEnabled && !settings.wifiDirectEnabled) {
            return settings
        }
        return settings.copy(
            internetEnabled = false,
            wifiAwareEnabled = false,
            wifiDirectEnabled = false
        )
    }

    fun isPrivateOrLocalIpv4(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets
        return when {
            a == 10 -> true                       // 10.0.0.0/8 (also emulator host 10.0.2.2)
            a == 172 && b in 16..31 -> true       // 172.16.0.0/12
            a == 192 && b == 168 -> true          // 192.168.0.0/16
            a == 169 && b == 254 -> true          // link-local
            a == 127 -> true                      // loopback
            else -> false
        }
    }

    fun isPrivateOrLocalIpv6(ip: String): Boolean {
        val host = ip.lowercase().trim('[', ']')
        if (host == "::1") return true
        val first = host.substringBefore(':').toIntOrNull(16) ?: return false
        return first in 0xfe80..0xfebf ||  // fe80::/10 link-local
            first in 0xfc00..0xfdff        // fc00::/7 unique-local (ULA)
    }
}
