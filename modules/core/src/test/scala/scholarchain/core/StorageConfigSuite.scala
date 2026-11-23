package scholarchain.core

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.*

/** config-v5: the storage and load sections. */
class StorageConfigSuite extends munit.FunSuite:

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

  private val requiredEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test-env",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "test-embedding",
    "SCHOLARCHAIN_SYNTHESIS_MODEL_ID" -> "test-synthesis",
    "SCHOLARCHAIN_VERIFICATION_MODEL_ID" -> "test-verification"
  )

  /** Every environment-only target, with well-formed values (no real names, no real account). */
  private val targetsEnv: Map[String, String] = Map(
    "AWS_REGION" -> "us-east-1",
    "SCHOLARCHAIN_RAW_BUCKET" -> "example-raw",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "example-curated",
    "SCHOLARCHAIN_GRAPH_BUCKET" -> "example-graph",
    "SCHOLARCHAIN_RAG_BUCKET" -> "example-rag",
    "SCHOLARCHAIN_VECTOR_BUCKET" -> "example-vectors",
    "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "example.cluster-abc.us-east-1.neptune.amazonaws.com",
    "SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN" -> "arn:aws:iam::000000000000:role/example-loader"
  )

  private val tablesEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_DYNAMODB_RUN_LEDGER_TABLE" -> "example-run-ledger",
    "SCHOLARCHAIN_DYNAMODB_ENTITY_LINK_CACHE_TABLE" -> "example-entity-link-cache",
    "SCHOLARCHAIN_DYNAMODB_QUERY_SESSION_TABLE" -> "example-query-session",
    "SCHOLARCHAIN_DYNAMODB_EVIDENCE_BUNDLE_TABLE" -> "example-evidence-bundle",
    "SCHOLARCHAIN_DYNAMODB_ARTIFACT_REGISTRY_TABLE" -> "example-artifact-registry",
    "SCHOLARCHAIN_DYNAMODB_IDEMPOTENCY_TABLE" -> "example-idempotency",
    "SCHOLARCHAIN_DYNAMODB_JOBS_TABLE" -> "example-jobs"
  )

  private val tempDir = FunFixture[Path](
    setup = _ => Files.createTempDirectory("scholarchain-storage-config-test"),
    teardown = dir =>
      Files.walk(dir).iterator().asScala.toVector.reverse.foreach(p => Files.deleteIfExists(p))
  )

  private def load(env: Map[String, String]) = ConfigLoader.load(env, repoRoot)

  private def loaded(env: Map[String, String]): ScholarChainConfig =
    load(env).fold(es => fail(es.map(_.message).mkString("\n")), identity)

  private def errorsFor(env: Map[String, String]): Vector[ConfigError] =
    load(env).fold(identity, c => fail(s"expected errors, loaded $c"))

  private def overlay(dir: Path, name: String, lines: String*): Map[String, String] =
    val p = dir.resolve(name)
    Files.write(
      p,
      (defaultsInclude +: lines).mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8)
    )
    requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> p.toString)

  test("storage and load defaults from config/scholarchain.conf; targets and tables absent") {
    val c = loaded(requiredEnv)
    val s = c.storage
    assertEquals(s.targets, StorageTargets(None, None, None, None, None, None, None, None))
    assertEquals(s.neptune, NeptuneSettings(8182, 5000L, 6, 100, 10000L, 7200000L))
    assertEquals(
      s.dynamodb,
      DynamoDbSettings(DynamoDbTables(None, None, None, None, None, None, None), 25, 604800L)
    )
    assertEquals(
      s.s3Vectors,
      S3VectorsSettings(
        VectorIndexNames(
          "researcher-profile-v1",
          "collaboration-community-v1",
          "paper-abstract-v1",
          "collaboration-path-v1",
          "topic-institution-summary-v1"
        ),
        500,
        30
      )
    )
    assertEquals(s.retry, RetryPolicy(5, 200L, 5000L, JitterMode.FULL))
    assertEquals(s.apiCallTimeoutMs, 30000L)
    assertEquals(c.load, LoadConfig("target/load"))
    assertEquals(c.retrieval.maxPathDepth, 6)
  }

  test("environment-only targets come from the environment, and live adapters may then start") {
    val c = loaded(requiredEnv ++ targetsEnv ++ tablesEnv)
    assertEquals(c.storage.targets.region, Some("us-east-1"))
    assertEquals(
      c.storage.targets.neptuneLoaderRoleArn,
      Some("arn:aws:iam::000000000000:role/example-loader")
    )
    assertEquals(c.storage.dynamodb.tables.querySession, Some("example-query-session"))
    LiveStore.values.foreach(s => assertEquals(c.storage.liveCheck(s), Right(()), s.toString))
    // Without the loader's own override step, environment-only keys are still read.
    val fileOnly = ConfigLoader
      .loadWith(requiredEnv ++ targetsEnv, repoRoot, applyEnvironmentOverrides = false)
      .fold(es => fail(es.map(_.message).mkString), identity)
    assertEquals(fileOnly.storage.targets.graphBucket, Some("example-graph"))
  }

  test("a live adapter refuses to start without its settings and names each variable") {
    val c = loaded(requiredEnv + ("AWS_REGION" -> "us-east-1"))
    def missing(store: LiveStore) =
      c.storage.liveCheck(store).left.toOption.getOrElse(fail(s"$store started")).flatMap(_.envVar)
    assertEquals(
      missing(LiveStore.S3),
      Vector(
        "SCHOLARCHAIN_RAW_BUCKET",
        "SCHOLARCHAIN_CURATED_BUCKET",
        "SCHOLARCHAIN_GRAPH_BUCKET",
        "SCHOLARCHAIN_RAG_BUCKET"
      )
    )
    assertEquals(
      missing(LiveStore.DYNAMODB),
      Vector(
        "SCHOLARCHAIN_DYNAMODB_RUN_LEDGER_TABLE",
        "SCHOLARCHAIN_DYNAMODB_ENTITY_LINK_CACHE_TABLE",
        "SCHOLARCHAIN_DYNAMODB_QUERY_SESSION_TABLE",
        "SCHOLARCHAIN_DYNAMODB_EVIDENCE_BUNDLE_TABLE",
        "SCHOLARCHAIN_DYNAMODB_ARTIFACT_REGISTRY_TABLE"
      )
    )
    assertEquals(missing(LiveStore.NEPTUNE_QUERY), Vector("SCHOLARCHAIN_NEPTUNE_ENDPOINT"))
    assertEquals(
      missing(LiveStore.NEPTUNE_BULK_LOAD),
      Vector(
        "SCHOLARCHAIN_NEPTUNE_ENDPOINT",
        "SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN",
        "SCHOLARCHAIN_GRAPH_BUCKET"
      )
    )
    assertEquals(missing(LiveStore.S3_VECTORS), Vector("SCHOLARCHAIN_VECTOR_BUCKET"))
    // config-v8: the live idempotency and job stores need both service tables.
    assertEquals(
      missing(LiveStore.DYNAMODB_API),
      Vector("SCHOLARCHAIN_DYNAMODB_IDEMPOTENCY_TABLE", "SCHOLARCHAIN_DYNAMODB_JOBS_TABLE")
    )
    val noRegion = loaded(requiredEnv + ("SCHOLARCHAIN_VECTOR_BUCKET" -> "example-vectors"))
    val errs = noRegion.storage.liveCheck(LiveStore.S3_VECTORS).left.toOption.get
    assertEquals(errs.flatMap(_.envVar), Vector("AWS_REGION"))
    assert(errs.head.message.contains("refuses to start"), errs)
    // A blank value counts as absent.
    assertEquals(
      loaded(requiredEnv + ("SCHOLARCHAIN_RAW_BUCKET" -> "  ")).storage.targets.rawBucket,
      None
    )
  }

  tempDir.test("a file can never set an environment-only target, not even through ${?VAR}") { dir =>
    Vector(
      "scholarchain.storage.rawBucket = \"example-raw\"",
      "scholarchain.storage.region = \"us-east-1\"",
      "scholarchain.storage.neptune.endpoint = \"example.neptune.host\"",
      "scholarchain.storage.neptune.loaderRoleArn = \"arn:aws:iam::000000000000:role/x\"",
      "scholarchain.storage.s3Vectors.vectorBucket = ${?SCHOLARCHAIN_VECTOR_BUCKET}"
    ).zipWithIndex.foreach { (line, i) =>
      val env = overlay(dir, s"target-$i.conf", line) ++ targetsEnv
      val errors = errorsFor(env)
      assertEquals(errors.size, 1, s"$line: $errors")
      assert(errors.head.message.contains("environment-only"), errors)
      assert(errors.head.message.contains("set environment variable"), errors)
      assert(!errors.head.message.contains("example-raw"), errors)
    }
  }

  test("malformed targets and table names are rejected without echoing the value") {
    Vector(
      "AWS_REGION" -> "US_EAST_1",
      "SCHOLARCHAIN_RAW_BUCKET" -> "Bad_Bucket",
      "SCHOLARCHAIN_GRAPH_BUCKET" -> "q9",
      "SCHOLARCHAIN_VECTOR_BUCKET" -> "dotted.vector.bucket",
      "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "https://example.neptune.host:8182",
      "SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN" -> "arn:aws:iam::12:role/x",
      "SCHOLARCHAIN_DYNAMODB_RUN_LEDGER_TABLE" -> "bad table"
    ).foreach { (name, value) =>
      val errors = errorsFor(requiredEnv + (name -> value))
      assertEquals(errors.map(_.envVar), Vector(Some(name)), s"$name=$value")
      assert(!errors.head.message.contains(value), errors)
    }
    val dup = errorsFor(
      requiredEnv ++ tablesEnv + ("SCHOLARCHAIN_DYNAMODB_QUERY_SESSION_TABLE" -> "example-run-ledger")
    )
    assert(dup.exists(_.message.contains("must name different tables")), dup)
    // config-v8: a service table may not reuse another table's name either.
    val dupService = errorsFor(
      requiredEnv ++ tablesEnv + ("SCHOLARCHAIN_DYNAMODB_JOBS_TABLE" -> "example-idempotency")
    )
    assert(dupService.exists(_.message.contains("must name different tables")), dupService)
  }

  test("storage integer settings are range-checked at their bounds") {
    Vector(
      ("SCHOLARCHAIN_NEPTUNE_PORT", 1, 65535),
      ("SCHOLARCHAIN_NEPTUNE_QUERY_TIMEOUT_MS", 100, 600000),
      ("SCHOLARCHAIN_NEPTUNE_MAX_PATH_DEPTH", 1, 6),
      ("SCHOLARCHAIN_NEPTUNE_MAX_RESULT_LIMIT", 1, 100),
      ("SCHOLARCHAIN_DYNAMODB_BATCH_SIZE", 1, 25),
      ("SCHOLARCHAIN_S3_VECTORS_BATCH_SIZE", 1, 500),
      ("SCHOLARCHAIN_S3_VECTORS_MAX_TOP_K", 1, 30),
      ("SCHOLARCHAIN_STORAGE_RETRY_MAX_ATTEMPTS", 1, 20),
      ("SCHOLARCHAIN_STORAGE_API_CALL_TIMEOUT_MS", 100, 600000)
    ).foreach { (name, lo, hi) =>
      // retrieval.maxPathDepth (6) must not exceed the Neptune bound, so lower it with the bound.
      // Since config-v7 the same holds for retrieval.graphLimit (Neptune result limit),
      // retrieval.vectorLimit (S3 Vectors top-K), and retrieval.graphTimeoutMs (query timeout).
      val base = requiredEnv ++ Map(
        "SCHOLARCHAIN_RETRIEVAL_MAX_PATH_DEPTH" -> "1",
        "SCHOLARCHAIN_RETRIEVAL_GRAPH_LIMIT" -> "1",
        "SCHOLARCHAIN_RETRIEVAL_VECTOR_LIMIT" -> "1",
        "SCHOLARCHAIN_RETRIEVAL_GRAPH_TIMEOUT_MS" -> "100"
      )
      assert(load(base + (name -> lo.toString)).isRight, s"$name=$lo")
      assert(load(base + (name -> hi.toString)).isRight, s"$name=$hi")
      Vector(lo - 1, hi + 1).foreach { v =>
        val errors = errorsFor(base + (name -> v.toString))
        assertEquals(errors.map(_.envVar), Vector(Some(name)), s"$name=$v")
      }
    }
  }

  test("cross checks: backoff order, poll interval, and the retrieval path bound") {
    val backoff = errorsFor(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_STORAGE_RETRY_BASE_BACKOFF_MS" -> "800",
        "SCHOLARCHAIN_STORAGE_RETRY_MAX_BACKOFF_MS" -> "400"
      )
    )
    assertEquals(backoff.map(_.envVar), Vector(Some("SCHOLARCHAIN_STORAGE_RETRY_MAX_BACKOFF_MS")))
    val poll = errorsFor(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_NEPTUNE_LOAD_POLL_INTERVAL_MS" -> "600000",
        "SCHOLARCHAIN_NEPTUNE_LOAD_TIMEOUT_MS" -> "60000"
      )
    )
    assertEquals(poll.map(_.envVar), Vector(Some("SCHOLARCHAIN_NEPTUNE_LOAD_TIMEOUT_MS")))
    val depth = errorsFor(requiredEnv + ("SCHOLARCHAIN_NEPTUNE_MAX_PATH_DEPTH" -> "4"))
    assertEquals(depth.map(_.envVar), Vector(Some("SCHOLARCHAIN_RETRIEVAL_MAX_PATH_DEPTH")))
    assert(depth.head.message.contains("scholarchain.storage.neptune.maxPathDepth"), depth)
  }

  tempDir.test("file-only storage keys: jitter, TTL, and distinct index names are validated") {
    dir =>
      Vector(
        "scholarchain.storage.retry.jitter = \"decorrelated\"",
        "scholarchain.storage.dynamodb.querySessionTtlSeconds = 60",
        "scholarchain.storage.s3Vectors.indexes.paperAbstract = \"researcher-profile-v1\"",
        "scholarchain.storage.s3Vectors.indexes.collaborationPath = \"Paths_V1\""
      ).zipWithIndex.foreach { (line, i) =>
        val errors = errorsFor(overlay(dir, s"file-only-$i.conf", line))
        assertEquals(errors.size, 1, s"$line: $errors")
        assertEquals(errors.head.envVar, None, line)
      }
      val none = loaded(overlay(dir, "none.conf", "scholarchain.storage.retry.jitter = \"none\""))
      assertEquals(none.storage.retry.jitter, JitterMode.NONE)
  }

  test("load.outputRoot never lies inside, contains, or equals the Spark output root") {
    Vector("target/graph", "target/graph/load", "target", "evaluation/load", "target/../x")
      .foreach { bad =>
        val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_LOAD_OUTPUT_ROOT" -> bad))
        assertEquals(errors.map(_.envVar), Vector(Some("SCHOLARCHAIN_LOAD_OUTPUT_ROOT")), bad)
      }
    assertEquals(
      loaded(requiredEnv + ("SCHOLARCHAIN_LOAD_OUTPUT_ROOT" -> "target/load-alt")).load.outputRoot,
      "target/load-alt"
    )
  }

  tempDir.test("config-v4 storage keys are rejected with their replacement") { dir =>
    Vector(
      "scholarchain.neptune.port = 8182" -> "scholarchain.storage.neptune.port",
      "scholarchain.application.region = \"us-east-1\"" -> "scholarchain.storage.region",
      "scholarchain.s3Vectors.indexes.researchers = \"r\"" ->
        "scholarchain.storage.s3Vectors.indexes.researcherProfile",
      "scholarchain.dynamodb.evidenceTable = \"t\"" -> "scholarchain.storage.dynamodb.tables.evidenceBundle",
      "scholarchain.dynamodb.metricsTable = \"t\"" -> "RunLedger"
    ).zipWithIndex.foreach { case ((line, expected), i) =>
      val errors = errorsFor(overlay(dir, s"v4-$i.conf", line))
      assertEquals(errors.size, 1, s"$line: $errors")
      assert(errors.head.message.contains("removed in config-v5"), errors)
      assert(errors.head.message.contains(expected), errors)
    }
    Vector("SCHOLARCHAIN_DYNAMODB_METRICS_TABLE", "SCHOLARCHAIN_DYNAMODB_EVIDENCE_TABLE").foreach {
      n =>
        val errors = errorsFor(requiredEnv + (n -> "x"))
        assertEquals(errors.map(_.envVar), Vector(Some(n)))
        assert(errors.head.message.contains(s"Unset $n"), errors)
    }
  }

  test("retry backoff ceiling doubles from the base and is capped, without overflow") {
    val p = RetryPolicy(5, 200L, 5000L, JitterMode.FULL)
    assertEquals(
      (1 to 6).map(p.backoffCeilingMs).toVector,
      Vector(200L, 400L, 800L, 1600L, 3200L, 5000L)
    )
    assertEquals(p.backoffCeilingMs(0), 0L)
    assertEquals(p.backoffCeilingMs(Int.MaxValue), 5000L)
    assertEquals(RetryPolicy(5, 300000L, 300000L, JitterMode.NONE).backoffCeilingMs(63), 300000L)
  }
