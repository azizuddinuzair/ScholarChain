# Phase 11: review report

Work order: docs/agent-runs/phase-11/prompt.md. Orchestrator: main session, 2026-11-24.

## Step 3: code-reviewer

NOT RUN. Step 2 (test-engineer, AWS Emulator suite) ended with STATUS: BLOCKED-ON, BLOCKED-ON OWNER: human: the running
emulator has request authentication enabled and rejects the static dummy credentials that the work order requires
(see docs/agent-runs/phase-11/agent-report.md). The orchestrator procedure says: "Stop only on BLOCKED-ON human, FAILED,
a resource stop, or after step 3." So no code-reviewer report exists for this run, and nothing in this file is quoted
from one.

# Repair 01

Work order: docs/agent-runs/phase-14/prompt-preflight-repairs.md, step 7, which also performs Phase 11 step 3.
Orchestrator: main session, 2026-11-24. The same verbatim review is appended to the review-report.md of phases 14, 11
and 15. The orchestrator note about the stopped first step 7 launch is recorded in
docs/agent-runs/phase-14/review-report.md under "# Pre-flight repairs".

## Step 7: code-reviewer (final report, verbatim)

## Phase 14 pre-flight, step 7 review (plus Phase 11 step 3): APPROVE

**Verdict: APPROVE.** I found no critical or major issue in the step 1 to 6 changes. The changes meet R1 to R5, and each owner stayed inside its own files. The Phase 11 step 3 pass over the Phase 11 step 1 tests found no new critical or major issue. There are two minor findings and two open questions. I checked every finding against the files. I ran no commands, because I have no shell.

### Phase 14 (R1, R2; steps 1 and 2)

**R1 (two EMR releases): met.**
- `infra/terraform/environments/course/variables.tf:524-542` adds `hadoop_release_label` and `spark_release_label`, each pinned by validation. `outputs.tf:181-182` exposes both.
- `scripts/run-bounded-pipeline.sh`:
  - Hadoop half (`:586`): release `hadoop_release_label`, `Applications=Hadoop`. The driver step sets `HADOOP_USER_CLASSPATH_FIRST=true` and `-D mapreduce.job.user.classpath.first=true` (`:345-347`). `PipelineDriver` runs through `ToolRunner` (`PipelineDriver.scala:70-91`), so the `-D` option is accepted.
  - Spark half (`:591`): release `spark_release_label`, `Applications=Spark`, a spark-submit step with CONTINUE, then an event-log collector step with TERMINATE_CLUSTER (`:367-383`). Stage metrics are written at `:540-553`.
  - One cluster at a time: an active-cluster check refuses with exit 3 before each create (`:443-454`). Each half waits for TERMINATED (`:483-495`). The Spark half is skipped if the Hadoop half failed (`:589-596`).
  - `--hadoop-only` and `--spark-only` exclude each other (`:124-129`). Cluster ID, release, timings and result are recorded per half (`:557-577`).
- Step 2: build-engineer saw the jar contents with `unzip -l` (scala3-library 3.3.7 and scala-library 2.13.16 bundled, no `org/apache/hadoop`). This matches `build.sbt:122-139` and `Dependencies.scala:66-67` (Hadoop is Provided). No build file changed in this session.

**R2 (rate limit): met.**
- `locals.tf:140-142` sets `SCHOLARCHAIN_API_RATE_LIMIT_PER_MINUTE` only for evidence-graph-api. A search finds no other use of that variable, so query-api keeps the default of 60 and its LLM budget is untouched.
- The config key exists at `config/scholarchain.conf:788-789`, and `ConfigKeys.scala:720` maps it. The variable's range check (1..100000, `variables.tf:764-771`) matches the config range.

