# Phase 7 human gate: storage adapters and loading

Date: 2026-11-17. Human architect and ratifier: Uzair Azizuddin.
Mode: LIGHTWEIGHT (human decision 2026-11-16, deadline-driven: one review round, plain tests,
test-engineer deferred to Phase 11).
Owning agents: domain-engineer (step 1: storage contracts, NameKey, config-v5), entity-resolution-engineer
(R-1: ScoringPolicySuite test env map), spark-engineer (step 2: load-file export), build-engineer (step 3:
AWS SDK coordinates for storage), dependency-updater (step 4: AWS SDK 2.46.12), storage-engineer (steps 5a
and 5b: ports, fakes, S3, DynamoDB, Neptune and S3 Vectors adapters, preflight).
Reviewer: code-reviewer (read-only; step 6 APPROVE with minors m1-m6).
Constitutional files changed: none.
Status: ACCEPTED.

## 1. Starting state
- Phase 6 accepted and committed; fresh-clone sbt check passed 2026-11-17.
- Input: accepted graph run sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11
  (target/graph/run=e45b5aee.../, local, not committed).
- Cost: $0 (no AWS calls). Running project total: $0 of $25.

## 2. What was reviewed
- prompt.md (assistant-drafted, human-approved; AWS facts checked against current documentation on
  2026-11-17: Neptune openCypher CSV format, no shortestPath() in Neptune openCypher, S3 Vectors limits,
  DynamoDB 25-item batches).
- Step 1 report (BLOCKED-ON), repair-01.md, R-1 report, step 2, 3 (expected BLOCKED-ON), 4, 5a and 5b
  reports (agent-report.md).
