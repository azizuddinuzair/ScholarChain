# sparkAnalytics: temporal coauthorship graph and graph analytics (Phase 6)

sbt project `sparkAnalytics`, rooted at `modules/spark`, owned by `spark-engineer`. It depends on `core` only.
It reads Hadoop and entity-resolution (ER) outputs only. It never reparses raw datasets and never reads
`evaluation/**`. It has no LLM, AWS SDK, or HTTP client.

The pipeline answers the three ScholarChain research questions with measures that stay separate:

- collaboration breadth: P, C, T, A, M, W;
- connectivity: components, paths, distances, coreness;
- bridging: the participation coefficient and cross-community degree.

There is no composite score.

## Running

```
sbt "sparkAnalytics/runMain scholarchain.spark.GraphPipelineMain --code-version <git sha> \
     --config config/local-placeholders.conf --master local[*] [--stages identity,coauthor,...]"
```

- Every parameter comes from the `spark` section of `config/scholarchain.conf` (owned by `domain-engineer`).
  This covers inputs, output root, checkpoint directory, partitions, checkpoint interval, windows, caps,
  iteration caps, path and benchmark rules, and distance sampling. Nothing tunable is hardcoded.
- **Location options (Phase 10, D71).** Every data location can also come from the command line. Each option
  overrides one configuration key, with the precedence argument > environment variable > file. The value is
  any Hadoop or Spark URI (`s3://`, `hdfs://`, `file://`) or a plain path. It is handed to the config loader
  as that key's environment variable, so it passes the same core validation as a configured value (for
  example, a location under `evaluation/` is refused). A blank value is refused, and so is an option the run
  does not read.

  | Option | Configuration key | Accepted by |
  |---|---|---|
  | `--er-run-dir` | `spark.inputs.erRunDir` | full pipeline |
  | `--hadoop-output-root` | `spark.inputs.hadoopOutputRoot` | full pipeline, `pair-crosscheck` |
  | `--output-root` | `spark.outputRoot` | full pipeline |
  | `--checkpoint-dir` | `spark.checkpointDir` | every run |
  | `--load-output-root` | `load.outputRoot` | `load-files` |
  | `--fact-file-root` | `embeddingOutput.factFileRoot` | `fact-files` |

- **Master.** The code sets no master of its own. `--master` is for local runs only. Under spark-submit, the
  master arrives as the `spark.master` property. Without either, Spark refuses to start ("A master URL must
  be set"), and `SparkSubmitEntrySuite` checks this. The driver prints `spark master <m>` once the session is up.
- **Data IO.** All data IO goes through the Hadoop `FileSystem` of each path (manifests, hashes, renames)
  and through Spark readers and writers. `java.io.File` is never used on a data path. The configuration
  file itself is read from the driver's local file system: it is configuration, not data.
- `SCHOLARCHAIN_ENVIRONMENT` must be set (any non-blank value; `local` for local runs). It is the only
  variable the repository configuration requires.
- Stages run in order. A stage list must include every earlier stage:
  `identity, coauthor, breadth, components, paths, communities, bridges, coreness, temporal, facts, export`.
- The driver heap comes from the build: `SCHOLARCHAIN_SPARK_DRIVER_MEMORY`, default 4g, set by `build-engineer`.
- For a real-data run, set `SPARK_LOCAL_DIRS` and the checkpoint directory to folders on the real disk under
  `target/`, never `/tmp`. On the development host `/tmp` is a 4.9 GB RAM-backed tmpfs, and shuffle files
  fill it.
- Exit codes:
  - 0: every invariant passed.
  - 3: the run completed and wrote its manifest, but an invariant failed (for example, an iteration cap was
    hit without convergence).
  - 2: usage or configuration error.
  - 1: an uncaught failure (for example, no master).

## spark-submit on EMR (Phase 10, D71)

The jar is built by `sbt sparkAnalytics/assembly` (part of `sbt packageJobs`). It is written to
`modules/spark/target/scala-3.3.7/scholarchain-spark-0.1.0.jar`. Spark, Hadoop and scala-library 2.13 are
Provided by the cluster and not bundled.

This is the exact EMR command for the full pipeline. It runs as an EMR step on `emr-spark-8.1.0`, and the
Phase 13 script fills in the `<...>` values:

```text
spark-submit \
  --master yarn \
  --deploy-mode cluster \
  --class scholarchain.spark.GraphPipelineMain \
  --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_ENVIRONMENT=<environment> \
  --files s3://<artifact bucket>/<release>/config/scholarchain.conf \
  s3://<artifact bucket>/<release>/scholarchain-spark-0.1.0.jar \
  --code-version <git sha> \
  --config scholarchain.conf \
  --er-run-dir s3://<data bucket>/er-decisions/run=<er run hex> \
  --hadoop-output-root s3://<data bucket>/hadoop \
  --output-root s3://<data bucket>/graph \
  --checkpoint-dir hdfs:///scholarchain/graph-checkpoints
```

- `--master yarn` is a spark-submit option. spark-submit passes it to the driver as `spark.master`. It is not
  an application argument, and the application has no `--master` here.
- In cluster mode, the driver runs in a YARN container. `--files` places `scholarchain.conf` in that
  container's working directory, which is where `--config scholarchain.conf` resolves.
  `spark.yarn.appMasterEnv.*` sets the one required variable in the driver's environment. Any other
  `SCHOLARCHAIN_*` override is passed the same way.
- The Hadoop run directory is derived from the ER run manifest, never configured:
  `<hadoop-output-root>/snapshot=dblp-<snapshot>/run=<hex>`.
- The checkpoint directory is on HDFS (cluster-local and temporary), away from the S3 outputs. The graph run
  directory under `--output-root` is never overwritten.
- The standalone stages use the same form, with their own options from the table above. For example,
  `--stages load-files --graph-run-dir s3://<data bucket>/graph/run=<hex> --load-output-root s3://<data bucket>/load`.
- Not run in Phase 10: the human decided at launch (cut line 3) that spark-submit is not run in this session.
  `SparkSubmitEntrySuite` proves the entry point instead. It starts `GraphPipelineMain.main` in a fresh JVM
  with the test classpath (which includes Spark and Hadoop, as on the cluster), as spark-submit would. The
  master is given only as the `-Dspark.master=local[2]` system property, which is the form spark-submit
  turns `--master` and `--conf` into. Every location is a `file://` URI on the `GraphFixture` sample. The
  working directory holds none of the config's relative defaults. The suite checks these results:
  - exit 0, `spark master local[2]`, and no failed invariant;
  - the printed graph run ID equals the one computed in the test JVM from the same configuration and inputs;
  - every output is under the URI locations, and nothing is under the working directory;
  - the table row counts and the coauthor edge set equal the in-process fixture run;
  - a second JVM with no master is refused (exit 1, "A master URL must be set").

## Shared implementation rules

- **Data API.** DataFrame/Row with explicit `StructType` schemas (`Schemas.scala`, plus a schema per job
  output). Scala 3 has no derived Spark encoders. Every output column is named after its core record field.
  `RecordRows` maps a written Parquet row back to its core record. Each table has a contract test: every
  written row passes the core validator and round-trips through the wire codec.
- **No driver collection of graph tables.** The driver receives only these:
  - aggregates, histograms, and convergence counters;
  - top-N lists with N from config: benchmark top-K, `2 x randomPairs` seeded researchers, `sampleSize`
    distance sources, `temporalDeltaTopK` (kept distributed and only counted);
  - the bounded benchmark paths (pairs x at most `maxDepth + 1` IDs, plus their hop edges);
  - at most 5 example notes per report item (the `HomonymExamples` and `MaxExamples` constants and the
    literal 5 limits), except the identity report's largest-merge-cluster list, which holds the 10 largest
    clusters (literal 10, `limit(10).collect()` at `IdentityJob.scala:1064-1065`); every row is listed in "Driver collects" below;
  - the per-window summary rows (one row per window).
- **Lineage.** `GraphColumns.materialize` takes an eager reliable checkpoint, to the configured
  `checkpointDir`, of any intermediate that later steps reuse. Plain `persist` keeps the full plan, and
  nested persisted plans made the driver run out of heap in step 3a.
- **Iterative jobs** (connected components, label propagation, coreness, BFS, path walk):
  - Every iteration takes one checkpoint (`Cut.step`): every `checkpointInterval`-th iteration takes a
    reliable checkpoint to `checkpointDir` instead of a local one, and every other iteration takes a local
    checkpoint.
  - A local checkpoint keeps its blocks in executor storage (in local mode, the driver JVM) until it is
    unpersisted; Spark's ContextCleaner otherwise frees them only after a driver GC (periodic GC every
    30 minutes by default). Each loop therefore releases the previous iteration's checkpoint once the
    next one is materialized (`Cut.release`), releases its loop-invariant adjacency tables when it ends,
    and the job releases each window's final table once it has materialized the union of all windows.
    Retained blocks are bounded by one table per loop, not by iterations x windows (added in step 4
    after the inspection of the failed local runs; `IterationMemorySuite`).
  - Reaching an iteration cap without convergence is recorded as a failed invariant in the run manifest.
    It is never silent.
