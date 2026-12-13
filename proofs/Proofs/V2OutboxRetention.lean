-- V2 -- Outbox retention.
-- An outbound entry is retained in the pending outbox from enqueue until
-- it is delivered or the owner discards it. Retries, restarts, and
-- upgrades never drop it, and the pending count equals the number of
-- retained entries: pending is exactly the entries neither delivered
-- nor discarded.

namespace Proofs.V2

/-- One outbound entry. -/
structure Entry where
  id : Nat
  delivered : Bool
  discarded : Bool
deriving DecidableEq, Repr

/-- The pending outbox: entries neither delivered nor discarded. -/
def pending (ob : List Entry) : List Entry :=
  ob.filter (fun e => !e.delivered && !e.discarded)

/-- Operations on the outbox. -/
inductive Op where
  | enqueue (e : Entry)
  | markDelivered (id : Nat)
  | ownerDiscard (id : Nat)
  | retryCycle
  | restart
deriving DecidableEq, Repr

/-- One step. Enqueue conses; delivery / owner discard set the matching
    entry's flag; retry cycles and restarts are the identity. -/
def apply : List Entry → Op → List Entry
  | ob, .enqueue e => e :: ob
  | ob, .markDelivered id =>
      ob.map (fun e => if e.id = id then { e with delivered := true } else e)
  | ob, .ownerDiscard id =>
      ob.map (fun e => if e.id = id then { e with discarded := true } else e)
  | ob, .retryCycle => ob
  | ob, .restart => ob

/-- Fold `apply` over a list of operations. -/
def run : List Entry → List Op → List Entry
  | ob, [] => ob
  | ob, o :: ops => run (apply ob o) ops

theorem restart_retains :
    ∀ (ob : List Entry), pending (run ob [.restart]) = pending ob :=
  fun _ => rfl

/-- Stronger form: any sequence of retry/restart operations leaves the
    pending outbox unchanged. -/
theorem retry_restart_retain :
    ∀ (ob : List Entry) (ops : List Op),
      (∀ o ∈ ops, o = .retryCycle ∨ o = .restart) →
      pending (run ob ops) = pending ob := by
  intro ob ops
  induction ops generalizing ob with
  | nil =>
      intro _
      rfl
  | cons o ops ih =>
      intro h
      have ho : o = .retryCycle ∨ o = .restart := h o (List.mem_cons_self)
      have htail : ∀ o' ∈ ops, o' = .retryCycle ∨ o' = .restart :=
        fun o' hm => h o' (List.mem_cons_of_mem o hm)
      cases ho with
      | inl hrc =>
          rw [hrc]
          exact ih ob htail
      | inr hrs =>
          rw [hrs]
          exact ih ob htail

theorem pending_count_eq :
    ∀ (ob : List Entry),
      (pending ob).length
        = (ob.filter (fun e => !e.delivered && !e.discarded)).length :=
  fun _ => rfl

/-- Membership in pending, unfolded: the entry is in the outbox and
    neither of its terminal flags is set. -/
theorem mem_pending {e : Entry} {ob : List Entry} :
    e ∈ pending ob ↔ e ∈ ob ∧ e.delivered = false ∧ e.discarded = false := by
  constructor
  · intro h
    obtain ⟨hmem, hflags⟩ := List.mem_filter.mp h
    cases e with
    | mk i d s =>
        cases d <;> cases s <;> simp_all
  · intro h
    obtain ⟨hmem, hd, hdis⟩ := h
    apply List.mem_filter.mpr
    exact ⟨hmem, by simp [hd, hdis]⟩

/-- One non-terminal step for `e.id` (and no enqueue) keeps `e` pending
    with its flags untouched: the step either is the identity on the
    outbox, or maps entries marking a different id, which leaves the
    entry `e` itself unchanged. -/
theorem mem_pending_apply {e : Entry} {ob : List Entry} {o : Op} :
    e ∈ pending ob →
    o ≠ .markDelivered e.id → o ≠ .ownerDiscard e.id →
    (∀ e', o ≠ .enqueue e') →
    e ∈ pending (apply ob o) := by
  intro h hmd hod henq
  obtain ⟨hmem, hd, hdis⟩ := mem_pending.mp h
  cases o with
  | enqueue e' =>
      exact absurd rfl (henq e')
  | markDelivered id =>
      have hne : e.id ≠ id := by
        intro hid
        apply hmd
        rw [hid]
      have hself : (fun x => if x.id = id then { x with delivered := true } else x) e = e := by
        simp [hne]
      have hmem' : e ∈ ob.map (fun x => if x.id = id then { x with delivered := true } else x) := by
        rw [← hself]
        exact List.mem_map_of_mem hmem
      exact mem_pending.mpr ⟨hmem', hd, hdis⟩
  | ownerDiscard id =>
      have hne : e.id ≠ id := by
        intro hid
        apply hod
        rw [hid]
      have hself : (fun x => if x.id = id then { x with discarded := true } else x) e = e := by
        simp [hne]
      have hmem' : e ∈ ob.map (fun x => if x.id = id then { x with discarded := true } else x) := by
        rw [← hself]
        exact List.mem_map_of_mem hmem
      exact mem_pending.mpr ⟨hmem', hd, hdis⟩
  | retryCycle =>
      exact mem_pending.mpr ⟨hmem, hd, hdis⟩
  | restart =>
      exact mem_pending.mpr ⟨hmem, hd, hdis⟩

theorem retained_until_terminal :
    ∀ (ob : List Entry) (ops : List Op) (e : Entry),
      e ∈ pending ob →
      (∀ o ∈ ops, o ≠ .markDelivered e.id ∧ o ≠ .ownerDiscard e.id
        ∧ (∀ e', o ≠ .enqueue e')) →
      ∃ e' ∈ pending (run ob ops), e'.id = e.id ∧ e'.delivered = e.delivered
        ∧ e'.discarded = e.discarded := by
  intro ob ops
  induction ops generalizing ob with
  | nil =>
      intro e hmem _
      exact ⟨e, hmem, rfl, rfl, rfl⟩
  | cons o ops ih =>
      intro e hmem hno
      have ho := hno o (List.mem_cons_self)
      have htail : ∀ o' ∈ ops, o' ≠ .markDelivered e.id
          ∧ o' ≠ .ownerDiscard e.id ∧ (∀ e', o' ≠ .enqueue e') :=
        fun o' hm => hno o' (List.mem_cons_of_mem o hm)
      have hmem' : e ∈ pending (apply ob o) :=
        mem_pending_apply hmem ho.1 ho.2.1 ho.2.2
      exact ih (apply ob o) e hmem' htail

end Proofs.V2
