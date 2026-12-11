// Multi-Port Adaptive Listening
//
// Enables nodes to listen on multiple ports simultaneously to maximize
// connectivity in restrictive network environments. Common ports (443, 80)
// are prioritized for firewall traversal.

use libp2p::Multiaddr;
// use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
// use tracing::{info, warn};

/// Common ports to try for maximum connectivity
pub const COMMON_PORTS: &[u16] = &[
    443,  // HTTPS (most likely to be allowed outbound)
    80,   // HTTP (widely allowed)
    8080, // HTTP alternate (common proxy port)
    9090, // Common alternative
];

/// Ports excluded from adaptive swarm listening (control/health API ports, dedicated listeners)
pub const EXCLUDED_PORTS: &[u16] = &[
    9876, // Control API & Relay Health server port
    9002, // WASM bridge WebSocket listener (swarm.rs) -- must not be
          // double-bound as TCP by the multiport generator
];

/// Configuration for multi-port listening
#[derive(Debug, Clone)]
pub struct MultiPortConfig {
    /// Whether to try binding to common ports
    pub enable_common_ports: bool,
    /// Whether to bind to a random port (always recommended)
    pub enable_random_port: bool,
    /// Specific ports to try (in addition to common ports)
    pub additional_ports: Vec<u16>,
    /// IP version preferences
    pub enable_ipv4: bool,
    pub enable_ipv6: bool,
    /// Preferred port to try first (before common ports)
    pub preferred_port: Option<u16>,
    /// LAN-only (farm) profile: the listener plan is LAN-scoped — one bind
    /// per local LAN interface address at the preferred port only. No
    /// wildcard binds, no common ports, no random port, no globally-routable
    /// address. Set by the mobile bridge when the platform build carries
    /// the LAN-only profile (see `MeshService::set_lan_only_mode`); every
    /// other consumer leaves it false and keeps the adaptive plan.
    pub lan_only: bool,
}

impl Default for MultiPortConfig {
    fn default() -> Self {
        Self {
            enable_common_ports: true,
            enable_random_port: true,
            additional_ports: Vec::new(),
            enable_ipv4: true,
            enable_ipv6: true,
            preferred_port: None,
            lan_only: false,
        }
    }
}

/// Whether an interface address is LAN-scoped: loopback, RFC1918 private,
/// link-local (169.254/16, fe80::/10) or IPv6 unique-local (fc00::/7).
/// Globally-routable, unspecified, multicast and shared (CGNAT 100.64/10)
/// addresses are NOT LAN-scoped — a carrier interface address is not the
/// local LAN, and a public address is an internet-facing listener.
pub fn is_lan_scoped_ip(ip: &std::net::IpAddr) -> bool {
    match ip {
        std::net::IpAddr::V4(v4) => v4.is_private() || v4.is_link_local() || v4.is_loopback(),
        std::net::IpAddr::V6(v6) => {
            if v6.is_loopback() {
                return true;
            }
            let seg0 = v6.segments()[0];
            (0xfe80..=0xfebf).contains(&seg0) || (seg0 & 0xfe00) == 0xfc00
        }
    }
}

/// The LAN-only listener plan: one TCP bind per LAN-scoped interface
/// address at `port`, in enumeration order, deduplicated. Pure over the
/// supplied interface set so the plan is unit-testable without a host.
pub fn lan_listen_addresses(
    interface_ips: &[std::net::IpAddr],
    port: u16,
) -> Vec<(Multiaddr, u16)> {
    let mut seen = std::collections::HashSet::new();
    let mut out = Vec::new();
    for ip in interface_ips {
        if !is_lan_scoped_ip(ip) || !seen.insert(*ip) {
            continue;
        }
        let addr_str = match ip {
            std::net::IpAddr::V4(v4) => format!("/ip4/{}/tcp/{}", v4, port),
            std::net::IpAddr::V6(v6) => format!("/ip6/{}/tcp/{}", v6, port),
        };
        if let Ok(addr) = addr_str.parse::<Multiaddr>() {
            out.push((addr, port));
        }
    }
    out
}

/// This host's interface addresses, via the same `if-addrs` enumeration
/// the swarm's self-address guard uses. Empty on enumeration failure.
pub fn local_interface_ips() -> Vec<std::net::IpAddr> {
    if_addrs::get_if_addrs()
        .map(|ifaces| ifaces.into_iter().map(|iface| iface.ip()).collect())
        .unwrap_or_default()
}

