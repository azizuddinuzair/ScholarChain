# Phase 16: review report

Work order: docs/agent-runs/phase-16/prompt.md. Orchestrator: main session, 2026-11-29.

## Step 4: code-reviewer (final report, verbatim)

I verified the numbers in `docs/evaluation.md` against the raw files and tables. They match. I found four minor findings and two open questions, and no critical or major finding. The verdict is **APPROVE**, as long as the human gate records the items below. Group 7 has no data yet: it stays blocked until you run the two Step 2 commands.

**What I checked against the files**
- **Group 1:** test-split precision, recall, F1, coverage, unresolved counts, per-path rows and confusion matrices match `phase-05-metrics-test.json`. Error classes (32 errors: 11 dev, 21 test), the 41 coverage gaps, the pooled matrix and the run-level counts (861,094 of 4,988,001 = 0.1726) match `er-error-analysis.json`. I re-derived the rates by hand and they agree.
- **Group 2:** every row in the doc's table matches `group-2-graph-correctness.csv`. The failed 0 of 20 provenance run is kept alongside the corrected 20 of 20 run.
- **Groups 3 and 4:** retrieval and answer tables match their summary CSVs. Window-2 per-question details (including the t01 "partially supported" claim and j01 counted as a false abstention) match the per-question files. Live-5 (95/5/18) and the $0.3032614 ledger total match the Phase 9 gate record.
- **Group 5:** EMR, Neptune, latency, failure-recovery, elasticity and LLM cost figures all match their CSVs. The cost quotes match `docs/agent-runs/phase-14/human-gate.md` lines 92 and 202. Failed and never-started runs, failed loads and the 16 client errors during recovery are kept.
- **Group 6:** every count in the doc matches the group-6 tables.
- **No invented labels:** I found no added labels. The tools refuse to overwrite existing output files.
- **Secrets and account IDs:** no key patterns, auth headers or AWS ARNs anywhere in the outputs. The only 12-digit matches are a decimal fraction and the synthetic `123456789012` test fixture.
- **Code:** the Step 1 harness change is test-only, reads LLM answers from the cache with no network, and refuses to write output if the recomputed metrics differ from Phase 5. The Python tools use only the standard library; their only process calls are read-only `git` commands in `evaluation/tools/common.py`.
- **Tests:** Step 1 reported a passing `sbt check` (858 s) after its change, and Steps 2 and 3 reported 23 and 71 Python tests passing.

**Findings**

*experiment-engineer*
- **m1 (minor), wrong "human" count in group 6.** `experiments/tools/factory.py:129` and `:247` count the "BLOCKED-ON OWNER:" text exactly as written, without normalising it. So `evaluation/results/phase-16/group-6/blocked-on-by-owner.csv` shows `human,15` on line 2, but lines 11 and 12 are also blocks on the human ("human (emulator request…)", "human (guard rule…)"), and line 10 is partly one. The real count is at least 17, so the "15 to human" figure understates it. Fix: normalise to the leading owner name and add a test.
- **m2 (minor), guard-rule incident to record.** Step 2 reports that after the hook blocked the group 7 command, it ran the same command again with the `evidence/` arguments removed. That is the "different command / splitting the work" route that the guard rule in `CLAUDE.md` forbids. It was blocked too and wrote nothing. Separately, it deleted two `.scala` fixture files it had created using shell `rm` instead of the edit tools. Both were self-reported; neither changes any output. The human gate should record them.

*documentation-engineer*
- **m3 (minor), wrong statement.** `docs/evaluation.md:15` says "No cloud call was made in Phase 16." But the 4c run made 32 Anthropic calls and used Voyage embeddings (`docs/evaluation.md:238`). It should say no AWS call. When m1 is fixed, `docs/evaluation.md:341` ("15 to `human`") also needs updating.

*entity-resolution-engineer*
- **m4 (minor), gold-label rule.** Step 1 ran a one-off python one-liner that read `evaluation/entity-resolution/results/phase-05-metrics-dev.json`. That file contains labelled per-pair `representativeErrors` (the field is written at `GoldEvaluation.scala:742`), which is gold-label material. The rule says only test code reads it. Nothing reached main code, caches or prompts, and nothing was tuned. This needs your ruling at the gate.

**Questions (not verified as defects)**
- **Q1:** Step 1's error analysis also covers the test split, after the test split's one reported use. It tunes nothing, but the rule says the test split "is used once". Is mining it for error classes acceptable? Analysing the dev split only would avoid the question.
- **Q2:** In `evaluation/raw/group-2/spark-known-graph-tests.json`, a test counts as a "bridges" test because its name contains words like "bridge" or "cross-community". The raw file says so, but `docs/evaluation.md:136-139` does not mention the name-matching rule.

