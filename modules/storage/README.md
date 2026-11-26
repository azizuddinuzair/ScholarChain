# storage

The `storage` sbt project (depends on `core` only) owns how ScholarChain data is written to and read
from ordinary S3, DynamoDB, Neptune, and S3 Vectors. It does this through ports that `rag` and `services` depend on.
Every port has an in-memory fake and a live adapter (AWS SDK for Java 2.x), and both share the same
port code. Adapters never create, delete, or reconfigure cloud resources; that is Terraform's job.
They never delete stored data.

Contracts come from `core` (`scholarchain.core.storage`): `neptune-load-v2`, `dynamodb-items-v1`,
`s3-layout-v1`, `s3-vectors-metadata-v1`, `load-files-manifest-v1`. Settings come from
`config/scholarchain.conf` (config-v5, `scholarchain.storage`), which reads environment variables.

## Ports, fakes, and adapters

| Store | Port | Fake | Live adapter | Refuses to start without |
|---|---|---|---|---|
| S3 | `objectstore.ObjectStore` | `ObjectStore.inMemory` | `S3ObjectBackend.store` | `AWS_REGION`, `SCHOLARCHAIN_{RAW,CURATED,GRAPH,RAG}_BUCKET` |
| DynamoDB | `keyvalue.KeyValueTable[A]` (one per table) | `KeyValueTables.inMemory` | `KeyValueTables.live` | `AWS_REGION`, the five `SCHOLARCHAIN_DYNAMODB_*_TABLE` |
| Neptune | `graph.GraphStore` | `InMemoryGraphStore` | `NeptuneGraphStore.create(config, READ or LOAD)` | READ: `AWS_REGION`, `SCHOLARCHAIN_NEPTUNE_ENDPOINT`; LOAD also `SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN`, `SCHOLARCHAIN_GRAPH_BUCKET` |
| S3 Vectors | `vector.VectorStore` | `InMemoryVectorStore` | `S3VectorsBackend.store` | `AWS_REGION`, `SCHOLARCHAIN_VECTOR_BUCKET` |
| In-process vectors (Phase 9 baseline) | `vector.VectorStore` (v2 methods) | a small snapshot | `InProcessVectorStore.open` | a snapshot location (`SCHOLARCHAIN_VECTOR_SUBSET_DIR`, or `SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY` with the S3 settings) |

The local file-backed object and vector backends (Phase 8a) are described under "Local stores and the embedding batch runner".

Live adapters check configuration with `StorageConfig.liveCheck` before they build a client. A
missing value gives `Left` with one error per missing environment variable. No Region, bucket,
endpoint, ARN, or account ID appears in the source; a test scans for them. Runtime services use
`GraphAccess.READ`, which refuses loads; only the batch loader uses `LOAD`.

