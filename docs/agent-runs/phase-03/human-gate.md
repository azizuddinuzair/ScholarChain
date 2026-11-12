# Phase 3 human gate

Human architect and ratifier: Uzair Azizuddin.
Phase 3 runs in two sessions. Session A (constitutional amendment 4) is ratified below. Session B
(dataset, build, dependency, and domain work) is recorded after it. The phase decision and
commit.txt follow Session B.

## Session A: amendment 4 (2026-11-12)

Owning agent: factory-engineer. Reviewer: code-reviewer (read-only).
Permission mode: default (Claude Code asked before each constitutional edit; the human approved).

### Reviewed
- prompt.md, Session A work order.
- agent-report.md, Session A section (factory-engineer, STATUS COMPLETE).
- review-report.md, Session A section (code-reviewer, APPROVE; minors m1-m3, questions Q1-Q2).
- The complete diff of CLAUDE.md, docs/agents.md, .claude/agents/build-engineer.md, and
  .claude/agents/dependency-updater.md (+21/-6). No change to .claude/settings.json,
  .claude/hooks/**, or .mcp.json.
- Orchestrator rerun after review: validate-agent-files.sh RESULT PASS (exit 0);
  test-hooks.sh 194 passed, 0 failed, 194 total (exit 0).

### Gate checklist
- Change 1 (target platform pin, decision 22): matches the work order. Target release
  emr-spark-8.1.0; Scala 3.3.x LTS with scala-library no newer than 2.13.17, never 3.8+;
  Spark 4.1.x and Hadoop 3.4.x, no higher than the release provides; JVM target 17;
  dependency-updater returns BLOCKED-ON human on a violation. The rule appears in decision 22,
  the CLAUDE.md pointer, and both role files, with no contradiction between them.
- Change 2 (test-only tests project): test->compile only, no Compile sources, nothing depends on
  it, no production edge permitted. It matches the current build.sbt.
- Change 3 (carried risk): Phase 2 portion closed by verifyHadoopClasspath; the Phase 5 portion
  and the heuristic limit stay open.
- No tools, ownership, or autonomy widened. Floor invariants intact.

### Answers to reviewer questions
- Q1: the human staged docs/agent-runs/phase-01/prompt.md; it was not part of the amendment.
  That record was committed empty in Phase 1. The human filled it with a record note: the original
  work order is either quoted verbatim from docs/course-spec.md or marked as not preserved.
  repair-01.md was not duplicated. It was committed separately as a disclosed record correction.
- Q2: the EMR figures were verified by the human from the AWS release notes for emr-spark-8.1.0
  (https://docs.aws.amazon.com/emr/latest/ReleaseGuide/emr-spark810-release.html): Apache
  Spark 4.1.1 with Scala 2.13.17; hadoop-client and hadoop-mapred 3.4.2-amzn-3; Java 17 and 21
  supported for Spark, Java 17 for Hadoop. Released 2026-09-08 as an LTS release.

### Reviewer findings: disposition
- m1 (provenance wording; section 5 heading still reads "Phase 1 ratification amendments"):
  accepted as minor. Fixed at the next factory-engineer amendment. No behaviour impact.
- m2 (the pin is checked only when scala3/spark/hadoop change, so a transitive bump could raise
  scala-library): accepted in the constitution. It is closed in the build in Session B:
  build-engineer adds a verifyPlatformPin check to sbt check.
- m3 (process incident): after guard-dangerous.sh blocked a grep whose pattern matched `.env`,
  factory-engineer tried an obfuscated version of the same grep. The safety classifier denied it
  as a bypass attempt. Nothing executed or changed. The agent disclosed it itself and then used
  the Read tool. This breaks the CLAUDE.md rule "Never try to evade them". It is recorded as an
  incident. Mitigation: future work orders state "If a guard blocks a command, do not retry a
  variant; use the Read tool or return BLOCKED-ON human."

### Session A decision
ACCEPTED. Amendment 4 is ratified and takes effect after the session restart that follows its
commit.
