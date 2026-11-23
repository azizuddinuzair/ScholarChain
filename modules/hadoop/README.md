# ScholarChain Hadoop module

MapReduce jobs J01 to J09 turn the raw DBLP XML and enrichment snapshots into normalized,
provenance-carrying records, blocking groups, match candidates, author teams, and coauthor pair
candidates. Per-job contracts (inputs, keys, partitioners, reducers, counters, rejects, outputs)
are in [`JOBS.md`](JOBS.md). This file covers how to run the chain, and how it bounds large teams
and skewed keys.

## Entry points

| Entry point | Use | Configuration |
|---|---|---|
| `scholarchain.hadoop.pipeline.LocalBoundedPipeline` | Local bounded run through Hadoop's local job runner, inputs under `pipeline.local.inputRoot`, output under `pipeline.local.outputRoot` (see `JOBS.md`) | `config/local-placeholders.conf` |
| `scholarchain.hadoop.pipeline.PipelineDriver` | Cluster driver (D68): a Hadoop `Tool` run through `ToolRunner`; runs J01 to J09 in order as real MapReduce jobs on whatever cluster its Hadoop configuration names (YARN on EMR) | arguments, plus the HOCON file named by `SCHOLARCHAIN_CONFIG_FILE` or `--config-file` |

Both use `Pipeline.execute`, so they build the same run manifest and run the same job chain.

### Cluster driver

- **Inputs and outputs** are Hadoop URIs from the arguments (`s3://`, `hdfs://`, `file://`). All
  data IO goes through the Hadoop `FileSystem` of each path. Nothing reads data with `java.io.File`.
  The master and every path come from the Hadoop configuration and the arguments.
- **Input names.** An input path relative to `--input-root` is named by that relative path in the
  run manifest, so the run ID does not depend on where the inputs are stored. An absolute path or
  URI is used and named exactly as given.
- **Run ID and snapshot.** These come from the run manifest. The run ID hashes the input snapshots,
  the configuration hash, the compiled-code digest, and the attempt number. Output goes to
  `<output-root>/snapshot=dblp-<dblp snapshot>/run=<run ID hex>/<stage>/<output>/`.
- **Fail-if-exists.** An existing run root, stage directory, or job output directory is refused
  before anything is written to it. Nothing is reused, overwritten, or deleted. To run again, use
  a new `--attempt`.
- **Run outputs.** The driver writes `run-manifest.json` and `run-outputs.json` under the run root.
  `run-outputs.json` lists each job's `scholarchain` and `scholarchain.detail` counters and the
  record count and content digest of each output. Each job also writes `_counters.json` in its
  stage directory. The driver prints the run ID, the run root, and each job's counters to stdout.
- **Exit codes.** 0 means success and 2 means bad arguments. Any other failure (a missing input, an
  existing output, a failed job) is thrown, so `hadoop jar` exits non-zero.
- **Equivalence test** (`PipelineSuite`). The driver runs in local mode from `file://` URIs on the
  repository samples. It gets the same run ID as the local bounded pipeline on the same samples.
  Its counters, record counts, and content digests match job by job, and its `run-outputs.json` is
  identical. A second run into the same output root is refused.

### Packaging

`sbt packageJobs` (`hadoop/assembly`) builds
`modules/hadoop/target/scala-3.3.7/scholarchain-hadoop-0.1.0.jar`:

- Hadoop is `Provided`, so it is not bundled; the cluster supplies it.
- The Scala libraries are bundled.
- `verifyHadoopClasspath` keeps AWS SDK, hadoop-aws, and LLM clients off the classpath.
- The module has several main objects (`LocalBoundedPipeline`, `OutputDigest`, `PipelineDriver`).
  The jar manifest therefore names no Main-Class, and the main class is given on the command line.

### EMR command line

Run this on the EMR primary node, or as the command of a `command-runner.jar` step. The Phase 13
script calls exactly this form. Placeholders are in angle brackets.

