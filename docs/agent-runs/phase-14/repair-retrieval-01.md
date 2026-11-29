# Phase 14 retrieval repair: repair record 01 (human-written, 2026-11-29 00:40 CST)

Applies to: docs/agent-runs/phase-14/prompt-retrieval-repair.md (all its rules, inputs and safety rules carry over).
Review: docs/agent-runs/phase-14/review-report-retrieval-repair.md (REQUEST_CHANGES, no critical findings).
Mode: unattended, checkpoints waived. Cost $0, offline, fakes only.

## Report handling (corrects the work order)
Do NOT write anything under docs/agent-runs/. Save each step report and the review verbatim in your scratchpad and,
at the end, print their full paths in order. The human records them. (protect-constitution.sh correctly allows
agent writes only to phase-NN/{agent,review,test}-report.md, which already hold Phase 14 content.)

## Human rulings
- M1: move the probe; no Terraform change. Ruling below (R1).
- M2: shellcheck is now installed (R2).
- answer-response-v2 is RATIFIED unchanged: RETRIEVAL_STAGE_FAILED and RETRIEVAL_STAGE_UNAVAILABLE are additive
  abstention reasons; no field changes. Recorded in the gate.
- m3 ACCEPTED: T5 shortest path stays on Gremlin (Neptune serves Gremlin and openCypher over the same loaded data);
  the window-2 probe tests T5 first.
- Carried as known limitations (no change now): m2, m4, m5, m6, m7, q1.

## Repairs (in order)
R1 service-engineer: move GET /v1/admin/graph-probe to a path under a prefix the ALB already routes
   (infra/terraform/modules/ingress/main.tf:7-13: /v1/query*, /v1/jobs*, /v1/explain*, /v1/queries*,
   /v1/evidence*, /v1/graph*) and that the ALB sends to the service that hosts the probe. Prefer
   /v1/graph/probe if /v1/graph* routes to that service; otherwise pick the hosting service's routed prefix and say
   why. It must not collide with an existing route. Token still required (401 without), rate-limited, class-only
   errors. Update its tests; testOnly while working. Remove the old path (no alias).
R2 infra-engineer: update scripts/smoke-test.sh to the new probe path. Run `shellcheck -x` on scripts/cleanup.sh,
   scripts/smoke-test.sh, scripts/archive-evidence.sh, scripts/check.sh, scripts/lib/*.sh and
   scripts/tests/test-scripts.sh; fix every finding or justify each disable inline; paste the clean output. Rerun
   scripts/tests/test-scripts.sh (must stay 22/22 or more).
R3 infra-engineer (m1): run `bash scripts/check.sh` once end to end, AFTER R1 and R2, with nohup and a log under
   target/ and bounded waits. It includes the full sbt check, so it is the final test evidence after the last code
   edit. Paste its tail.
R4 rag-engineer, REPORT ONLY (no edits): state the current configured values and their config keys for: the per-read
   graph query timeout, the sync query total deadline, the async threshold (when a query goes 202), the graph pool
   size, and the ALB idle timeout (infra-engineer may quote it from infra/terraform with grep --include='*.tf').
   Say which of these can be changed at deploy time without rebuilding the image (environment or tfvars) and which
   need a rebuild. This decides what the human can tune in window 2 if the probe shows slow reads.

## Re-review (code-reviewer, one round, limited scope)
Check R1-R4 only: the probe path is routed by the ALB to the hosting service, requires the token, and its tests
would fail if the route reverted; smoke-test.sh uses the same path; shellcheck output is clean or each disable is
justified; check.sh tail shows success after the last code edit; R4 values are quoted with file:line.
APPROVE or REQUEST_CHANGES (majors only; new minors are recorded as known limitations).

## Process note
Previous run deviations recorded: off-list sed -n, awk, pgrep, `&` with `echo $!`, and the forbidden `$(pgrep ...)`
in step 4; terraform fmt/validate in step 5 (neither reads state). Use only the allow-listed forms in this run.
