package scholarchain.core.config

import scholarchain.core.model.NamedWindow

// Typed configuration. Every value comes from environment variables or versioned HOCON files
// (config/scholarchain.conf and files that include it); none is hardcoded in code.

final case class ApplicationConfig(environment: String, region: String)

final case class StorageConfig(
    rawBucket: String,
    curatedBucket: String,
    graphBucket: String,
    ragBucket: String
)

final case class NeptuneConfig(endpoint: String, port: Int, queryTimeoutMs: Long)

final case class DynamoDbConfig(metricsTable: String, evidenceTable: String)

final case class S3VectorsConfig(
    vectorBucket: String,
    researcherIndex: String,
    communityIndex: String,
    abstractIndex: String,
    pathIndex: String,
    topicInstitutionIndex: String
)

/** `researcherIdentityVersion` is the version in `sc:researcher:<version>:<hash>` IDs. */
final case class IdentityConfig(researcherIdentityVersion: String)

/** Entity-resolution scoring policy, blocking, and LLM adjudication settings.
  *
  * The scoring policy (`policyVersion`, the thresholds, and the band limits) is file-only: no
  * environment variable overrides it, and the loader rejects any `SCHOLARCHAIN_ER_*` variable it
  * does not declare. Invariant (checked at load):
  * `0 <= rejectThreshold <= llmBandMin <= llmBandMax <= acceptThreshold <= 1`.
  */
final case class EntityResolutionConfig(
    policyVersion: String,
    acceptThreshold: Double,
    rejectThreshold: Double,
    llmBandMin: Double,
    llmBandMax: Double,
    blocking: BlockingConfig,
    llm: LlmAdjudicationConfig
)

/** LLM adjudication settings for `entityResolutionLlm`. Every key is file-only.
  *
  * @param endpoint
  *   base URL of the LLM server. Validated at load: scheme http or https; host literally
  *   `127.0.0.1`, `[::1]`, or `localhost`; no user info, query, or fragment; path empty or `/`.
  *   Checking the addresses the host resolves to is the client's job.
  * @param model
  *   model name as served (for example an Ollama tag).
  * @param modelDigest
  *   pinned model digest, 64 lower-case hex digits. The client compares it with the served digest
  *   before any adjudication call and refuses on mismatch.
  * @param numCtx
  *   context window in tokens (Ollama `num_ctx`).
  * @param numPredict
  *   largest number of generated tokens per call (Ollama `num_predict`).
  * @param temperature
  *   sampling temperature in [0, 2].
  * @param seed
  *   sampling seed.
  * @param requestTimeoutMs
  *   timeout of one request, in milliseconds.
  * @param maxAdjudicationsPerRun
  *   largest number of adjudication calls in one run; 0 means none.
  * @param cacheDir
  *   adjudication cache directory, relative to the working directory, with no `..` segment.
  * @param promptFieldTokenBudget
  *   largest number of prompt tokens one input field may use; below `numCtx`.
  */
final case class LlmAdjudicationConfig(
    endpoint: String,
    model: String,
    modelDigest: String,
    numCtx: Int,
    numPredict: Int,
    temperature: Double,
    seed: Int,
    requestTimeoutMs: Int,
    maxAdjudicationsPerRun: Int,
    cacheDir: String,
    promptFieldTokenBudget: Int
)

/** Bounded-blocking parameters for `scholarchain.entityresolution.blocking.BlockingPolicy.of`.
  * Ranges are checked at load (see [[ConfigRanges]]). The fallback orders are blocking key type
  * names, checked here for syntax and duplicates only; pass `order.mkString(",")` to
  * `BlockingPolicy.parseOrder`, which checks that each names a refinement type of the right kind.
  */
final case class BlockingConfig(
    maxBlockSize: Int,
    maxSplitInputSize: Int,
    researcherFallbackOrder: Vector[String],
    workFallbackOrder: Vector[String],
    titlePrefixTokens: Int,
    maxCoauthorSegments: Int
)

