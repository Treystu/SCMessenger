# November 2026 lesson set: M5 formal-verification design, M6 perimeter census, M9 mesh blast radius

Status: deliverable for issue #823 (lessons M5, M6, M9). Read-only inventory and
design: no code changes, no configuration changes. Every figure below comes from
a read against `main` `65fb575056660b7c0e9538bf46d73d551cbf2b18` on 2026-11-28,
cited with the command or `file:line` that produced it. Nothing was built or run
(disk verdict BLOCKED); no runtime claim is made.

Evidence tier discipline (carried from the issue): the Signal Lean-verification
report that motivates M5 is [reported] from a video, not a primary read, and
nothing in this document treats it as verified. The M5 section is a design and a
first-core pick for the in-house Lean scope this project already adopted; it is
not a commitment to prove the codebase.

## M5 — formal verification: design and first core

### Design

The shape the precedent suggests, stated for this repository:

1. **Security goals, written as properties over the compiled interface.** For
   each core: what must be true of its outputs for every input an attacker can
   supply. Written against the Rust signatures, not against an idealised model,
   so the property is about the code that ships.
2. **Theorems, one per goal.** Small, quantified over the core's public
   functions only. A theorem that needs internal state is out of scope for the
   in-house scope discipline (small, stable, pure, high-bug-cost).
3. **Machine-checked proofs**, with **statement-equivalence as its own step**: a
   checker certifies the proof, not the statement, so the statement must be
   shown to be the goal (the "the proof is right, the theorem is wrong" failure
   mode is the one a checker cannot catch).
4. **Human review focused on steps 1 and 3** — the statement and its
   equivalence to the goal — because those are the steps the machine does not
   close.

### First core: `core/src/crypto/pq/hybrid.rs`

Selection, by the scope rule (small, stable, pure, high bug cost):

- **Small.** 253 lines, mid-sized against its neighbours (`pq/mod.rs` 155,
  `pq/mldsa.rs` 199), and pure: it combines two shared secrets, with no I/O, no
  async, no clock.
- **Stable.** It is the X25519 + ML-KEM-768 combiner named in the #821 census,
  and the V2 receive path refuses to proceed without it
  (`core/src/crypto/encrypt.rs:634-660`). Its interface is a pair of encapsulate
  and decapsulate functions, not a protocol.
- **High bug cost.** A defect here does not fail a test loudly; it silently
  weakens every V2 session's confidentiality. This is the single place where the
  classical and post-quantum halves become one secret, so it is the highest
  value per line in the tree.
- **Existing test surface.** 6 `#[test]` functions in the file
  (`git grep -c "#\[test\]" -- core/src/crypto/pq/hybrid.rs` -> 6), which gives
  the proof work a differential target: every theorem's statement should
  predict what those tests observe.

Statements to prove, in the order that pays first:

1. **Agreement.** For any keypair and any message, the encapsulating side's
   derived secret equals the decapsulating side's. (What the roundtrip tests
   sample; the theorem quantifies over all inputs.)
2. **Both halves bind.** Changing either half's contribution changes the derived
   secret — i.e. the combination is not a no-op on one side, which is the
   failure that would silently drop the post-quantum half.
3. **No half disclosed.** The transcript (the hybrid ciphertext) reveals neither
   half's secret under the standard assumptions — stated as an assumption-
   carrying theorem, because a checker proves structure, not hardness.

### Next cores, if the first lands

`core/src/crypto/pq/mldsa.rs` (199 lines, 7 tests) and
`core/src/routing/smart_retry.rs` (328 lines, 11 tests, exponential backoff with
pure delay arithmetic). Both are pure and small; the retry module's bug cost is
availability rather than confidentiality, so it ranks after the two crypto
cores.

### What M5 does not do

It does not propose proving the whole tree, and it does not adopt a new tool:
the in-house Lean scope is already adopted. It picks the first core and states
the goals. Selecting the toolchain version, CI wiring and the review burden is
an operator decision (rule 9).

## M6 — the boring perimeter, with figures

Four rows. Each figure is a read, and each row names what it does **not** show.

### Row 1 — patch latency

- Pipeline: `.github/dependabot.yml` runs `weekly` for cargo, github-actions and
  gradle, with open-PR limits 10 / 5 / 5 and minor+patch grouped for Rust. So
  the fastest a dependency update can appear is the next weekly run, not within
  24 hours.
- Measured open ages, from `gh pr list --state open --json createdAt` on
  2026-11-28: `#528`, `#534`, `#538`, `#540`, `#542` created 2026-10-10 (49
  days open); `#645`, `#647` created 2026-10-24 (35 days); `#712` created
  2026-11-14 (14 days); `#811`–`#819` created 2026-11-28 (hours).
- Reading: the pipeline can produce a bump promptly, but **merge** latency is
  the perimeter, and it has no severity-based fast path. Nothing here says any
  of those open PRs is a security patch — that was not read — only that the path
  from "advisory published" to "merged" is currently measured in weeks for the
  non-critical set.
- Gap named: no severity path (a CVE-triggered bump does not skip the weekly
  schedule or the merge queue).

### Row 2 — third-party and SaaS paths

- GitHub Actions references in `.github/workflows/*.yml`: **227** `uses:`
  entries in total, of which **36** are pinned to a 40-hex commit SHA
  (`grep -rhoE "uses: [^ ]+@[0-9a-f]{40}" | wc -l` -> 36). The remaining 191 are
  tag- or branch-pinned (`v7` x68, `v6` x19, `1.99.0` x25, `v3` x14, `v2` x13,
  `v5` x8, `v0.87.3` x6, and others).
