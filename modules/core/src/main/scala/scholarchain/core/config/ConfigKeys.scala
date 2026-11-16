package scholarchain.core.config

/** One configuration path and the environment variable that overrides it (if any). */
final case class ConfigKey(path: String, envVar: Option[String])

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
    * (Session B step 3b, before config-v3 was first committed).
    */
  val SupportedConfigVersions: Set[String] = Set("config-v3")

  private def k(path: String, env: String) = ConfigKey(s"scholarchain.$path", Some(env))
  private def fileOnly(path: String) = ConfigKey(s"scholarchain.$path", None)

  val ConfigVersion = fileOnly("configVersion")

  val Environment = k("application.environment", "SCHOLARCHAIN_ENVIRONMENT")
  val Region = k("application.region", "AWS_REGION")

  val RawBucket = k("storage.rawBucket", "SCHOLARCHAIN_RAW_BUCKET")
  val CuratedBucket = k("storage.curatedBucket", "SCHOLARCHAIN_CURATED_BUCKET")
  val GraphBucket = k("storage.graphBucket", "SCHOLARCHAIN_GRAPH_BUCKET")
  val RagBucket = k("storage.ragBucket", "SCHOLARCHAIN_RAG_BUCKET")

  val NeptuneEndpoint = k("neptune.endpoint", "SCHOLARCHAIN_NEPTUNE_ENDPOINT")
  val NeptunePort = k("neptune.port", "SCHOLARCHAIN_NEPTUNE_PORT")
  val NeptuneQueryTimeoutMs = k("neptune.queryTimeoutMs", "SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS")

  val MetricsTable = k("dynamodb.metricsTable", "SCHOLARCHAIN_DYNAMODB_METRICS_TABLE")
  val EvidenceTable = k("dynamodb.evidenceTable", "SCHOLARCHAIN_DYNAMODB_EVIDENCE_TABLE")

  val VectorBucket = k("s3Vectors.vectorBucket", "SCHOLARCHAIN_VECTOR_BUCKET")
  val ResearcherIndex = fileOnly("s3Vectors.indexes.researchers")
  val CommunityIndex = fileOnly("s3Vectors.indexes.communities")
  val AbstractIndex = fileOnly("s3Vectors.indexes.abstracts")
  val PathIndex = fileOnly("s3Vectors.indexes.paths")
  val TopicInstitutionIndex = fileOnly("s3Vectors.indexes.topicInstitutions")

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

  val GraphPolicyVersion = k("graph.policyVersion", "SCHOLARCHAIN_GRAPH_POLICY_VERSION")
  val GraphWindows = k("graph.windows", "SCHOLARCHAIN_GRAPH_WINDOWS")
  val MaxRepresentativeWorkIds = fileOnly("graph.maxRepresentativeWorkIds")
  val CommunityAlgorithm = k("graph.community.algorithm", "SCHOLARCHAIN_COMMUNITY_ALGORITHM")
  val CommunityMaxIterations =
    k("graph.community.maxIterations", "SCHOLARCHAIN_COMMUNITY_MAX_ITERATIONS")
  val BridgeAlgorithm = k("graph.bridge.algorithm", "SCHOLARCHAIN_BRIDGE_ALGORITHM")
  val BridgeSampleSize = k("graph.bridge.sampleSize", "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE")
  val BridgeRandomSeed = k("graph.bridge.randomSeed", "SCHOLARCHAIN_BRIDGE_RANDOM_SEED")

  val GraphLimit = k("retrieval.graphLimit", "SCHOLARCHAIN_RETRIEVAL_GRAPH_LIMIT")
  val VectorLimit = k("retrieval.vectorLimit", "SCHOLARCHAIN_RETRIEVAL_VECTOR_LIMIT")
  val MaxPathDepth = k("retrieval.maxPathDepth", "SCHOLARCHAIN_RETRIEVAL_MAX_PATH_DEPTH")
  val ContextTokenBudget =
    k("retrieval.contextTokenBudget", "SCHOLARCHAIN_RETRIEVAL_CONTEXT_TOKEN_BUDGET")
  val FusionPolicyVersion = fileOnly("retrieval.fusionPolicyVersion")

  val EmbeddingModel = k("models.embeddingModel", "SCHOLARCHAIN_EMBEDDING_MODEL_ID")
  val SynthesisModel = k("models.synthesisModel", "SCHOLARCHAIN_SYNTHESIS_MODEL_ID")
  val VerificationModel = k("models.verificationModel", "SCHOLARCHAIN_VERIFICATION_MODEL_ID")

  /** Settings removed from config-v3 (Phase 5 Session B step 3b, human ruling in repair 03), by
    * environment variable name, with the setting that replaces them. `models.adjudicationModel` and
    * `SCHOLARCHAIN_ADJUDICATION_MODEL_ID` are gone: `entityResolution.llm.model` is the single
    * source for the adjudication model. A set variable is rejected rather than silently ignored.
    */
  val RemovedEnvVars: Map[String, ConfigKey] = Map(
    "SCHOLARCHAIN_ADJUDICATION_MODEL_ID" -> LlmModel
  )

  /** Removed file paths, with the setting that replaces them. A file that still sets one is
    * rejected rather than silently ignored.
    */
  val RemovedPaths: Map[String, ConfigKey] = Map(
    "scholarchain.models.adjudicationModel" -> LlmModel
  )

  val SynchronousDeadlineMs =
    k("operations.synchronousDeadlineMs", "SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS")
  val MaxWorkflowRetries = k("operations.maxWorkflowRetries", "SCHOLARCHAIN_MAX_WORKFLOW_RETRIES")
  val MaxConcurrentLlmCalls =
    k("operations.maxConcurrentLlmCalls", "SCHOLARCHAIN_MAX_CONCURRENT_LLM_CALLS")

  val ApiAuthSecretId = k("secrets.apiAuthSecretId", "SCHOLARCHAIN_API_AUTH_SECRET_ID")

  val all: Vector[ConfigKey] = Vector(
    ConfigVersion,
    Environment,
    Region,
    RawBucket,
    CuratedBucket,
    GraphBucket,
    RagBucket,
    NeptuneEndpoint,
    NeptunePort,
    NeptuneQueryTimeoutMs,
    MetricsTable,
    EvidenceTable,
    VectorBucket,
    ResearcherIndex,
    CommunityIndex,
    AbstractIndex,
    PathIndex,
    TopicInstitutionIndex,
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
    LocalMaxTasks,
    GraphPolicyVersion,
    GraphWindows,
    MaxRepresentativeWorkIds,
    CommunityAlgorithm,
    CommunityMaxIterations,
    BridgeAlgorithm,
    BridgeSampleSize,
    BridgeRandomSeed,
    GraphLimit,
    VectorLimit,
    MaxPathDepth,
    ContextTokenBudget,
    FusionPolicyVersion,
    EmbeddingModel,
    SynthesisModel,
    VerificationModel,
    SynchronousDeadlineMs,
    MaxWorkflowRetries,
    MaxConcurrentLlmCalls,
    ApiAuthSecretId
  )

  /** Every overriding environment variable, plus the file selector. */
  def environmentVariables: Vector[String] = ConfigFileEnvVar +: all.flatMap(_.envVar)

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
