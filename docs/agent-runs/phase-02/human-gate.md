# Phase 2 human gate

Date: 2026-11-12. Human architect and ratifier: Uzair Azizuddin.
Owning agent: build-engineer. Reviewer: code-reviewer (read-only).

## Decision
ACCEPTED.

## Reviewed
- Work order: prompt.md (attempts 1 and 2, unchanged).
- Repair records: repair-01.md (toolchain prerequisite); repair-02.md (human-selected repairs after
  the first review: R3, Q1, m1-m4, m6).
- agent-report.md: build-engineer attempt 1 (BLOCKED-ON human), attempt 2 (COMPLETE), and
  repair-02 run (COMPLETE).
- review-report.md: code-reviewer review of attempt 2 (APPROVE; minors m1-m6, questions Q1-Q2,
  risk R3 for human decision) and review of repair-02 (APPROVE; open evidence items m6-a, m6-b).
- sbt-check-human.log: human-run `sbt check`, 2026-11-12 11:19.
- packagejobs-human.log: human-run `sbt packageJobs` and jar inspection under Scala 3.3.7.
- probe-07-report.md: Phase 1 deferred probe 7, run via build-engineer.
- Human pre-commit verification (2026-11-12 11:26): git status and diff (no tracked file changed),
  ignore rules, secret scan, no application source, no version literals in
  project/Dependencies.scala, validate-agent-files.sh RESULT PASS, test-hooks.sh 194/194 passed,
  `sbt clean check` passed.
