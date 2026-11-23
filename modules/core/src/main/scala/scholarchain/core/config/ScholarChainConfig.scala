package scholarchain.core.config

import scholarchain.core.model.NamedWindow

// Typed configuration. Every value comes from environment variables or versioned HOCON files
// (config/scholarchain.conf and files that include it); none is hardcoded in code.

/** `region` moved to [[StorageTargets.region]] in config-v5. */
final case class ApplicationConfig(environment: String)

/** Live AWS targets (config-v5). ENVIRONMENT-ONLY: each value comes only from its environment
  * variable, never from a file, and has no default. A file that sets one of these paths is
  * rejected. When a value is absent, a live adapter that needs it refuses to start
  * ([[StorageConfig.liveCheck]]) and local runs use the fakes.
  */
final case class StorageTargets(
    region: Option[String],
    rawBucket: Option[String],
    curatedBucket: Option[String],
    graphBucket: Option[String],
    ragBucket: Option[String],
    vectorBucket: Option[String],
    neptuneEndpoint: Option[String],
    neptuneLoaderRoleArn: Option[String]
)

/** Neptune settings.
  *
  * @param queryTimeoutMs
  *   timeout of one read template query.
  * @param maxPathDepth
  *   largest hop count of the bounded shortest-path template (T5); in [1, 6].
  * @param maxResultLimit
  *   largest result limit any read template accepts; in [1, 100].
  * @param loadPollIntervalMs
  *   interval between bulk-load status polls.
  * @param loadTimeoutMs
  *   bound on waiting for one bulk-load job; at least `loadPollIntervalMs`.
  */
final case class NeptuneSettings(
    port: Int,
    queryTimeoutMs: Long,
    maxPathDepth: Int,
    maxResultLimit: Int,
    loadPollIntervalMs: Long,
    loadTimeoutMs: Long
)

/** AWS names of the DynamoDB tables. Optional, no defaults: they come from the environment or an
  * environment-specific config file. The five dynamodb-items-v1 tables are needed by a live
  * DynamoDB adapter ([[LiveStore.DYNAMODB]]); the two Phase 10 service tables (config-v8) by the
  * live idempotency and job stores ([[LiveStore.DYNAMODB_API]]). Every present name is different.
  *
  * @param idempotency
  *   the idempotency-record table (idempotency-record-v1 items).
  * @param jobs
  *   the job-record table (job-record-v1 items).
  */
final case class DynamoDbTables(
    runLedger: Option[String],
    entityLinkCache: Option[String],
    querySession: Option[String],
    evidenceBundle: Option[String],
    artifactRegistry: Option[String],
    idempotency: Option[String],
    jobs: Option[String]
)

/** DynamoDB settings. `batchSize` is in [1, 25] (the BatchWriteItem limit);
  * `querySessionTtlSeconds` sets `QuerySession.expiresAt`.
  */
final case class DynamoDbSettings(
    tables: DynamoDbTables,
    batchSize: Int,
    querySessionTtlSeconds: Long
)

/** Versioned S3 Vectors index names, one per document type. */
final case class VectorIndexNames(
    researcherProfile: String,
    collaborationCommunity: String,
    paperAbstract: String,
    collaborationPath: String,
    topicInstitutionSummary: String
):
  def all: Vector[String] =
    Vector(
      researcherProfile,
      collaborationCommunity,
      paperAbstract,
      collaborationPath,
      topicInstitutionSummary
    )

/** S3 Vectors settings. `batchSize` is in [1, 500] (the PutVectors limit); `maxTopK` in [1, 30]. */
final case class S3VectorsSettings(indexes: VectorIndexNames, batchSize: Int, maxTopK: Int)

/** Backoff jitter. FULL: each delay is uniform in [0, ceiling]. NONE: each delay is the ceiling. */
enum JitterMode(val configName: String):
  case FULL extends JitterMode("full")
  case NONE extends JitterMode("none")

object JitterMode:
  def fromConfigName(name: String): Option[JitterMode] = values.find(_.configName == name)

/** Retry policy of every storage adapter call that fails transiently.
  *
  * @param maxAttempts
  *   attempts in total, the first included; in [1, 20].
  */