- Reading: a tag is a moving reference. The 191 tag-pinned actions are the
  supply-chain row the lesson describes (Anthropic entered sideways through a
  third-party SaaS), and the figure is the size of that surface today.
- Gap named: no SHA-pinning policy is enforced by the hygiene context. Changing
  191 references is a mechanical, reviewable sweep, and is not done here.

### Row 3 — token scope, and what can reach signing

- Every workflow checked declares top-level `permissions: contents: read`
  (`grep -h -A4 "^permissions:" .github/workflows/ci.yml` and `release.yml`
  both show `contents: read`).
- Signing secrets (`SCMESSENGER_KEYSTORE*` / `KEYSTORE_BASE64`) appear in
  exactly two workflows: `.github/workflows/release.yml` and
  `.github/workflows/mobile.yml` (`grep -rln "SCMESSENGER_KEYSTORE\|KEYSTORE_BASE64"`).
- `release.yml:131` fails closed when a version tag is built without the
  keystore secret.
- Reading, honestly: the scope rule the lesson states ("nothing broadly-scoped
  reaches signing") holds for permissions, but the **mobile** workflow can also
  consume the keystore secrets, so the signing identity is reachable from more
  than the release lane. That is a scoping observation from the read, not a
  finding of compromise.
- Gap named: narrow the keystore secrets to the release workflow, or document
  why the mobile lane needs them.

### Row 4 — developer supply chain and policy freshness

- `SECURITY.md` exists and states, in its own words, that it was restored from
  `b427f357` after being emptied in `55564b4b`, "with only header and
  terminology updates", and that "a full posture re-verification against the
  current tree is tracked as follow-up work" (`SECURITY.md:9-14`).
- Reading: the published policy predates the current tree. A vulnerability
  reporter reading it is reading a v0.3.5-era document.
- Gap named: the re-verification the file itself promises is outstanding; the
  tampered-download / take-home-test vector is a process control with no code
  artifact in this repository to read.

## M9 — relay and mesh blast radius

A statement of what the tree does today, per the three clauses, with the read
behind each. No code changes are proposed here.

### Clause 1 — rate-limit retries at source: the limiter exists and is not wired

`core/src/drift/rate_limit.rs` implements a per-peer sliding-window limiter
(`SyncRateLimiter`, token-bucket-style window with `max_per_window`), and
`core/src/drift/mod.rs:41` re-exports it. But
`git grep -rn "SyncRateLimiter" -- core/src` returns only the module and its
re-export — **no production caller**. The DoS guard is written, tested in its own
module, and never applied to an inbound sync request.

Reading: the FAA shape the lesson describes (one router at more than 1,000
attempts per 4-5 s) is a request-rate problem, and the mitigation for it is
present but inert. This is the one M9 row that is a code defect rather than a
statement, and it sits in the same unwired-sync-session area held by #806; wiring
it is that item's decision, not this document's.

### Clause 2 — segmentation, so one node's failure cannot cascade

Present today: a transport-layer relay health / circuit-breaker / fallback-relay
tracker on `IronCore` (`core/src/iron_core.rs:380`), an exponential-backoff
retry module with delivery triggers (`core/src/routing/smart_retry.rs`, 328
lines, 11 tests), backoff in the relay client and the store's outbox
(`core/src/relay/client.rs`, `core/src/store/outbox.rs`), and per-peer
connection caps tracked in #417/#418.

Reading: failures are contained per-peer and per-route by construction — there
is no shared queue that a single failing node can fill — and the circuit breaker
exists to stop a peer being retried after repeated failure. What is **not**
present is a cluster-level rule (for example a cap on total concurrent dial
attempts across peers); whether one is needed is an architecture question, and
no cascade incident has been read in this repository's history.

### Clause 3 — machine-readable change log and rollback

Present: deployments name an immutable image tag (`scripts/aws_deploy.sh`
deploys `IMAGE_TAG`, defaulting to `:latest`, and its own header says "never
deploy :latest when the intent is a pinned candidate"), and
`.github/workflows/docker-publish.yml` builds `latest` only from `main`.

Missing, by the same grep: `scripts/aws_deploy.sh` (98 lines) contains no
`rollback` path (`grep -ni rollback scripts/aws_deploy.sh` -> no match). Rolling
back today means running the script again with an older
`IMAGE_TAG=testbotz/scmessenger:sha-<short>`, which works only because the mount
`-v /opt/scm-relay-data:/data` keeps identity and ledger across redeploys
(`scripts/aws_deploy.sh:18-19`).

Reading: the change log exists (git tags plus image tags), and rollback is a
manual, correct-by-convention operation rather than a scripted one. The lesson's
"paper logs cost 45 minutes of source location" failure mode is partly addressed
by tag discipline and not by a rollback command.

### What M9 does not claim

- No request-rate measurement was taken; the limiter's invisibility is a grep
  result, not an incident.
- No cascade incident was read; clause 2 is an inventory, not a post-mortem.
- Wiring `SyncRateLimiter` into the inbound sync path, adding a cluster-level
  dial cap, and scripting a rollback are all code or deployment changes. They
  belong with the owners of #806 and the deploy path, and none is done here.

## What this document does not claim

- It is not a security review and it carries no adversarial review verdict.
- It does not adopt M5's toolchain, add dependencies, or change CI.
- Every figure is a read from this session; the two figures most likely to move
  (open dependabot ages, and the SHA-pin count) are timestamped to 2026-11-28.
- No runtime, incident, or advisory feed was read.
