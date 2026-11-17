# Phase 6 review report

Step 5 final report (code-reviewer), verbatim.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 6, Step 5 (code-reviewer, one round). I reviewed the full Phase 6 working-tree diff read-only: `build.sbt`, `project/BuildPolicy.scala`, `config/scholarchain.conf`, the `modules/core/**` changes, and all of `modules/spark/**`, including Step 4's `Cut.scala`, `IterationMemorySuite.scala` and the loop changes. I took the review conditions from the four human positions as given.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I used Read, Grep and Glob only. Read-only checks of the Step 4 evidence: `/home/rezas/ScholarChain/target/graph-run-p6b.log` and `/home/rezas/ScholarChain/target/p6b-report-query.log`.

TEST RESULTS: I ran no tests; I have no shell. The evidence I was given is Step 4's observed `sbt check`: exit 0, "Passed: Total 88" for sparkAnalytics (83 + 5 IterationMemorySuite), core 247, the other projects 62/183/119/95, verifyPlatformPin OK, markTestRun updated, `[success]` at 12:00:18. The report says no code changed after that run. Step 4's quoted tail cuts out the verifyHadoopClasspath line. A `[success]` of `check` is not possible without it, and no build file changed after Step 3b, whose tail shows it OK. The evidence supports the change.

VALIDATION RESULTS:

**Verdict: APPROVE.** No critical or major findings. There are four minor findings, grouped by owner below, and two open questions.

Checklist, in work-order order, each checked against the files:
- **Coauthor input.** Edges come only from J07 teams. `GraphInputs.scala` reads `HadoopOutputs.Teams` and no J06 or J08 path. `CoauthorGraphJob.scala:107-121` builds pairs inside each team row from the distinct, sorted researcher IDs, keeping only `x > researcherA`. The fixture puts malformed J06 and J08 decoys in place and reads with FAILFAST, so any read would fail (`GraphFixture.scala:593-600`). The real run shows `coauthorInput.J07MentionTeams = 111765` in the log.
- **No driver collection of graph tables.** Every `collect`, `first` and `limit` in `src/main` is one of: an aggregate, a `limit` set by config (topK, 2×randomPairs, sampleSize), bounded path or hop rows, or 5 or 10 report notes.
- **Merges.** Merge edges come only from effective outcome ACCEPTED, with LLM_ADJUDICATED mapped to UNRESOLVED (`IdentityJob.scala:59-60, 260-262`). Guard order is UNMERGED, then OVERSIZE (`> cap`), then CONFLICT inside the cluster, then MERGED (`IdentityJob.scala:320-324`). Internal REJECTED pairs are counted. Fixture tests cover UNRESOLVED, the LLM path, CONFLICT and oversize.
- **Pairs.** Self-pairs (C(k,2) per researcher per work) are counted and dropped. Pairs are in canonical order. `jointPublicationCount` is the row count, and an invariant checks that against distinct (edge, work) pairs.
- **Metric definitions** (P/C/T/A/M/W, max-team IDs with cap and full count, PC as exact integer arithmetic, coreness by h-index starting at degree) match the work order. W_r vs T_r is an invariant per window, as human position 1 says.
- **Windows.** The `inWindow` rule is [start, end]. A null year matches no window, including all-years, and yearless works are counted.
- **Tie-breaks** are deterministic everywhere: `min(struct(-total, label))`, smallest-ID parent, `row_number` with a total ordering, `sort_array` over structs that include the ID. `DeterminismSuite` compares all 21 tables.
- **Label-propagation self-vote** (human position 2). It is correct: a pair ties at w against w, so both take the smaller ID, and it is checked by hand in `AlgorithmsSuite` and `CommunitySuite`. It is deterministic (smallest label wins ties). It is documented in `LabelPropagation.scala:30-51`, `README.md:254-260`, and the manifest parameter `communityAlgorithm`.
- **Iteration caps and checkpoints.** Every loop takes a local cut each iteration and a reliable checkpoint every `checkpointInterval`-th iteration. Non-convergence is an invariant, the main program exits 3, and tests cover the capped case. `Cut.release` is correct: each loop releases a cut only after the next one is eagerly materialized, and callers materialize results before releasing.
- **Gold labels.** No `evaluation/**` or gold-label reads. The config loader rejects such paths (`ConfigLoader.scala:560-567`).
- **Classpath.** No LLM, AWS or HTTP client on sparkAnalytics: `Dependencies.sparkAnalytics` is the Provided Spark jars plus munit, and the file is unmodified. Build changes are limited to Step 2.
- **Build-file review (law 6).** `BuildPolicy.sparkRunSettings` only forks the JVM, reads one validated env var, and puts the Provided jars on the run classpath. No process execution beyond sbt's own fork, no network, no writes. Test code: see m3.
- **Hardcoded values.** None found beyond report formats (example counts, size buckets).
- **Reported numbers match the logs.** I checked the merge statuses, the homonym counters (919/95/0/0/84/145/225), per-window edges, self-pairs, components, the LPA failure series, support rows 745,266, BFS visited 821,466, the distance arithmetic (sum 3,618,196; unreached 34,252; mean 7.018; p90 10) and the quantiles.

