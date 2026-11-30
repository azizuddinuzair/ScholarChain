# Response to the course autograder self-checks

Owner: `documentation-engineer`. Date: 2026-11-29. The self-checks are advisory and are not the grade. The raw logs live in the human's home
directory, outside the repository, so this file quotes them and does not link to them: V1 `~/selfcheck-v1-1128-1942.log` (grader version 1.0.8, run 2026-11-28 19:42,
current phase counted as 15), V2 `~/v2-1129-1605.log` (run 2026-11-29 16:05), V3 `~/v3-1129-1625.log` (run 2026-11-29 16:25). V1 was run before Phase 16
and 17 existed, so its findings describe the repository on 2026-11-28. V1 result line: `36 pass, 4 fail, 9 warn, 9 info`.

## V1 (grader 1.0.8): one line per finding

| ID | V1 status | Response |
|---|---|---|
| P01 | FAIL | Phase folders 11, 14 and 15 lacked a human-gate or `commit.txt` when the check ran. Fixed by the later human gates: `docs/agent-runs/phase-11/human-gate.md` and `commit.txt`, `docs/agent-runs/phase-14/commit.txt`, `docs/agent-runs/phase-15/human-gate.md` and `commit.txt` now exist. Phases 16 and 17 have no gate or commit yet; they are human actions after this documentation step. |
| E02 | FAIL | False positive. The OWNER of the phase-0 report is the plain orchestrator session, which created the first agent (`.claude/agents/factory-engineer.md`) because no agent existed yet (`docs/agent-runs/phase-00/`). No agent file can exist for it. |
| E03 | FAIL | Historical format. Reports up to Phase 8 list some paths relative to a module, or name directories, and some repairs were committed with later phases. The reading rule is `docs/agent-runs/report-conventions.md`; from Phase 9 on reports use full repository-relative paths. Phase records are not rewritten. |
| K01 | warn | Synthetic fixtures. The six strings flagged are in test files (`ApiContractsSuite`, `ServiceConfigSuite`, `ProviderFailureSuite`, `JobQueueSuite`) that exercise secret redaction; the check itself asks to confirm they are not real keys. The Phase 16 secret scan of the evaluation outputs found 0 key patterns (`docs/agent-runs/phase-16/agent-report.md`). |
| K02 | warn | One history hit, commit `9cc515f`, `ApiContractsSuite.scala`: the same synthetic fixture. No real key is known to be in the history; this was not independently audited beyond the check. |
| E04 | warn | Files changed by a phase and not listed in its report. Explained cases: `docs/course-spec.md` in phase 0 (human-owned, placed by the human) and the phase-15 evidence manifests (written by `scripts/archive-evidence.sh`, `docs/agent-runs/phase-15/human-gate.md`). Not re-investigated in Phase 17: the phase-01 role files, the phase-05 `AdjudicationPrompt.scala` entries and the phase-14 `GraphAndVectorFakesSuite.scala` entry (the phase gates are the record). |
| E05 | warn | Reported ownership overlaps (`factory-engineer` touching `README.md` in phase 1 and `.gitignore` in phase 3). Not re-investigated in Phase 17; the phase gates are the record. |
| E06 | warn | The phase-0 gate does not repeat the accepted hash that `commit.txt` holds (`f6d5317dc3...`). Historical record; not rewritten. |
| E07, X01-X07, O04 | info | Observations only. |
| C03 | warn | TaskForge appears only in `docs/course-spec.md` (2 mentions, the human-owned requirements text). No TaskForge leftover in the control plane or code. |
| O02 | warn | Nested ownership paths. Resolved by amendment 7: `docs/agents.md` section 3 states that the more specific row wins (`project/Versions.scala`, `docs/agents.md`, `docs/incidents/**`, `evaluation/entity-resolution/**`). The two batch-edge entries (`hadoop`, `entityResolution`) are the ratified edges in `CLAUDE.md`. |
| V01 | warn | The flagged strings are in `experiments/tools/collect.py` lines 76 and 85 (reported as 77 and 85): the docstrings of `lb_suffix_from_arn` and `tg_suffix_from_arn`, which show the ARN format with placeholders (`<region>`, `<acct>`, `<name>`). They are format examples, not resource names or account IDs. |
| A01 | warn | The `.collect` calls in `modules/spark/src/main/scala/scholarchain/spark/` (for example `BreadthJob.scala:110`, `BridgesJob.scala:87`, `CoauthorGraphJob.scala:188`) are bounded driver collects of small aggregates. Every Spark action that returns rows to the driver is listed, with its bound, in `modules/spark/README.md` ("Driver collects"). The graph tables are never collected. |
| T01 (helper-assertion warnings) | ok, with detail lines | "No assertion found" lines are for tests whose assertions run inside a helper function (for example the frozen wire-example tests in `RuntimeContractsSuite.scala`, `ApiContractsSuite.scala`) and for emulator tests that record a result table. The check passes (at least 25 meaningful tests); the repository has well over a thousand tests (`sbt check`: 1,759 passed in Phase 11; see the README "Replay record" for the Phase 17 total). |
| W01 | FAIL | The Phase 17 documents were absent when the check ran. Fixed by this phase: `docs/architecture.md`, `docs/data-lineage.md`, `docs/threat-model.md`, `docs/service-limits.md`, `docs/runbook.md`, `docs/evaluation.md` and `docs/demo-script.md` now exist, plus `docs/api-reference.md` and `docs/testing-matrix.md`. The final report now exists at [report.md](report.md) (canonical) and [../reports/final-report.md](../reports/final-report.md) (identical copy); the Write tool refused it in Phase 17 Step 1 and the orchestrator placed it under the repair-02 exception (see README, "Known limitations"). The V1 check was not re-run in Phase 17, so no fix is verified by the grader. |

## V2 summary (run 2026-11-29 16:05)

Source: `~/v2-1129-1605.log` and the CSV the grader names there. Three judges:

| Area | Result | Notes |
|---|---|---|
| dataset_engineering | 8 met | |
| hadoop_mapreduce | 10 met, 2 partial | HADOOP-04 partial (no reason printed). HADOOP-12 partial: "always confirmed by a human (rubric): cannot be verified from the repo alone; not called by the job (unclear, per AI): confirm entry points". The entry points are in `modules/hadoop/README.md` ("Entry points": `LocalBoundedPipeline`, `PipelineDriver`) and the EMR command line in `scripts/run-bounded-pipeline.sh --help`. |
| spark_analytics | 11 met | no deduction applies |

Grader flag: "judge opened only 12% of the evidence pack". Human queue in the V2 log: DATA-08 (dataset judge), HADOOP-12 (Hadoop judge), none for Spark; these need the human's confirmation and were not examined in Phase 17. An earlier V2 run (`~/v2-1129-1511.log`) also exists and is not summarised here.

## V3 summary (run 2026-11-29 16:25)

Source: `~/v3-1129-1625.log`. `factory_reproducibility`: 10 met of 10 (FACTORY-01 to FACTORY-10), no deduction applies (no independent review missing, agents submitted, replay sufficient, overlap controlled). Grader flag: "judge opened only 25% of the evidence pack".

## What this response does not claim

- It does not claim a grade. The self-checks are advisory.
- V2 and V3 ran on 2026-11-29 before this phase's documents were written, so they do not judge them. V1 was not re-run.
- Where a finding says "not re-investigated", no check was done in Phase 17.
