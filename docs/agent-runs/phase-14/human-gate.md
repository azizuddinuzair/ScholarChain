# Phase 14 human gate: Apply and deploy through human approval

Date: 2026-11-24. Human architect and ratifier: Uzair Azizuddin. Status: IN PROGRESS (pre-flight; nothing applied).

## Pre-flight step 0: DBLP slices (dataset-engineer; code-reviewer)
- The first run was BLOCKED-ON human because the work order allowed no script other than check.sh (a work-order error
  by the human architect). repair-01.md authorized exactly the slice, test and validator scripts.
- Repair step A: 10000 and 50000 slices built from the cached prefix (R2 not needed), exact counts by grep -c, well
  formed, byte-identical rerun, manifest validator passes, 14/14 fixture tests (one faulty test rewritten, judged sound
  by the reviewer). Step B: APPROVE with minors m1-m3 (dataset-engineer), carried.
- Ruling 2026-11-24 01:10: slice composition accepted for the window (10000 slice 99.5% incollection; 50000 slice 3
  articles and 472 inproceedings, because the first records in file order are encyclopedia entries). The EMR runs prove
  distributed execution, counters and timings at two sizes; the demo graph in Neptune comes from the Phase 7 load files.
  Recorded as a limitation.
- Incidents: off-list read-only commands in both agent runs (disclosed); the orchestrator first launched step B with a
  file reference instead of the pasted reports, stopped it before it reported, and relaunched it correctly.

## Pre-flight amendment 8: Hadoop target release (factory-engineer; code-reviewer APPROVE with minors)
- Evidence (human-run, 2026-11-23 21:57, us-east-2): emr-spark-8.1.0 has no Hadoop application; emr-7.14.0 provides
  Hadoop 3.4.2. Decision 22 now names two releases: Hadoop MapReduce on emr-7.14.0 (Hadoop 3.4.2, Java 17) and Spark on
  emr-spark-8.1.0 (Spark 4.1.1, Java 17); CLAUDE.md "Target platform" updated; no owner, hook or permission changed.
- Validation: validate-agent-files.sh PASS; settings.json and .mcp.json parse; test-hooks.sh 392/392.
- Pins in project/Versions.scala already satisfy the amended rule (spark 4.1.1, hadoop 3.4.2, scala3 3.3.7).
- Carried minors: m1 stale Versions.scala comment (dependency-updater); m2 dependency-updater role file says "the
  target EMR release" (factory-engineer, later amendment). Incident: the guard blocked one read-only grep whose pattern
  contained a blocked phrase; no workaround (Read tool used).
- Open check scheduled in the pre-flight repairs: the Scala 3 Hadoop job jar must bundle its Scala libraries and load
  them first on emr-7.14.0.

### Amendment 8 ratification
I, Uzair Azizuddin, reviewed the amendment 8 work order, the factory-engineer report, the code-reviewer review and the
validation output. I ratify amendment 8 at the commit recorded on the next line. It takes effect after a Claude Code
restart.
Amendment 8 commit: c227a3f43655d9cdf700aa8584a2cb4abd5b1694