Findings, all owned by **spark-engineer**:

- **m1 (minor). Provenance is incomplete or mislabelled.**
  - Where: `GraphColumns.scala:19-33`, used by `IdentityJob.scala:611-613` and every derived table.
  - Failing input: fixture researcher A1. Its ID `orcid:0000-0002-1825-0097` and its institution come from the ORCID profile (snapshot 2026-10-13). Its provenance is a single source `{dataset: DBLP, sourceRecordId: "orcid:0000-…", snapshot: 2026-11-01}`. The ORCID dataset and snapshot are missing, and a non-DBLP key is labelled DBLP.
  - Impact: partly breaks the CLAUDE.md provenance law. Phase 7 and 8 evidence cannot cite the external source from the node.
- **m2 (minor). A test gap: CONFLICT used as a merge edge would go unnoticed.**
  - Where: `IdentityJob.scala:260-262`.
  - Failing input: change the filter to `col("outcome").isin(Accepted, Conflict)`. Every suite still passes. The fixture's only CONFLICT pair (X/X2) already sits inside an ACCEPTED cluster, and no test asserts `mergeGraphEdges`.
  - Impact on real data: a CONFLICT link between two clusters that could each merge would join them and reject both as REJECTED_CONFLICT. The counters would be wrong and nobody would notice.
  - (REJECTED used as an edge is caught, but only by accident, through the identityConfidence 0.95 assertion at `IdentitySuite.scala:47`.)
  - Fix: add a CONFLICT-only pair and a REJECTED-only pair between names in separate clusters, and assert UNMERGED and the edge count.
- **m3 (minor, law 6). Test code writes outside build output and never cleans up.**
  - Where: `SparkTestSession.scala:18`, `FixtureRun.scala:11`, `DeterminismSuite.scala:29`, and `SettingsAndGuardSuite.scala:55,81,94,113` call `Files.createTempDirectory`, which uses `java.io.tmpdir` (`/tmp`, a 4.9 GB RAM-backed disk on this host). Spark's local dir also defaults to `/tmp`.
  - Failing input: every `sbt check` leaves fixture outputs and checkpoints in `/tmp`.
  - Impact: these build up in the same RAM-backed `/tmp` that filled up in incident I3.
  - Alternative owner: build-engineer could instead set `-Djava.io.tmpdir` under `target/` in `sparkTestSettings`.
- **m4 (minor). The README does not match the code in two places.**
  - `README.md:155-157` lists `researcherDecisionsLlmAdjudicatedTreatedUnresolved` as an invariant. It is a counter (`IdentityJob.scala:204-207`).
  - `README.md:54` says every iteration takes a local checkpoint. On every interval-th iteration `Cut.step` takes a reliable checkpoint instead (`Cut.scala:36-38`).

Carried as accepted (human position 3): the fact lists reuse `representativeWorkCap`.

Open questions (not verified, so not findings):
- **Q1.** Nothing stops a MERGED cluster whose names carry two different valid ORCIDs; it just falls back to an `sc:` ID. How many there are in the real run is unknown, and no counter reports it.
- **Q2.** `Cut.track` assumes nothing else becomes persisted during a cut. If a lazily persisted DataFrame were first materialized inside a cut, a later `release()` would unpersist it. I found no code path where this happens: the inputs are materialized by `checkInputCounts`, and ComponentsJob's caches are materialized before the next cut.

ASSUMPTIONS:
- The work order names HEAD 2d08579, but the session's git status shows 386002e as the latest commit, a Phase 5 record-only commit. I reviewed the working tree as given.
- I attributed files to steps from the step reports, since I cannot run git diff. Ownership is consistent: core and config belong to domain-engineer, `build.sbt` and BuildPolicy to build-engineer, `modules/spark` to spark-engineer, and `docs/agent-runs/phase-06/` to the human. I found no ownership violation.

