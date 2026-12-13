# Pass 4 — binding tests per property

Each Lean property is bound to the shipped behavior by a named test (or
test set) in the tree. The Lean model states the property; the binding
test pins the corresponding production code to the same behavior. A
property counts as closed only when its proof passes `lean_ci.sh`
(all four stages) AND its binding test is green in the suite run of
record for the same tree.

| Property | Proof module | Binding test(s) | Suite |
|---|---|---|---|
| V1 message-state integrity | Proofs/V1MessageState.lean | `MessageStateBookTest` (9 tests incl. the f916284a verdict-then-receipt fixture and the no-receipt fixture) | Android unit |
| V2 outbox retention | Proofs/V2OutboxRetention.lean | `OutboxRetentionFixtureTest` (retention across failure + restart; previous-build-format fixture = upgrade leg) | Android unit |
| V3 canonical identity | Proofs/V3CanonicalIdentity.lean | `IdentityUnificationCanonicalIdTest` (canonical resolution; message path keeps canonical pubkey), `CanonicalNodeGateTest` (gossip never counts as discovery/online; counters = canonical nodes) | Android unit |
| V4 farm dial policy | Proofs/V4DialPolicy.lean | `FarmProfileDiagnosticsTest` (profile disables named on the record); core dial-policy tests in `core` suite | Android unit + core |
| V5 encryption usage | Proofs/V5EncryptionUsage.lean | `IdentityUnificationCanonicalIdTest` canonical-pubkey tests (send resolves to the canonical key, never the raw hint hash) | Android unit |
| V6 export completeness | Proofs/V6ExportCompleteness.lean | `DiagnosticsBundleProofTest` (bundle log section = complete store log), `DiagnosticsBundleAttributionTest` (header stamps app_version, git hash, build_time) | Android unit |
| V7 listener scope | Proofs/V7ListenerScope.lean | core `mobile_bridge::tests::lan_only_swarm_listeners_are_lan_scoped`; `FarmProfileDiagnosticsTest` listener leg | core + Android unit |

## V3 statement correction (recorded, not silent)

The plan's V3 clause was originally phrased per-entry: "a ledger entry
without direct transport evidence is never counted in the discovered
set." Formalized literally (`e.direct = false → e.peer ∉
discoveredPeers es`) the statement is FALSE, machine-checked
counterexample: `es = [⟨peer 1, direct true⟩, ⟨peer 1, direct
false⟩]` yields `discoveredPeers es = [1]` — the gossip-only entry's
peer is in the set via the other entry for the same peer (list
membership is value-based). The property the shipped semantics
actually guarantees, and the one proved, is the pair:

- `gossip_only_contributes_nothing` — a non-direct entry contributes
  no peer to the set, and
- `discovered_implies_direct` — every peer in the discovered set is
  backed by a direct-evidence entry.

Together they are exactly "gossip never counts as discovery," stated
in the direction that is true of the shipped code.
