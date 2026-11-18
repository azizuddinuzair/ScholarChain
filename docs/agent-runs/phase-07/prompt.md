# Phase 7 work order: storage adapters and loading

Human architect: Uzair Azizuddin. Date: 2026-11-18. Source: `docs/course-spec.md`, "Phase 7".
Mode: LIGHTWEIGHT (contract check as step 1, one review round, one full `sbt check` per step, plain tests).
Cost: $0. No AWS calls in this phase: every adapter is tested against local fakes, and live AWS tests stay
disabled (`SCHOLARCHAIN_AWS_LIVE_TESTS` unset). The loads themselves run in the AWS window (Phases 14-15).
Running project total: $0 of $25.

## Orchestrator procedure

1. Run steps 1, 2, 3, 4, 5a, 5b and 6 strictly in order, one at a time, each delegated in the foreground to the
   named agent. Paste this whole work order, plus the prior step reports a step lists under "Needs", into each
   subagent prompt. No summaries or file references in their place.
2. BLOCKED-ON: route to the named owner, then rerun the blocked step in a fresh context. Owner `human`: stop and
   present. Step 3 is expected to end `BLOCKED-ON dependency-updater` (new library versions); that is routed as
   step 4, not as a failure.
3. Long commands (a full `sbt check` takes about 11-13 minutes; a foreground Bash call is capped at 10 minutes):
   start them with `nohup ... > target/<name>.log 2>&1 &`, then wait in the foreground with bounded calls of
   170 s or less (`timeout 160 tail --pid=<PID> -f /dev/null`), recording `free -h` each time. If available
   memory falls below 1 GiB, stop the process by PID and return BLOCKED-ON human. Never set run_in_background.
4. After step 6, write `docs/agent-runs/phase-07/agent-report.md` (step 1 to 5b final reports, verbatim, in order)
   and `docs/agent-runs/phase-07/review-report.md` (the step 6 report, verbatim) with the Write tool, in every
   case including BLOCKED-ON, FAILED and REQUEST_CHANGES. Then stop.
5. REQUEST_CHANGES: stop and present. The human writes `repair-01.md`; only its named blockers are repaired.
   Minors are carried to the known-limitations list.

## Fixed inputs and carried rulings (all steps)

- Accepted graph run: `sc:run:e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11`, at
  `target/graph/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11/` (local, not committed):
  21 Parquet tables, `load-manifests/{neptune,dynamodb,s3_vectors,s3}.json`, `graph-run-manifest.json`. Read
  table paths and schema versions from those manifests; never guess them.
- Phase 6 rulings carried: UNRESOLVED, REJECTED and CONFLICT decisions never merged researchers; rejected
  merge clusters (REJECTED_OVERSIZE, REJECTED_CONFLICT, REJECTED_ID_CONFLICT, REJECTED_HOMONYM) left their
  names as separate researchers. `mergeStatus` and `identityStatus` must reach the stores, because Phase 9
  answers must show identity uncertainty.
- Exact counts, paths, components, communities and bridge metrics come from graph or metric stores, never
  from vector similarity (CLAUDE.md). Long text never goes into vector metadata.
- Module rules: `storage` depends on `core` only; `rag` and `services` may depend on `storage`. No batch
  project (`hadoop`, `entityResolution`, `entityResolutionLlm`, `sparkAnalytics`) depends on `storage`, and
  no AWS SDK reaches the Hadoop classpath (`verifyHadoopClasspath` must keep passing). New libraries only
  through build-engineer (coordinates) then dependency-updater (versions).
- Nothing environment-specific is hardcoded: Region, bucket names, Neptune endpoint, loader role ARN, table
  names, index names, batch sizes, retries and timeouts come from `config/` and named environment variables.
  No account IDs anywhere.
- Lightweight cuts (human decision 2026-11-17): no OpenSearch, no ResearcherMetricCache table,
  no AuthorMention nodes or RESOLVES_TO / DERIVED_FROM / SUPPORTED_BY edges in Neptune (mention resolution
  and edge support rows stay in S3 tables), no SQS queue (Phase 8 uses a manifest-driven batch).
- Current AWS documentation facts this order relies on (checked 2026-11-17; re-verify in the AWS window):
  - Neptune openCypher bulk-load CSV is RFC 4180, UTF-8, with node files (`:ID`, `:LABEL`, `name:Type`
    columns) and relationship files (`:ID`, `:START_ID`, `:END_ID`, `:TYPE`) in separate files; one load job
    can read many node and relationship files, and a load job can depend on an earlier one.
  - Neptune openCypher does not support `shortestPath()` or `allShortestPaths()`.
  - S3 Vectors: up to 500 vectors per PutVectors call, request payload up to 20 MiB, filterable metadata up to
    2 KB and total metadata up to 40 KB per vector, up to 10 non-filterable metadata keys per index, dimension
    1 to 4,096. Use top-K of 30 or less per QueryVectors (the documented limit has been 30; it may have been
    raised since).
  - DynamoDB BatchWriteItem takes at most 25 items per call.
