// Envelope-sourced dial-candidate store ("hint store").
//
// Identity envelopes (`scm.message.identity.v1`) carry the sender's fresh
// listeners / external_addresses / connection_hints. This module keeps the
// most recent set per libp2p PeerId so outbound paths can DIAL those hints
// when the routing table still only knows stale LAN addresses — the exact
// live-cell failure seen 2026-08-25 (phone on cellular, Windows CLI holding
// stale `route=direct relay=- candidate=1/1` candidates only).
//
// Deliberately process-global: envelope parsing happens on the CLI event
// loop while dial decisions happen inside the swarm task, and both live in
// one process per node (CLI, Android FFI, headless relay alike).

use crate::transport::addr_filter::{is_dialable_multiaddr_parsed, DnsPolicy, NetworkMode};
use libp2p::{Multiaddr, PeerId};
use parking_lot::RwLock;
use std::collections::HashMap;
use std::sync::OnceLock;

/// Cap on stored candidates per peer, mirroring the envelope caps
/// (MAX_CONNECTION_HINTS = 6) with a little headroom.
pub const MAX_HINTS_PER_PEER: usize = 8;

/// Hints older than this are dropped: cellular/NAT mappings churn, and
/// dialing a day-old address is pure backoff noise.
pub const HINT_TTL_SECS: u64 = 24 * 60 * 60;

#[derive(Debug, Clone)]
struct PeerHintEntry {
    addrs: Vec<Multiaddr>,
    /// Addresses this peer's envelope listed WITH a `/p2p/<id>` that names a
    /// different identity, stored stripped so they can be matched against dial
    /// candidates. #791: the id is removed by `transport_only` before the dial
    /// path sees the address, so without this the pre-dial structural check can
    /// never detect the conflict and the same impossible pair is re-dialed until
    /// the backoff ladder gives up.
    identity_mismatched_addrs: Vec<Multiaddr>,
    updated_unix: u64,
}

fn hint_entries() -> &'static RwLock<HashMap<PeerId, PeerHintEntry>> {
    static HINTS: OnceLock<RwLock<HashMap<PeerId, PeerHintEntry>>> = OnceLock::new();
    HINTS.get_or_init(|| RwLock::new(HashMap::new()))
}

