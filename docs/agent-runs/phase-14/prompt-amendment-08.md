# Phase 14 pre-flight work order: constitutional amendment 8 (Hadoop target release)

Human architect: Uzair Azizuddin. Date: 2026-11-24. Source: human-run read-only checks 2026-11-23 21:57 (us-east-2):
emr-spark-8.1.0 has no Hadoop application (only AmazonCloudWatchAgent 1.300034.0, JupyterEnterpriseGateway 2.6.0,
Livy 0.9.0, Spark 4.1.1); emr-7.14.0 provides Hadoop 3.4.2 and Spark 3.5.8 (emr-7.13.0: Hadoop 3.4.2; emr-7.12.0:
Hadoop 3.4.1). Decision 22 (amendment 4) says changing the target EMR release is a human decision recorded by a
ratified amendment. Constitutional change: factory-engineer prepares, code-reviewer reviews read-only, the human
ratifies, effective after restart. Cost: $0.

## Orchestrator procedure
Step 1 factory-engineer, then step 2 code-reviewer, one at a time; paste this work order (and the full step 1 report
into step 2). Append both reports to docs/agent-runs/phase-14/agent-report.md and review-report.md under
"# Amendment 8" with the Edit tool, never overwriting existing content. Then stop for ratification.

## Step 1: factory-engineer
Territory: docs/agents.md, and CLAUDE.md only if it names the target EMR release.
1. Amend decision 22: the target runtime becomes two releases: Hadoop MapReduce jobs on emr-7.14.0 (Hadoop 3.4.2,
   Java 17), Spark on emr-spark-8.1.0 (Spark 4.1.1, Spark-provided scala-library, Java 17). Keep the Scala rule
   (3.3.x LTS, scala-library no newer than the Spark release provides, never Scala 3.8+). The hadoop version in
   project/Versions.scala must match 3.4.x and not exceed 3.4.2; spark must match 4.1.x and not exceed 4.1.1. Record the
   evidence above with its date and that the original assumption (Hadoop in emr-spark-8.1.0) was wrong.
2. Record amendment 8 in section 5. No ownership change.
3. Report the current hadoop and spark values in project/Versions.scala (read only) and whether they satisfy the
   amended rule; if not, say so (dependency-updater would act; not in this session).
4. Validation: validate-agent-files.sh, JSON parse of settings, test-hooks.sh; observed output.
Done when: validation passes.

## Step 2: code-reviewer (one round, read-only)
The amended decision matches the evidence; no other rule changed; no owner changed; the Versions.scala claim is
correct. APPROVE or REQUEST_CHANGES with file:line.