/// Result of attempting to bind to a port
#[derive(Debug, Clone)]
pub enum BindResult {
    /// Successfully bound
    Success { addr: Multiaddr, port: u16 },
    /// Failed to bind (permission denied, port in use, etc.)
    Failed { port: u16, error: String },
    /// Skipped (not attempted)
    Skipped { port: u16, reason: String },
}

/// Generate list of addresses to attempt binding to.
///
/// Deterministic transport assignment:
/// For every candidate port, at most ONE transport is generated and bound:
/// plain TCP (`/ip4/0.0.0.0/tcp/{port}` for IPv4, `/ip6/::/tcp/{port}` for IPv6).
/// WebSocket (`/ws`) dual-binding on the same port is eliminated so that inbound
/// connections never collide with mismatched transport protocol negotiation.
/// Ports are deduplicated across preferred_port, common_ports, additional_ports,
/// and the ephemeral random port (0).
pub fn generate_listen_addresses(config: &MultiPortConfig) -> Vec<(Multiaddr, u16)> {
    // LAN-only (farm) profile: bind the preferred port on each LAN-scoped
    // interface address and nothing else — no wildcard, no common ports,
    // no random port. If the host enumerates no LAN interface at all, fall
    // back to the single IPv4 wildcard on the preferred port so the node
    // can still listen; that fallback is the ONLY wildcard a LAN-only plan
    // can contain, and the swarm logs it as a fallback when it binds.
    if config.lan_only {
        let port = config.preferred_port.unwrap_or(9001);
        let plan = lan_listen_addresses(&local_interface_ips(), port);
        if !plan.is_empty() {
            return plan;
        }
        let fallback: Multiaddr = format!("/ip4/0.0.0.0/tcp/{}", port)
            .parse()
            .expect("valid IPv4 TCP multiaddr format");
        return vec![(fallback, port)];
    }

    let mut addresses = Vec::new();
    let mut seen_ports = std::collections::HashSet::new();

    // Helper to add IPv4 and IPv6 plain TCP addresses for a port (exactly one transport per port)
    let mut add_port = |port: u16| {
        if EXCLUDED_PORTS.contains(&port) {
            return;
        }
        if !seen_ports.insert(port) {
            return;
        }
        if config.enable_ipv4 {
            let tcp_addr: Multiaddr = format!("/ip4/0.0.0.0/tcp/{}", port)
                .parse()
                .expect("valid IPv4 TCP multiaddr format");
            addresses.push((tcp_addr, port));
        }
        if config.enable_ipv6 {
            let tcp_addr: Multiaddr = format!("/ip6/::/tcp/{}", port)
                .parse()
                .expect("valid IPv6 TCP multiaddr format");
            addresses.push((tcp_addr, port));
        }
    };

    // Add preferred port first (most prioritized)
    if let Some(port) = config.preferred_port {
        add_port(port);
    }

    // Add common ports next
    if config.enable_common_ports {
        for &port in COMMON_PORTS {
            add_port(port);
        }
    }

    // Add additional user-specified ports
    for &port in &config.additional_ports {
        add_port(port);
    }

    // Add random port last (0 = OS assigns)
    if config.enable_random_port {
        add_port(0);
    }

    addresses
}

/// Check if a port requires elevated privileges (ports < 1024 on Unix)
// PERIMETER-ALLOW-UNDERSCORE: `_port` IS read below under cfg(unix); on
// non-unix targets that arm compiles away and the parameter is genuinely
// unused there, so the underscore avoids a per-platform warning without
// needing two differently-named signatures.
pub fn requires_elevated_privileges(_port: u16) -> bool {
    #[cfg(unix)]
    {
        _port > 0 && _port < 1024
    }
    #[cfg(not(unix))]
    {
        false
    }
}

