package scholarchain.core

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.*
import scholarchain.core.storage.NeptuneRelType

object ServiceConfigSuite:
  /** The graphExploration defaults in config/scholarchain.conf (file-only). */
  val defaultGraphExploration: GraphExplorationConfig = GraphExplorationConfig(
    maxDepth = 3,
    defaultDepth = 1,
    maxLimit = 100,
    defaultLimit = 50,
    edgeTypes = Vector(NeptuneRelType.COAUTHORED_WITH, NeptuneRelType.AFFILIATED_WITH),
    maxCursorOffset = 1000
  )

  /** The api defaults in config/scholarchain.conf. */
  val defaultApi: ApiConfig = ApiConfig(
    bindHost = "127.0.0.1",
    ports = ApiPorts(8080, 8081, 8082),
    tokenEnvVar = "SCHOLARCHAIN_API_TOKEN",
    maxRequestBytes = 65536,
    synchronousDeadlineMs = 15000L,
    timeouts = ApiTimeouts(2000L, 2000L, 3000L),
    readRetry = RetryPolicy(3, 100L, 1000L, JitterMode.FULL),
    circuitBreaker = CircuitBreakerConfig(5, 30000L, 1),
    rateLimit = RateLimitConfig(60, 10),
    llmBudget = LlmBudgetConfig(60, 0.25),
    idempotencyTtlSeconds = 86400L,
    threadPool = ThreadPoolConfig(16, 64),
    evidenceExcerptChars = 1000
  )

  /** The jobs defaults in config/scholarchain.conf (queue names environment-only, absent). */
  val defaultJobs: JobsConfig = JobsConfig(None, None, 300, 3, 10, 100, 2, 604800L, 250L, 30000L)

/** config-v8 (Phase 10): the api, jobs, graphExploration, and emulator sections, the adapter
  * switches, the service tables, the moved synchronous deadline, and the emulator refusal.
  */