RISKS:
- **Different-suffix merges.** 145 MERGED clusters join different DBLP homonym numbers through a bare name (for example "Bin Li | Bin Li 0006 | Bin Li 0017 | Bin Li 0102"). This is over-merging by DBLP's own judgement. It is allowed by the work order and not hidden (the names are listed and counted), but it needs a human decision.
- **LPA non-convergence.** Label propagation for y2015-2026 hit its cap of 20, so the run exits 3. Accepting that, or raising the cap through domain-engineer, is a human decision.
- **Run ID ignores code.** The graph run ID and output path exclude the code version, and `--code-version` is free text. The Step 4 runs before and after the `Cut` change share `sc:run:560138e5…`.
- **Gate record disagrees with position 1.** The R1 text in `human-gate.md` says the J08 counter is a "hard invariant", which contradicts human position 1. The human should reconcile the gate record.
- **Disk.** Reliable checkpoints of 2.3 GB remain under `target/`.

MANUAL ACTION REQUIRED:
- Human: decide on the 145 different-suffix clusters and the LPA cap, and reconcile R1 in `docs/agent-runs/phase-06/human-gate.md` with position 1.
- Human: decide whether m1 to m4 are repaired or carried to the known limitations.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator writes `docs/agent-runs/phase-06/agent-report.md` and `docs/agent-runs/phase-06/review-report.md`. Then the human gate: the homonym and LPA decisions, then the minors.

## Repair 01 review

Step R-4 final report (code-reviewer), verbatim.

**Verdict: APPROVE.** The repair meets H1, H2, H3, m2, m3 and m4. I found no critical or major problems and no ownership violations. There is one minor finding, a test gap for spark-engineer.

**Finding m-R1 (minor, owner spark-engineer): one of the three ORCID sources behind the H2 guard is never tested.**
- **Where:** `/home/rezas/ScholarChain/modules/spark/src/main/scala/scholarchain/spark/IdentityJob.scala:327-332`, the ORCIDs that come from accepted links to non-DBLP mentions.
- **Why nothing catches it:**
  - The shared fixture's only non-DBLP mention has no ORCID (`GraphFixture.scala:299`, `AuthorMention(openAlexMention, 0, "Cy Two", "cy two", None, ...)`; the fifth field is `orcid`).
  - The new `MergeGuardSuite` fixture adds no non-DBLP mentions at all.
  - So deleting that source, or reading the wrong column, would leave every test passing.
- **Failing input:** take a cluster {"Ida Id" with ORCID OA, "I. Id"} where "I. Id" has an accepted link to an OpenAlex mention carrying ORCID OB, instead of to a profile. With that source missing, the cluster is MERGED with two ORCIDs, not REJECTED_ID_CONFLICT.
- **Impact:** limited. The `mergedResearchersHaveAtMostOneOrcid` invariant (lines 700-710) checks the full set of IDs, so a real run would fail loudly rather than over-merge silently. The gap is in the tests, not in the output.
- **Fix:** add one `MergeGuardSuite` case where the second ORCID arrives through an accepted link to a non-DBLP mention.

**Checks against the rulings**
- **H1 (different suffix numbers):**
  - The guard counts distinct suffix numbers over the cluster's names and ignores the base-name spelling (lines 394-398). The guard order is correct (lines 78-84).
  - Tests cover: different numbers rejected (Hal Hom), one number in two spellings plus the bare name merged (Sam Su), and the first matching guard deciding (the `mergeGuard` order test, and Oz Ode rejected as homonym at cap 4).
  - On the real data, the old "merged clusters with different numbers" count of 145 is now 0, and its invariant passes.
- **H2 (conflicting ORCIDs):**
  - The per-name ORCID table uses the same three sources as the researcher's external IDs. Profile and non-DBLP-mention links are now computed per mention, before the guards, and use the effective (LLM-mapped) outcome.
  - Tests cover: mention ORCID plus profile ORCID rejected, one ORCID on two names merged, and ID conflict ahead of homonym in the guard order.
  - Real data: 73 REJECTED_ID_CONFLICT clusters, and the new at-most-one-ORCID invariant passes.
- **H3 (LPA cap 50):** `config/scholarchain.conf:284` is 50, and `ConfigLoaderSuite.scala:211` asserts it. The run ID changed from `560138e5…` to `e45b5aee…`. The 2015–2026 window converged after 22 iterations.
- **m2 (test gap):** The new CONFLICT-only pair (Cal Co / Cal Coe) and REJECTED-only pair (Rex Re / Rex Ree) both stay UNMERGED. The merge-graph edge count is asserted: 13 in `MergeGuardSuite`, 6 in `IdentitySuite`. Treating CONFLICT or REJECTED as a merge link would break those assertions.
- **m3 (temp files):**
  - `project/BuildPolicy.scala:111-130` creates `<repo>/target/test-tmp` and passes it as `-Djava.io.tmpdir` to the forked test JVMs of sparkAnalytics and tests.
  - Build-file safety (law 6): it only creates that directory inside build output. No process execution, network access, credentials, or writes to protected paths.