/// Analyze bind results and provide recommendations
pub fn analyze_bind_results(results: &[BindResult]) -> BindAnalysis {
    let mut successful = Vec::new();
    let mut failed_permission = Vec::new();
    let mut failed_in_use = Vec::new();
    let mut failed_other = Vec::new();

    for result in results {
        match result {
            BindResult::Success { addr, port } => {
                successful.push((addr.clone(), *port));
            }
            BindResult::Failed { port, error } => {
                if error.contains("permission") || error.contains("Permission") {
                    failed_permission.push(*port);
                } else if error.contains("in use") || error.contains("address already in use") {
                    failed_in_use.push(*port);
                } else {
                    failed_other.push((*port, error.clone()));
                }
            }
            BindResult::Skipped { .. } => {}
        }
    }

    // Categorize success level
    let has_common_port = successful
        .iter()
        .any(|(_, port)| COMMON_PORTS.contains(port));
    let has_random_port = successful
        .iter()
        .any(|(_, port)| *port == 0 || *port > 10000);

    let status = match (has_common_port, has_random_port, successful.len()) {
        (true, true, _) => ConnectivityStatus::Excellent,
        (true, false, _) => ConnectivityStatus::Good,
        (false, true, n) if n > 0 => ConnectivityStatus::Moderate,
        (false, false, n) if n > 0 => ConnectivityStatus::Limited,
        _ => ConnectivityStatus::None,
    };

    BindAnalysis {
        successful,
        failed_permission,
        failed_in_use,
        failed_other,
        status,
    }
}

/// Analysis of bind attempt results
#[derive(Debug)]
pub struct BindAnalysis {
    /// Successfully bound addresses
    pub successful: Vec<(Multiaddr, u16)>,
    /// Ports that failed due to permission issues
    pub failed_permission: Vec<u16>,
    /// Ports that failed because they're already in use
    pub failed_in_use: Vec<u16>,
    /// Ports that failed for other reasons
    pub failed_other: Vec<(u16, String)>,
    /// Overall connectivity assessment
    pub status: ConnectivityStatus,
}

impl BindAnalysis {
    /// Generate user-friendly report
    pub fn report(&self) -> String {
        let mut report = String::new();

        report.push_str(&format!(
            "[OK] Listening on {} address(es)\n",
            self.successful.len()
        ));

        for (addr, port) in &self.successful {
            let priority = if COMMON_PORTS.contains(port) {
                "priority"
            } else if *port == 0 || *port > 10000 {
                "random"
            } else {
                "custom"
            };
            report.push_str(&format!("  {} ({})\n", addr, priority));
        }

        if !self.failed_permission.is_empty() {
            report.push_str(&format!(
                "\n[WARNING] {} port(s) need elevated privileges: {:?}\n",
                self.failed_permission.len(),
                self.failed_permission
            ));
            report.push_str("  Tip: Run with sudo/admin rights, or use ports > 1024\n");
        }

        if !self.failed_in_use.is_empty() {
            report.push_str(&format!(
                "\n[WARNING] {} port(s) already in use: {:?}\n",
                self.failed_in_use.len(),
                self.failed_in_use
            ));
        }

        if !self.failed_other.is_empty() {
            report.push_str(&format!(
                "\n[WARNING] {} port(s) failed for other reasons\n",
                self.failed_other.len()
            ));
        }

        report.push_str(&format!("\nConnectivity: {:?}", self.status));

        report
    }
}