- **Determinism.** Every tie-break is the smallest ID under Spark's binary string order. That order equals
  `String.compareTo` for the ASCII stable-ID alphabet. Seeded sampling orders by SHA-256 of `"<seed>:<id>"`,
  then by ID. The same inputs and config give the same logical output, and `DeterminismSuite` checks this.
- **Windows.** Every metric row carries `windowId`, `windowStartYear`, and `windowEndYear`. Windowed tables
  are partitioned by `window` (= window ID).
  - Inclusion rule: a work belongs to a window when its year is in [start, end].
  - A work with no year belongs to no window, including all-years. These works are counted
    (`yearlessWorksExcluded`).
  - Iterative jobs run once per window, so the window count multiplies their cost.
- **Provenance.** Every derived record carries one DBLP source reference keyed by the record's key, the DBLP
  snapshot, the graph run ID, and the graph policy version (`graph-v1`). Input nodes (Work, Venue, Topic,
  Institution) keep their source references and are re-stamped with the run and policy.
- **Graph run ID.** Computed from the input run IDs, the config hash, and the policy version. It includes no
  timestamp. The config hash excludes locations and pure performance settings (paths, partitions,
  checkpoint interval). A graph run directory is never overwritten.

## Inputs (job 1, `GraphInputs`)

| Input | Path (relative to the run directory) | Format | Schema version |
|---|---|---|---|
| DBLP works | `J01-dblp-extract/works/work-v2` | JSON Lines, Snappy | work-v2 |
| Source works | `J02-source-normalize/works/work-v2` | JSON Lines, Snappy | work-v2 |
| Author-paper | `J07-teams/author-papers/author-paper-v1` | JSON Lines, Snappy | author-paper-v1 |
| Publication teams (the only coauthorship input) | `J07-teams/teams/mention-team-v1` | JSON Lines, Snappy | mention-team-v1 |
| Venues | `J01-dblp-extract/venues/venue-v2` | JSON Lines, Snappy | venue-v2 |
| Profiles, topics, institutions | `J02-source-normalize/{profiles,topics,institutions}/…` | JSON Lines, Snappy | source-author-profile-v1, topic-v2, institution-v2 |
| ER decisions | `<erRunDir>/match-decision-v4/{researcher,work}/*.jsonl.gz` | gzip JSON Lines | match-decision-v4 |

- The Hadoop run directory is derived, never configured. It is the run named by the ER manifest's
  `pipeline-run`.
- J06 (`match-candidate-v4`, ER blocking candidates) and J08 (`mention-pair-candidate-v1`) are never read
  (Phase 6 human ruling "J07 teams only"). The fixture puts malformed decoys at both paths. Any read would
  fail the run.
- Input guards, each fatal:
  - The match-decision schema must be `match-decision-v4`, and the ER policy must equal config (`er-v1`).
  - Every row must carry its schema version and input run ID.
  - Decision entity kind, outcome, and policy must be as expected. The check is null-safe: a missing field
    counts as bad.
