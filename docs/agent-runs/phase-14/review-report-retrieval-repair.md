# Phase 14 retrieval repair: review report (recorded verbatim by the human from the orchestrator's scratchpad)

I'm returning **REQUEST_CHANGES**. The code checks pass and I found no critical or code-level major defect. Two major gaps remain, and both need a human decision before window 2.

## The seven "Check first" items

1. **Cypher matches the neptune-load-v2 headers: pass.** I read the Researcher, ResearcherMetrics, Work, COAUTHORED_WITH, HAS_METRICS and AFFILIATED_WITH CSV headers. Every label, relationship type and property used in `GraphTemplates.scala:269-327` exists in them, including all nine `RankMetric` properties (`GraphModel.scala:127-136`). `nameKeys` is `:String`, and T2 matches it through the exact, prefix, suffix and infix parameters (`GraphTemplates.scala:72-83, 272-276`).
2. **No Cypher built from user strings: pass.** All openCypher texts are constants with `$param` placeholders. T7 adds only the property name from the enum. The T5 Gremlin text embeds only IDs that pass `isResearcherId` and the `GremlinSafe` check, window IDs matching `[a-z0-9][a-z0-9\-]*` (`StableIds.scala:97`), and bounded integers (`GraphTemplates.scala:139-158`).
3. **No stage failure is swallowed: pass.**
   - `RetrievalCoordinator.run` returns a typed `StageFailure` and keeps the stage latencies on failure (`RetrievalCoordinator.scala:85-118`).
   - `QueryWorkflow.stageFailure` logs the failure and records the typed reason and its note (`QueryWorkflow.scala:545-581`).
   - EMPTY_EVIDENCE is set only at `QueryWorkflow.scala:664`.
   - The services classify a workflow Left and log it as `workflow-failed` (`WorkflowEngine.scala:85-97`).
4. **Probe endpoint needs the token and leaks no store messages: pass.**
   - `Route.get` is authenticated by default, and `ServiceServer.scala:166-170` runs auth, then the rate limiter, before the handler.
   - Failures are reported by class only (`GraphQueryProbe.scala:114-115`), and the report carries no message text.
   - The probe has its own breaker (`ServiceRuntime.scala:396-402`).
5. **Verifier and evidence-ID rules unchanged: pass.** No verifier file is modified. `Answer.scala:390-405` only adds rules for the two new reasons.
6. **Tests would fail if the fix were reverted: pass.**
   - `AwsModeRetrievalSuite.scala:690-750` asserts no EMPTY_EVIDENCE, the typed reason, the stage name, the failed stage's latency and the log line. Line 594 checks that the unsupported claim is flagged.
   - Storage checks the schema and that T6/T7 limit before they expand.
   - Services has `RetrievalRepairSuite`, and infra-engineer showed that the script tests fail when the NoSuchBucket fix is reverted.
7. **Cleanup cannot delete outside the project: pass.**
   - Buckets come only from the Terraform outputs (`cleanup.sh:177-183`).
   - Task-definition families and ECR names come from the state, and the run refuses if any lacks `${PREFIX}-` or `${PREFIX}/` (`cleanup.sh:393-417`).
   - Revisions are selected by exact family name (`cleanup-lib.sh:118-131`).
   - The prefix fallback is used only when the state names no family.
   - ECR handling only reads (describe).

**Law 6 (executable test code): no finding.** `scripts/tests/test-scripts.sh` stubs `aws`, `terraform`, `curl`, `aws_q` and `cl_tf`, writes only inside one `mktemp -d` folder, and runs the real scripts only with `--dry-run`. Those dry runs return before any Terraform or AWS call (`common.sh:208-214, 265-272`). The new Scala tests use no environment, no process calls and no network except existing loopback HTTP (`ServiceFixtures.scala:405`).

## Findings by owner

**human (decisions), then infra-engineer or service-engineer**
- **M1 (major): the probe cannot be reached through the ALB.**
  - Where: `infra/terraform/modules/ingress/main.tf:7-13` routes only `/v1/query*`, `/v1/jobs*`, `/v1/explain*`, `/v1/queries*`, `/v1/evidence*` and `/v1/graph*`.
  - Failing input: in window 2, `GET https://<alb>/v1/admin/graph-probe?researcherId=orcid%3A0000-0002-6900-0557&windowId=all-years` gets the ALB's fixed 404, so `smoke-test.sh` fails every time.
  - Impact: acceptance criterion 3 holds only offline.
  - Fix needs a human ruling: either a listener rule (Terraform, out of scope here), or service-engineer moves the route under a routed prefix.

