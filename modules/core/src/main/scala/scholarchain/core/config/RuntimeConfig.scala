package scholarchain.core.config

import upickle.default.ReadWriter

import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.model.CollaborationMetric

// Phase 9 runtime configuration (config-v7): deployment switches, the runtime LLM, the vector
// subset, query embeddings, and the runtime output root. Values come only from the versioned
// HOCON files and the environment variables in ConfigKeys.

/** Vector backend of the query service. INPROCESS: exact (brute-force) search over the vector
  * subset snapshot loaded at service start (the Phase 9 baseline). S3VECTORS: Amazon S3 Vectors.
  */
enum VectorBackend(val configName: String):
  case INPROCESS extends VectorBackend("inprocess")
  case S3VECTORS extends VectorBackend("s3vectors")

object VectorBackend:
  def fromConfigName(name: String): Option[VectorBackend] = values.find(_.configName == name)

/** Runtime LLM provider. The switch accepts `anthropic` and `bedrock`; FAKE is the scripted test
  * provider (never selected by configuration), and appears in spend ledgers of tests.
  */
enum LlmProvider(val configName: String) derives ReadWriter:
  case ANTHROPIC extends LlmProvider("anthropic")
  case BEDROCK extends LlmProvider("bedrock")
  case FAKE extends LlmProvider("fake")

object LlmProvider:
  /** Providers `switches.llmProvider` may name. */
  val Switchable: Vector[LlmProvider] = Vector(ANTHROPIC, BEDROCK)
  def fromConfigName(name: String): Option[LlmProvider] = Switchable.find(_.configName == name)

/** EMR deployment mode (consumed by Phases 12 and 13). */
enum EmrMode(val configName: String):
  case SINGLE_NODE extends EmrMode("single-node")
  case MULTI_NODE extends EmrMode("multi-node")
  case SERVERLESS extends EmrMode("serverless")

object EmrMode:
  def fromConfigName(name: String): Option[EmrMode] = values.find(_.configName == name)

/** Deployment switches (config-v7). Each has a SCHOLARCHAIN_* environment override and a baseline
  * default in config/scholarchain.conf.
  *
  * @param embeddingProvider
  *   the provider of runtime query embeddings: VOYAGE or BEDROCK (the loader refuses FAKE). BEDROCK
  *   is refused at startup ([[SwitchesConfig.startupCheck]]) because the corpus vectors are
  *   voyage-4: a Bedrock query vector would not be comparable.
  */
final case class SwitchesConfig(
    vectorBackend: VectorBackend,
    llmProvider: LlmProvider,
    embeddingProvider: EmbeddingProvider,
    emrMode: EmrMode,
    budgetsEnabled: Boolean
):
  /** Typed startup refusals of the switch combination, given the corpus embedding settings. */
  def startupCheck(corpus: EmbeddingConfig): Either[Vector[StartupRefusal], Unit] =
    val refusals = Vector(
      Option.when(embeddingProvider != corpus.provider)(
        StartupRefusal.EmbeddingProviderNotComparable(
          embeddingProvider,
          corpus.embeddingModelVersion
        )
      )
    ).flatten
    if refusals.isEmpty then Right(()) else Left(refusals)

/** A typed refusal to start a runtime service with the configured switches. */
enum StartupRefusal:
  /** The query-embedding provider differs from the provider that embedded the corpus. */
  case EmbeddingProviderNotComparable(configured: EmbeddingProvider, corpusModelVersion: String)

  def message: String = this match
    case EmbeddingProviderNotComparable(p, v) =>
      s"switches.embeddingProvider is ${p.configName}, but the corpus vectors were embedded as " +
        s"$v; query vectors from another provider are not comparable. Set " +
        s"${ConfigKeys.SwitchEmbeddingProvider.envVar.get} (or switches.embeddingProvider) to " +
        "the corpus provider."

/** Price of one tier, in US dollars per million tokens. */
final case class TierPrice(inputPerMillionUsd: Double, outputPerMillionUsd: Double)

/** Price tier of one LLM call: STANDARD for prompts of at most `tierThresholdInputTokens` input
  * tokens, LONG_CONTEXT above.
  */
enum PriceTier derives ReadWriter:
  case STANDARD, LONG_CONTEXT

/** Configured LLM prices (checked only against third-party trackers for Claude Haiku 5.5; the
  * Console usage page is the check after a paid run).
  */
