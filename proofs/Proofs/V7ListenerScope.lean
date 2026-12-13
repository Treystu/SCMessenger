-- V7 — Listener scope.
-- Canonical property: under the farm profile the swarm binds only
-- per-interface LAN/private and loopback addresses; a public (non-LAN)
-- interface address never appears in the listener set — the plan is built
-- by filtering candidate interface addresses to LAN scope.
-- Four-pass plan, Pass 4 (SCMessenger LAN-only build).
-- Note: `public` is a reserved token in Lean 4.36, so that constructor is
-- written with the escaped identifier «public» (the same identifier).

namespace Proofs.V7

/-- The scope of a network interface address. -/
inductive IfScope where
  | loopback
  | lanPrivate
  | «public»
deriving DecidableEq, Repr

/-- A candidate interface address: its scope, plus an id distinguishing
    addresses of the same scope. -/
structure IfAddr where
  scope : IfScope
  id : Nat
deriving DecidableEq, Repr

/-- The bind plan: the sublist of candidate addresses whose scope is not
    public (loopback and LAN/private addresses are kept, in order). -/
def bindPlan (ifs : List IfAddr) : List IfAddr :=
  ifs.filter (fun a => decide (a.scope ≠ IfScope.«public»))

theorem no_public_listener :
    ∀ (ifs : List IfAddr) (a : IfAddr), a ∈ bindPlan ifs → a.scope ≠ IfScope.«public» := by
  intro ifs a ha
  have h : a ∈ ifs ∧ decide (a.scope ≠ IfScope.«public») = true :=
    List.mem_filter.mp ha
  exact of_decide_eq_true h.2

theorem all_public_no_binds :
    ∀ (ifs : List IfAddr), (∀ a ∈ ifs, a.scope = IfScope.«public») → bindPlan ifs = [] := by
  intro ifs
  induction ifs with
  | nil =>
    intro _
    rfl
  | cons x xs ih =>
    intro hall
    have hx : x.scope = IfScope.«public» := hall x (by simp)
    have hxs : bindPlan xs = [] :=
      ih (fun a ha => hall a (List.mem_cons_of_mem x ha))
    have hstep : bindPlan (x :: xs) = bindPlan xs := by
      simp [bindPlan, hx]
    rw [hstep, hxs]

theorem lan_listeners_kept :
    ∀ (ifs : List IfAddr) (a : IfAddr), a ∈ ifs → a.scope = IfScope.lanPrivate →
      a ∈ bindPlan ifs := by
  intro ifs a ha hscope
  exact List.mem_filter.mpr ⟨ha, by rw [hscope]; rfl⟩

/-- Loopback twin of `lan_listeners_kept`: loopback addresses are kept too. -/
theorem loopback_listeners_kept :
    ∀ (ifs : List IfAddr) (a : IfAddr), a ∈ ifs → a.scope = IfScope.loopback →
      a ∈ bindPlan ifs := by
  intro ifs a ha hscope
  exact List.mem_filter.mpr ⟨ha, by rw [hscope]; rfl⟩

end Proofs.V7