/// Overall connectivity assessment
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConnectivityStatus {
    /// Listening on both common ports and random port
    Excellent,
    /// Listening on common ports only
    Good,
    /// Listening on non-common ports
    Moderate,
    /// Very limited listening capabilities
    Limited,
    /// Not listening on any port
    None,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_generate_listen_addresses_default() {
        let config = MultiPortConfig::default();
        let addresses = generate_listen_addresses(&config);

        // Should have common ports * 2 (IPv4 + IPv6) + random port * 2
        assert!(
            addresses.len() >= COMMON_PORTS.len() * 2,
            "Should generate addresses for common ports"
        );
    }

    #[test]
    fn test_generate_listen_addresses_ipv4_only() {
        let config = MultiPortConfig {
            enable_common_ports: true,
            enable_random_port: true,
            additional_ports: vec![],
            enable_ipv4: true,
            enable_ipv6: false,
            preferred_port: None,
            lan_only: false,
        };
        let addresses = generate_listen_addresses(&config);

        // All addresses should be IPv4
        for (addr, _) in &addresses {
            assert!(
                addr.to_string().contains("/ip4/"),
                "Should only have IPv4 addresses"
            );
        }
    }

    #[test]
    fn test_generate_listen_addresses_custom_ports() {
        let config = MultiPortConfig {
            enable_common_ports: false,
            enable_random_port: false,
            additional_ports: vec![9999, 8888],
            enable_ipv4: true,
            enable_ipv6: false,
            preferred_port: None,
            lan_only: false,
        };
        let addresses = generate_listen_addresses(&config);

        assert_eq!(
            addresses.len(),
            2,
            "Should have 2 custom addresses (plain TCP)"
        );
        assert!(addresses.iter().any(|(_, port)| *port == 9999));
        assert!(addresses.iter().any(|(_, port)| *port == 8888));
    }

    #[test]
    fn test_requires_elevated_privileges() {
        #[cfg(unix)]
        {
            assert!(requires_elevated_privileges(80));
            assert!(requires_elevated_privileges(443));
            assert!(!requires_elevated_privileges(8080));
            assert!(!requires_elevated_privileges(9999));
        }
    }

    #[test]
    fn test_analyze_bind_results() {
        let results = vec![
            BindResult::Success {
                addr: "/ip4/0.0.0.0/tcp/443".parse().unwrap(),
                port: 443,
            },
            BindResult::Success {
                addr: "/ip4/0.0.0.0/tcp/12345".parse().unwrap(),
                port: 12345,
            },
            BindResult::Failed {
                port: 80,
                error: "Permission denied".to_string(),
            },
            BindResult::Failed {
                port: 8080,
                error: "Address already in use".to_string(),
            },
        ];

        let analysis = analyze_bind_results(&results);

        assert_eq!(analysis.successful.len(), 2);
        assert_eq!(analysis.failed_permission.len(), 1);
        assert_eq!(analysis.failed_in_use.len(), 1);
        assert_eq!(analysis.status, ConnectivityStatus::Excellent);
    }

    #[test]
    fn test_bind_analysis_report() {
        let results = vec![BindResult::Success {
            addr: "/ip4/0.0.0.0/tcp/443".parse().unwrap(),
            port: 443,
        }];

        let analysis = analyze_bind_results(&results);
        let report = analysis.report();

        assert!(report.contains("Listening on 1 address"));
        assert!(report.contains("443"));
        assert!(report.contains("priority"));
    }

    #[test]
    fn test_excluded_ports_filtered() {
        let config = MultiPortConfig {
            additional_ports: vec![9876, 9000],
            preferred_port: Some(9876),
            ..Default::default()
        };
        let addrs = generate_listen_addresses(&config);
        for (_, port) in addrs {
            assert_ne!(
                port, 9876,
                "Control API port 9876 must be excluded from listener addresses"
            );
        }
    }

    #[test]
    fn test_excluded_port_9002_wasm_bridge_never_emitted() {
        let ip_permutations = [
            (true, true),   // Dual-stack (IPv4 + IPv6)
            (true, false),  // IPv4 only
            (false, true),  // IPv6 only
            (false, false), // Neither
        ];

        for (enable_ipv4, enable_ipv6) in ip_permutations {
            let config = MultiPortConfig {
                enable_common_ports: true,
                enable_random_port: true,
                additional_ports: vec![9002, 9000, 8080],
                enable_ipv4,
                enable_ipv6,
                preferred_port: Some(9002),
                lan_only: false,
            };

            let addresses = generate_listen_addresses(&config);

            for (addr, port) in &addresses {
                assert_ne!(
                    *port, 9002,
                    "WASM bridge WebSocket port 9002 must never be emitted by multiport generator (ipv4={}, ipv6={})",
                    enable_ipv4, enable_ipv6
                );
                assert!(
                    !addr.to_string().contains("/tcp/9002"),
                    "Address {} must not contain port 9002 (ipv4={}, ipv6={})",
                    addr,
                    enable_ipv4,
                    enable_ipv6
                );
            }

            assert!(
                !addresses.iter().any(|(_, port)| *port == 9002),
                "generate_listen_addresses must not return port 9002 when explicitly requested (ipv4={}, ipv6={})",
                enable_ipv4, enable_ipv6
            );
        }
    }

    #[test]
    fn test_no_two_emitted_addresses_share_ip_port_pair() {
        let configs = vec![
            MultiPortConfig::default(),
            MultiPortConfig {
                enable_common_ports: true,
                enable_random_port: true,
                additional_ports: vec![443, 8080, 9999, 12345],
                enable_ipv4: true,
                enable_ipv6: true,
                preferred_port: Some(443),
                lan_only: false,
            },
            MultiPortConfig {
                enable_common_ports: true,
                enable_random_port: false,
                additional_ports: vec![9090, 80],
                enable_ipv4: true,
                enable_ipv6: false,
                preferred_port: Some(80),
                lan_only: false,
            },
        ];

        for config in configs {
            let addresses = generate_listen_addresses(&config);
            let mut seen_ip_ports = std::collections::HashSet::new();

            for (addr, port) in &addresses {
                let ip_family = if addr.to_string().starts_with("/ip4/") {
                    "ip4"
                } else if addr.to_string().starts_with("/ip6/") {
                    "ip6"
                } else {
                    panic!("unexpected address format: {}", addr);
                };

                let key = (ip_family, *port);
                assert!(
                    seen_ip_ports.insert(key),
                    "Duplicate (ip, port) detected: {:?} with addr {}",
                    key,
                    addr
                );
            }
        }
    }

    #[test]
    fn test_ipv4_and_ipv6_enabled_each_ip_port_appears_once() {
        let config = MultiPortConfig {
            enable_common_ports: true,
            enable_random_port: true,
            additional_ports: vec![7000, 8000],
            enable_ipv4: true,
            enable_ipv6: true,
            preferred_port: Some(9000),
            lan_only: false,
        };

        let addresses = generate_listen_addresses(&config);

        let mut counts = std::collections::HashMap::new();
        for (addr, port) in &addresses {
            let is_ipv4 = addr.to_string().starts_with("/ip4/");
            let is_ipv6 = addr.to_string().starts_with("/ip6/");
            assert!(is_ipv4 || is_ipv6, "Address must be IPv4 or IPv6: {}", addr);

            let key = (is_ipv4, *port);
            *counts.entry(key).or_insert(0) += 1;
        }

        for (key, count) in &counts {
            assert_eq!(
                *count, 1,
                "Expected (is_ipv4={}, port={}) to appear exactly once, appeared {} times",
                key.0, key.1, count
            );
        }

        let unique_ports: std::collections::HashSet<u16> =
            addresses.iter().map(|(_, port)| *port).collect();
        for port in unique_ports {
            let ipv4_count = addresses
                .iter()
                .filter(|(a, p)| *p == port && a.to_string().starts_with("/ip4/"))
                .count();
            let ipv6_count = addresses
                .iter()
                .filter(|(a, p)| *p == port && a.to_string().starts_with("/ip6/"))
                .count();

            assert_eq!(
                ipv4_count, 1,
                "Port {} should have exactly 1 IPv4 address",
                port
            );
            assert_eq!(
                ipv6_count, 1,
                "Port {} should have exactly 1 IPv6 address",
                port
            );
        }
    }

    #[test]
    fn test_failed_or_skipped_bind_not_advertised() {
        let successful_addr: Multiaddr = "/ip4/0.0.0.0/tcp/443".parse().unwrap();
        let failed_addr_port = 80;
        let skipped_addr_port = 8080;

        let results = vec![
            BindResult::Success {
                addr: successful_addr.clone(),
                port: 443,
            },
            BindResult::Failed {
                port: failed_addr_port,
                error: "Address already in use".to_string(),
            },
            BindResult::Skipped {
                port: skipped_addr_port,
                reason: "Not attempted".to_string(),
            },
        ];

        let analysis = analyze_bind_results(&results);

        assert_eq!(analysis.successful.len(), 1);
        assert_eq!(analysis.successful[0], (successful_addr, 443));

        assert!(
            !analysis
                .successful
                .iter()
                .any(|(_, p)| *p == failed_addr_port),
            "Failed port {} must not be present in successful addresses",
            failed_addr_port
        );
        assert!(
            !analysis
                .successful
                .iter()
                .any(|(_, p)| *p == skipped_addr_port),
            "Skipped port {} must not be present in successful addresses",
            skipped_addr_port
        );

        let report = analysis.report();
        assert!(report.contains("Listening on 1 address"));
        assert!(report.contains("443"));
        assert!(!report.contains("/tcp/80 ("));
        assert!(!report.contains("/tcp/8080 ("));
    }

    // FARM PROFILE (F1): the LAN-only listener plan must contain only
    // LAN-scoped interface binds at the preferred port — the field build
    // listened on a globally-routable IPv6 (2600:380:...) on five ports
    // because the plan was wildcards + common ports.
    #[test]
    fn lan_plan_binds_only_lan_scoped_interfaces_at_preferred_port() {
        use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
        let ifaces = vec![
            IpAddr::V4(Ipv4Addr::new(192, 168, 0, 42)), // farm LAN
            IpAddr::V4(Ipv4Addr::new(10, 77, 109, 53)), // private (non-LAN iface)
            IpAddr::V6("2600:380::1".parse::<Ipv6Addr>().unwrap()), // global v6: EXCLUDED
            IpAddr::V4(Ipv4Addr::new(8, 8, 8, 8)),      // public v4: EXCLUDED
            IpAddr::V4(Ipv4Addr::new(100, 64, 0, 1)),   // CGNAT shared: EXCLUDED
            IpAddr::V6("fe80::1".parse::<Ipv6Addr>().unwrap()), // link-local v6
            IpAddr::V6("fd00::7".parse::<Ipv6Addr>().unwrap()), // ULA
            IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1)),    // loopback
            IpAddr::V4(Ipv4Addr::new(192, 168, 0, 42)), // duplicate: deduped
        ];
        let plan = lan_listen_addresses(&ifaces, 9001);
        let strs: Vec<String> = plan.iter().map(|(a, _)| a.to_string()).collect();
        assert!(strs.contains(&"/ip4/192.168.0.42/tcp/9001".to_string()));
        assert!(strs.contains(&"/ip4/10.77.109.53/tcp/9001".to_string()));
        assert!(strs.contains(&"/ip6/fe80::1/tcp/9001".to_string()));
        assert!(strs.contains(&"/ip6/fd00::7/tcp/9001".to_string()));
        assert!(strs.contains(&"/ip4/127.0.0.1/tcp/9001".to_string()));
        assert_eq!(plan.len(), 5, "plan must exclude global/CGNAT and dedupe: {strs:?}");
        assert!(plan.iter().all(|(_, p)| *p == 9001));
        assert!(!strs.iter().any(|s| s.contains("2600:380")));
        assert!(!strs.iter().any(|s| s.contains("8.8.8.8")));
        assert!(!strs.iter().any(|s| s.contains("100.64")));
    }

    #[test]
    fn lan_plan_empty_when_no_lan_interfaces() {
        use std::net::{IpAddr, Ipv4Addr};
        let ifaces = vec![IpAddr::V4(Ipv4Addr::new(203, 0, 113, 7))];
        assert!(lan_listen_addresses(&ifaces, 9001).is_empty());
    }

    #[test]
    fn lan_only_config_generates_no_wildcard_or_global_plan() {
        let config = MultiPortConfig {
            lan_only: true,
            preferred_port: Some(9001),
            ..Default::default()
        };
        let plan = generate_listen_addresses(&config);
        assert!(!plan.is_empty());
        for (addr, port) in &plan {
            assert_eq!(*port, 9001, "LAN plan binds the preferred port only: {addr}");
            let s = addr.to_string();
            assert!(!s.contains("/ip6/::/"), "no IPv6 wildcard in LAN plan: {s}");
            // The single permitted wildcard is the no-LAN-interface fallback.
            if s.contains("/ip4/0.0.0.0/") {
                assert_eq!(plan.len(), 1, "wildcard only as the sole fallback entry");
                continue;
            }
            // Every concrete bind must be a LAN-scoped IP.
            let ip_str = s
                .trim_start_matches("/ip4/")
                .trim_start_matches("/ip6/")
                .split('/')
                .next()
                .unwrap()
                .to_string();
            let ip: std::net::IpAddr = ip_str.parse().expect("listener ip parses");
            assert!(is_lan_scoped_ip(&ip), "LAN plan bind must be LAN-scoped: {s}");
        }
    }

    #[test]
    fn default_config_is_not_lan_only() {
        assert!(!MultiPortConfig::default().lan_only);
    }
}
