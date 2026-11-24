# Phase 14 pre-flight work order: repairs before the AWS window

Human architect: Uzair Azizuddin. Date: 2026-11-24. Sources: amendment 8 (two EMR releases); Phase 11 step 1 findings
P11-F1 and P11-F2; Phase 15 prep review (M1, m1-m4); the evidence-graph-api rate limit found in the Phase 15 prep run.
Human decision at launch: unattended, no checkpoint stop, through step 7, then stop. Mode: LIGHTWEIGHT. Cost: $0.
Command forms and report rules: as in docs/agent-runs/phase-12/prompt.md, plus `unzip -l ...`, the python3 rules of
docs/agent-runs/phase-15/prompt-prep.md and the dataset scripts. No aws CLI, no docker run, no AWS calls. Never inspect
credential locations. Never run sbt clean.

## Orchestrator procedure
1. Steps 1-7 strictly in order, one subagent at a time; paste this work order, the source reports each step names
   and the earlier reports of this session into each prompt. Wait for each final report; never two at once.
2. BLOCKED-ON another agent: route to it, then rerun the blocked step in a fresh context. Human: skip that step,
   record it, and continue with the next step that does not depend on it.
3. Evidence rule for this session: steps 2-5 run their module's tests (testOnly or the python tests) after their last
   edit; step 6 runs the full `bash scripts/check.sh` after all edits, which is the passing sbt check for every
   sbt-built change in this session.
4. Records (Edit tool, append, never overwrite): step 1 and 2 reports to docs/agent-runs/phase-14/agent-report.md
   under "# Pre-flight repairs"; steps 3, 4 and 6 to docs/agent-runs/phase-11/agent-report.md under "# Repair 01";
   step 5 to docs/agent-runs/phase-15/agent-report.md under "# Repair 01"; the step 7 review to the review-report.md
   of phases 14, 11 and 15 under the same headings. Then stop.

## Human rulings
R1. Amendment 8: Hadoop MapReduce on hadoop_release_label (default emr-7.14.0), Spark on spark_release_label (default
    emr-spark-8.1.0); no literal release label elsewhere.
R2. Course environment: evidence-graph-api's per-token rate limit is raised for the load test (6000 requests per minute)
    through the environment override of its config key; query-api's rate limit and LLM budget stay at their defaults.
R3. P11-F2: GET /v1/explain must not return 500 when a removed claim names a researcher ID.
R4. P11-F1: system-prompt text must never appear in an answer; fix if the change is small and contained, else report
    the cause and a proposed fix and carry it.
R5. Phase 15 M1: record the workstation-to-AWS clock offset (HTTP Date header from an AWS HTTPS endpoint, sampled at
    the start and end of each experiment), store offset_ms in the outputs, apply it in the summaries and report it;
    fix m1-m4.
R6. Window cost rule (no code): the 50k EMR runs happen only if the running window estimate is under $9 at that time.
R7. Deferred until after the window: the emulator 403 (Phase 11 step 2) and AwsClients' missing credentials provider
    (storage-engineer); the QueryApiSuite test-only fix (service-engineer); P11-F3 (carried).

## Step 1: infra-engineer (infra/**, scripts/**)
R1: release-label variables; run-bounded-pipeline.sh creates a transient Hadoop cluster on hadoop_release_label
(Applications=Hadoop; the Hadoop driver step sets the user classpath first, so the job jar's bundled Scala libraries
win over anything on the cluster), waits, collects counters and outputs, auto-terminates; then a transient Spark
cluster on spark_release_label (Applications=Spark; spark-submit step), waits, collects stage metrics,
auto-terminates. Never both at once (EC2 quota 8 vCPU); --hadoop-only and --spark-only run one half; record both
cluster IDs, labels, timings and outputs. R2: wire the environment override for the course environment; if config/
has no environment override for that key, return BLOCKED-ON domain-engineer with the exact key (step 3 then adds it).
Validation: terraform fmt -check, validate, checkov (new findings justified), bash -n on changed scripts; list the
--help and --dry-run lines (with AWS_PROFILE=dryrun-noop) for the human.

## Step 2: build-engineer (build.sbt, project/**)
Read-only first: confirm that the Hadoop jobs jar built by packageJobs bundles scala3-library and scala-library (2.13)
and does not bundle Hadoop; check with `sbt` packaging and `unzip -l` on the jar. If it does not bundle them, fix the
packaging and rerun the module's tests. Report the jar path, size and the Scala entries found.

## Step 3: domain-engineer (modules/core/**, config/**)
R3 with a regression test in modules/core; plus the config key for R2 if step 1 routed it. Module tests after the last
edit.

## Step 4: rag-engineer (modules/rag/**)
R4 as ruled. Module tests after the last edit.

## Step 5: experiment-engineer (experiments/**, load-tests/**)
R5 with fixture tests. Python tests and bash -n after the last edit.

## Step 6: test-engineer (tests/**)
For each Phase 11 expected-failure test whose defect was fixed in steps 3-4, turn it into a normal passing test;
leave the others as expected failures with their finding IDs. Then run `bash scripts/check.sh` once and paste its tail
(it must pass).

## Step 7: code-reviewer (one round, read-only)
Review all diffs of steps 1-6 against R1-R5, and perform Phase 11 step 3 (docs/agent-runs/phase-11/prompt.md) on the
Phase 11 step 1 tests. APPROVE or REQUEST_CHANGES, each finding with severity, file:line, failing input and owner,
grouped by phase (14, 11, 15).
