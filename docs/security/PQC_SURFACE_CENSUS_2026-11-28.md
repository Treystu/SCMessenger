# PQC surface census — RSA/ECC-only surfaces, signatures first

Status: census for issue #821 (lesson L5). Read-only inventory: nothing in this
document changes code. Every row's evidence is a `git grep` / `sed` read against
`main` `65fb575056660b7c0e9538bf46d73d551cbf2b18` on 2026-11-28, cited as
`file:line` in that row's section below; no runtime observation is claimed, and
no build was attempted (disk verdict BLOCKED).

Deadline basis (certain): NIST phases RSA/ECC out after 2030 and disallows after
2035. That is the planning horizon, not a fire alarm. The existing posture —
classical plus post-quantum where it is already available — is the right one,
and this census exists to show where the post-quantum half is missing rather
than to trigger an emergency change.

## Summary

Signatures first, as the acceptance requires. The first row is the surface the
issue predicted: message signatures are Ed25519-only, because ML-KEM is a KEM
and covers confidentiality, not authenticity.

| Surface | Priority | Algorithm today | PQ or hybrid? | Long-lived? | Migration date or rationale |
|---|---|---|---|---|---|
| Message envelope signatures | 1 | Ed25519 only (v1 and v2 envelopes) | **No** — ECC-only | no — per message | 2030 target: envelope v3 carrying an ML-DSA-65 signature over the same tagged bytes, both required (operator: wire format / API contract). |
| Identity key bundle signatures | 1 | Ed25519 **and** ML-DSA-65, both required (v3 bundle) | **Hybrid today** | yes — identity keys are stable | No date. Retire the legacy Ed25519-only accept path when the fleet reports no pre-v3 bundles (operator, compatibility). |
| Invite / relay tokens | 2 | Ed25519 + optional ML-DSA-65 | Hybrid when the PQ signature is present | yes — invite lifetime | No-migration rationale: the PQ field already exists and is verified when present, so the row's gap is a compatibility window, not a missing algorithm; it closes with the identity-bundle rule. |
| Message key exchange (V2 ratcheted envelope) | 2 | X25519 + ML-KEM-768 hybrid | **Hybrid today** | session lifetime | No migration needed; V2 is already hybrid. |
| Message key exchange (V1 envelope) | 2 | X25519 only | **No** — ECC-only | session lifetime | No date in the tree. Retire V1 acceptance (operator: compatibility); 2030 is the planning target to stop accepting it. |
| Stored data at rest | 2 | XChaCha20-Poly1305 under a session key | Symmetric; HNDL risk is the key-exchange rows above | yes — stored messages | No date; inherits its posture from the key-exchange rows, not from the AEAD. |
| Backups / exports | 2 | XChaCha20-Poly1305; Blake3 (device-bound) or Argon2id (user export) | Symmetric only | yes — user-held files | No migration: the cipher is not the exposure; passphrase strength is the control. |
| Android release signing | 3 | JKS/PKCS12 keystore (RSA or EC per key) | No | yes — app signing identity | No-migration rationale: no PQ code signing exists on Google Play to adopt. Revisit when it ships. |
| Apple release signing | 3 | Apple codesign (ECDSA P-256) | No | yes | No-migration rationale: no PQ code signing exists in the Apple toolchain. Revisit when it ships. |
| TLS (WebSocket transport) | 4 | rustls 1.3, webpki roots (ECDHE + RSA/ECDSA auth) | No | per connection | 2030 target, gated on rustls shipping a hybrid group; this project cannot decide it alone and no date is set here. |
| Third-party crypto crates | with rows | ed25519-dalek 2.1, x25519-dalek 2.0, curve25519-dalek 4.1, ml-dsa 0.1.1, libcrux-ml-kem, chacha20poly1305, argon2, blake3 | PQ available for KEM and signatures | n/a | No new dependency required; the PQ half is already in the tree. |

## Row 1 — Message envelope signatures (priority 1: this is the ECC-only one)

What is there today: `sign_envelope` (`core/src/crypto/encrypt.rs:909`) and
`sign_envelope_v2` (`:974`) both sign the envelope bytes with
`sender_signing_key.sign(...)` — an Ed25519 `SigningKey` (`encrypt.rs:919`,
`:986`). `SignedEnvelope` and `SignedEnvelopeV2` carry a single `signature`
field (`core/src/message/types.rs:106`, `:142`), and a grep for `pq_signature`
and `v3` in `core/src/message/codec.rs` and `core/src/crypto/encrypt.rs`
returns nothing outside tests.

Why it matters: ML-KEM is a KEM. It protects confidentiality, not authenticity,
so the identity's hybrid bundle does not make message signatures
post-quantum. A signature forgery is not a harvest-now-decrypt-later problem,
but it is the surface NIST's signature deprecation is about, and this is the
only place the project signs every message with a classical-only primitive.

Natural counterpart: ML-DSA-65 is already in the tree for bundles and invites
(`core/src/crypto/pq/mldsa.rs`, `ml-dsa = 0.1.1` in `core/Cargo.toml:33`), so a
v3 envelope that carries an ML-DSA-65 signature over the same tagged bytes and
requires both to verify would mirror the bundle rule exactly.

Migration date: 2030 planning target. It needs a wire-format addition (envelope
v3) and a compatibility window, which is an API-contract change — operator
decision under AGENTS.md rule 9, not a lane edit.

## Row 2 — Identity key bundle signatures (priority 1)

