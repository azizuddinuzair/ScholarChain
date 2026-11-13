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

  /** Config file schema versions this loader understands. */
  val SupportedConfigVersions: Set[String] = Set("config-v1")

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

  val ErPolicyVersion = k("entityResolution.policyVersion", "SCHOLARCHAIN_ER_POLICY_VERSION")
  val ErAcceptThreshold = k("entityResolution.acceptThreshold", "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD")
  val ErRejectThreshold = k("entityResolution.rejectThreshold", "SCHOLARCHAIN_ER_REJECT_THRESHOLD")
  val ErLlmBandMin = k("entityResolution.llmBandMin", "SCHOLARCHAIN_ER_LLM_BAND_MIN")
  val ErLlmBandMax = k("entityResolution.llmBandMax", "SCHOLARCHAIN_ER_LLM_BAND_MAX")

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
  val AdjudicationModel = k("models.adjudicationModel", "SCHOLARCHAIN_ADJUDICATION_MODEL_ID")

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
    AdjudicationModel,
    SynchronousDeadlineMs,
    MaxWorkflowRetries,
    MaxConcurrentLlmCalls,
    ApiAuthSecretId
  )

  /** Every overriding environment variable, plus the file selector. */
  def environmentVariables: Vector[String] = ConfigFileEnvVar +: all.flatMap(_.envVar)
