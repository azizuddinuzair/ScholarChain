package scholarchain.core.config

/** One configuration path and the environment variable that overrides it (if any). */
final case class ConfigKey(path: String, envVar: Option[String])

/** A setting removed from the configuration layout. A file that still sets `path`, or an
  * environment that still sets `envVar` (even blank), is rejected rather than silently ignored.
  *
  * @param removedIn
  *   config version that removed it.
  * @param replacement
  *   the setting that replaces it, if any.
  * @param note
  *   why it was removed, for settings without a replacement.
  */
final case class RemovedSetting(
    path: String,
    envVar: Option[String],
    removedIn: String,
    replacement: Option[ConfigKey],
    note: String
)

/** Every configuration path the loader reads, with its overriding environment variable. This is the
  * complete environment-variable surface of the configuration. Only names live here; values come
  * from the environment or the versioned HOCON files.
  */
object ConfigKeys:
  /** Selects the HOCON file to load. Default: `config/scholarchain.conf`. */
  val ConfigFileEnvVar = "SCHOLARCHAIN_CONFIG_FILE"

  /** Default file, relative to the working directory, when `SCHOLARCHAIN_CONFIG_FILE` is unset. */
  val DefaultConfigFile = "config/scholarchain.conf"

  /** Config file schema versions this loader understands. config-v3 (Phase 5): the scoring policy
    * is file-only, `entityResolution.llm` is added, and `models.adjudicationModel` is removed
    * (Session B step 3b, before config-v3 was first committed). config-v4 (Phase 6): the `spark`
    * section is added and replaces the `graph` section (see [[Removed]]). config-v5 (Phase 7): the
    * `storage` section holds every store setting (live targets, Neptune, DynamoDB, S3 Vectors,
    * retry, API call timeout) and replaces the top-level `neptune`, `dynamodb`, and `s3Vectors`
    * sections and `application.region`; the `load` section is added. config-v6 (Phase 8): the
    * file-only `embedding` section and the `embeddingOutput` section are added. config-v7 (Phase
    * 9): the `switches`, `llm`, `vectorSubset`, `queryEmbedding`, `runtimeOutput`, and `localGraph`
    * sections and `retrieval.graphTimeoutMs` are added; the `models` section is removed (see
    * [[Removed]]). `localGraph` was added in step 3b, and `retrieval.maxSecondaryOrderings` in the
    * pre-emptive routing before step 4b, both before config-v7 was first committed. config-v8
    * (Phase 10): the `api`, `jobs`, `graphExploration`, and `emulator` sections, the switches
    * `graphBackend`, `stores`, and `queue`, and the DynamoDB tables `idempotency` and `jobs` are
    * added; `operations.synchronousDeadlineMs` moves to `api.synchronousDeadlineMs` (see
    * [[Removed]]).
    */
  val SupportedConfigVersions: Set[String] = Set("config-v8")

  private def k(path: String, env: String) = ConfigKey(s"scholarchain.$path", Some(env))
  private def fileOnly(path: String) = ConfigKey(s"scholarchain.$path", None)

  val ConfigVersion = fileOnly("configVersion")

  val Environment = k("application.environment", "SCHOLARCHAIN_ENVIRONMENT")

  // Storage (config-v5). Live targets are ENVIRONMENT-ONLY (see envOnly): no file may set them,
  // and they have no default.
  val StorageRegion = k("storage.region", "AWS_REGION")
  val RawBucket = k("storage.rawBucket", "SCHOLARCHAIN_RAW_BUCKET")
  val CuratedBucket = k("storage.curatedBucket", "SCHOLARCHAIN_CURATED_BUCKET")
  val GraphBucket = k("storage.graphBucket", "SCHOLARCHAIN_GRAPH_BUCKET")
  val RagBucket = k("storage.ragBucket", "SCHOLARCHAIN_RAG_BUCKET")
  val NeptuneEndpoint = k("storage.neptune.endpoint", "SCHOLARCHAIN_NEPTUNE_ENDPOINT")
  val NeptuneLoaderRoleArn =
    k("storage.neptune.loaderRoleArn", "SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN")
  val VectorBucket = k("storage.s3Vectors.vectorBucket", "SCHOLARCHAIN_VECTOR_BUCKET")

  // Job queue names (config-v8): live AWS targets, ENVIRONMENT-ONLY like the buckets.
  val JobsQueueName = k("jobs.queueName", "SCHOLARCHAIN_JOBS_QUEUE_NAME")
  val JobsDeadLetterQueueName =
    k("jobs.deadLetterQueueName", "SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME")

  /** Keys whose value comes only from the environment (never from a file, no default). */
  val envOnly: Vector[ConfigKey] = Vector(
    StorageRegion,
    RawBucket,
    CuratedBucket,
    GraphBucket,
    RagBucket,
    NeptuneEndpoint,
    NeptuneLoaderRoleArn,
    VectorBucket,
    JobsQueueName,
    JobsDeadLetterQueueName
  )

  val NeptunePort = k("storage.neptune.port", "SCHOLARCHAIN_NEPTUNE_PORT")
  val NeptuneQueryTimeoutMs =
    k("storage.neptune.queryTimeoutMs", "SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS")
  val NeptuneMaxPathDepth = k("storage.neptune.maxPathDepth", "SCHOLARCHAIN_NEPTUNE_MAX_PATH_DEPTH")
  val NeptuneMaxResultLimit =
    k("storage.neptune.maxResultLimit", "SCHOLARCHAIN_NEPTUNE_MAX_RESULT_LIMIT")
  val NeptuneLoadPollIntervalMs =
    k("storage.neptune.loadPollIntervalMs", "SCHOLARCHAIN_NEPTUNE_LOAD_POLL_INTERVAL_MS")
  val NeptuneLoadTimeoutMs =
    k("storage.neptune.loadTimeoutMs", "SCHOLARCHAIN_NEPTUNE_LOAD_TIMEOUT_MS")

  val RunLedgerTable =
    k("storage.dynamodb.tables.runLedger", "SCHOLARCHAIN_DYNAMODB_RUN_LEDGER_TABLE")
  val EntityLinkCacheTable =
    k("storage.dynamodb.tables.entityLinkCache", "SCHOLARCHAIN_DYNAMODB_ENTITY_LINK_CACHE_TABLE")
  val QuerySessionTable =
    k("storage.dynamodb.tables.querySession", "SCHOLARCHAIN_DYNAMODB_QUERY_SESSION_TABLE")
  val EvidenceBundleTable =
    k("storage.dynamodb.tables.evidenceBundle", "SCHOLARCHAIN_DYNAMODB_EVIDENCE_BUNDLE_TABLE")
  val ArtifactRegistryTable =
    k("storage.dynamodb.tables.artifactRegistry", "SCHOLARCHAIN_DYNAMODB_ARTIFACT_REGISTRY_TABLE")
  val IdempotencyTable =
    k("storage.dynamodb.tables.idempotency", "SCHOLARCHAIN_DYNAMODB_IDEMPOTENCY_TABLE")
  val JobsTable = k("storage.dynamodb.tables.jobs", "SCHOLARCHAIN_DYNAMODB_JOBS_TABLE")
  val DynamoDbBatchSize = k("storage.dynamodb.batchSize", "SCHOLARCHAIN_DYNAMODB_BATCH_SIZE")
  val QuerySessionTtlSeconds = fileOnly("storage.dynamodb.querySessionTtlSeconds")

  val ResearcherProfileIndex = fileOnly("storage.s3Vectors.indexes.researcherProfile")
  val CollaborationCommunityIndex = fileOnly("storage.s3Vectors.indexes.collaborationCommunity")
  val PaperAbstractIndex = fileOnly("storage.s3Vectors.indexes.paperAbstract")
  val CollaborationPathIndex = fileOnly("storage.s3Vectors.indexes.collaborationPath")
  val TopicInstitutionSummaryIndex = fileOnly("storage.s3Vectors.indexes.topicInstitutionSummary")
  val S3VectorsBatchSize = k("storage.s3Vectors.batchSize", "SCHOLARCHAIN_S3_VECTORS_BATCH_SIZE")
  val S3VectorsMaxTopK = k("storage.s3Vectors.maxTopK", "SCHOLARCHAIN_S3_VECTORS_MAX_TOP_K")

  val RetryMaxAttempts = k("storage.retry.maxAttempts", "SCHOLARCHAIN_STORAGE_RETRY_MAX_ATTEMPTS")
  val RetryBaseBackoffMs =
    k("storage.retry.baseBackoffMs", "SCHOLARCHAIN_STORAGE_RETRY_BASE_BACKOFF_MS")
  val RetryMaxBackoffMs =
    k("storage.retry.maxBackoffMs", "SCHOLARCHAIN_STORAGE_RETRY_MAX_BACKOFF_MS")
  val RetryJitter = fileOnly("storage.retry.jitter")
  val ApiCallTimeoutMs = k("storage.apiCallTimeoutMs", "SCHOLARCHAIN_STORAGE_API_CALL_TIMEOUT_MS")

  val LoadOutputRoot = k("load.outputRoot", "SCHOLARCHAIN_LOAD_OUTPUT_ROOT")

  /** Every storage and load key, in file order. */
  val storageKeys: Vector[ConfigKey] = Vector(
    StorageRegion,
    RawBucket,
    CuratedBucket,
    GraphBucket,
    RagBucket,
    NeptuneEndpoint,
    NeptuneLoaderRoleArn,
    NeptunePort,
    NeptuneQueryTimeoutMs,
    NeptuneMaxPathDepth,
    NeptuneMaxResultLimit,
    NeptuneLoadPollIntervalMs,
    NeptuneLoadTimeoutMs,
    RunLedgerTable,
    EntityLinkCacheTable,
    QuerySessionTable,
    EvidenceBundleTable,
    ArtifactRegistryTable,
    IdempotencyTable,
    JobsTable,
    DynamoDbBatchSize,
    QuerySessionTtlSeconds,
    VectorBucket,
    ResearcherProfileIndex,
    CollaborationCommunityIndex,
    PaperAbstractIndex,
    CollaborationPathIndex,
    TopicInstitutionSummaryIndex,
    S3VectorsBatchSize,
    S3VectorsMaxTopK,
    RetryMaxAttempts,
    RetryBaseBackoffMs,
    RetryMaxBackoffMs,
    RetryJitter,
    ApiCallTimeoutMs,
    LoadOutputRoot
  )

  val ResearcherIdentityVersion = fileOnly("identity.researcherIdentityVersion")

  // The scoring policy (version, thresholds, band limits) is file-only (Phase 5 disposition M1).
  // Tuned values enter the file only under the gold-label rule in CLAUDE.md.
  val ErPolicyVersion = fileOnly("entityResolution.policyVersion")
  val ErAcceptThreshold = fileOnly("entityResolution.acceptThreshold")
  val ErRejectThreshold = fileOnly("entityResolution.rejectThreshold")
  val ErLlmBandMin = fileOnly("entityResolution.llmBandMin")
  val ErLlmBandMax = fileOnly("entityResolution.llmBandMax")

  // LLM adjudication (entityResolutionLlm). All file-only.
  val LlmEndpoint = fileOnly("entityResolution.llm.endpoint")
  val LlmModel = fileOnly("entityResolution.llm.model")
  val LlmModelDigest = fileOnly("entityResolution.llm.modelDigest")
  val LlmNumCtx = fileOnly("entityResolution.llm.numCtx")
  val LlmNumPredict = fileOnly("entityResolution.llm.numPredict")
  val LlmTemperature = fileOnly("entityResolution.llm.temperature")
  val LlmSeed = fileOnly("entityResolution.llm.seed")
  val LlmRequestTimeoutMs = fileOnly("entityResolution.llm.requestTimeoutMs")
  val LlmMaxAdjudicationsPerRun = fileOnly("entityResolution.llm.maxAdjudicationsPerRun")
  val LlmCacheDir = fileOnly("entityResolution.llm.cacheDir")
  val LlmPromptFieldTokenBudget = fileOnly("entityResolution.llm.promptFieldTokenBudget")

  /** Environment variables with this prefix are rejected unless [[all]] declares them (the blocking
    * overrides). This covers the retired scoring-policy overrides and any attempt to override an
    * LLM adjudication setting.
    */
  val RejectedEnvPrefix = "SCHOLARCHAIN_ER_"

  /** Overrides removed in config-v3, by variable name, with the path that is now file-only. */
  val RetiredEnvVars: Map[String, ConfigKey] = Map(
    "SCHOLARCHAIN_ER_POLICY_VERSION" -> ErPolicyVersion,
    "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> ErAcceptThreshold,
    "SCHOLARCHAIN_ER_REJECT_THRESHOLD" -> ErRejectThreshold,
    "SCHOLARCHAIN_ER_LLM_BAND_MIN" -> ErLlmBandMin,
    "SCHOLARCHAIN_ER_LLM_BAND_MAX" -> ErLlmBandMax
  )
  val ErMaxBlockSize = k("entityResolution.blocking.maxBlockSize", "SCHOLARCHAIN_ER_MAX_BLOCK_SIZE")
  val ErMaxSplitInputSize =
    k("entityResolution.blocking.maxSplitInputSize", "SCHOLARCHAIN_ER_MAX_SPLIT_INPUT_SIZE")
  val ErResearcherFallbackOrder = k(
    "entityResolution.blocking.researcherFallbackOrder",
    "SCHOLARCHAIN_ER_RESEARCHER_FALLBACK_ORDER"
  )
  val ErWorkFallbackOrder =
    k("entityResolution.blocking.workFallbackOrder", "SCHOLARCHAIN_ER_WORK_FALLBACK_ORDER")
  val ErTitlePrefixTokens =
    k("entityResolution.blocking.titlePrefixTokens", "SCHOLARCHAIN_ER_TITLE_PREFIX_TOKENS")
  val ErMaxCoauthorSegments =
    k("entityResolution.blocking.maxCoauthorSegments", "SCHOLARCHAIN_ER_MAX_COAUTHOR_SEGMENTS")

  val GiantTeamThreshold =
    k("pipeline.giantTeamThreshold", "SCHOLARCHAIN_PIPELINE_GIANT_TEAM_THRESHOLD")
  val MaxPairExpansionPerWork =
    k("pipeline.maxPairExpansionPerWork", "SCHOLARCHAIN_PIPELINE_MAX_PAIR_EXPANSION_PER_WORK")
  val DefaultReducers = k("pipeline.reducers.default", "SCHOLARCHAIN_PIPELINE_DEFAULT_REDUCERS")
  val ReducerOverrides =
    k("pipeline.reducers.overrides", "SCHOLARCHAIN_PIPELINE_REDUCER_OVERRIDES")
  val IntermediateCompressionCodec =
    k("pipeline.intermediateCompressionCodec", "SCHOLARCHAIN_PIPELINE_INTERMEDIATE_CODEC")
  val DblpRecordTypes = k("pipeline.dblp.recordTypes", "SCHOLARCHAIN_PIPELINE_DBLP_RECORD_TYPES")
  val DblpMaxRecordBytes =
    k("pipeline.dblp.maxRecordBytes", "SCHOLARCHAIN_PIPELINE_DBLP_MAX_RECORD_BYTES")
  val LocalInputRoot = k("pipeline.local.inputRoot", "SCHOLARCHAIN_PIPELINE_LOCAL_INPUT_ROOT")
  val LocalOutputRoot = k("pipeline.local.outputRoot", "SCHOLARCHAIN_PIPELINE_LOCAL_OUTPUT_ROOT")
  val LocalMaxTasks = k("pipeline.local.maxTasks", "SCHOLARCHAIN_PIPELINE_LOCAL_MAX_TASKS")

  // Spark graph pipeline (config-v4). Keys that shape the graph (policy version, windows, merge
  // cap, output caps) are file-only: changing one is a reviewed change that bumps
  // spark.graphPolicyVersion. Locations, partitioning, iteration caps, and sample sizes have
  // environment overrides.
  val SparkGraphPolicyVersion = fileOnly("spark.graphPolicyVersion")
  val SparkWindows = fileOnly("spark.windows")
  val SparkAllYearsWindowId = fileOnly("spark.allYearsWindowId")
  val SparkMaxMergeClusterSize = fileOnly("spark.maxMergeClusterSize")
  val SparkRepresentativeWorkCap = fileOnly("spark.representativeWorkCap")
  val SparkMaxTeamWorkCap = fileOnly("spark.maxTeamWorkCap")
  val SparkTemporalDeltaTopK =
    k("spark.temporalDeltaTopK", "SCHOLARCHAIN_SPARK_TEMPORAL_DELTA_TOP_K")
  val SparkErRunDir = k("spark.inputs.erRunDir", "SCHOLARCHAIN_SPARK_ER_RUN_DIR")
  val SparkHadoopOutputRoot =
    k("spark.inputs.hadoopOutputRoot", "SCHOLARCHAIN_SPARK_HADOOP_OUTPUT_ROOT")
  val SparkOutputRoot = k("spark.outputRoot", "SCHOLARCHAIN_SPARK_OUTPUT_ROOT")
  val SparkCheckpointDir = k("spark.checkpointDir", "SCHOLARCHAIN_SPARK_CHECKPOINT_DIR")
  val SparkPartitions = k("spark.partitions", "SCHOLARCHAIN_SPARK_PARTITIONS")
  val SparkCheckpointInterval =
    k("spark.checkpointInterval", "SCHOLARCHAIN_SPARK_CHECKPOINT_INTERVAL")
  val SparkCcMaxIterations =
    k("spark.iterations.connectedComponents", "SCHOLARCHAIN_SPARK_CC_MAX_ITERATIONS")
  val SparkLpaMaxIterations =
    k("spark.iterations.labelPropagation", "SCHOLARCHAIN_SPARK_LPA_MAX_ITERATIONS")
  val SparkKCoreMaxIterations =
    k("spark.iterations.kCore", "SCHOLARCHAIN_SPARK_KCORE_MAX_ITERATIONS")
  val SparkPathMaxDepth = k("spark.paths.maxDepth", "SCHOLARCHAIN_SPARK_PATH_MAX_DEPTH")
  val SparkPathMaxSources = k("spark.paths.maxSources", "SCHOLARCHAIN_SPARK_PATH_MAX_SOURCES")
  val SparkBenchmarkTopK = k("spark.benchmark.topK", "SCHOLARCHAIN_SPARK_BENCHMARK_TOP_K")
  val SparkBenchmarkRandomPairs =
    k("spark.benchmark.randomPairs", "SCHOLARCHAIN_SPARK_BENCHMARK_RANDOM_PAIRS")
  val SparkBenchmarkSeed = k("spark.benchmark.seed", "SCHOLARCHAIN_SPARK_BENCHMARK_SEED")
  val SparkBenchmarkExplicitPairs =
    k("spark.benchmark.explicitPairs", "SCHOLARCHAIN_SPARK_BENCHMARK_EXPLICIT_PAIRS")
  val SparkDistanceSampleSize =
    k("spark.distance.sampleSize", "SCHOLARCHAIN_SPARK_DISTANCE_SAMPLE_SIZE")
  val SparkDistanceSeed = k("spark.distance.seed", "SCHOLARCHAIN_SPARK_DISTANCE_SEED")
  val SparkDistanceDepthCap = k("spark.distance.depthCap", "SCHOLARCHAIN_SPARK_DISTANCE_DEPTH_CAP")

  /** Every spark key, in file order. */
  val sparkKeys: Vector[ConfigKey] = Vector(
    SparkGraphPolicyVersion,
    SparkErRunDir,
    SparkHadoopOutputRoot,
    SparkOutputRoot,
    SparkCheckpointDir,
    SparkPartitions,
    SparkCheckpointInterval,
    SparkWindows,
    SparkAllYearsWindowId,
    SparkMaxMergeClusterSize,
    SparkRepresentativeWorkCap,
    SparkMaxTeamWorkCap,
    SparkTemporalDeltaTopK,
    SparkCcMaxIterations,
    SparkLpaMaxIterations,
    SparkKCoreMaxIterations,
    SparkPathMaxDepth,
    SparkPathMaxSources,
    SparkBenchmarkTopK,
    SparkBenchmarkRandomPairs,
    SparkBenchmarkSeed,
    SparkBenchmarkExplicitPairs,
    SparkDistanceSampleSize,
    SparkDistanceSeed,
    SparkDistanceDepthCap
  )

  // Embeddings (config-v6, Phase 8). Every embedding key is file-only: no environment variable
  // changes the model, request limits, throttle, or spend controls. Only the two local output
  // roots have environment overrides.
  val EmbeddingProviderKey = fileOnly("embedding.provider")
  val EmbeddingModelKey = fileOnly("embedding.model")
  val EmbeddingDimension = fileOnly("embedding.dimension")
  val EmbeddingDtypeKey = fileOnly("embedding.dtype")
  val EmbeddingEndpoint = fileOnly("embedding.endpoint")
  val EmbeddingApiKeyEnvVar = fileOnly("embedding.apiKeyEnvVar")
  val EmbeddingMaxInputsPerRequest = fileOnly("embedding.maxInputsPerRequest")
  val EmbeddingMaxTokensPerRequest = fileOnly("embedding.maxTokensPerRequest")
  val EmbeddingRequestsPerMinute = fileOnly("embedding.throttle.requestsPerMinute")
  val EmbeddingTokensPerMinute = fileOnly("embedding.throttle.tokensPerMinute")
  val EmbeddingTokenCap = fileOnly("embedding.tokenCap")
  val EmbeddingFreeAllowanceTokens = fileOnly("embedding.freeAllowanceTokens")
  val EmbeddingPricePerMillionTokensUsd = fileOnly("embedding.pricePerMillionTokensUsd")
  val EmbeddingConservativeCharsPerToken = fileOnly("embedding.estimate.conservativeCharsPerToken")
  val EmbeddingTypicalCharsPerToken = fileOnly("embedding.estimate.typicalCharsPerToken")
  val EmbeddingRetryMaxAttempts = fileOnly("embedding.retry.maxAttempts")
  val EmbeddingRetryBaseBackoffMs = fileOnly("embedding.retry.baseBackoffMs")
  val EmbeddingRetryMaxBackoffMs = fileOnly("embedding.retry.maxBackoffMs")
  val EmbeddingRetryJitter = fileOnly("embedding.retry.jitter")
  val EmbeddingRequestTimeoutMs = fileOnly("embedding.requestTimeoutMs")
  val EmbeddingMaxRenderedTextChars = fileOnly("embedding.maxRenderedTextChars")
  val EmbeddingOutputRoot = k("embeddingOutput.outputRoot", "SCHOLARCHAIN_EMBEDDING_OUTPUT_ROOT")
  val FactFileRoot = k("embeddingOutput.factFileRoot", "SCHOLARCHAIN_FACT_FILE_ROOT")

  /** Every embedding and embedding-output key, in file order. */
  val embeddingKeys: Vector[ConfigKey] = Vector(
    EmbeddingProviderKey,
    EmbeddingModelKey,
    EmbeddingDimension,
    EmbeddingDtypeKey,
    EmbeddingEndpoint,
    EmbeddingApiKeyEnvVar,
    EmbeddingMaxInputsPerRequest,
    EmbeddingMaxTokensPerRequest,
    EmbeddingRequestsPerMinute,
    EmbeddingTokensPerMinute,
    EmbeddingTokenCap,
    EmbeddingFreeAllowanceTokens,
    EmbeddingPricePerMillionTokensUsd,
    EmbeddingConservativeCharsPerToken,
    EmbeddingTypicalCharsPerToken,
    EmbeddingRetryMaxAttempts,
    EmbeddingRetryBaseBackoffMs,
    EmbeddingRetryMaxBackoffMs,
    EmbeddingRetryJitter,
    EmbeddingRequestTimeoutMs,
    EmbeddingMaxRenderedTextChars,
    EmbeddingOutputRoot,
    FactFileRoot
  )

  val GraphLimit = k("retrieval.graphLimit", "SCHOLARCHAIN_RETRIEVAL_GRAPH_LIMIT")
  val VectorLimit = k("retrieval.vectorLimit", "SCHOLARCHAIN_RETRIEVAL_VECTOR_LIMIT")
  val MaxPathDepth = k("retrieval.maxPathDepth", "SCHOLARCHAIN_RETRIEVAL_MAX_PATH_DEPTH")
  val ContextTokenBudget =
    k("retrieval.contextTokenBudget", "SCHOLARCHAIN_RETRIEVAL_CONTEXT_TOKEN_BUDGET")
  val FusionPolicyVersion = fileOnly("retrieval.fusionPolicyVersion")
  val GraphTimeoutMs = k("retrieval.graphTimeoutMs", "SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS")
  val MaxSecondaryOrderings =
    k("retrieval.maxSecondaryOrderings", "SCHOLARCHAIN_RETRIEVAL_MAX_SECONDARY_ORDERINGS")

  // ---- Phase 9 (config-v7) ---------------------------------------------------------------------

  // Deployment switches: baseline defaults in the file, each with an environment override.
  val SwitchVectorBackend = k("switches.vectorBackend", "SCHOLARCHAIN_VECTOR_BACKEND")
  val SwitchLlmProvider = k("switches.llmProvider", "SCHOLARCHAIN_LLM_PROVIDER")
  // The runtime query-embedding provider. Its variable is deliberately not
  // SCHOLARCHAIN_EMBEDDING_PROVIDER: the embedding section stays file-only (Phase 8), and a variable
  // shaped like an embedding override must never change it.
  val SwitchEmbeddingProvider =
    k("switches.embeddingProvider", "SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER")
  val SwitchEmrMode = k("switches.emrMode", "SCHOLARCHAIN_EMR_MODE")
  val SwitchBudgetsEnabled = k("switches.budgetsEnabled", "SCHOLARCHAIN_BUDGETS_ENABLED")
  // Adapter switches of the Phase 10 services (config-v8).
  val SwitchGraphBackend = k("switches.graphBackend", "SCHOLARCHAIN_GRAPH_BACKEND")
  val SwitchStores = k("switches.stores", "SCHOLARCHAIN_STORES")
  val SwitchQueue = k("switches.queue", "SCHOLARCHAIN_QUEUE")

  val switchKeys: Vector[ConfigKey] = Vector(
    SwitchVectorBackend,
    SwitchLlmProvider,
    SwitchEmbeddingProvider,
    SwitchEmrMode,
    SwitchBudgetsEnabled,
    SwitchGraphBackend,
    SwitchStores,
    SwitchQueue
  )

  // Runtime LLM. The model IDs come from the environment (no file default; optional at load,
  // required and non-placeholder for a paid call). Every other key is file-only: prices, limits,
  // throttle, and caps change only by a reviewed file change.
  val RuntimeLlmModel = k("llm.model", "SCHOLARCHAIN_LLM_MODEL_ID")
  val RuntimeLlmBedrockModelId = k("llm.bedrockModelId", "SCHOLARCHAIN_BEDROCK_MODEL_ID")
  val RuntimeLlmApiKeyEnvVar = fileOnly("llm.apiKeyEnvVar")
  val RuntimeLlmMessagesEndpoint = fileOnly("llm.messagesEndpoint")
  val RuntimeLlmCountTokensEndpoint = fileOnly("llm.countTokensEndpoint")
  val RuntimeLlmAnthropicVersion = fileOnly("llm.anthropicVersion")
  val RuntimeLlmTierThreshold = fileOnly("llm.prices.tierThresholdInputTokens")
  val RuntimeLlmStandardInputPrice = fileOnly("llm.prices.standard.inputPerMillionUsd")
  val RuntimeLlmStandardOutputPrice = fileOnly("llm.prices.standard.outputPerMillionUsd")
  val RuntimeLlmLongInputPrice = fileOnly("llm.prices.longContext.inputPerMillionUsd")
  val RuntimeLlmLongOutputPrice = fileOnly("llm.prices.longContext.outputPerMillionUsd")
  val RuntimeLlmTemperature = fileOnly("llm.temperature")
  val RuntimeLlmPlannerMaxOutputTokens = fileOnly("llm.maxOutputTokens.planner")
  val RuntimeLlmSynthesisMaxOutputTokens = fileOnly("llm.maxOutputTokens.synthesis")
  val RuntimeLlmMaxInputTokensPerCall = fileOnly("llm.maxInputTokensPerCall")
  val RuntimeLlmMaxCallsPerQuery = fileOnly("llm.maxCallsPerQuery")
  val RuntimeLlmMalformedOutputRetries = fileOnly("llm.malformedOutputRetries")
  val RuntimeLlmRequestTimeoutMs = fileOnly("llm.requestTimeoutMs")
  val RuntimeLlmRequestsPerMinute = fileOnly("llm.throttle.requestsPerMinute")
  val RuntimeLlmMaxDollars = fileOnly("llm.runCaps.maxDollars")
  val RuntimeLlmMaxCalls = fileOnly("llm.runCaps.maxCalls")

  val llmKeys: Vector[ConfigKey] = Vector(
    RuntimeLlmModel,
    RuntimeLlmBedrockModelId,
    RuntimeLlmApiKeyEnvVar,
    RuntimeLlmMessagesEndpoint,
    RuntimeLlmCountTokensEndpoint,
    RuntimeLlmAnthropicVersion,
    RuntimeLlmTierThreshold,
    RuntimeLlmStandardInputPrice,
    RuntimeLlmStandardOutputPrice,
    RuntimeLlmLongInputPrice,
    RuntimeLlmLongOutputPrice,
    RuntimeLlmTemperature,
    RuntimeLlmPlannerMaxOutputTokens,
    RuntimeLlmSynthesisMaxOutputTokens,
    RuntimeLlmMaxInputTokensPerCall,
    RuntimeLlmMaxCallsPerQuery,
    RuntimeLlmMalformedOutputRetries,
    RuntimeLlmRequestTimeoutMs,
    RuntimeLlmRequestsPerMinute,
    RuntimeLlmMaxDollars,
    RuntimeLlmMaxCalls
  )

  // Vector subset (step 3a builder and the in-process backend). Selection settings are file-only.
  val VsMaxVectors = fileOnly("vectorSubset.maxVectors")
  val VsSourceRunDir = k("vectorSubset.sourceRunDir", "SCHOLARCHAIN_VECTOR_SUBSET_SOURCE_DIR")
  val VsSourceManifestSha256 = fileOnly("vectorSubset.sourceManifestSha256")
  val VsKnownAnswerQueriesPath = fileOnly("vectorSubset.knownAnswerQueriesPath")
  val VsOutputRoot = k("vectorSubset.outputRoot", "SCHOLARCHAIN_VECTOR_SUBSET_OUTPUT_ROOT")
  val VsSelectionPolicyVersion = fileOnly("vectorSubset.selectionPolicyVersion")
  val VsWindowIds = fileOnly("vectorSubset.selection.windowIds")
  val VsResearcherRankMetrics = fileOnly("vectorSubset.selection.researcherRankMetrics")
  val VsResearchersPerList = fileOnly("vectorSubset.selection.researchersPerList")
  val VsMaxResearchers = fileOnly("vectorSubset.selection.maxResearchers")
  val VsMaxCommunities = fileOnly("vectorSubset.selection.maxCommunities")
  val VsServingSource = k("vectorSubset.serving.source", "SCHOLARCHAIN_VECTOR_SUBSET_SOURCE")
  val VsServingLocalDir = k("vectorSubset.serving.localDir", "SCHOLARCHAIN_VECTOR_SUBSET_DIR")
  val VsServingS3ManifestKey =
    k("vectorSubset.serving.s3ManifestKey", "SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY")
  val VsServingTextLocalRoot =
    k("vectorSubset.serving.textLocalRoot", "SCHOLARCHAIN_TEXT_LOCAL_ROOT")

  val vectorSubsetKeys: Vector[ConfigKey] = Vector(
    VsMaxVectors,
    VsSourceRunDir,
    VsSourceManifestSha256,
    VsKnownAnswerQueriesPath,
    VsOutputRoot,
    VsSelectionPolicyVersion,
    VsWindowIds,
    VsResearcherRankMetrics,
    VsResearchersPerList,
    VsMaxResearchers,
    VsMaxCommunities,
    VsServingSource,
    VsServingLocalDir,
    VsServingS3ManifestKey,
    VsServingTextLocalRoot
  )

  // Query embeddings: file-only. The model is scholarchain.embedding.model (one key).
  val QeDocumentInputType = fileOnly("queryEmbedding.documentInputType")
  val QeTokenCapPerPhase = fileOnly("queryEmbedding.tokenCapPerPhase")

  val RuntimeOutputRoot = k("runtimeOutput.root", "SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT")

  /** Heap bound of the local graph backend JVM, in the `-Xmx` form (Phase 9 step 3b). */
  val LocalGraphMaxHeap = k("localGraph.maxHeap", "SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP")

  /** Not a configuration path: the variable a paid embedding run must set to the embedding model
    * (`scholarchain.embedding.model`) as a confirmation ([[PaidRunCheck]]). The loader does not
    * read it, so it never changes the model.
    */
  val EmbeddingModelConfirmationEnvVar = "SCHOLARCHAIN_EMBEDDING_MODEL_ID"

  /** The synchronous `POST /v1/query` deadline. Moved from `operations.synchronousDeadlineMs` in
    * config-v8 (same variable). Defined here, before [[Removed]], because the removed setting names
    * it as its replacement and object fields initialize in order.
    */
  val SynchronousDeadlineMs =
    k("api.synchronousDeadlineMs", "SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS")

  private val NoBetweenness =
    "no betweenness is computed in this layout; the bridge measure is the participation " +
      "coefficient (spark.iterations.labelPropagation caps the label propagation it depends on)"

  /** Every removed setting.
    *   - config-v3 (Phase 5 Session B step 3b, human ruling in repair 03):
    *     `models.adjudicationModel` and `SCHOLARCHAIN_ADJUDICATION_MODEL_ID`;
    *     `entityResolution.llm.model` is the single source for the adjudication model.
    *   - config-v4 (Phase 6 step 1): the `graph` section; the `spark` section replaces it.
    */
  val Removed: Vector[RemovedSetting] = Vector(
    RemovedSetting(
      "scholarchain.models.adjudicationModel",
      Some("SCHOLARCHAIN_ADJUDICATION_MODEL_ID"),
      "config-v3",
      Some(LlmModel),
      ""
    ),
    RemovedSetting(
      "scholarchain.graph.policyVersion",
      Some("SCHOLARCHAIN_GRAPH_POLICY_VERSION"),
      "config-v4",
      Some(SparkGraphPolicyVersion),
      ""
    ),
    RemovedSetting(
      "scholarchain.graph.windows",
      Some("SCHOLARCHAIN_GRAPH_WINDOWS"),
      "config-v4",
      Some(SparkWindows),
      ""
    ),
    RemovedSetting(
      "scholarchain.graph.maxRepresentativeWorkIds",
      None,
      "config-v4",
      Some(SparkRepresentativeWorkCap),
      ""
    ),
    RemovedSetting(
      "scholarchain.graph.community.algorithm",
      Some("SCHOLARCHAIN_COMMUNITY_ALGORITHM"),
      "config-v4",
      None,
      "weighted synchronous label propagation is the only community algorithm (graph policy)"
    ),
    RemovedSetting(
      "scholarchain.graph.community.maxIterations",
      Some("SCHOLARCHAIN_COMMUNITY_MAX_ITERATIONS"),
      "config-v4",
      Some(SparkLpaMaxIterations),
      ""
    ),
    RemovedSetting(
      "scholarchain.graph.bridge.algorithm",
      Some("SCHOLARCHAIN_BRIDGE_ALGORITHM"),
      "config-v4",
      None,
      NoBetweenness
    ),
    RemovedSetting(
      "scholarchain.graph.bridge.sampleSize",
      Some("SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE"),
      "config-v4",
      None,
      NoBetweenness
    ),
    RemovedSetting(
      "scholarchain.graph.bridge.randomSeed",
      Some("SCHOLARCHAIN_BRIDGE_RANDOM_SEED"),
      "config-v4",
      None,
      NoBetweenness
    )
  ) ++ removedInV5

  /** config-v5 (Phase 7 step 1): the `storage` section replaces the top-level `neptune`,
    * `dynamodb`, and `s3Vectors` sections and `application.region`. Variables that are still read
    * under the new paths (AWS_REGION, SCHOLARCHAIN_NEPTUNE_*, SCHOLARCHAIN_VECTOR_BUCKET) are not
    * listed as removed variables; only the two retired table variables are.
    */
  private def removedInV5: Vector[RemovedSetting] =
    def moved(path: String, to: ConfigKey) =
      RemovedSetting(s"scholarchain.$path", None, "config-v5", Some(to), "")
    Vector(
      moved("application.region", StorageRegion),
      moved("neptune.endpoint", NeptuneEndpoint),
      moved("neptune.port", NeptunePort),
      moved("neptune.queryTimeoutMs", NeptuneQueryTimeoutMs),
      RemovedSetting(
        "scholarchain.dynamodb.metricsTable",
        Some("SCHOLARCHAIN_DYNAMODB_METRICS_TABLE"),
        "config-v5",
        None,
        "the Phase 7 tables are RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, and " +
          "ArtifactRegistry (scholarchain.storage.dynamodb.tables); no metrics table is " +
          "implemented (lightweight cut: metrics are read from Neptune)"
      ),
      RemovedSetting(
        "scholarchain.dynamodb.evidenceTable",
        Some("SCHOLARCHAIN_DYNAMODB_EVIDENCE_TABLE"),
        "config-v5",
        Some(EvidenceBundleTable),
        ""
      ),
      moved("s3Vectors.vectorBucket", VectorBucket),
      moved("s3Vectors.indexes.researchers", ResearcherProfileIndex),
      moved("s3Vectors.indexes.communities", CollaborationCommunityIndex),
      moved("s3Vectors.indexes.abstracts", PaperAbstractIndex),
      moved("s3Vectors.indexes.paths", CollaborationPathIndex),
      moved("s3Vectors.indexes.topicInstitutions", TopicInstitutionSummaryIndex)
    ) ++ removedInV7

  /** config-v7 (Phase 9 step 1): the `models` section is removed. `scholarchain.embedding.model` is
    * the single embedding model key (the models.embeddingModel / embedding.model duplication is
    * retired) and `scholarchain.llm.model` is the runtime LLM model; claim verification is
    * deterministic code, so no verification model exists. A file that still sets one of these paths
    * is rejected. Their old environment variables are not rejected and not read as settings:
    * SCHOLARCHAIN_SYNTHESIS_MODEL_ID and SCHOLARCHAIN_VERIFICATION_MODEL_ID are ignored, and
    * SCHOLARCHAIN_EMBEDDING_MODEL_ID is only the paid-run confirmation of the embedding model
    * ([[EmbeddingModelConfirmationEnvVar]]). They stay tolerated because test fixtures owned by
    * other agents still set them; rejecting them is a later config version's change.
    */
  private def removedInV7: Vector[RemovedSetting] = Vector(
    RemovedSetting(
      "scholarchain.models.embeddingModel",
      None,
      "config-v7",
      Some(EmbeddingModelKey),
      ""
    ),
    RemovedSetting(
      "scholarchain.models.synthesisModel",
      None,
      "config-v7",
      Some(RuntimeLlmModel),
      ""
    ),
    RemovedSetting(
      "scholarchain.models.verificationModel",
      None,
      "config-v7",
      None,
      "claim verification is deterministic code (Phase 9); no verification model exists"
    )
  ) ++ removedInV8

  /** config-v8 (Phase 10 step 1): `operations.synchronousDeadlineMs` moves to
    * `api.synchronousDeadlineMs` (one key: the deadline belongs to the query API). Its variable
    * SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS is read under the new path, so it is not a removed
    * variable.
    */
  private def removedInV8: Vector[RemovedSetting] = Vector(
    RemovedSetting(
      "scholarchain.operations.synchronousDeadlineMs",
      None,
      "config-v8",
      Some(SynchronousDeadlineMs),
      ""
    )
  )

  /** Removed settings by environment variable name. */
  val RemovedByEnvVar: Map[String, RemovedSetting] =
    Removed.flatMap(r => r.envVar.map(_ -> r)).toMap

  /** Removed environment variables that have a replacement, with the replacing setting. */
  val RemovedEnvVars: Map[String, ConfigKey] =
    Removed.flatMap(r => for e <- r.envVar; k <- r.replacement yield e -> k).toMap

  /** Removed file paths that have a replacement, with the replacing setting. */
  val RemovedPaths: Map[String, ConfigKey] =
    Removed.flatMap(r => r.replacement.map(r.path -> _)).toMap

  val MaxWorkflowRetries = k("operations.maxWorkflowRetries", "SCHOLARCHAIN_MAX_WORKFLOW_RETRIES")
  val MaxConcurrentLlmCalls =
    k("operations.maxConcurrentLlmCalls", "SCHOLARCHAIN_MAX_CONCURRENT_LLM_CALLS")

  val ApiAuthSecretId = k("secrets.apiAuthSecretId", "SCHOLARCHAIN_API_AUTH_SECRET_ID")

  // ---- Phase 10 (config-v8) --------------------------------------------------------------------

  val ApiBindHost = k("api.bindHost", "SCHOLARCHAIN_API_BIND_HOST")
  val ApiQueryPort = k("api.ports.queryApi", "SCHOLARCHAIN_QUERY_API_PORT")
  val ApiEvidenceGraphPort = k("api.ports.evidenceGraphApi", "SCHOLARCHAIN_EVIDENCE_GRAPH_API_PORT")
  val ApiJobWorkerPort = k("api.ports.jobWorker", "SCHOLARCHAIN_JOB_WORKER_PORT")

  /** NAME of the bearer-token variable; file-only (the token itself is never configuration). */
  val ApiTokenEnvVar = fileOnly("api.auth.tokenEnvVar")
  val ApiMaxRequestBytes = k("api.maxRequestBytes", "SCHOLARCHAIN_API_MAX_REQUEST_BYTES")
  // SynchronousDeadlineMs (api.synchronousDeadlineMs) is defined before [[Removed]], which names
  // it as a replacement and is initialized first.
  val ApiStoreTimeoutMs = k("api.timeouts.storeMs", "SCHOLARCHAIN_API_STORE_TIMEOUT_MS")
  val ApiQueueTimeoutMs = k("api.timeouts.queueMs", "SCHOLARCHAIN_API_QUEUE_TIMEOUT_MS")
  val ApiVectorTimeoutMs = k("api.timeouts.vectorMs", "SCHOLARCHAIN_API_VECTOR_TIMEOUT_MS")
  val ApiReadRetryMaxAttempts =
    k("api.readRetry.maxAttempts", "SCHOLARCHAIN_API_READ_RETRY_MAX_ATTEMPTS")
  val ApiReadRetryBaseBackoffMs =
    k("api.readRetry.baseBackoffMs", "SCHOLARCHAIN_API_READ_RETRY_BASE_BACKOFF_MS")
  val ApiReadRetryMaxBackoffMs =
    k("api.readRetry.maxBackoffMs", "SCHOLARCHAIN_API_READ_RETRY_MAX_BACKOFF_MS")
  val ApiReadRetryJitter = fileOnly("api.readRetry.jitter")
  val ApiBreakerFailureThreshold =
    k("api.circuitBreaker.failureThreshold", "SCHOLARCHAIN_API_BREAKER_FAILURE_THRESHOLD")
  val ApiBreakerOpenMs = k("api.circuitBreaker.openMs", "SCHOLARCHAIN_API_BREAKER_OPEN_MS")
  val ApiBreakerHalfOpenMaxCalls =
    k("api.circuitBreaker.halfOpenMaxCalls", "SCHOLARCHAIN_API_BREAKER_HALF_OPEN_MAX_CALLS")
  val ApiRateLimitPerMinute =
    k("api.rateLimit.requestsPerMinutePerToken", "SCHOLARCHAIN_API_RATE_LIMIT_PER_MINUTE")
  val ApiRateLimitBurst = k("api.rateLimit.burst", "SCHOLARCHAIN_API_RATE_LIMIT_BURST")

  /** The hourly LLM budget is file-only, like the LLM run caps. */
  val ApiLlmMaxCallsPerHour = fileOnly("api.llmBudget.maxCallsPerHour")
  val ApiLlmMaxDollarsPerHour = fileOnly("api.llmBudget.maxDollarsPerHour")
  val ApiIdempotencyTtlSeconds =
    k("api.idempotencyTtlSeconds", "SCHOLARCHAIN_API_IDEMPOTENCY_TTL_SECONDS")
  val ApiMaxThreads = k("api.threadPool.maxThreads", "SCHOLARCHAIN_API_MAX_THREADS")
  val ApiMaxQueuedRequests =
    k("api.threadPool.maxQueuedRequests", "SCHOLARCHAIN_API_MAX_QUEUED_REQUESTS")
  val ApiEvidenceExcerptChars = fileOnly("api.evidenceExcerptChars")

  val apiKeys: Vector[ConfigKey] = Vector(
    ApiBindHost,
    ApiQueryPort,
    ApiEvidenceGraphPort,
    ApiJobWorkerPort,
    ApiTokenEnvVar,
    ApiMaxRequestBytes,
    SynchronousDeadlineMs,
    ApiStoreTimeoutMs,
    ApiQueueTimeoutMs,
    ApiVectorTimeoutMs,
    ApiReadRetryMaxAttempts,
    ApiReadRetryBaseBackoffMs,
    ApiReadRetryMaxBackoffMs,
    ApiReadRetryJitter,
    ApiBreakerFailureThreshold,
    ApiBreakerOpenMs,
    ApiBreakerHalfOpenMaxCalls,
    ApiRateLimitPerMinute,
    ApiRateLimitBurst,
    ApiLlmMaxCallsPerHour,
    ApiLlmMaxDollarsPerHour,
    ApiIdempotencyTtlSeconds,
    ApiMaxThreads,
    ApiMaxQueuedRequests,
    ApiEvidenceExcerptChars
  )

  val JobsVisibilityTimeoutSeconds =
    k("jobs.visibilityTimeoutSeconds", "SCHOLARCHAIN_JOBS_VISIBILITY_TIMEOUT_SECONDS")
  val JobsMaxReceives = k("jobs.maxReceives", "SCHOLARCHAIN_JOBS_MAX_RECEIVES")
  val JobsReceiveWaitSeconds =
    k("jobs.receiveWaitSeconds", "SCHOLARCHAIN_JOBS_RECEIVE_WAIT_SECONDS")
  val JobsLocalQueueCapacity =
    k("jobs.localQueueCapacity", "SCHOLARCHAIN_JOBS_LOCAL_QUEUE_CAPACITY")
  val JobsWorkerConcurrency = k("jobs.workerConcurrency", "SCHOLARCHAIN_JOBS_WORKER_CONCURRENCY")
  val JobsRecordTtlSeconds = k("jobs.recordTtlSeconds", "SCHOLARCHAIN_JOBS_RECORD_TTL_SECONDS")
  // Phase 10 Session B repair 02, ruling R4: worker backoff between failed receives.
  val JobsReceiveBackoffMinMs =
    k("jobs.receiveBackoffMinMs", "SCHOLARCHAIN_JOBS_RECEIVE_BACKOFF_MIN_MS")
  val JobsReceiveBackoffMaxMs =
    k("jobs.receiveBackoffMaxMs", "SCHOLARCHAIN_JOBS_RECEIVE_BACKOFF_MAX_MS")

  val jobsKeys: Vector[ConfigKey] = Vector(
    JobsQueueName,
    JobsDeadLetterQueueName,
    JobsVisibilityTimeoutSeconds,
    JobsMaxReceives,
    JobsReceiveWaitSeconds,
    JobsLocalQueueCapacity,
    JobsWorkerConcurrency,
    JobsRecordTtlSeconds,
    JobsReceiveBackoffMinMs,
    JobsReceiveBackoffMaxMs
  )

  // Graph exploration bounds: file-only (a bound changes only by a reviewed file change).
  val GxMaxDepth = fileOnly("graphExploration.maxDepth")
  val GxDefaultDepth = fileOnly("graphExploration.defaultDepth")
  val GxMaxLimit = fileOnly("graphExploration.maxLimit")
  val GxDefaultLimit = fileOnly("graphExploration.defaultLimit")
  val GxEdgeTypes = fileOnly("graphExploration.edgeTypes")
  // Phase 10 Session B repair 02, ruling R3: largest cursor page offset.
  val GxMaxCursorOffset = fileOnly("graphExploration.maxCursorOffset")

  val graphExplorationKeys: Vector[ConfigKey] =
    Vector(GxMaxDepth, GxDefaultDepth, GxMaxLimit, GxDefaultLimit, GxEdgeTypes, GxMaxCursorOffset)

  // Emulator profile: accepted only when application.environment is "emulator".
  val EmulatorS3Endpoint = k("emulator.endpoints.s3", "SCHOLARCHAIN_EMULATOR_S3_ENDPOINT")
  val EmulatorDynamoDbEndpoint =
    k("emulator.endpoints.dynamodb", "SCHOLARCHAIN_EMULATOR_DYNAMODB_ENDPOINT")
  val EmulatorS3VectorsEndpoint =
    k("emulator.endpoints.s3Vectors", "SCHOLARCHAIN_EMULATOR_S3_VECTORS_ENDPOINT")
  val EmulatorNeptuneEndpoint =
    k("emulator.endpoints.neptune", "SCHOLARCHAIN_EMULATOR_NEPTUNE_ENDPOINT")
  val EmulatorSqsEndpoint = k("emulator.endpoints.sqs", "SCHOLARCHAIN_EMULATOR_SQS_ENDPOINT")
  val EmulatorTrustStorePath =
    k("emulator.trustStorePath", "SCHOLARCHAIN_EMULATOR_TRUST_STORE_PATH")

  val emulatorEndpointKeys: Vector[ConfigKey] = Vector(
    EmulatorS3Endpoint,
    EmulatorDynamoDbEndpoint,
    EmulatorS3VectorsEndpoint,
    EmulatorNeptuneEndpoint,
    EmulatorSqsEndpoint
  )

  val emulatorKeys: Vector[ConfigKey] = emulatorEndpointKeys :+ EmulatorTrustStorePath

  val all: Vector[ConfigKey] = Vector(
    ConfigVersion,
    Environment
  ) ++ storageKeys ++ Vector(
    ResearcherIdentityVersion,
    ErPolicyVersion,
    ErAcceptThreshold,
    ErRejectThreshold,
    ErLlmBandMin,
    ErLlmBandMax,
    LlmEndpoint,
    LlmModel,
    LlmModelDigest,
    LlmNumCtx,
    LlmNumPredict,
    LlmTemperature,
    LlmSeed,
    LlmRequestTimeoutMs,
    LlmMaxAdjudicationsPerRun,
    LlmCacheDir,
    LlmPromptFieldTokenBudget,
    ErMaxBlockSize,
    ErMaxSplitInputSize,
    ErResearcherFallbackOrder,
    ErWorkFallbackOrder,
    ErTitlePrefixTokens,
    ErMaxCoauthorSegments,
    GiantTeamThreshold,
    MaxPairExpansionPerWork,
    DefaultReducers,
    ReducerOverrides,
    IntermediateCompressionCodec,
    DblpRecordTypes,
    DblpMaxRecordBytes,
    LocalInputRoot,
    LocalOutputRoot,
    LocalMaxTasks
  ) ++ sparkKeys ++ embeddingKeys ++ Vector(
    GraphLimit,
    VectorLimit,
    MaxPathDepth,
    ContextTokenBudget,
    FusionPolicyVersion,
    GraphTimeoutMs,
    MaxSecondaryOrderings
  ) ++ switchKeys ++ llmKeys ++ vectorSubsetKeys ++ Vector(
    QeDocumentInputType,
    QeTokenCapPerPhase,
    RuntimeOutputRoot,
    LocalGraphMaxHeap
  ) ++ apiKeys ++ jobsKeys ++ graphExplorationKeys ++ emulatorKeys ++ Vector(
    MaxWorkflowRetries,
    MaxConcurrentLlmCalls,
    ApiAuthSecretId
  )

  /** Every overriding environment variable, plus the file selector and the paid-run confirmation
    * variable.
    */
  def environmentVariables: Vector[String] =
    (ConfigFileEnvVar +: all.flatMap(_.envVar)) :+ EmbeddingModelConfirmationEnvVar