Loaders: `load.EntityLinkCacheLoader`, `load.ManifestRegistration` (RunLedger and
ArtifactRegistry rows), `load.LoadFileUploader` (puts the manifest's files at the load prefixes),
and `load.NeptuneBulkLoader`. The real-data check is `preflight.Preflight` (`PreflightMain`).

## Schemas, keys, and access patterns

### Ordinary S3 (`s3-layout-v1`)

- Every derived key carries `run_id=<64 hex>`. Raw keys carry `snapshot_date=<YYYY-MM-DD>`.
- Graph tables: `<table path>/[window=<id>/]run_id=<hex>/<file>`.
- Manifests: `manifests/run_id=<hex>/...`.
- Load files: `load-files/run_id=<hex>/<path>`. The Neptune load sources are `load-files/run_id=<hex>/neptune/nodes/` and `load-files/run_id=<hex>/neptune/edges/`.
- Semantic texts (RAG bucket): `texts/<index>/run_id=<hex>/<sha256>.json`.
- Every object carries the metadata `sc-sha256`, `sc-run-id`, `sc-schema-version`, and `sc-source`.

### DynamoDB (`dynamodb-items-v1`)

Every key is a string. No table has a secondary index.

| Table | PK | SK | Write | Access patterns |
|---|---|---|---|---|
| RunLedger | `runId` | `entryKey` (`manifest`, `step#NNN`, `load#<store>`) | manifest row only if absent | GetItem manifest; Query(runId); Query(runId, begins_with `step#`); GetItem `load#<store>` |
| EntityLinkCache | `mentionId` | `researcherId` | unconditional | Query(mentionId): identity uncertainty of a mention; GetItem(mentionId, researcherId) |
| QuerySession | `queryId` | `sessionKey` = `session` | unconditional; TTL `expiresAt` (7 days) | GetItem(queryId, `session`) |
| EvidenceBundle | `queryId` | `evidenceId` | only if absent (audit, no TTL) | Query(queryId); GetItem(queryId, evidenceId) |
| ArtifactRegistry | `artifactKind` | `artifactId` | only if absent | Query(artifactKind); GetItem |

EntityLinkCache holds only mentions whose researcher is not UNMERGED (28,765 rows in the accepted
run).

### Neptune (`neptune-load-v2`, openCypher bulk-load CSV)

- Header types are openCypher scalars only: `String`, `Int`, `Long`, `Double`, `Bool` (core `NeptuneLoadContract.OpenCypherScalarTypes`). No header carries an array type (`[]`): the openCypher loader rejects them ("Array is not supported in opencypher", window repair 05). neptune-load-v1 typed `nameKeys` as `String[]`; v1 files and manifests are refused by the local backend and by `scripts/load-graph.sh`.
- Nodes:
  - `Researcher`: `displayName`, `dblpPersonNames` (JSON), `nameKeys` (`String`: the name keys joined by `;`, core `NameKey.encodeList` / `decodeList`; a name key never contains `;`), `externalIds` (JSON), `mergeStatus`, `identityStatus`, `identityConfidence`, `graphRunId`.
  - `Work`: `title`, `year`, `venueId`, `doi`, `dblpKey`.
  - `Venue`, `Topic`, `Institution`.
  - `ResearcherMetrics`: every `researcher-metrics-v3` field. Its ID is `ResearcherMetricsNodeId.of(researcherId, windowId)`.
- Relationships:
  - `AUTHORED`.
  - `COAUTHORED_WITH`: researcherA to researcherB, one per window. Its ID is the coauthor `edgeId`. Properties: `windowId`, `jointPublicationCount`, first and last collaboration year, `representativeWorkIds` (JSON), `supportRowCount`.
  - `HAS_METRICS`, `PUBLISHED_IN`, `HAS_TOPIC`, `AFFILIATED_WITH`.
- `nameKeys` is the only `;`-joined list; every other list or map is a JSON string. On the read side `GraphNode.properties("nameKeys")` stays the stored `NeptuneValue.Str`, and `GraphNode.nameKeys` decodes it.
- T2 (researchers by name key) matches one whole element of `nameKeys` exactly, with parameters only: `r.nameKeys = $nameKey OR r.nameKeys STARTS WITH $nameKeyPrefix OR r.nameKeys ENDS WITH $nameKeySuffix OR r.nameKeys CONTAINS $nameKeyInfix`, where the adapter builds `k;`, `;k`, and `;k;` from the validated key (`NameKeyList.patterns`). A key that is only a prefix, suffix, or substring of a stored key never matches. The Neptune fake evaluates the same four clauses on the same parameters; the local backend answers from its decoded name-key index.
- Lightweight cuts: no AuthorMention nodes; no RESOLVES_TO, DERIVED_FROM, or SUPPORTED_BY relationships.

### S3 Vectors (`s3-vectors-metadata-v1`)

- Indexes, from configuration: `researcher-profile-v1`, `collaboration-community-v1`, `paper-abstract-v1`, `collaboration-path-v1`, `topic-institution-summary-v1`.
- Filterable metadata: `entityId`, `windowId`, `documentType`, `sourceDataset`, `embeddingModelVersion`.
- Non-filterable metadata: `textHash`, `textS3Uri`, `runId`.
- Vector key: `VectorKey.of(documentType, entityId, windowId, embeddingModelVersion, textHash)`. One key always names one text embedded by one model.
- Every metadata value is at most 256 characters. Long text lives in S3 at `textS3Uri`, never in metadata.

## Neptune read templates (allowlist)

`graph.GraphTemplates` is the only way to read the graph. The fake and the live adapter validate
every request there, so they accept and reject the same inputs. openCypher texts are constants. IDs,
window IDs, name keys, and limits travel only as query parameters.

| ID | Query | Limit | Order |
|---|---|---|---|
| T1 | researcher by ID | 1 | |
| T2 | researchers by normalized name key (every candidate, with `mergeStatus`, `identityStatus`) | 1..100 | ID |
| T3 | metrics by researcher and window (metrics node ID) | 1 | |
| T4 | direct coauthors in a window | 1..100 | `jointPublicationCount` desc, ID |
| T5 | bounded shortest coauthorship path in a window (Gremlin) | candidate cap 100, depth ≤ 6 | smallest-ID parent rule |
| T6 | community members in a window | 1..100 | ID |
| T7 | top researchers in a window by one allowlisted metric | 1..100 | value desc, ID |
| T8 | work by ID | 1 | |
| T9 | institutions of a researcher (AFFILIATED_WITH), Phase 9 | 1..100 | institution ID |

- Limits: at most `scholarchain.storage.neptune.maxResultLimit` (100). Every query has the timeout `queryTimeoutMs`: the SDK call timeout, plus Gremlin `evaluationTimeout`.
- T7 metrics, a fixed enum (`graph.RankMetric`): `distinctCoauthorCount`, `weightedDegree`, `publicationCount`, `maximumCoauthorsOnOnePaper` (maximum team size − 1, same order), `participationCoefficient`, `coreness`, and since Phase 9 `totalCoauthorOccurrences` (T_r), `averageCoauthorsPerPaper` (A_r), and `crossCommunityDegree`. Each has its own constant text; caller text never selects a property. `RankMetric.of` maps every metric of `QueryPlan.RankableMetrics` to its T7 metric.
- T5 uses Gremlin because Neptune openCypher has no `shortestPath()`. Neptune's Gremlin endpoint takes no bindings, so:
  - Source and target must pass `IdFormats.isResearcherId` and the Gremlin-safe set `[A-Za-z0-9:._-]`.
  - The window must have the window-ID form.
  - Depth and the cap are bounded integers.
  - Anything else is rejected before a string is built.
  - The adapter runs exact depth 1, 2, ..., so the first depth with a path is the shortest. It then picks, among at most 100 shortest paths, the one Phase 6 path evidence picks: a breadth-first search from the source in which each node's parent is its smallest-ID neighbour one level closer to the source.
  - `tieBreakExhaustive = false` when the cap was reached; the hop count is still exact.
  - The hop edges' properties come from an internal parameterized openCypher query.
- Graph guard query: `MATCH (r:Researcher) ... RETURN DISTINCT r.graphRunId LIMIT $limit`.
- Exact counts, paths, components, communities, and bridge metrics come from these templates or from S3 metric tables, never from vector similarity.

## Batch sizes, retries, timeouts

| Setting | Value (config) | Where |
|---|---|---|
| DynamoDB BatchWriteItem | 25 items | `storage.dynamodb.batchSize` |
| S3 Vectors PutVectors | 500 vectors | `storage.s3Vectors.batchSize` |
| S3 Vectors top-K | at most 30 | `storage.s3Vectors.maxTopK` |
| GetVectors keys per call | 100 | adapter bound (`VectorStore.MaxGetKeys`) |
| Retry | 5 attempts, base 200 ms, max 5 s, full jitter | `storage.retry` |
| API call timeout | 30 s | `storage.apiCallTimeoutMs` |
| Neptune query timeout | 5 s | `storage.neptune.queryTimeoutMs` |
| Neptune load poll / bound | 10 s / 2 h | `storage.neptune.loadPollIntervalMs`, `loadTimeoutMs` |

- The SDK's own retries are off, so the configured policy is the only retry and every retry is counted. Only `TransientStorageException` is retried: throttling, 5xx, timeouts, and retryable client failures.
- Retried operations are idempotent: reads, conditional puts, puts of identical content, and PutVectors of the same keys and content.
- Starting a Neptune load job is not idempotent and is never retried.
- A Neptune openCypher query timeout is permanent and is not retried.

## Idempotency

- S3: key plus `sc-sha256`.
  - Same hash: Unchanged.
  - Different hash: Conflict. The object is never overwritten.
  - Creation uses `If-None-Match: *`.
- DynamoDB: the primary key.
  - Stored content is compared first; identical items are not written.
  - IF_NOT_EXISTS tables (RunLedger manifest, EvidenceBundle, ArtifactRegistry) never overwrite.
- Neptune: stable core IDs (Spark's researcher, work, and edge IDs).
  - `NeptuneBulkLoader` refuses to load, and starts no job, when the graph holds Researcher nodes of a different `graphRunId`.
  - Reloading the same run is allowed and gives the same graph.
  - Loads use mode NEW, fail on error, user-provided relationship IDs, and a relationship job that depends on the node job.
- S3 Vectors: the content-addressed `VectorKey`.
  - Keys are read before the put. Identical: Unchanged. Different: Conflict, not written.
  - PutVectors itself overwrites, so a concurrent writer between the read and the put is not detected.
- Rejections and failures are counted exactly in `WriteReport`, with up to 100 samples.

## Service limits (AWS documentation, checked 2026-11-17; re-verify in the AWS window)

- Neptune openCypher bulk-load CSV:
  - RFC 4180, UTF-8.
  - Node files (`:ID`, `:LABEL`, `name:Type`) and relationship files (`:ID`, `:START_ID`, `:END_ID`, `:TYPE`) are separate.
  - One job can read many files, and a job can depend on an earlier one.
- Neptune openCypher has no `shortestPath()` or `allShortestPaths()`.
- S3 Vectors:
  - PutVectors: at most 500 vectors and 20 MiB per call.
  - Metadata: filterable at most 2 KB, total at most 40 KB per vector.
  - At most 10 non-filterable keys per index.
  - Dimension 1 to 4,096.
  - QueryVectors top-K at most 30. This was the documented limit when checked; the SDK 2.46.x changelog mentions pagination up to 10,000, so re-verify.
  - Under the 256-character value rule, the worst-case filterable metadata fits under 2 KB, so the 2 KB and 40 KB checks cannot trigger. The 256-character check is the binding one.
- DynamoDB BatchWriteItem: at most 25 items.

Unverified until the AWS window:

- Neptune openCypher:
  - `LIMIT $limit` as a parameter.
  - `STARTS WITH`, `ENDS WITH`, and `CONTAINS` with string parameters (T2 on the `;`-joined `nameKeys` String).
  - That the bulk loader accepts every neptune-load-v2 header type (`String`, `Int`, `Long`, `Double`, `Bool`); only the `String[]` rejection was observed (window repair 05).
  - Empty CSV fields as absent properties.
  - Gremlin access to openCypher-loaded data.
  - The untyped GraphSON 3 serializer for `neptunedata` ExecuteGremlinQuery.
  - The meaning of the loader's `totalRecords`; `LoadJobReport.countsMatch` reports a difference rather than failing.

## Local stores and the embedding batch runner (Phase 8a)

Phase 8a writes texts and vectors to local, file-backed stores. They are laid out exactly as S3
and S3 Vectors will hold them, and they make no AWS call. The upload (8b) copies keys one to one.

| Store | Backend | Port semantics | On-disk layout |
|---|---|---|---|
| Objects | `objectstore.LocalObjectBackend` (`LocalObjectBackend.store`) | `HashCheckedObjectStore`, as for S3 and the fake | `<root>/<bucket role>/<key>` plus the sidecar `<key>.scmeta` (size and `sc-*` metadata) |
| Vectors | `vector.LocalVectorBackend` (`LocalVectorBackend.store`) | `CheckedVectorStore`, as for S3 Vectors and the fake | `<root>/<index>/index.json`, `vectors.f32`, `metadata.jsonl`, `keys.tsv` (layout `local-vectors-v1`) |

- **Identical re-put:** Unchanged.
- **Changed object or vector under an existing key:** Conflict, detected before any write. Each backend also refuses to replace committed content itself.
- **Reads:** check SHA-256. For objects, the recorded `sc-sha256`. For vectors, the SHA-256 of the vector's bytes in `keys.tsv`.
- **Vectors:**
  - Little-endian float32, `dimension` values per vector, stored in ordinal order.
  - The ordinal of a vector is its line number in `keys.tsv`.
  - A complete `keys.tsv` line is the commit point. Vector and metadata bytes are written and flushed before it.
  - Bytes past the last complete line come from an interrupted append. They are uncommitted, and the next append truncates them (counted in `uncommittedBytesDiscarded`).
  - Committed bytes are never rewritten.
- **Objects:** the sidecar is written first, then the object is moved into place. The object file is the commit point.
- **Query:**
  - Exact cosine top-K (distance `1 - cos`, ties by key), with top-K in [1, 30].
  - Equality filters on filterable keys only.
  - The vectors file is streamed in 8 MiB chunks.
- **Writers:** one process writes a root at a time; the runner holds `<root>/.lock`.
- **Metadata lookup:** `VectorStore.getMetadata` returns stored metadata without vector data. The live backend sends GetVectors with `returnData=false`.

### Text objects

- **Key:** `texts/<index>/run_id=<graph run hex>/<sha256 hex>.json` in the RAG bucket (s3-layout-v1).
- **Body:** `{"textHash":"sha256:<hex>","renderedText":"..."}` (`embedding.SemanticTextObject`). It depends on the text only, so two documents with the same text share one object.
- **Provenance:**
  - run ID: the graph run
  - schema version: the template version
  - source: `fact-files/run=<hex>/<documentType>.jsonl`

### `embedding.EmbeddingBatchRunner`

It uses only the core `Embedder` port, the `ObjectStore` port, and the `VectorStore` port.

1. **Check pass, before any request.** Every document must pass these checks:
   - semantic-document-v1, the configured length, and the configured index
   - graph run, template version, and model version
   - its s3-vectors-metadata-v1 metadata
   - its vector key must be distinct

   Stored keys are looked up in groups of 100:
   - A stored key whose metadata names another text hash is refused as a forged collision.
   - Any refusal is `Left`, and no request is made.
2. **Resume.** A document whose vector key is stored is skipped. The key contains the text hash and the model version.
3. **Requests.**
   - At most `maxInputsPerRequest` texts per request.
   - At most `maxTokensPerRequest` conservatively estimated tokens (`ceil(characters / 3)` per text).
   - One index per request.
4. **Token cap.**
   - Before every attempt, the run stops (`STOPPED_AT_CAP`, resumable) when the ledger's tokens plus the request's estimate could pass the cap.
   - After every response, the usage-reported tokens are added, and the run stops when it reaches the cap.
   - The cap bounds the whole run: every invocation's ledger lines.
5. **Throttle.** A sliding 60-second window keeps requests within `requestsPerMinute` and tokens within `tokensPerMinute`.
6. **Retries.**
   - Transient failures are retried up to `retry.maxAttempts`, with full-jitter backoff.
   - The provider's Retry-After hint is honoured, up to `maxBackoffMs`.
   - A permanent failure stops the run (`STOPPED_ON_FAILURE`), and so does a transient one after the last attempt.
7. **Writes, in order.**
   1. One spend-ledger line per attempt.
   2. Each text to the object store.
   3. Each vector, with metadata whose `textS3Uri` points at that text.
8. **End of each invocation.** A new `manifests/attempt=NNN/` directory holds:
   - `embedding-run-manifest.json`: validated, with totals equal to the ledger's.
   - `run-ledger.jsonl`: RunLedger rows `manifest` (only when COMPLETED), `step#001`, `load#s3`, and `load#s3_vectors`.

| Path under the run root (`EmbeddingRunLayout`) | Content |
|---|---|
| `objects/` | local object store (texts under `objects/rag/texts/...`) |
| `vectors/` | local vector store |
| `spend-ledger.jsonl` | spend-ledger-v1, append-only across invocations |
| `manifests/attempt=NNN/` | per invocation; created new, never overwritten |

**Dry run (`dryRun`).** It takes no embedder, so it makes no request and writes nothing. For each index and in total, it reports:
- documents, already embedded, and pending
- pending characters
- conservative tokens (characters / 3) and typical tokens (characters / 4)
- requests, packed exactly as the run packs them
- seconds at the throttle
- dollars beyond the free allowance, after the ledger's tokens

## Vector subset and the in-process vector store (Phase 9)

The Phase 9 baseline is `switches.vectorBackend = inprocess`. The query service searches a
vector-subset-v1 snapshot of at most 10,000 vectors exactly (brute force) in memory. The S3 Vectors
adapter stays built and is tested against the fake only.

### s3-vectors-metadata-v2 on the port

- `VectorStore` has `putVectorsV2`, `queryVectorsV2`, `getVectorsV2`, and `getMetadataV2` beside the v1 methods. The rules are the same (`CheckedVectorStore`).
- v2 metadata replaces `textS3Uri` with `textKey`, the RAG-bucket object key only. A v2 record's `textKey` must name its own index and must not contain a known bucket name.
- A v1 method that meets v2 metadata fails, and so does a v2 method that meets v1. Nothing is converted silently.
- `VectorMatchV2` carries the cosine `distance`, `score = 1 - distance`, the key, the `textKey`, and the metadata.

### Subset builder (`vector.VectorSubsetBuilder`, `VectorSubsetMain`)

```
SCHOLARCHAIN_ENVIRONMENT=local SCHOLARCHAIN_RAG_BUCKET=<bucket> \
  sbt "storage/runMain scholarchain.storage.vector.VectorSubsetMain [--output-dir <new dir>]"
```

The builder makes no network call. All sizes and paths come from `vectorSubset`, `embedding`, `embeddingOutput`, `load`, and `spark.windows`.

**Inputs.** Each is pinned before use:
- the Phase 8 embedding manifest, whose SHA-256 must equal `vectorSubset.sourceManifestSha256`;
- the fact-files manifest it names, and the researcher-profile fact file;
- the load-files manifest of the same graph run, and its ResearcherMetrics CSVs (SHA-256, size, row count);
- the local vector indexes (layout, dimension, and counts as in the manifest; every vector's SHA-256 is checked when it is read);
- the known-answer query file, which must name the same graph run.

**Selection** (vector-subset-selection-v1, `vector.SubsetSelection`). Ties always break by ascending entity ID.
1. Every collaboration-path and topic-institution-summary vector.
2. Every known-answer entity.
3. Researchers. For each selection window and rank metric, take the top-N list of researchers by value. The lists are united round-robin by rank position until `maxResearchers`.
4. Communities. Per window, take the largest communities by size, united round-robin across windows until `maxCommunities`.
5. Papers. First the M_r works of the selected researchers, in researcher order. Then their representative works, until the total reaches `maxVectors`.

Only entities that have a vector are ranked. A larger total is refused.

**Conversion.** All selected v1 records go through `VectorMetadataV2Contract.convertAll(records, storage.ragBucket)` as one batch:
- a wrong bucket, a mix of buckets, or no configured bucket is refused;
- each record is re-validated as v2 for its index;
- vector keys stay the same;
- every text is read back by its `textKey`, and its hash is checked.

**Output.** A new folder, `<outputRoot>/run=<graph hex>/` by default. An existing folder is refused. The folder is written under a temporary sibling and then moved into place. It holds:
- `snapshot/`: `vector-subset-manifest.json`, plus `<index>/vectors.f32` and `<index>/metadata.jsonl`;
- `selection-record.jsonl`: one line per vector, with the rule that selected it;
- `subset-build-report.json`.

The selection hash covers the selection settings plus the SHA-256 of the known-answer file and of the load-files manifest.

### In-process store (`vector.InProcessVectorStore`, `vector.VectorSubsetSnapshot`)

- **Opening.** `InProcessVectorStore.open(config)` loads the snapshot once.
  - `serving.source = local` reads `serving.localDir`.
  - `s3` reads `serving.s3ManifestKey` from the RAG bucket. The bucket comes from `storage.ragBucket`, through the object store.
  - Without a location, the store refuses to start.
- **Load checks:**
  - the manifest contract;
  - the model version and dimension equal `embedding` (a mismatch is refused);
  - every index is configured, with its document type;
  - every file's SHA-256 and size equal the manifest;
  - every metadata line is valid v2 for its index;
  - keys are distinct, and counts equal the manifest.
- **Queries.** Exact cosine in double precision, ties by ascending key. Equality filters work on the filterable keys (`documentType`, `entityId`, `windowId`, ...). Top-K is at most `retrieval.vectorLimit`.
- **Writes.** Every put is rejected; the store is read-only.

### Text store (`objectstore.TextStore`)

`read(textKey, expectedTextHash)` works as follows:
- It checks the key with the v2 `textKey` rules.
- It reads the object from the RAG bucket. For S3 the bucket comes from configuration. For local runs it reads the `rag/` directory named by `serving.textLocalRoot`.
- It verifies the recorded `sc-sha256`, decodes the text object, and checks the text's hash against the vector's `textHash`.

### Uploads (AWS window only; tested against fakes)

- **`vector.SubsetUploader`** puts the snapshot files under the prefix of `serving.s3ManifestKey`, with the manifest last.
  - It puts each text under its `textKey`. A text whose recorded SHA-256 already matches is skipped without reading it.
  - A different object is a Conflict and is never overwritten.
  - It records object counts and bytes in RunLedger, under the subset run ID `sc:run:<manifest SHA-256>`: rows `step#001` and `load#s3`.
- **`vector.VectorUploadV2`** is the 8b S3 Vectors path. A check pass converts every vector of a local v1 index with the bucket rule before any write. Then it puts v2 records with the same keys and data.
- The Terraform index definitions must declare `textKey` (not `textS3Uri`) as non-filterable metadata for v2 uploads. That is `infra-engineer`'s change.

## Local graph backend, name index, and local audit store (Phase 9 step 3b)

### `graph.LocalGraphStore`

- Implements the same `GraphStore` port and templates (T1 to T9) as the Neptune adapter. It validates every request with the same `GraphTemplates`, so parameters, depth, result-count limits, ordering, and the T5 tie-break are the same. It is read-only: loads and load jobs are refused.
- It is loaded from the Phase 7 load files (`<load.outputRoot>/run=<hex>/`, listed in `load-files-manifest.json`), the CSVs Neptune bulk-loads, so IDs match.
- **Refusals.** The load is refused when any of these checks fails:
  - the manifest carries the current neptune-load contract (`neptune-load-v2`), and every file's size, SHA-256, row count, and neptune-load-v2 header match the manifest;
  - every value fits its column type, and every Researcher `nameKeys` value is a valid `;`-joined name-key list;
  - every relationship endpoint exists with its contract label;
  - node IDs are distinct across labels, and relationship IDs are distinct (checked by a 64-bit hash, where a repeat refuses);
  - the distinct node and relationship counts equal the manifest totals, per element and overall.

  Optionally, the manifest SHA-256 must also equal an expected value.
- **Compact representation.** Raw CSV records are kept in a few large byte arrays and parsed with the column types only when a template returns them.
  - Sorted ID arrays are searched by binary search. Researchers are numbered in ID order, so ID tie-breaks are integer comparisons.
  - Each window has compressed-sparse-row coauthor adjacency, sorted for T4.
  - There is a name-key index for T2 and a community-to-member index for T6.
  - T7 keeps the top 100 rows per metric and window.
  - AUTHORED, PUBLISHED_IN, and HAS_TOPIC are verified and counted but not kept.
- **T5.** A bounded breadth-first search (depth at most `maxPathDepth`) with the smallest-ID parent rule. It counts shortest paths up to the candidate cap. It returns Left when the search exceeds `queryTimeoutMs`.
- **Real data** (graph run `sc:run:e45b5aee…61dcb11`, manifest `1fc91986…acb4`):
  - 639,637 nodes and 1,961,975 relationships, equal to the manifest;
  - 19 files, 812,522,883 bytes read, 593,218,828 bytes of records kept;
  - 752 MiB heap used after load (after GC), with `-Xmx3g`;
  - load in 14.7 s, about 16 s of JVM wall time.
- **`graph.LocalGraphMain`** loads, reports, and times T1 to T9 on five parameter sets each. It writes `local-graph-report.json` to a fresh `<runtimeOutput.root>/local-graph/run=<hex>/attempt=NNN/`.
  - The heap bound comes from config: `localGraph.maxHeap` (default `3g`, range 64m to 3g, override `SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP`). The JVM must be started with an explicit `-Xmx` (or `-XX:MaxHeapSize=`) no larger than that bound, otherwise the run is refused. The check reads the explicit JVM argument (the last one wins, as in the JVM), not `Runtime.maxMemory()`, which reports a little less. The former `--max-heap` argument is refused.
  - The graph run comes from `--graph-run-id`, or from the configured vector subset manifest.
  - `--expect-manifest-sha256` pins the load manifest.
  - Run it in its own JVM, for example `java -Xmx3g -cp <storage runtime classpath> scholarchain.storage.graph.LocalGraphMain ...` (`-Xmx3g` is `config.localGraph.maxHeap.xmxOption`), never alongside `sbt check`.

### `graph.NameIndex`

- T2 semantics over every researcher, through any `GraphStore`: the core `NameKey.normalize` (name-key-v1) and an exact match on one element of the `;`-joined `nameKeys` String. There is no fuzzy match and no vector search.
- A query that ends in a DBLP homonym number (`Wei Wang 0003`) keeps only researchers whose DBLP person names carry that number. It never falls back to the other homonyms.
- It returns every candidate in ID order with the resolution-result-v1 candidate fields:
  - merge and identity status;
  - ORCID;
  - first institution (T9);
  - top all-years coauthors (T4);
  - all-years publication count (T3);
  - match basis.
- It also reports `candidateLimitReached`. Resolution status and reason codes are decided by the runtime resolver.

### `keyvalue.FileDynamoBackend` and `keyvalue.LocalAuditStore`

- These are the QuerySession and EvidenceBundle tables as append-only JSONL (dynamodb-items-v1 item lines), one file per table.
- The run folder is fresh: `<runtimeOutput.root>/audit/run=<label>/`, refused when it already exists.
- They are written through the same `KeyValueTable` code as the DynamoDB adapter, so the semantics are identical:
  - an identical write is Unchanged;
  - EvidenceBundle is IF_NOT_EXISTS, so different content is a Conflict and is never appended;
  - a QuerySession update appends a line, and on reopen the last line of a key wins.
- Other tables are refused.
- `LocalAuditStore.queryAudit` is the query-audit port below over the same files.

### `keyvalue.QueryAuditStore` (dynamodb-query-audit-v1)

- This port stores query-audit-v1 records and query-evidence-bundle-v1 bundles in the QuerySession and EvidenceBundle tables. It uses the core `dynamodb-query-audit-v1` items: `QueryAuditItem` (SK `audit`), `QueryEvidenceBundleHeaderItem` (SK `bundle`), and `QueryEvidenceRowItem` (SK = the evidence ID).
- There are two adapters, and both run the same code:
  - `KeyValueTables.queryAudit` over DynamoDB (tested against the in-memory fake only);
  - `LocalAuditStore.queryAudit` over the JSONL files.
- Writes:
  - `record(audit, bundleOption)` is the one call the workflow makes. It runs `QueryAuditContract.crossCheck`, writes the bundle (using the audit's `recordedAt`), and writes the audit item last, only once the bundle is complete. `putBundle` and `putAudit` are the separate steps.
  - Every item is IF_NOT_EXISTS. An identical rewrite is Unchanged; `recordedAt` on the header and rows is volatile. Different content is a Conflict and is never written.
  - Rows go first, as conditional creates in bounded batches. The header goes last, and only if every row is stored.
  - Before any write, `putBundle` checks the partition. It refuses the bundle, writing nothing, if it finds a dynamodb-items-v1 evidence row (mixed contract), an unknown item, a row of another bundle, or a header with different content.
- Reads:
  - `getAudit` reads the audit item by GetItem.
  - `getBundle` reads the header by GetItem on `bundle`, and the rows by a query with the prefix `sc:evidence:`; it never runs an unprefixed query. It then calls `QueryEvidenceBundleRows.assemble`.
  - `getBundle` refuses rows without a header (an interrupted write), missing, extra, misplaced, or foreign rows, and mixed partitions.
  - `readQuery` returns the audit plus the bundle it names, cross-checked.
- Bound: a bundle holds at most 999 items (`MaxBundleItems`), so its rows fit in one bounded query.
- Recovery: after a crash part-way through, writing the same bundle again finishes it (rows Unchanged, header Written).
- The dynamodb-items-v1 tables keep their behaviour. A v1 reader rejects the new items rather than misreading them, so an unprefixed v1 `querySession.query` on a partition that also holds an audit item returns Left. To read the v1 session row, use GetItem or the prefix `session`.

## Real-data preflight

```
sbt "storage/runMain scholarchain.storage.preflight.PreflightMain \
  --preflight target/load/run=<hex> --graph-run-dir target/graph/run=<hex>"
```

The preflight streams the files, makes no AWS call, and writes nothing. It prints a JSON report and
fails when there is any violation. It checks:

- Manifest and directories: the directories name the manifest's run, and `graph-run-manifest.json` names the same run.
- Files: every file is listed, and rows, bytes, and SHA-256 equal the manifest.
- CSV: exact headers, one record per LF line with no CR, label and type of the directory, required fields present, and typed values.
- IDs: node IDs are unique per label and across labels, relationship IDs are unique, and every start and end is a node of the right label.
- Researchers: `mergeStatus`, `identityStatus`, and `graphRunId` are present and valid.
- COAUTHORED_WITH:
  - `supportRowCount` equals the rows for that edge in the run's coauthor-edge-support table.
  - Every support edge exists.
  - Every representative work is a Work node.
- EntityLinkCache: every item is valid.

The support table is Snappy Parquet. `preflight.ParquetStrings` is a minimal read-only reader of
one string column:

- Codecs: UNCOMPRESSED, SNAPPY, GZIP.
- Data pages v1 and v2.
- Encodings: PLAIN and dictionary.
- Anything else is refused.

Before reading, it checks each Parquet file's SHA-256 against the run's `load-manifests/s3.json`.
ID sets use 128-bit SHA-256 fingerprints, which are exact up to a SHA-256 prefix collision.

## Cleanup procedure (human-run; no agent or adapter deletes data)

Cleanup runs only through `scripts/cleanup.sh` after explicit human invocation and a resource
inventory (docs/agents.md section 8). Per store:

- S3: objects are keyed by `run_id`. Remove a run's prefixes (`load-files/run_id=<hex>/`, `manifests/run_id=<hex>/`, `texts/<index>/run_id=<hex>/`) or the bucket through the reviewed cleanup script or Terraform destroy.
- DynamoDB: QuerySession expires by TTL (7 days). RunLedger, EvidenceBundle (audit), ArtifactRegistry, and EntityLinkCache are kept until their tables are destroyed by Terraform.
- Neptune: one graph run per cluster (guard). To load another run, a human resets the cluster or creates a new one through Terraform; then the loader runs again.
- S3 Vectors: indexes are versioned (`-v1`). A new embedding model or text gives new keys. Old indexes are removed by Terraform.