final case class LlmPrices(
    tierThresholdInputTokens: Long,
    standard: TierPrice,
    longContext: TierPrice
):
  def tierFor(inputTokens: Long): PriceTier =
    if inputTokens > tierThresholdInputTokens then PriceTier.LONG_CONTEXT else PriceTier.STANDARD

  def priceOf(tier: PriceTier): TierPrice = tier match
    case PriceTier.STANDARD     => standard
    case PriceTier.LONG_CONTEXT => longContext

  /** US dollars of one call from its usage tokens, at the tier its input tokens select. */
  def dollars(inputTokens: Long, outputTokens: Long): Double =
    val p = priceOf(tierFor(inputTokens))
    (math.max(0L, inputTokens).toDouble * p.inputPerMillionUsd +
      math.max(0L, outputTokens).toDouble * p.outputPerMillionUsd) / 1000000.0

/** Largest output tokens per call, by stage. */
final case class LlmMaxOutputTokens(planner: Int, synthesis: Int)

/** Hard caps of one LLM run; a run command may only lower them. */
final case class LlmRunCaps(maxDollars: Double, maxCalls: Int)

/** Runtime LLM settings (config-v7).
  *
  * @param model
  *   the Anthropic model ID (`SCHOLARCHAIN_LLM_MODEL_ID`). Optional at load; a paid call requires a
  *   real, non-placeholder value ([[PaidRunCheck]]).
  * @param bedrockModelId
  *   the Bedrock model ID (`SCHOLARCHAIN_BEDROCK_MODEL_ID`), optional.
  * @param apiKeyEnvVar
  *   NAME of the environment variable holding the Anthropic key (`SCHOLARCHAIN_ANTHROPIC_API_KEY`);
  *   must start with `SCHOLARCHAIN_`, so a plain `ANTHROPIC_API_KEY` is never read.
  * @param maxInputTokensPerCall
  *   largest prompt (input tokens) of one call; below the price tier threshold.
  * @param maxCallsPerQuery
  *   LLM calls one query may make (planner, synthesis, and their retries).
  * @param temperatureOption
  *   sampling temperature in [0, 1] when `llm.temperature` is set; `None` when it is unset (the
  *   default, Phase 9 repair 05: `claude-haiku-5-5` rejects the parameter, so a client sends no
  *   temperature field when this is `None`).
  * @param malformedOutputRetries
  *   retries of one stage after schema-invalid output, before abstention.
  */
final case class LlmConfig(
    model: Option[String],
    bedrockModelId: Option[String],
    apiKeyEnvVar: String,
    messagesEndpoint: String,
    countTokensEndpoint: String,
    anthropicVersion: String,
    prices: LlmPrices,
    temperatureOption: Option[Double],
    maxOutputTokens: LlmMaxOutputTokens,
    maxInputTokensPerCall: Int,
    maxCallsPerQuery: Int,
    malformedOutputRetries: Int,
    requestTimeoutMs: Long,
    requestsPerMinute: Int,
    runCaps: LlmRunCaps
):
  /** TRANSITIONAL (Phase 9 repair 05): keeps the existing `rag` call sites compiling until
    * `rag-engineer` switches them to [[temperatureOption]]. It returns the set value, or 0.0 (the
    * value configured before repair 05) when unset, so it cannot express "send no temperature".
    * Remove it once no caller uses it.
    */
  @deprecated("use temperatureOption; None means send no temperature field", "config-v7")
  def temperature: Double = temperatureOption.getOrElse(0.0)

/** Where the in-process backend loads its snapshot from. */
enum SubsetSource(val configName: String):
  case LOCAL extends SubsetSource("local")
  case S3 extends SubsetSource("s3")

object SubsetSource:
  def fromConfigName(name: String): Option[SubsetSource] = values.find(_.configName == name)

/** Selection settings of the vector subset builder (Phase 9 step 3a).
  *
  * @param windowIds
  *   configured windows the researcher and community lists are drawn from.
  * @param researcherRankMetrics
  *   the metrics whose top lists are united (from `QueryPlan.RankableMetrics`).
  * @param researchersPerList
  *   N of each top-N list.
  * @param maxResearchers
  *   cap of the united researcher-profile selection.
  * @param maxCommunities
  *   cap of the collaboration-community selection.
  */
final case class VectorSubsetSelection(
    windowIds: Vector[String],
    researcherRankMetrics: Vector[CollaborationMetric],
    researchersPerList: Int,
    maxResearchers: Int,
    maxCommunities: Int
):
  /** The canonical settings map hashed into `VectorSubsetManifest.selectionConfigHash`. */
  def canonicalSettings(maxVectors: Int, policyVersion: String): Map[String, String] = Map(
    "selectionPolicyVersion" -> policyVersion,
    "maxVectors" -> maxVectors.toString,
    "windowIds" -> windowIds.mkString(","),
    "researcherRankMetrics" -> researcherRankMetrics.map(_.toString).mkString(","),
    "researchersPerList" -> researchersPerList.toString,
    "maxResearchers" -> maxResearchers.toString,
    "maxCommunities" -> maxCommunities.toString
  )