What is there today: the identity key bundle is dual-signed. `verify_bundle`
requires **both** the Ed25519 and the ML-DSA-65 signature over one sig-input
(`core/src/identity/keys.rs:630-665`: the v3 branch computes
`ed_verified && mldsa_verified`, with the ML-DSA input binding
`ed25519_public || x25519_public || mlkem_encaps_key || mldsa_public ||
created_at || supported_suites`). Key generation always produces the ML-DSA
keypair (`core/src/identity/keys.rs:301`), and signing is available as
`sign_mldsa` (`:340-347`).

Residual ECC-only surface: when a bundle carries no ML-DSA fields, `verify_bundle`
falls through to the legacy Ed25519-only path — the same expression the v3
comment describes. So the *current* identity format is hybrid, and an
*older or crafted* bundle is classical-only by design for compatibility.

Migration date: no migration needed for the current format. The legacy
Ed25519-only accept path is the item to retire when the fleet reports no
pre-v3 bundles; that is a compatibility decision for the operator and is not
taken here.

## Row 3 — Invites and relay tokens (priority 2)

`core/src/relay/invite.rs:362` verifies an ML-DSA signature when the token
carries `pq_signature` (`:739` signs it). The Ed25519 half is checked
independently. So invites are hybrid when the PQ field is present, classical
otherwise; the gap is the compatibility window, and it closes with the same
rule as the identity bundle.

## Row 4 — Message key exchange, V2 ratcheted envelope (priority 2, the harvest-now-decrypt-later surface)

The V2 session bootstrap uses `crate::crypto::pq::hybrid::hybrid_encapsulate`
and `hybrid_decapsulate` (`core/src/crypto/ratchet.rs:463`, `:555`, `:646`,
`:723`) — X25519 plus ML-KEM-768, as the module doc in
`core/src/crypto/pq/hybrid.rs:6` states. The V2 receive path requires the PQ
material and refuses without it (`encrypt.rs:634-660`: "V2 ratcheted envelope
received, but missing keys/bundles for hybrid init").

No migration needed: V2 is already hybrid.

## Row 5 — Message key exchange, V1 envelope (priority 2)

`decrypt_with_ratchet_fallback`'s V1 branch builds a classical receiver session
from Ed25519/X25519 only (`encrypt.rs:672-695`). A V1 session captured today is
decryptable by a future quantum adversary; that is precisely why the V2 rule
matters and why V1 is the row to retire.

No date in the tree for retiring V1 acceptance; 2030 is the planning target.

## Row 6 — Stored messages at rest (priority 2)

Stored ciphertext is the envelope ciphertext, so confidentiality at rest is
XChaCha20-Poly1305 under a key derived from the session bootstrap (the backup
module documents the same AEAD family: `core/src/crypto/backup.rs:1-22`). The
per-contact key material is described as "X25519 / XChaCha20-Poly1305
established out of band" (`core/src/store/ledger_entry.rs:345`). Symmetric
primitives are not the quantum risk here — the key-exchange rows are, because
harvest-now-decrypt-later attacks the handshake.

No migration date: this row inherits its posture from rows 4 and 5.

## Row 7 — Backups and exports (priority 2)

`core/src/crypto/backup.rs:1-22`: XChaCha20-Poly1305 with a 24-byte nonce;
Blake3-derived keys for device-bound backups, Argon2id for user-facing exports,
with old tags still decrypted for compatibility. Symmetric-only; no migration
date. Passphrase strength, not the cipher, is the control.

## Row 8 — Android release signing (priority 3)

`android/app/build.gradle:97-158` configures a release signing config from
`SCMESSENGER_KEYSTORE_*` (or legacy `KEYSTORE_*`, or `keystore.properties`), and
`.github/workflows/release.yml:131` fails closed when a version tag is built
without `SCMESSENGER_KEYSTORE_BASE64`. The key algorithm is whatever the
keystore holds — RSA or EC — both classical.

No-migration rationale: Google Play offers no post-quantum code signing, so
there is nothing to migrate to. The quantum risk to code signing is a forgery
risk, not a decryption risk; revisit when the platform ships a PQ signing path.

## Row 9 — Apple release signing (priority 3)

Apple codesign with the standard Apple identity (ECDSA P-256). No-migration
rationale: the Apple toolchain offers no post-quantum code signing to adopt;
revisit when it does.

## Row 10 — TLS / relay transport (priority 4)

`core/Cargo.toml:93` and `:119` enable `tokio-tungstenite` with
`rustls-tls-webpki-roots`; `Cargo.toml:65` pins `tokio-tungstenite 0.24`. TLS
1.3 with classical ECDHE and RSA/ECDSA authentication — no hybrid group is
configured.

Migration date: 2030 planning target, driven by rustls support for a hybrid
group rather than by anything this project can decide alone. No action now.

## Row 11 — Third-party crypto dependencies

`ed25519-dalek 2.1`, `x25519-dalek 2.0`, `curve25519-dalek 4.1`
(`Cargo.toml:50-54`), `ml-dsa 0.1.1` (`core/Cargo.toml:33`), `libcrux_ml_kem`
(`core/src/crypto/pq/mod.rs:6`), `chacha20poly1305`, `argon2`, `blake3`
(`core/src/crypto/backup.rs:19-22`). The classical crates are the ones the rows
above name; the PQ crates are already present and used. No new dependency is
required by this census.

## What this census does not claim

- No runtime or interoperability test was run; every statement is a source read.
- Key sizes and parameter sets of the deployed Android/Apple signing keys were
  not read (the keystore is not in this checkout) — "RSA or EC" is from the
  build configuration, not from a parsed certificate.
- No migration is proposed as done. The envelope-signature row, V1 key-exchange
  retirement, and TLS carry the ECC-only posture today; the first two need an
  operator decision because they change wire format and compatibility.
