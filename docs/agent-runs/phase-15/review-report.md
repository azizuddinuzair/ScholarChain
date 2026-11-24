# Phase 15 prep: review report

Work order: docs/agent-runs/phase-15/prompt-prep.md. Orchestrator: main session, 2026-11-24.

## Step 2: code-reviewer (final report, verbatim)

## Phase 15 prep, step 2 review: REQUEST_CHANGES

The verdict is REQUEST_CHANGES because of one major finding. All the safety checks the work order asked for pass. The major finding is that nothing in the tooling checks or records whether the workstation clock is synchronized with AWS clocks, and rubric R9 asks for synchronized timestamps. There are also four minor findings. All five belong to `experiment-engineer`.

I checked every finding against the files. I ran no commands, because I have no shell.

### Work-order checks

1. **No load path can reach the LLM: PASS.**
   - URLs are built only from the two graph templates, and the base URL must have no path (`load-tests/graph-read-load.sh:57-59, 207, 232-241`).
   - Node IDs are checked against a regex and may not contain `..` (`:215`).
   - The ALB sends `/v1/graph*` to evidence-graph-api (`infra/terraform/modules/ingress/main.tf:168-172`).
   - evidence-graph-api makes no LLM call (`modules/services/src/main/scala/scholarchain/services/evidencegraph/EvidenceGraphApiMain.scala:14`).
   - A test pins the set of `/v1/` lines in the script (`experiments/tests/test_manifests.py:88-96`).
2. **Load is bounded and the caps are enforced: PASS.**
   - The caps are `readonly` constants (`graph-read-load.sh:50-56`) and are checked with exit 3 before any request (`:183-195`).
   - Workers stop at the step end or the global end (`:309`). A watchdog stops the run at total + timeout + 10 s (`:368-373`).
   - So no new request starts after 1200 s. Requests already in flight can run at most 30 s longer, which is acceptable.
   - `run-experiment.sh` also wraps the run in `timeout` (`scripts/run-experiment.sh:141`).
3. **The token is never printed or written: PASS.**
   - It goes from the builtin `printf` into `curl -K -` (`:288-291`), so it never appears on a command line.
   - The dry run reports only "set" or "not set" (`:229-230, 259`), and `load-record.txt` holds only the variable name (`:334`).
   - There is no `set -x`, and a test pins every line that uses the token (`test_manifests.py:105-112`).
4. **Timestamps are UTC with a Z suffix in every format: PASS. Clock consistency: see M1.**
   - The scripts export `TZ=UTC` and `LC_ALL=C`, and `time-local.sh` uses `date -u`.
   - The collectors normalize every timestamp, and timestamps without a zone are refused (`experiments/tools/common.py:27-51`).
5. **Manifests match experiment-manifest-v1: PASS.** Each has `schemaVersion`, an `id` that matches the pattern, a `command` array of strings whose program is under `experiments/` or `load-tests/`, `maxMinutes` between 1 and 240, and `metrics`. The elasticity manifest lists all six metrics the work order requires.
6. **The stop-task command appears only as a human-run step: PASS.** A search finds it only in `experiments/failure-recovery-v1.json:40` (`humanRunStep`), `experiments/README.md:101` (marked HUMAN-RUN STEP), and the tests. `common.py:131-149` refuses any AWS call that is not on its read-only list.
7. **Summarizer arithmetic matches the fixtures: PASS.** I recomputed every value by hand:
   - Load summary: step 1, step 2 and the "all" row match `expected-load-summary.csv`. For example, p95 is the 11th of 11 values (10000.123), the 2xx p50 is the 4th of 7 (90), and the non-2xx rate is 4/11 = 0.3636.
   - Scaling: scale-out 300 s and scale-in 1080 s.
   - Recovery: 45 s, 41.5 s, 90 s, 90 s, and 3 errors in 5 requests.
   - EMR: 3250, 510, 3000, 1275 and 1060 s.

### Findings (all owned by `experiment-engineer`)

