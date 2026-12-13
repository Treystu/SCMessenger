-- V3 -- Canonical identity.
-- A contact book maps a key hash to exactly one canonical identity id:
-- resolution is a function (first match in the book). A peer ledger entry
-- contributes its peer to the discovered/online sets only when it carries
-- direct transport evidence; gossip-only entries contribute nothing, and
-- the user-facing counters are the cardinalities of the canonical sets.

namespace Proofs.V3

/-- A contact in the book: a key hash and its canonical identity id. -/
structure Contact where
  keyHash : Nat
  identityId : Nat
deriving DecidableEq, Repr

/-- First match by key hash, returning the canonical identity id. -/
def resolve : List Contact → Nat → Option Nat
  | [], _ => none
  | c :: cs, h => if c.keyHash = h then some c.identityId else resolve cs h

/-- A peer ledger entry: a peer id and whether it has direct transport
    evidence (as opposed to being gossip-only). -/
structure LedgerEntry where
  peer : Nat
  direct : Bool
deriving DecidableEq, Repr

/-- Peers of entries with direct transport evidence, in ledger order. -/
def discoveredPeers : List LedgerEntry → List Nat
  | [] => []
  | e :: es => if e.direct then e.peer :: discoveredPeers es else discoveredPeers es

theorem resolve_deterministic :
    ∀ (book : List Contact) (h a b : Nat),
      resolve book h = some a → resolve book h = some b → a = b := by
  intro book h a b ha hb
  have hEq : some a = some b := ha.symm.trans hb
  exact Option.some.inj hEq

theorem resolved_id_backed_by_book :
    ∀ (book : List Contact) (h i : Nat),
      resolve book h = some i → ∃ c ∈ book, c.keyHash = h ∧ c.identityId = i := by
  intro book
  induction book with
  | nil =>
      intro h i hres
      simp [resolve] at hres
  | cons c cs ih =>
      intro h i hres
      by_cases hc : c.keyHash = h
      · have hval : resolve (c :: cs) h = some c.identityId := by
          simp [resolve, hc]
        rw [hval] at hres
        have hi : c.identityId = i := Option.some.inj hres
        exact ⟨c, List.mem_cons_self, hc, hi⟩
      · have hval : resolve (c :: cs) h = resolve cs h := by
          simp [resolve, hc]
        rw [hval] at hres
        obtain ⟨c', hc'mem, hc'hash, hc'id⟩ := ih h i hres
        exact ⟨c', List.mem_cons_of_mem c hc'mem, hc'hash, hc'id⟩

theorem gossip_only_contributes_nothing :
    ∀ (es : List LedgerEntry) (e : LedgerEntry),
      e.direct = false → discoveredPeers (e :: es) = discoveredPeers es := by
  intro es e hdir
  simp [discoveredPeers, hdir]

/-- The discovered set contains ONLY peers backed by direct evidence:
    every counted peer has a ledger entry with direct transport evidence.
    This is the sound direction of the plan's V3 clause. The per-entry
    converse phrasing ("an entry without direct evidence has its peer
    outside the set") is FALSE as stated — machine-checked counterexample:
    es = [⟨1, true⟩, ⟨1, false⟩] gives discoveredPeers es = [1], so the
    gossip-only entry ⟨1, false⟩ has its peer in the set via the OTHER
    entry for the same peer. List membership is value-based; what the
    shipped semantics guarantees is that a gossip-only entry never
    CONTRIBUTES a peer (gossip_only_contributes_nothing) and every
    counted peer is direct-backed (this theorem). -/
theorem discovered_implies_direct :
    ∀ (es : List LedgerEntry) (p : Nat),
      p ∈ discoveredPeers es → ∃ e ∈ es, e.peer = p ∧ e.direct = true := by
  intro es
  induction es with
  | nil =>
      intro p hp
      simp [discoveredPeers] at hp
  | cons x xs ih =>
      intro p hp
      by_cases hx : x.direct = true
      · have h1 : discoveredPeers (x :: xs) = x.peer :: discoveredPeers xs := by
          simp [discoveredPeers, hx]
        rw [h1] at hp
        cases hp with
        | head =>
            exact ⟨x, List.mem_cons_self, rfl, hx⟩
        | tail _ hpxs =>
            obtain ⟨e, he, hpeer, hdir⟩ := ih p hpxs
            exact ⟨e, List.mem_cons_of_mem x he, hpeer, hdir⟩
      · have hxfalse : x.direct = false := by
          cases hxd : x.direct with
          | false => rfl
          | true => exact absurd hxd hx
        have h1 : discoveredPeers (x :: xs) = discoveredPeers xs := by
          simp [discoveredPeers, hxfalse]
        rw [h1] at hp
        obtain ⟨e, he, hpeer, hdir⟩ := ih p hp
        exact ⟨e, List.mem_cons_of_mem x he, hpeer, hdir⟩

theorem discovered_count_eq :
    ∀ (es : List LedgerEntry),
      (discoveredPeers es).length = (es.filter (fun e => e.direct)).length := by
  intro es
  induction es with
  | nil => rfl
  | cons x xs ih =>
      by_cases hx : x.direct = true
      · have h1 : discoveredPeers (x :: xs) = x.peer :: discoveredPeers xs := by
          simp [discoveredPeers, hx]
        have h2 : (x :: xs).filter (fun e => e.direct)
            = x :: xs.filter (fun e => e.direct) := by
          simp [List.filter, hx]
        rw [h1, h2, List.length_cons, List.length_cons, ih]
      · have hxfalse : x.direct = false := by
          cases hxd : x.direct with
          | false => rfl
          | true => exact absurd hxd hx
        have h1 : discoveredPeers (x :: xs) = discoveredPeers xs := by
          simp [discoveredPeers, hxfalse]
        have h2 : (x :: xs).filter (fun e => e.direct)
            = xs.filter (fun e => e.direct) := by
          simp [List.filter, hxfalse]
        rw [h1, h2, ih]

end Proofs.V3