fn now_unix() -> u64 {
    web_time::SystemTime::now()
        .duration_since(web_time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

/// Strip any trailing `/p2p/<peer>` component: the peer identity is pinned by
/// `DialOpts::peer_id` at dial time, and keeping it would duplicate the
/// component libp2p appends itself.
fn transport_only(addr: &Multiaddr) -> Multiaddr {
    addr.iter()
        .filter(|p| !matches!(p, libp2p::multiaddr::Protocol::P2p(_)))
        .collect()
}

/// Record freshly learned route hints for a peer from an identity envelope.
///
/// Each hint must parse as a Multiaddr and pass the same dialability filter
/// used at every other remote-supplied-address boundary (SSRF gate:
/// `NetworkMode::Local` + `DnsPolicy::Reject`). Newer annotations replace the
/// previous set wholesale — stale addresses never outlive a fresher envelope.
pub fn annotate_peer_hints(peer_id: PeerId, hints: &[String]) {
    let mut addrs: Vec<Multiaddr> = Vec::with_capacity(hints.len());
    let mut identity_mismatched_addrs: Vec<Multiaddr> = Vec::new();
    for hint in hints {
        let trimmed = hint.trim();
        if trimmed.is_empty() {
            continue;
        }
        let Ok(addr) = trimmed.parse::<Multiaddr>() else {
            continue;
        };
        let stripped = transport_only(&addr);
        if stripped.is_empty() {
            continue;
        }
        if !is_dialable_multiaddr_parsed(&stripped, NetworkMode::Local, DnsPolicy::Reject) {
            continue;
        }
        // #791: record the identity conflict while the `/p2p/<id>` is still
        // visible. The address is still stored as a candidate: whether it is
        // reachable as the advertised identity is a separate question, and this
        // function's job is evidence, not policy. It only stops the pair from
        // being re-dialed as an impossible one.
        // Relay-mediated addresses are judged on the identity AFTER the circuit
        // marker, not exempted wholesale: in
        // `/ip4/<relay>/tcp/<port>/p2p/<relay>/p2p-circuit/p2p/<target>` the
        // identity before the marker is the relay's and is SUPPOSED to differ from
        // the peer being dialed, but the identity after it is the target and must be
        // this peer. Treating the whole class as unjudgeable (review of the first
        // head, 93c14bfac) left a circuit hint whose target names someone else
        // re-dialed at full cost - the same defect one component deeper. Only an
        // address with no identity at all after the marker cannot be judged.
        let advertised = {
            let mut after_circuit = false;
            let mut terminal_after_circuit: Option<libp2p::PeerId> = None;
            let mut last_any: Option<libp2p::PeerId> = None;
            for protocol in addr.iter() {
                match protocol {
                    libp2p::multiaddr::Protocol::P2pCircuit => {
                        // A nested circuit (`/p2p/R1/p2p-circuit/p2p/R2/p2p-circuit`)
                        // starts a new leg: an identity seen before this marker is
                        // an intermediate relay for the leg that just ended, not a
                        // target of the address. Reset, or R2 above would be
                        // judged as this peer's target and a reachable nested
                        // route would be quarantined (review of 92b5a6a56).
                        after_circuit = true;
                        terminal_after_circuit = None;
                    }
                    libp2p::multiaddr::Protocol::P2p(advertised) => {
                        last_any = Some(advertised);
                        if after_circuit {
                            terminal_after_circuit = Some(advertised);
                        }
                    }
                    _ => {}
                }
            }
            if after_circuit {
                terminal_after_circuit
            } else {
                last_any
            }
        };
        if let Some(advertised) = advertised {
            if advertised != peer_id && !identity_mismatched_addrs.contains(&stripped) {
                tracing::debug!(
                    "[HINT-STORE] hint for {} advertises a different identity ({}); recorded for structural quarantine",
                    peer_id,
                    advertised
                );
                identity_mismatched_addrs.push(stripped.clone());
            }
        }
        if !addrs.contains(&stripped) {
            addrs.push(stripped);
        }
        if addrs.len() >= MAX_HINTS_PER_PEER {
            break;
        }
    }
    if addrs.is_empty() && identity_mismatched_addrs.is_empty() {
        return;
    }
    hint_entries().write().insert(
        peer_id,
        PeerHintEntry {
            addrs,
            identity_mismatched_addrs,
            updated_unix: now_unix(),
        },
    );
}

/// Whether this exact address was announced for `peer_id` while advertising a
/// DIFFERENT peer identity (#791).
///
/// The dial path strips `/p2p/` before it can inspect the address, so this is the
/// only place the conflict is still known. Callers should treat a `true` here as
/// a structurally impossible pair rather than a dial candidate.
pub fn hint_identity_mismatch(peer_id: PeerId, addr: &Multiaddr) -> bool {
    let now = now_unix();
    let entries = hint_entries().read();
    match entries.get(&peer_id) {
        Some(entry) if now.saturating_sub(entry.updated_unix) <= HINT_TTL_SECS => {
            entry.identity_mismatched_addrs.contains(addr)
        }
        _ => false,
    }
}

/// Fresh, dialable envelope-sourced candidates for a peer, newest first.
/// Returns an empty vector when nothing was annotated or the entry expired.
pub fn peer_hint_dial_candidates(peer_id: PeerId) -> Vec<Multiaddr> {
    let now = now_unix();
    let mut entries = hint_entries().write();
    match entries.get(&peer_id) {
        Some(entry) if now.saturating_sub(entry.updated_unix) <= HINT_TTL_SECS => {
            entry.addrs.clone()
        }
        Some(_) => {
            // Expired: drop eagerly so repeated sends do not keep re-reading it.
            entries.remove(&peer_id);
            Vec::new()
        }
        None => Vec::new(),
    }
}

/// Whether any (unexpired) hints exist for this peer.
#[allow(dead_code)]
pub fn has_peer_hints(peer_id: PeerId) -> bool {
    !peer_hint_dial_candidates(peer_id).is_empty()
}

/// Drop every hint entry older than `max_age` (memory hygiene).
pub fn prune_older_than(max_age_secs: u64) {
    let now = now_unix();
    hint_entries()
        .write()
        .retain(|_, entry| now.saturating_sub(entry.updated_unix) <= max_age_secs);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pid() -> PeerId {
        libp2p::identity::Keypair::generate_ed25519()
            .public()
            .to_peer_id()
    }

    #[test]
    fn annotate_keeps_dialable_hints_and_strips_p2p_suffix() {
        let peer = pid();
        let other = format!("/ip4/10.42.0.19/tcp/45123/p2p/{}", pid());
        let hints = vec![
            other.clone(),
            "/ip4/203.0.113.7/tcp/4001".to_string(),
            "not-a-multiaddr".to_string(),
            "".to_string(),
            "/dns4/repointable.example/tcp/4001".to_string(),
        ];
        annotate_peer_hints(peer, &hints);

        let candidates = peer_hint_dial_candidates(peer);
        assert_eq!(candidates.len(), 2);
        assert!(candidates.contains(&"/ip4/10.42.0.19/tcp/45123".parse::<Multiaddr>().unwrap()));
        assert!(candidates.contains(&"/ip4/203.0.113.7/tcp/4001".parse::<Multiaddr>().unwrap()));
        for candidate in &candidates {
            assert!(!candidate
                .iter()
                .any(|p| matches!(p, libp2p::multiaddr::Protocol::P2p(_))));
        }
    }

    #[test]
    fn hint_advertising_another_identity_is_recorded_as_mismatched() {
        let peer = pid();
        let other = pid();
        let stripped: Multiaddr = "/ip4/10.9.9.9/tcp/4001".parse().unwrap();
        let mismatched: Multiaddr =
            format!("/ip4/10.9.9.9/tcp/4001/p2p/{}", other).parse().unwrap();
        annotate_peer_hints(peer, &[mismatched.to_string()]);

        // Evidence, not policy: the address is still a candidate, but the pair is
        // recorded as structurally impossible so the dial path can quarantine it
        // (#791).
        assert!(peer_hint_dial_candidates(peer).contains(&stripped));
        assert!(hint_identity_mismatch(peer, &stripped));

        // The same address announced with THIS peer's id is not a mismatch, and a
        // fresh envelope replaces the old evidence.
        let matching: Multiaddr =
            format!("/ip4/10.9.9.9/tcp/4001/p2p/{}", peer).parse().unwrap();
        annotate_peer_hints(peer, &[matching.to_string()]);
        assert!(!hint_identity_mismatch(peer, &stripped));
    }

    #[test]
    fn relay_mediated_and_terminal_identity_hints_are_not_mismatches() {
        let peer = pid();
        let relay = pid();

        // A relay circuit address names the RELAY in an intermediate /p2p/ and the
        // peer at the end. That is the normal shape and must never be quarantined
        // as an identity conflict.
        let circuit = format!("/ip4/10.9.9.20/tcp/4001/p2p/{relay}/p2p-circuit/p2p/{peer}");
        annotate_peer_hints(peer, &[circuit]);
        for candidate in peer_hint_dial_candidates(peer) {
            assert!(!hint_identity_mismatch(peer, &candidate), "{candidate}");
        }

        // A non-circuit address is judged by its TERMINAL identity, not the first
        // /p2p/ it happens to contain.
        let layered = format!("/ip4/10.9.9.21/tcp/4001/p2p/{relay}/p2p/{peer}");
        annotate_peer_hints(peer, &[layered]);
        for candidate in peer_hint_dial_candidates(peer) {
            assert!(!hint_identity_mismatch(peer, &candidate), "{candidate}");
        }
    }

    #[test]
    fn circuit_hint_whose_target_names_another_peer_is_a_mismatch() {
        let peer = pid();
        let relay = pid();
        let other = pid();

        // #791 remainder: the identity after the circuit marker is the TARGET and
        // must be this peer. A circuit hint whose target is someone else is exactly
        // as impossible as a direct hint that names someone else, and used to be
        // exempted wholesale.
        let wrong_target =
            format!("/ip4/10.9.9.30/tcp/4001/p2p/{relay}/p2p-circuit/p2p/{other}");
        annotate_peer_hints(peer, &[wrong_target]);
        let relay_path: Multiaddr = "/ip4/10.9.9.30/tcp/4001/p2p-circuit".parse().unwrap();
        assert!(peer_hint_dial_candidates(peer).contains(&relay_path));
        assert!(hint_identity_mismatch(peer, &relay_path));

        // With no identity after the marker the address names only the relay, so
        // there is nothing to judge and it must not be quarantined.
        let bare_circuit = format!("/ip4/10.9.9.31/tcp/4001/p2p/{relay}/p2p-circuit");
        annotate_peer_hints(peer, &[bare_circuit]);
        let bare_path: Multiaddr = "/ip4/10.9.9.31/tcp/4001/p2p-circuit".parse().unwrap();
        assert!(!hint_identity_mismatch(peer, &bare_path));

        // A nested circuit starts a new leg: the identity before the second
        // marker is that leg's relay, not a target. Judging it would quarantine a
        // reachable nested route (review of 92b5a6a56).
        let relay2 = pid();
        let nested = format!(
            "/ip4/10.9.9.32/tcp/4001/p2p/{relay}/p2p-circuit/p2p/{relay2}/p2p-circuit"
        );
        annotate_peer_hints(peer, &[nested]);
        let nested_path: Multiaddr = "/ip4/10.9.9.32/tcp/4001/p2p-circuit/p2p-circuit"
            .parse()
            .unwrap();
        assert!(!hint_identity_mismatch(peer, &nested_path));

        // But a nested circuit that DOES end in another peer's identity is still
        // this peer's business: the terminal identity after the last marker is a
        // target.
        let nested_wrong = format!(
            "/ip4/10.9.9.33/tcp/4001/p2p/{relay}/p2p-circuit/p2p/{relay2}/p2p-circuit/p2p/{other}"
        );
        annotate_peer_hints(peer, &[nested_wrong]);
        let nested_wrong_path: Multiaddr = "/ip4/10.9.9.33/tcp/4001/p2p-circuit/p2p-circuit"
            .parse()
            .unwrap();
        assert!(hint_identity_mismatch(peer, &nested_wrong_path));
    }

    #[test]
    fn newer_annotation_replaces_previous_set() {
        let peer = pid();
        annotate_peer_hints(peer, &["/ip4/192.168.0.121/tcp/9090".to_string()]);
        assert_eq!(peer_hint_dial_candidates(peer).len(), 1);

        // Phone moved to cellular: fresh envelope carries only the new reachables.
        annotate_peer_hints(peer, &["/ip4/100.66.12.34/tcp/41234".to_string()]);
        let candidates = peer_hint_dial_candidates(peer);
        assert_eq!(candidates.len(), 1);
        assert!(candidates.contains(&"/ip4/100.66.12.34/tcp/41234".parse::<Multiaddr>().unwrap()));
    }

    #[test]
    fn unknown_peer_has_no_candidates_and_cap_is_enforced() {
        assert!(!has_peer_hints(pid()));

        let peer = pid();
        let many: Vec<String> = (0..20)
            .map(|i| format!("/ip4/10.0.0.{}/tcp/{}", i, 1000 + i))
            .collect();
        annotate_peer_hints(peer, &many);
        assert_eq!(peer_hint_dial_candidates(peer).len(), MAX_HINTS_PER_PEER);
    }

    #[test]
    fn restricted_hosts_never_become_hints() {
        let peer = pid();
        annotate_peer_hints(
            peer,
            &[
                "/ip4/169.254.169.254/tcp/80".to_string(),
                "/ip4/127.0.0.1/tcp/8080".to_string(),
                "/ip6/::1/tcp/9090".to_string(),
            ],
        );
        // Loopback is filtered by the dialability gate; metadata endpoints too.
        assert!(peer_hint_dial_candidates(peer).is_empty());
    }
}