/** Intermediate-output compression codec names accepted in configuration. */
enum CompressionCodecName(val configName: String):
  case DEFLATE extends CompressionCodecName("deflate")
  case GZIP extends CompressionCodecName("gzip")
  case BZIP2 extends CompressionCodecName("bzip2")
  case SNAPPY extends CompressionCodecName("snappy")

object CompressionCodecName:
  def fromConfigName(name: String): Option[CompressionCodecName] =
    values.find(_.configName == name)

/** Reducer counts: `default` for every job, unless `overrides` names the job. Job names are checked
  * for syntax only; the batch module checks that each names one of its jobs.
  */
final case class ReducerConfig(default: Int, overrides: Map[String, Int]):
  def forJob(jobName: String): Int = overrides.getOrElse(jobName, default)

/** Local bounded-run settings.
  *
  * @param inputRoot
  *   input root, as written (relative to the working directory, or absolute).
  * @param outputRoot
  *   output root, as written; never equal to, inside, or containing `inputRoot` (checked at load).
  * @param maxTasks
  *   largest number of map tasks, and separately of reduce tasks, the local (in-process) job runner
  *   runs at once; in [[ConfigRanges.LocalMaxTasks]].
  */
final case class LocalPipelineConfig(inputRoot: String, outputRoot: String, maxTasks: Int)

/** Batch pipeline parameters.
  *
  * @param giantTeamThreshold
  *   a work with more authors than this is an oversize author team (counted and reported).
  * @param maxPairExpansionPerWork
  *   largest number of candidate pairs, `n * (n - 1) / 2`, one work may expand into; at least
  *   `giantTeamThreshold * (giantTeamThreshold - 1) / 2` (checked at load).
  * @param dblpRecordTypes
  *   retained DBLP top-level record types, in configured order, distinct, non-empty.
  * @param dblpMaxRecordBytes
  *   largest DBLP top-level record, in bytes, that the reader accepts; in
  *   [[ConfigRanges.DblpMaxRecordBytes]].
  */
final case class PipelineConfig(
    giantTeamThreshold: Int,
    maxPairExpansionPerWork: Long,
    reducers: ReducerConfig,
    intermediateCompressionCodec: CompressionCodecName,
    dblpRecordTypes: Vector[String],
    dblpMaxRecordBytes: Int,
    local: LocalPipelineConfig
)

/** Spark graph inputs.
  *
  * @param erRunDir
  *   entity-resolution run directory (holds `run-manifest.json` and `match-decision-v4/`).
  * @param hadoopOutputRoot
  *   Hadoop local output root. The Hadoop run directory is not configured: it is
  *   `<hadoopOutputRoot>/snapshot=dblp-<snapshot>/run=<hex>`, with the run ID read from the ER run
  *   manifest (`inputSnapshots("pipeline-run")`) and the snapshot from the Hadoop run manifest
  *   found there.
  */
final case class SparkInputsConfig(erRunDir: String, hadoopOutputRoot: String)

/** Iteration caps of the iterative graph jobs. Reaching a cap without convergence is recorded as a
  * failed invariant in the graph run manifest, never silently.
  */
final case class SparkIterationsConfig(connectedComponents: Int, labelPropagation: Int, kCore: Int)

/** Bounded BFS for benchmark paths.
  *
  * @param maxDepth
  *   largest path length in hops; a pair farther apart is NOT_CONNECTED_WITHIN_MAX_DEPTH.
  * @param maxSources
  *   largest number of distinct BFS sources (benchmark pair sources) in one run.
  */
final case class SparkPathsConfig(maxDepth: Int, maxSources: Int)

/** An unordered researcher pair, stored in canonical order (`a < b`). */
final case class ResearcherPair(a: String, b: String)

/** Benchmark pair rule: every pair among the top K researchers by all-years distinct coauthors
  * (ties: smallest ID), `randomPairs` pairs drawn with `seed`, and `explicitPairs`.
  */