final case class RetryPolicy(
    maxAttempts: Int,
    baseBackoffMs: Long,
    maxBackoffMs: Long,
    jitter: JitterMode
):
  /** Ceiling of the delay before retry `retry` (1 = the first retry):
    * `min(maxBackoffMs, baseBackoffMs * 2^(retry - 1))`.
    */
  def backoffCeilingMs(retry: Int): Long =
    if retry < 1 then 0L
    else
      val shift = math.min(retry - 1, 62)
      val raw = if baseBackoffMs > (Long.MaxValue >> shift) then Long.MaxValue
      else baseBackoffMs << shift
      math.min(maxBackoffMs, raw)

/** A live adapter kind, for [[StorageConfig.liveCheck]]. */
enum LiveStore:
  case S3, DYNAMODB, NEPTUNE_QUERY, NEPTUNE_BULK_LOAD, S3_VECTORS, DYNAMODB_API

/** Storage section (config-v5): live targets, per-store settings, retry policy, and the timeout of
  * one AWS API call.
  */
final case class StorageConfig(
    targets: StorageTargets,
    neptune: NeptuneSettings,
    dynamodb: DynamoDbSettings,
    s3Vectors: S3VectorsSettings,
    retry: RetryPolicy,
    apiCallTimeoutMs: Long
):
  /** Right when every setting a live adapter of `store` needs is present; otherwise one error per
    * missing setting, naming its environment variable (never a value). Required settings:
    *   - S3: region and the four bucket names (raw, curated, graph, rag).
    *   - DYNAMODB: region and the five table names.
    *   - NEPTUNE_QUERY: region and the Neptune endpoint.
    *   - NEPTUNE_BULK_LOAD: region, Neptune endpoint, loader role ARN, and the graph bucket (the
    *     load source).
    *   - S3_VECTORS: region and the vector bucket.
    *   - DYNAMODB_API (config-v8): region and the idempotency and jobs tables (the live idempotency
    *     and job stores of the Phase 10 services).
    */
  def liveCheck(store: LiveStore): Either[Vector[ConfigError], Unit] =
    import ConfigKeys.*
    val t = targets
    val tb = dynamodb.tables
    val needed: Vector[(ConfigKey, Option[String])] = store match
      case LiveStore.S3 =>
        Vector(
          StorageRegion -> t.region,
          RawBucket -> t.rawBucket,
          CuratedBucket -> t.curatedBucket,
          GraphBucket -> t.graphBucket,
          RagBucket -> t.ragBucket
        )
      case LiveStore.DYNAMODB =>
        Vector(
          StorageRegion -> t.region,
          RunLedgerTable -> tb.runLedger,
          EntityLinkCacheTable -> tb.entityLinkCache,
          QuerySessionTable -> tb.querySession,
          EvidenceBundleTable -> tb.evidenceBundle,
          ArtifactRegistryTable -> tb.artifactRegistry
        )
      case LiveStore.NEPTUNE_QUERY =>
        Vector(StorageRegion -> t.region, NeptuneEndpoint -> t.neptuneEndpoint)
      case LiveStore.NEPTUNE_BULK_LOAD =>
        Vector(
          StorageRegion -> t.region,
          NeptuneEndpoint -> t.neptuneEndpoint,
          NeptuneLoaderRoleArn -> t.neptuneLoaderRoleArn,
          GraphBucket -> t.graphBucket
        )
      case LiveStore.S3_VECTORS =>
        Vector(StorageRegion -> t.region, VectorBucket -> t.vectorBucket)
      case LiveStore.DYNAMODB_API =>
        Vector(
          StorageRegion -> t.region,
          IdempotencyTable -> tb.idempotency,
          JobsTable -> tb.jobs
        )
    val missing = needed.collect { case (k, None) =>
      ConfigError(
        k.path,
        k.envVar,
        s"The live $store adapter refuses to start: '${k.path}' is not set. Set environment " +
          s"variable ${k.envVar.getOrElse("(none)")}, or use the local fakes."
      )
    }
    if missing.isEmpty then Right(()) else Left(missing)

/** Local load-file output (Phase 7). `outputRoot` must not equal, lie inside, or contain the Spark
  * output root, so load files are never written inside a graph run directory.
  */
final case class LoadConfig(outputRoot: String)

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