/** How the query service finds its snapshot and texts.
  *
  * @param localDir
  *   snapshot directory for LOCAL (optional at load; the backend refuses to start without it).
  * @param s3ManifestKey
  *   RAG-bucket key of `vector-subset-manifest.json` for S3 (optional at load); the bucket comes
  *   from `storage.ragBucket`.
  * @param textLocalRoot
  *   local root that text object keys resolve against for local runs.
  */
final case class VectorSubsetServing(
    source: SubsetSource,
    localDir: Option[String],
    s3ManifestKey: Option[String],
    textLocalRoot: String
)

/** Vector subset settings (config-v7).
  *
  * @param maxVectors
  *   cap of the subset; at most `VectorSubsetContract.MaxVectors` (10,000).
  * @param sourceRunDir
  *   the Phase 8 local embedding run directory the subset is read from.
  * @param sourceManifestSha256
  *   expected SHA-256 of that run's embedding manifest (the accepted Phase 8 run).
  * @param knownAnswerQueriesPath
  *   the known-answer query file whose entities are always selected.
  * @param outputRoot
  *   root under which the builder writes a fresh snapshot directory.
  */
final case class VectorSubsetConfig(
    maxVectors: Int,
    sourceRunDir: String,
    sourceManifestSha256: String,
    knownAnswerQueriesPath: String,
    outputRoot: String,
    selectionPolicyVersion: String,
    selection: VectorSubsetSelection,
    serving: VectorSubsetServing
):
  /** Selection window IDs that are not configured graph windows (`spark.windows`). A subset builder
    * refuses to run unless this is empty.
    */
  def unknownWindowIds(spark: SparkConfig): Vector[String] =
    val configured = spark.windows.map(_.windowId).toSet
    selection.windowIds.filterNot(configured.contains)

/** Query embedding settings (config-v7). The model, dimension, and dtype are the embedding
  * section's (`scholarchain.embedding.model` is the single model key).
  *
  * @param documentInputType
  *   the input type the corpus documents were embedded with (Phase 8: `document`).
  * @param tokenCapPerPhase
  *   query-embedding tokens allowed in one phase (own ledger).
  */
final case class QueryEmbeddingConfig(
    documentInputType: EmbeddingInputType,
    tokenCapPerPhase: Long
):
  /** The rule: `query` when the documents used `document`, otherwise the documents' input type. */
  def queryInputType: EmbeddingInputType =
    if documentInputType == EmbeddingInputType.DOCUMENT then EmbeddingInputType.QUERY
    else documentInputType

/** Root of runtime outputs (ledgers, local audit stores) for local runs. */
final case class RuntimeOutputConfig(root: String)

/** A JVM heap size in the `-Xmx` form: decimal digits followed by an optional unit `k`, `m`, or `g`
  * (either case; binary multiples, as the JVM reads them). No unit means bytes.
  *
  * @param text
  *   the value as configured (trimmed), usable as `-Xmx<text>`.
  * @param bytes
  *   the size in bytes.
  */
final case class HeapSize private (text: String, bytes: Long):
  /** The JVM option that sets this bound. */
  def xmxOption: String = s"-Xmx$text"

object HeapSize:
  private val Form = "([1-9][0-9]{0,17})([kKmMgG]?)".r

  /** Parses the `-Xmx` form. None for any other text, a leading zero, or a value that overflows a
    * 64-bit byte count.
    */
  def parse(s: String): Option[HeapSize] =
    if s == null then None
    else
      s.trim match
        case Form(digits, unit) =>
          val shift = unit.toLowerCase match
            case "k" => 10
            case "m" => 20
            case "g" => 30
            case _   => 0
          digits.toLongOption.flatMap { n =>
            if n > (Long.MaxValue >> shift) then None
            else Some(HeapSize(s.trim, n << shift))
          }
        case _ => None

/** The local graph backend (Phase 9 step 3b), which runs in its own JVM.
  *
  * @param maxHeap
  *   the heap bound of the backend JVM. The JVM must be started with an explicit `-Xmx` no larger
  *   than this bound ([[admitsJvmMaxHeap]]). Config range 64m to 3g
  *   ([[ConfigRanges.LocalGraphMaxHeapMaxBytes]]); raising it above 3g is a human decision (Phase 9
  *   work order, step 3b).
  */
final case class LocalGraphConfig(maxHeap: HeapSize):
  /** True when an explicit JVM heap maximum of `xmxBytes` bytes is within the configured bound. */
  def admitsJvmMaxHeap(xmxBytes: Long): Boolean = xmxBytes > 0L && xmxBytes <= maxHeap.bytes

/** A call that costs money (or spends a capped free allowance). */
enum PaidCall:
  case ANTHROPIC_MESSAGES, ANTHROPIC_COUNT_TOKENS, BEDROCK_CONVERSE, VOYAGE_QUERY_EMBEDDING