```text
hadoop jar <local path>/scholarchain-hadoop-0.1.0.jar scholarchain.hadoop.pipeline.PipelineDriver \
  -D mapreduce.job.queuename=default \
  --input-root s3://<raw bucket>/<raw prefix> \
  --output-root s3://<curated bucket>/hadoop \
  --attempt 1 \
  --code-version <git commit> \
  --dblp <dblp snapshot>=dblp/<dblp file>.xml.gz \
  --dtd dblp/dblp.dtd \
  --openalex-works <snapshot>=openalex/<works file>.jsonl \
  --openalex-authors <snapshot>=openalex/<authors file>.jsonl \
  --crossref-works <snapshot>=crossref/<works file>.jsonl \
  --orcid <snapshot>=orcid/<directory> \
  --config-file <local path>/scholarchain.conf
```

- `-D ...` stands for any generic Hadoop option (`-D`, `-conf`, `-libjars`). `ToolRunner` takes
  these before the driver's own flags. The queue option is only an example.
- The enrichment flags are optional, and each one may be repeated.
- `--config-file` is a file on the driver host. It is used only when `SCHOLARCHAIN_CONFIG_FILE` is
  not set. The default is `config/local-placeholders.conf`, relative to the working directory.
- Reducer counts, codecs, blocking caps, and team limits come from that configuration file
  (`pipeline.*`, `entityResolution.blocking.*`).
- A gzip DBLP file is read whole by one mapper. An uncompressed file is split at record starts
  (`DblpSplitPlanner`).

## Large teams and skew

### Pair expansion policy

- **Every team is expanded in full** (J08). A team of n authors (`MentionTeam`) gives exactly
  `n * (n - 1) / 2` coauthor pair candidates (`mention-pair-candidate-v1`), one for each position
  pair `i < j`.
- **Each pair carries** the work ID, year, team size, both author positions, and the team's
  provenance (source dataset, source record ID, snapshot, run ID, policy version).
- **No team is truncated or skipped.** Single-author teams give no pairs and are counted in
  `SINGLE_AUTHOR_TEAMS`.
- **Lazy generation.** `PairExpansion.pairs` generates pairs lazily, so no mapper ever holds a
  team's pairs in memory.
- **Bounded team size.** Every author is an `<author>` element of one DBLP record, and a record
  larger than `pipeline.dblp.maxRecordBytes` (16 MiB) is rejected with `RECORD_TOO_LARGE`. This
  bounds the team size.
- **Giant teams.** Teams larger than `pipeline.giantTeamThreshold` (100) are counted in
  `OVERSIZE_AUTHOR_TEAMS` (J07 and J08). J07 lists them in `oversize-teams/oversize-team-v1` with
  their pair count.

### Chunking (D69)

Before D69, a team with more than `pipeline.maxPairExpansionPerWork` pairs (499,500, the pair
count of a 1,000-author team) got no pairs at all. Now such a team is chunked:

- **Blocks.** The team's pairs, in row-major order, get the indexes
  `pairIndex(i, j) = i * (2n - i - 1) / 2 + (j - i - 1)`, from 0 to `n * (n - 1) / 2 - 1`. The
  pairs are cut into blocks of `maxPairExpansionPerWork` consecutive indexes. Block `b` holds
  indexes `b * cap` to `min((b + 1) * cap, total) - 1`, so it is a run of whole rows plus at most
  two partial rows at its ends.
- **Keys.** A chunked pair is keyed `<work id>\t#<block>\t<low>\t<high>`. `PairGroupPartitioner`
  and `PairGroupingComparator` partition and group on the work ID plus the block. Each block is
  therefore its own reduce call and is hashed on its own, so the blocks spread over the reducers
  instead of piling onto one.
- **Unchunked teams are unchanged.** An unchunked team keeps the key `<work id>\t<low>\t<high>`.
  Its group is exactly its work ID, so it is partitioned exactly as before D69.
- **Exactness checks.** The reducer for block `b` checks that its pairs carry the consecutive
  indexes `b * cap, b * cap + 1, ...` and that their number is exactly the block size. The blocks
  partition `0 until n * (n - 1) / 2`, so the team still gets every pair exactly once, with no
  duplicates and no self-pairs. Any mismatch fails the job.
- **Counters.** `CHUNKED_TEAMS` (mapper), `PAIR_BLOCKS` (reduce groups of chunked teams), and
  `TEAMS_EXPANDED` (each team once). `EMITTED_PAIRS` is still the sum of `n * (n - 1) / 2` over
  all teams. `unexpanded-teams/` and `UNEXPANDED_TEAMS` are no longer written.
