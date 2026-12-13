#!/bin/bash
# SCMessenger Pass 4 gate — the decider is this script, not a manual read.
# Adapted from the pilot Tier-1 lean_ci.sh precedent (venue-cure
# amendment, 2026-12-11). Run from proofs/ with the pinned toolchain
# (leanprover/lean4:v4.36.0 via elan).
#
# Stages, in order; any failure exits nonzero with the stage named:
#   1. Frozen statement hashes: sha256 of every Proofs/*.lean statement
#      file must match statement-hashes.txt (regenerate ONLY by
#      deliberately re-freezing: ./lean_ci.sh --refreeze, then review
#      the diff — a changed statement is a changed claim).
#   2. Token scan over comment-stripped sources: bans sorry, admit,
#      sorryAx, native_decide, and project `axiom` declarations.
#   3. lake build (exit 0 required).
#   4. Axiom audit: a generated audit file #print axioms for every
#      registered theorem in AxiomAudit.lean's list; the output may
#      name only the standard set (propext, Classical.choice,
#      Quot.sound) or "no axioms".
set -u
cd "$(dirname "$0")"

LEAN_BIN=${LEAN_BIN:-$HOME/.elan/bin/lean}
LAKE_BIN=${LAKE_BIN:-$HOME/.elan/bin/lake}

if [ "${1:-}" = "--refreeze" ]; then
  sha256sum Proofs/*.lean Proofs.lean > statement-hashes.txt
  echo "REFROZEN: statement-hashes.txt regenerated — review the diff before committing"
  exit 0
fi

fail() { echo "LEAN_CI_FAIL stage=$1 detail=$2"; exit 1; }

# Stage 1 — frozen statement hashes
if [ ! -f statement-hashes.txt ]; then
  fail hashes "statement-hashes.txt missing (run --refreeze once, deliberately)"
fi
if ! sha256sum -c statement-hashes.txt > /tmp/lean-ci-hashes.out 2>&1; then
  cat /tmp/lean-ci-hashes.out
  fail hashes "a statement file differs from the frozen hash set"
fi
echo "LEAN_CI stage=hashes OK"

# Stage 2 — token scan (comment-stripped: -- line comments and /- -/ blocks)
python3 - <<'PYEOF' || fail tokens "banned token found"
import re, sys, glob
banned = [r'\bsorry\b', r'\badmit\b', r'\bsorryAx\b', r'\bnative_decide\b', r'^\s*axiom\b']
bad = []
for path in glob.glob('Proofs/*.lean') + ['Proofs.lean']:
    src = open(path).read()
    src = re.sub(r'/-.*?-/', '', src, flags=re.S)      # block comments
    src = re.sub(r'--.*', '', src)                      # line comments
    for i, line in enumerate(src.splitlines(), 1):
        for pat in banned:
            if re.search(pat, line):
                bad.append(f"{path}:{i}: {pat} :: {line.strip()}")
if bad:
    print("\n".join(bad))
    sys.exit(1)
print("LEAN_CI stage=tokens OK")
PYEOF

# Stage 3 — build
if ! "$LAKE_BIN" build > /tmp/lean-ci-build.out 2>&1; then
  cat /tmp/lean-ci-build.out
  fail build "lake build nonzero (see output above)"
fi
echo "LEAN_CI stage=build OK"

# Stage 4 — axiom audit
if [ ! -f AxiomAudit.lean ]; then
  fail axioms "AxiomAudit.lean missing"
fi
if ! "$LAKE_BIN" env "$LEAN_BIN" -R . AxiomAudit.lean > /tmp/lean-ci-axioms.out 2>&1; then
  cat /tmp/lean-ci-axioms.out
  fail axioms "audit file failed to elaborate"
fi
python3 - <<'PYEOF' || fail axioms "non-standard axiom in audit output"
import re, sys
allowed = {'propext', 'Classical.choice', 'Quot.sound'}
out = open('/tmp/lean-ci-axioms.out').read()
bad = []
for m in re.finditer(r"'([^']+)'", out):
    name = m.group(1)
    # Theorem names appear in the audit lines too ("'Thm' depends on
    # axioms: ..."); only tokens after "depends on axioms" are axioms.
    pass
for line in out.splitlines():
    if 'depends on axioms' in line:
        tail = line.split('depends on axioms', 1)[1]
        for name in re.findall(r"'([^']+)'", tail):
            if name not in allowed:
                bad.append(f"{line.strip()} :: non-standard axiom {name}")
    elif 'does not depend on any axioms' in line:
        continue
if bad:
    print("\n".join(bad))
    sys.exit(1)
print("LEAN_CI stage=axioms OK")
PYEOF

echo "LEAN_CI_PASS"
