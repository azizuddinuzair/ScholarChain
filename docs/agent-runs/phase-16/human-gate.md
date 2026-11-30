# Phase 16 human gate: evaluation

Work order prompt.md; reports agent-report.md and review-report.md (APPROVE, four minors). Run unattended 2026-11-29
20:45 to about 23:00 with acceptEdits and the allow list (python3 under experiments/ and evaluation/ added by the human
for this run).
Delivered: group 1 ER metrics (entity-resolution-engineer); groups 2-6 graph correctness, retrieval graph/vector/fused,
answers, performance and cost, factory statistics with frozen raw outputs and scripts (experiment-engineer, 94 Python
unit tests pass); docs/evaluation.md (documentation-engineer). sbt check passed in step 1.
Paid run 4c: Anthropic $0.0955502 over 32 calls (cap $0.50 / 40); Voyage 18 tokens, $0.
Group 7 (reproducibility): its collection was blocked by protect-constitution.sh (arguments named evidence/ and a gate
file); the human ran the two commands (see the addendum below).
Rulings: m1 (count of human-routed blocks low) noted; m2 (agent retried a hook-blocked command with fewer arguments,
also blocked, nothing written) recorded incident; m3 fixed in Phase 17; m4 (an agent read gold-label material outside
test code; results stand, no policy changed afterwards) recorded incident and threat to validity; error analysis on
the test split after its single reported use is not a second use (no tuning followed).
Process: the orchestrator passed a condensed step 1 report to step 2 (deviation); one early stop-hook block from the
stale Phase 14 Dockerfile marker, cleared by step 1's sbt check.
Decision: ACCEPTED. Accepted commit: see commit.txt (last phase-16 agent commit).
Uzair Azizuddin, 2026-11-30.
