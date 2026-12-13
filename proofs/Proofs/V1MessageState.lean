-- V1 -- Message-state integrity.
-- The shipped MessageStateBook state machine: a verdict from the router
-- moves a record to transportAcked (acked) or failedRetained (not acked),
-- except that a delivered record never leaves delivered; a delivery
-- receipt settles a record to delivered from any state, unconditionally;
-- a reject moves a record to rejected unless it is already delivered.
-- Hence delivered is terminal, and delivered is reachable only via a
-- receipt: an ack is not delivery.

namespace Proofs.V1

/-- Message states of the shipped book. -/
inductive State where
  | queued
  | transportAcked
  | failedRetained
  | delivered
  | rejected
deriving DecidableEq, Repr

/-- One record in the book. -/
structure Rec where
  state : State
  receiptMatched : Bool
  routerAcked : Option Bool
  verdictCount : Nat
deriving Repr

/-- Operations applied to a record. -/
inductive Op where
  | verdict (acked : Bool)
  | receipt
  | reject
deriving DecidableEq, Repr

/-- One step of the shipped state machine. -/
def apply : Rec → Op → Rec
  | r, .verdict acked =>
      { r with
        verdictCount := r.verdictCount + 1
        routerAcked := some acked
        state := if r.state = .delivered then r.state
                 else if acked then .transportAcked else .failedRetained }
  | r, .receipt =>
      { r with receiptMatched := true, state := .delivered }
  | r, .reject =>
      if r.state = .delivered then r else { r with state := .rejected }

/-- Fold `apply` over a list of operations. -/
def run : Rec → List Op → Rec
  | r, [] => r
  | r, o :: ops => run (apply r o) ops

/-- A single step never moves a delivered record out of delivered. -/
theorem apply_delivered_state (r : Rec) (o : Op) :
    r.state = .delivered → (apply r o).state = .delivered := by
  intro hr
  cases o with
  | verdict acked =>
      simp [apply, hr]
  | receipt =>
      rfl
  | reject =>
      simp [apply, hr]

theorem delivered_terminal :
    ∀ (r : Rec) (ops : List Op),
      r.state = .delivered → (run r ops).state = .delivered := by
  intro r ops
  induction ops generalizing r with
  | nil =>
      intro hr
      exact hr
  | cons o ops ih =>
      intro hr
      exact ih (apply r o) (apply_delivered_state r o hr)

/-- A single non-receipt step never moves a non-delivered record
    into delivered. -/
theorem apply_not_delivered_state (r : Rec) (o : Op) :
    r.state ≠ .delivered → o ≠ .receipt →
    (apply r o).state ≠ .delivered := by
  intro hr ho
  cases o with
  | verdict acked =>
      simp only [apply]
      by_cases hd : r.state = .delivered
      · exact absurd hd hr
      · simp [hd]
        cases acked <;> simp
  | receipt =>
      exact absurd rfl ho
  | reject =>
      simp only [apply]
      by_cases hd : r.state = .delivered
      · exact absurd hd hr
      · simp [hd]

theorem delivered_requires_receipt :
    ∀ (r : Rec) (ops : List Op),
      r.state ≠ .delivered → (∀ o ∈ ops, o ≠ .receipt) →
      (run r ops).state ≠ .delivered := by
  intro r ops
  induction ops generalizing r with
  | nil =>
      intro hr _
      exact hr
  | cons o ops ih =>
      intro hr hno
      have ho : o ≠ .receipt := hno o (List.mem_cons_self)
      have htail : ∀ o' ∈ ops, o' ≠ .receipt :=
        fun o' hm => hno o' (List.mem_cons_of_mem o hm)
      exact ih (apply r o) (apply_not_delivered_state r o hr ho) htail

theorem verdict_then_receipt_delivers :
    (run ⟨.queued, false, none, 0⟩ [.verdict false, .receipt]).state = .delivered ∧
    (run ⟨.queued, false, none, 0⟩ [.verdict false, .receipt]).receiptMatched = true :=
  ⟨rfl, rfl⟩

theorem ack_is_not_delivery :
    (run ⟨.queued, false, none, 0⟩ [.verdict true]).state = .transportAcked :=
  rfl

end Proofs.V1