- Hadoop row counts are compared with `run-outputs.json` (invariant).
- All JSON is read with `FAILFAST`.

## Output layout

Under `<outputRoot>/run=<graph run hex>/`:

| Table | Path | Schema version | Partitioned by |
|---|---|---|---|
| researcher, work, venue, topic, institution | `nodes/type=<t>` | canonical-researcher-v3, work-v2, venue-v2, topic-v2, institution-v2 | none |
| authored, resolves-to | `edges/type=<t>` | authorship-v2, mention-resolution-v1 | none |
| coauthor, coauthor-support | `edges/type=<t>/window=<id>` | coauthor-edge-v3, coauthor-edge-support-v1 | window |
| community-link | `edges/type=community-link/window=<id>` | community-link-v1 | window |
| researcher-metrics | `metrics/type=researcher/window=<id>` | researcher-metrics-v3 | window |
| component-summary | `metrics/type=component-summary/window=<id>` | component-summary-v1 | window |
| community | `metrics/type=community/window=<id>` | community-v1 | window |
| distance-estimate | `metrics/type=distance-estimate/window=<id>` | distance-estimate-v1 | window |
| temporal-trend | `metrics/type=temporal-trend/window=<id>` | temporal-trend-v1 | window |
| researcher-temporal-delta | `metrics/type=researcher-temporal-delta` | researcher-temporal-delta-v1 | none (rows carry from and to windows) |
| path-evidence | `path-evidence/window=<id>` | path-evidence-v1 | window |
| researcher-, community-, path-, work-fact | `semantic-summaries/type=<t>-fact/window=<id>` | researcher-fact-v1, community-fact-v1, path-fact-v1, work-fact-v1 | window |
| load manifests | `load-manifests/{neptune,dynamodb,s3_vectors,s3}.json` | load-manifest-v1 | |
| run manifest | `graph-run-manifest.json` (written last) | graph-run-manifest-v1 | |

The spec layout lists `semantic-summaries/window=…`. The four fact records have different schemas, so each
one gets its own table, with a `type=` level as for nodes, edges, and metrics.

## Jobs

### Job 1: identity and authorship (`IdentityJob`)

- **Base identity.** The DBLP person name: the author string including its homonym number.
- **Merge graph.** One vertex per name. One edge per ACCEPTED researcher decision between two DBLP mentions
  with different names.
  - A decision on the LLM_ADJUDICATED path counts as UNRESOLVED, whatever its outcome (Phase 5 ruling).
  - UNRESOLVED, REJECTED, and CONFLICT decisions never merge.
- **Clusters.** Computed with large-star/small-star (`ConnectedComponents`). Guards, in order:
  1. size 1: UNMERGED;
  2. size > `maxMergeClusterSize`: REJECTED_OVERSIZE (names stay separate);
  3. a CONFLICT decision between two member names: REJECTED_CONFLICT (names stay separate);
  4. two or more different validated ORCIDs among the member names: REJECTED_ID_CONFLICT (names stay
     separate; Phase 6 repair 01, ruling H2). The ORCIDs are the ones a researcher would carry: the DBLP
     mentions' own ORCIDs and those of ACCEPTED-linked profiles and non-DBLP mentions;
  5. two or more member names with DIFFERENT DBLP homonym numbers (`Bin Li 0006`, `Bin Li 0017`, whatever
     the spelling of the base name): REJECTED_HOMONYM (names stay separate; ruling H1). Names that all
     share one number (spelling variants), plus names without a number, still merge;
  6. otherwise MERGED. Internal REJECTED pairs are counted, not blocking.

  The first guard that applies decides (`IdentityJob.mergeGuard`), so a cluster that meets several
  conditions is counted under the first one only. `mergeClustersWithTwoOrcids` and
  `mergeClustersWithTwoHomonymNumbers` count every cluster of two or more names that meets the H2 or H1
  condition, whatever guard decided it.