final case class BenchmarkPairsConfig(
    topK: Int,
    randomPairs: Int,
    seed: Long,
    explicitPairs: Vector[ResearcherPair]
)

/** Distance estimate: BFS from `sampleSize` seeded sources in the largest component, truncated at
  * `depthCap` hops.
  */
final case class DistanceEstimateConfig(sampleSize: Int, seed: Long, depthCap: Int)

/** Spark graph pipeline configuration (Phase 6, config-v4).
  *
  * @param graphPolicyVersion
  *   graph policy version: provenance policy of every graph record and an input of edge, component,
  *   community, path-evidence, and graph run IDs. File-only.
  * @param windows
  *   named inclusive year windows, in configured order. File-only.
  * @param allYearsWindowId
  *   the window that covers every other window (paths and distance estimates use it). Every other
  *   window is a dated window; dated windows do not overlap. File-only.
  * @param maxMergeClusterSize
  *   largest ACCEPTED-link cluster (in DBLP person names) that is merged. File-only.
  * @param representativeWorkCap
  *   largest `CoauthorEdge.representativeWorkIds` (and path-hop works). File-only.
  * @param maxTeamWorkCap
  *   largest `ResearcherMetrics.maximumTeamWorkIds`. File-only.
  * @param temporalDeltaTopK
  *   researchers (by all-years distinct coauthors) that get temporal delta rows.
  * @param partitions
  *   shuffle partition count of the graph jobs.
  * @param checkpointInterval
  *   iterative jobs checkpoint every this many iterations.
  */
final case class SparkConfig(
    graphPolicyVersion: String,
    inputs: SparkInputsConfig,
    outputRoot: String,
    checkpointDir: String,
    partitions: Int,
    checkpointInterval: Int,
    windows: Vector[NamedWindow],
    allYearsWindowId: String,
    maxMergeClusterSize: Int,
    representativeWorkCap: Int,
    maxTeamWorkCap: Int,
    temporalDeltaTopK: Int,
    iterations: SparkIterationsConfig,
    paths: SparkPathsConfig,
    benchmark: BenchmarkPairsConfig,
    distance: DistanceEstimateConfig
):
  /** The all-years window (validated to exist at load). */
  def allYearsWindow: NamedWindow = windows.find(_.windowId == allYearsWindowId).get

  /** Dated windows (every window but the all-years one), by start year. */
  def datedWindows: Vector[NamedWindow] =
    windows.filterNot(_.windowId == allYearsWindowId).sortBy(_.window.startYear)

final case class RetrievalConfig(
    graphLimit: Int,
    vectorLimit: Int,
    maxPathDepth: Int,
    contextTokenBudget: Int,
    fusionPolicyVersion: String
)

final case class ModelsConfig(
    embeddingModel: String,
    synthesisModel: String,
    verificationModel: String
)

final case class OperationsConfig(
    synchronousDeadlineMs: Long,
    maxWorkflowRetries: Int,
    maxConcurrentLlmCalls: Int
)

/** Secret references only: AWS Secrets Manager secret names or ARNs, never secret values. The
  * runtime fetches values from Secrets Manager; configuration never holds them.
  */
final case class SecretsConfig(apiAuthSecretId: Option[String])

final case class ScholarChainConfig(
    configVersion: String,
    application: ApplicationConfig,
    storage: StorageConfig,
    neptune: NeptuneConfig,
    dynamodb: DynamoDbConfig,
    s3Vectors: S3VectorsConfig,
    identity: IdentityConfig,
    entityResolution: EntityResolutionConfig,
    pipeline: PipelineConfig,
    spark: SparkConfig,
    retrieval: RetrievalConfig,
    models: ModelsConfig,
    operations: OperationsConfig,
    secrets: SecretsConfig
)

/** A configuration problem. `message` names the path and, when one exists, the variable. */
final case class ConfigError(path: String, envVar: Option[String], message: String)