**M1 (major). Clock synchronization is never checked or recorded, even though R9 requires synchronized timestamps.**
- **Where:**
  - The load and marker times use the workstation clock (`load-tests/graph-read-load.sh:286-287`, `experiments/bin/elasticity-run.sh:82, 86`).
  - The stop time also uses the workstation clock (`experiments/failure-recovery-v1.json:39`).
  - These are compared directly with AWS clocks: CloudWatch sample times (`experiments/tools/summarize.py:166-175`) and ECS `startedAt` (`summarize.py:216-217, 353`, `seconds_to_ecs_started_at`, which the manifest calls "exact").
  - A search of `experiments/**` for clock, NTP, chrony, timedatectl, skew or offset finds nothing.
- **Failing input:** this workstation runs WSL2, whose clock is known to drift after the host sleeps. If the clock is 40 s behind AWS, `seconds_to_ecs_started_at` and `scale_out_seconds` are off by 40 s, and the error shows up nowhere.
- **Impact:** the recovery and scaling times mix two clocks with an unknown offset, so the R9 evidence is unverified. The fix is to measure and record the workstation's offset from AWS time at the start and end of the window (for example from the ALB `Date` response header, or with `chronyc tracking` or `timedatectl`). Write it into `load-record.txt` or the run directory, have the summaries report it, and label the derived times that mix clocks.

**m1 (minor). The manifests and the README disagree about where the poll output goes.**
- **Where:** the manifests use `<run dir>/poll` (`experiments/failure-recovery-v1.json:65, 69`; `experiments/elasticity-v1.json:61, 67`). The README uses `target/experiments/<id>-poll-<UTC stamp>` (`experiments/README.md:67, 94, 105`). The elasticity poll duration is 50 min in the manifest (`elasticity-v1.json:61`) and 55 min in the README (`README.md:67`).
- **Failing input:** the human follows the manifest's `summarize recovery --tasks <run dir>/poll/tasks.csv` after polling into the README's directory, and gets a file-not-found error. Also, the poll has to start before `run-experiment.sh` creates the stamped run directory, so `<run dir>/poll` cannot be known in advance.
- **Impact:** confusion during the window and possible rework. The manifest is the frozen record, so it should match the README.

**m2 (minor). performance-v1 includes every run record under `target/pipeline`, without filtering by state or commit.**
- **Where:** `experiments/tools/summarize.py:369-382, 387`.
- **Failing input:** `run-bounded-pipeline.sh` writes `run-record.txt` before deciding a run failed (`scripts/run-bounded-pipeline.sh:412-429`, exit 6). So a failed or retried attempt, or a run from another commit, lands in `timings.csv` next to the good runs.
- **Impact:** the R10 table can mix in failed attempts. `performance-v1.json:41` says "all runs must name the same commit", but no code checks it.

**m3 (minor). Sorting EMR steps crashes when epoch timestamps are mixed with missing start times.**
- **Where:** `experiments/tools/summarize.py:295`. The sort key `... .get("StartDateTime") or ""`, even though line 277 explicitly supports epoch numbers.
- **Failing input:** `emr-steps.json` with one step whose `StartDateTime` is `1795514400.0` and one cancelled step with no start time raises `TypeError: '<' not supported between 'str' and 'float'`. This happens when the CLI is set to `cli_timestamp_format=none` and a step was cancelled after a failure.
- **Impact:** the emr summary aborts for that run.

**m4 (minor). Scale-in is not reported when scale-out stops short of the target.**
- **Where:** `experiments/tools/summarize.py:168`. The scale-in time is computed only when the scale-out time exists.
- **Failing input:** the running-task series peaks at 3 and then returns to 1. `scale_in_seconds` comes out empty even though scale-in happened. Step 1's risk 5 says this is a realistic outcome.
- **Impact:** the scale-in evidence is lost unless someone knows to rerun with `--scale-out-target 3`. Either fall back to the observed maximum or document the rerun in the README.

