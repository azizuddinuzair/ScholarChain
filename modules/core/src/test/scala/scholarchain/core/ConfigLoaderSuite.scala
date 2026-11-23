package scholarchain.core

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.*
import scholarchain.core.model.{NamedWindow, TimeWindow}

class ConfigLoaderSuite extends munit.FunSuite:

  /** Repository root: the nearest ancestor of the working directory with config/scholarchain.conf.
    */
  private val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("config/scholarchain.conf")))
      .getOrElse(fail("config/scholarchain.conf not found above the working directory"))

  private val defaultsFile = repoRoot.resolve("config/scholarchain.conf")

  /** The environment-specific values that have no default in config/scholarchain.conf and are
    * required. Since config-v5 the storage live targets (region, buckets, Neptune endpoint, loader
    * role ARN) and the DynamoDB table names are optional: a live adapter checks them. Since
    * config-v7 the models section is gone and the runtime LLM model IDs are optional at load (a
    * paid call checks them), so only the environment name is required.
    */
  private val requiredEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test-env"
  )

  private val tempDir = FunFixture[Path](
    setup = _ => Files.createTempDirectory("scholarchain-config-test"),
    teardown = dir =>
      Files.walk(dir).iterator().asScala.toVector.reverse.foreach(p => Files.deleteIfExists(p))
  )

  private def write(dir: Path, name: String, content: String): Path =
    val p = dir.resolve(name)
    Files.createDirectories(p.getParent)
    Files.write(p, content.getBytes(StandardCharsets.UTF_8))
    p

  private def load(env: Map[String, String]) = ConfigLoader.load(env, repoRoot)

  private def loaded(env: Map[String, String]): ScholarChainConfig =
    load(env).fold(es => fail(es.map(_.message).mkString("\n")), identity)

  private def errorsFor(env: Map[String, String]): Vector[ConfigError] =
    load(env).fold(identity, c => fail(s"expected errors, loaded $c"))

  test("loads config/scholarchain.conf defaults plus required environment values") {
    val c = loaded(requiredEnv)
    assertEquals(c.configVersion, "config-v8")
    assertEquals(c.storage.targets.rawBucket, None)
    assertEquals(c.llm.model, None) // no file default; optional at load
    assertEquals(c.entityResolution.acceptThreshold, 0.93)
    assertEquals(c.entityResolution.policyVersion, "er-v1")
    assertEquals(c.storage.neptune.port, 8182)
    assertEquals(c.spark.windows.head, NamedWindow("all-years", TimeWindow(1000, 9999)))
    assertEquals(c.spark.windows.size, 4)
    assertEquals(c.spark.graphPolicyVersion, "graph-v1")
    assertEquals(c.identity.researcherIdentityVersion, "sc-id-v1")
    assertEquals(c.secrets.apiAuthSecretId, None)
  }

  test("environment variables override defaults in the file") {
    val c = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_NEPTUNE_PORT" -> "9999",
        "SCHOLARCHAIN_SPARK_PARTITIONS" -> "8"
      )
    )
    assertEquals(c.storage.neptune.port, 9999)
    assertEquals(c.spark.partitions, 8)
  }

  test("a scoring-policy override in the environment is rejected, not applied (M1)") {
    // Formerly asserted that SCHOLARCHAIN_ER_ACCEPT_THRESHOLD=0.95 overrode the file's 0.93.
    val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "0.95"))
    assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_ER_ACCEPT_THRESHOLD")))
    assertEquals(errors.map(_.path), Vector("scholarchain.entityResolution.acceptThreshold"))
    val message = errors.head.message
    assert(message.contains("Unset SCHOLARCHAIN_ER_ACCEPT_THRESHOLD"), message)
    assert(message.contains("file-only"), message)
    assert(message.contains("scholarchain.entityResolution.policyVersion"), message)
    assert(!message.contains("0.95"), message)
  }

  tempDir.test("the selected file overrides included defaults, and environment overrides both") {
    dir =>
      val overlay = write(
        dir,
        "overlay.conf",
        s"""include file("${defaultsFile.toString.replace("\\", "\\\\")}")
           |scholarchain.spark.graphPolicyVersion = "graph-v9"
           |scholarchain.spark.outputRoot = "target/graph-from-file"
           |scholarchain.retrieval.graphLimit = 42
           |""".stripMargin
      )
      val selected = requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> overlay.toString)
      val fromFile = loaded(selected)
      assertEquals(fromFile.spark.graphPolicyVersion, "graph-v9")
      assertEquals(fromFile.spark.outputRoot, "target/graph-from-file")
      assertEquals(fromFile.retrieval.graphLimit, 42)
      assertEquals(fromFile.retrieval.vectorLimit, 30) // default from the included file
      val fromEnv = loaded(selected + ("SCHOLARCHAIN_SPARK_OUTPUT_ROOT" -> "target/graph-from-env"))
      assertEquals(fromEnv.spark.outputRoot, "target/graph-from-env")
      assertEquals(fromEnv.spark.graphPolicyVersion, "graph-v9") // file-only: the file wins
  }

  private val fullEnv: Map[String, String] = requiredEnv ++ Map(
    // The emulator variables below are accepted only in the emulator environment (config-v8).
    "SCHOLARCHAIN_ENVIRONMENT" -> "emulator",
    "AWS_REGION" -> "eu-west-1",
    "SCHOLARCHAIN_RAW_BUCKET" -> "test-raw", // environment-only (config-v5)
    "SCHOLARCHAIN_CURATED_BUCKET" -> "test-curated",
    "SCHOLARCHAIN_GRAPH_BUCKET" -> "test-graph",
    "SCHOLARCHAIN_RAG_BUCKET" -> "test-rag",
    "SCHOLARCHAIN_VECTOR_BUCKET" -> "test-vectors",
    "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "test-neptune.cluster.example",
    "SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN" -> "arn:aws:iam::000000000000:role/test-loader",
    "SCHOLARCHAIN_NEPTUNE_PORT" -> "9999",
    "SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS" -> "1234",
    "SCHOLARCHAIN_NEPTUNE_MAX_PATH_DEPTH" -> "5",
    "SCHOLARCHAIN_NEPTUNE_MAX_RESULT_LIMIT" -> "50",
    "SCHOLARCHAIN_NEPTUNE_LOAD_POLL_INTERVAL_MS" -> "2000",
    "SCHOLARCHAIN_NEPTUNE_LOAD_TIMEOUT_MS" -> "120000",
    "SCHOLARCHAIN_DYNAMODB_RUN_LEDGER_TABLE" -> "test-run-ledger",
    "SCHOLARCHAIN_DYNAMODB_ENTITY_LINK_CACHE_TABLE" -> "test-entity-link-cache",
    "SCHOLARCHAIN_DYNAMODB_QUERY_SESSION_TABLE" -> "test-query-session",
    "SCHOLARCHAIN_DYNAMODB_EVIDENCE_BUNDLE_TABLE" -> "test-evidence-bundle",
    "SCHOLARCHAIN_DYNAMODB_ARTIFACT_REGISTRY_TABLE" -> "test-artifact-registry",
    "SCHOLARCHAIN_DYNAMODB_IDEMPOTENCY_TABLE" -> "test-idempotency",
    "SCHOLARCHAIN_DYNAMODB_JOBS_TABLE" -> "test-jobs",
    "SCHOLARCHAIN_DYNAMODB_BATCH_SIZE" -> "10",
    "SCHOLARCHAIN_S3_VECTORS_BATCH_SIZE" -> "100",
    "SCHOLARCHAIN_S3_VECTORS_MAX_TOP_K" -> "20",
    "SCHOLARCHAIN_STORAGE_RETRY_MAX_ATTEMPTS" -> "3",
    "SCHOLARCHAIN_STORAGE_RETRY_BASE_BACKOFF_MS" -> "100",
    "SCHOLARCHAIN_STORAGE_RETRY_MAX_BACKOFF_MS" -> "1000",
    "SCHOLARCHAIN_STORAGE_API_CALL_TIMEOUT_MS" -> "4321",
    "SCHOLARCHAIN_LOAD_OUTPUT_ROOT" -> "target/test-load",
    "SCHOLARCHAIN_ER_MAX_BLOCK_SIZE" -> "50",
    "SCHOLARCHAIN_ER_MAX_SPLIT_INPUT_SIZE" -> "5000",
    "SCHOLARCHAIN_ER_RESEARCHER_FALLBACK_ORDER" -> "RESEARCHER_AFFILIATION",
    "SCHOLARCHAIN_ER_WORK_FALLBACK_ORDER" -> "NONE",
    "SCHOLARCHAIN_ER_TITLE_PREFIX_TOKENS" -> "3",
    "SCHOLARCHAIN_ER_MAX_COAUTHOR_SEGMENTS" -> "5",
    "SCHOLARCHAIN_PIPELINE_GIANT_TEAM_THRESHOLD" -> "50",
    "SCHOLARCHAIN_PIPELINE_MAX_PAIR_EXPANSION_PER_WORK" -> "2000",
    "SCHOLARCHAIN_PIPELINE_DEFAULT_REDUCERS" -> "2",
    "SCHOLARCHAIN_PIPELINE_REDUCER_OVERRIDES" -> "blocking=8, pairs=16",
    "SCHOLARCHAIN_PIPELINE_INTERMEDIATE_CODEC" -> "gzip",
    "SCHOLARCHAIN_PIPELINE_DBLP_RECORD_TYPES" -> "article,inproceedings",
    "SCHOLARCHAIN_PIPELINE_DBLP_MAX_RECORD_BYTES" -> "1048576",
    "SCHOLARCHAIN_PIPELINE_LOCAL_INPUT_ROOT" -> "datasets/samples",
    "SCHOLARCHAIN_PIPELINE_LOCAL_OUTPUT_ROOT" -> "target/test-out",
    "SCHOLARCHAIN_PIPELINE_LOCAL_MAX_TASKS" -> "3",
    "SCHOLARCHAIN_SPARK_TEMPORAL_DELTA_TOP_K" -> "77",
    "SCHOLARCHAIN_SPARK_ER_RUN_DIR" -> "target/test-er",
    "SCHOLARCHAIN_SPARK_HADOOP_OUTPUT_ROOT" -> "target/test-hadoop",
    "SCHOLARCHAIN_SPARK_OUTPUT_ROOT" -> "target/test-graph",
    "SCHOLARCHAIN_SPARK_CHECKPOINT_DIR" -> "target/test-checkpoints",
    "SCHOLARCHAIN_SPARK_PARTITIONS" -> "6",
    "SCHOLARCHAIN_SPARK_CHECKPOINT_INTERVAL" -> "2",
    "SCHOLARCHAIN_SPARK_CC_MAX_ITERATIONS" -> "31",
    "SCHOLARCHAIN_SPARK_LPA_MAX_ITERATIONS" -> "7",
    "SCHOLARCHAIN_SPARK_KCORE_MAX_ITERATIONS" -> "41",
    "SCHOLARCHAIN_SPARK_PATH_MAX_DEPTH" -> "4",
    "SCHOLARCHAIN_SPARK_PATH_MAX_SOURCES" -> "9",
    "SCHOLARCHAIN_SPARK_BENCHMARK_TOP_K" -> "3",
    "SCHOLARCHAIN_SPARK_BENCHMARK_RANDOM_PAIRS" -> "2",
    "SCHOLARCHAIN_SPARK_BENCHMARK_SEED" -> "13",
    "SCHOLARCHAIN_SPARK_BENCHMARK_EXPLICIT_PAIRS" -> s"${TestData.R2}|${TestData.R1}",
    "SCHOLARCHAIN_SPARK_DISTANCE_SAMPLE_SIZE" -> "11",
    "SCHOLARCHAIN_SPARK_DISTANCE_SEED" -> "17",
    "SCHOLARCHAIN_SPARK_DISTANCE_DEPTH_CAP" -> "5",
    "SCHOLARCHAIN_EMBEDDING_OUTPUT_ROOT" -> "target/test-embeddings",
    "SCHOLARCHAIN_FACT_FILE_ROOT" -> "target/test-facts",
    "SCHOLARCHAIN_RETRIEVAL_GRAPH_LIMIT" -> "21", // at most SCHOLARCHAIN_NEPTUNE_MAX_RESULT_LIMIT
    "SCHOLARCHAIN_RETRIEVAL_VECTOR_LIMIT" -> "19", // at most SCHOLARCHAIN_S3_VECTORS_MAX_TOP_K
    "SCHOLARCHAIN_RETRIEVAL_MAX_PATH_DEPTH" -> "3", // at most SCHOLARCHAIN_NEPTUNE_MAX_PATH_DEPTH
    "SCHOLARCHAIN_RETRIEVAL_CONTEXT_TOKEN_BUDGET" -> "999",
    "SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS" -> "1000", // at most the Neptune query timeout
    "SCHOLARCHAIN_RETRIEVAL_MAX_SECONDARY_ORDERINGS" -> "1",
    "SCHOLARCHAIN_VECTOR_BACKEND" -> "s3vectors",
    "SCHOLARCHAIN_LLM_PROVIDER" -> "bedrock",
    "SCHOLARCHAIN_QUERY_EMBEDDING_PROVIDER" -> "bedrock",
    "SCHOLARCHAIN_EMR_MODE" -> "serverless",
    "SCHOLARCHAIN_BUDGETS_ENABLED" -> "true",
    "SCHOLARCHAIN_GRAPH_BACKEND" -> "neptune",
    "SCHOLARCHAIN_STORES" -> "aws",
    "SCHOLARCHAIN_QUEUE" -> "sqs",
    "SCHOLARCHAIN_LLM_MODEL_ID" -> "test-llm-model",
    "SCHOLARCHAIN_BEDROCK_MODEL_ID" -> "test.bedrock-model:1",
    "SCHOLARCHAIN_VECTOR_SUBSET_SOURCE_DIR" -> "target/test-embeddings-source",
    "SCHOLARCHAIN_VECTOR_SUBSET_OUTPUT_ROOT" -> "target/test-subset",
    "SCHOLARCHAIN_VECTOR_SUBSET_SOURCE" -> "s3",
    "SCHOLARCHAIN_VECTOR_SUBSET_DIR" -> "target/test-subset/run-1",
    "SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY" -> "vector-subsets/run-1/vector-subset-manifest.json",
    "SCHOLARCHAIN_TEXT_LOCAL_ROOT" -> "target/test-texts",
    "SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT" -> "target/test-runtime",
    "SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP" -> "1536m",
    // api.synchronousDeadlineMs (moved from operations in config-v8); at least the graph timeout.
    "SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS" -> "2000",
    "SCHOLARCHAIN_API_BIND_HOST" -> "0.0.0.0",
    "SCHOLARCHAIN_QUERY_API_PORT" -> "9180",
    "SCHOLARCHAIN_EVIDENCE_GRAPH_API_PORT" -> "9181",
    "SCHOLARCHAIN_JOB_WORKER_PORT" -> "9182",
    "SCHOLARCHAIN_API_MAX_REQUEST_BYTES" -> "4096",
    "SCHOLARCHAIN_API_STORE_TIMEOUT_MS" -> "500",
    "SCHOLARCHAIN_API_QUEUE_TIMEOUT_MS" -> "600",
    "SCHOLARCHAIN_API_VECTOR_TIMEOUT_MS" -> "700",
    "SCHOLARCHAIN_API_READ_RETRY_MAX_ATTEMPTS" -> "2",
    "SCHOLARCHAIN_API_READ_RETRY_BASE_BACKOFF_MS" -> "50",
    "SCHOLARCHAIN_API_READ_RETRY_MAX_BACKOFF_MS" -> "400",
    "SCHOLARCHAIN_API_BREAKER_FAILURE_THRESHOLD" -> "7",
    "SCHOLARCHAIN_API_BREAKER_OPEN_MS" -> "5000",
    "SCHOLARCHAIN_API_BREAKER_HALF_OPEN_MAX_CALLS" -> "2",
    "SCHOLARCHAIN_API_RATE_LIMIT_PER_MINUTE" -> "120",
    "SCHOLARCHAIN_API_RATE_LIMIT_BURST" -> "5",
    "SCHOLARCHAIN_API_IDEMPOTENCY_TTL_SECONDS" -> "3600",
    "SCHOLARCHAIN_API_MAX_THREADS" -> "4",
    "SCHOLARCHAIN_API_MAX_QUEUED_REQUESTS" -> "8",
    "SCHOLARCHAIN_JOBS_QUEUE_NAME" -> "test-jobs-queue", // environment-only (config-v8)
    "SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME" -> "test-jobs-dlq",
    "SCHOLARCHAIN_JOBS_VISIBILITY_TIMEOUT_SECONDS" -> "600",
    "SCHOLARCHAIN_JOBS_MAX_RECEIVES" -> "5",
    "SCHOLARCHAIN_JOBS_RECEIVE_WAIT_SECONDS" -> "0",
    "SCHOLARCHAIN_JOBS_LOCAL_QUEUE_CAPACITY" -> "7",
    "SCHOLARCHAIN_JOBS_WORKER_CONCURRENCY" -> "3",
    "SCHOLARCHAIN_JOBS_RECORD_TTL_SECONDS" -> "7200",
    "SCHOLARCHAIN_JOBS_RECEIVE_BACKOFF_MIN_MS" -> "40", // repair 02 ruling R4
    "SCHOLARCHAIN_JOBS_RECEIVE_BACKOFF_MAX_MS" -> "900",
    "SCHOLARCHAIN_EMULATOR_S3_ENDPOINT" -> "http://localhost:4566",
    "SCHOLARCHAIN_EMULATOR_DYNAMODB_ENDPOINT" -> "http://127.0.0.1:4567",
    "SCHOLARCHAIN_EMULATOR_S3_VECTORS_ENDPOINT" -> "http://localstack:4568",
    "SCHOLARCHAIN_EMULATOR_NEPTUNE_ENDPOINT" -> "https://[::1]:8182",
    "SCHOLARCHAIN_EMULATOR_SQS_ENDPOINT" -> "http://localstack:4566/",
    "SCHOLARCHAIN_EMULATOR_TRUST_STORE_PATH" -> "target/emulator/truststore",
    "SCHOLARCHAIN_MAX_WORKFLOW_RETRIES" -> "1",
    "SCHOLARCHAIN_MAX_CONCURRENT_LLM_CALLS" -> "4",
    "SCHOLARCHAIN_API_AUTH_SECRET_ID" -> "test-secret-name"
  )

  /** The LLM adjudication defaults in config/scholarchain.conf (Session B pins plus PROVISIONAL).
    */
  private val defaultLlm = LlmAdjudicationConfig(
    endpoint = "http://127.0.0.1:11434",
    model = "qwen2.5:3b",
    modelDigest = "357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b",
    numCtx = 2048,
    numPredict = 200,
    temperature = 0.0,
    seed = 441,
    requestTimeoutMs = 120000,
    maxAdjudicationsPerRun = 300,
    cacheDir = "evaluation/entity-resolution/adjudication-cache",
    promptFieldTokenBudget = 64
  )

  /** The spark windows in config/scholarchain.conf (file-only). */
  private val defaultWindows = Vector(
    NamedWindow("all-years", TimeWindow(1000, 9999)),
    NamedWindow("y1900-2004", TimeWindow(1900, 2004)),
    NamedWindow("y2005-2014", TimeWindow(2005, 2014)),
    NamedWindow("y2015-2026", TimeWindow(2015, 2026))
  )

  /** The spark defaults in config/scholarchain.conf. */
  private val defaultSpark = SparkConfig(
    graphPolicyVersion = "graph-v1",
    inputs = SparkInputsConfig(
      "target/er-decisions/run=21ef5c6dda683d90b9d0b74aa613c47f19a3db02aba4e9c258020c6ff27ac099",
      "target/scholarchain-local"
    ),
    outputRoot = "target/graph",
    checkpointDir = "target/graph-checkpoints",
    partitions = 16,
    checkpointInterval = 4,
    windows = defaultWindows,
    allYearsWindowId = "all-years",
    maxMergeClusterSize = 25,
    representativeWorkCap = 5,
    maxTeamWorkCap = 10,
    temporalDeltaTopK = 1000,
    // labelPropagation cap 50: Phase 6 repair 01, ruling H3 (was 20).
    iterations = SparkIterationsConfig(50, 50, 100),
    paths = SparkPathsConfig(6, 50),
    benchmark = BenchmarkPairsConfig(5, 10, 441L, Vector.empty),
    distance = DistanceEstimateConfig(32, 441L, 12)
  )

  private val fullExpected = ScholarChainConfig(
    "config-v8",
    ApplicationConfig("emulator"),
    StorageConfig(
      StorageTargets(
        Some("eu-west-1"),
        Some("test-raw"),
        Some("test-curated"),
        Some("test-graph"),
        Some("test-rag"),
        Some("test-vectors"),
        Some("test-neptune.cluster.example"),
        Some("arn:aws:iam::000000000000:role/test-loader")
      ),
      NeptuneSettings(9999, 1234L, 5, 50, 2000L, 120000L),
      DynamoDbSettings(
        DynamoDbTables(
          Some("test-run-ledger"),
          Some("test-entity-link-cache"),
          Some("test-query-session"),
          Some("test-evidence-bundle"),
          Some("test-artifact-registry"),
          Some("test-idempotency"),
          Some("test-jobs")
        ),
        10,
        604800L // file-only
      ),
      S3VectorsSettings(
        VectorIndexNames(
          "researcher-profile-v1",
          "collaboration-community-v1",
          "paper-abstract-v1",
          "collaboration-path-v1",
          "topic-institution-summary-v1"
        ),
        100,
        20
      ),
      RetryPolicy(3, 100L, 1000L, JitterMode.FULL), // jitter is file-only
      4321L
    ),
    LoadConfig("target/test-load"),
    IdentityConfig("sc-id-v1"),
    // The scoring policy and LLM settings are file-only: the file defaults, whatever the env says.
    EntityResolutionConfig(
      "er-v1",
      0.93,
      0.35,
      0.65,
      0.93,
      BlockingConfig(50, 5000, Vector("RESEARCHER_AFFILIATION"), Vector.empty, 3, 5),
      defaultLlm
    ),
    PipelineConfig(
      50,
      2000L,
      ReducerConfig(2, Map("blocking" -> 8, "pairs" -> 16)),
      CompressionCodecName.GZIP,
      Vector("article", "inproceedings"),
      1048576,
      LocalPipelineConfig("datasets/samples", "target/test-out", 3)
    ),
    // File-only spark keys keep their file defaults; every other spark key takes the env value.
    defaultSpark.copy(
      inputs = SparkInputsConfig("target/test-er", "target/test-hadoop"),
      outputRoot = "target/test-graph",
      checkpointDir = "target/test-checkpoints",
      partitions = 6,
      checkpointInterval = 2,
      temporalDeltaTopK = 77,
      iterations = SparkIterationsConfig(31, 7, 41),
      paths = SparkPathsConfig(4, 9),
      // R1 ("orcid:...") < R2 ("sc:..."): the pair is stored in canonical order.
      benchmark = BenchmarkPairsConfig(3, 2, 13L, Vector(ResearcherPair(TestData.R1, TestData.R2))),
      distance = DistanceEstimateConfig(11, 17L, 5)
    ),
    // Every embedding key is file-only: the file defaults, whatever the environment says.
    EmbeddingConfigSuite.defaultEmbedding,
    EmbeddingOutputConfig("target/test-embeddings", "target/test-facts"),
    RetrievalConfig(21, 19, 3, 999, "fusion-v1", 1000L, 1),
    SwitchesConfig(
      VectorBackend.S3VECTORS,
      LlmProvider.BEDROCK,
      EmbeddingProvider.BEDROCK,
      EmrMode.SERVERLESS,
      budgetsEnabled = true,
      GraphBackend.NEPTUNE,
      StoreBackend.AWS,
      QueueBackend.SQS
    ),
    // Only the model IDs have environment overrides; every other llm key is file-only.
    RuntimeConfigSuite.defaultLlm.copy(
      model = Some("test-llm-model"),
      bedrockModelId = Some("test.bedrock-model:1")
    ),
    RuntimeConfigSuite.defaultVectorSubset.copy(
      sourceRunDir = "target/test-embeddings-source",
      outputRoot = "target/test-subset",
      serving = VectorSubsetServing(
        SubsetSource.S3,
        Some("target/test-subset/run-1"),
        Some("vector-subsets/run-1/vector-subset-manifest.json"),
        "target/test-texts"
      )
    ),
    RuntimeConfigSuite.defaultQueryEmbedding,
    RuntimeOutputConfig("target/test-runtime"),
    LocalGraphConfig(HeapSize.parse("1536m").get),
    // File-only api keys (token variable name, read-retry jitter, LLM budget, excerpt length) keep
    // their file defaults.
    ApiConfig(
      bindHost = "0.0.0.0",
      ports = ApiPorts(9180, 9181, 9182),
      tokenEnvVar = "SCHOLARCHAIN_API_TOKEN",
      maxRequestBytes = 4096,
      synchronousDeadlineMs = 2000L,
      timeouts = ApiTimeouts(500L, 600L, 700L),
      readRetry = RetryPolicy(2, 50L, 400L, JitterMode.FULL),
      circuitBreaker = CircuitBreakerConfig(7, 5000L, 2),
      rateLimit = RateLimitConfig(120, 5),
      llmBudget = LlmBudgetConfig(60, 0.25),
      idempotencyTtlSeconds = 3600L,
      threadPool = ThreadPoolConfig(4, 8),
      evidenceExcerptChars = 1000
    ),
    JobsConfig(Some("test-jobs-queue"), Some("test-jobs-dlq"), 600, 5, 0, 7, 3, 7200L, 40L, 900L),
    // Graph exploration is file-only.
    ServiceConfigSuite.defaultGraphExploration,
    EmulatorConfig(
      active = true,
      EmulatorEndpoints(
        Some("http://localhost:4566"),
        Some("http://127.0.0.1:4567"),
        Some("http://localstack:4568"),
        Some("https://[::1]:8182"),
        Some("http://localstack:4566/")
      ),
      Some("target/emulator/truststore")
    ),
    OperationsConfig(1, 4),
    SecretsConfig(Some("test-secret-name"))
  )

  test("the test environment covers every documented environment variable") {
    assertEquals(fullEnv.keySet, ConfigKeys.all.flatMap(_.envVar).toSet)
    assert(ConfigKeys.environmentVariables.contains("SCHOLARCHAIN_CONFIG_FILE"))
  }

  test("every environment variable reaches its path through the loader") {
    assertEquals(load(fullEnv), Right(fullExpected))
  }

  test("config/scholarchain.conf declares ${?VAR} for every documented variable") {
    // Without the loader's own override step, only the file's substitutions can apply the env.
    assertEquals(
      ConfigLoader.loadWith(fullEnv, repoRoot, applyEnvironmentOverrides = false),
      Right(fullExpected)
    )
  }

  test("a missing required value fails and names its environment variable") {
    val errors = errorsFor(requiredEnv - "SCHOLARCHAIN_ENVIRONMENT")
    assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_ENVIRONMENT")))
    assert(
      errors.head.message.contains("Set environment variable SCHOLARCHAIN_ENVIRONMENT"),
      errors
    )
    assert(errors.head.message.contains("scholarchain.application.environment"), errors)
  }

  test("every required value is reported at once, and a blank value counts as missing") {
    val errors = errorsFor(Map("SCHOLARCHAIN_ENVIRONMENT" -> "  "))
    assertEquals(errors.flatMap(_.envVar).toSet, requiredEnv.keySet)
  }

  /** Loads config/scholarchain.conf with `lines` appended in an overlay file. */
  private def overlayConfig(dir: Path, name: String, lines: String*): ScholarChainConfig =
    val f = write(dir, name, (defaultsInclude +: lines).mkString("\n") + "\n")
    loaded(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))

  tempDir.test("spark windows with start year after end year, or malformed, are rejected") { dir =>
    val windows = "scholarchain.spark.windows"
    val reversed = overlayErrors(
      dir,
      "reversed.conf",
      s"""$windows = "all-years=1000-9999,late=2025-2021""""
    )
    assertEquals(reversed.map(_.path), Vector(windows), reversed)
    assert(reversed.head.message.contains("late"), reversed)
    assert(reversed.head.message.contains("start year is after its end year"), reversed)
    Vector("since 2015", "all-years=1000-9999,", "All=1000-9999", "all=100-9999").foreach { v =>
      val malformed = overlayErrors(dir, "malformed.conf", s"""$windows = "$v"""")
      assertEquals(malformed.map(_.path), Vector(windows), v)
      assert(malformed.head.envVar.isEmpty, malformed) // file-only: no variable to name
    }
  }

  tempDir.test("spark windows: IDs and ranges are distinct, and years are four-digit") { dir =>
    val windows = "scholarchain.spark.windows"
    def only(name: String, value: String, expected: String): Unit =
      val errors = overlayErrors(dir, name, s"""$windows = "$value"""")
      assert(errors.nonEmpty && errors.forall(_.path == windows), s"$value: $errors")
      assert(errors.exists(_.message.contains(expected)), errors)
    only("dup-id.conf", "all-years=1000-9999,a=2000-2004,a=2005-2009", "window ID twice")
    only("dup-range.conf", "all-years=1000-9999,a=2000-2004,b=2000-2004", "year range twice")
    only("zero.conf", "all-years=0999-9999", "outside [1000, 9999]")
  }

  tempDir.test("the all-years window must exist and cover every dated window") { dir =>
    val missing = overlayErrors(dir, "missing.conf", "scholarchain.spark.allYearsWindowId = all")
    assertEquals(missing.map(_.path), Vector("scholarchain.spark.allYearsWindowId"))
    val outside = overlayErrors(
      dir,
      "outside.conf",
      """scholarchain.spark.windows = "all-years=1950-2026,early=1900-1960""""
    )
    assertEquals(outside.map(_.path), Vector("scholarchain.spark.windows"))
    assert(outside.head.message.contains("early is not inside the all-years window"), outside)
  }

  tempDir.test("dated windows must not overlap; adjacent windows are accepted") { dir =>
    val overlap = overlayErrors(
      dir,
      "overlap.conf",
      """scholarchain.spark.windows = "all-years=1000-9999,a=2000-2010,b=2010-2020""""
    )
    assertEquals(overlap.map(_.path), Vector("scholarchain.spark.windows"))
    assert(overlap.head.message.contains("a and b overlap"), overlap)
    val adjacent = overlayConfig(
      dir,
      "adjacent.conf",
      """scholarchain.spark.windows = "b=2010-2020, all-years=1000-9999, a=2000-2009""""
    )
    // Configured order is kept; datedWindows sorts by start year and leaves out all-years.
    assertEquals(adjacent.spark.windows.map(_.windowId), Vector("b", "all-years", "a"))
    assertEquals(adjacent.spark.datedWindows.map(_.windowId), Vector("a", "b"))
    assertEquals(adjacent.spark.allYearsWindow.window, TimeWindow(1000, 9999))
  }

  tempDir.test("thresholds outside [0, 1] or out of order are rejected without echoing the value") {
    dir =>
      val range = write(
        dir,
        "range.conf",
        s"$defaultsInclude\nscholarchain.entityResolution.acceptThreshold = 1.75\n"
      )
      val rangeErrors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> range.toString))
      assert(
        rangeErrors.exists(_.path == "scholarchain.entityResolution.acceptThreshold"),
        rangeErrors
      )
      assert(rangeErrors.forall(_.envVar.isEmpty), rangeErrors)
      assert(!rangeErrors.exists(_.message.contains("1.75")), rangeErrors)
      val order = write(
        dir,
        "order.conf",
        s"$defaultsInclude\nscholarchain.entityResolution.llmBandMin = 0.2\n"
      )
      val orderErrors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> order.toString))
      assert(orderErrors.exists(_.message.contains("rejectThreshold <= llmBandMin")), orderErrors)
      val wrongType = errorsFor(requiredEnv + ("SCHOLARCHAIN_NEPTUNE_PORT" -> "not-a-port"))
      assertEquals(wrongType.map(_.envVar), Vector(Some("SCHOLARCHAIN_NEPTUNE_PORT")))
  }

  tempDir.test("an unsupported configVersion is rejected, including the old config-v1 layout") {
    dir =>
      Vector(
        "config-v99",
        "config-v1",
        "config-v2",
        "config-v3",
        "config-v4",
        "config-v5",
        "config-v6",
        "config-v7"
      )
        .foreach { version =>
          val f = write(
            dir,
            s"$version.conf",
            s"""include file("${defaultsFile.toString.replace("\\", "\\\\")}")
             |scholarchain.configVersion = "$version"
             |""".stripMargin
          )
          val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))
          assertEquals(errors.map(_.path), Vector("scholarchain.configVersion"), version)
          assert(errors.head.message.contains("config-v8"), errors)
        }
  }

  tempDir.test("the process environment is never consulted, only the injected map") { dir =>
    // HOME is set in practically every process environment; it is absent from the map.
    val f = write(
      dir,
      "home.conf",
      s"""include file("${defaultsFile.toString.replace("\\", "\\\\")}")
                                       |scholarchain.application.environment = $${?HOME}
                                       |""".stripMargin
    )
    val errors = errorsFor(
      requiredEnv - "SCHOLARCHAIN_ENVIRONMENT" + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString)
    )
    assertEquals(errors.map(_.path), Vector("scholarchain.application.environment"))
  }

  test("the selected file must exist, and the error names SCHOLARCHAIN_CONFIG_FILE") {
    val errors =
      errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> "config/does-not-exist.conf"))
    assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_CONFIG_FILE")))
  }

  test("environment files, secrets directories, and non-.conf files are refused before reading") {
    Vector(".env", "config/.env.local", "secrets/app.conf", "config/scholarchain.json").foreach {
      selected =>
        val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> selected))
        assert(
          errors.size == 1 && errors.head.message.startsWith("Refusing"),
          s"$selected: $errors"
        )
    }
  }

  tempDir.test("includes of environment files and URL includes are refused") { dir =>
    val envInclude = write(dir, "a.conf", "include file(\".env\")\n")
    val e1 = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> envInclude.toString))
    assert(e1.exists(_.message.contains("environment files are never read")), e1)
    val urlInclude = write(dir, "b.conf", "include url(\"http://localhost/x.conf\")\n")
    val e2 = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> urlInclude.toString))
    assert(e2.exists(_.message.contains("URL includes are not allowed")), e2)
  }

  private def defaultsInclude: String =
    s"""include file("${defaultsFile.toString.replace("\\", "\\\\")}")"""

  /** Loads an overlay that includes the defaults plus `line`, and returns the single error. */
  private def singleIncludeError(dir: Path, name: String, line: String): String =
    val overlay = write(dir, name, s"$defaultsInclude\n$line\n")
    val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> overlay.toString))
    assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_CONFIG_FILE")), s"$line: $errors")
    errors.head.message

  tempDir.test("a quoted include with a URL scheme is refused before any network access") { dir =>
    val server = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress)
    val connections = new java.util.concurrent.atomic.AtomicInteger(0)
    val acceptor = new Thread(() =>
      try
        while true do
          val s = server.accept()
          connections.incrementAndGet()
          s.close()
      catch case _: java.io.IOException => ()
    )
    acceptor.setDaemon(true)
    acceptor.start()
    try
      Vector(
        "include \"http://127.0.0.1:9/x.conf\"",
        s"include \"http://127.0.0.1:${server.getLocalPort}/x.conf\"",
        s"include required(\"http://127.0.0.1:${server.getLocalPort}/x.conf\")",
        s"include file(\"http://127.0.0.1:${server.getLocalPort}/x.conf\")",
        "include \"file:/tmp/x.conf\"",
        "include \"jar:file:/tmp/x.jar!/x.conf\""
      ).zipWithIndex.foreach { (line, i) =>
        val message = singleIncludeError(dir, s"url-$i.conf", line)
        assert(message.contains("URL includes are not allowed"), s"$line: $message")
      }
    finally server.close()
    acceptor.join(5000)
    assertEquals(connections.get, 0, "the loader opened a network connection")
  }

  tempDir.test("include url(...) is refused") { dir =>
    val message = singleIncludeError(dir, "u.conf", "include url(\"http://127.0.0.1:9/x.conf\")")
    assert(message.contains("URL includes are not allowed"), message)
    val fileUrl = singleIncludeError(dir, "f.conf", "include url(\"file:/tmp/x.conf\")")
    assert(fileUrl.contains("URL includes are not allowed"), fileUrl)
  }

  tempDir.test("include classpath(...) is refused, even for a resource that exists") { dir =>
    assert(getClass.getClassLoader.getResource("scholarchain-include-probe.conf") != null)
    Vector(
      "include classpath(\"scholarchain-include-probe.conf\")",
      "include required(classpath(\"scholarchain-include-probe.conf\"))",
      "include classpath(\"x.conf\")"
    ).zipWithIndex.foreach { (line, i) =>
      val message = singleIncludeError(dir, s"cp-$i.conf", line)
      assert(message.contains("classpath includes are not allowed"), s"$line: $message")
    }
  }

  tempDir.test("an include of a missing file is refused, with no classpath fallback") { dir =>
    // The resource exists on the test classpath; Typesafe's default includer would load it.
    assert(getClass.getClassLoader.getResource("scholarchain-include-probe.conf") != null)
    Vector(
      "include \"scholarchain-include-probe.conf\"",
      "include required(\"scholarchain-include-probe.conf\")",
      "include file(\"scholarchain-include-probe.conf\")",
      "include \"/scholarchain-include-probe.conf\"",
      "include \"missing.conf\""
    ).zipWithIndex.foreach { (line, i) =>
      val message = singleIncludeError(dir, s"missing-$i.conf", line)
      assert(message.contains("does not exist"), s"$line: $message")
      assert(message.contains("no classpath or URL fallback"), s"$line: $message")
    }
  }

  tempDir.test("relative includes resolve against the including file, also when nested") { dir =>
    write(dir, "sub/deeper/leaf.conf", "scholarchain.retrieval.graphLimit = 77\n")
    write(
      dir,
      "sub/middle.conf",
      "include \"deeper/leaf.conf\"\nscholarchain.spark.graphPolicyVersion = graph-middle\n"
    )
    Vector("include \"sub/middle.conf\"", "include file(\"sub/middle.conf\")").zipWithIndex
      .foreach { (line, i) =>
        val overlay = write(dir, s"top-$i.conf", s"$defaultsInclude\n$line\n")
        val c = loaded(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> overlay.toString))
        assertEquals(c.spark.graphPolicyVersion, "graph-middle", line)
        assertEquals(c.retrieval.graphLimit, 77, line)
      }
  }

  tempDir.test("an include of a symlink to a non-.conf file is refused") { dir =>
    val target = write(dir, "real.properties", "scholarchain.graph.policyVersion = from-link\n")
    Files.createSymbolicLink(dir.resolve("link.conf"), target)
    val message = singleIncludeError(dir, "o.conf", "include \"link.conf\"")
    assert(message.contains("only HOCON .conf files are read"), message)
  }

  tempDir.test("an extensionless include fails, even when a sibling .properties file exists") {
    dir =>
      // Typesafe's default includer would try extra.conf, extra.json, and extra.properties.
      write(dir, "extra.properties", "scholarchain.graph.policyVersion = graph-from-properties\n")
      val overlay = write(
        dir,
        "overlay.conf",
        s"""include file("${defaultsFile.toString.replace("\\", "\\\\")}")
           |include "extra"
           |""".stripMargin
      )
      val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> overlay.toString))
      assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_CONFIG_FILE")), errors)
      val message = errors.head.message
      assert(message.contains("include 'extra'"), message)
      assert(message.contains("only HOCON .conf files are read"), message)
      assert(message.contains(".conf extension"), message)
  }

  tempDir.test("every include that does not name a .conf file fails") { dir =>
    write(dir, "extra.properties", "scholarchain.graph.policyVersion = graph-from-properties\n")
    write(dir, "extra.json", "{}\n")
    Vector(
      "include \"extra.properties\"",
      "include \"extra.json\"",
      "include file(\"extra\")",
      "include file(\"extra.properties\")",
      "include required(\"extra\")"
    ).zipWithIndex.foreach { (line, i) =>
      val overlay = write(dir, s"overlay-$i.conf", line + "\n")
      val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> overlay.toString))
      assert(
        errors.size == 1 && errors.head.message.contains("only HOCON .conf files are read"),
        s"$line: $errors"
      )
    }
  }

  test("an empty environment value for a setting with a file default falls back to the default") {
    Vector("", "   ").foreach { blank =>
      val env = requiredEnv ++ Map(
        "SCHOLARCHAIN_NEPTUNE_PORT" -> blank,
        "SCHOLARCHAIN_ER_MAX_BLOCK_SIZE" -> blank,
        "SCHOLARCHAIN_SPARK_PARTITIONS" -> blank,
        "SCHOLARCHAIN_SPARK_OUTPUT_ROOT" -> blank
      )
      val c = loaded(env)
      assertEquals(c.storage.neptune.port, 8182)
      assertEquals(c.entityResolution.blocking.maxBlockSize, 200)
      assertEquals(c.spark.partitions, 16)
      assertEquals(c.spark.outputRoot, "target/graph")
      // The file's own ${?VAR} substitutions treat a blank value as missing too.
      val fileOnly = ConfigLoader
        .loadWith(env, repoRoot, applyEnvironmentOverrides = false)
        .fold(es => fail(es.map(_.message).mkString("\n")), identity)
      assertEquals(fileOnly.storage.neptune.port, 8182)
    }
  }

  test("an empty environment value for a required setting reports it as missing") {
    val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_ENVIRONMENT" -> ""))
    assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_ENVIRONMENT")))
    assert(errors.head.message.contains("is missing (required)"), errors)
  }

  // ---- Phase 4: entity-resolution blocking and batch pipeline parameters (config-v2) ----

  private val phase4Keys: Vector[ConfigKey] = Vector(
    ConfigKeys.ErMaxBlockSize,
    ConfigKeys.ErMaxSplitInputSize,
    ConfigKeys.ErResearcherFallbackOrder,
    ConfigKeys.ErWorkFallbackOrder,
    ConfigKeys.ErTitlePrefixTokens,
    ConfigKeys.ErMaxCoauthorSegments,
    ConfigKeys.GiantTeamThreshold,
    ConfigKeys.MaxPairExpansionPerWork,
    ConfigKeys.DefaultReducers,
    ConfigKeys.ReducerOverrides,
    ConfigKeys.IntermediateCompressionCodec,
    ConfigKeys.DblpRecordTypes,
    ConfigKeys.DblpMaxRecordBytes,
    ConfigKeys.LocalInputRoot,
    ConfigKeys.LocalOutputRoot,
    ConfigKeys.LocalMaxTasks
  )

  /** Asserts that `env` fails with errors only for `envVar`, and returns the messages. */
  private def onlyErrorsFor(envVar: String, env: Map[String, String]): Vector[String] =
    val errors = errorsFor(env)
    assertEquals(errors.map(_.envVar).distinct, Vector(Some(envVar)), errors)
    errors.map(_.message)

  test("blocking and pipeline defaults load from config/scholarchain.conf") {
    val c = loaded(requiredEnv)
    assertEquals(
      c.entityResolution.blocking,
      BlockingConfig(
        200,
        20000,
        Vector("RESEARCHER_COAUTHOR", "RESEARCHER_AFFILIATION"),
        Vector("WORK_FULL_TITLE", "WORK_VENUE"),
        4,
        8
      )
    )
    assertEquals(
      c.pipeline,
      PipelineConfig(
        100,
        499500L,
        ReducerConfig(4, Map.empty),
        CompressionCodecName.SNAPPY,
        Vector("article", "inproceedings", "incollection", "book", "phdthesis", "mastersthesis"),
        16 * 1024 * 1024,
        LocalPipelineConfig("datasets", "target/scholarchain-local", 2)
      )
    )
    assertEquals(c.pipeline.dblpMaxRecordBytes, 16777216, "16 MiB (ruling 7)")
    assertEquals(c.pipeline.local.maxTasks, 2, "ruling 4")
    assert(c.pipeline.local.outputRoot.startsWith("target/"))
    assertEquals(c.pipeline.reducers.forJob("blocking"), 4)
  }

  test("every Phase 4 key has an environment variable, and environment values override") {
    phase4Keys.foreach(k => assert(k.envVar.isDefined, k))
    assert(phase4Keys.forall(ConfigKeys.all.contains))
    val c = loaded(fullEnv)
    assertEquals(c.entityResolution.blocking, fullExpected.entityResolution.blocking)
    assertEquals(c.pipeline, fullExpected.pipeline)
    assertEquals(c.pipeline.reducers.forJob("pairs"), 16)
    assertEquals(c.pipeline.reducers.forJob("extract"), 2)
  }

  test("an empty fallback order is written NONE in the environment, or empty in a file") {
    val viaEnv = loaded(requiredEnv + ("SCHOLARCHAIN_ER_RESEARCHER_FALLBACK_ORDER" -> " NONE "))
    assertEquals(viaEnv.entityResolution.blocking.researcherFallbackOrder, Vector.empty)
    // A blank environment value counts as unset: the file default applies.
    val blank = loaded(requiredEnv + ("SCHOLARCHAIN_ER_WORK_FALLBACK_ORDER" -> "  "))
    assertEquals(
      blank.entityResolution.blocking.workFallbackOrder,
      Vector("WORK_FULL_TITLE", "WORK_VENUE")
    )
  }

  tempDir.test("an empty fallback order and empty reducer overrides load from a file") { dir =>
    val f = write(
      dir,
      "empty.conf",
      s"""$defaultsInclude
         |scholarchain.entityResolution.blocking.workFallbackOrder = ""
         |scholarchain.pipeline.reducers.overrides = ""
         |""".stripMargin
    )
    val c = loaded(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))
    assertEquals(c.entityResolution.blocking.workFallbackOrder, Vector.empty)
    assertEquals(c.pipeline.reducers.overrides, Map.empty)
  }

  test("out-of-range blocking values are rejected and name their variable") {
    Vector(
      "SCHOLARCHAIN_ER_MAX_BLOCK_SIZE" -> "1",
      "SCHOLARCHAIN_ER_MAX_BLOCK_SIZE" -> "100001",
      "SCHOLARCHAIN_ER_MAX_SPLIT_INPUT_SIZE" -> "199", // below maxBlockSize (200)
      "SCHOLARCHAIN_ER_MAX_SPLIT_INPUT_SIZE" -> "10000001",
      "SCHOLARCHAIN_ER_TITLE_PREFIX_TOKENS" -> "0",
      "SCHOLARCHAIN_ER_TITLE_PREFIX_TOKENS" -> "21",
      "SCHOLARCHAIN_ER_MAX_COAUTHOR_SEGMENTS" -> "0",
      "SCHOLARCHAIN_ER_MAX_COAUTHOR_SEGMENTS" -> "65",
      "SCHOLARCHAIN_ER_MAX_BLOCK_SIZE" -> "many"
    ).foreach { (name, value) =>
      val messages = onlyErrorsFor(name, requiredEnv + (name -> value))
      assert(messages.forall(_.contains(s"Set environment variable $name")), messages)
      // Short values ("1", "21") occur inside range text; check only distinctive values.
      if value.length >= 3 then
        assert(!messages.exists(_.contains(value)), s"$name echoed its value: $messages")
    }
    // Boundaries are accepted.
    val edge = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_ER_MAX_BLOCK_SIZE" -> "100000",
        "SCHOLARCHAIN_ER_MAX_SPLIT_INPUT_SIZE" -> "100000",
        "SCHOLARCHAIN_ER_TITLE_PREFIX_TOKENS" -> "20",
        "SCHOLARCHAIN_ER_MAX_COAUTHOR_SEGMENTS" -> "1"
      )
    )
    assertEquals(edge.entityResolution.blocking.maxSplitInputSize, 100000)
  }

  test("malformed or duplicated fallback orders are rejected") {
    Vector(
      "RESEARCHER_COAUTHOR,RESEARCHER_COAUTHOR",
      "researcher_coauthor",
      "RESEARCHER_COAUTHOR,,RESEARCHER_AFFILIATION",
      "NONE,RESEARCHER_COAUTHOR",
      "RESEARCHER COAUTHOR",
      "RESEARCHER_COAUTHOR,"
    ).foreach { value =>
      val name = "SCHOLARCHAIN_ER_RESEARCHER_FALLBACK_ORDER"
      val messages = onlyErrorsFor(name, requiredEnv + (name -> value))
      assertEquals(messages.size, 1, s"$value: $messages")
    }
  }

  tempDir.test("an entity-resolution policy version that is not a version token is rejected") {
    dir =>
      Vector("ER V1", "Er-v1", "-er").zipWithIndex.foreach { (value, i) =>
        val f = write(
          dir,
          s"pv-$i.conf",
          s"""$defaultsInclude
             |scholarchain.entityResolution.policyVersion = "$value"
             |""".stripMargin
        )
        val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))
        assertEquals(
          errors.map(_.path),
          Vector("scholarchain.entityResolution.policyVersion"),
          value
        )
        assert(errors.head.message.contains("no environment variable overrides it"), errors)
      }
  }

  test("out-of-range pipeline values are rejected and name their variable") {
    Vector(
      "SCHOLARCHAIN_PIPELINE_GIANT_TEAM_THRESHOLD" -> "1",
      "SCHOLARCHAIN_PIPELINE_GIANT_TEAM_THRESHOLD" -> "100001",
      "SCHOLARCHAIN_PIPELINE_MAX_PAIR_EXPANSION_PER_WORK" -> "0",
      "SCHOLARCHAIN_PIPELINE_MAX_PAIR_EXPANSION_PER_WORK" -> "1000000000001",
      // Below 100 * 99 / 2 = 4950: a work that is not an oversize team could not expand fully.
      "SCHOLARCHAIN_PIPELINE_MAX_PAIR_EXPANSION_PER_WORK" -> "4949",
      "SCHOLARCHAIN_PIPELINE_DEFAULT_REDUCERS" -> "0",
      "SCHOLARCHAIN_PIPELINE_DEFAULT_REDUCERS" -> "10001",
      "SCHOLARCHAIN_PIPELINE_INTERMEDIATE_CODEC" -> "none",
      "SCHOLARCHAIN_PIPELINE_INTERMEDIATE_CODEC" -> "Snappy",
      "SCHOLARCHAIN_PIPELINE_INTERMEDIATE_CODEC" -> "zstd"
    ).foreach { (name, value) =>
      val messages = onlyErrorsFor(name, requiredEnv + (name -> value))
      assert(messages.forall(_.contains(s"Set environment variable $name")), messages)
    }
    val exact = loaded(
      requiredEnv + ("SCHOLARCHAIN_PIPELINE_MAX_PAIR_EXPANSION_PER_WORK" -> "4950")
    )
    assertEquals(exact.pipeline.maxPairExpansionPerWork, 4950L)
    Vector("deflate", "gzip", "bzip2", "snappy").foreach { codec =>
      val c = loaded(requiredEnv + ("SCHOLARCHAIN_PIPELINE_INTERMEDIATE_CODEC" -> codec))
      assertEquals(c.pipeline.intermediateCompressionCodec.configName, codec)
    }
  }

  test("raising the giant-team threshold also requires a larger pair expansion bound") {
    val name = "SCHOLARCHAIN_PIPELINE_MAX_PAIR_EXPANSION_PER_WORK"
    // 1001 * 1000 / 2 = 500500 > default 499500
    val messages =
      onlyErrorsFor(name, requiredEnv + ("SCHOLARCHAIN_PIPELINE_GIANT_TEAM_THRESHOLD" -> "1001"))
    assert(messages.exists(_.contains("giantTeamThreshold * (giantTeamThreshold - 1) / 2")))
  }

  test("malformed, duplicated, or out-of-range reducer overrides are rejected") {
    val name = "SCHOLARCHAIN_PIPELINE_REDUCER_OVERRIDES"
    Vector(
      "blocking",
      "blocking=",
      "blocking=8,",
      "Blocking=8",
      "blocking=8,blocking=9",
      "blocking=0",
      "blocking=10001",
      "blocking=-1",
      "a b=3"
    ).foreach { value =>
      val messages = onlyErrorsFor(name, requiredEnv + (name -> value))
      assertEquals(messages.size, 1, s"$value: $messages")
    }
  }

  test("DBLP record types must be distinct DTD top-level elements, at least one") {
    val name = "SCHOLARCHAIN_PIPELINE_DBLP_RECORD_TYPES"
    Vector("article,article", "article,thesis", "Article", "article,,book", ",", "article,")
      .foreach { value =>
        onlyErrorsFor(name, requiredEnv + (name -> value))
      }
    val all = loaded(requiredEnv + (name -> ConfigRanges.DblpTopLevelElements.mkString(",")))
    assertEquals(all.pipeline.dblpRecordTypes, ConfigRanges.DblpTopLevelElements)
  }

  test("every DBLP top-level element in ConfigRanges appears in the committed DTD") {
    val dtd = new String(
      Files.readAllBytes(repoRoot.resolve("datasets/samples/dblp/dblp.dtd")),
      StandardCharsets.UTF_8
    )
    val model = raw"<!ELEMENT\s+dblp\s+\(([^)]*)\)".r
      .findFirstMatchIn(dtd)
      .map(_.group(1).split('|').map(_.trim).toVector)
      .getOrElse(fail("<!ELEMENT dblp (...)> not found in dblp.dtd"))
    assertEquals(model, ConfigRanges.DblpTopLevelElements)
  }

  test("the DBLP per-record byte limit is in [1 KiB, 1 GiB] and names its variable (ruling 7)") {
    val name = "SCHOLARCHAIN_PIPELINE_DBLP_MAX_RECORD_BYTES"
    assertEquals(ConfigKeys.DblpMaxRecordBytes.path, "scholarchain.pipeline.dblp.maxRecordBytes")
    assertEquals(ConfigKeys.DblpMaxRecordBytes.envVar, Some(name))
    Vector("1023", "0", "-1", "1073741825", "2147483648", "16MiB", "lots").foreach { value =>
      val messages = onlyErrorsFor(name, requiredEnv + (name -> value))
      assert(messages.forall(_.contains(s"Set environment variable $name")), s"$value: $messages")
      if value.length >= 3 && value != "1023" then
        assert(!messages.exists(_.contains(value)), s"$name echoed its value: $messages")
    }
    Vector("1024" -> 1024, "1073741824" -> 1073741824, "33554432" -> 33554432).foreach {
      (value, expected) =>
        assertEquals(loaded(requiredEnv + (name -> value)).pipeline.dblpMaxRecordBytes, expected)
    }
    // A blank value counts as unset: the 16 MiB file default applies.
    assertEquals(loaded(requiredEnv + (name -> " ")).pipeline.dblpMaxRecordBytes, 16777216)
  }

  test("the local-runner task maximum is in [1, 256] and names its variable (ruling 4)") {
    val name = "SCHOLARCHAIN_PIPELINE_LOCAL_MAX_TASKS"
    assertEquals(ConfigKeys.LocalMaxTasks.path, "scholarchain.pipeline.local.maxTasks")
    assertEquals(ConfigKeys.LocalMaxTasks.envVar, Some(name))
    Vector("0", "-1", "257", "two").foreach { value =>
      val messages = onlyErrorsFor(name, requiredEnv + (name -> value))
      assert(messages.forall(_.contains(s"Set environment variable $name")), s"$value: $messages")
    }
    Vector("1" -> 1, "256" -> 256, "8" -> 8).foreach { (value, expected) =>
      assertEquals(loaded(requiredEnv + (name -> value)).pipeline.local.maxTasks, expected)
    }
    assertEquals(loaded(requiredEnv + (name -> "")).pipeline.local.maxTasks, 2)
  }

  test("the local output root must not equal, lie inside, or contain the input root") {
    val name = "SCHOLARCHAIN_PIPELINE_LOCAL_OUTPUT_ROOT"
    Vector("datasets", "datasets/out", "./datasets/../datasets/x", ".", repoRoot.toString)
      .foreach { value =>
        val messages = onlyErrorsFor(name, requiredEnv + (name -> value))
        assert(messages.exists(_.contains("must not equal, lie inside, or contain")), messages)
      }
    val ok = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_PIPELINE_LOCAL_INPUT_ROOT" -> "datasets/samples",
        name -> "target/x"
      )
    )
    assertEquals(ok.pipeline.local, LocalPipelineConfig("datasets/samples", "target/x", 2))
    // A sibling whose name merely starts with the input root's name is not inside it.
    assertEquals(
      loaded(requiredEnv + (name -> "datasets-out")).pipeline.local.outputRoot,
      "datasets-out"
    )
  }

  tempDir.test("a missing Phase 4 value fails and names its environment variable") { dir =>
    val nulls = phase4Keys.map(k => s"${k.path} = null").mkString("\n")
    val f = write(dir, "nulls.conf", s"$defaultsInclude\n$nulls\n")
    val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))
    assertEquals(errors.map(_.envVar), phase4Keys.map(_.envVar))
    errors.zip(phase4Keys).foreach { (e, k) =>
      assert(e.message.contains("is missing (required)"), e)
      assert(e.message.contains(s"Set environment variable ${k.envVar.get}"), e)
      assert(e.message.contains(k.path), e)
    }
    // Each variable alone repairs its key.
    val repaired = loaded(
      requiredEnv ++ fullEnv.filter((n, _) => phase4Keys.flatMap(_.envVar).contains(n)) +
        ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString)
    )
    assertEquals(repaired.pipeline, fullExpected.pipeline)
  }

  test("config/local-placeholders.conf loads without any secret or real value") {
    val env = Map("SCHOLARCHAIN_CONFIG_FILE" -> "config/local-placeholders.conf")
    val c = loaded(env)
    val envSpecific = Vector(c.application.environment) ++ c.llm.model ++
      c.llm.bedrockModelId ++ c.secrets.apiAuthSecretId
    envSpecific.foreach(v => assert(v.startsWith("PLACEHOLDER_"), v))
    assertEquals(envSpecific.size, 4)
    // Storage live targets are environment-only (config-v5): the placeholder file sets none, so
    // live adapters refuse to start and local runs use fakes. Table names have no placeholder.
    assertEquals(c.storage.targets, StorageTargets(None, None, None, None, None, None, None, None))
    assertEquals(
      c.storage.dynamodb.tables,
      DynamoDbTables(None, None, None, None, None, None, None)
    )
    LiveStore.values.foreach(s => assert(c.storage.liveCheck(s).isLeft, s.toString))
    // Queue names are environment-only too (config-v8), and the emulator profile is inactive.
    assertEquals((c.jobs.queueName, c.jobs.deadLetterQueueName), (None, None))
    assert(c.jobs.liveCheck(c.storage.targets.region).isLeft)
    assert(!c.emulator.active)
    // Environment variables still win over placeholders, and supply the environment-only targets.
    assertEquals(
      loaded(env + ("SCHOLARCHAIN_ENVIRONMENT" -> "real-from-shell")).application.environment,
      "real-from-shell"
    )
    assertEquals(
      loaded(env + ("SCHOLARCHAIN_RAW_BUCKET" -> "real-from-shell")).storage.targets.rawBucket,
      Some("real-from-shell")
    )
    // The placeholder file inherits the pinned LLM settings from scholarchain.conf.
    assertEquals(c.entityResolution.llm, defaultLlm)
  }

  // ---- Phase 5 (config-v3): file-only scoring policy (M1) -----------------------------------

  private val scoringKeys: Vector[ConfigKey] = Vector(
    ConfigKeys.ErPolicyVersion,
    ConfigKeys.ErAcceptThreshold,
    ConfigKeys.ErRejectThreshold,
    ConfigKeys.ErLlmBandMin,
    ConfigKeys.ErLlmBandMax
  )

  test("the scoring policy and every LLM key are file-only (no environment variable)") {
    scoringKeys.foreach(k => assertEquals(k.envVar, None, k.path))
    ConfigKeys.all
      .filter(_.path.startsWith("scholarchain.entityResolution.llm."))
      .foreach(k => assertEquals(k.envVar, None, k.path))
    assertEquals(ConfigKeys.RetiredEnvVars.values.toSet, scoringKeys.toSet)
    ConfigKeys.RetiredEnvVars.keys.foreach { n =>
      assert(!ConfigKeys.environmentVariables.contains(n), n)
    }
    // The defaults file declares no ${?SCHOLARCHAIN_ER_*} substitution for these keys.
    val text = new String(Files.readAllBytes(defaultsFile), StandardCharsets.UTF_8)
    ConfigKeys.RetiredEnvVars.keys.foreach(n => assert(!text.contains(n), n))
  }

  test("each retired scoring-policy variable is rejected with an actionable error") {
    ConfigKeys.RetiredEnvVars.foreach { (name, key) =>
      val errors = errorsFor(requiredEnv + (name -> "0.4242"))
      assertEquals(errors.map(_.envVar), Vector(Some(name)), name)
      assertEquals(errors.map(_.path), Vector(key.path), name)
      assert(errors.head.message.contains(s"Unset $name"), errors)
      assert(!errors.head.message.contains("0.4242"), errors)
    }
  }

  test("all rejected variables are reported together, even blank ones, before the file is read") {
    val env = requiredEnv ++ Map(
      "SCHOLARCHAIN_ER_POLICY_VERSION" -> "er-v9",
      "SCHOLARCHAIN_ER_LLM_BAND_MAX" -> "",
      "SCHOLARCHAIN_ER_REJECT_THRESHOLD" -> "  ",
      // The selected file does not exist; the rejection is reported instead of that error.
      "SCHOLARCHAIN_CONFIG_FILE" -> "config/does-not-exist.conf"
    )
    val errors = errorsFor(env)
    assertEquals(
      errors.flatMap(_.envVar),
      Vector(
        "SCHOLARCHAIN_ER_LLM_BAND_MAX",
        "SCHOLARCHAIN_ER_POLICY_VERSION",
        "SCHOLARCHAIN_ER_REJECT_THRESHOLD"
      )
    )
  }

  test("an undeclared SCHOLARCHAIN_ER_* variable (an LLM override attempt) is rejected") {
    Vector(
      "SCHOLARCHAIN_ER_LLM_ENDPOINT",
      "SCHOLARCHAIN_ER_LLM_MODEL_DIGEST",
      "SCHOLARCHAIN_ER_THRESHOLD"
    ).foreach { name =>
      val errors = errorsFor(requiredEnv + (name -> "http://203.0.113.7:11434"))
      assertEquals(errors.map(_.envVar), Vector(Some(name)), name)
      assert(errors.head.message.contains(s"Unset $name"), errors)
      assert(errors.head.message.contains("file-only"), errors)
      assert(!errors.head.message.contains("203.0.113.7"), errors)
    }
  }

  test("the rejection also applies when only the file's own substitutions are used") {
    val errors = ConfigLoader
      .loadWith(
        requiredEnv + ("SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "0.95"),
        repoRoot,
        applyEnvironmentOverrides = false
      )
      .fold(identity, c => fail(s"expected errors, loaded $c"))
    assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_ER_ACCEPT_THRESHOLD")))
  }

  tempDir.test("a file that re-declares ${?SCHOLARCHAIN_ER_*} cannot bring an override back") {
    dir =>
      val f = write(
        dir,
        "sneaky.conf",
        s"""$defaultsInclude
           |scholarchain.entityResolution.acceptThreshold = $${?SCHOLARCHAIN_ER_ACCEPT_THRESHOLD}
           |""".stripMargin
      )
      val selected = requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString)
      // Unset: the file default stays.
      assertEquals(loaded(selected).entityResolution.acceptThreshold, 0.93)
      // Set: refused.
      val errors = errorsFor(selected + ("SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "0.5"))
      assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_ER_ACCEPT_THRESHOLD")))
  }

  test("models.adjudicationModel is removed; entityResolution.llm.model is the single source") {
    assert(!ConfigKeys.all.exists(_.path == "scholarchain.models.adjudicationModel"))
    assert(!ConfigKeys.environmentVariables.contains("SCHOLARCHAIN_ADJUDICATION_MODEL_ID"))
    assertEquals(
      ConfigKeys.RemovedEnvVars("SCHOLARCHAIN_ADJUDICATION_MODEL_ID"),
      ConfigKeys.LlmModel
    )
    assertEquals(loaded(requiredEnv).entityResolution.llm.model, "qwen2.5:3b")
  }

  test("a set SCHOLARCHAIN_ADJUDICATION_MODEL_ID is rejected, not silently ignored") {
    Vector("llama3:8b", "", " ").foreach { value =>
      val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_ADJUDICATION_MODEL_ID" -> value))
      assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_ADJUDICATION_MODEL_ID")), value)
      assertEquals(errors.head.path, "scholarchain.entityResolution.llm.model")
      assert(errors.head.message.contains("Unset SCHOLARCHAIN_ADJUDICATION_MODEL_ID"), errors)
      assert(errors.head.message.contains("entityResolution.llm.model"), errors)
      assert(value.trim.isEmpty || !errors.head.message.contains(value), errors)
    }
  }

  tempDir.test("a file that still sets models.adjudicationModel is rejected") { dir =>
    val f = write(
      dir,
      "old-model.conf",
      s"""$defaultsInclude
         |scholarchain.models.adjudicationModel = "llama3:8b"
         |""".stripMargin
    )
    val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))
    assertEquals(errors.map(_.path), Vector("scholarchain.models.adjudicationModel"))
    assert(errors.head.message.contains("entityResolution.llm.model"), errors)
    assert(!errors.head.message.contains("llama3:8b"), errors)
  }

  tempDir.test("the scoring policy still changes through the versioned file") { dir =>
    val f = write(
      dir,
      "policy.conf",
      s"""$defaultsInclude
         |scholarchain.entityResolution {
         |  policyVersion = "er-v2"
         |  acceptThreshold = 0.9
         |  rejectThreshold = 0.2
         |  llmBandMin = 0.5
         |  llmBandMax = 0.8
         |}
         |""".stripMargin
    )
    val er = loaded(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString)).entityResolution
    assertEquals((er.policyVersion, er.acceptThreshold, er.rejectThreshold), ("er-v2", 0.9, 0.2))
    assertEquals((er.llmBandMin, er.llmBandMax), (0.5, 0.8))
  }

  // ---- Phase 5: integer keys reject fractions (D2) -----------------------------------------

  test("integer keys reject fractional and exponent values instead of truncating (D2)") {
    val intVars = Vector(
      "SCHOLARCHAIN_PIPELINE_LOCAL_MAX_TASKS",
      "SCHOLARCHAIN_NEPTUNE_PORT",
      "SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS",
      "SCHOLARCHAIN_ER_MAX_BLOCK_SIZE",
      "SCHOLARCHAIN_PIPELINE_DEFAULT_REDUCERS",
      "SCHOLARCHAIN_PIPELINE_DBLP_MAX_RECORD_BYTES",
      "SCHOLARCHAIN_RETRIEVAL_VECTOR_LIMIT",
      "SCHOLARCHAIN_SPARK_BENCHMARK_SEED",
      "SCHOLARCHAIN_SPARK_PARTITIONS",
      "SCHOLARCHAIN_SPARK_PATH_MAX_DEPTH",
      "SCHOLARCHAIN_PIPELINE_MAX_PAIR_EXPANSION_PER_WORK"
    )
    intVars.foreach { name =>
      Vector("1.5", "2.0", "1e3", "100000.9").foreach { value =>
        val errors = errorsFor(requiredEnv + (name -> value))
        assert(errors.exists(_.envVar.contains(name)), s"$name=$value: $errors")
        assert(
          errors.exists(_.message.contains("whole number written without a fraction")),
          s"$name=$value: $errors"
        )
      }
    }
    // The reviewer's failure input: 1.5 used to load as 1.
    val messages = onlyErrorsFor(
      "SCHOLARCHAIN_PIPELINE_LOCAL_MAX_TASKS",
      requiredEnv + ("SCHOLARCHAIN_PIPELINE_LOCAL_MAX_TASKS" -> "1.5")
    )
    assertEquals(messages.size, 1, messages)
    // The split-input bound (checked against maxBlockSize) is an integer key too.
    assert(
      errorsFor(requiredEnv + ("SCHOLARCHAIN_ER_MAX_SPLIT_INPUT_SIZE" -> "20000.5"))
        .exists(_.message.contains("whole number"))
    )
    // Whole numbers still load, including negative seeds.
    assertEquals(
      loaded(requiredEnv + ("SCHOLARCHAIN_SPARK_BENCHMARK_SEED" -> "-7")).spark.benchmark.seed,
      -7L
    )
    assertEquals(
      loaded(
        requiredEnv + ("SCHOLARCHAIN_PIPELINE_LOCAL_MAX_TASKS" -> "3")
      ).pipeline.local.maxTasks,
      3
    )
  }

  tempDir.test("integer keys written as fractions in a file are rejected too (D2)") { dir =>
    Vector(
      "scholarchain.spark.representativeWorkCap = 5.5",
      "scholarchain.spark.maxMergeClusterSize = 25.0",
      "scholarchain.entityResolution.llm.numCtx = 2048.0",
      "scholarchain.entityResolution.llm.maxAdjudicationsPerRun = 1e2"
    ).zipWithIndex.foreach { (line, i) =>
      val f = write(dir, s"frac-$i.conf", s"$defaultsInclude\n$line\n")
      val errors = load(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))
        .fold(identity, c => fail(s"$line: loaded without errors"))
      assertEquals(errors.size, 1, s"$line: $errors")
      assert(errors.head.message.contains("whole number"), s"$line: $errors")
    }
  }

  test("an integer key beyond the 32-bit range is rejected, not wrapped") {
    val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_NEPTUNE_PORT" -> "4294967297"))
    assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_NEPTUNE_PORT")))
    val split = errorsFor(requiredEnv + ("SCHOLARCHAIN_ER_MAX_SPLIT_INPUT_SIZE" -> "4294967497"))
    assert(split.exists(_.message.contains("32-bit")), split)
  }

  // ---- Phase 5: LLM adjudication keys -------------------------------------------------------

  test("LLM adjudication defaults load from config/scholarchain.conf with the Session B pins") {
    val llm = loaded(requiredEnv).entityResolution.llm
    assertEquals(llm, defaultLlm)
    assertEquals(llm.model, "qwen2.5:3b")
    assertEquals(llm.modelDigest.length, 64)
  }

  /** Loads the defaults plus `lines` (HOCON assignments) and returns the errors. */
  private def overlayErrors(dir: Path, name: String, lines: String*): Vector[ConfigError] =
    val f = write(dir, name, (defaultsInclude +: lines).mkString("", "\n", "\n"))
    errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))

  private def overlayLoaded(dir: Path, name: String, lines: String*): LlmAdjudicationConfig =
    val f = write(dir, name, (defaultsInclude +: lines).mkString("", "\n", "\n"))
    loaded(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString)).entityResolution.llm

  private val EndpointPath = "scholarchain.entityResolution.llm.endpoint"

  tempDir.test("the LLM endpoint must name a loopback host literally") { dir =>
    Vector(
      "http://203.0.113.7:11434",
      "http://example.com:11434",
      "http://127.0.0.2:11434",
      "http://127.1:11434",
      "http://0x7f000001:11434",
      "http://2130706433:11434",
      "http://0.0.0.0:11434",
      "http://[::ffff:127.0.0.1]:11434",
      "http://[0:0:0:0:0:0:0:1]:11434",
      "http://127.0.0.1.nip.io:11434",
      "http://localhost.:11434",
      "http://localhost.example.com:11434",
      "http://127.0.0.1@example.com:11434",
      "http://user:pw@127.0.0.1:11434",
      "ftp://127.0.0.1:11434",
      "file:///tmp/x",
      "127.0.0.1:11434",
      "localhost:11434",
      "http://127.0.0.1:11434/api",
      "http://127.0.0.1:11434/?x=1",
      "http://127.0.0.1:11434/#f",
      "http://127.0.0.1:0",
      "http://127.0.0.1:65536",
      "http://127.0.0.1 :11434",
      "http://l\u043ecalhost:11434",
      "not a url",
      "http://"
    ).zipWithIndex.foreach { (url, i) =>
      val errors = overlayErrors(dir, s"ep-$i.conf", s"$EndpointPath = \"$url\"")
      assertEquals(errors.map(_.path), Vector(EndpointPath), s"$url: $errors")
      assert(errors.head.message.contains("no environment variable overrides it"), errors)
    }
    val missing = overlayErrors(dir, "ep-null.conf", s"$EndpointPath = null")
    assertEquals(missing.map(_.path), Vector(EndpointPath))
  }

  tempDir.test("the LLM endpoint accepts 127.0.0.1, [::1], and localhost") { dir =>
    Vector(
      "http://127.0.0.1:11434",
      "http://127.0.0.1:11434/",
      "http://[::1]:11434",
      "http://localhost:11434",
      "http://LOCALHOST:11434",
      "https://localhost",
      "http://127.0.0.1"
    ).zipWithIndex.foreach { (url, i) =>
      assertEquals(overlayLoaded(dir, s"ok-$i.conf", s"$EndpointPath = \"$url\"").endpoint, url)
    }
  }

  tempDir.test("LLM model name and digest are validated") { dir =>
    val digestPath = "scholarchain.entityResolution.llm.modelDigest"
    Vector(
      "357C53FB659C5076DE1D65CCB0B397446227B71A42BE9D1603D46168015C9E4B",
      "357c53fb",
      "sha256:357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b",
      "357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4bb",
      "zz7c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b"
    ).zipWithIndex.foreach { (d, i) =>
      val errors = overlayErrors(dir, s"dg-$i.conf", s"$digestPath = \"$d\"")
      assertEquals(errors.map(_.path), Vector(digestPath), d)
    }
    val modelPath = "scholarchain.entityResolution.llm.model"
    Vector("qwen 2.5", "", ":3b", "qwen2.5;rm").zipWithIndex.foreach { (m, i) =>
      val errors = overlayErrors(dir, s"md-$i.conf", s"$modelPath = \"$m\"")
      assertEquals(errors.map(_.path), Vector(modelPath), m)
    }
  }

  tempDir.test("LLM numeric keys are range-checked at their bounds") { dir =>
    val p = "scholarchain.entityResolution.llm"
    Vector(
      s"$p.numCtx = 255",
      s"$p.numCtx = 32769",
      s"$p.numPredict = 0",
      s"$p.numPredict = 4097",
      s"$p.temperature = -0.1",
      s"$p.temperature = 2.01",
      s"$p.seed = -1",
      s"$p.seed = 2147483648",
      s"$p.requestTimeoutMs = 999",
      s"$p.requestTimeoutMs = 600001",
      s"$p.maxAdjudicationsPerRun = -1",
      s"$p.maxAdjudicationsPerRun = 10001",
      s"$p.promptFieldTokenBudget = 0",
      s"$p.promptFieldTokenBudget = 4097",
      s"$p.temperature = \"warm\""
    ).zipWithIndex.foreach { (line, i) =>
      val errors = overlayErrors(dir, s"num-$i.conf", line)
      assertEquals(errors.size, 1, s"$line: $errors")
      assertEquals(errors.head.path, line.takeWhile(_ != ' '), s"$line: $errors")
    }
    val edges = overlayLoaded(
      dir,
      "edges.conf",
      s"$p.numCtx = 32768",
      s"$p.numPredict = 4096",
      s"$p.temperature = 2",
      s"$p.seed = 2147483647",
      s"$p.requestTimeoutMs = 1000",
      s"$p.maxAdjudicationsPerRun = 0",
      s"$p.promptFieldTokenBudget = 4096"
    )
    assertEquals(
      (edges.numCtx, edges.numPredict, edges.temperature, edges.seed),
      (32768, 4096, 2.0, Int.MaxValue)
    )
    assertEquals(
      (edges.requestTimeoutMs, edges.maxAdjudicationsPerRun, edges.promptFieldTokenBudget),
      (1000, 0, 4096)
    )
  }

  tempDir.test("the per-field prompt budget must be below numCtx") { dir =>
    val p = "scholarchain.entityResolution.llm"
    val errors =
      overlayErrors(dir, "budget.conf", s"$p.numCtx = 512", s"$p.promptFieldTokenBudget = 512")
    assertEquals(errors.map(_.path), Vector(s"$p.promptFieldTokenBudget"))
    assert(errors.head.message.contains("below numCtx"), errors)
    assertEquals(
      overlayLoaded(
        dir,
        "budget-ok.conf",
        s"$p.numCtx = 512",
        s"$p.promptFieldTokenBudget = 511"
      ).promptFieldTokenBudget,
      511
    )
  }

  tempDir.test("the cache directory is relative, has no '..', and avoids secret and gold paths") {
    dir =>
      val p = "scholarchain.entityResolution.llm.cacheDir"
      Vector(
        "/tmp/cache",
        "../cache",
        "evaluation/../../cache",
        "evaluation/entity-resolution/gold-labels.csv",
        "evaluation/entity-resolution/gold-labels",
        "secrets/cache",
        ".env/cache",
        " evaluation/cache",
        "C:/cache",
        "\\\\server\\share"
      ).zipWithIndex.foreach { (d, i) =>
        val errors = overlayErrors(dir, s"cd-$i.conf", s"$p = \"${d.replace("\\", "\\\\")}\"")
        assertEquals(errors.map(_.path), Vector(p), s"$d: $errors")
      }
      assertEquals(
        overlayLoaded(dir, "cd-ok.conf", s"$p = \"target/adjudication-cache\"").cacheDir,
        "target/adjudication-cache"
      )
  }

  tempDir.test("a missing LLM key fails and says it is file-only") { dir =>
    val llmKeys = ConfigKeys.all.filter(_.path.startsWith("scholarchain.entityResolution.llm."))
    assertEquals(llmKeys.size, 11)
    val nulls = llmKeys.map(k => s"${k.path} = null")
    val errors = overlayErrors(dir, "llm-nulls.conf", nulls*)
    assertEquals(errors.map(_.path), llmKeys.map(_.path))
    errors.foreach { e =>
      assert(e.message.contains("is missing (required)"), e)
      assert(e.message.contains("no environment variable overrides it"), e)
      assertEquals(e.envVar, None)
    }
  }

  // ---- Phase 6 (config-v4): spark section ----------------------------------------------------

  test("spark defaults load from config/scholarchain.conf") {
    val s = loaded(requiredEnv).spark
    assertEquals(s, defaultSpark)
    assertEquals(s.allYearsWindow, NamedWindow("all-years", TimeWindow(1000, 9999)))
    assertEquals(
      s.datedWindows.map(_.windowId),
      Vector("y1900-2004", "y2005-2014", "y2015-2026")
    )
    // config/local-placeholders.conf inherits them.
    assertEquals(
      loaded(Map("SCHOLARCHAIN_CONFIG_FILE" -> "config/local-placeholders.conf")).spark,
      s
    )
  }

  test("keys that shape the graph are file-only; locations, caps, and samples have variables") {
    val fileOnly = Vector(
      ConfigKeys.SparkGraphPolicyVersion,
      ConfigKeys.SparkWindows,
      ConfigKeys.SparkAllYearsWindowId,
      ConfigKeys.SparkMaxMergeClusterSize,
      ConfigKeys.SparkRepresentativeWorkCap,
      ConfigKeys.SparkMaxTeamWorkCap
    )
    fileOnly.foreach(k => assertEquals(k.envVar, None, k.path))
    val withVariables = ConfigKeys.sparkKeys.filterNot(fileOnly.contains)
    assertEquals(withVariables.size, 19)
    withVariables.foreach(k => assert(k.envVar.exists(_.startsWith("SCHOLARCHAIN_SPARK_")), k.path))
    assert(ConfigKeys.sparkKeys.forall(ConfigKeys.all.contains))
    assert(ConfigKeys.sparkKeys.forall(_.path.startsWith("scholarchain.spark.")))
  }

  test("every removed graph variable is rejected, even blank, and names what replaces it") {
    val removed = Vector(
      "SCHOLARCHAIN_GRAPH_POLICY_VERSION" -> Some("scholarchain.spark.graphPolicyVersion"),
      "SCHOLARCHAIN_GRAPH_WINDOWS" -> Some("scholarchain.spark.windows"),
      "SCHOLARCHAIN_COMMUNITY_MAX_ITERATIONS" -> Some(
        "scholarchain.spark.iterations.labelPropagation"
      ),
      "SCHOLARCHAIN_COMMUNITY_ALGORITHM" -> None,
      "SCHOLARCHAIN_BRIDGE_ALGORITHM" -> None,
      "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE" -> None,
      "SCHOLARCHAIN_BRIDGE_RANDOM_SEED" -> None
    )
    removed.foreach { (name, replacement) =>
      Vector("2010-2014", "", " ").foreach { value =>
        val errors = errorsFor(requiredEnv + (name -> value))
        assertEquals(errors.map(_.envVar), Vector(Some(name)), s"$name=$value")
        val message = errors.head.message
        assert(message.contains(s"Unset $name"), message)
        assert(message.contains("removed in config-v4"), message)
        assert(value.trim.isEmpty || !message.contains(value), message)
        replacement match
          case Some(path) =>
            assertEquals(errors.head.path, path)
            assert(message.contains(path), message)
          case None =>
            assert(
              message.contains("participation coefficient") ||
                message.contains("label propagation"),
              message
            )
      }
    }
    // The LPA replacement has its own variable, which the message names.
    val lpa = errorsFor(requiredEnv + ("SCHOLARCHAIN_COMMUNITY_MAX_ITERATIONS" -> "7"))
    assert(lpa.head.message.contains("SCHOLARCHAIN_SPARK_LPA_MAX_ITERATIONS"), lpa)
    ConfigKeys.Removed.flatMap(_.envVar).foreach { n =>
      assert(!ConfigKeys.environmentVariables.contains(n), n)
    }
  }

  tempDir.test("a file that still sets a graph.* key is rejected") { dir =>
    Vector(
      "scholarchain.graph.policyVersion = graph-v1" -> "scholarchain.spark.graphPolicyVersion",
      "scholarchain.graph.windows = \"2000-2005\"" -> "scholarchain.spark.windows",
      "scholarchain.graph.maxRepresentativeWorkIds = 5" -> "scholarchain.spark.representativeWorkCap",
      "scholarchain.graph.bridge.sampleSize = 256" -> "participation coefficient"
    ).zipWithIndex.foreach { case ((line, expected), i) =>
      val errors = overlayErrors(dir, s"old-graph-$i.conf", line)
      assertEquals(errors.size, 1, s"$line: $errors")
      assert(errors.head.path.startsWith("scholarchain.graph."), errors)
      assert(errors.head.message.contains("removed in config-v4"), errors)
      assert(errors.head.message.contains(expected), errors)
    }
  }

  test("spark locations refuse evaluation/, gold-label names, '..', and secret paths") {
    Vector(
      "evaluation/entity-resolution",
      "target/../evaluation/x",
      "target/gold-labels-copy",
      "target/../datasets",
      "secrets/graph",
      " target/graph",
      "target/.env"
    ).foreach { bad =>
      Vector(
        "SCHOLARCHAIN_SPARK_ER_RUN_DIR",
        "SCHOLARCHAIN_SPARK_HADOOP_OUTPUT_ROOT",
        "SCHOLARCHAIN_SPARK_OUTPUT_ROOT",
        "SCHOLARCHAIN_SPARK_CHECKPOINT_DIR"
      ).foreach { name =>
        val errors = errorsFor(requiredEnv + (name -> bad))
        assert(errors.exists(_.envVar.contains(name)), s"$name=$bad: $errors")
      }
    }
    // Absolute paths and URIs are accepted.
    val c = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_SPARK_OUTPUT_ROOT" -> "s3://example-bucket/graph",
        "SCHOLARCHAIN_SPARK_CHECKPOINT_DIR" -> "/tmp/scholarchain-checkpoints"
      )
    )
    assertEquals(c.spark.outputRoot, "s3://example-bucket/graph")
  }

  test("spark outputs must not equal, lie inside, or contain an input, or each other") {
    val inside = errorsFor(
      requiredEnv + ("SCHOLARCHAIN_SPARK_OUTPUT_ROOT" -> "target/scholarchain-local/graph")
    )
    assertEquals(inside.map(_.path), Vector("scholarchain.spark.outputRoot"))
    assert(inside.head.message.contains("scholarchain.spark.inputs.hadoopOutputRoot"), inside)
    val containing = errorsFor(requiredEnv + ("SCHOLARCHAIN_SPARK_CHECKPOINT_DIR" -> "target"))
    assert(containing.exists(_.path == "scholarchain.spark.checkpointDir"), containing)
    val sameAsOutput =
      errorsFor(requiredEnv + ("SCHOLARCHAIN_SPARK_CHECKPOINT_DIR" -> "target/graph/checkpoints"))
    assertEquals(sameAsOutput.map(_.path), Vector("scholarchain.spark.checkpointDir"))
    assert(sameAsOutput.head.message.contains("scholarchain.spark.outputRoot"), sameAsOutput)
  }

  test("explicit benchmark pairs are researcher ID pairs, stored in canonical order") {
    val name = "SCHOLARCHAIN_SPARK_BENCHMARK_EXPLICIT_PAIRS"
    val r1 = TestData.R1
    val r2 = TestData.R2
    val r3 = TestData.R3
    val pairs = loaded(requiredEnv + (name -> s"$r2|$r1, $r1 | $r3")).spark.benchmark
    assertEquals(pairs.explicitPairs, Vector(ResearcherPair(r1, r2), ResearcherPair(r1, r3)))
    Vector(
      s"$r1|$r1", // self-pair
      s"$r1|$r2,$r2|$r1", // listed twice
      s"$r1", // not a pair
      s"$r1|not-a-researcher",
      s"$r1|$r2|$r3",
      s"$r1|$r2,"
    ).foreach { bad =>
      val errors = errorsFor(requiredEnv + (name -> bad))
      assertEquals(errors.map(_.envVar), Vector(Some(name)), bad)
    }
  }

  test("spark integer keys are range-checked at their bounds") {
    Vector(
      ("SCHOLARCHAIN_SPARK_PARTITIONS", 1, 100000),
      ("SCHOLARCHAIN_SPARK_CHECKPOINT_INTERVAL", 1, 10000),
      ("SCHOLARCHAIN_SPARK_CC_MAX_ITERATIONS", 1, 100000),
      ("SCHOLARCHAIN_SPARK_LPA_MAX_ITERATIONS", 1, 100000),
      ("SCHOLARCHAIN_SPARK_KCORE_MAX_ITERATIONS", 1, 100000),
      ("SCHOLARCHAIN_SPARK_PATH_MAX_DEPTH", 1, 64),
      ("SCHOLARCHAIN_SPARK_PATH_MAX_SOURCES", 1, 100000),
      ("SCHOLARCHAIN_SPARK_BENCHMARK_TOP_K", 0, 1000),
      ("SCHOLARCHAIN_SPARK_BENCHMARK_RANDOM_PAIRS", 0, 100000),
      ("SCHOLARCHAIN_SPARK_DISTANCE_SAMPLE_SIZE", 1, 100000),
      ("SCHOLARCHAIN_SPARK_DISTANCE_DEPTH_CAP", 1, 64),
      ("SCHOLARCHAIN_SPARK_TEMPORAL_DELTA_TOP_K", 1, 10000000)
    ).foreach { (name, lo, hi) =>
      assert(load(requiredEnv + (name -> lo.toString)).isRight, s"$name=$lo")
      assert(load(requiredEnv + (name -> hi.toString)).isRight, s"$name=$hi")
      Vector(lo - 1, hi + 1).foreach { v =>
        val errors = errorsFor(requiredEnv + (name -> v.toString))
        assertEquals(errors.map(_.envVar), Vector(Some(name)), s"$name=$v")
      }
    }
  }

  tempDir.test("file-only spark caps and the graph policy version are validated") { dir =>
    Vector(
      "scholarchain.spark.maxMergeClusterSize = 0",
      "scholarchain.spark.representativeWorkCap = 1001",
      "scholarchain.spark.maxTeamWorkCap = 0",
      "scholarchain.spark.graphPolicyVersion = \"Graph V1\""
    ).zipWithIndex.foreach { (line, i) =>
      val errors = overlayErrors(dir, s"cap-$i.conf", line)
      assertEquals(errors.size, 1, s"$line: $errors")
      assertEquals(errors.head.envVar, None, line)
    }
    assertEquals(
      overlayConfig(
        dir,
        "cap-ok.conf",
        "scholarchain.spark.maxMergeClusterSize = 1"
      ).spark.maxMergeClusterSize,
      1
    )
  }