- **m4 (README):** `README.md:54-56` now describes the checkpointing correctly, and lines 171-172 call `researcherDecisionsLlmAdjudicatedTreatedUnresolved` a counter.
- **Core change:**
  - Both new statuses are added to the enum, and the guard order is documented (`Graph.scala:21-48`).
  - The validator treats them like the other rejected statuses (`Validators.scala:210-211`). The mention-resolution rule (`Validators.scala:1217-1222`) covers them unchanged.
  - Wire fixtures and tests are added.
- **Ownership:** each file was changed by its owner: config and core by domain-engineer, `BuildPolicy.scala` by build-engineer, `modules/spark/**` by spark-engineer.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 6 repair 01, step R-4: read-only review of the repair diff only (R-1 config, R-2 BuildPolicy.scala, the routed domain-engineer core MergeStatus change, the R-3 spark change) against H1-H3 and m2-m4; APPROVE or REQUEST_CHANGES.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only). Read: IdentityJob.scala, MergeGuardSuite.scala, BuildPolicy.scala, parts of GraphFixture.scala. Grep: config/scholarchain.conf, ConfigLoaderSuite.scala, core Graph.scala, Validators.scala, SchemaVersions.scala, WireSuite.scala, GraphContractsSuite.scala, TestData.scala, the two new wire fixtures, IdentitySuite.scala, SettingsAndGuardSuite.scala, README.md, and the logs target/sbt-check-p6r-{R1,R2,R3core,R3,R3b}.log and target/graph-run-p6r.log.
TEST RESULTS: I ran no tests. Evidence given, checked against the logs:
- target/sbt-check-p6r-R3b.log, the final sbt check after all code changes: core 250, sparkAnalytics 97, tests 95, plus 119/62/183, all passed. verifyHadoopClasspath OK, verifyPlatformPin OK, markTestRun updated, [success] at 3:27:39 PM.
- R1, R2 and R3core logs: [success] with all suites passing.
- R3.log is the reported first failed check (the SettingsAndGuardSuite cap-4 test), later superseded by R3b.
- The evidence supports the change.
VALIDATION RESULTS:
Verdict: APPROVE. No critical or major findings.
Real-run evidence (target/graph-run-p6r.log): run sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11; merge clusters MERGED 1852, REJECTED_CONFLICT 52, REJECTED_ID_CONFLICT 73, REJECTED_HOMONYM 100, REJECTED_OVERSIZE 1, UNMERGED 160942; 50 invariants PASS, 0 FAIL; communitiesConverged.y2015-2026 PASS after 22 iterations (cap 50); [success] at 3:48:35 PM.
H1, H2, H3, m2, m3, m4: met (details above).
Ownership: no violations. Law 6 (BuildPolicy.scala and new test code): no process execution, network, credentials, or writes outside target/.
Findings by owner:
- spark-engineer:
  - m-R1 (minor): the H2 ORCID source from accepted links to non-DBLP mentions (/home/rezas/ScholarChain/modules/spark/src/main/scala/scholarchain/spark/IdentityJob.scala:327-332) is not exercised by any test. The fixture's only non-DBLP mention has orcid None (/home/rezas/ScholarChain/modules/spark/src/test/scala/scholarchain/spark/GraphFixture.scala:299), and MergeGuardFixture adds none. Failing input: "Ida Id" [OA] linked to "I. Id", which is linked to an OpenAlex mention carrying OB; with that source removed it MERGES and all tests pass. Impact: limited, because the mergedResearchersHaveAtMostOneOrcid invariant would fail a real run. Fix: add one MergeGuardSuite case.
- domain-engineer: none.
- build-engineer: none.
ASSUMPTIONS:
- I attributed files to steps from the pasted reports; I cannot run git diff.
- I accepted domain-engineer's decision to keep canonical-researcher-v3 and mention-resolution-v1 unchanged, because both are uncommitted Phase 6 schemas.
- Working-tree changes outside this repair (for example docs/agent-runs/phase-01/human-gate.md) are outside this review's scope and were not reviewed.
RISKS:
- If the human treats the Phase 6 step 1 schemas as frozen, the new enum values need a schema-version bump (domain-engineer).
- The guard order is enforced only in spark code and spark tests; core documents it but cannot check it.
- Carried from the R-3 report: rejected clusters leave common bare names as single researchers, and several of them rank high by PC_r. m1 provenance is still a carried limitation, and the run ID still ignores the code version.
MANUAL ACTION REQUIRED: Human: decide whether m-R1 is repaired now or carried as a known limitation.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator appends this report to docs/agent-runs/phase-06/review-report.md under "Repair 01 review", then stops for the human gate.
```
