-- V6 — Export completeness.
-- Canonical property: the diagnostics bundle's log section is the COMPLETE
-- store log (the whole list, not a truncation); the header's entry count
-- equals the section's length equals the store count; the bundle header
-- carries the build stamp (version, git hash, build time) as header fields;
-- the share action carries exactly one artifact (the bundle).
-- Four-pass plan, Pass 4 (SCMessenger LAN-only build).
-- Note: `section` is a reserved token in Lean 4.36, so that field is
-- written with the escaped identifier «section» (the same identifier).

namespace Proofs.V6

/-- The build stamp carried in the bundle header. -/
structure BuildStamp where
  version : String
  gitHash : String
  buildTime : String
deriving DecidableEq, Repr

/-- A diagnostics bundle: its build stamp, the header entry count, and the
    log section. -/
structure Bundle where
  stamp : BuildStamp
  headerCount : Nat
  «section» : List String
deriving Repr

/-- Build a bundle from a stamp and the store log: the section is the whole
    log and the header count is its length. -/
def makeBundle (s : BuildStamp) (log : List String) : Bundle :=
  { stamp := s, headerCount := log.length, «section» := log }

/-- The share action's targets: exactly the one bundle artifact. -/
def shareTargets : Bundle → List String :=
  fun _ => ["mesh_diagnostics_bundle.zip"]

theorem section_is_whole_store :
    ∀ (s : BuildStamp) (log : List String), (makeBundle s log).«section» = log := by
  intro s log
  rfl

theorem header_count_agrees :
    ∀ (s : BuildStamp) (log : List String),
      (makeBundle s log).headerCount = (makeBundle s log).«section».length ∧
      (makeBundle s log).headerCount = log.length := by
  intro s log
  exact ⟨rfl, rfl⟩

theorem stamp_carried :
    ∀ (s : BuildStamp) (log : List String), (makeBundle s log).stamp = s := by
  intro s log
  rfl

theorem stamp_fields_carried :
    ∀ (s : BuildStamp) (log : List String),
      (makeBundle s log).stamp.version = s.version ∧
      (makeBundle s log).stamp.gitHash = s.gitHash ∧
      (makeBundle s log).stamp.buildTime = s.buildTime := by
  intro s log
  exact ⟨rfl, rfl, rfl⟩

theorem share_exactly_one :
    ∀ (b : Bundle), (shareTargets b).length = 1 := by
  intro b
  rfl

end Proofs.V6