- Step 6 review, APPROVE (review-report.md, appended below the orchestrator's earlier placeholder).

## 3. Human rulings during the run
- R1 (repair-01, 2026-11-17 ~20:00), after step 1 returned BLOCKED-ON entity-resolution-engineer and human:
  - H1 memory floor: for sbt check and test runs, stop only if available memory plus free swap falls below
    1 GiB; Spark real-data runs keep the 1 GiB-available floor. Reason: the work order's single floor was
    written for Spark runs; with WSL capped at 8 GB, Windows keeps about 7 GB.
  - H2: config-v5 strictness kept (retired variables rejected, format checks kept); entity-resolution-engineer
    fixed the ScoringPolicySuite env map (test code only).
  - H3: the export replaces CR and LF in Neptune CSV string properties with a space (real data: 0 replaced).
  - H4: step 2 takes the graph run ID from the run manifest, never recomputes it.

## 4. Manual changes (disclosure)
- No human edits to any agent-owned file. The human checked that his shell sets neither retired variable.

## 5. Process incidents
- I1 memory block: step 1 stopped its sbt check at 652 MiB available under the original single floor;
  resolved by ruling H1. After H1, the lowest reading in any step was 1.2 GiB available plus 7.0 GiB free swap.
- I2 edit rule (review m5): in step 5a storage-engineer fixed two type arguments in VectorStore.scala with
  sed -i instead of the Edit tool; reported by the agent; step 5b later rewrote the file with Edit/Write.
- I3 orchestrator deviations (reported by the orchestrator): this harness runs subagents in the background,
  so the orchestrator waited for each to finish before starting the next; the R-1 prompt carried a shortened
  step 1 report (later prompts carried it in full); it corrected the stale header line in agent-report.md and
  appended (did not overwrite) the step 6 report in review-report.md.
- I4 stop-hook loop: the verify-tests-ran hook fired 9 times in a row twice while the tree was red (known
  stop_hook_active issue, queued).
- Factory evidence: step 1's full sbt check caught a test (ScoringPolicySuite) that config-v5 would break;
  step 3 -> step 4 routed exactly as docs/agents.md prescribes; the preflight cross-checked every coauthor edge
  against the Phase 6 support table.

## 6. Results
- Load files: target/load/run=e45b5aee.../ (local, not committed), load-files-manifest.json SHA-256
  1fc919864c37971819fe28cd716152637816e655a66fbbe32dc8d5e7e7d2acb4.
  - Nodes 639,637: Researcher 163,717; Work 123,460; Venue 160; Topic 0; Institution 7;
    ResearcherMetrics 352,293.
  - Relationships 1,961,975: AUTHORED 378,768; COAUTHORED_WITH 1,111,186; HAS_METRICS 352,293;
    PUBLISHED_IN 119,721; HAS_TOPIC 0; AFFILIATED_WITH 7.
  - EntityLinkCache items 28,765 (mentions of non-UNMERGED researchers).
  - Neptune load bytes 812,522,883; all load files 835,940,047 bytes; 27,683,834 property values.
  - Export wall time 85.9 s; a second export was byte-identical (determinism).
- Preflight (storage, no AWS, 13.8 s): 0 violations; every COAUTHORED_WITH supportRowCount equals its rows
  in the coauthor-support table (1,490,547 rows); all 1,425,447 representative work IDs are Work nodes; every
  Researcher carries mergeStatus and identityStatus (identityStatus: ACCEPTED 120,035, UNRESOLVED 32,607,
  CONFLICT 11,075).
- Neptune read templates T1-T8 (allowlist; openCypher with parameters; T5 bounded shortest path as a
  validated Gremlin template); the fake and the live adapter over a stub client agree on the Phase 6 fixture.
- AWS SDK 2.46.12 (s3, dynamodb, neptunedata, s3vectors) on storage only; verifyHadoopClasspath OK.
- Final sbt check (step 5b, 2026-11-17 22:46): storage 92 (1 live test ignored), core 294, sparkAnalytics 111,
  hadoop 95, entityResolutionLlm 62, entityResolution 183, tests 119 (956 tests); verifyHadoopClasspath OK,
  verifyPlatformPin OK.

## 7. Decisions taken at the gate
- Accept with minors m1-m6 carried (no repair round).
- m1 (client-side openCypher timeout only) becomes a Phase 12 requirement: set the Neptune server-side query
  timeout in the cluster parameter group.
- The hand-written Parquet reader in the storage preflight is accepted (dev-time check only, matched all 64
  real files); a Parquet library is not added.
- review-report.md keeps the placeholder with the step 6 report appended below it.
- target/load/run=e45b5aee.../ is kept for the AWS-window upload; target/load-verify/ and the step scratch
  folders are deleted after this gate (never committed).

## 8. Known limitations carried to the final report
- No live AWS calls in this phase; live S3/DynamoDB tests disabled; no live Neptune or S3 Vectors tests (m4).
- Neptune behaviours unverified until the AWS window: LIMIT as a parameter, IN on a String[] property, empty
  CSV fields as absent properties, Gremlin reads of openCypher-loaded data, loader totalRecords semantics,
  same-run reload in mode NEW.
- Client-side openCypher timeout only (m1); load guard checks only Researcher nodes (m2); T5 tie-break exact
  below 100 paths (m3); T2 scans all Researcher nodes (no nameKeys index).
- S3 Vectors top-K capped at 30 in the adapter (documented limit may have been raised); PutVectors overwrites
  silently, so a concurrent writer is not detected.
- No automated guard keeps the AWS SDK off sparkAnalytics (m6); no vulnerability scan of the new dependencies;
  SDK pinned at 2.46.12.
- Lightweight cuts: no OpenSearch, no ResearcherMetricCache, no AuthorMention nodes or RESOLVES_TO /
  DERIVED_FROM / SUPPORTED_BY edges in Neptune.
- HAS_TOPIC empty and AFFILIATED_WITH 7 rows (Phase 6 enrichment coverage).

## Phase decision
ACCEPTED.

The fresh-clone verification, the ratification statement and the accepted commit hash are appended
after the phase commit (the hash is also in commit.txt).

## Fresh-clone verification (2026-11-17)
Fresh clone of commit c77fddd51836e6979c00011cd328f91b3d8946d6, sbt -batch check; observed lines:

    [success] Total time: 5 s, completed Nov 17, 2026, 11:16:50 PM
    [success] Total time: 0 s, completed Nov 17, 2026, 11:16:50 PM
    [success] Total time: 36 s, completed Nov 17, 2026, 11:17:26 PM
    [success] Total time: 6 s, completed Nov 17, 2026, 11:17:32 PM
    [info] verifyPlatformPin: OK (27 classpaths; Versions.scala3 3.3.7 is a 3.3.x patch; scala3-library_3 3.3.7; scala-library <= 2.13.17 on cluster-facing classpaths; Spark 4.1.x <= 4.1.1; Hadoop 3.4.x <= 3.4.2)
    [success] Total time: 0 s, completed Nov 17, 2026, 11:17:32 PM
    [info] Passed: Total 92, Failed 0, Errors 0, Passed 92, Ignored 1
    [info] Passed: Total 95, Failed 0, Errors 0, Passed 95
    [info] Passed: Total 294, Failed 0, Errors 0, Passed 294
    [info] Passed: Total 62, Failed 0, Errors 0, Passed 62
    [info] Passed: Total 183, Failed 0, Errors 0, Passed 183
    [info] Passed: Total 119, Failed 0, Errors 0, Passed 119
    [info] Passed: Total 111, Failed 0, Errors 0, Passed 111
    [info] verifyHadoopClasspath: OK (no AWS SDK, hadoop-aws, or LLM client libraries)
    [info] verifyPlatformPin: OK (27 classpaths; Versions.scala3 3.3.7 is a 3.3.x patch; scala3-library_3 3.3.7; scala-library <= 2.13.17 on cluster-facing classpaths; Spark 4.1.x <= 4.1.1; Hadoop 3.4.x <= 3.4.2)
    [success] Total time: 698 s (0:11:38.0), completed Nov 17, 2026, 11:29:10 PM

## Ratification statement
I, Uzair Azizuddin, reviewed the Phase 7 work order, repair-01 and its rulings H1-H4, the step 1, R-1, 2,
3, 4, 5a and 5b reports, the step 6 review, and the human-run evidence recorded above. I accept the Phase 7
storage contracts, load-file export, AWS SDK dependency and storage adapters at commit c77fddd51836e6979c00011cd328f91b3d8946d6, with the
human rulings, carried minors and remaining risks recorded in this file. No constitutional file changed in
this phase. The accepted load files are target/load/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11
(manifest SHA-256 1fc919864c37971819fe28cd716152637816e655a66fbbe32dc8d5e7e7d2acb4; local, not committed);
the AWS window uploads them.

## Accepted commit
c77fddd51836e6979c00011cd328f91b3d8946d6 (also in commit.txt).
