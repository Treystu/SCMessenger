-- V5 — Encryption usage.
-- Canonical property: an outbound message is encrypted to the recipient's
-- CANONICAL identity key — obtained by resolving the recipient through the
-- identity book — before any transport sees it. A raw key hash is never an
-- encryption target: when a recipient cannot be resolved to a canonical key,
-- the send does not produce a transportable envelope (the message queues
-- instead). Transports accept only sealed envelopes.
-- Four-pass plan, Pass 4 (SCMessenger LAN-only build).

namespace Proofs.V5

/-- A sealed transport envelope: the key it was encrypted to, whether it is
    sealed, and its payload. -/
structure Envelope where
  recipientKey : Nat
  sealed : Bool
  payload : Nat
deriving DecidableEq, Repr

/-- Prepare an outbound envelope. The resolver (identity book lookup) is a
    parameter: `resolve destHash = some (identityId, key)` means the raw
    destination hash resolved to a canonical identity and its key.
    An envelope is produced only on successful resolution, addressed to the
    resolved key and sealed; on failure there is no envelope at all. -/
def prepare (resolve : Nat → Option (Nat × Nat)) (destHash payload : Nat) :
    Option Envelope :=
  (resolve destHash).map fun ik =>
    { recipientKey := ik.2, sealed := true, payload := payload }

/-- A recipient as addressed by a sender: either a canonical identity
    (identity id plus its canonical key) or a bare raw key hash. -/
inductive Recipient where
  | canonical (identityId key : Nat)
  | rawHash (h : Nat)
deriving DecidableEq, Repr

/-- The envelope for a directly addressed recipient. Only a canonical
    recipient yields an envelope (sealed, to its canonical key); a raw hash
    never does. -/
def addressFor : Recipient → Option Envelope
  | .canonical _ key => some { recipientKey := key, sealed := true, payload := 0 }
  | .rawHash _ => none

theorem prepare_uses_resolved_key :
    ∀ (resolve : Nat → Option (Nat × Nat)) (h p : Nat) (e : Envelope),
      prepare resolve h p = some e → ∃ i k, resolve h = some (i, k) ∧ e.recipientKey = k := by
  intro resolve h p e he
  cases hr : resolve h with
  | none =>
    simp [prepare, hr] at he
  | some ik =>
    obtain ⟨i, k⟩ := ik
    refine ⟨i, k, rfl, ?_⟩
    simp [prepare, hr] at he
    rw [← he]

theorem prepare_sealed :
    ∀ (resolve : Nat → Option (Nat × Nat)) (h p : Nat) (e : Envelope),
      prepare resolve h p = some e → e.sealed = true := by
  intro resolve h p e he
  cases hr : resolve h with
  | none =>
    simp [prepare, hr] at he
  | some ik =>
    simp [prepare, hr] at he
    rw [← he]

theorem prepare_unresolved_none :
    ∀ (resolve : Nat → Option (Nat × Nat)) (h p : Nat),
      resolve h = none → prepare resolve h p = none := by
  intro resolve h p hr
  simp [prepare, hr]

theorem raw_hash_never_addressed :
    ∀ (h : Nat), addressFor (Recipient.rawHash h) = none := by
  intro h
  rfl

end Proofs.V5