- Use `testOnly` / `project/test` while working; one full `sbt check` at the end of each implementation step,
  pasting its observed tail.

## Step 1: domain-engineer (contract check and contracts)

Territory: `modules/core/**`, `config/**`.

1. Contract check (report only, no code): for each table in the accepted run's load manifests, state its path,
   schema version, row count and core record, and which store it feeds (Neptune, DynamoDB, ordinary S3, S3
   Vectors in Phase 8). Confirm that every identifier written to a store is the stable ID Spark wrote
   (researcher, work, edge, community, path-evidence). If a manifest contradicts this order, return BLOCKED-ON
   human with the evidence.
2. Neptune load contract (versioned, `neptune-load-v1`), with tests:
   - Node labels and columns: `Researcher` (researcherId as `:ID`, displayName, dblpPersonNames as a JSON string,
     nameKeys as `String[]`, externalIds as a JSON string, mergeStatus, identityStatus, identityConfidence,
     graphRunId); `Work` (workId, title, year, venueId, doi, dblpKey); `Venue`; `Topic`; `Institution` (only
     those present); `ResearcherMetrics` (one node per researcher and window, every researcher-metrics-v3
     field, ID from a new stable function of researcherId plus windowId).
   - Relationship types: `AUTHORED` (Researcher to Work, author position), `COAUTHORED_WITH` (researcherA to
     researcherB in canonical order, one relationship per window: edgeId as `:ID`, windowId,
     jointPublicationCount, firstCollaborationYear, lastCollaborationYear, representativeWorkIds as a JSON
     string, supportRowCount), `HAS_METRICS` (Researcher to ResearcherMetrics), `PUBLISHED_IN`, `HAS_TOPIC`,
     `AFFILIATED_WITH` (only where rows exist).
   - Typing rule: `String[]` is used only for nameKeys, whose normalization guarantees no `;`. Every other list
     or map is a JSON-encoded String property.
   - A pure `NameKey.normalize` function in core: Unicode NFKD, diacritics removed, lower case, punctuation
     removed, whitespace collapsed, a trailing DBLP homonym number removed (so "Wei Wang 0001" and "Wei Wang"
     share the key "wei wang"). Tests with accented, hyphenated and suffixed names.
3. DynamoDB item contracts (versioned), with the access pattern each key supports:
   - `RunLedger`: PK `runId`, SK `entryKey` ("manifest" or "step#NNN" or "load#<store>"); manifest row written
     with a condition that it does not exist.
   - `EntityLinkCache`: PK `mentionId`, SK `researcherId`; resolution path, mergeStatus, confidence, policy
     version, graphRunId. Holds mention-resolution rows only for mentions whose researcher is not UNMERGED
     (about 29,000 rows in the accepted run): that is where identity uncertainty lives.
   - `QuerySession`: PK `queryId`, SK `"session"`; TTL attribute (disposable, 7 days).
   - `EvidenceBundle`: PK `queryId`, SK `evidenceId`; conditional writes, no TTL (audit).
   - `ArtifactRegistry`: PK `artifactKind`, SK `artifactId`; s3Uri, sha256, schemaVersion, graphRunId.
4. S3 key layout (versioned), following the spec's curated and graph layouts, with run IDs in every key, and
   the S3 Vectors metadata contract for Phase 8: vector key, entity ID, windowId, documentType, source
   dataset, embedding model version, textHash, textS3Uri, runId; filterable versus non-filterable keys
   declared; total filterable metadata must fit 2 KB.
5. Configuration: a `storage` section in `config/scholarchain.conf`, with loader and tests: Region, the four
   bucket names (raw, curated, graph, rag), Neptune endpoint and port, Neptune loader role ARN, the five table
   names, the S3 Vectors bucket and the five index names from the spec (researcher-profile-v1,
   collaboration-community-v1, paper-abstract-v1, collaboration-path-v1, topic-institution-summary-v1), batch
   sizes (DynamoDB 25, S3 Vectors 500), retry policy (max attempts 5, base backoff 200 ms, max backoff 5 s,
   full jitter), API call timeout, Neptune query timeout and maximum path depth (6). Bucket names, endpoint and
   role ARN come only from named environment variables with no defaults; when they are absent, live adapters
   refuse to start and local mode uses fakes. Also a `load` section: the local load-file output root (default
   `target/load/`).

Done when: the contract-check answers are in the report, the new contracts and config are tested, and
`sbt check` passes.

## Step 2: spark-engineer (load-file export and its real-data run)

Territory: `modules/spark/**`. Needs: step 1 report.

