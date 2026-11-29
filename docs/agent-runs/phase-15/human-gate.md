# Phase 15 human gate: elasticity, failure recovery and performance

Work order: prompt-prep.md (offline preparation). Reports: agent-report.md, review-report.md (verdict as recorded
there). Run: unattended overnight 2026-11-23/24 (acceptEdits plus allow list); its review findings were repaired in
the Phase 14 pre-flight repair session (docs/agent-runs/phase-14/prompt-preflight-repairs.md; committed 498b629).

Delivered offline (experiment-engineer, fba99f8): bounded load generator that never calls the LLM, elasticity,
failure-recovery and performance manifests, metric collectors with clock-offset measurement.

Window results (AWS window 1, details in docs/agent-runs/phase-14/human-gate.md):
- Scale-out 1 -> 3 tasks and scale-in to 1 after 1,137 s; 4,386 requests, 0 errors, 3 x 429; p50 0.55 s rising to
  3.1 s at peak; throughput plateau about 5.4 rps; clock offset 320 ms +/- 143 ms.
- Failure recovery: task stopped 07:07:02Z, replacement running 07:08:09Z (+67 s).
- Evidence manifests written by scripts/archive-evidence.sh (deploy-engineer, 208c68e).

Gap: archive-evidence.sh failed at line 191 with metrics enabled, so it was rerun with --no-metrics; CloudWatch
metric exports (dashboard evidence) are missing from the archive. Script fix is in the retrieval repair (step 5);
window 2 reruns the archive with metrics if time allows. Known limitation otherwise.

Decision: ACCEPTED with the metric-export gap carried.
Accepted commit: 208c68e (last phase-15 agent commit).
Uzair Azizuddin, 2026-11-28.
