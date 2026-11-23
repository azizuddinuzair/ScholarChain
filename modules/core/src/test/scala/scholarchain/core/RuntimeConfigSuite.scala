package scholarchain.core

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.*
import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.model.CollaborationMetric
import scholarchain.core.storage.VectorSubsetContract

object RuntimeConfigSuite:
  private val Phase8Run =
    "target/embeddings/run=e45b5aeecdf05168954d210a9569d0265f8c64292dee4b56b5848cfb161dcb11"

  /** The runtime LLM defaults in config/scholarchain.conf (Phase 9 work order values). */
  val defaultLlm: LlmConfig = LlmConfig(
    model = None,
    bedrockModelId = None,
    apiKeyEnvVar = "SCHOLARCHAIN_ANTHROPIC_API_KEY",
    messagesEndpoint = "https://api.anthropic.com/v1/messages",
    countTokensEndpoint = "https://api.anthropic.com/v1/messages/count_tokens",
    anthropicVersion = "2023-06-01",
    prices = LlmPrices(100000L, TierPrice(0.10, 0.50), TierPrice(0.50, 2.50)),
    // Unset by default (Phase 9 repair 05): claude-haiku-5-5 rejects the parameter.
    temperatureOption = None,
    // synthesis 8,000 since Phase 9 repair 05 (was 2,500: replies were cut off at the cap).
    maxOutputTokens = LlmMaxOutputTokens(1500, 8000),
    maxInputTokensPerCall = 30000,
    maxCallsPerQuery = 4,
    malformedOutputRetries = 1,
    requestTimeoutMs = 60000L,
    requestsPerMinute = 20,
    runCaps = LlmRunCaps(1.00, 200)
  )

  val defaultVectorSubset: VectorSubsetConfig = VectorSubsetConfig(
    maxVectors = 10000,
    sourceRunDir = Phase8Run,
    sourceManifestSha256 = "f236fb1613370e6c89b7f49466ee52ef06055fed96561c871d680be1055adfb8",
    knownAnswerQueriesPath = "modules/rag/src/test/resources/smoke/known-answer-queries-v1.json",
    outputRoot = "target/vector-subset",
    selectionPolicyVersion = "vector-subset-selection-v1",
    selection = VectorSubsetSelection(
      Vector("all-years", "y2015-2026"),
      Vector(
        CollaborationMetric.DISTINCT_COAUTHOR_COUNT,
        CollaborationMetric.PARTICIPATION_COEFFICIENT,
        CollaborationMetric.CORENESS
      ),
      researchersPerList = 1000,
      maxResearchers = 5000,
      maxCommunities = 1500
    ),
    serving = VectorSubsetServing(SubsetSource.LOCAL, None, None, s"$Phase8Run/objects/rag")
  )

  val defaultQueryEmbedding: QueryEmbeddingConfig =
    QueryEmbeddingConfig(EmbeddingInputType.DOCUMENT, 50000L)

/** config-v7 (Phase 9): switches, the runtime LLM, the vector subset, query embeddings, the runtime
  * output root, the retired models section, and the paid-run check.
  */