1. Add a stage (for example `--stages load-files --graph-run-dir <dir>`) that reads an existing accepted run's
   tables and writes, under `target/load/run=<graph run hex>/` (never inside the accepted run directory):
   - `neptune/nodes/<Label>/` and `neptune/edges/<Type>/`: openCypher CSV per the step 1 contract, UTF-8, RFC
     4180 quoting (embedded quotes doubled, not backslash-escaped), a header in every part file;
   - `dynamodb/EntityLinkCache.jsonl`: the step 1 item contract, one item per line;
   - `load-files-manifest.json`: every file with row count, bytes and SHA-256, the source graph run ID and the
     contract versions.
   Writes fail if the target directory exists (as before); nothing is deleted.
2. Tests on the Phase 6 fixture: quoting edge cases (titles with commas, double quotes, newlines, non-ASCII);
   every written CSV line parses back with an RFC 4180 parser to the same values; node and edge counts match the
   source tables; every relationship's start and end ID appears in a node file; nameKeys contain no `;`;
   EntityLinkCache holds exactly the non-UNMERGED mentions.
3. Run the stage on the accepted run (`--master local[2]`, 3g driver, Spark local and checkpoint dirs under
   `target/`). Report: output path; rows and bytes per label and type; total nodes and relationships; the
   EntityLinkCache row count; the manifest SHA-256s; wall time; lowest available memory observed.

Done when: tests pass, `sbt check` passes, and the real export exists with its manifest.

## Step 3: build-engineer (storage dependencies)

Territory: `build.sbt`, `project/**` except `project/Versions.scala`. Needs: step 1 report.

Add to `storage` only (Compile scope) the AWS SDK for Java 2.x modules `s3`, `dynamodb`, `neptunedata` and
`s3vectors`, all under one version key (for example `Versions.awsSdkV2`), in `project/Dependencies.scala`. No
other project gains them. Then return `BLOCKED-ON dependency-updater` for the version entry, as
docs/agents.md section 7 requires.

## Step 4: dependency-updater (AWS SDK version)

Territory: `project/Versions.scala` only. Needs: step 1 and step 3 reports.

Add the single AWS SDK v2 version entry. Use `2.46.12` (released 2026-06-16; its release notes include Amazon S3
Vectors) unless it fails to resolve, in which case use the nearest later 2.46.x patch that resolves and report
why. Confirm all four modules resolve, report the resolved versions, and run `sbt check`, showing
`verifyHadoopClasspath` OK (no AWS SDK on the hadoop or entityResolution classpaths) and `verifyPlatformPin` OK.

## Step 5a: storage-engineer (ports, fakes, S3 and DynamoDB)

Territory: `modules/storage/**`. Needs: step 1, 3 and 4 reports.

1. Ports (traits) for ObjectStore, KeyValue tables (one per DynamoDB table), GraphStore and VectorStore, with
   in-memory fakes that implement the same semantics, including conditional-write conflicts.
2. S3 adapter: put with a content SHA-256 and skip when the existing object has the same hash; get; list a
   prefix; versioned keys from the step 1 layout.
3. DynamoDB adapter and loaders: batch writes of at most 25 items, retry of unprocessed items with the
   configured backoff, conditional writes where the contract requires them; a JSONL loader for
   EntityLinkCache; RunLedger and ArtifactRegistry rows built from the load-files manifest.
4. Tests on the fakes: serialization round trips; idempotent reload (the same items loaded twice leave the same
   state and report 0 new writes the second time); conditional-write conflict on RunLedger and EvidenceBundle;
   malformed items rejected with a reason; retry of unprocessed items; refusal to start a live adapter when the
   required environment variables are missing. Live AWS tests exist but run only when
   `SCHOLARCHAIN_AWS_LIVE_TESTS` is set (it is not set in this phase).

Done when: tests pass and `sbt check` passes.

## Step 5b: storage-engineer (Neptune, S3 Vectors, real-data preflight)

Territory: `modules/storage/**`. Needs: step 1, 2, 3, 4 and 5a reports.

1. Neptune adapter via the `neptunedata` client:
   - Bulk load: start a node load job from an S3 prefix, then a relationship load job that depends on it; poll
     status with a bounded timeout; report per-job counts and errors. Idempotency guard: refuse to load when the
     graph already holds Researcher nodes from a different graphRunId.
   - A fixed allowlist of parameterized read templates (IDs used by Phase 9), each with result limits and a
     timeout: T1 researcher by ID; T2 researchers by nameKey (limit, returns every candidate with mergeStatus and
     identityStatus); T3 metrics by researcher and window; T4 direct coauthors in a window (limit, ordered by
     jointPublicationCount then ID); T5 bounded shortest coauthorship path between two researchers in a window
     (maxDepth from config, at most 6), implemented as a Gremlin template through `neptunedata` because Neptune
     openCypher has no `shortestPath()`; T6 community members in a window (limit); T7 top researchers in a
     window by one allowlisted metric (distinct coauthors, weighted degree, publications, maximum team size,
     participation coefficient, coreness), limit at most 100; T8 work by ID.
   - openCypher templates pass values as query parameters. The Gremlin template accepts only IDs that pass the
     core stable-ID validators and integers within bounds; any other input is rejected before a query string is
     built. User text never reaches a template.
   - The fake GraphStore implements T1-T8 over in-memory data with the same semantics (T5 by BFS with
     smallest-ID tie-break), tested on the Phase 6 fixture's hand-checked values.