- **External links.** ACCEPTED links to a profile or to a non-DBLP mention attach a validated ORCID or
  OpenAlex ID (and the profile's institutions). They merge nothing.
- **Researcher ID.** `CanonicalResearcherId` (core).
- **Outputs.** Researcher, RESOLVES_TO (mention to researcher, with path, confidence, status, and decision
  counts), Work (DBLP; duplicates of one work ID are resolved deterministically and counted), AUTHORED,
  Venue, and Topic and Institution (ACCEPTED links only, nothing inferred).
- **Spark plan.**
  - Shuffles: the joins of mentions with decisions, the merge-graph components, and the per-name and
    per-researcher aggregations.
  - Every reused intermediate is checkpointed.
  - No broadcast of graph tables.
- **Invariants.** These include `everyDblpMentionResolves`, `authoredPointsToResearcher`,
  `authoredPointsToWork`, `researcherIdsDistinct`, `workIdsDistinct`, `mergeClustersConverged`,
  `mergedClustersHaveOneHomonymNumber` (H1), and `mergedResearchersHaveAtMostOneOrcid` (H2).
- **Counters.**
  - `researcherDecisionsLlmAdjudicatedTreatedUnresolved`: the number of decisions on the LLM_ADJUDICATED
    path, all treated as UNRESOLVED (a counter, not an invariant);
  - merge statuses (`mergeClusters.<status>`, one per status, zero included), names and mentions per status
    (`namesByMergeStatus.<status>`, `mentionsByMergeStatus.<status>`), up to 5 example clusters for
    REJECTED_ID_CONFLICT and REJECTED_HOMONYM as notes (`rejected{IdConflict,Homonym}ClusterExample<n>`,
    names and ORCIDs), and the cluster-size histogram (buckets 1, 2, 3–5, 6–10, 11–25, 26–100,
    101–1,000, >1,000);
  - homonym links: `acceptedLinksBetweenTwoHomonymNames`, split into `acceptedHomonymLinks{SameNumber,DifferentNumbers}`
    (decisions), `acceptedHomonymNamePairs{…}`, and `mergedClustersWithHomonym{…}`, with 5 examples each as
    notes:
    - SameNumber: the same homonym number spelled differently, likely one person;
    - DifferentNumbers: different numbers, which DBLP says are different persons.

### Job 2: coauthor graph per window (`CoauthorGraphJob`)

- **Input.** The J07 teams. Each team's mentions are resolved to researchers. The team of work w is its set
  of distinct researchers. Pairs are generated inside each team row (explode, then a filtered explode with
  `b > a`), so there is no self-join.
- **Self-pairs.** Two mentions of one researcher on one work form a self-pair. Self-pairs are counted per
  window and dropped.
- **Pair order.** Canonical (`researcherA < researcherB`).
- **Windows.** One broadcast join of the pairs with the (small) window table on year.
- **Edge aggregation.** After `repartition(partitions, windowId, a, b)`, edges are aggregated per
  (window, a, b):
  - `jointPublicationCount` = distinct works (pairs are unique per work);
  - first and last year = min and max over those works;
  - `representativeWorkIds` = up to `representativeWorkCap` works, most recent first, then by work ID.
- **Support table.** One row per (edge, work, year). `supportRowCount` = `jointPublicationCount`
  (invariant).
- **Shuffles.** The mention resolution join, the team re-aggregation, the repartition, and the edge
  aggregation.

### Job 3: breadth and team size (`BreadthJob`)

Measures per researcher and window, with n_w = distinct researchers on work w:

- **P_r**: works.
- **C_r**: distinct coauthors (the edge degree).
- **T_r** = Σ(n_w − 1), from the team records.
- **A_r** = T_r / P_r.
- **M_r** = max(n_w − 1), with every work that reaches it: sorted ascending, capped at `maxTeamWorkCap`,
  plus the full count `maximumTeamWorkCount`.
- **W_r** = Σ jointPublicationCount, from the edge table.

W_r equals T_r when every team is fully expanded into pairs. `researchersWithWeightedDegreeNotEqualT.<w>`
reports where they differ (invariant `weightedDegreeEqualsT.<w>`), with the cause: a team mention without a
researcher. The J07 teams are expanded in full, so 0 is expected.

Plan: two aggregations (teams exploded by researcher, and edges by endpoint) and one join.

### Job 4: connected components per window (`ComponentsJob`, `ConnectedComponents`)

- **Algorithm.** Large-star/small-star (Kiveris et al. 2014), once per window, over the researchers with a
  work in the window. A researcher with no coauthor there is a singleton.
- **Component ID.** `ComponentId.of(window, policy, smallest member)`.
- **Largest component.** Most members; ties go to the smallest ID.
- **Summary per window.** Count, largest size and fraction, singletons, bucketed size histogram,
  iterations, and convergence.
- **Plan.** Each round has about 4 shuffles and is cut from its lineage. The convergence test is two
  `except().isEmpty` checks.

### Job 5: paths and distance estimate, all-years window (`PathsJob`, `BoundedBfs`)

- **Benchmark pairs** (canonical order; source = the smaller ID). Three rules:
  - every pair among the top `benchmark.topK` researchers by all-years C_r (ties: smallest ID);
  - `randomPairs` pairs formed from the first `2 x randomPairs` all-years researchers in seeded order,
    paired consecutively;
  - configured explicit pairs whose two researchers exist. Unknown explicit pairs are counted and skipped.

  A pair chosen by several rules lists all of them. At most `paths.maxSources` distinct sources are
  searched. Pairs are admitted in the order explicit, top-K, random. The rest are counted
  (`benchmarkPairsDroppedBySourceCap`).
- **Search.**
  - One multi-source BFS by iterative frontier joins over the undirected all-years edges.
  - Hops are unweighted; depth ≤ `paths.maxDepth`.
  - A node's parent is the smallest-ID neighbour at the previous depth.
  - A target not reached is `NOT_CONNECTED_WITHIN_MAX_DEPTH`, recorded explicitly. It may still be
    connected farther away.
  - Paths are read back from the BFS tree by a distributed walk (≤ `maxDepth` broadcast joins of the tiny
    walk state). Only the bounded paths reach the driver.
  - Each hop carries the all-years edge's weight, years, and representative works (invariant
    `pathHopsHaveEdges`).
- **Distance estimate.**
  - BFS from `distance.sampleSize` sources in the largest all-years component, chosen in seeded order and
    truncated at `distance.depthCap`.
  - Output: a histogram of (source, target) pairs by distance, the estimated average path length, and the
    90th-percentile effective diameter (the smallest d covering ≥ 90% of reached pairs).
  - `unreachedWithinCap` = sourcesUsed x (componentSize − 1) − reached. `truncated` is true when it is
    above 0.
  - **Limits:** this is a sample of sources, not all pairs. Both statistics ignore unreached pairs, so they
    are lower bounds when the estimate is truncated. Exact all-pairs shortest paths are never computed.
- **Memory.** The visited set holds at most sources x reached nodes rows (for example 50 x 163k ≈ 8M on the
  Phase 5 run) and stays distributed. Every expansion is checkpointed.

### Job 6: communities per window (`CommunitiesJob`, `LabelPropagation`)

- **Algorithm.** Synchronous label propagation weighted by `jointPublicationCount`, once per window.
  - Every researcher starts with its own ID as label.
  - In each iteration, every vertex takes the label with the largest total vote. Votes are:
    - each neighbour's label, weighted by the edge;
    - its own current label, weighted by its largest incident edge weight (self-vote).
  - Ties go to the smallest label.
  - The run stops at zero changes or at `iterations.labelPropagation`. Changes per iteration are counters
    (`communityChanges.<w>.iterationNNN`).
- **Why the self-vote.** Plain neighbour-only synchronous LPA swaps the labels of every two-researcher
  component forever, and the graph has thousands of them. With the self-vote, a pair settles on its smaller
  ID in one iteration.
- **Outputs.**
  - membership: `communityId` and `communitySize` on the researcher metrics rows;
  - community-v1: label, component, members, internal edges and weight, and cross-community edge count;
  - community-link-v1: cross-community edges aggregated per community pair (`communityA < communityB`).