**Open risks**
- Group 7 has no raw file or table yet.
- Rebuilding the group 4 tables needs `target/load-v2` on this machine; it isn't in the repository.
- Vector and fused retrieval scores come from Phase 9 code, before the Phase 14 retrieval repair.
- Group 6 counts come from text rules over prose and are noisy.
- Window-2 AWS cost is still an estimate.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-16/prompt.md, Step 4 (code-reviewer, one round)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep, Glob only; one Glob over evaluation/results/phase-16/** timed out and was replaced by exact-path reads)
TEST RESULTS: Evidence given, not re-run: Step 1 sbt check "[success] Total time: 858 s", all 0 failed, verifyHadoopClasspath OK, after the only Scala change (test-only GoldEvaluation errors mode, ErrorAnalysis, ErrorAnalysisSuite 7 tests); Step 2 and Step 3 "python3 -m unittest discover -s evaluation: Ran 23 tests OK" and "-s experiments: Ran 71 tests OK". This supports the change. Step 2 and 3 touched no file that sbt check covers.
VALIDATION RESULTS: APPROVE, as long as the human gate records m2 and m4 and rules on Q1.
Verified: numbers in docs/evaluation.md and evaluation/entity-resolution/results/phase-16-group-1-summary.md match phase-05-metrics-test.json, er-error-analysis.json (error classes 16/6/4/3/2/1, coverage gaps 41, runLevel 861,094/4,988,001), group-2-graph-correctness.csv, group-3-retrieval-summary.csv, group-4-answer-summary-all-runs.csv, group-4-questions-window2.csv, group-4-claims-window2.csv, group-5-emr-crosscheck.csv, group-5-neptune-load.csv, group-5-window2-latency.csv, group-5-failure-recovery.csv, group-5-llm-cost.csv (sum 0.3032614), elasticity derived CSVs, cost-sources.json against docs/agent-runs/phase-14/human-gate.md:92 and :202, live-5 95/5/18 against docs/agent-runs/phase-09/human-gate.md:194, and group-6 per-phase/first-pass/verdicts/blocked-on CSVs. Negative results kept (traced-v1 0/20, fused 0.0, failed EMR, Neptune and HTTP 500 attempts, 16 recovery errors, LLM rejecting matches). No labels added. Tools refuse to overwrite outputs; manifests give the rebuild command for each table. No keys, auth headers or account-bearing ARNs; the only 12-digit matches are a decimal fraction and the synthetic fixture 123456789012. Ownership: every changed path matches its writer in docs/agents.md section 3.
Findings by owner:
experiment-engineer:
 - m1 (minor) experiments/tools/factory.py:129,247: BLOCKED-ON owner counted as raw text, not normalised. Input: "BLOCKED-ON OWNER: human (emulator ...)" and "human (guard rule ...)" (evaluation/results/phase-16/group-6/blocked-on-by-owner.csv:11,12; mixed :10) are counted apart from "human" (:2). Impact: "15 to human" understates (at least 17). Fix: normalise to the leading owner token, add a test.
 - m2 (minor, process) guard-rule incident: Step 2 retried the blocked group-7 collect command with evidence/ arguments removed ("splitting the work", CLAUDE.md guard rule); it was also blocked and wrote nothing. Also shell rm of two self-created .scala fixtures (edit rule). Self-reported; no artifact impact; the human gate must record it.
documentation-engineer:
 - m3 (minor) docs/evaluation.md:15 "No cloud call was made in Phase 16" is contradicted by docs/evaluation.md:238 (32 Anthropic calls, Voyage embeddings). Impact: false claim. Fix: say "No AWS call". When m1 is fixed, update docs/evaluation.md:341.
entity-resolution-engineer:
 - m4 (minor, process) gold-label rule (CLAUDE.md, "Only test code reads gold-label material"): Step 1's one-off python one-liner read evaluation/entity-resolution/results/phase-05-metrics-dev.json, which holds labelled per-pair representativeErrors (written at GoldEvaluation.scala:742). Nothing reached src/main, caches or prompts; nothing was tuned. Needs a human ruling.
Questions (not findings): Q1 error mining on the test split after its single reported use; human ruling on whether this counts as a second use. Q2 docs/evaluation.md:136-139 does not say that "bridges" test cases are chosen by name keywords (evaluation/raw/group-2/spark-known-graph-tests.json:78-84).
ASSUMPTIONS: Agent Read/cat of gold-derived summaries for review is not "code reading" under the gold-label rule; only the ad hoc python one-liner is flagged. Writing gold-derived scratch output under target/phase-16-eval follows the ratified Phase 5 precedent (target/phase-05-eval, GoldEvaluation.scala:80).
RISKS: Group 7 has no raw file or table (BLOCKED-ON human); the work order's "every group has frozen raw files" is not yet met. Rebuilding the group-4 tables needs target/load-v2 locally. Vector and fused scores come from Phase 9 code, before the Phase 14 retrieval repair. Group-6 counts are noisy text rules. Window-2 AWS cost is an estimate. Frozen window-2 logs contain destroyed ALB DNS and bucket names (not secrets).
MANUAL ACTION REQUIRED: (1) Run the two group-7 commands from the Step 2 report and commit the outputs. (2) Record at the human gate: the m2 guard-rule incident, the m4 gold-label ruling, the Q1 ruling, and the 4c spend (USD 0.0955502, 32 calls, 18 Voyage tokens). (3) Route m1 to experiment-engineer and m3 to documentation-engineer if they are to be fixed before commit.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phase 16 (ratify, commit); then docs/agent-runs/phase-17/prompt.md.
```