/** Embedding provider named in configuration (`scholarchain.embedding.provider`). BEDROCK is
  * accepted by the loader, but its adapter arrives in Phase 9: [[EmbeddingConfig.requireAdapter]]
  * refuses it with a clear message. FAKE is the deterministic, network-free test embedder.
  */
enum EmbeddingProvider derives upickle.default.ReadWriter:
  case VOYAGE, BEDROCK, FAKE

  def configName: String = toString.toLowerCase(java.util.Locale.ROOT)

object EmbeddingProvider:
  def fromConfigName(name: String): Option[EmbeddingProvider] = values.find(_.configName == name)

/** Vector element type requested from the provider. Only FLOAT is supported: the local and S3
  * Vectors stores hold float32 vectors.
  */
enum EmbeddingDtype derives upickle.default.ReadWriter:
  case FLOAT

  def configName: String = toString.toLowerCase(java.util.Locale.ROOT)

object EmbeddingDtype:
  def fromConfigName(name: String): Option[EmbeddingDtype] = values.find(_.configName == name)

/** Request throttle of the embedding batch runner. */
final case class EmbeddingThrottle(requestsPerMinute: Int, tokensPerMinute: Long)

/** Character-to-token divisors for estimates made before any API call. `conservativeCharsPerToken`
  * gives the larger (cap-enforcing) estimate and is at most `typicalCharsPerToken`.
  */
final case class EmbeddingEstimate(conservativeCharsPerToken: Int, typicalCharsPerToken: Int):
  /** `ceil(chars / conservativeCharsPerToken)`: the estimate the token cap is enforced with. */
  def conservativeTokens(chars: Long): Long = ceilDiv(chars, conservativeCharsPerToken)

  /** `ceil(chars / typicalCharsPerToken)`. */
  def typicalTokens(chars: Long): Long = ceilDiv(chars, typicalCharsPerToken)

  private def ceilDiv(chars: Long, d: Int): Long =
    if chars <= 0L then 0L else (chars - 1L) / d.toLong + 1L

/** Embedding settings (config-v6, Phase 8). Every key is FILE-ONLY: no environment variable changes
  * the model, the request limits, the throttle, or the spend controls.
  *
  * @param provider
  *   voyage, bedrock (refused until Phase 9), or fake.
  * @param model
  *   provider model name, for example `voyage-4`.
  * @param dimension
  *   output dimension; for VOYAGE one of 256, 512, 1024, 2048.
  * @param endpoint
  *   embeddings URL: https, or http only for a loopback host (local stub servers); no user info,
  *   query, or fragment.
  * @param apiKeyEnvVar
  *   NAME of the environment variable that holds the API key, never the key. The loader hides every
  *   secret-shaped variable (see [[ConfigRanges.SecretEnvNameForm]]) from `${?VAR}` substitution,
  *   and this name must have that shape, so a configuration file can never copy the key into a
  *   setting.
  * @param maxInputsPerRequest
  *   texts per request; at most 1,000 (Voyage limit).
  * @param maxTokensPerRequest
  *   tokens per request; at most 320,000 (Voyage limit) and at most `throttle.tokensPerMinute`.
  * @param tokenCap
  *   largest number of tokens one embedding run may use (usage-reported tokens).
  * @param freeAllowanceTokens
  *   provider free tokens per account; tokens beyond it are priced at `pricePerMillionTokensUsd`.
  * @param requestTimeoutMs
  *   timeout of one HTTP request.
  * @param maxRenderedTextChars
  *   longest rendered semantic text, in characters.
  */
