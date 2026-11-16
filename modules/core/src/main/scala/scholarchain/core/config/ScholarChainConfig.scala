package scholarchain.core.config

import scholarchain.core.model.TimeWindow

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

/** Graph windows and community and bridge algorithm parameters. */
final case class GraphConfig(
    policyVersion: String,
    windows: Vector[TimeWindow],
    maxRepresentativeWorkIds: Int,
    communityAlgorithm: String,
    communityMaxIterations: Int,
    bridgeAlgorithm: String,
    bridgeSampleSize: Int,
    bridgeRandomSeed: Long
)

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
    graph: GraphConfig,
    retrieval: RetrievalConfig,
    models: ModelsConfig,
    operations: OperationsConfig,
    secrets: SecretsConfig
)

/** A configuration problem. `message` names the path and, when one exists, the variable. */
final case class ConfigError(path: String, envVar: Option[String], message: String)
