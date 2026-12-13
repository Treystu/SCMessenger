import Lake
open Lake DSL

package «scmessenger-proofs» where
  -- SCMessenger canonical property proofs (four-pass plan, Pass 4).
  -- Core Lean only: no Mathlib, no external dependencies — the lake
  -- build stays hermetic. Toolchain pinned by lean-toolchain
  -- (leanprover/lean4:v4.36.0).

@[default_target]
lean_lib «Proofs» where
  srcDir := "."