class ServiceConfigSuite extends munit.FunSuite:
  import ServiceConfigSuite.*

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

  private val tempDir = FunFixture[Path](
    setup = _ => Files.createTempDirectory("scholarchain-service-config-test"),
    teardown = dir =>
      Files.walk(dir).iterator().asScala.toVector.reverse.foreach(p => Files.deleteIfExists(p))
  )

  private def load(env: Map[String, String]) = ConfigLoader.load(env, repoRoot)

  private def loaded(env: Map[String, String]): ScholarChainConfig =
    load(env).fold(es => fail(es.map(_.message).mkString("\n")), identity)

  private def errorsFor(env: Map[String, String]): Vector[ConfigError] =
    load(env).fold(identity, c => fail(s"expected errors, loaded $c"))

  private def withFile(dir: Path, lines: String*): Map[String, String] =
    val f = dir.resolve(s"service-${lines.mkString.hashCode.abs}.conf")
    Files.write(
      f,
      ((defaultsInclude +: lines).mkString("\n") + "\n").getBytes(StandardCharsets.UTF_8)
    )
    requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString)

  private def paths(errors: Vector[ConfigError]): Vector[String] = errors.map(_.path)

  // ---- defaults ---------------------------------------------------------------------------------

  test("config-v8 defaults: api, jobs, graph exploration, local switches, inactive emulator") {
    val c = loaded(requiredEnv)
    assertEquals(c.configVersion, "config-v8")
    assertEquals(c.api, defaultApi)
    assertEquals(c.jobs, defaultJobs)
    assertEquals(c.graphExploration, defaultGraphExploration)
    assertEquals(
      (c.switches.graphBackend, c.switches.stores, c.switches.queue),
      (GraphBackend.LOCAL, StoreBackend.LOCAL, QueueBackend.LOCAL)
    )
    assertEquals(
      c.emulator,
      EmulatorConfig(false, EmulatorEndpoints(None, None, None, None, None), None)
    )
    assertEquals(c.operations, OperationsConfig(2, 8))
    // The work order's named values.
    assertEquals(c.api.synchronousDeadlineMs, 15000L)
    assertEquals(c.api.tokenEnvVar, "SCHOLARCHAIN_API_TOKEN")
    assertEquals(ServiceName.values.map(s => c.api.ports.of(s)).toVector, Vector(8080, 8081, 8082))
    assertEquals(
      ServiceName.values.map(_.id).toVector,
      Vector("query-api", "evidence-graph-api", "job-worker")
    )
  }

  test(
    "every new section is in ConfigKeys, and every overriding variable starts with SCHOLARCHAIN_"
  ) {
    val newKeys = ConfigKeys.apiKeys ++ ConfigKeys.jobsKeys ++ ConfigKeys.graphExplorationKeys ++
      ConfigKeys.emulatorKeys ++ Vector(
        ConfigKeys.SwitchGraphBackend,
        ConfigKeys.SwitchStores,
        ConfigKeys.SwitchQueue,
        ConfigKeys.IdempotencyTable,
        ConfigKeys.JobsTable
      )
    newKeys.foreach(k => assert(ConfigKeys.all.contains(k), k.path))
    newKeys.flatMap(_.envVar).foreach(v => assert(v.startsWith("SCHOLARCHAIN_"), v))
    // No new variable has a secret-shaped name, so each reaches its ${?VAR} line.
    newKeys.flatMap(_.envVar).foreach(v => assert(!v.matches(ConfigRanges.SecretEnvNameForm), v))
    // The token variable is not a configuration variable.
    assert(!ConfigKeys.environmentVariables.contains("SCHOLARCHAIN_API_TOKEN"))
    // Graph exploration bounds and the token variable name are file-only.
    (ConfigKeys.graphExplorationKeys :+ ConfigKeys.ApiTokenEnvVar).foreach(k =>
      assertEquals(k.envVar, None)
    )
  }

  // ---- switches ---------------------------------------------------------------------------------

  test("the adapter switches have environment overrides and refuse unknown values without echo") {
    val c = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_GRAPH_BACKEND" -> "neptune",
        "SCHOLARCHAIN_STORES" -> "aws",
        "SCHOLARCHAIN_QUEUE" -> "sqs"
      )
    )
    assertEquals(
      (c.switches.graphBackend, c.switches.stores, c.switches.queue),
      (GraphBackend.NEPTUNE, StoreBackend.AWS, QueueBackend.SQS)
    )
    Vector(
      "SCHOLARCHAIN_GRAPH_BACKEND" -> "gremlin-x",
      "SCHOLARCHAIN_STORES" -> "redis-x",
      "SCHOLARCHAIN_QUEUE" -> "kafka-x"
    ).foreach { (name, value) =>
      val errors = errorsFor(requiredEnv + (name -> value))
      assertEquals(errors.map(_.envVar), Vector(Some(name)), name)
      assert(!errors.head.message.contains(value), errors)
    }
  }

  // ---- api --------------------------------------------------------------------------------------

  test("api values come from the environment where a variable exists") {
    val c = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_API_BIND_HOST" -> "0.0.0.0",
        "SCHOLARCHAIN_QUERY_API_PORT" -> "9000",
        "SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS" -> "20000",
        "SCHOLARCHAIN_API_RATE_LIMIT_PER_MINUTE" -> "5"
      )
    )
    assertEquals(c.api.bindHost, "0.0.0.0")
    assertEquals(c.api.ports.queryApi, 9000)
    assertEquals(c.api.synchronousDeadlineMs, 20000L)
    assertEquals(c.api.rateLimit.requestsPerMinutePerToken, 5)
  }

  tempDir.test(
    "operations.synchronousDeadlineMs moved to api in config-v8 and is rejected in a file"
  ) { dir =>
    val errors = errorsFor(withFile(dir, "scholarchain.operations.synchronousDeadlineMs = 15000"))
    assertEquals(paths(errors), Vector("scholarchain.operations.synchronousDeadlineMs"))
    assert(errors.head.message.contains("scholarchain.api.synchronousDeadlineMs"), errors)
    assert(errors.head.message.contains("config-v8"), errors)
    assertEquals(
      loaded(
        withFile(dir, "scholarchain.api.synchronousDeadlineMs = 9000")
      ).api.synchronousDeadlineMs,
      9000L
    )
  }

  tempDir.test("api ranges and cross-checks are enforced") { dir =>
    val cases = Vector(
      "scholarchain.api.ports.jobWorker = 8080" -> "scholarchain.api.ports.queryApi",
      "scholarchain.api.ports.queryApi = 80" -> "scholarchain.api.ports.queryApi",
      "scholarchain.api.bindHost = \"example.com\"" -> "scholarchain.api.bindHost",
      "scholarchain.api.bindHost = \"256.0.0.1\"" -> "scholarchain.api.bindHost",
      "scholarchain.api.maxRequestBytes = 100" -> "scholarchain.api.maxRequestBytes",
      "scholarchain.api.synchronousDeadlineMs = 999" -> "scholarchain.api.synchronousDeadlineMs",
      "scholarchain.api.timeouts.storeMs = 16000" -> "scholarchain.api.timeouts.storeMs",
      "scholarchain.api.readRetry.maxAttempts = 6" -> "scholarchain.api.readRetry.maxAttempts",
      "scholarchain.api.readRetry.maxBackoffMs = 50" -> "scholarchain.api.readRetry.maxBackoffMs",
      "scholarchain.api.readRetry.jitter = \"some\"" -> "scholarchain.api.readRetry.jitter",
      "scholarchain.api.circuitBreaker.failureThreshold = 0" ->
        "scholarchain.api.circuitBreaker.failureThreshold",
      "scholarchain.api.llmBudget.maxDollarsPerHour = 0" -> "scholarchain.api.llmBudget.maxDollarsPerHour",
      "scholarchain.api.llmBudget.maxDollarsPerHour = 26" -> "scholarchain.api.llmBudget.maxDollarsPerHour",
      "scholarchain.api.idempotencyTtlSeconds = 59" -> "scholarchain.api.idempotencyTtlSeconds",
      "scholarchain.api.threadPool.maxThreads = 257" -> "scholarchain.api.threadPool.maxThreads",
      "scholarchain.api.evidenceExcerptChars = 8001" -> "scholarchain.api.evidenceExcerptChars",
      "scholarchain.retrieval.graphTimeoutMs = 5000\nscholarchain.api.synchronousDeadlineMs = 4000" ->
        "scholarchain.retrieval.graphTimeoutMs"
    )
    cases.foreach { (line, path) =>
      val errors = errorsFor(withFile(dir, line))
      assert(paths(errors).contains(path), s"$line -> ${errors.map(_.message)}")
    }
    // A whole number in a file only.
    assert(paths(errorsFor(withFile(dir, "scholarchain.api.maxRequestBytes = 2048.5"))).nonEmpty)
  }

  tempDir.test("the token variable is a NAME: secret-shaped, SCHOLARCHAIN_-prefixed, never read") {
    dir =>
      val token = "s3cr3t-token-value-never-in-config"
      // The token in the environment never reaches any setting, error, or the config's text.
      val c = loaded(requiredEnv + ("SCHOLARCHAIN_API_TOKEN" -> token))
      assert(!c.toString.contains(token))
      // A file cannot copy it in through substitution: the variable is hidden, so the path stays
      // unresolved and its file default is kept.
      val sub = loaded(
        withFile(dir, "scholarchain.api.auth.tokenEnvVar = ${?SCHOLARCHAIN_API_TOKEN}") +
          ("SCHOLARCHAIN_API_TOKEN" -> token)
      )
      assertEquals(sub.api.tokenEnvVar, "SCHOLARCHAIN_API_TOKEN")
      Vector(
        "\"API_TOKEN\"" -> "SCHOLARCHAIN_",
        "\"SCHOLARCHAIN_API_KEYNAME\"" -> "secret suffix",
        "\"SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS\"" -> "secret suffix",
        "\"not a name\"" -> "NAME"
      ).foreach { (value, fragment) =>
        val errors = errorsFor(withFile(dir, s"scholarchain.api.auth.tokenEnvVar = $value"))
        assertEquals(paths(errors), Vector("scholarchain.api.auth.tokenEnvVar"), value)
        assert(errors.head.message.contains(fragment), errors)
      }
      // File-only: no variable sets it.
      assertEquals(
        loaded(requiredEnv + ("SCHOLARCHAIN_API_TOKEN_ENV_VAR" -> "X")).api.tokenEnvVar,
        "SCHOLARCHAIN_API_TOKEN"
      )
  }

  // ---- jobs -------------------------------------------------------------------------------------

  test("queue names are environment-only and the SQS adapter refuses to start without them") {
    val c = loaded(
      requiredEnv ++ Map(
        "AWS_REGION" -> "us-east-1",
        "SCHOLARCHAIN_JOBS_QUEUE_NAME" -> "example-jobs",
        "SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME" -> "example-jobs-dlq"
      )
    )
    assertEquals(c.jobs.queueName, Some("example-jobs"))
    assertEquals(c.jobs.liveCheck(c.storage.targets.region), Right(()))
    val none = loaded(requiredEnv)
    val missing =
      none.jobs.liveCheck(None).left.toOption.getOrElse(fail("started")).flatMap(_.envVar)
    assertEquals(
      missing,
      Vector(
        "AWS_REGION",
        "SCHOLARCHAIN_JOBS_QUEUE_NAME",
        "SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME"
      )
    )
    assert(none.jobs.liveCheck(None).left.toOption.get.head.message.contains("refuses to start"))
    val same = errorsFor(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_JOBS_QUEUE_NAME" -> "example-jobs",
        "SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME" -> "example-jobs"
      )
    )
    assertEquals(paths(same), Vector("scholarchain.jobs.deadLetterQueueName"))
    val bad = errorsFor(requiredEnv + ("SCHOLARCHAIN_JOBS_QUEUE_NAME" -> "bad queue/name"))
    assertEquals(bad.map(_.envVar), Vector(Some("SCHOLARCHAIN_JOBS_QUEUE_NAME")))
    assert(!bad.head.message.contains("bad queue/name"), bad)
  }

  tempDir.test("a file can never set a queue name, not even through ${?VAR}") { dir =>
    Vector(
      "scholarchain.jobs.queueName = \"example-jobs\"",
      "scholarchain.jobs.deadLetterQueueName = ${?SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME}"
    ).foreach { line =>
      val env = withFile(dir, line) + ("SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME" -> "example-dlq")
      val errors = errorsFor(env)
      assert(errors.exists(_.message.contains("environment-only")), s"$line -> $errors")
    }
  }

  tempDir.test("jobs ranges, and the visibility timeout covers the longest job") { dir =>
    val cases = Vector(
      "scholarchain.jobs.visibilityTimeoutSeconds = 0" -> "scholarchain.jobs.visibilityTimeoutSeconds",
      "scholarchain.jobs.visibilityTimeoutSeconds = 239" -> "scholarchain.jobs.visibilityTimeoutSeconds",
      "scholarchain.jobs.maxReceives = 0" -> "scholarchain.jobs.maxReceives",
      "scholarchain.jobs.receiveWaitSeconds = 21" -> "scholarchain.jobs.receiveWaitSeconds",
      "scholarchain.jobs.localQueueCapacity = 0" -> "scholarchain.jobs.localQueueCapacity",
      "scholarchain.jobs.workerConcurrency = 65" -> "scholarchain.jobs.workerConcurrency",
      "scholarchain.jobs.recordTtlSeconds = 60" -> "scholarchain.jobs.recordTtlSeconds"
    )
    cases.foreach { (line, path) =>
      val errors = errorsFor(withFile(dir, line))
      assertEquals(paths(errors), Vector(path), line)
    }
    // 240 s = llm.requestTimeoutMs (60 s) x llm.maxCallsPerQuery (4): the smallest accepted value.
    assertEquals(
      loaded(
        withFile(dir, "scholarchain.jobs.visibilityTimeoutSeconds = 240")
      ).jobs.visibilityTimeoutSeconds,
      240
    )
  }

  // ---- jobs: worker receive backoff (repair 02 ruling R4) ---------------------------------------

  tempDir.test("R4: receive backoff defaults, environment overrides, ranges, and max >= min") {
    dir =>
      val d = loaded(requiredEnv).jobs
      assertEquals((d.receiveBackoffMinMs, d.receiveBackoffMaxMs), (250L, 30000L))
      val env = loaded(
        requiredEnv ++ Map(
          "SCHOLARCHAIN_JOBS_RECEIVE_BACKOFF_MIN_MS" -> "10",
          "SCHOLARCHAIN_JOBS_RECEIVE_BACKOFF_MAX_MS" -> "80"
        )
      ).jobs
      assertEquals((env.receiveBackoffMinMs, env.receiveBackoffMaxMs), (10L, 80L))
      val cases = Vector(
        "scholarchain.jobs.receiveBackoffMinMs = 0" -> "scholarchain.jobs.receiveBackoffMinMs",
        "scholarchain.jobs.receiveBackoffMinMs = 60001" -> "scholarchain.jobs.receiveBackoffMinMs",
        "scholarchain.jobs.receiveBackoffMaxMs = 300001" -> "scholarchain.jobs.receiveBackoffMaxMs",
        "scholarchain.jobs.receiveBackoffMinMs = 500\nscholarchain.jobs.receiveBackoffMaxMs = 499" ->
          "scholarchain.jobs.receiveBackoffMaxMs",
        "scholarchain.jobs.receiveBackoffMinMs = 2.5" -> "scholarchain.jobs.receiveBackoffMinMs"
      )
      cases.foreach { (line, path) =>
        val errors = errorsFor(withFile(dir, line))
        assertEquals(paths(errors), Vector(path), line)
      }
      // max = min is accepted (a constant pause).
      val flat = loaded(
        withFile(
          dir,
          "scholarchain.jobs.receiveBackoffMinMs = 700",
          "scholarchain.jobs.receiveBackoffMaxMs = 700"
        )
      ).jobs
      assertEquals(flat.receiveBackoffCeilingMs(1), 700L)
      assertEquals(flat.receiveBackoffCeilingMs(50), 700L)
  }

  test("R4: the delay ceiling is 0 before a failure, then doubles from the minimum and is capped") {
    val j = defaultJobs
    assertEquals(j.receiveBackoffCeilingMs(0), 0L)
    assertEquals(j.receiveBackoffCeilingMs(-3), 0L)
    val seq = (1 to 10).map(j.receiveBackoffCeilingMs).toVector
    assertEquals(
      seq,
      Vector(250L, 500L, 1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 30000L)
    )
    // Never below the minimum after a failure (no busy loop), never above the cap, non-decreasing.
    assert(seq.forall(d => d >= j.receiveBackoffMinMs && d <= j.receiveBackoffMaxMs), seq)
    assertEquals(seq, seq.sorted)
    // Overflow-safe for any failure count.
    Vector(63, 64, 100, Int.MaxValue).foreach(n =>
      assertEquals(j.receiveBackoffCeilingMs(n), j.receiveBackoffMaxMs, n)
    )
    val big = j.copy(receiveBackoffMinMs = 60000L, receiveBackoffMaxMs = 300000L)
    assertEquals(big.receiveBackoffCeilingMs(Int.MaxValue), 300000L)
  }

  // ---- graph exploration ------------------------------------------------------------------------

  tempDir.test(
    "R3: graphExploration.maxCursorOffset is file-only, defaults to 1000, and is ranged"
  ) { dir =>
    assertEquals(loaded(requiredEnv).graphExploration.maxCursorOffset, 1000)
    assertEquals(ConfigKeys.GxMaxCursorOffset.envVar, None)
    assert(ConfigKeys.graphExplorationKeys.contains(ConfigKeys.GxMaxCursorOffset))
    assertEquals(
      loaded(
        withFile(dir, "scholarchain.graphExploration.maxCursorOffset = 200")
      ).graphExploration.maxCursorOffset,
      200
    )
    Vector("0", "1000001", "-5", "10.5").foreach { v =>
      val errors = errorsFor(withFile(dir, s"scholarchain.graphExploration.maxCursorOffset = $v"))
      assertEquals(paths(errors), Vector("scholarchain.graphExploration.maxCursorOffset"), v)
    }
    // The template-limit cap keeps the cursor bound.
    assertEquals(defaultGraphExploration.boundedBy(20).maxCursorOffset, 1000)
  }

  tempDir.test("graph exploration bounds lie within the API's hard bounds and the template limit") {
    dir =>
      val cases = Vector(
        "scholarchain.graphExploration.maxDepth = 4" -> "scholarchain.graphExploration.maxDepth",
        "scholarchain.graphExploration.maxDepth = 0" -> "scholarchain.graphExploration.maxDepth",
        "scholarchain.graphExploration.defaultDepth = 3\nscholarchain.graphExploration.maxDepth = 2" ->
          "scholarchain.graphExploration.defaultDepth",
        "scholarchain.graphExploration.maxLimit = 201" -> "scholarchain.graphExploration.maxLimit",
        "scholarchain.graphExploration.defaultLimit = 101" -> "scholarchain.graphExploration.defaultLimit",
        "scholarchain.graphExploration.edgeTypes = \"KNOWS\"" -> "scholarchain.graphExploration.edgeTypes",
        "scholarchain.graphExploration.edgeTypes = \"\"" -> "scholarchain.graphExploration.edgeTypes",
        "scholarchain.graphExploration.edgeTypes = \"HAS_TOPIC,HAS_TOPIC\"" ->
          "scholarchain.graphExploration.edgeTypes"
      )
      cases.foreach { (line, path) =>
        val errors = errorsFor(withFile(dir, line))
        assert(paths(errors).contains(path), s"$line -> ${errors.map(_.message)}")
      }
      val wide = loaded(
        withFile(
          dir,
          "scholarchain.graphExploration.maxLimit = 200",
          "scholarchain.graphExploration.edgeTypes = \"COAUTHORED_WITH,AUTHORED,HAS_TOPIC\""
        )
      )
      assertEquals(
        wide.graphExploration.edgeTypes,
        Vector(NeptuneRelType.COAUTHORED_WITH, NeptuneRelType.AUTHORED, NeptuneRelType.HAS_TOPIC)
      )
      // The effective page bound is also capped at the template limit, whatever is configured, and
      // lowering the template limit through its variable still loads.
      assertEquals(
        wide.graphExploration.boundedBy(wide.storage.neptune.maxResultLimit).maxLimit,
        100
      )
      val low = loaded(
        requiredEnv ++ Map(
          "SCHOLARCHAIN_NEPTUNE_MAX_RESULT_LIMIT" -> "20",
          "SCHOLARCHAIN_RETRIEVAL_GRAPH_LIMIT" -> "20" // retrieval.graphLimit has the same bound
        )
      )
      val bounded = low.graphExploration.boundedBy(low.storage.neptune.maxResultLimit)
      assertEquals((bounded.maxLimit, bounded.defaultLimit), (20, 20))
      assertEquals(defaultGraphExploration.boundedBy(0), defaultGraphExploration)
      assertEquals(defaultGraphExploration.boundedBy(500), defaultGraphExploration)
      // File-only: no variable changes a bound.
      assertEquals(
        loaded(requiredEnv + ("SCHOLARCHAIN_GRAPH_EXPLORATION_MAX_DEPTH" -> "1")).graphExploration,
        defaultGraphExploration
      )
  }

  // ---- emulator ---------------------------------------------------------------------------------

  private val emulatorEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_EMULATOR_S3_ENDPOINT" -> "http://localhost:4566",
    "SCHOLARCHAIN_EMULATOR_DYNAMODB_ENDPOINT" -> "http://127.0.0.1:4566",
    "SCHOLARCHAIN_EMULATOR_S3_VECTORS_ENDPOINT" -> "http://localstack:4566",
    "SCHOLARCHAIN_EMULATOR_NEPTUNE_ENDPOINT" -> "https://[::1]:8182",
    "SCHOLARCHAIN_EMULATOR_SQS_ENDPOINT" -> "http://localstack:4566/",
    "SCHOLARCHAIN_EMULATOR_TRUST_STORE_PATH" -> "target/emulator/truststore"
  )

  test("the emulator profile is accepted only when SCHOLARCHAIN_ENVIRONMENT=emulator") {
    val c = loaded(emulatorEnv + ("SCHOLARCHAIN_ENVIRONMENT" -> EmulatorConfig.EnvironmentName))
    assert(c.emulator.active)
    assertEquals(c.emulator.endpointFor(AwsService.S3), Some("http://localhost:4566"))
    assertEquals(c.emulator.endpointFor(AwsService.SQS), Some("http://localstack:4566/"))
    assertEquals(c.emulator.endpointFor(AwsService.NEPTUNE), Some("https://[::1]:8182"))
    assertEquals(c.emulator.activeTrustStorePath, Some("target/emulator/truststore"))
    AwsService.values.foreach(s => assert(c.emulator.endpointFor(s).isDefined, s))
    // Active with no overrides is fine: adapters use their default endpoints.
    val bare = loaded(Map("SCHOLARCHAIN_ENVIRONMENT" -> "emulator"))
    assert(bare.emulator.active)
    AwsService.values.foreach(s => assertEquals(bare.emulator.endpointFor(s), None))
  }

  test("each emulator value is refused in any other environment, naming its variable, no echo") {
    emulatorEnv.foreach { (name, value) =>
      Vector("local", "dev", "prod").foreach { environment =>
        val errors = errorsFor(Map("SCHOLARCHAIN_ENVIRONMENT" -> environment, name -> value))
        assertEquals(errors.map(_.envVar), Vector(Some(name)), s"$environment $name")
        assert(errors.head.message.contains("emulator"), errors)
        assert(!errors.head.message.contains(value), errors)
      }
    }
    // An inactive profile never hands an endpoint to an adapter, even if constructed directly.
    val inactive = EmulatorConfig(
      false,
      EmulatorEndpoints(Some("http://localhost:1"), None, None, None, None),
      Some("x")
    )
    assertEquals(inactive.endpointFor(AwsService.S3), None)
    assertEquals(inactive.activeTrustStorePath, None)
  }

  test("emulator endpoints cannot name a real host, carry credentials, or a path") {
    val bad = Vector(
      "https://s3.us-east-1.amazonaws.com",
      "http://localstack.internal:4566",
      "ftp://localhost:21",
      "http://user:pw@localhost:4566",
      "http://localhost:4566/path",
      "http://localhost:4566?x=1",
      "localhost:4566",
      "http://local host"
    )
    bad.foreach { value =>
      val errors = errorsFor(
        Map(
          "SCHOLARCHAIN_ENVIRONMENT" -> "emulator",
          "SCHOLARCHAIN_EMULATOR_S3_ENDPOINT" -> value
        )
      )
      assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_EMULATOR_S3_ENDPOINT")), value)
      assert(!errors.head.message.contains(value), errors)
    }
    Vector("../outside/truststore", "secrets/truststore", ".env.truststore").foreach { value =>
      val errors = errorsFor(
        Map(
          "SCHOLARCHAIN_ENVIRONMENT" -> "emulator",
          "SCHOLARCHAIN_EMULATOR_TRUST_STORE_PATH" -> value
        )
      )
      assertEquals(
        errors.map(_.envVar),
        Vector(Some("SCHOLARCHAIN_EMULATOR_TRUST_STORE_PATH")),
        value
      )
    }
  }

  // ---- service tables -----------------------------------------------------------------------------

  test(
    "the service tables load from the environment and gate the live idempotency and job stores"
  ) {
    val c = loaded(
      requiredEnv ++ Map(
        "AWS_REGION" -> "us-east-1",
        "SCHOLARCHAIN_DYNAMODB_IDEMPOTENCY_TABLE" -> "example-idempotency",
        "SCHOLARCHAIN_DYNAMODB_JOBS_TABLE" -> "example-jobs"
      )
    )
    assertEquals(c.storage.dynamodb.tables.idempotency, Some("example-idempotency"))
    assertEquals(c.storage.dynamodb.tables.jobs, Some("example-jobs"))
    assertEquals(c.storage.liveCheck(LiveStore.DYNAMODB_API), Right(()))
    // The five dynamodb-items-v1 tables are still required by the other live DynamoDB adapter.
    assert(c.storage.liveCheck(LiveStore.DYNAMODB).isLeft)
  }