/** Validation ranges and allowed values the loader enforces. These are bounds on what a
  * configuration may say, not defaults; defaults live only in the versioned HOCON files.
  */
object ConfigRanges:
  /** Same bounds as `scholarchain.entityresolution.blocking.BlockingPolicy`. */
  val MaxBlockSize: Range.Inclusive = 2 to 100000
  val MaxSplitInputSizeUpperBound: Int = 10000000
  val TitlePrefixTokens: Range.Inclusive = 1 to 20
  val MaxCoauthorSegments: Range.Inclusive = 1 to 64

  val GiantTeamThreshold: Range.Inclusive = 2 to 100000
  val MaxPairExpansionPerWorkMin: Long = 1L
  val MaxPairExpansionPerWorkMax: Long = 1000000000000L
  val Reducers: Range.Inclusive = 1 to 10000

  /** Bytes in one DBLP top-level record: 1 KiB to 1 GiB. The upper bound keeps one record well
    * inside a JVM array and a task heap; the lower bound keeps every ordinary record readable.
    */
  val DblpMaxRecordBytes: Range.Inclusive = 1024 to (1 << 30)

  /** Concurrent map tasks, and separately reduce tasks, of the local (in-process) job runner. */
  val LocalMaxTasks: Range.Inclusive = 1 to 256

  /** LLM endpoint hosts accepted by configuration validation (CLAUDE.md, `entityResolutionLlm`
    * network rule). Literal hosts only; resolved-address checks belong to the client. `::1` is
    * written in brackets in a URL, so the bracketed form is listed.
    */
  val LoopbackHosts: Set[String] = Set("127.0.0.1", "[::1]", "localhost")

  /** URL schemes accepted for the LLM endpoint. */
  val LlmEndpointSchemes: Set[String] = Set("http", "https")

  /** Served model name, for example an Ollama tag such as `qwen2.5:3b`. */
  val ModelName = "[A-Za-z0-9][A-Za-z0-9._:/\\-]*"

  /** Model digest: 64 lower-case hex digits (the SHA-256 that Ollama reports in `/api/tags`). */
  val ModelDigest = "[0-9a-f]{64}"

  /** Ollama `num_ctx`: context window in tokens. */
  val LlmNumCtx: Range.Inclusive = 256 to 32768

  /** Ollama `num_predict`: largest number of generated tokens per call. */
  val LlmNumPredict: Range.Inclusive = 1 to 4096

  /** Sampling temperature. */
  val LlmTemperatureMax: Double = 2.0

  /** Ollama `seed`. */
  val LlmSeed: Range.Inclusive = 0 to Int.MaxValue

  /** Per-request timeout in milliseconds: 1 s to 10 min. */
  val LlmRequestTimeoutMs: Range.Inclusive = 1000 to 600000

  /** Largest number of LLM adjudications in one run. 0 means the run makes no LLM call. */
  val LlmMaxAdjudicationsPerRun: Range.Inclusive = 0 to 10000

  /** Prompt token budget per input field. Must also be below `numCtx` (checked at load). */
  val LlmPromptFieldTokenBudget: Range.Inclusive = 1 to 4096

  /** Written alone, means an empty fallback order (a blank environment value counts as unset). */
  val NoFallback = "NONE"

  /** Syntax of a blocking key type name; membership is checked by `BlockingPolicy.parseOrder`. */
  val FallbackTypeName = "[A-Z][A-Z0-9_]*"

  /** Syntax of a job name in `pipeline.reducers.overrides`. */
  val JobName = "[a-z][a-z0-9\\-]*"

  // ---- spark (config-v4) ----------------------------------------------------------------------

  /** Years a window may name: the four-digit years core accepts on records. */
  val WindowYears: Range.Inclusive = 1000 to 9999
  val SparkPartitions: Range.Inclusive = 1 to 100000
  val SparkCheckpointInterval: Range.Inclusive = 1 to 10000
  val SparkMaxMergeClusterSize: Range.Inclusive = 1 to 1000000
  val SparkRepresentativeWorkCap: Range.Inclusive = 1 to 1000
  val SparkMaxTeamWorkCap: Range.Inclusive = 1 to 100000
  val SparkTemporalDeltaTopK: Range.Inclusive = 1 to 10000000
  val SparkIterations: Range.Inclusive = 1 to 100000

  /** Hops of a bounded BFS (paths and distance estimates). */
  val SparkDepth: Range.Inclusive = 1 to 64
  val SparkPathMaxSources: Range.Inclusive = 1 to 100000
  val SparkBenchmarkTopK: Range.Inclusive = 0 to 1000
  val SparkBenchmarkRandomPairs: Range.Inclusive = 0 to 100000
  val SparkDistanceSampleSize: Range.Inclusive = 1 to 100000

  // ---- storage (config-v5) --------------------------------------------------------------------

  /** AWS Region code, for example `us-east-1` or `us-gov-west-1`. */
  val RegionForm = "[a-z]{2}(-[a-z]+)+-[0-9]{1,2}"

  /** S3 general purpose bucket names: 3-63 characters, lower-case letters, digits, '.', '-'. */
  val BucketNameForm = "[a-z0-9][a-z0-9.\\-]{1,61}[a-z0-9]"

  /** S3 vector bucket names: 3-63 characters, lower-case letters, digits, '-'. */
  val VectorBucketNameForm = "[a-z0-9][a-z0-9\\-]{1,61}[a-z0-9]"

  /** A Neptune endpoint host name (no scheme, no port), at most 253 characters. */
  val HostNameForm = "[a-z0-9]([a-z0-9\\-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9\\-]*[a-z0-9])?)+"

  /** An IAM role ARN in any partition. */
  val RoleArnForm = "arn:aws(-[a-z]+)*:iam::[0-9]{12}:role/[A-Za-z0-9+=,.@_/\\-]{1,512}"

  /** DynamoDB table names: 3-255 characters, letters, digits, '_', '-', '.'. */
  val TableNameForm = "[A-Za-z0-9_.\\-]{3,255}"

  val NeptunePort: Range.Inclusive = 1 to 65535
  val NeptuneQueryTimeoutMs: Range.Inclusive = 100 to 600000

  /** The bounded shortest-path template (T5) never searches deeper than 6 hops. */
  val NeptuneMaxPathDepth: Range.Inclusive = 1 to 6

  /** Read templates return at most 100 rows. */
  val NeptuneMaxResultLimit: Range.Inclusive = 1 to 100
  val NeptuneLoadPollIntervalMs: Range.Inclusive = 1000 to 600000
  val NeptuneLoadTimeoutMs: Range.Inclusive = 60000 to 86400000

  /** DynamoDB BatchWriteItem takes at most 25 items. */
  val DynamoDbBatchSize: Range.Inclusive = 1 to 25

  /** QuerySession TTL: 1 hour to 30 days. */
  val QuerySessionTtlSeconds: Range.Inclusive = 3600 to 2592000

  /** S3 Vectors PutVectors takes at most 500 vectors. */
  val S3VectorsBatchSize: Range.Inclusive = 1 to 500

  /** S3 Vectors QueryVectors top-K (the documented limit when checked, 2026-11-17). */
  val S3VectorsMaxTopK: Range.Inclusive = 1 to 30

  val RetryMaxAttempts: Range.Inclusive = 1 to 20
  val RetryBackoffMs: Range.Inclusive = 1 to 300000
  val ApiCallTimeoutMs: Range.Inclusive = 100 to 600000

  // ---- embedding (config-v6) ------------------------------------------------------------------

  /** Environment variable names that look like secrets. The loader never offers such a variable to
    * `${?VAR}` substitution, so no configuration file can copy a secret into a setting, and
    * `scholarchain.embedding.apiKeyEnvVar` must name a variable of this shape.
    */
  val SecretEnvNameForm: String =
    "[A-Z_][A-Z0-9_]*(_API_KEY|_SECRET|_SECRET_KEY|_SECRET_ACCESS_KEY|_TOKEN|_SESSION_TOKEN|" +
      "_PASSWORD|_CREDENTIALS|_PRIVATE_KEY)"

  /** Output dimensions Voyage accepts for its voyage-4 family (checked 2026-11-18). */
  val VoyageDimensions: Set[Int] = Set(256, 512, 1024, 2048)

  /** Vector dimensions any provider may use (the S3 Vectors range). */
  val EmbeddingDimension: Range.Inclusive = 1 to 4096

  /** Voyage voyage-4 request limits (checked 2026-11-18): at most 1,000 inputs and 320,000 tokens.
    */
  val EmbeddingMaxInputsPerRequest: Range.Inclusive = 1 to 1000
  val EmbeddingMaxTokensPerRequestMax: Long = 320000L

  /** Voyage usage tier 1 limits for voyage-4 (checked 2026-11-18): 2,000 requests and 8M tokens per
    * minute. The configured throttle may not exceed them.
    */
  val EmbeddingRequestsPerMinute: Range.Inclusive = 1 to 2000
  val EmbeddingTokensPerMinuteMax: Long = 8000000L

  /** Bound on a configured per-run token cap. */
  val EmbeddingTokenCapMax: Long = 1000000000L

  /** Bound on a configured free allowance. */
  val EmbeddingFreeAllowanceMax: Long = 100000000000L

  /** Bound on a configured price per million tokens, in US dollars. */
  val EmbeddingPriceMax: Double = 1000.0

  /** Characters per token used for estimates. */
  val EmbeddingCharsPerToken: Range.Inclusive = 1 to 16

  val EmbeddingRequestTimeoutMs: Range.Inclusive = 1000 to 600000
  val EmbeddingMaxRenderedTextChars: Range.Inclusive = 1 to 100000

  /** URL schemes accepted for the embedding endpoint (http only with a loopback host). */
  val EmbeddingEndpointSchemes: Set[String] = Set("https", "http")

  // ---- runtime (config-v7) --------------------------------------------------------------------

  /** Anthropic `anthropic-version` header values: a date. */
  val AnthropicVersionForm = "[0-9]{4}-[0-9]{2}-[0-9]{2}"

  /** Every key-variable name of the runtime LLM starts with this prefix, so a plain
    * `ANTHROPIC_API_KEY` (read by vendor SDKs by default) is never configured.
    */
  val RuntimeKeyEnvPrefix = "SCHOLARCHAIN_"

  val LlmTierThresholdInputTokens: Range.Inclusive = 1 to 10000000
  val LlmPriceMax: Double = 1000.0

  /** Anthropic Messages temperature range. */
  val RuntimeLlmTemperatureMax: Double = 1.0
  val RuntimeLlmMaxOutputTokens: Range.Inclusive = 1 to 8192
  val RuntimeLlmMaxCallsPerQuery: Range.Inclusive = 1 to 10
  val RuntimeLlmMalformedOutputRetries: Range.Inclusive = 0 to 3
  val RuntimeLlmRequestTimeoutMs: Range.Inclusive = 1000 to 600000
  val RuntimeLlmRequestsPerMinute: Range.Inclusive = 1 to 1000
  val RuntimeLlmMaxCalls: Range.Inclusive = 1 to 1000

  /** Upper bound of a configured run dollar cap: the project's total LLM budget ($25). */
  val RuntimeLlmMaxDollars: Double = 25.0

  val VectorSubsetResearchersPerList: Range.Inclusive = 1 to 10000
  val QueryEmbeddingTokenCap: Range.Inclusive = 1 to 1000000
  val RetrievalGraphTimeoutMs: Range.Inclusive = 100 to 600000

  /** `retrieval.maxSecondaryOrderings`: 0 (no secondary ordering) up to every allowlisted
    * secondary-ordering metric except the primary one (query-plan-v3).
    */
  val RetrievalMaxSecondaryOrderings: Range.Inclusive =
    0 to scholarchain.core.runtime.QueryPlan.MaxSecondaryOrderingsBound

  /** Bytes allowed for `localGraph.maxHeap`: 64m to 3g. The upper end is the Phase 9 work order's
    * bound (step 3b): if the compact load needs more, the answer is a human decision, not a larger
    * value here.
    */
  val LocalGraphMaxHeapMinBytes: Long = 64L << 20
  val LocalGraphMaxHeapMaxBytes: Long = 3L << 30
  val LocalGraphMaxHeapRangeText: String = "[64m, 3g]"

  // ---- services (config-v8) -------------------------------------------------------------------

  /** Listen address: an IPv4 literal (each octet 0..255) or `localhost`. */
  val BindHostForm: String =
    "localhost|((25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])\\.){3}" +
      "(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"

  /** Unprivileged ports only. */
  val ApiPort: Range.Inclusive = 1024 to 65535
  val ApiMaxRequestBytes: Range.Inclusive = 1024 to 1048576
  val ApiSynchronousDeadlineMs: Range.Inclusive = 1000 to 600000
  val ApiDownstreamTimeoutMs: Range.Inclusive = 100 to 600000

  /** Attempts of an idempotent read, the first included. */
  val ApiReadRetryMaxAttempts: Range.Inclusive = 1 to 5
  val ApiBreakerFailureThreshold: Range.Inclusive = 1 to 1000
  val ApiBreakerOpenMs: Range.Inclusive = 1000 to 600000
  val ApiBreakerHalfOpenMaxCalls: Range.Inclusive = 1 to 100
  val ApiRateLimitPerMinute: Range.Inclusive = 1 to 100000
  val ApiRateLimitBurst: Range.Inclusive = 1 to 10000
  val ApiLlmMaxCallsPerHour: Range.Inclusive = 0 to 100000

  /** Idempotency record lifetime: 1 minute to 30 days. */
  val ApiIdempotencyTtlSeconds: Range.Inclusive = 60 to 2592000
  val ApiMaxThreads: Range.Inclusive = 1 to 256
  val ApiMaxQueuedRequests: Range.Inclusive = 0 to 10000

  /** Evidence excerpt: at most the query-evidence text bound (8,000 characters). */
  val ApiEvidenceExcerptChars: Range.Inclusive =
    1 to scholarchain.core.runtime.QueryEvidence.MaxTextChars

  /** SQS queue names: 1 to 80 letters, digits, '_', '-' (no FIFO queues). */
  val QueueNameForm: String = "[A-Za-z0-9_\\-]{1,80}"

  /** SQS visibility timeout: up to 12 hours. */
  val JobsVisibilityTimeoutSeconds: Range.Inclusive = 1 to 43200

  /** SQS maxReceiveCount. */
  val JobsMaxReceives: Range.Inclusive = 1 to 1000

  /** SQS WaitTimeSeconds. */
  val JobsReceiveWaitSeconds: Range.Inclusive = 0 to 20
  val JobsLocalQueueCapacity: Range.Inclusive = 1 to 100000
  val JobsWorkerConcurrency: Range.Inclusive = 1 to 64

  /** Job record lifetime: 1 hour to 30 days. */
  val JobsRecordTtlSeconds: Range.Inclusive = 3600 to 2592000

  /** Worker receive backoff (repair 02 ruling R4): first delay ceiling 1 ms to 1 minute. */
  val JobsReceiveBackoffMinMs: Range.Inclusive = 1 to 60000

  /** Worker receive backoff cap: 1 ms to 5 minutes, and at least the minimum. */
  val JobsReceiveBackoffMaxMs: Range.Inclusive = 1 to 300000

  /** Largest cursor page offset (repair 02 ruling R3): 1 to the API's hard ceiling. */
  val GxMaxCursorOffset: Range.Inclusive = 1 to scholarchain.core.api.GraphApiBounds.MaxOffset

  /** Emulator endpoint hosts other than loopback literals: one DNS label (a compose service name
    * such as `localstack`), never a dotted name, so an override cannot name a real AWS endpoint.
    */
  val EmulatorHostLabelForm: String = "[a-z0-9]([a-z0-9\\-]{0,61}[a-z0-9])?"

  /** Top-level element names of the `<dblp>` content model in `datasets/samples/dblp/dblp.dtd`. */
  val DblpTopLevelElements: Vector[String] = Vector(
    "article",
    "inproceedings",
    "proceedings",
    "book",
    "incollection",
    "phdthesis",
    "mastersthesis",
    "www",
    "person",
    "data"
  )
