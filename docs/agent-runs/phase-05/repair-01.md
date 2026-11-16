# Phase 5 repair 01 (amendment 6)

## Findings addressed and owner

Source: `review-report.md`, "Session A: code-reviewer final report" (REQUEST_CHANGES). Owner: factory-engineer.

- **M1:** "Every LLM network client in the repository lives here" forbids the runtime model clients required in `rag` and `storage` in Phases 8 and 9.
- **M2:** the gold-label ban covers only `gold-labels.csv`. Derived files (splits) are not covered, and no rule keeps the test half out of threshold tuning.
- **m1:** the loopback endpoint is described but not required.
- **m2:** the gold-label scope is worded differently across the three files.
- **m3:** "receives its contents" forbids pure metric functions in `src/main` that tests call with labels.
- **m4:** "any other identifier" rejects the cited input fields the spec requires.
- **m5:** "adapters" is unclear, and the cache store is not assigned to any project.
- **m6:** the role-file description omits the new test folder.

## Process note


Session A ran with the session's mode indicator showing auto mode. The human observed that Claude
Code still asked before each constitutional edit, so the ask rules for those edits took effect,
and the human approved each edit and later reviewed the full diff. The orchestrator's statement
that auto mode was "against the Phase 4 gate's advice" is recorded. The repair runs in default
mode in a fresh session, matching the Phase 4 operating rule, and this is recorded in
human-gate.md.

## Human rulings (2026-11-15)

1. **M1.** Scope the rule to entity-resolution adjudication: every LLM network client used for entity-resolution adjudication lives in `entityResolutionLlm`. LLM clients for runtime query answering (Phases 8 and 9) are governed by those phases and their owners.
2. **M2.** The gold-label rule covers gold-derived artifacts: any file whose content comes from `gold-labels.csv`, including dev and test splits, label-joined datasets, and per-example evaluation outputs. Only code under a `src/test` tree reads them.
   - The split into dev and test halves is by a stable hash of the candidate-pair ID.
   - Thresholds and any other tuned parameter are chosen using the dev split only. The test split is used once, for the reported metrics.
   - The tuning record names the split it used.
   - Gold-derived outputs live under `evaluation/entity-resolution/`. No `src/main` code, cache, prompt, or `src/main` resource reads or contains them.
3. **m1.** In Phase 5, the configured LLM endpoint host must be a loopback address (`127.0.0.1`, `::1`, or `localhost`). Configuration validation rejects any other host. Changing that needs a ratified amendment.
4. **m2.** The full gold-label rule appears once, in `CLAUDE.md`. `docs/agents.md` decision 23 and the role file refer to it instead of restating it.
5. **m3.** The gold-set evaluation harness, including the metric computation (precision, recall, F1, confusion matrix, threshold sensitivity), lives under `modules/entity-resolution-llm/src/test`. There is no exception for `src/main`.
6. **m4.** An adjudication response may cite field names from its input. Every identifier in a response must be one of the identifiers of the candidate pair it was given; any other identifier makes the response invalid.
7. **m5.** "Adapter" means the LLM network client plus the implementation of the adjudication port defined in `entityResolution`. The adjudication cache store, which reads and writes cached responses, lives in `entityResolutionLlm`. The cache key remains a pure function in `entityResolution`.
8. **m6.** Add `modules/entity-resolution-llm/src/test` to the role-file description.

## Work order (as pasted to the orchestrator)

You are the orchestrator for Phase 5, repair 01. Do not perform specialist work inline. Follow the orchestrator protocol in `docs/agents.md` section 1, and the guard and edit rules in `CLAUDE.md`. Paste each work order and the cited findings in full.

### STEP 1: FACTORY-ENGINEER

Use the factory-engineer agent to apply rulings 1 to 8 to the uncommitted amendment 6 working tree. Paste the code-reviewer's M1, M2, and m1 to m6 findings in full below.

The files you may change are `CLAUDE.md`, `docs/agents.md`, `.claude/agents/entity-resolution-engineer.md`, and `.claude/agents/build-engineer.md`. Change nothing else.

Run and quote:
- `bash .claude/hooks/test-hooks.sh` (expect 308 passed);
- `bash .claude/hooks/validate-agent-files.sh`;
- `git diff --quiet -- .claude/settings.json .claude/hooks/; echo $?` (expect 0).

Report with the section 10 contract, including the complete `git diff` of every changed file against the last commit, with no elided lines.

Append the report to `docs/agent-runs/phase-05/agent-report.md` under `Repair 01 step 1: factory-engineer final report, <date>`.

### STEP 2: CODE-REVIEWER

Use the code-reviewer agent to perform an adversarial read-only review of the repaired amendment 6. Paste the step 1 report and the original findings in full.

Verify every candidate finding against the actual files before reporting it. Check:
1. Each of rulings 1 to 8 is applied precisely.
2. Look for remaining loopholes. Examples:
   - a gold-derived file reachable from `src/main`;
   - tuning that uses the test split;
   - a non-loopback endpoint accepted;
   - an invented identifier slipping through the field-name allowance;
   - wording that still forbids the runtime LLM clients needed in Phases 8 and 9.
3. The gold-label rule's full text appears only once, in `CLAUDE.md`, and the other files refer to it.
4. Nothing else changed.

Return APPROVE or REQUEST_CHANGES. Do not edit any file.

Append the report to `docs/agent-runs/phase-05/review-report.md` under `Repair 01: code-reviewer final report, <date>`.

When step 2 finishes, present:
- both STATUS lines and the verdict;
- the complete `git diff` against the last commit, with no elided lines;
- the hook-test and validator results;
- MANUAL ACTION REQUIRED.

Then stop. You never commit, push, or touch `.claude/.last-test-run`.

## Rerun evidence

(Appended by the human after the repair run.)
## Human ruling during the run (2026-11-15)
- Step 1 returned BLOCKED-ON human, because `git diff --quiet -- .claude/settings.json
  .claude/hooks/` printed 1. The work-order check was wrong: Session A legitimately changed
  .claude/hooks/test-hooks.sh (four KNOWN-GAP tests). Repair 01 changed no hook file.
- Ruling: proceed to step 2. The corrected checks are that settings.json and guard-dangerous.sh
  are unchanged (exit 0), and that the test-hooks.sh diff is exactly the 5 Session A lines.
  code-reviewer confirms both.

## Rerun evidence (appended 2026-11-15)
Step 1 factory-engineer: BLOCKED-ON human (only because of the wrong .claude/hooks/ check; rulings
1-8 applied). Step 2 code-reviewer: REQUEST_CHANGES (F1 major: tuned parameters counted as
gold-derived; F2, F3 minor; questions Q1-Q3). Addressed in repair-02.md. The corrected checks
were run by the orchestrator: settings.json and guard-dangerous.sh unchanged; the test-hooks.sh
diff is exactly the 5 Session A lines.