2. S3 Vectors adapter via the `s3vectors` client: put in batches of at most 500; query with top-K at most 30 and a
   metadata filter; reject a vector whose filterable metadata exceeds 2 KB or total metadata exceeds 40 KB, whose
   metadata carries a text field longer than 256 characters, or whose dimension is outside 1-4,096; duplicate
   keys within one batch rejected; retry transient failures; rejected vectors recorded with reasons. Tests on the
   fake. (No embeddings in this phase.)
3. Real-data preflight (`--preflight target/load/run=<hex>/`), streaming, no AWS: every node ID unique per label;
   every relationship's start and end ID present in a node file; COAUTHORED_WITH supportRowCount equals the
   number of support rows for that edge in the accepted run's coauthor-edge-support table, and every
   representative work ID is a Work node; row counts and SHA-256s match `load-files-manifest.json`; every
   Researcher has mergeStatus and identityStatus. Report all counts, any violations, and the estimated Neptune
   element count and S3 bytes for the AWS-window cost and time estimate.
4. `modules/storage/README.md`: schemas, keys and access patterns, indexes and metadata fields, batch sizes,
   retry policy, idempotency strategy, the service limits above with their source and date, the template
   allowlist, and the cleanup procedure for each store.

Done when: tests pass, `sbt check` passes, and the preflight reports 0 violations (or each violation is
explained and owned).

## Step 6: code-reviewer (one round)

Needs: step 1 to 5b reports. Read-only; APPROVE or REQUEST_CHANGES. Each finding: severity, file:line, concrete
failing input, owner. Check in this order:
- No AWS SDK on the hadoop, entityResolution or sparkAnalytics classpaths; storage depends on core only.
- User text cannot reach a Neptune query string; openCypher uses parameters; the Gremlin template validates IDs
  and bounds first; every template has a limit and a timeout.
- Neptune IDs equal Spark's stable IDs; COAUTHORED_WITH edges trace to supporting works.
- CSV quoting is RFC 4180-correct for hostile titles; list typing follows the step 1 rule.
- DynamoDB keys support the stated access patterns; conditional writes where required; batch and retry limits.
- Loaders are idempotent; the Neptune guard against loading a second graph run works.
- Vector metadata limits enforced; no long text in metadata.
- Live adapters refuse to start without configuration; no hardcoded buckets, endpoints, ARNs, Regions or
  account IDs; no secrets.
- Tests would fail if the behaviour were broken; reported numbers match the logs.

## Out of scope (deferred, recorded as known limitations)

- Live AWS loads and live integration tests: AWS window (Phases 14-15).
- OpenSearch and ResearcherMetricCache: not implemented (optional in the spec).
- AuthorMention nodes and RESOLVES_TO, DERIVED_FROM, SUPPORTED_BY edges in Neptune: provenance and mention
  resolution stay in S3 tables and EntityLinkCache.
- Embeddings and vector loading: Phase 8. Terraform for buckets, tables, Neptune and vector indexes: Phase 12.
- Topic and institution coverage is near zero in the accepted run (Phase 6 limitation), so HAS_TOPIC and
  AFFILIATED_WITH are nearly empty.

## Phase acceptance criteria

1. Every store has a port, a fake, an adapter and tests; live tests are bounded and enabled only by
   `SCHOLARCHAIN_AWS_LIVE_TESTS`.
2. Neptune load files exist for the accepted run, parse as RFC 4180, and pass the preflight with 0 unexplained
   violations; Neptune IDs match Spark output IDs.
3. COAUTHORED_WITH edges carry their support count and representative works, verified against the support table.
4. DynamoDB keys support the documented access patterns; conditional writes and idempotent reload are tested.
5. Long text is not stored in vector metadata; metadata limits are enforced.
6. The Neptune template allowlist T1-T8 exists with limits and timeouts, and user text cannot reach a query
   string.
7. `verifyHadoopClasspath` and `verifyPlatformPin` pass; the AWS SDK is on `storage` (and its dependents) only.
8. `sbt check` passes at the end of steps 1, 2, 4, 5a and 5b.
9. code-reviewer returns APPROVE, or REQUEST_CHANGES with only minors left after repair.