- **Tests.**
  - `PairExpansionSuite` covers pair indexes, block coverage, and key grouping.
  - `JobsIntegrationSuite` runs a 5-author team at cap 3: four blocks of 3, 3, 3, and 1 pairs over
    three reducers. It checks exactly 10 pairs, no duplicates, no self-pairs, and the same
    provenance. Its pair records are identical to those of an unchunked run.
- **Real outputs.** In every run so far no team exceeded the cap (the largest team in the bounded
  real-data run has 62 authors and 1,891 pairs), so real outputs are logically unchanged. Run IDs
  still change, because the run ID covers the code digest.

### Blocking caps and why a capped streaming reducer bounds memory

Entity-resolution blocking (J03 to J06) uses only the `entityResolution` functions
(`BlockingKeys`, `BlockSplitter`, `MatchFeatures`). Its caps come from
`entityResolution.blocking`:

- **`maxSplitInputSize`** (20,000). A J03 or J05 reducer buffers at most this many members of one
  key group. A larger group is not buffered past the cap. It becomes an oversize marker
  (`TOO_LARGE_TO_SPLIT`, `oversize-blocks/oversize-block-v1`, counter `OVERSIZE_BLOCKS`). A
  pathological common name (for example `er-v1/RN/zhang|y`, 1,525 members in the bounded real-data
  run) can never exhaust a reducer's heap.
- **`maxBlockSize`** (200). `BlockSplitter.plan` splits a buffered group above this size by the
  configured fallback keys (coauthor or affiliation for researchers, full title or venue for
  works). A child block still oversize after every fallback becomes a `FALLBACKS_EXHAUSTED`
  marker. An exact-identifier group above the size becomes an oversize marker, not a quadratic
  expansion.
- **Candidate pairs per block.** J06 builds at most `maxBlockSize * (maxBlockSize - 1) / 2` (19,900)
  candidate pairs per emitted block, so candidate generation is bounded per block too.
- **Why memory stays bounded.** Each reducer that buffers holds at most a fixed number of records
  (`maxSplitInputSize`), whatever the key's frequency. J07 (per work) and J08 (per work, or per
  block of a chunked team) stream their values through the secondary sort. J08 keeps only constant
  state, and J07 keeps only the kept team's mention IDs. A skewed key
  can make one reduce task slower, but it cannot make it run out of memory, and chunking spreads
  the largest per-key workload (a giant team's pairs) over several reducers.

### Counters to watch

| Counter (group) | Job | Meaning |
|---|---|---|
| `OVERSIZE_AUTHOR_TEAMS` (`scholarchain`) | J07, J08 | teams above `giantTeamThreshold` |
| `CHUNKED_TEAMS` (`scholarchain.detail`) | J08 | teams above `maxPairExpansionPerWork`, expanded in blocks |
| `PAIR_BLOCKS` (`scholarchain.detail`) | J08 | reduce groups (blocks) of chunked teams |
| `TEAMS_EXPANDED` (`scholarchain.detail`) | J08 | teams with at least one pair, each counted once |
| `EMITTED_PAIRS` (`scholarchain`) | J08 | coauthor pairs written (sum of `n * (n - 1) / 2`) |
| `OVERSIZE_BLOCKS` (`scholarchain`) | J03, J05, J06 | groups or blocks not emitted because they stayed over a cap |
| `OVERSIZE_MEMBER_SLOTS`, `BLOCK_SPLITS` (`scholarchain.detail`) | J05 | members in oversize markers; groups split by a fallback |

The local bounded pipeline's report also prints the maximum team size, the largest pair expansion,
the largest blocking group, and the largest emitted block (`RunReport.extremes`).

### Cross-check evidence

The Phase 8 J08 cross-check (`docs/agent-runs/phase-08/agent-report.md`, "J08 pair cross-check")
read all 745,495 J08 pairs of the bounded real-data run and compared them with the Spark graph:

- 41 researcher-level self-pairs (two author positions of one work resolved to the same researcher)
  were dropped by the graph, matching the graph's own counter. J08 itself never pairs a position
  with itself.
- 745,275 distinct (pair, work) keys were found on each side, with 0 keys only in J08 and 0 only
  in Spark.
- 0 `jointPublicationCount` differences.
- 0 works whose pair count does not match their team size.

The largest team checked, `doi:10.1109/igarss52108.2023.10281729` (62 authors), had the same
1,891 keys on both sides.