### Other checks
- **Ownership:** step 1 created files only under `experiments/**` and `load-tests/**`. `__pycache__/` and `*.pyc` are gitignored (`.gitignore:16-17`). The other changes in the working tree (`datasets/**`, `tests/**`, `docs/agent-runs/phase-11|14|15`) are not part of this step and I did not review them.
- **Outside the work-order checks (no finding):**
  - The ALB routes and the target group name `scholarchain-course-evgraph` match Terraform.
  - The Terraform output `alb_https_url` is `https://<dns>`, which passes the base-URL regex.
  - The `run-record.txt` keys the emr summarizer reads exist in `run-bounded-pipeline.sh:413-422`.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: docs/agent-runs/phase-15/prompt-prep.md, step 2 (one round, read-only review of the step 1 experiment-engineer output)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only)
TEST RESULTS: Evidence given (step 1 report, observed by experiment-engineer): bash -n OK on the 3 shell scripts; py_compile OK on 9 Python files; "python3 -m unittest discover -s experiments -> Ran 37 tests in 0.011s OK" after one test-regex fix; "discover -s load-tests -> Ran 0 tests" (load-tests has no Python). sbt check not applicable: no sbt-covered or stop-hook code path was touched, and no "tests not verified" warning was reported. This evidence supports the change for this LIGHTWEIGHT step. I independently recomputed every fixture value the tests assert, and all match. Not run, by work-order rule: dry runs of the load generator and run-experiment.sh; the human replays them at the gate.
VALIDATION RESULTS: Verdict REQUEST_CHANGES. All work-order checks pass: no path to the LLM; caps enforced as readonly constants with exit 3, a watchdog and the run-experiment timeout; token never printed or written (builtin printf to curl -K - on stdin); timestamps UTC with Z, zoneless input refused; manifests match experiment-manifest-v1; stop-task only in humanRunStep and the README human step; fixture arithmetic matches. Findings, all owner experiment-engineer: M1 major, clock synchronization neither checked nor recorded, so client-clock times (graph-read-load.sh:286-287, elasticity-run.sh:82,86, failure-recovery-v1.json:39) are compared with AWS clocks (summarize.py:166-175, 216-217, 353); a WSL2 drift of 40 s silently biases seconds_to_ecs_started_at and scale_out_seconds. m1 minor, poll output directory and duration differ between the manifests and README.md (failure-recovery-v1.json:65,69; elasticity-v1.json:61,67; README.md:67,94,105). m2 minor, performance-v1 includes every target/pipeline run record, including failed attempts and other commits (summarize.py:369-387; run-bounded-pipeline.sh:412-429). m3 minor, summarize.py:295 sort raises TypeError with epoch timestamps plus a step that has no start time. m4 minor, summarize.py:168 gives no scale-in time when scale-out peaks below the target.
ASSUMPTIONS: The evidence-graph-api rate limiter is per process, as step 1 states (not re-verified). The AWS CLI v2 auto-paginates get-metric-data. Target-tracking scale-in from 4 to 1 fits in the 30-minute observation; this is untested, and AWS needs about 15 consecutive low datapoints.
RISKS: Nothing has been executed, not even --dry-run; the first execution is the human's. Most elasticity requests will get 429 under the shared-token rate limit (step 1 risk 1). Scale-out to 4 depends on client throughput over the internet. The files are mode 644; chmod +x is a manual step before committing. The second EMR run goes over the README worst-case budget unless the human approves it.
MANUAL ACTION REQUIRED: Human: decide on the rate limit and the second EMR run; chmod +x and commit; replay the dry runs from experiments/README.md "Before the window" item 3; approve the manifests and budget after M1 and the minors are repaired or accepted.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator routes M1 (major) and m1-m4 (minor) to experiment-engineer for repair with rerun validation output (bash -n, py_compile, unittest), then a fresh code-reviewer round; then the Phase 15 human gate.
```

# Repair 01

Work order: docs/agent-runs/phase-14/prompt-preflight-repairs.md, step 7. Orchestrator: main session, 2026-11-24. The
same verbatim review is appended to the review-report.md of phases 14, 11 and 15. The orchestrator note about the
stopped first step 7 launch is recorded in docs/agent-runs/phase-14/review-report.md under "# Pre-flight repairs".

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