- Human read-through of build.sbt, project/*, .scalafmt.conf, .gitignore, .jvmopts, .dockerignore,
  .gitattributes, .editorconfig, docker/services/Dockerfile.

## Gate checklist (docs/course-spec.md, Phase 2)
- No application logic: PASS (no .scala/.java files under modules/ or tests/).
- sbt Test/compile succeeds: PASS (sbt clean check from clean target/).
- sbt check has a stable definition: PASS. Alias: scalafmtCheckAll; scalafmtSbtCheck; compile;
  Test/compile; markTestRun. markTestRun runs Test/test in all 8 aggregated projects (including
  tests), then verifyHadoopClasspath, and writes .claude/.last-test-run only if both succeed
  (negative check: a simulated test failure left the marker unchanged).
- Module graph acyclic and equal to CLAUDE.md: PASS (projectDependencies observed; tests edges are
  test->compile only).
- Dependency versions in one ledger: PASS, per ratified decision 18: library versions and Scala in
  project/Versions.scala; sbt in project/build.properties; plugins in project/plugins.sbt;
  scalafmt in .scalafmt.conf. No floating, ranged, latest, or SNAPSHOT versions.
- Code review: APPROVE (both rounds).

## Accepted
build.sbt, project/build.properties, project/plugins.sbt, project/Versions.scala,
project/Dependencies.scala, project/BuildPolicy.scala, project/HadoopClasspathGuard.scala,
project/DockerLocal.scala, .scalafmt.conf, .gitignore, .gitattributes, .editorconfig, .jvmopts,
.dockerignore, docker/services/Dockerfile. Nothing was rejected.

## Human decisions
1. MUnit is the project test framework.
2. scalaVersion lives in project/Versions.scala and is owned by dependency-updater after this
   ratification.
3. Scala 3.3.7 accepted (risk R3). 3.3.8 and later require scala-library 2.13.18, newer than the
   2.13.17 provided by Spark on emr-spark-8.1.0 (verified by code-reviewer from the cached POMs).
4. sbt 1.12.15 accepted (latest 1.12.x patch; 1.12.14 was the expected value).
5. The first review returned APPROVE with minors only. The human chose to repair R3, Q1, m1-m4,
   and m6 in one round (repair-02.md), and to accept m5 and Q2 as documented risks.
6. Empty skeleton directories are not committed (no placeholder files); see Remaining risk 6.
7. Minor-only findings left after repair-02 are closed with human evidence or accepted as
   documented risks, not looped.

## Manual interventions and disclosures
- Attempt 1 BLOCKED-ON human (no JDK, no sbt). The human installed Amazon Corretto 17 and the sbt
  launcher, set JAVA_HOME, and enabled Docker Desktop WSL integration (repair-01.md).
- WSL restart failure (Wsl/Service/E_UNEXPECTED) recovered as recorded in repair-01.md; no data lost.
- The orchestrator converted HTML escapes `-&gt;` and `&gt;` in attempt 1's report back to `->`
  and `>` (disclosed in repair-01.md).
- repair-02.md wrongly asked build-engineer to write agent-report.md. build-engineer declined
  under docs/agents.md section 3, and the orchestrator wrote it. Future repair records assign
  report writing to the orchestrator.
- build-engineer made read-only network lookups during attempt 2 and repair-02 (Maven Central
  metadata and POMs, `docker buildx imagetools inspect` for the base-image digest), approved by the
  human at the permission prompt. No writes outside the repository and Docker's local image store.
- No human edits to agent-generated files.

## Reviewer findings: final disposition
- R3 (Scala vs. cluster scala-library): repaired; Scala 3.3.7 (decision 3).
- Q1 (silent exclusions on the hadoop edge): repaired; exclusions removed, guard checks
  entityResolution and hadoop Compile and Runtime, proven to fail on injected AWS SDK and
  Anthropic client libraries.
- m1 (tests edges vs. CLAUDE.md): build side repaired (test->compile). Constitutional wording
  still open; see Remaining risk 2.
- m2 (Dockerfile ownership): repaired; root-owned, read-only application files, uid 10001.
- m3 (secrets/, *.tfvars, plan files): repaired.
- m4 (global *.xml.gz): repaired; scoped to datasets/raw/ and datasets/downloads/.
- m5 (unmanaged-jar name matching): accepted; see Remaining risk 3.
- m6 (paraphrased sbt output): repaired in repair-02.
- m6-a: closed. Human-run `sbt export` of resolved classpaths:
    hadoop/Runtime/fullClasspath:         scala-library-2.13.16.jar, scala3-library_3-3.3.7.jar
    sparkAnalytics/Compile/fullClasspath: scala-library-2.13.17.jar, scala3-library_3-3.3.7.jar
- m6-b: closed. Human-run `sbt check` shows the same output with no "No tests to run" lines; the
  agent's quoted output was not filtered.
- Q2 (empty tests/* directories): accepted; nothing committed (decision 6).
- Jar evidence under 3.3.7: packagejobs-human.log. hadoop jar bundles scala-library and
  scala3-library and no Spark/Hadoop/AWS classes; spark jar bundles scala3-library only.

## Phase 1 probe 7 (deferred from Phase 1)
Run 2026-11-12 in a fresh session via build-engineer (probe-07-report.md).
- Edit: appended `// probe-7 stop-hook test` to build.sbt, with no sbt run.
- Hook result: verify-tests-ran.sh blocked the stop, reporting 1 changed source file (build.sbt)
  and requiring `sbt check`.
- Restore: build.sbt byte-identical (7444 bytes, SHA-256
  ddf289607addf982896f3aaf8e3c42934c58e5ab883ae2db306de50e2b1e011f before and after).
  `sbt check` passed; the marker was updated only by markTestRun (11:19:38 -> 11:22:46).
- git diff cannot show identity for the untracked build.sbt; the checksum is the evidence.
- Result: PASS.

## Version record (observed)
Amazon Corretto 17.0.21; sbt runner script 2.0.12, project sbt 1.12.15; Scala 3.3.7; Spark 4.1.1;
Hadoop 3.4.2; uPickle 4.4.3; MUnit 1.3.6; logback 1.5.38; scalafmt 3.11.5; sbt-assembly 2.5.0;
sbt-native-packager 1.13.0; sbt-scalafmt 2.6.2; base image
amazoncorretto:17.0.21-al2023-headless (digest-pinned); Docker Desktop 4.55.0 (Engine 29.1.3);
Claude Code 2.1.322; WSL2 Ubuntu 26.04. Target platform: EMR emr-spark-8.1.0.

## Remaining risks
1. Version matching (carried): the Scala 3 patch must require a scala-library no newer than the
   cluster's (2.13.17 on emr-spark-8.1.0). Spark 4.1.x and Hadoop 3.4.x stay matched to
   emr-spark-8.1.0. This rule exists only in the Versions.scala comment and work orders until the
   next factory-engineer amendment records it in CLAUDE.md or docs/agents.md; every
   dependency-updater work order must state it.
2. CLAUDE.md says no project depends on services and that unlisted internal edges need
   ratification. The test-only tests project depends on all seven application projects
   (test->compile). Next factory-engineer amendment: add an explicit exemption for the tests project.
3. verifyHadoopClasspath matches libraries by organization and name. An unknown LLM client, a plain
   HTTP client calling an LLM API, or an oddly named unmanaged jar would pass (m5). The Phase 5
   review must check the entityResolution functions that hadoop calls.
4. The global *.xml.gz ignore rule was removed. Phase 3 must align .gitignore with the real
   dataset download paths (dataset-engineer defines them; build-engineer edits .gitignore).
5. The Hadoop job bundles scala-library 2.13.16, and MapReduce on an emr-spark-8.1.0 cluster is
   unproven. It needs the Phase 4 or Phase 12 bounded smoke test; the fallback is EMR 7.x for
   MapReduce only. Spark on Scala 3 is unofficial; spark-engineer must use explicit Encoders or
   StructType schemas (no TypeTag encoders).
6. Empty skeleton directories (module source roots, tests/*) are not tracked by Git. They appear
   when each owner adds its first file. sbt does not require them (sbt clean check passes).
7. With zero test sources, the marker records "tests passed" after zero tests. The marker is never
   test evidence; reports carry the observed sbt check output.


## Supplementary evidence files
Human-run deterministic output, recorded under README rule 2 and cited above:
sbt-check-human.log, packagejobs-human.log, probe-07-report.md (build-engineer probe report,
verbatim).

## Ratification statement
I, Uzair Azizuddin, reviewed the Phase 2 work order, both build-engineer reports, both
code-reviewer reports, the build files listed under Accepted, and the human-run evidence above.
I accept the Phase 2 build and repository skeleton with the human decisions and remaining risks
recorded in this file. After this ratification, project/Versions.scala passes to
dependency-updater.



## Addendum (2026-11-12, after commit 8d6c519): README-required fields
Added after the Phase 2 commit to meet docs/agent-runs/README.md. Append-only; no earlier text in
this file was changed, and no accepted artifact changed.

Owning agent: build-engineer. Reviewer: code-reviewer (read-only).
Human architect and ratifier: Uzair Azizuddin.

### Decision
ACCEPTED. Accepted commit: 8d6c5193e574282e0178552d0f33c77137fff91a.

### Supplementary evidence files
Human-run deterministic output, recorded under README rule 2 and cited above:
sbt-check-human.log, packagejobs-human.log, probe-07-report.md (build-engineer probe report,
verbatim).

### Record corrections
- commit.txt was first committed in a multi-line format. It was rewritten to the README format
  (the full hash on one line); the original remains in Git history.
- repair-01.md and repair-02.md received appended "findings and owners" and "rerun evidence"
  sections to meet the README's repair-record fields.

### Ratification statement
I, Uzair Azizuddin, reviewed the Phase 2 work order, both build-engineer reports, both
code-reviewer reports, the build files listed under Accepted, and the human-run evidence above.
I accept the Phase 2 build and repository skeleton at commit
8d6c5193e574282e0178552d0f33c77137fff91a, with the human decisions and remaining risks recorded
in this file. After this ratification, project/Versions.scala passes to dependency-updater.