final case class EmbeddingConfig(
    provider: EmbeddingProvider,
    model: String,
    dimension: Int,
    dtype: EmbeddingDtype,
    endpoint: String,
    apiKeyEnvVar: String,
    maxInputsPerRequest: Int,
    maxTokensPerRequest: Long,
    throttle: EmbeddingThrottle,
    tokenCap: Long,
    freeAllowanceTokens: Long,
    pricePerMillionTokensUsd: Double,
    estimate: EmbeddingEstimate,
    retry: RetryPolicy,
    requestTimeoutMs: Long,
    maxRenderedTextChars: Int
):
  /** The embedding model version stored with every vector and in every vector key:
    * `<prefix><model>/<dimension>/<dtype>`, where the prefix is empty for VOYAGE (for example
    * `voyage-4/1024/float`), `fake:` for FAKE, and `bedrock:` for BEDROCK. The prefix keeps vectors
    * of a fake or another provider from ever sharing a key with real Voyage vectors.
    */
  def embeddingModelVersion: String =
    EmbeddingConfig.modelVersion(provider, model, dimension, dtype)

  /** Right(provider) when an adapter for the configured provider exists in this phase. */
  def requireAdapter: Either[ConfigError, EmbeddingProvider] = provider match
    case EmbeddingProvider.BEDROCK =>
      Left(
        ConfigError(
          ConfigKeys.EmbeddingProviderKey.path,
          None,
          s"Configuration '${ConfigKeys.EmbeddingProviderKey.path}' selects bedrock, but the " +
            "Bedrock embedding adapter arrives in Phase 9. Set it to voyage or fake in the " +
            "versioned configuration file."
        )
      )
    case p => Right(p)

object EmbeddingConfig:
  def modelVersion(
      provider: EmbeddingProvider,
      model: String,
      dimension: Int,
      dtype: EmbeddingDtype
  ): String =
    val prefix = provider match
      case EmbeddingProvider.VOYAGE  => ""
      case EmbeddingProvider.FAKE    => "fake:"
      case EmbeddingProvider.BEDROCK => "bedrock:"
    s"$prefix$model/$dimension/${dtype.configName}"

/** Local Phase 8 outputs. `factFileRoot` holds fact files (`run=<graph run hex>/`); `outputRoot`
  * holds the local object and vector stores, the spend ledger, and the embedding run manifest. The
  * two never equal, contain, or lie inside each other, the Spark output root, or the load output
  * root.
  */
final case class EmbeddingOutputConfig(outputRoot: String, factFileRoot: String)

/** Retrieval limits.
  *
  * @param graphLimit
  *   largest result count of one graph template call; at most `storage.neptune.maxResultLimit`.
  * @param vectorLimit
  *   largest vector top-K; at most `storage.s3Vectors.maxTopK`.
  * @param maxPathDepth
  *   largest shortest-path depth; at most `storage.neptune.maxPathDepth`.
  * @param contextTokenBudget
  *   token budget of one evidence bundle; at most `llm.maxInputTokensPerCall`.
  * @param graphTimeoutMs
  *   timeout of one graph template call; at most `storage.neptune.queryTimeoutMs`.
  * @param maxSecondaryOrderings
  *   largest number of secondary orderings one query plan may request (query-plan-v3); in [0,
  *   `QueryPlan.MaxSecondaryOrderingsBound`].
  */
final case class RetrievalConfig(
    graphLimit: Int,
    vectorLimit: Int,
    maxPathDepth: Int,
    contextTokenBudget: Int,
    fusionPolicyVersion: String,
    graphTimeoutMs: Long,
    maxSecondaryOrderings: Int
)

// ModelsConfig was removed in config-v7: scholarchain.embedding.model is the single embedding
// model key and scholarchain.llm.model the runtime LLM model (ConfigKeys.Removed).

/** Workflow operations. `synchronousDeadlineMs` moved to [[ApiConfig.synchronousDeadlineMs]] in
  * config-v8.
  */
final case class OperationsConfig(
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
    load: LoadConfig,
    identity: IdentityConfig,
    entityResolution: EntityResolutionConfig,
    pipeline: PipelineConfig,
    spark: SparkConfig,
    embedding: EmbeddingConfig,
    embeddingOutput: EmbeddingOutputConfig,
    retrieval: RetrievalConfig,
    switches: SwitchesConfig,
    llm: LlmConfig,
    vectorSubset: VectorSubsetConfig,
    queryEmbedding: QueryEmbeddingConfig,
    runtimeOutput: RuntimeOutputConfig,
    localGraph: LocalGraphConfig,
    api: ApiConfig,
    jobs: JobsConfig,
    graphExploration: GraphExplorationConfig,
    emulator: EmulatorConfig,
    operations: OperationsConfig,
    secrets: SecretsConfig
)

/** A configuration problem. `message` names the path and, when one exists, the variable. */
final case class ConfigError(path: String, envVar: Option[String], message: String)
