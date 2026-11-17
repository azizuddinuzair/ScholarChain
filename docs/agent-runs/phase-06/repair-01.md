# Phase 6 repair 01

Human architect: Uzair Azizuddin. Date: 2026-11-17.
Source: step 4 report (second rerun) and step 5 review (APPROVE, minors m1-m4,
open questions Q1-Q2). Lightweight mode: one repair round; the code-reviewer
checks only this repair's diff.

## Human rulings

H1. Different-suffix clusters are blocked. A merge cluster that contains two or
more DBLP names carrying DIFFERENT homonym suffix numbers (for example
"Bin Li 0006" and "Bin Li 0017", whatever the spelling of the base name) is not
merged. Status REJECTED_HOMONYM; its members stay separate researchers, as for
REJECTED_OVERSIZE. Clusters whose suffixed names all share ONE suffix number
(spelling variants such as "Chee Wei Tan 0001" / "Chee-Wei Tan 0001") still
merge. Reason: DBLP itself says different suffix numbers are different people;
the step 4 run found 145 such clusters, chained through a bare name.

H2. Conflicting ORCIDs block a merge (review Q1). A merge cluster whose members
carry two or more different validated ORCIDs is not merged. Status
REJECTED_ID_CONFLICT; members stay separate. Reason: Phase 5 gate, "exact ID
conflicts do not silently merge". Report the count.

Guard order: UNMERGED (size 1), REJECTED_OVERSIZE, REJECTED_CONFLICT,
REJECTED_ID_CONFLICT, REJECTED_HOMONYM, otherwise MERGED. Each status is counted.

H3. Label-propagation cap 20 -> 50 (domain-engineer, config only). If y2015-2026
still does not converge at 50, that is accepted and reported as a known
limitation (exit code 3 documented); do not raise it further. This config change
also gives the repaired run a new graph run ID.

## Review findings

- m1 (provenance of profile-derived IDs): CARRIED as a known limitation. It
  affects only researchers reached through the 9 ACCEPTED profile links.
- m2 (test gap): REPAIR. Add a CONFLICT-only pair and a REJECTED-only pair
  between names in separate clusters; assert both stay UNMERGED and assert the
  merge-graph edge count. Add fixture tests for H1 (different suffixes rejected,
  same suffix merged) and H2 (two ORCIDs rejected).
- m3 (tests write to /tmp): REPAIR, owner build-engineer. Forked Spark test JVMs
  (sparkAnalytics and tests) use -Djava.io.tmpdir=<repo>/target/test-tmp, and
  the directory is created before tests run. Spark's local dir follows
  java.io.tmpdir, so no test code change is needed.
- m4 (README): REPAIR. Call researcherDecisionsLlmAdjudicatedTreatedUnresolved a
  counter, not an invariant; state that every checkpointInterval-th iteration
  takes a reliable checkpoint instead of a local one.
- Q2 (Cut.track assumption): no change; recorded as reviewed.

## Repair steps (run strictly in order, foreground, accept-edits mode)

R-1 domain-engineer: H3 (config/scholarchain.conf and any config tests that
assert the old cap). sbt check at the end.

R-2 build-engineer: m3 (build.sbt / project/BuildPolicy.scala only). sbt check
at the end, with `show sparkAnalytics/Test/javaOptions` and
`show tests/Test/javaOptions` in the report.

R-3 spark-engineer: H1, H2, m2, m4 in modules/spark/** only, with tests. Run
sbt check. Then run the full pipeline on the real data, exactly as the step 4
second rerun did (--master local[2], SCHOLARCHAIN_SPARK_DRIVER_MEMORY=3g,
SPARK_LOCAL_DIRS=target/spark-local-p6r, SCHOLARCHAIN_SPARK_CHECKPOINT_DIR=
target/graph-checkpoints-p6r, nohup plus foreground waits, free -h every few
minutes, stop below 1 GiB available), writing to the default output root
target/graph (new run ID). Delete nothing. Report: the new graph run ID; merge
statuses with counts (including REJECTED_HOMONYM and REJECTED_ID_CONFLICT); the
cluster-size histogram; the homonym counters; LPA iterations and convergence per
window; top 10 by C_r and by PC_r; invariants (pass/fail); components and
communities per window; wall time; output path.

R-4 code-reviewer: read-only review of this repair's diff only (the R-1 to R-3
changes), against H1-H3 and m2-m4. APPROVE or REQUEST_CHANGES.

The orchestrator appends the R-1 to R-3 final reports to agent-report.md under a
heading "Repair 01", and the R-4 report to review-report.md under "Repair 01
review", with the Write or Edit tool. Then it stops.