- **Community ID.** `CommunityId.of(window, policy, label)`.
- **Invariant.** A community lies inside one component and holds one label.
- **Limitations.**
  - Synchronous LPA can oscillate. That is reported as a failed `communitiesConverged.<w>`, never silently.
  - The result depends on the self-vote rule and the smallest-label tie-break.
  - Community IDs are not aligned across windows. Each window is computed independently.

### Job 7: bridges per window (`BridgesJob`)

- **Measures.** k_r is the number of distinct coauthors of r. k_rc is the number of them in community c,
  r's own community included.
  - PC_r = 1 − Σ_c (k_rc / k_r)², computed exactly as (k_r² − Σ k_rc²) / k_r². PC_r is 0 when k_r = 0.
  - `crossCommunityDegree`: coauthors outside r's community.
  - `distinctOtherCommunityCount`: distinct other communities among r's coauthors.
  - `bridgeScore` = PC_r.
- **Limitations.**
  - PC depends on the LPA communities, including their tie-breaks and possible non-convergence.
  - It is not path-based: no betweenness in Phase 6, and `approximateBetweenness` stays null.
  - It is 0 for a researcher with one coauthor, and at most 1 − 1/k_r in general, so read it alongside C_r.
  - It is unweighted.
- **Plan.** Two joins of the edge endpoints with membership, and two aggregations.

### Job 8: coreness per window (`CorenessJob`, `Coreness`)

