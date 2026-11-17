# Phase 6 human gate: temporal coauthorship graph and Spark analytics

Date: 2026-11-17. Human architect and ratifier: Uzair Azizuddin.
Mode: LIGHTWEIGHT (human decision 2026-11-16, deadline-driven: one review round, plain tests,
test-engineer deferred to Phase 11).
Owning agents: domain-engineer (step 1, R-1 and the routed R-3 core change: core contracts, stable IDs,
config), build-engineer (step 2, R-2: local Spark run wiring, test tmpdir), spark-engineer (steps 3a, 3b,
4, R-3: modules/spark/**).
Reviewer: code-reviewer (read-only; step 5 APPROVE with minors m1-m4; repair-01 review R-4 APPROVE with
minor m-R1).
Constitutional files changed: none.
Status: ACCEPTED.

## 1. Starting state
- Phase 5 accepted at 5d61c87e50710c8544d8cab1d18e88da098b713a; fresh-clone sbt check passed
  2026-11-16 16:07 CST (548 s).
- ER input: sc:run:21ef5c6dda683d90b9d0b74aa613c47f19a3db02aba4e9c258020c6ff27ac099 (step 6a; er-v1,
  er-rules-2, match-decision-v4, 4,988,001 decisions, 0 LLM calls). Hadoop input:
  sc:run:7288987e64eabd36a07f251794f939f494a3f96f28513443304aafcac87c59e8 (read from the ER manifest).
  Both local under target/, not committed.
- Carried Phase 5 ruling: LLM adjudication evaluated, not applied; UNRESOLVED, REJECTED and CONFLICT
  decisions never merge researchers.

## 2. What was reviewed
- prompt.md, revised before the run after assistant review (coauthor input named; maxMergeClusterSize 25
  with its reason; step 3 split into 3a/3b; windows cut to 4; temporal deltas limited to the top 1,000).
  The human added the homonym-suffix report item and the 1900 open window start.
- Step 1, 2, 3a, 3b and 4 reports (agent-report.md). Step 4 was delegated three times; only the third
  produced a final report.
- Step 5 review, APPROVE (review-report.md).
- repair-01.md and its R-1, R-2, R-3 (blocked attempt and rerun) and routed domain-engineer reports
  (agent-report.md, "Repair 01"); the R-4 review (review-report.md, "Repair 01 review").
- Human-run evidence: free -h, df and du readings, the Windows System event log (ids 41, 1001, 6008),
  git fsck after the crash, backup archives.

## 3. Human rulings during the run
- R1 (2026-11-16, after step 1), coauthor input. Step 1 found the work order's J06/J08 labels swapped:
  J06 is MatchCandidate (about 4.96M ER blocking candidates); J08 is MentionPairCandidate (745,495 rows,
  the exact pair expansion of the 111,765 J07 teams). Ruling as it reached the agents: "J07 teams only"
  (expand J07 MentionTeam records; J06 and J08 both off-limits). A longer draft asking for a code
  invariant against the J08 counter was not pasted. Instead, step 5 human position 1 records that the
  J08 check is satisfied by step 1's evidence (0 unexpanded, 0 oversize teams) plus the W_r = T_r
  invariant, which passes in every window.
- R2 (2026-11-16, about 23:17, before step 3b): (a) Spark local and checkpoint directories under
  target/, never /tmp; (b) the homonym-suffix count split into same-number and different-number links
  and clusters. A drafted local[4]/6g line did not reach the agents. Actual settings: step 4 first run
  used the build default (4g); rerun 1 local[4], 4g; rerun 2 and R-3 local[2], 3g, per the human's
  rerun messages.
- R3 (routing deviation, decided in prompt.md): docs/agents.md section 7 lists test-engineer
  known-graph cases for Phase 6. In lightweight mode spark-engineer owns them as module tests, and
  test-engineer cases are deferred to Phase 11. Not a constitutional change.
- R4 (before step 5): four human positions for the review: coauthor input J07 only; the LPA self-vote
  accepted as a documented deviation; fact lists reusing representativeWorkCap accepted as a minor; the
  step 3a sed incident already recorded.
- R5 (2026-11-17, repair-01.md): H1 clusters with different DBLP homonym numbers become
  REJECTED_HOMONYM; H2 clusters with two or more validated ORCIDs become REJECTED_ID_CONFLICT; H3 LPA
  cap 20 -> 50; m2, m3 and m4 repaired; m1 carried; Q2 recorded as reviewed.

## 4. Manual changes (disclosure)
- No human edits to any agent-owned file (source, tests, config, build).
- 2026-11-16, about 23:10: the human deleted the step 3a trial output (scratchpad graph-sample 665 MB
  and graph-ckpt 2.9 GB in the RAM-backed /tmp; under target/: graph-sample-3a, -3a-2, -3a-3,
  graph-checkpoints-3a, spark-local-3a). No agent was authorized to delete anything.
- 2026-11-17, after the host crash: the human capped WSL memory in C:\Users\rezas\.wslconfig
  (memory=8GB, swap=8GB; previously WSL had 9.7 GiB of 15.2 GB host RAM) and restarted WSL, set Windows
  sleep to Never, and backed up the uncommitted Phase 6 files to C:\Users\Public\scholarchain-backups.
- 2026-11-17: a separate human commit added accepted-commit hash addenda to the Phase 3 and 4 gates and
  the missing ratification statement to the Phase 5 gate.

## 5. Process incidents
- I1 edit rule: in step 3a spark-engineer removed one unused import from its own BreadthJob.scala with
  sed -i instead of the Edit tool. Reported by the agent, content verified, sbt check passed. No repair.
- I2 guard held: guard-dangerous.sh blocked rm -rf of the agent's two scratchpad directories; the agent
  stopped without a workaround.
- I3 resource pause: the orchestrator paused before step 3b because /tmp (4.9 GB tmpfs) was 87% full,
  3.5 GB of it trial output. Resolved by the human deletion in section 4.
- I4 step 4 first run died at about 00:56 right after writing community-link (job 6). No hs_err file,
  440 MB of shuffle files left behind, disk not full: a probable kernel OOM kill under uncapped WSL
  memory (unconfirmed; dmesg lost). The run had been started as background work and the agent was not
  woken; the human found it about 10 hours later.
- I5 host crash 2026-11-17: Windows bugcheck 0x10E (VIDEO_MEMORY_MANAGEMENT_INTERNAL, graphics driver)
  during the step 4 rerun. Event log: unexpected shutdown recorded at 11:08:31, bugcheck logged at
  11:26:25. WSL timestamps show that rerun completed at 11:25:30 (exit 3, LPA cap) and WSL rebooted at
  11:32:19. Likely host memory pressure. git fsck was clean afterwards. Mitigations: WSL memory cap,
  local[2], 3g driver, memory readings during runs.
- I6 defect found by the step 4 rerun: every iterative loop kept each iteration's local checkpoint in
  memory. Fixed with Cut.scala and IterationMemorySuite (mutation-checked).
- I7 routed block: R-3 first returned BLOCKED-ON domain-engineer, because the two new merge statuses had
  to exist in the core MergeStatus enum. Routed, fixed (core 250 tests), R-3 rerun.
- Factory evidence: step 1's contract check caught the work order's J06/J08 swap; the guard held; R-3
  refused to edit core outside its territory; mutation runs show the new tests fail on the old behaviour.

## 6. Run results (accepted run)
- Graph run sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11, configHash
  sha256:11f2aba91fe6b876d384e2db5074414be33b49c33ab136f99289ca07b7dabe17, at target/graph/run=e45b5aee.../
  (942 MB: 21 tables, 4 load manifests, run manifest). local[2], 3g driver, wall time 652.7 s. Lowest
  available memory observed 1.7 GiB (no reading in the last 5 minutes). Invariants: 50 PASS, 0 FAIL.
- Coauthor input: J07 mention-team-v1, 111,765 rows; J06 and J08 not read. W_r = T_r in every window.
- Merge statuses (clusters / names / mentions): UNMERGED 160,942 / 160,942 / 350,003; MERGED 1,852 /
  3,786 / 21,074; REJECTED_OVERSIZE 1 / 27 / 117; REJECTED_CONFLICT 52 / 209 / 1,808;
  REJECTED_ID_CONFLICT 73 / 296 / 2,524; REJECTED_HOMONYM 100 / 391 / 3,242. Researchers 163,717.
- Cluster sizes (names): 1: 160,942; 2: 1,824; 3-5: 217; 6-10: 32; 11-25: 4; 26-100: 1; above 100: 0.
  The cap of 25 affected one cluster (27 names, "W. F. Wang", 117 mentions).
- Homonym counters: same-number links 919 (95 name pairs), merged same-number clusters 74;
  different-number merged clusters 0 (145 before H1).
- Per window (researchers / works / coauthor edges / self-pairs dropped): all-years 163,717 / 111,765 /
  547,035 / 41; 1900-2004 22,060 / 13,755 / 46,790 / 2; 2005-2014 72,428 / 48,265 / 169,556 / 11;
  2015-2026 94,088 / 49,742 / 347,805 / 28. AUTHORED 378,768.
- Components (count / largest fraction / singletons): all-years 19,127 / 0.700 / 8,150; 1900-2004
  4,475 / 0.413 / 1,648; 2005-2014 13,714 / 0.480 / 5,540; 2015-2026 8,810 / 0.698 / 2,852.
- Communities (count; size p50/p90/p99/max): all-years 38,304; 3/8/31/239. 1900-2004 6,717;
  2/6/17.8/113. 2005-2014 21,315; 2/6/20/124. 2015-2026 19,198; 3/9/33/338. LPA converged in every window
  (15 / 9 / 12 / 22 iterations, cap 50).
- Top 10 by distinct coauthors (all-years): Adriano Camps 451, Yann Kerr 337, Irena Hajnsek 311, Maarten
  de Rijke 297, Dara Entekhabi 281, Nazzareno Pierdicca 271, Jean-Pierre Wigneron 260, Joel T. Johnson
  255, Lorenzo Bruzzone 253, Jiancheng Shi 0001 251.
- Top 10 by participation coefficient (all-years): Eric Pottier, Li Zhang, Jocelyn Chanussot, Jiancheng
  Shi 0001, Wei Wang, Jing Li, Merouane Debbah, Carlos Lopez-Martinez, Jing Wang, Ying Zhang. Five are
  bare common names whose clusters were rejected (see section 8).
- Benchmark paths: 14 connected, 6 not connected within depth 6. Distance estimate and temporal trend
  figures for the pre-repair run (sc:run:560138e5...) are in agent-report.md; the accepted run's figures
  are in its graph-run-manifest.json.
- Final sbt check (R-3 rerun, 2026-11-17 15:27): hadoop 95, sparkAnalytics 97, tests 119,
  entityResolutionLlm 62, entityResolution 183, core 250 (806 tests); verifyHadoopClasspath OK,
  verifyPlatformPin OK.

## 7. Decisions taken at the gate
- maxMergeClusterSize stays 25: one cluster exceeds it, and 11-25 holds only 4 clusters.
- Different-suffix clusters blocked (H1); verified 0 remain merged. ORCID-conflict clusters blocked (H2).
- LPA cap stays 50; every window converges.
- m1 carried. m-R1 carried: the run invariant mergedResearchersHaveAtMostOneOrcid would fail the run.
- No schema-version bump for the two new MergeStatus values: accepted, because canonical-researcher-v3 and
  mention-resolution-v1 were introduced in this phase and never committed before it.
- Test temp files from other projects (er-cache*, snappy-*) in /tmp: carried; the human cleans /tmp by
  hand; extending the tmpdir setting is deferred.
- Bare common names: carried. Phase 9 answers must surface identity uncertainty for researchers whose
  merge cluster was rejected (mergeStatus and identityStatus are on the researcher node).
- Accepted run: sc:run:e45b5aee...; Phase 7 reads target/graph/run=e45b5aee.../. Superseded run outputs
  and checkpoints under target/ are deleted after this gate (never committed).

## 8. Known limitations carried to the final report
- No bounded EMR Spark run yet; deferred to the AWS window.
- No betweenness; the bridge measure is participation coefficient plus cross-community degree, which
  depends on LPA communities and is not path-based.
- LPA self-vote deviation; community IDs not aligned across windows.
- Distance estimate from 32 sampled sources, truncated at depth 12 (mean and p90 are lower bounds).
- Topic coverage 0 and institution coverage 1 researcher (only ACCEPTED links carry enrichment).
- Bare common DBLP names stay one researcher each; their metrics, notably PC rankings, likely mix people.
- REJECTED_ID_CONFLICT depends on ORCID quality; one wrong ORCID blocks a correct merge.
- Provenance of profile-derived IDs labelled DBLP (m1); no test for an ORCID via a non-DBLP link (m-R1).
- Graph run ID excludes the code version.
- Works with no year are excluded from every window (0 in this run).
- A fresh clone cannot rerun the real-data run without the local target/ Hadoop and ER outputs; the
  committed fixtures do reproduce.
- test-engineer known-graph and end-to-end cases deferred to Phase 11.

## Phase decision
ACCEPTED.

The fresh-clone verification, the ratification statement and the accepted commit hash are appended
after the phase commit (the hash is also in commit.txt).
]633;E;echo;a9ce2f05-a19f-4297-8941-160ef19fdfd6]633;C
## Fresh-clone verification (2026-11-17)
Fresh clone of commit 50e8606a1d76c8d24221129823c8e608b9fa4246, sbt -batch check; observed lines:

    [success] Total time: 5 s, completed Nov 17, 2026, 5:04:35 PM
    [success] Total time: 0 s, completed Nov 17, 2026, 5:04:35 PM
    [success] Total time: 39 s, completed Nov 17, 2026, 5:05:14 PM
    [success] Total time: 5 s, completed Nov 17, 2026, 5:05:19 PM
    [info] verifyPlatformPin: OK (27 classpaths; Versions.scala3 3.3.7 is a 3.3.x patch; scala3-library_3 3.3.7; scala-library <= 2.13.17 on cluster-facing classpaths; Spark 4.1.x <= 4.1.1; Hadoop 3.4.x <= 3.4.2)
    [success] Total time: 0 s, completed Nov 17, 2026, 5:05:19 PM
    [info] Passed: Total 95, Failed 0, Errors 0, Passed 95
    [info] Passed: Total 97, Failed 0, Errors 0, Passed 97
    [info] Passed: Total 119, Failed 0, Errors 0, Passed 119
    [info] Passed: Total 62, Failed 0, Errors 0, Passed 62
    [info] Passed: Total 183, Failed 0, Errors 0, Passed 183
    [info] Passed: Total 250, Failed 0, Errors 0, Passed 250
    [info] verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
    [info] verifyPlatformPin: OK (27 classpaths; Versions.scala3 3.3.7 is a 3.3.x patch; scala3-library_3 3.3.7; scala-library <= 2.13.17 on cluster-facing classpaths; Spark 4.1.x <= 4.1.1; Hadoop 3.4.x <= 3.4.2)
    [success] Total time: 708 s (0:11:48.0), completed Nov 17, 2026, 5:17:07 PM

## Ratification statement
I, Uzair Azizuddin, reviewed the Phase 6 work order, the step 1, 2, 3a, 3b and 4 reports, the step 5
review, repair-01 and its R-1 to R-4 reports (including the routed domain-engineer core change), and the
human-run evidence recorded above. I accept the Phase 6 temporal coauthorship graph and Spark analytics
at commit 50e8606a1d76c8d24221129823c8e608b9fa4246, with the human rulings, carried minors and remaining risks recorded in this file. No
constitutional file changed in this phase. The accepted graph run is
sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11 under target/graph/ (local, not
committed); Phase 7 reads from it.

## Accepted commit
50e8606a1d76c8d24221129823c8e608b9fa4246 (also in commit.txt).
