package scholarchain.core

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.*
import scholarchain.core.model.TimeWindow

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

  /** The environment-specific values that have no default in config/scholarchain.conf. */
  private val requiredEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test-env",
    "AWS_REGION" -> "test-region",
    "SCHOLARCHAIN_RAW_BUCKET" -> "test-raw",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "test-curated",
    "SCHOLARCHAIN_GRAPH_BUCKET" -> "test-graph",
    "SCHOLARCHAIN_RAG_BUCKET" -> "test-rag",
    "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "test-neptune",
    "SCHOLARCHAIN_DYNAMODB_METRICS_TABLE" -> "test-metrics",
    "SCHOLARCHAIN_DYNAMODB_EVIDENCE_TABLE" -> "test-evidence",
    "SCHOLARCHAIN_VECTOR_BUCKET" -> "test-vectors",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "test-embedding",
    "SCHOLARCHAIN_SYNTHESIS_MODEL_ID" -> "test-synthesis",
    "SCHOLARCHAIN_VERIFICATION_MODEL_ID" -> "test-verification",
    "SCHOLARCHAIN_ADJUDICATION_MODEL_ID" -> "test-adjudication"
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
    assertEquals(c.configVersion, "config-v2")
    assertEquals(c.storage.rawBucket, "test-raw")
    assertEquals(c.models.synthesisModel, "test-synthesis")
    assertEquals(c.entityResolution.acceptThreshold, 0.93)
    assertEquals(c.entityResolution.policyVersion, "er-v1")
    assertEquals(c.neptune.port, 8182)
    assertEquals(c.graph.windows.head, TimeWindow(2000, 2005))
    assertEquals(c.graph.windows.size, 5)
    assertEquals(c.identity.researcherIdentityVersion, "sc-id-v1")
    assertEquals(c.secrets.apiAuthSecretId, None)
  }

  test("environment variables override defaults in the file") {
    val c = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "0.95",
        "SCHOLARCHAIN_NEPTUNE_PORT" -> "9999",
        "SCHOLARCHAIN_GRAPH_WINDOWS" -> "2016-2020, 2021-2025"
      )
    )
    assertEquals(c.entityResolution.acceptThreshold, 0.95)
    assertEquals(c.neptune.port, 9999)
    assertEquals(c.graph.windows, Vector(TimeWindow(2016, 2020), TimeWindow(2021, 2025)))
  }

  tempDir.test("the selected file overrides included defaults, and environment overrides both") {
    dir =>
      val overlay = write(
        dir,
        "overlay.conf",
        s"""include file("${defaultsFile.toString.replace("\\", "\\\\")}")
           |scholarchain.graph.policyVersion = "graph-v9"
           |scholarchain.retrieval.graphLimit = 42
           |""".stripMargin
      )
      val selected = requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> overlay.toString)
      val fromFile = loaded(selected)
      assertEquals(fromFile.graph.policyVersion, "graph-v9")
      assertEquals(fromFile.retrieval.graphLimit, 42)
      assertEquals(fromFile.retrieval.vectorLimit, 50) // default from the included file
      val fromEnv = loaded(selected + ("SCHOLARCHAIN_GRAPH_POLICY_VERSION" -> "graph-v10"))
      assertEquals(fromEnv.graph.policyVersion, "graph-v10")
  }

  private val fullEnv: Map[String, String] = requiredEnv ++ Map(
    "SCHOLARCHAIN_NEPTUNE_PORT" -> "9999",
    "SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS" -> "1234",
    "SCHOLARCHAIN_ER_POLICY_VERSION" -> "er-x",
    "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "0.9",
    "SCHOLARCHAIN_ER_REJECT_THRESHOLD" -> "0.2",
    "SCHOLARCHAIN_ER_LLM_BAND_MIN" -> "0.5",
    "SCHOLARCHAIN_ER_LLM_BAND_MAX" -> "0.8",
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
    "SCHOLARCHAIN_GRAPH_POLICY_VERSION" -> "graph-x",
    "SCHOLARCHAIN_GRAPH_WINDOWS" -> "2010-2014,2015-2019",
    "SCHOLARCHAIN_COMMUNITY_ALGORITHM" -> "algo-c",
    "SCHOLARCHAIN_COMMUNITY_MAX_ITERATIONS" -> "7",
    "SCHOLARCHAIN_BRIDGE_ALGORITHM" -> "algo-b",
    "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE" -> "11",
    "SCHOLARCHAIN_BRIDGE_RANDOM_SEED" -> "13",
    "SCHOLARCHAIN_RETRIEVAL_GRAPH_LIMIT" -> "21",
    "SCHOLARCHAIN_RETRIEVAL_VECTOR_LIMIT" -> "22",
    "SCHOLARCHAIN_RETRIEVAL_MAX_PATH_DEPTH" -> "3",
    "SCHOLARCHAIN_RETRIEVAL_CONTEXT_TOKEN_BUDGET" -> "999",
    "SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS" -> "777",
    "SCHOLARCHAIN_MAX_WORKFLOW_RETRIES" -> "1",
    "SCHOLARCHAIN_MAX_CONCURRENT_LLM_CALLS" -> "4",
    "SCHOLARCHAIN_API_AUTH_SECRET_ID" -> "test-secret-name"
  )

  private val fullExpected = ScholarChainConfig(
    "config-v2",
    ApplicationConfig("test-env", "test-region"),
    StorageConfig("test-raw", "test-curated", "test-graph", "test-rag"),
    NeptuneConfig("test-neptune", 9999, 1234L),
    DynamoDbConfig("test-metrics", "test-evidence"),
    S3VectorsConfig(
      "test-vectors",
      "researcher-profile-v1",
      "collaboration-community-v1",
      "paper-abstract-v1",
      "collaboration-path-v1",
      "topic-institution-summary-v1"
    ),
    IdentityConfig("sc-id-v1"),
    EntityResolutionConfig(
      "er-x",
      0.9,
      0.2,
      0.5,
      0.8,
      BlockingConfig(50, 5000, Vector("RESEARCHER_AFFILIATION"), Vector.empty, 3, 5)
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
    GraphConfig(
      "graph-x",
      Vector(TimeWindow(2010, 2014), TimeWindow(2015, 2019)),
      5,
      "algo-c",
      7,
      "algo-b",
      11,
      13L
    ),
    RetrievalConfig(21, 22, 3, 999, "fusion-v1"),
    ModelsConfig("test-embedding", "test-synthesis", "test-verification", "test-adjudication"),
    OperationsConfig(777L, 1, 4),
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
    val errors = errorsFor(requiredEnv - "SCHOLARCHAIN_RAW_BUCKET")
    assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_RAW_BUCKET")))
    assert(errors.head.message.contains("Set environment variable SCHOLARCHAIN_RAW_BUCKET"), errors)
    assert(errors.head.message.contains("scholarchain.storage.rawBucket"), errors)
  }

  test("every required value is reported at once, and a blank value counts as missing") {
    val errors = errorsFor(Map("SCHOLARCHAIN_ENVIRONMENT" -> "  "))
    assertEquals(errors.flatMap(_.envVar).toSet, requiredEnv.keySet)
  }

  test("graph windows with start year after end year, or malformed, are rejected") {
    val reversed = errorsFor(requiredEnv + ("SCHOLARCHAIN_GRAPH_WINDOWS" -> "2016-2020,2025-2021"))
    assertEquals(reversed.map(_.envVar), Vector(Some("SCHOLARCHAIN_GRAPH_WINDOWS")))
    assert(reversed.head.message.contains("2025-2021"), reversed)
    val malformed = errorsFor(requiredEnv + ("SCHOLARCHAIN_GRAPH_WINDOWS" -> "since 2015"))
    assertEquals(malformed.map(_.envVar), Vector(Some("SCHOLARCHAIN_GRAPH_WINDOWS")))
  }

  test("thresholds outside [0, 1] or out of order are rejected without echoing the value") {
    val range = errorsFor(requiredEnv + ("SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "1.75"))
    assert(range.exists(_.envVar.contains("SCHOLARCHAIN_ER_ACCEPT_THRESHOLD")), range)
    assert(!range.exists(_.message.contains("1.75")), range)
    val order = errorsFor(requiredEnv + ("SCHOLARCHAIN_ER_LLM_BAND_MIN" -> "0.2"))
    assert(order.exists(_.message.contains("rejectThreshold <= llmBandMin")), order)
    val wrongType = errorsFor(requiredEnv + ("SCHOLARCHAIN_NEPTUNE_PORT" -> "not-a-port"))
    assertEquals(wrongType.map(_.envVar), Vector(Some("SCHOLARCHAIN_NEPTUNE_PORT")))
  }

  tempDir.test("an unsupported configVersion is rejected, including the old config-v1 layout") {
    dir =>
      Vector("config-v99", "config-v1").foreach { version =>
        val f = write(
          dir,
          s"$version.conf",
          s"""include file("${defaultsFile.toString.replace("\\", "\\\\")}")
             |scholarchain.configVersion = "$version"
             |""".stripMargin
        )
        val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))
        assertEquals(errors.map(_.path), Vector("scholarchain.configVersion"), version)
        assert(errors.head.message.contains("config-v2"), errors)
      }
  }

  tempDir.test("the process environment is never consulted, only the injected map") { dir =>
    // HOME is set in practically every process environment; it is absent from the map.
    val f = write(
      dir,
      "home.conf",
      s"""include file("${defaultsFile.toString.replace("\\", "\\\\")}")
                                       |scholarchain.application.region = $${?HOME}
                                       |""".stripMargin
    )
    val errors = errorsFor(requiredEnv - "AWS_REGION" + ("SCHOLARCHAIN_CONFIG_FILE" -> f.toString))
    assertEquals(errors.map(_.path), Vector("scholarchain.application.region"))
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
      "include \"deeper/leaf.conf\"\nscholarchain.graph.policyVersion = graph-middle\n"
    )
    Vector("include \"sub/middle.conf\"", "include file(\"sub/middle.conf\")").zipWithIndex
      .foreach { (line, i) =>
        val overlay = write(dir, s"top-$i.conf", s"$defaultsInclude\n$line\n")
        val c = loaded(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> overlay.toString))
        assertEquals(c.graph.policyVersion, "graph-middle", line)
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
        "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> blank,
        "SCHOLARCHAIN_GRAPH_POLICY_VERSION" -> blank
      )
      val c = loaded(env)
      assertEquals(c.neptune.port, 8182)
      assertEquals(c.entityResolution.acceptThreshold, 0.93)
      assertEquals(c.graph.policyVersion, "graph-v1")
      // The file's own ${?VAR} substitutions treat a blank value as missing too.
      val fileOnly = ConfigLoader
        .loadWith(env, repoRoot, applyEnvironmentOverrides = false)
        .fold(es => fail(es.map(_.message).mkString("\n")), identity)
      assertEquals(fileOnly.neptune.port, 8182)
    }
  }

  test("an empty environment value for a required setting reports it as missing") {
    val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_RAW_BUCKET" -> ""))
    assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_RAW_BUCKET")))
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

  test("an entity-resolution policy version that is not a version token is rejected") {
    Vector("ER V1", "Er-v1", "-er").foreach { value =>
      onlyErrorsFor(
        "SCHOLARCHAIN_ER_POLICY_VERSION",
        requiredEnv + ("SCHOLARCHAIN_ER_POLICY_VERSION" -> value)
      )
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
    val envSpecific = Vector(
      c.application.environment,
      c.application.region,
      c.storage.rawBucket,
      c.storage.curatedBucket,
      c.storage.graphBucket,
      c.storage.ragBucket,
      c.neptune.endpoint,
      c.dynamodb.metricsTable,
      c.dynamodb.evidenceTable,
      c.s3Vectors.vectorBucket,
      c.models.embeddingModel,
      c.models.synthesisModel,
      c.models.verificationModel,
      c.models.adjudicationModel
    ) ++ c.secrets.apiAuthSecretId
    envSpecific.foreach(v => assert(v.startsWith("PLACEHOLDER_"), v))
    assertEquals(envSpecific.size, 15)
    // Environment variables still win over placeholders.
    assertEquals(
      loaded(env + ("SCHOLARCHAIN_RAW_BUCKET" -> "real-from-shell")).storage.rawBucket,
      "real-from-shell"
    )
  }