class RuntimeConfigSuite extends munit.FunSuite:
  import RuntimeConfigSuite.*

  private val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("config/scholarchain.conf")))
      .getOrElse(fail("config/scholarchain.conf not found above the working directory"))

  private val defaultsInclude =
    s"""include file("${repoRoot
        .resolve("config/scholarchain.conf")
        .toString
        .replace("\\", "\\\\")}")"""

  private val requiredEnv: Map[String, String] = Map("SCHOLARCHAIN_ENVIRONMENT" -> "local")

  /** A value that must never appear in a setting or a message. */
  private val FakeKey = "sk-test-not-a-real-key-0123456789"

  private val tempDir = FunFixture[Path](
    setup = _ => Files.createTempDirectory("scholarchain-runtime-config-test"),
    teardown = dir =>
      Files.walk(dir).iterator().asScala.toVector.reverse.foreach(p => Files.deleteIfExists(p))
  )

  private def load(env: Map[String, String]) = ConfigLoader.load(env, repoRoot)

  private def loaded(env: Map[String, String]): ScholarChainConfig =
    load(env).fold(es => fail(es.map(_.message).mkString("\n")), identity)

  private def errorsFor(env: Map[String, String]): Vector[ConfigError] =
    load(env).fold(identity, c => fail(s"expected errors, loaded $c"))

  private def withFile(dir: Path, lines: String*): Map[String, String] =
    val f = dir.resolve(s"runtime-${lines.mkString.hashCode.abs}.conf")
    Files.write(
      f,
      ((defaultsInclude +: lines).mkString("\n") + "\n").getBytes(StandardCharsets.UTF_8)
    )
    requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString)

  private def mentions(errors: Vector[ConfigError], path: String): Boolean =
    errors.exists(_.path == path)

  // ---- defaults ---------------------------------------------------------------------------------

  test("config-v7 defaults: baseline switches, runtime LLM, subset, query embedding, retrieval") {
    val c = loaded(requiredEnv)
    assertEquals(c.configVersion, "config-v8")
    assertEquals(
      c.switches,
      SwitchesConfig(
        VectorBackend.INPROCESS,
        LlmProvider.ANTHROPIC,
        EmbeddingProvider.VOYAGE,
        EmrMode.SINGLE_NODE,
        budgetsEnabled = false,
        GraphBackend.LOCAL,
        StoreBackend.LOCAL,
        QueueBackend.LOCAL
      )
    )
    assertEquals(c.llm, defaultLlm)
    assertEquals(c.vectorSubset, defaultVectorSubset)
    assertEquals(c.queryEmbedding, defaultQueryEmbedding)
    assertEquals(c.queryEmbedding.queryInputType, EmbeddingInputType.QUERY)
    assertEquals(c.runtimeOutput, RuntimeOutputConfig("target/runtime"))
    assertEquals(c.retrieval, RetrievalConfig(100, 30, 6, 12000, "fusion-v1", 5000L, 3))
    assertEquals(c.vectorSubset.maxVectors, VectorSubsetContract.MaxVectors)
    assertEquals(c.switches.startupCheck(c.embedding), Right(()))
  }

  test("the work order's pre-estimate follows from the configured prices") {
    val p = defaultLlm.prices
    assertEquals(p.tierFor(100000L), PriceTier.STANDARD)
    assertEquals(p.tierFor(100001L), PriceTier.LONG_CONTEXT)
    // 12,000 input + 2,500 output tokens: 0.0012 + 0.00125 dollars.
    assertEqualsDouble(p.dollars(12000L, 2500L), 0.00245, 1e-12)
    // 36 questions x 4 calls is about $0.35, under the $1.00 cap.
    assertEqualsDouble(144 * p.dollars(12000L, 2500L), 0.3528, 1e-9)
    assertEqualsDouble(p.dollars(100001L, 0L), 0.0500005, 1e-12)
    assertEquals(p.dollars(-5L, -5L), 0.0)
  }

  test("synthesis maxOutputTokens defaults to 8,000, loads, and its worst case fits the run cap") {
    // Phase 9 repair 05: raised from 2,500 (every malformed live reply had used exactly 2,500).
    val c = loaded(requiredEnv)
    assertEquals(c.llm.maxOutputTokens, LlmMaxOutputTokens(1500, 8000))
    assert(ConfigRanges.RuntimeLlmMaxOutputTokens.contains(8000))
    val p = c.llm.prices
    // One 8,000-token reply costs at most $0.004 of output.
    assertEqualsDouble(p.dollars(0L, 8000L), 0.004, 1e-12)
    // 30 answerable questions x 2 synthesis calls x 8,000 output tokens: $0.24, under $1.00.
    assertEqualsDouble(60 * p.dollars(0L, 8000L), 0.24, 1e-9)
    assert(60 * p.dollars(0L, 8000L) < c.llm.runCaps.maxDollars)
  }

  tempDir.test("maxOutputTokens: 8,000 loads for either stage, 8,193 is out of range") { dir =>
    val both = loaded(
      withFile(
        dir,
        "scholarchain.llm.maxOutputTokens.planner = 8000",
        "scholarchain.llm.maxOutputTokens.synthesis = 8000"
      )
    )
    assertEquals(both.llm.maxOutputTokens, LlmMaxOutputTokens(8000, 8000))
    val tooMany = errorsFor(withFile(dir, "scholarchain.llm.maxOutputTokens.synthesis = 8193"))
    assert(mentions(tooMany, "scholarchain.llm.maxOutputTokens.synthesis"), tooMany)
  }

  // ---- switches ---------------------------------------------------------------------------------

  test("each switch has a SCHOLARCHAIN_* environment override") {
    assertEquals(
      loaded(requiredEnv + ("SCHOLARCHAIN_VECTOR_BACKEND" -> "s3vectors")).switches.vectorBackend,
      VectorBackend.S3VECTORS
    )
    assertEquals(
      loaded(requiredEnv + ("SCHOLARCHAIN_LLM_PROVIDER" -> "bedrock")).switches.llmProvider,
      LlmProvider.BEDROCK
    )
    assertEquals(
      loaded(
        requiredEnv + ("SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER" -> "bedrock")
      ).switches.embeddingProvider,
      EmbeddingProvider.BEDROCK
    )
    assertEquals(
      loaded(requiredEnv + ("SCHOLARCHAIN_EMR_MODE" -> "multi-node")).switches.emrMode,
      EmrMode.MULTI_NODE
    )
    assertEquals(
      loaded(requiredEnv + ("SCHOLARCHAIN_BUDGETS_ENABLED" -> "true")).switches.budgetsEnabled,
      true
    )
    assertEquals(
      ConfigKeys.switchKeys.flatMap(_.envVar).forall(_.startsWith("SCHOLARCHAIN_")),
      true
    )
  }

  test("unknown switch values are refused and name their variable, never echoing the value") {
    val cases = Vector(
      "SCHOLARCHAIN_VECTOR_BACKEND" -> "opensearch-x",
      "SCHOLARCHAIN_LLM_PROVIDER" -> "fake",
      "SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER" -> "fake",
      "SCHOLARCHAIN_EMR_MODE" -> "cluster-x",
      "SCHOLARCHAIN_BUDGETS_ENABLED" -> "yes"
    )
    cases.foreach { (name, value) =>
      val errors = errorsFor(requiredEnv + (name -> value))
      assertEquals(errors.map(_.envVar), Vector(Some(name)), name)
      assert(!errors.head.message.contains(value), errors)
    }
  }

  test("switches.embeddingProvider = bedrock loads but is refused at startup with a typed error") {
    val c = loaded(requiredEnv + ("SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER" -> "bedrock"))
    val refused = c.switches.startupCheck(c.embedding)
    assertEquals(
      refused,
      Left(
        Vector(
          StartupRefusal.EmbeddingProviderNotComparable(
            EmbeddingProvider.BEDROCK,
            "voyage-4/1024/float"
          )
        )
      )
    )
    val message = refused.left.toOption.get.head.message
    assert(message.contains("voyage-4/1024/float"), message)
    assert(message.contains("SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER"), message)
  }

  // ---- runtime LLM ------------------------------------------------------------------------------

  test("the LLM model IDs come from the environment; the other llm keys are file-only") {
    val c = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_LLM_MODEL_ID" -> "claude-haiku-5-5",
        "SCHOLARCHAIN_BEDROCK_MODEL_ID" -> "test.bedrock-model:1",
        // Not declared: no llm limit, price, or cap can be overridden at runtime.
        "SCHOLARCHAIN_LLM_TEMPERATURE" -> "0.9",
        "SCHOLARCHAIN_LLM_MAX_DOLLARS" -> "20"
      )
    )
    assertEquals(c.llm.model, Some("claude-haiku-5-5"))
    assertEquals(c.llm.bedrockModelId, Some("test.bedrock-model:1"))
    assertEquals(c.llm.copy(model = None, bedrockModelId = None), defaultLlm)
    val fileOnly = ConfigKeys.llmKeys.filterNot(k =>
      k == ConfigKeys.RuntimeLlmModel || k == ConfigKeys.RuntimeLlmBedrockModelId
    )
    fileOnly.foreach(k => assertEquals(k.envVar, None, k.path))
    assert(ConfigKeys.llmKeys.forall(ConfigKeys.all.contains))
  }

  test("llm.temperature is unset by default and loads as absent") {
    val c = loaded(requiredEnv)
    assertEquals(c.llm.temperatureOption, None)
    // The defaults file carries no active temperature assignment.
    val text = new String(
      Files.readAllBytes(repoRoot.resolve("config/scholarchain.conf")),
      StandardCharsets.UTF_8
    )
    val llmSection = text.linesIterator
      .dropWhile(l => !l.matches("""^  llm \{\s*$"""))
      .takeWhile(l => !l.matches("""^  \}\s*$"""))
      .toVector
    assert(llmSection.nonEmpty, "llm section not found")
    assert(
      !llmSection.exists(l => l.trim.startsWith("temperature")),
      llmSection.filter(_.contains("temperature")).mkString("\n")
    )
  }

  tempDir.test("llm.temperature loads the value when set, including 0 and the range bounds") {
    dir =>
      Vector("0" -> 0.0, "0.3" -> 0.3, "1" -> 1.0, "1.0" -> 1.0).foreach { (text, value) =>
        val c = loaded(withFile(dir, s"scholarchain.llm.temperature = $text"))
        assertEquals(c.llm.temperatureOption, Some(value), text)
      }
      // Out of range or the wrong type is still refused when set.
      Vector("-0.1", "1.01", "1.5", "\"warm\"").foreach { text =>
        val errors = errorsFor(withFile(dir, s"scholarchain.llm.temperature = $text"))
        assert(
          mentions(errors, "scholarchain.llm.temperature"),
          s"$text -> ${errors.map(_.message)}"
        )
      }
      // Still file-only: no environment variable sets it.
      val c = loaded(requiredEnv + ("SCHOLARCHAIN_LLM_TEMPERATURE" -> "0.5"))
      assertEquals(c.llm.temperatureOption, None)
  }

  tempDir.test("llm values are validated: key variable, tier, caps, temperature, endpoint") { dir =>
    val cases = Vector(
      "scholarchain.llm.apiKeyEnvVar = \"ANTHROPIC_API_KEY\"" -> "scholarchain.llm.apiKeyEnvVar",
      "scholarchain.llm.apiKeyEnvVar = \"SCHOLARCHAIN_LLM_MODEL_ID\"" ->
        "scholarchain.llm.apiKeyEnvVar",
      "scholarchain.llm.maxInputTokensPerCall = 100000" ->
        "scholarchain.llm.maxInputTokensPerCall",
      "scholarchain.llm.runCaps.maxDollars = 30" -> "scholarchain.llm.runCaps.maxDollars",
      "scholarchain.llm.runCaps.maxDollars = 0" -> "scholarchain.llm.runCaps.maxDollars",
      "scholarchain.llm.runCaps.maxCalls = 0" -> "scholarchain.llm.runCaps.maxCalls",
      "scholarchain.llm.temperature = 1.5" -> "scholarchain.llm.temperature",
      "scholarchain.llm.messagesEndpoint = \"http://example.com/v1/messages\"" ->
        "scholarchain.llm.messagesEndpoint",
      "scholarchain.llm.anthropicVersion = \"v1\"" -> "scholarchain.llm.anthropicVersion",
      "scholarchain.llm.prices.standard.inputPerMillionUsd = -1" ->
        "scholarchain.llm.prices.standard.inputPerMillionUsd",
      "scholarchain.llm.maxCallsPerQuery = 11" -> "scholarchain.llm.maxCallsPerQuery",
      "scholarchain.llm.malformedOutputRetries = 4" -> "scholarchain.llm.malformedOutputRetries",
      "scholarchain.llm.maxOutputTokens.planner = 1.5" -> "scholarchain.llm.maxOutputTokens.planner"
    )
    cases.foreach { (line, path) =>
      val errors = errorsFor(withFile(dir, line))
      assert(mentions(errors, path), s"$line -> ${errors.map(_.message)}")
    }
    // A loopback http endpoint (a local stub server) is accepted.
    val stub = loaded(withFile(dir, "scholarchain.llm.messagesEndpoint = \"http://127.0.0.1:9/m\""))
    assertEquals(stub.llm.messagesEndpoint, "http://127.0.0.1:9/m")
  }

  tempDir.test("a plain ANTHROPIC_API_KEY or the Anthropic key is never offered to substitution") {
    dir =>
      val env = withFile(
        dir,
        "scholarchain.llm.model = ${?ANTHROPIC_API_KEY}",
        "scholarchain.llm.bedrockModelId = ${?SCHOLARCHAIN_ANTHROPIC_API_KEY}"
      ) ++ Map("ANTHROPIC_API_KEY" -> FakeKey, "SCHOLARCHAIN_ANTHROPIC_API_KEY" -> FakeKey)
      val c = loaded(env)
      assertEquals(c.llm.model, None)
      assertEquals(c.llm.bedrockModelId, None)
      assert(!c.toString.contains(FakeKey))
      assert(ConfigKeys.environmentVariables.forall(n => n != "ANTHROPIC_API_KEY"))
      assert("ANTHROPIC_API_KEY".matches(ConfigRanges.SecretEnvNameForm))
      assert("SCHOLARCHAIN_ANTHROPIC_API_KEY".matches(ConfigRanges.SecretEnvNameForm))
  }

  // ---- retired models section -------------------------------------------------------------------

  tempDir.test("a file that still sets a models.* key is rejected and names its replacement") {
    dir =>
      val cases = Vector(
        "embeddingModel" -> "scholarchain.embedding.model",
        "synthesisModel" -> "scholarchain.llm.model",
        "verificationModel" -> "deterministic"
      )
      cases.foreach { (key, pointer) =>
        val errors = errorsFor(withFile(dir, s"scholarchain.models.$key = \"some-model-x\""))
        assertEquals(errors.map(_.path), Vector(s"scholarchain.models.$key"), key)
        assert(errors.head.message.contains(pointer), errors)
        assert(errors.head.message.contains("config-v7"), errors)
        assert(!errors.head.message.contains("some-model-x"), errors)
      }
  }

  test("the old model variables are tolerated and never change a setting (one embedding key)") {
    val old = Map(
      "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "x",
      "SCHOLARCHAIN_SYNTHESIS_MODEL_ID" -> "y",
      "SCHOLARCHAIN_VERIFICATION_MODEL_ID" -> "z"
    )
    val withOld = loaded(requiredEnv ++ old)
    assertEquals(withOld, loaded(requiredEnv))
    assertEquals(withOld.embedding.model, "voyage-4")
    assertEquals(withOld.embedding.embeddingModelVersion, "voyage-4/1024/float")
    assertEquals(withOld.llm.model, None)
    assert(!ConfigKeys.all.exists(_.path.startsWith("scholarchain.models.")))
    assertEquals(
      ConfigKeys.RemovedPaths("scholarchain.models.embeddingModel"),
      ConfigKeys.EmbeddingModelKey
    )
    assertEquals(
      ConfigKeys.RemovedPaths("scholarchain.models.synthesisModel"),
      ConfigKeys.RuntimeLlmModel
    )
  }

  // ---- retrieval limits -------------------------------------------------------------------------

  test("retrieval limits may not exceed the Phase 7 template limits or the prompt bound") {
    val cases = Vector(
      Map("SCHOLARCHAIN_RETRIEVAL_VECTOR_LIMIT" -> "31") -> "scholarchain.retrieval.vectorLimit",
      Map(
        "SCHOLARCHAIN_NEPTUNE_MAX_RESULT_LIMIT" -> "50",
        "SCHOLARCHAIN_RETRIEVAL_GRAPH_LIMIT" -> "60"
      ) -> "scholarchain.retrieval.graphLimit",
      Map("SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS" -> "5001") ->
        "scholarchain.retrieval.graphTimeoutMs",
      Map("SCHOLARCHAIN_RETRIEVAL_CONTEXT_TOKEN_BUDGET" -> "30001") ->
        "scholarchain.retrieval.contextTokenBudget",
      // Every allowlisted metric except the primary one: 8. One more is refused.
      Map("SCHOLARCHAIN_RETRIEVAL_MAX_SECONDARY_ORDERINGS" -> "9") ->
        "scholarchain.retrieval.maxSecondaryOrderings",
      Map("SCHOLARCHAIN_RETRIEVAL_MAX_SECONDARY_ORDERINGS" -> "-1") ->
        "scholarchain.retrieval.maxSecondaryOrderings"
    )
    cases.foreach { (env, path) =>
      val errors = errorsFor(requiredEnv ++ env)
      assertEquals(errors.map(_.path), Vector(path), env.toString)
    }
    assertEquals(
      loaded(requiredEnv + ("SCHOLARCHAIN_RETRIEVAL_VECTOR_LIMIT" -> "30")).retrieval.vectorLimit,
      30
    )
    assertEquals(ConfigRanges.RetrievalMaxSecondaryOrderings, 0 to 8)
    assertEquals(
      loaded(
        requiredEnv + ("SCHOLARCHAIN_RETRIEVAL_MAX_SECONDARY_ORDERINGS" -> "8")
      ).retrieval.maxSecondaryOrderings,
      8
    )
    assertEquals(
      loaded(
        requiredEnv + ("SCHOLARCHAIN_RETRIEVAL_MAX_SECONDARY_ORDERINGS" -> "0")
      ).retrieval.maxSecondaryOrderings,
      0
    )
  }

  // ---- vector subset ----------------------------------------------------------------------------

  tempDir.test("vector subset settings are validated") { dir =>
    val cases = Vector(
      "scholarchain.vectorSubset.maxVectors = 10001" -> "scholarchain.vectorSubset.maxVectors",
      "scholarchain.vectorSubset.selection.windowIds = \"all-years,All Years\"" ->
        "scholarchain.vectorSubset.selection.windowIds",
      "scholarchain.vectorSubset.selection.windowIds = \"all-years,all-years\"" ->
        "scholarchain.vectorSubset.selection.windowIds",
      "scholarchain.vectorSubset.selection.researcherRankMetrics = \"SHORTEST_PATH_LENGTH\"" ->
        "scholarchain.vectorSubset.selection.researcherRankMetrics",
      "scholarchain.vectorSubset.selection.maxCommunities = 6000" ->
        "scholarchain.vectorSubset.selection.maxResearchers",
      "scholarchain.vectorSubset.selection.researchersPerList = 5001" ->
        "scholarchain.vectorSubset.selection.researchersPerList",
      "scholarchain.vectorSubset.sourceManifestSha256 = \"f236\"" ->
        "scholarchain.vectorSubset.sourceManifestSha256",
      "scholarchain.vectorSubset.serving.source = \"ftp\"" ->
        "scholarchain.vectorSubset.serving.source",
      "scholarchain.vectorSubset.selectionPolicyVersion = \"Bad Version\"" ->
        "scholarchain.vectorSubset.selectionPolicyVersion",
      "scholarchain.vectorSubset.sourceRunDir = \"evaluation/entity-resolution\"" ->
        "scholarchain.vectorSubset.sourceRunDir"
    )
    cases.foreach { (line, path) =>
      val errors = errorsFor(withFile(dir, line))
      assert(mentions(errors, path), s"$line -> ${errors.map(_.message)}")
    }
  }

  test("subset selection windows must be configured graph windows (checked by the builder)") {
    val c = loaded(requiredEnv)
    assertEquals(c.vectorSubset.unknownWindowIds(c.spark), Vector.empty)
    val other = c.vectorSubset.copy(
      selection = c.vectorSubset.selection.copy(windowIds = Vector("all-years", "y1999-2000"))
    )
    assertEquals(other.unknownWindowIds(c.spark), Vector("y1999-2000"))
  }

  test("the subset and runtime output roots are separate from every other output root") {
    val nested = errorsFor(
      requiredEnv + ("SCHOLARCHAIN_VECTOR_SUBSET_OUTPUT_ROOT" -> "target/embeddings/subset")
    )
    assertEquals(nested.map(_.path), Vector("scholarchain.vectorSubset.outputRoot"))
    val same =
      errorsFor(requiredEnv + ("SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT" -> "target/vector-subset"))
    assertEquals(same.map(_.path), Vector("scholarchain.runtimeOutput.root"))
    val graph = errorsFor(requiredEnv + ("SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT" -> "target/graph/x"))
    assertEquals(graph.map(_.path), Vector("scholarchain.runtimeOutput.root"))
  }

  test("the selection settings hash is deterministic and changes with any setting") {
    val s = defaultVectorSubset.selection
    val a = s.canonicalSettings(10000, "vector-subset-selection-v1")
    assertEquals(
      VectorSubsetContract.selectionConfigHash(a),
      VectorSubsetContract.selectionConfigHash(a.toVector.reverse.toMap)
    )
    val b = s.copy(researchersPerList = 999).canonicalSettings(10000, "vector-subset-selection-v1")
    assertNotEquals(
      VectorSubsetContract.selectionConfigHash(a),
      VectorSubsetContract.selectionConfigHash(b)
    )
    assert(VectorSubsetContract.selectionConfigHash(a).matches("sha256:[0-9a-f]{64}"))
  }

  // ---- query embeddings -------------------------------------------------------------------------

  tempDir.test("the query input type rule: query for document corpora, else the corpus type") {
    dir =>
      assertEquals(
        QueryEmbeddingConfig(EmbeddingInputType.DOCUMENT, 1L).queryInputType,
        EmbeddingInputType.QUERY
      )
      assertEquals(
        QueryEmbeddingConfig(EmbeddingInputType.QUERY, 1L).queryInputType,
        EmbeddingInputType.QUERY
      )
      val q = loaded(withFile(dir, "scholarchain.queryEmbedding.documentInputType = \"query\""))
      assertEquals(q.queryEmbedding.documentInputType, EmbeddingInputType.QUERY)
      val bad = errorsFor(withFile(dir, "scholarchain.queryEmbedding.documentInputType = \"doc\""))
      assertEquals(bad.map(_.path), Vector("scholarchain.queryEmbedding.documentInputType"))
      val cap = errorsFor(withFile(dir, "scholarchain.queryEmbedding.tokenCapPerPhase = 0"))
      assertEquals(cap.map(_.path), Vector("scholarchain.queryEmbedding.tokenCapPerPhase"))
  }

  // ---- local graph backend heap bound -----------------------------------------------------------

  test("localGraph.maxHeap defaults to 3g, the Phase 9 step 3b bound") {
    val c = loaded(requiredEnv)
    assertEquals(c.localGraph.maxHeap.text, "3g")
    assertEquals(c.localGraph.maxHeap.bytes, 3221225472L)
    assertEquals(c.localGraph.maxHeap.xmxOption, "-Xmx3g")
    assertEquals(c.localGraph, LocalGraphConfig(HeapSize.parse("3g").get))
    assertEquals(
      ConfigKeys.LocalGraphMaxHeap.envVar,
      Some("SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP")
    )
    assert(ConfigKeys.all.contains(ConfigKeys.LocalGraphMaxHeap))
    // The placeholder file inherits the default.
    assertEquals(loaded(placeholders).localGraph.maxHeap.text, "3g")
  }

  tempDir.test("localGraph.maxHeap: the environment overrides the file, and lower is allowed") {
    dir =>
      val env = loaded(requiredEnv + ("SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP" -> "2048M"))
      assertEquals(env.localGraph.maxHeap.bytes, 2048L << 20)
      assertEquals(env.localGraph.maxHeap.xmxOption, "-Xmx2048M")
      val file = withFile(dir, "scholarchain.localGraph.maxHeap = \"1g\"")
      assertEquals(loaded(file).localGraph.maxHeap.bytes, 1L << 30)
      val both = loaded(file + ("SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP" -> "512m"))
      assertEquals(both.localGraph.maxHeap.bytes, 512L << 20)
      assertEquals(
        loaded(file + ("SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP" -> "3145728k")).localGraph.maxHeap.bytes,
        3L << 30
      )
      // A blank environment value counts as missing (loader rule): the file value applies.
      val blankEnv = loaded(file + ("SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP" -> " "))
      assertEquals(blankEnv.localGraph.maxHeap.bytes, 1L << 30)
      // A blank or missing file value is refused, not defaulted.
      val blankFile = errorsFor(withFile(dir, "scholarchain.localGraph.maxHeap = \" \""))
      assertEquals(blankFile.map(_.path), Vector("scholarchain.localGraph.maxHeap"))
      val missing = errorsFor(withFile(dir, "scholarchain.localGraph.maxHeap = null"))
      assertEquals(missing.map(_.path), Vector("scholarchain.localGraph.maxHeap"))
  }

  test("localGraph.maxHeap refuses malformed values and values outside 64m..3g") {
    val path = "scholarchain.localGraph.maxHeap"
    Vector(
      "4g",
      "3073m",
      "3221225473",
      "63m",
      "65535k",
      "0g",
      "03g",
      "3gb",
      "3.5g",
      "-3g",
      "3 g",
      "g",
      "99999999999999999999g"
    ).foreach { v =>
      val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP" -> v))
      assertEquals(errors.map(_.path), Vector(path), v)
      assert(errors.forall(_.message.contains("SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP")), v)
    }
    // The 3g bound and the 64m floor themselves load.
    Vector("3g" -> (3L << 30), "3221225472" -> (3L << 30), "64m" -> (64L << 20)).foreach {
      case (v, bytes) =>
        val c = loaded(requiredEnv + ("SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP" -> v))
        assertEquals(c.localGraph.maxHeap.bytes, bytes, v)
    }
  }

  test("HeapSize parses the -Xmx form only, and the bound admits a JVM maximum within it") {
    assertEquals(HeapSize.parse("3g").map(_.bytes), Some(3L << 30))
    assertEquals(HeapSize.parse("3G").map(_.bytes), Some(3L << 30))
    assertEquals(HeapSize.parse("10k").map(_.bytes), Some(10240L))
    assertEquals(HeapSize.parse("100").map(_.bytes), Some(100L))
    assertEquals(HeapSize.parse(" 2m ").map(_.text), Some("2m"))
    Vector("", "0", "07m", "1t", "1.5g", "1e9", "-1m", "m", "1 m", "99999999999g").foreach { v =>
      assertEquals(HeapSize.parse(v), None, v)
    }
    assertEquals(HeapSize.parse(null), None)
    val bound = LocalGraphConfig(HeapSize.parse("3g").get)
    assert(bound.admitsJvmMaxHeap(3L << 30))
    assert(bound.admitsJvmMaxHeap(2L << 30))
    assert(!bound.admitsJvmMaxHeap((3L << 30) + 1))
    assert(!bound.admitsJvmMaxHeap(0L))
    assert(!bound.admitsJvmMaxHeap(Long.MaxValue))
  }

  // ---- paid-run check ---------------------------------------------------------------------------

  private val placeholders = Map("SCHOLARCHAIN_CONFIG_FILE" -> "config/local-placeholders.conf")

  private val realAnthropic = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "local",
    "SCHOLARCHAIN_LLM_MODEL_ID" -> "claude-haiku-5-5",
    "SCHOLARCHAIN_ANTHROPIC_API_KEY" -> FakeKey
  )

  test("a paid Anthropic call refuses placeholder environment and model values") {
    val c = loaded(placeholders)
    val errors = PaidRunCheck
      .check(
        c,
        placeholders + ("SCHOLARCHAIN_ANTHROPIC_API_KEY" -> FakeKey),
        PaidCall.ANTHROPIC_MESSAGES
      )
      .left
      .getOrElse(fail("placeholders passed the paid-run check"))
    assertEquals(
      errors.map(_.path).toSet,
      Set("scholarchain.application.environment", "scholarchain.llm.model")
    )
    assert(errors.forall(e => !e.message.contains(FakeKey)), errors)
    assert(errors.exists(_.message.contains("SCHOLARCHAIN_LLM_MODEL_ID")), errors)
    // Real values from the shell pass.
    val env = placeholders ++ realAnthropic
    assertEquals(PaidRunCheck.check(loaded(env), env, PaidCall.ANTHROPIC_MESSAGES), Right(()))
    assertEquals(PaidRunCheck.check(loaded(env), env, PaidCall.ANTHROPIC_COUNT_TOKENS), Right(()))
  }

  test("a paid Anthropic call needs the key variable and refuses a plain ANTHROPIC_API_KEY") {
    val noKey = requiredEnv ++ realAnthropic - "SCHOLARCHAIN_ANTHROPIC_API_KEY"
    val missing = PaidRunCheck.check(loaded(noKey), noKey, PaidCall.ANTHROPIC_MESSAGES)
    assertEquals(missing.left.map(_.map(_.path)), Left(Vector("scholarchain.llm.apiKeyEnvVar")))
    val plain = requiredEnv ++ realAnthropic + ("ANTHROPIC_API_KEY" -> FakeKey)
    val refused = PaidRunCheck.check(loaded(plain), plain, PaidCall.ANTHROPIC_MESSAGES)
    assert(refused.left.exists(_.exists(_.message.contains("ANTHROPIC_API_KEY is set"))), refused)
    assert(refused.left.exists(_.forall(!_.message.contains(FakeKey))), refused)
    val bedrockSwitch = realAnthropic + ("SCHOLARCHAIN_LLM_PROVIDER" -> "bedrock")
    assert(
      PaidRunCheck.check(loaded(bedrockSwitch), bedrockSwitch, PaidCall.ANTHROPIC_MESSAGES).isLeft
    )
  }

  test("a paid Voyage query embedding needs the embedding model confirmation variable") {
    val base = Map("SCHOLARCHAIN_ENVIRONMENT" -> "local", "SCHOLARCHAIN_VOYAGE_API_KEY" -> FakeKey)
    val missing = PaidRunCheck.check(loaded(base), base, PaidCall.VOYAGE_QUERY_EMBEDDING)
    assertEquals(missing.left.map(_.map(_.path)), Left(Vector("scholarchain.embedding.model")))
    Vector("PLACEHOLDER_EMBEDDING_MODEL_ID", "voyage-3").foreach { v =>
      val env = base + ("SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> v)
      assert(PaidRunCheck.check(loaded(env), env, PaidCall.VOYAGE_QUERY_EMBEDDING).isLeft, v)
    }
    val ok = base + ("SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "voyage-4")
    assertEquals(PaidRunCheck.check(loaded(ok), ok, PaidCall.VOYAGE_QUERY_EMBEDDING), Right(()))
    val noKey = ok - "SCHOLARCHAIN_VOYAGE_API_KEY"
    assert(PaidRunCheck.check(loaded(noKey), noKey, PaidCall.VOYAGE_QUERY_EMBEDDING).isLeft)
    val bedrock = ok + ("SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER" -> "bedrock")
    val refused = PaidRunCheck.check(loaded(bedrock), bedrock, PaidCall.VOYAGE_QUERY_EMBEDDING)
    assertEquals(
      refused.left.map(_.map(_.path)),
      Left(Vector("scholarchain.switches.embeddingProvider"))
    )
  }

  test("a Bedrock call needs the Bedrock model ID and the Region") {
    val env = Map("SCHOLARCHAIN_ENVIRONMENT" -> "local", "SCHOLARCHAIN_LLM_PROVIDER" -> "bedrock")
    val errors = PaidRunCheck.check(loaded(env), env, PaidCall.BEDROCK_CONVERSE)
    assertEquals(
      errors.left.map(_.map(_.path).toSet),
      Left(Set("scholarchain.llm.bedrockModelId", "scholarchain.storage.region"))
    )
    val ok =
      env ++ Map("SCHOLARCHAIN_BEDROCK_MODEL_ID" -> "test.model-1", "AWS_REGION" -> "us-east-1")
    assertEquals(PaidRunCheck.check(loaded(ok), ok, PaidCall.BEDROCK_CONVERSE), Right(()))
  }