**Finding m14-1 (minor; owner infra-engineer).**
- **Where:** `scripts/emr-smoke-run.sh:41, 197, 525` still contain the literal label `emr-spark-8.1.0` and a single-release model.
- **Rule:** R1 says "no literal release label elsewhere".
- **Failing input:** a search for `emr-spark-8.1.0` under `scripts/` matches this file. Someone who runs this superseded script would get the pre-amendment-8 single-release layout.
- **Impact:** low. It is a superseded record, and step 1 flagged it as its risk 3. The human decides whether to delete it (git history keeps it) or accept it as a record.

**Finding m14-2 (minor; owner documentation-engineer; not part of this session's changes).**
- **Where:** `README.md:101` gives the Hadoop row's target as EMR `emr-spark-8.1.0`.
- **Failing input:** a reader compares it with `CLAUDE.md:46` after amendment 8, where Hadoop jobs run on `emr-7.14.0`.
- **Impact:** a stale documentation claim.

**Question Q14-1 (not verifiable in the repository; infra-engineer).**
- In Hadoop, `HADOOP_USER_CLASSPATH_FIRST` puts `HADOOP_CLASSPATH` ahead of Hadoop's own jars. As far as I know, it does not change how `hadoop jar` (RunJar) loads the job jar: that loader asks the system classpath first, unless `HADOOP_USE_CLIENT_CLASSLOADER=true` is set.
- If that is right, the driver JVM does not get "user classpath first" as R1 asks. The tasks do, through `mapreduce.job.user.classpath.first`.
- Practical risk is low: Hadoop 3.4 ships no Scala, and step 2 shows no clash. Suggestion: also set `HADOOP_USE_CLIENT_CLASSLOADER=true`, or put the jar on `HADOOP_CLASSPATH`.
- Related question for build-engineer: `project/BuildPolicy.scala:35` still names only `emr-spark-8.1.0`, so `verifyPlatformPin` checks Hadoop against that release only. I did not check that emr-7.14.0 provides a compatible Hadoop 3.4.x.

### Phase 11 (R3, R4; steps 3, 4 and 6; plus Phase 11 step 3)

**R3 / P11-F2: met.**
- `EvidenceApi.scala:255-267`: before the secret check, `findingAcceptable` masks stable IDs: `sc:<kind≤32>:[<version≤32>:]` or `sha256:`, followed by 1 to 64 hex digits that must end at a non-token character.
- Hex runs longer than 64 cannot be masked (the lookahead fails at every backtrack position), so they still reach `looksSecret`.
- `of` replaces any unacceptable finding with `FINDING_REDACTED` (`:327`), and `validate` uses the same check (`:432-438`). The wire shape is unchanged.
- The regression test (`ApiContractsSuite.scala:772-815`) covers accepted IDs, a truncated ID, six key-shaped rejections and the redaction cases. On the old code it would fail.

**R4 / P11-F1: met, the small fix route.**
- `PromptLeakGuard.scala` matches runs of 8 normalized words from all 9 packaged prompt and schema files (`:65-76`). It fails closed if a file is missing (`:81-84`).
- `ClaimVerificationAgent.scala:257-279` runs the check first, on claim text and assertion values. A leaking claim becomes UNSUPPORTED with fixed replacement text, no assertions and one fixed finding. So nothing of it reaches `removedClaims` or explain.
- The model's other free text, `missingEvidence`, is only counted (`AnswerSynthesisAgent.scala:197`) and never reaches the answer.
- Versions: `claim-verifier-v6`, plus `promptLeakGuard` in `schemaVersions` (`QueryWorkflow.scala:769`). No stale `claim-verifier-v5` reference remains outside one test comment.

**Step 6: correct.**
- Both P11-F1 and P11-F2 tests are now normal tests with stricter checks (`PromptInjectionSuite.scala:273-337`).
- P11-F3 is still `.fail` with its finding ID (`SyncStoreTimeoutSuite.scala:106`), as R7 rules.
- One note on the report text only: the phrase "Every claim you write is checked" (`:304, :307`) is 6 words, not the 8 the step 6 report says. The test is still valid, and stricter than the guard's threshold. It passes because the whole claim is withheld.

**Phase 11 step 3 (focused pass over the step 1 tests).**
- **Tests that would pass on broken behaviour:** none found. The suites have non-vacuous controls:
  - injected text is confirmed to be in the evidence and the model request (`PromptInjectionSuite:136-143`);
  - a correct claim is VERIFIED in every case (`:175, :296`);
  - the issued-cursor control returns 200 (`ApiInputValidationSuite:193-196`);
  - the static AWS scan has a staleness check (`NoRealAwsSuite:185-186`);
  - the configuration is not the FAKE provider, so the factory refusals are real (`NoRealAwsSuite:45`).
- **Security and secrets:** the leakage suite covers logs, bodies, headers, both metrics endpoints, the audit store and the LLM ledger, including a key echoed by the provider (`SecretLeakageSuite:26-40, 159-203`).
- **Unsupported claims:** fabricated evidence IDs, conflicting numbers, path hops not on the path, and ambiguous names are each removed with specific findings (`UnsupportedClaimsSuite`).
- **What test code does when sbt runs it:**
  - The tests project gets `sparkTestSettings` (`build.sbt:226`), so temporary directories go under `target/test-tmp` (`BuildPolicy.scala:120-128`).
  - Network use is loopback only: the harness, the stub HTTP server, and the emulator when it is enabled.
  - Files written: a temporary config copy (`FailureHandlingSuite:385`) and emulator results under `tests/target` (`EmulatorProfile:258`).
  - No process start, no `.claude/**` write, no credential use.
- **Carried, not new:** P11-F3 (major, service-engineer, deferred by R7), the I14 harness fix (service-engineer), the emulator 403 and the AwsClients credentials provider (storage-engineer, R7).

### Phase 15 (R5, plus m1-m4 from the prep review; step 5)

**R5 / M1: met.**
- **Estimator** (`common.py:157-183`): the bounds are D - recv ≤ offset < D + 1 - send. The estimate is the middle of the overlap of all intervals. If they do not overlap, it falls back to a median and labels the status.
- **Collector** (`collect.py:364-499`):
  - accepts only `https://*.amazonaws.com/`;
  - verifies TLS and sends no credentials;
  - takes the send time after the connection is open;
  - refuses to overwrite its files.
- **Sampling:** `clocked-run.sh:70-83` samples at the start and end, and a failed sample does not stop the run.
- **Applied in the summaries:**
  - scaling moves the markers onto the AWS clock (`summarize.py:462-464`) and labels the result MIXED when no offset was measured (`:466-467`);
  - recovery reports both corrected and uncorrected values with a note (`:275-276, :493-494`);
  - emr rows each name their clock and never mix clocks (`:310-313`), and the offsets go to a separate clock file.
- **Sign check:** with the workstation 40.2 s behind, scale-out is 300 - 40.2 = 259.8 s. With a 1.5 s offset, the ECS start time is 41.5 - 1.5 = 40.0 s. Both are correct.

**m1-m4: fixed.**
- m2: `run_exclusion` (`:407-420`) lists excluded runs with a reason, and runs from more than one commit are refused unless `--commit` picks one (`:555-559`).
- m3: steps sort by parsed start time, and steps that never started sort last (`:333-340`).
- m4: scale-in is measured from the observed maximum when scale-out stops short of the target (`:182-188`).
- m1: the poll directory now matches between the manifests and the README, and a test checks it (taken from the step 5 report and its tests).

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-14/prompt-preflight-repairs.md, step 7 (one round, read-only review of steps 1-6 against R1-R5) and docs/agent-runs/phase-11/prompt.md step 3 (focused review of the Phase 11 step 1 tests)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only)
TEST RESULTS: Evidence given:
- Step 6: bash scripts/check.sh "RESULT: PASS (exit code 0)", including the full sbt check after every sbt-built edit of this session: core 510, rag 275, tests 171 with 1 ignored, all 0 failed; verifyHadoopClasspath, verifySparkClasspath and verifyPlatformPin OK; markTestRun updated; terraform fmt and validate PASS; shellcheck NOT INSTALLED.
- Step 5: python3 -m unittest discover -s experiments "Ran 67 tests ... OK"; py_compile and bash -n OK.
- Step 1: terraform fmt -check exit 0; validate "Success!"; checkov 424 passed / 37 failed, the same as the baseline; bash -n OK.
- Step 2: hadoop/test 101 passed (confirmation only, no edit).
This evidence supports every change. No stop-hook "tests not verified" warning was reported. Not run, by work-order rule: the --help and --dry-run replays of run-bounded-pipeline.sh, collect.py clock and clocked-run.sh, and terraform plan; these are human gate replays.
VALIDATION RESULTS: Verdict APPROVE. No critical or major finding.
Phase 14:
- m14-1 minor, owner infra-engineer: scripts/emr-smoke-run.sh:41,197,525 keep literal release labels, against R1 "no literal release label elsewhere"; human decides whether to delete it or keep it as a record.
- m14-2 minor, owner documentation-engineer, outside this session's changes: README.md:101 gives the Hadoop target as emr-spark-8.1.0, stale after amendment 8.
- Q14-1 question, owner infra-engineer: HADOOP_USER_CLASSPATH_FIRST (run-bounded-pipeline.sh:345) may not make the job jar win in the driver JVM; HADOOP_USE_CLIENT_CLASSLOADER is the usual mechanism. Low practical risk. Related question for build-engineer: BuildPolicy.scala:35 names only emr-spark-8.1.0 for verifyPlatformPin.
Phase 11:
- No findings in the step 3, 4 and 6 changes; R3 and R4 are met.
- Phase 11 step 3: no new verified critical or major issue in the step 1 tests.
- Carried: P11-F3 (major, service-engineer, deferred by R7), I14 (service-engineer), emulator 403 and AwsClients credentials provider (storage-engineer, R7).
Phase 15:
- No findings; R5 and M1 are met, and m1-m4 are fixed.
Ownership: every changed file is owned by the agent that changed it (infra/** and scripts/** infra-engineer; modules/core/** domain-engineer; modules/rag/** rag-engineer; tests/** test-engineer; experiments/** experiment-engineer). No build or config file changed.
ASSUMPTIONS: Q14-1 rests on general Hadoop RunJar behaviour that I could not check in the repository. I trusted the step 5 report and its tests for the m1 consistency between manifests and README, and did not re-read every README line.
RISKS:
1. PromptLeakGuard does not catch paraphrases, translations, or prompt fragments shorter than 8 words, and can remove legitimate claims that copy 8 or more prompt words (fails closed).
2. In findings, text shaped like `sc:<kind>:<lowercase hex ≤64>` is no longer checked as a secret.
3. Each clock sample's "at most 60 s" limit is only checked before a sample starts (collect.py:428-450; clocked-run.sh:71 has no timeout). A slow DNS lookup or socket can go a little past it. The manifests still fit maxMinutes, with 150 s of margin for elasticity.
4. Nothing in this session has run against AWS. The first runs of run-bounded-pipeline.sh, collect.py clock and clocked-run.sh, including dry runs, are the human's.
5. performance-v1 clock samples are taken by hand.
MANUAL ACTION REQUIRED: Human:
- decide on m14-1 (delete or keep scripts/emr-smoke-run.sh);
- replay the step 1 dry-run lines and scripts/plan.sh, and the step 5 dry runs including collect.py clock --dry-run;
- chmod +x experiments/bin/clocked-run.sh;
- copy evidence_graph_api_rate_limit_per_minute into course.tfvars.
Optional: route m14-2 to documentation-engineer, and Q14-1 to infra-engineer (and build-engineer for BuildPolicy) after the window.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator appends this review to the review-report.md of phases 14, 11 and 15 under the work-order headings, then stops for the human gate.
```