**infra-engineer**
- **M2 (major): shellcheck was not run.** Step 5's "done when" requires "shellcheck clean" for `scripts/cleanup.sh`, `scripts/smoke-test.sh`, `scripts/archive-evidence.sh`, `scripts/check.sh`, `scripts/lib/*.sh` and `scripts/tests/test-scripts.sh`. The report says it was skipped ("command not found"), so that check has no evidence. A human installs shellcheck, then infra-engineer runs it and reports the output.
- **m1 (minor):** `scripts/check.sh` was changed (new step 04s), but only `bash -n` was run on it; check.sh itself was never run end to end.
- **m2 (minor):** `cl_remaining_guidance` takes the prefix for its printed manual commands from the `Project`/`Environment` tags (`cleanup-lib.sh:209, 269`). If that differs from `name_prefix`, the printed commands name wrong families. It only prints, so nothing is deleted.

**storage-engineer**
- **m3 (minor): T5 is still Gremlin, not openCypher** (`GraphTemplates.scala:154-156`), which departs from step 2 item 1. It is safe as written because the embedded values are validated. The human should accept it or route it.
- **m4 (minor): validation errors carry user input.** An `INVALID_REQUEST` detail can hold the raw value (`GraphTemplates.scala:248, 258` through `GraphError.invalid`), which contradicts the "never a row value" comment in `GraphError.scala:64-66`. No caller I checked outputs the detail: StageFailure keeps the template only, the probe keeps the class only, and services use generic problems. So it is a documentation risk, not a leak.

**rag-engineer**
- **m5 (minor): later analysis reads still run after one fails.** `team`, `comms` and `pathOut` are plain vals evaluated before the for-comprehension (`RetrievalCoordinator.scala:253-330`). After a timeout in `team`, the community and path reads still go to Neptune. Failure attribution stays correct, but the run adds extra load and latency.
- **m6 (minor): embedding failures are always non-retryable.** `classifySemantic` (`StageFailure.scala:82-88`) gives STORE_FAILURE to a transient embedding failure ("query embedding failed: ...", `SemanticContextAgent.scala:189`) unless the text contains "failed after retries" or "timed out". The answer then says RETRIEVAL_STAGE_FAILED (not retryable) when it should be retryable.

**test-engineer**
- **m7 (minor):** the graph-timeout test (`FailureHandlingSuite.scala:124`) still accepts either stage reason. After step 4 it should be tightened to `RETRIEVAL_STAGE_UNAVAILABLE`. Services' `RetrievalRepairSuite` covers this in the meantime.

**domain-engineer**
- **Question q1:** `modules/core/src/test/resources/golden/ids.py` was edited but never run, and the two new fixtures were written by hand. I cannot confirm that generator and fixtures agree.
- **Gate item:** keeping `answer-response-v2` after adding two enum cases needs human ratification. No other schema or OpenAPI file lists the reasons.

**Process (orchestrator and human gate):** several steps used commands outside the work order's list: `sed -n`, `awk`, `pgrep`, `&` with `echo $!`, and in step 4 `$(pgrep ...)`, which the work order explicitly forbids. All were read-only, but they are recorded deviations.