/** The check every paid call path runs before its first request (Phase 8 ruling R4): no
  * `PLACEHOLDER_*` value may reach it, the model IDs are real, the key variable is present (checked
  * by presence only, never read here), and a plain `ANTHROPIC_API_KEY` is absent. Messages name
  * settings and variables, never values.
  */
object PaidRunCheck:
  val PlaceholderPrefix: String = "PLACEHOLDER_"

  /** The variable no ScholarChain code may read. */
  val ForbiddenPlainKeyVar: String = "ANTHROPIC_API_KEY"

  def isPlaceholder(v: String): Boolean = v != null && v.trim.startsWith(PlaceholderPrefix)

  def check(
      config: ScholarChainConfig,
      env: Map[String, String],
      call: PaidCall
  ): Either[Vector[ConfigError], Unit] =
    val errors = Vector.newBuilder[ConfigError]
    def err(k: ConfigKey, msg: String): Unit = errors += ConfigError(k.path, k.envVar, msg)
    def present(name: String): Boolean = env.get(name).exists(_.trim.nonEmpty)
    if isPlaceholder(config.application.environment) then
      err(
        ConfigKeys.Environment,
        s"A paid call ($call) refuses a placeholder '${ConfigKeys.Environment.path}'. Set " +
          s"${ConfigKeys.Environment.envVar.get} to the real environment name (for example local)."
      )
    def llmModel(value: Option[String], key: ConfigKey): Unit = value match
      case None =>
        err(key, s"A paid call ($call) needs '${key.path}'. Set ${key.envVar.get}.")
      case Some(v) if isPlaceholder(v) =>
        err(key, s"A paid call ($call) refuses a placeholder '${key.path}'. Set ${key.envVar.get}.")
      case Some(_) => ()
    call match
      case PaidCall.ANTHROPIC_MESSAGES | PaidCall.ANTHROPIC_COUNT_TOKENS =>
        if config.switches.llmProvider != LlmProvider.ANTHROPIC then
          err(ConfigKeys.SwitchLlmProvider, s"$call needs switches.llmProvider = anthropic.")
        llmModel(config.llm.model, ConfigKeys.RuntimeLlmModel)
        if !present(config.llm.apiKeyEnvVar) then
          err(
            ConfigKeys.RuntimeLlmApiKeyEnvVar,
            s"$call needs the key in environment variable ${config.llm.apiKeyEnvVar} (presence " +
              "is checked; the value is never read here)."
          )
        if env.contains(ForbiddenPlainKeyVar) then
          err(
            ConfigKeys.RuntimeLlmApiKeyEnvVar,
            s"Environment variable $ForbiddenPlainKeyVar is set. ScholarChain never reads it; " +
              s"unset it and keep the key only in ${config.llm.apiKeyEnvVar}."
          )
      case PaidCall.BEDROCK_CONVERSE =>
        if config.switches.llmProvider != LlmProvider.BEDROCK then
          err(ConfigKeys.SwitchLlmProvider, s"$call needs switches.llmProvider = bedrock.")
        llmModel(config.llm.bedrockModelId, ConfigKeys.RuntimeLlmBedrockModelId)
        if config.storage.targets.region.isEmpty then
          err(ConfigKeys.StorageRegion, s"$call needs ${ConfigKeys.StorageRegion.envVar.get}.")
      case PaidCall.VOYAGE_QUERY_EMBEDDING =>
        config.switches
          .startupCheck(config.embedding)
          .left
          .foreach(
            _.foreach(r => err(ConfigKeys.SwitchEmbeddingProvider, r.message))
          )
        if config.embedding.provider != EmbeddingProvider.VOYAGE then
          err(ConfigKeys.EmbeddingProviderKey, s"$call needs embedding.provider = voyage.")
        val confirm = ConfigKeys.EmbeddingModelConfirmationEnvVar
        env.get(confirm).map(_.trim).filter(_.nonEmpty) match
          case None =>
            err(
              ConfigKeys.EmbeddingModelKey,
              s"$call needs environment variable $confirm set to the embedding model " +
                s"('${ConfigKeys.EmbeddingModelKey.path}')."
            )
          case Some(v) if isPlaceholder(v) || v != config.embedding.model =>
            err(
              ConfigKeys.EmbeddingModelKey,
              s"Environment variable $confirm must equal '${ConfigKeys.EmbeddingModelKey.path}' " +
                "and must not be a placeholder."
            )
          case Some(_) => ()
        if !present(config.embedding.apiKeyEnvVar) then
          err(
            ConfigKeys.EmbeddingApiKeyEnvVar,
            s"$call needs the key in environment variable ${config.embedding.apiKeyEnvVar} " +
              "(presence is checked; the value is never read here)."
          )
    val all = errors.result()
    if all.isEmpty then Right(()) else Left(all)