- **Algorithm.** Iterative neighbour h-index (Montresor et al. 2013; Lü et al. 2016).
  - Start at the degree (distinct coauthors).
  - Then core(v) = min(core(v), h-index of the neighbours' estimates), synchronously, until no estimate
    drops or `iterations.kCore` is reached.
  - At the fixed point each estimate is the coreness. Without convergence the estimates are upper bounds
    (failed invariant `corenessConverged.<w>`).
- **Isolated researchers.** Coreness 0.
- **Plan.** One join and one aggregation (`collect_list` of neighbour estimates per vertex) per iteration.

### Job 9: temporal (`TemporalJob`)

- **Trend table** (the required temporal output), one row per window:
  - researchers with a work in the window;
  - team works dated in the window;
  - AUTHORED edges of those works;
  - coauthor edges;
  - mean and max team size (distinct researchers);
  - largest-component fraction;
  - community count;
  - mean coreness;
  - the yearless-works count.
  It is assembled from per-window aggregates (one small collect per measure).
- **Deltas.** The top `temporalDeltaTopK` researchers by all-years C_r (ties: smallest ID; rank 1-based).
  - One row per pair of consecutive dated windows (by start year).
  - Each side holds C_r, A_r, M_r, coreness, PC_r, and largest-component membership.
  - A side is null when the researcher has no work in that window. Rows with both sides null are counted
    and not written.
  - Community membership is not compared, because community IDs are not aligned across windows.
  - The top-K is a distributed `orderBy().limit()`. Ranks come from a window function over those K rows
    only.

### Job 10: semantic-context facts (`FactsJob`)

- Structured records only: IDs, metrics, and ranked lists. No prose and no LLM. Rendering is Phase 8.
- Every ranked or sampled list holds at most `representativeWorkCap` entries. That is the only configured
  list cap, so it also caps top coauthors, venues, and members. A dedicated key would need
  `domain-engineer`.
- **researcher-fact.** Per (window, researcher):
  - top coauthors by joint works;
  - top venues by works;
  - representative works, most recent first;
  - topics of the window's works (ACCEPTED work links only);
  - institutions (ACCEPTED profile links only).
- **community-fact.** Top members by C_r, venues, works, and topics over the members' works, plus the
  cross-community edge count.
- **path-fact.** From the job 5 records: display names, total joint works, first and last year, and the
  hops' representative works.
- **work-fact.** One row per window containing the work's year: title, venue, distinct canonical authors in
  author-position order, team size, and topics.

### Job 11: export (`ExportJob`, `GraphPipeline`)

- Every table is already written as partitioned Parquet by the stage that produced it, with
  `SaveMode.ErrorIfExists`.
- **Load manifests.** One per store:
  - Neptune: nodes, AUTHORED, RESOLVES_TO, coauthor, community, community-link, researcher metrics;
  - DynamoDB: metrics, summaries, communities, distance, trend, deltas, path evidence, coauthor support;
  - S3 Vectors: the four fact tables;
  - S3: every table.
- Each manifest lists, per table: path (relative to the output root, starting `run=<hex>/`), schema
  version, partition columns, row count (read back from the Parquet), and every data file with its
  SHA-256 and size. Files are hashed by streaming them through the driver.
- **Run manifest** (written last). It holds:
  - the graph run ID;
  - the input run IDs and schema versions (fails unless `match-decision-v4` and `er-v1`);
  - the config hash, code version, windows, and algorithm parameters;
  - every counter and invariant;
  - per-Spark-stage metrics from a `SparkListener` (tasks, shuffle read and write bytes, duration). These
    are best effort, because listener events are asynchronous.
- **Integrity invariants** (anti-join counts):
  - coauthor edges point to Researcher nodes;
  - support rows point to Works;
  - metrics rows point to Researchers;
  - community links point to communities of their window;
  - path researchers have nodes;
  - every table named by a load manifest was written.
- Format conversion and loaders are Phase 7.

## Phase 7 stage `load-files` (`LoadFilesJob`)

```
sbt "sparkAnalytics/runMain scholarchain.spark.GraphPipelineMain --stages load-files \
     --graph-run-dir target/graph/run=<hex> --config config/local-placeholders.conf --master local[2]"
```

- Runs alone. It needs no code version and reads an existing, accepted graph run. It never writes inside the
  run directory.
- **Inputs, all verified before any row is read:**
  - The graph run ID comes from `graph-run-manifest.json`. It is never recomputed from the current
    configuration (Phase 7 repair 01, ruling H4).
  - A run with a failed invariant is refused.
  - Tables come from `load-manifests/s3.json`: path, schema version, files, sizes, and SHA-256s. Every listed
    file is re-hashed, and Spark reads exactly those files. Each table's row count must equal the manifest.
- **Output**, under `scholarchain.load.outputRoot` (default `target/load`) at `run=<hex>/` (core
  `LoadFilesLayout`):
  - `neptune/nodes/<Label>/part-NNNNN.csv` and `neptune/edges/<TYPE>/part-NNNNN.csv`: core
    `neptune-load-v2` (Phase 14 window repair 05; v1 files are refused by the core manifest check), built
    only with the core row builders. RFC 4180, UTF-8, LF, a header in every part file, rows sorted by
    `:ID`. Headers come from `NeptuneLoadContract` and use only openCypher scalar types
    (`NeptuneLoadContract.OpenCypherScalarTypes`: String, Int, Long, Double, Bool); there is no array type,
    because the Neptune openCypher bulk loader rejects array headers. `Researcher.nameKeys` is one
    `nameKeys:String` value holding the name keys joined by `;` (core `NameKey.encodeList`, decoded with
    `NameKey.decodeList`); name-key-v1 normalization guarantees no key contains `;`. No keys gives an
    empty field (absent property).
  - `dynamodb/EntityLinkCache.jsonl`: `dynamodb-items-v1`, non-UNMERGED mentions only
    (`EntityLinkCacheItem.include`), sorted by mentionId and then researcherId.
  - `load-files-manifest.json`, written last: every file with rows, bytes, and SHA-256, the source graph run
    ID, and the contract versions.
- **Sources.**
  - Researcher and AFFILIATED_WITH: `researcher`.
  - Work, PUBLISHED_IN, and HAS_TOPIC: `work`.
  - Venue, Topic, and Institution: their node tables.
  - ResearcherMetrics and HAS_METRICS: `researcher-metrics`.
  - AUTHORED: `authored`.
  - COAUTHORED_WITH: `coauthor`, one relationship per window, ID = edgeId.
  - EntityLinkCache: `resolves-to`.
- **CR and LF (ruling H3).** In every Neptune string property, each CR and each LF becomes one space before
  writing. The changed values are counted per element. Commas, double quotes, and non-ASCII are kept and
  quoted per RFC 4180 (embedded quotes doubled). Every CSV record is therefore one physical line.
- **Checks.** These all run before anything is written. A violation throws, and nothing is written.
  - Every row encodes under the core contract.
  - Node IDs are unique per label and across labels. Relationship IDs are unique per type and across types.
  - Every relationship's start and end ID is a node of its contract labels.
  - EntityLinkCache keys are unique.
- **Writes.**
  - The run directory must not exist, and must not lie inside (or contain) the graph run directory.
  - Spark writes into `.staging-run=<hex>` beside it, which must not exist either. Part files are renamed
    into place with the raw file system, so no checksum files are written. Then the staging directory,
    which holds only this invocation's Spark marker and checksum files, is removed.
  - No pre-existing path is deleted or overwritten.
- **Plan.**
  - Each element's encoded lines are persisted `DISK_ONLY`. The checks are counts, `distinct`, and
    `subtract`. Writing is a `sortByKey` into ceil(rows / 250,000) files (at least 1, at most
    `spark.partitions`).
  - The driver holds only counts, up to 5 examples per violated check, and file listings. Files are hashed
    by streaming.
  - Same inputs give byte-identical files (observed on the accepted run).
- **Tests.** `LoadFilesSuite` covers the H3 replacement, CLI parsing, layout and manifest (rows, bytes,
  SHA-256, no stray files), and an RFC 4180 parse-back of every line. It also covers counts against the
  source tables, endpoints, ID equality with Spark output, and COAUTHORED_WITH values against the edges. It
  also covers the openCypher header rule on every written node and edge header (no `[]`, scalar types
  only), the nameKeys round trip through `NameKey.decodeList` and `NameKey.encodeList`, EntityLinkCache selection, the overwrite and inside-run refusals, source tampering,
  hostile titles, a contract failure, and a dangling PUBLISHED_IN.

## Phase 8 stage `fact-files` (`FactFilesJob`)

```text
GraphPipelineMain --stages fact-files --graph-run-dir <graph run dir> [--config <file>] [--master <m>]
```

- **Inputs.** Like `load-files`, it runs alone on an accepted graph run. The graph run ID comes from
  `graph-run-manifest.json`. Every table it reads is verified file by file (size and SHA-256) and by row
  count against `load-manifests/s3.json` before a row is read:
  - the fact tables `researcher-fact`, `community-fact`, `work-fact`, `path-fact`, `institution`, `topic`;
  - the joined tables of ruling H2 (Phase 8 repair 01): `researcher`, `venue`, `path-evidence`.
  - The all-years window ID is `spark.allYearsWindowId`. It must be a window of the graph run manifest and
    cover every other window there.
- **Selection.** One fact-file-v1 row per:
  - all-years researcher fact;
  - all-years community fact;
  - all-years work fact (ruling H1: works without an author team have none);
  - path fact;
  - institution node and topic node (these carry the all-years window ID).
- **H2 joins** (only here; the templates never join):
  - researcher identity fields: `mergeStatus`, `identityStatus`, `mergeClusterSize`, `identityConfidence`;
  - paper author display names, the first 25 of `authorResearcherIds` in order, plus `authorCount`;
  - venue names for papers and for community top venues (a venue without a node is omitted);
  - path hops from `path-evidence`.
  - A researcher fact without a node, an author without a display name, or a path fact without evidence
    is a contract failure. Such rows are never dropped silently.
- **Output.** `<embeddingOutput.factFileRoot>/run=<graph run hex>/<document type>.jsonl` plus
  `fact-files-manifest.json`, which is written last.
  - The manifest lists each file's rows, bytes and SHA-256, every source table with the files it
    verified, and the 16 field sources.
  - Rows are sorted by entityId, one compact JSON object per line.
  - The output holds no clock or path, so a re-export is byte-identical.
- **Checks before writing:**
  - every row passes the core fact-file-v1 validator;
  - entity IDs are unique per file;
  - each file's row count equals its selected source rows.
  - Any violation throws, and nothing is written.
- **Writes.** The run directory and `.staging-run=<hex>` must not exist. Sorted part files go to
  staging. Each final file is their concatenation in partition order, streamed and hashed. Staging is
  then removed.
- **Driver.** It holds counts, up to 5 examples per check, and file listings.

## Phase 8 stage `pair-crosscheck` (`PairCrosscheckJob`)

```text
GraphPipelineMain --stages pair-crosscheck --graph-run-dir <graph run dir> [--crosscheck-root <dir>]
                  [--config <file>] [--master <m>]
```

- **Read-only.** The human explicitly allowed this cross-check. Coauthor edges are still built only
  from J07 teams (Phase 6 ruling), and nothing here feeds a graph table.
- **Inputs.**
  - The J08 `mention-pair-candidate-v1` output of the Hadoop run recorded in the graph run manifest
    (`inputRuns.hadoop`), under `spark.inputs.hadoopOutputRoot`. Each row's schema version and run ID are
    checked, and the record count is checked against `run-outputs.json`.
  - The graph run's `resolves-to`, `coauthor-support` and `coauthor` tables, verified against `s3.json`.
- **Method.**
  - Each J08 mention is mapped to its researcher. Unresolved mentions are counted and set aside, never
    force-mapped.
  - Self-pairs are dropped and counted, and pair order is canonicalized.
  - Yearless works fall outside the all-years window. They are counted and set aside.
  - The rest is reduced to distinct (pair, work) keys and compared with the all-years support rows. Per
    pair, distinct J08 works are compared with the edge's `jointPublicationCount`.
  - The largest J08 team is checked key by key.
- **Output.** `<crosscheck root, default target/crosscheck>/run=<graph run hex>/pair-crosscheck.json`, in
  the module-internal format `pair-crosscheck-v1`. It is never overwritten.
  - It holds the counts, up to 5 sorted examples per disagreement, the inputs, and `agreement`.
  - The exit code is 3 when `agreement` is false.

## Partitioning and driver memory

- `spark.sql.shuffle.partitions` = `spark.partitions` (default 16 for the bounded local run). The coauthor
  pairs are repartitioned by (window, a, b). No other explicit repartition or coalesce is used. The only
  tables built from driver rows are the tiny summaries, and each is a single-partition `parallelize`.
- **Broadcasts.** The window table (≤ a few rows), the benchmark pair, hop-key, and walk-state tables
  (bounded by config), and nothing else.
- **Driver memory.** Bounded by the collect rules above. On the Phase 5 data, the largest driver objects
  are query plans. Reliable checkpoints keep them small.

## Driver collects (Phase 10, D19)

The table lists every Spark action in `src/main` that returns rows to the driver: `collect`, `take`, `first`,
and `toLocalIterator` (there are no `toLocalIterator`, `collectAsList`, `takeAsList`, `takeOrdered`, or
`top` calls). Lines are in `modules/spark/src/main/scala/scholarchain/spark/`. Same-named calls on Scala
collections (for example `Vector.collect { case ... }`) are not Spark actions and are not listed.

In the table, W is the number of configured windows (`spark.windows`, 4 by default), and S is the number of
merge statuses (6). B is the number of size buckets (8: 1, 2, 3–5, 6–10, 11–25, 26–100, 101–1,000, >1,000).
Pairs is the number of admitted benchmark pairs: at most C(`benchmark.topK`, 2) + `benchmark.randomPairs` +
the number of `benchmark.explicitPairs`, with at most `paths.maxSources` distinct sources.

| Call site | Call | Returns | Why it is bounded |
|---|---|---|---|
| `IdentityJob.scala:127` | `limit(5).collect()` | example homonym link name pairs (notes) | `HomonymExamples` = 5, per tag (2 tags) |
| `IdentityJob.scala:157` | `limit(5).collect()` | example merged clusters with homonyms (notes) | `HomonymExamples` = 5, per tag (2 tags) |
| `IdentityJob.scala:467` | `limit(5).collect()` | example homonym links (notes) | literal 5 |
| `IdentityJob.scala:836` | `limit(5).collect()` | example dropped duplicate work records (notes) | literal 5 |
| `IdentityJob.scala:982` | `groupBy(mergeStatus).count().collect()` | names per merge status | aggregate, ≤ S rows |
| `IdentityJob.scala:988` | `groupBy(mergeStatus).count().collect()` | mentions per merge status | aggregate, ≤ S rows |
| `IdentityJob.scala:1012` | `limit(5).collect()` | example REJECTED_ID_CONFLICT and REJECTED_HOMONYM clusters (notes) | `HomonymExamples` = 5, per status (2 statuses) |
| `IdentityJob.scala:1028` | `groupBy(mergeStatus).count().collect()` | clusters per merge status | aggregate, ≤ S rows |
| `IdentityJob.scala:1055` | `groupBy(bucket).count().collect()` | cluster-size histogram | aggregate, ≤ B rows |
| `IdentityJob.scala:1065` | `limit(10).collect()` | the 10 largest merge clusters (notes) | literal 10 |
| `CoauthorGraphJob.scala:103` | `agg(sum).first()` | self-pairs dropped over all works | aggregate, 1 row |
| `CoauthorGraphJob.scala:188` | `groupBy(windowId).agg.collect()` | edges and joint-publication sum per window | aggregate, ≤ W rows |
| `CoauthorGraphJob.scala:194` | `groupBy(windowId).agg.collect()` | support rows and distinct rows per window | aggregate, ≤ W rows |
| `CoauthorGraphJob.scala:201` | `groupBy(windowId).agg.collect()` | self-pairs per window | aggregate, ≤ W rows |
| `CoauthorGraphJob.scala:208` | `groupBy(windowId).count().collect()` | team works per window | aggregate, ≤ W rows |
| `BreadthJob.scala:110` | `groupBy(windowId).agg.collect()` | researchers and W_r ≠ T_r count per window | aggregate, ≤ W rows |
| `ComponentsJob.scala:98` | `agg(...).first()` | researchers, components, and singletons in one window | aggregate, 1 row per window |
| `ComponentsJob.scala:102` | `orderBy.limit(1).collect()` | the largest component (ID, size) of one window | `limit(1)` |
| `ComponentsJob.scala:109` | `groupBy(bucket).count().collect()` | component-size histogram of one window | aggregate, ≤ B rows |
| `PathsJob.scala:201` | `orderBy.limit(topK).collect()` | top-K researcher IDs by all-years C_r | `spark.benchmark.topK` |
| `PathsJob.scala:212` | `orderBy(seeded).limit(2 x randomPairs).collect()` | seeded researcher IDs for random pairs | 2 x `spark.benchmark.randomPairs` |
| `PathsJob.scala:222` | `where(id in explicit).collect()` | which explicit-pair researchers exist | ≤ 2 x the number of `spark.benchmark.explicitPairs` |
| `PathsJob.scala:298` | `join(broadcast(hop keys)).collect()` | the all-years edges on the benchmark path hops | ≤ pairs x `spark.paths.maxDepth` rows |
| `PathsJob.scala:453` | `where(cur is null).collect()` | the walked benchmark paths | ≤ pairs rows, each ≤ `maxDepth` + 1 IDs |
| `PathsJob.scala:472` | `limit(1).collect()` | the largest all-years component (ID, size) | `limit(1)` |
| `PathsJob.scala:480` | `orderBy(seeded).limit(sampleSize).collect()` | distance-estimate source IDs | `spark.distance.sampleSize` |
| `PathsJob.scala:492` | `groupBy(dist).agg.collect()` | distance histogram | aggregate, ≤ `spark.distance.depthCap` rows |
| `CommunitiesJob.scala:208` | `groupBy(windowId).agg.collect()` | community counts, guard failures, largest, singletons | aggregate, ≤ W rows |
| `BridgesJob.scala:87` | `groupBy(windowId).agg.collect()` | researchers with PC > 0 and with cross-community degree | aggregate, ≤ W rows |
| `CorenessJob.scala:50` | `groupBy(windowId).agg(max).collect()` | maximum coreness per window | aggregate, ≤ W rows |
| `TemporalJob.scala:76` | `groupBy(windowId).agg.collect()` (`byWindow`, called 6 times) | per-window trend measures | aggregate, ≤ W rows per call |
| `FactsJob.scala:320` | `where(id in pathIds).collect()` | display names of path researchers | ≤ pairs x (`maxDepth` + 1) rows |
| `PairCrosscheckJob.scala:111` | `orderBy.limit(5).collect()` (`examples`) | sorted examples of each disagreement kind | `MaxExamples` = 5 per call |
| `PairCrosscheckJob.scala:277` | `orderBy.limit(1).collect()` | the largest J08 team | `limit(1)` |
| `LoadFilesJob.scala:505` | RDD `take(5)` | example contract errors per element | `MaxExamples` = 5 |
| `LoadFilesJob.scala:520` | RDD `take(5)` | example duplicate IDs per element | `MaxExamples` = 5 |
| `LoadFilesJob.scala:551` | RDD `take(5)` | example relationship ends without a node | `MaxExamples` = 5 |
| `FactFilesJob.scala:548` | RDD `take(5)` | example fact-file-v1 contract errors per file | `MaxExamples` = 5 |
| `FactFilesJob.scala:563` | RDD `take(5)` | example duplicate entity IDs per file | `MaxExamples` = 5 |

Other driver-side actions return only a scalar:

- `count()` (counters and invariants);
- RDD `fold` (row, error, and replacement tallies in `LoadFilesJob` and `FactFilesJob`);
- `Dataset.isEmpty`, which reads at most one row (`ConnectedComponents.scala:78` convergence test,
  `BoundedBfs.scala:75` and `:94` frontier tests).

The driver also reads small JSON manifests and streams data files through SHA-256 with the Hadoop
`FileSystem`, one buffer at a time. No graph table is collected. The only tables built from driver rows are
the tiny summaries, the bounded benchmark tables, and the distance sources (single-partition `parallelize`).

## Tests (`src/test`)

- **Fixture.** `GraphFixture` is a hand-checkable fixture: two dense groups joined by one bridge
  researcher, a separate small component, a single-author-only researcher, a 4-author paper, a pair
  repeated across years, a yearless work, and merge, UNRESOLVED, CONFLICT, oversize, and LLM-path cases.
  Its expected values are computed by hand in the suites' comments.
- **Suites.**
  - `IdentitySuite`, `CoauthorBreadthSuite`, `ComponentsSuite`: jobs 1–4.
  - `PathsSuite`, `CommunitySuite`, `TemporalFactsSuite`: jobs 5–10.
  - `AlgorithmsSuite`: small known graphs for LPA, coreness, BFS, pair admission, and distance statistics.
  - `OutputContractSuite`: every table maps to a valid core record.
  - `ExportSuite`: load manifests, file hashes, row counts.
  - `DeterminismSuite`: two runs give identical sorted output.
  - `SettingsAndGuardSuite`: config wiring and input guards.
  - `MergeGuardSuite`: the repair-01 merge guards on the shared fixture plus 16 single-author works
    (REJECTED_HOMONYM, REJECTED_ID_CONFLICT, the guard order, same-number and same-ORCID merges, and
    CONFLICT-only and REJECTED-only pairs that stay UNMERGED, with the merge-graph edge count).
  - `FactFilesSuite`: Phase 8 fact files, covering:
    - hand-checked counts per type, sort order, and the manifest against `s3.json`;
    - every value against its source row, plus the H2 joins (identity, author names, venue names, hops);
    - byte-identical re-export;
    - refusal of an existing root, an unknown window, or a tampered joined table;
    - the 25-author cap on a 30-author work, and a missing author node as a contract failure.
  - `SparkSubmitEntrySuite` (Phase 10, D71): the location options (parsing, the accepted options per run,
    blank values, precedence over the environment, URIs through core validation, and refusal of
    `evaluation/`), and the spark-submit entry in a child JVM (see "spark-submit on EMR").
  - `PairCrosscheckSuite`: the J08 cross-check on a J08 output derived from the fixture teams, covering:
    - hand-checked counts (28 pairs, 1 self-pair, 1 yearless pair, 25 keys, 19 pairs) and the largest team;
    - a hand-made disagreement (one key only on each side, one count difference);
    - an unresolved mention;
    - the J08 count, schema and run-ID guards;
    - no overwrite.