**Ownership:** no violations. Every changed file belongs to the agent that changed it.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-14/prompt-retrieval-repair.md, Step 6 (one review round of Steps 1-5, including the routed domain-engineer and test-engineer changes)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only; inside infra/ one named .tf file was read; inside target/ only named load-v2 CSV headers were read)
TEST RESULTS: Evidence given: the step 4 full sbt check PASSED ("[success] Total time: 1129 s", completed Nov 28, 2026, 11:37:25 PM; all projects Failed 0; markTestRun updated). That is after the last Scala, sbt or test edit, and step 5 changed only scripts/** (no sbt-covered source). The final step 3 rerun, domain-engineer and test-engineer each report a passing sbt check. scripts/tests/test-scripts.sh: 22/22 PASS, plus a mutation run (20/22 when the NoSuchBucket fix is reverted). shellcheck: NOT RUN (not installed), so the step 5 "shellcheck clean" check has no evidence. scripts/check.sh not run end to end.
VALIDATION RESULTS: REQUEST_CHANGES. Check-first items 1-7 all pass; no critical findings; Law 6 review of test-scripts.sh and the new Scala tests found nothing. Major: M1 /v1/admin/graph-probe is not routed by the ALB (infra/terraform/modules/ingress/main.tf:7-13), so the window-2 smoke probe always fails (human decision, then infra-engineer or service-engineer); M2 shellcheck not run on the changed scripts (infra-engineer, after a human installs shellcheck). Minor: m1 check.sh not run end to end (infra-engineer); m2 manual-command prefix from tags (scripts/lib/cleanup-lib.sh:209,269; infra-engineer); m3 T5 still Gremlin (GraphTemplates.scala:154-156; storage-engineer, human acceptance); m4 INVALID_REQUEST detail can hold user input, contradicting GraphError.scala:64-66 (storage-engineer); m5 analysis reads run after a failure (RetrievalCoordinator.scala:253-330; rag-engineer); m6 embedding failures classified non-retryable (StageFailure.scala:82-88; rag-engineer); m7 FailureHandlingSuite.scala:124 not tightened (test-engineer). Question q1: ids.py vs the hand-written fixtures (domain-engineer). Process: command-list deviations, including $(pgrep) in step 4.
ASSUMPTIONS: The working tree matches the reports (no edit after step 4's sbt check other than step 5's scripts). The T6/T7 ordering by m.researcherId depends on researcherId equalling the HAS_METRICS start ID for every row; I confirmed it only on the sample rows and the storage parity suite, not over the full 352,293 rows.
RISKS: Live latency of T7, T6, T2 (CONTAINS) and multi-level T5 on Neptune is unmeasured and may still exceed 5 s. The live cause of the window-1 502s and of the d01/p01 FAILED jobs is unproven; services now log a category. WorkflowFailure.categoryOf depends on rag's message prefixes and silently falls to WORKFLOW_INTERNAL if they change. The probe shares graphPool with user queries (up to ~10 sequential reads of about 5 s each). Keeping answer-response-v2 is pending ratification.
MANUAL ACTION REQUIRED: (1) Human ruling on how the probe is reached: an ALB listener rule for /v1/admin* (Terraform change) or moving the route under a routed prefix (service-engineer). (2) Install shellcheck; infra-engineer runs `shellcheck -x` on the changed scripts and reports the output. (3) Human gate: ratify keeping answer-response-v2.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator writes the review report and stops. The human writes a repair record covering M1 and M2 (and any minors to fix), then re-review.
```

---
# Repair record 01: re-review (recorded verbatim by the human)

**Verdict: APPROVE.** R1 to R4 each meet the re-review criteria in the repair record, as amended by the human ruling for R3. I found no critical or major issues; two new minors are listed below as known limitations.

**R1: probe path (owner: service-engineer). Met.**
- **Path:** the probe is now at `/v1/query/graph-probe` (`GraphProbeService.scala:101`, registered at `Routes.scala:45` and mounted on query-api at `QueryApiMain.scala:90`). The old `/v1/admin` path is no longer registered anywhere in the services source, so there is no alias.
- **ALB routing:** `infra/terraform/modules/ingress/main.tf:162-166` sends `/v1/query*` to query-api, the service that hosts the probe. `main.tf:168-173` sends `/v1/graph*` to evidence-graph-api, so the service engineer was right not to use `/v1/graph/probe`.
- **Token:** `RetrievalRepairSuite.scala:424-439` checks for a 401 and `WWW-Authenticate: Bearer` with no token and with a wrong token, and that no graph call is made.
- **Revert detection:**
  - The tests use the literal path, not the constant (`:353`), and `:388` checks that the constant equals it.
  - `:389-390` checks that the path matches the query-api ALB patterns and not the evidence-graph ones.
  - `:400-406` checks that the old path returns 404.
  - `:408-422` checks there is no clash with `POST /v1/query`.
  - If the route moved back, these tests would fail.

**R2: smoke test and shellcheck (owner: infra-engineer). Met.**
- `scripts/smoke-test.sh:259` uses `/v1/query/graph-probe`, the same path as R1.
- `scripts/tests/test-scripts.sh:435-436` checks the new path and fails if `/v1/admin` appears.
- The inline disables I looked at give their reasons (for example `check.sh:119,132,232`).
- The clean shellcheck output (exit 0, no output) and the 22/22 script-test result come from the R2 report. I can't rerun them.

**R3: check.sh run (owner: infra-engineer). Met, under the ruling.**
- **Step 09 matches the ruling:**
  - `scripts/check.sh:255` keeps shellcheck on `scripts/**` blocking.
  - `:256` and `:146-168` run shellcheck on the hooks as advisory: every finding is printed (`:159`), the count is printed (`:160`), the ADVISORY line is printed (`:165`), and the run is never marked failed.
  - There are no changes under `.claude/hooks`.
- **The final log supports the claim:**
  - `target/r3/check-sh-2.log:57-60` shows `PASS: sbt check`, `markTestRun` and `[success] ... 1:52:40 AM`.
  - `:117-119` shows `shellcheck scripts PASS`, the hooks ADVISORY (27 findings) and `RESULT: PASS`.
  - `target/r3/check2/06-sbt-check.log:397-934` shows every test block with `Failed 0, Errors 0`.
- **Timing:** R4 made no edits, so this run is the last test evidence after the last code edit. I can't check file timestamps myself; the order comes from the reports.

**R4: tunable values (owner: rag-engineer). Met.**
- **Config values:** all match `config/scholarchain.conf`:
  - `:84-85` neptune `queryTimeoutMs` 5000
  - `:522-523` `graphTimeoutMs` 5000
  - `:745-746` `synchronousDeadlineMs` 15000
  - `:807-811` thread pool 16 and queue 64
  - `:840-841` `workerConcurrency` 2
- **Code references:** `QueryService.scala:207` and the startup checks at `ConfigLoader.scala:1827,1845` match.
- **ALB idle timeout:** `variables.tf:832-841` (default 60, range 20..300) and `main.tf:105` match.
- **Task environment:** I confirmed none of the five env vars is in the task environment in `infra/terraform/environments/course/*.tf`. The report is right that window-2 tuning needs a Terraform edit and an approved apply, but no image rebuild.

**New minors (known limitations, no change needed)**
- **mR1 (minor), service-engineer, `RetrievalRepairSuite.scala:374-376`:** the test keeps its own copy of the ALB path patterns. If someone changed `ingress/main.tf:165` to drop `/v1/query*`, every services test would still pass and the probe would 404 behind the ALB again. The service engineer already flagged this.
- **mR3 (minor), infra-engineer, `scripts/check.sh:157-166`:** any non-zero shellcheck exit on the hooks counts as ADVISORY. If shellcheck itself crashed on the hooks (exit 2 or 3), the run would still pass with 0 findings.

**Process deviations (recorded, not findings)**
- R1 ran `timeout 590 sbt ... > log` and `cd ... &&` instead of the allowed command forms.
- R3 waited with `timeout 160 tail -n 0 -f` instead of `tail --pid`, because the harness moved its run to the background and it had no PID.
- Neither one wrote outside `target/`.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-14/repair-retrieval-01.md, Re-review section (R1-R4 only), as amended by the human ruling of 2026-11-29 for R3; applies to docs/agent-runs/phase-14/prompt-retrieval-repair.md
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read and Grep only)
TEST RESULTS: Evidence given and checked against the logs. target/r3/check-sh-2.log ends in RESULT: PASS: sbt check PASS ([success] 993 s, 1:52:40 AM, markTestRun updated), shellcheck scripts PASS, hooks shellcheck ADVISORY with 27 findings, as the ruling allows. target/r3/check2/06-sbt-check.log: every Passed: Total block has Failed 0 and Errors 0. R1 testOnly 20/20 and services 82/82, and R2 test-scripts 22/22, are from the reports. The evidence supports the change.
VALIDATION RESULTS: APPROVE. No critical or major findings.
- R1 (service-engineer), met. /v1/query/graph-probe is routed by ingress/main.tf:162-166 to query-api, which hosts it (Routes.scala:45, QueryApiMain.scala:90). Token required (RetrievalRepairSuite.scala:424-439). Literal-path and old-path-404 tests (:353, :387-422) would fail if the route reverted.
- R2 (infra-engineer), met. smoke-test.sh:259 uses the same path; test-scripts.sh:435-436 checks it. Disables I sampled give their reasons.
- R3 (infra-engineer), met under the ruling. check.sh:255 blocking on scripts; check.sh:146-168 and :256 advisory on hooks (prints findings, count and ADVISORY line, never fails the run). Final log shows success after the last code edit.
- R4 (rag-engineer), met. Values and file:line quotes confirmed in config/scholarchain.conf, QueryService.scala:207, ConfigLoader.scala:1827,1845, environments/course/variables.tf:832-841 and main.tf:105. No timeout or pool env var in the task environment confirmed.
- New minors (known limitations): mR1 (service-engineer) RetrievalRepairSuite.scala:374-376 keeps a copy of the ALB patterns, so a change to ingress/main.tf:165 would not fail any test. mR3 (infra-engineer) check.sh:157-166 treats a shellcheck crash on the hooks as ADVISORY.
ASSUMPTIONS: The shellcheck output and the order of edits and runs are as the R2 and R3 reports state; I cannot run commands or read file timestamps. The 27 hook findings are a known limitation under the human ruling.
RISKS: The 27 hook shellcheck findings no longer block, and new hook findings won't block either until a ratified amendment. ALB pattern drift (mR1). R4 window-2 tuning needs an infra-engineer Terraform edit and a human-approved apply. The alb_idle_timeout_seconds value in course.tfvars has not been checked.
MANUAL ACTION REQUIRED: Human records mR1, mR3, the 27 hook findings and the command-form deviations (R1: timeout 590 sbt and cd &&; R3: tail -f instead of tail --pid) as known limitations in the gate. Human checks alb_idle_timeout_seconds in course.tfvars.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for the Phase 14 retrieval repair (record the reports, ratify, commit), then window 2.
```
