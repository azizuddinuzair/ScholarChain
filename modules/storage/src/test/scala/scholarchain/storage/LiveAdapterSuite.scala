package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.ConfigLoader
import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.aws.AwsClients.NoEmulator
import scholarchain.storage.keyvalue.*
import scholarchain.storage.objectstore.*

/** Live adapters refuse to start without configuration (no AWS call is made: they fail before a
  * client is built), and the storage sources hardcode no AWS targets.
  */
class LiveAdapterSuite extends munit.FunSuite:

  test("the live S3 adapter refuses to start without the Region and the four bucket names") {
    val r = S3ObjectBackend.create(storage, NoEmulator)
    val vars = r.left.toOption.get.flatMap(_.envVar).toSet
    assertEquals(
      vars,
      Set(
        "AWS_REGION",
        "SCHOLARCHAIN_RAW_BUCKET",
        "SCHOLARCHAIN_CURATED_BUCKET",
        "SCHOLARCHAIN_GRAPH_BUCKET",
        "SCHOLARCHAIN_RAG_BUCKET"
      )
    )
    assert(S3ObjectBackend.store(storage, NoEmulator).isLeft)
  }

  test("the live DynamoDB adapter refuses to start without the Region and the five table names") {
    val r = LiveDynamoBackend.create(storage, NoEmulator)
    assertEquals(
      r.left.toOption.get.flatMap(_.envVar).toSet,
      Set(
        "AWS_REGION",
        "SCHOLARCHAIN_DYNAMODB_RUN_LEDGER_TABLE",
        "SCHOLARCHAIN_DYNAMODB_ENTITY_LINK_CACHE_TABLE",
        "SCHOLARCHAIN_DYNAMODB_QUERY_SESSION_TABLE",
        "SCHOLARCHAIN_DYNAMODB_EVIDENCE_BUNDLE_TABLE",
        "SCHOLARCHAIN_DYNAMODB_ARTIFACT_REGISTRY_TABLE"
      )
    )
    assert(KeyValueTables.live(storage, NoEmulator).isLeft)
  }

  test("a partly configured adapter still refuses, naming only what is missing") {
    val env = MinimalEnv ++ Map(
      "AWS_REGION" -> "eu-west-1",
      "SCHOLARCHAIN_RAW_BUCKET" -> "example-raw-bucket",
      "SCHOLARCHAIN_CURATED_BUCKET" -> "example-curated-bucket",
      "SCHOLARCHAIN_GRAPH_BUCKET" -> "example-graph-bucket",
      "SCHOLARCHAIN_DYNAMODB_RUN_LEDGER_TABLE" -> "example-run-ledger"
    )
    val cfg =
      ConfigLoader.load(env, repoRoot).fold(es => fail(es.map(_.message).mkString("; ")), identity)
    assertEquals(
      S3ObjectBackend.create(cfg.storage, cfg.emulator).left.toOption.get.flatMap(_.envVar),
      Vector("SCHOLARCHAIN_RAG_BUCKET")
    )
    assertEquals(LiveDynamoBackend.create(cfg.storage, cfg.emulator).left.toOption.get.size, 4)
  }

  test("storage sources hardcode no Region, endpoint, ARN, account ID, or bucket") {
    val main = repoRoot.resolve("modules/storage/src/main")
    val sources = Files.walk(main).iterator.asScala.filter(_.toString.endsWith(".scala")).toVector
    assert(sources.nonEmpty)
    val forbidden = Vector(
      "[a-z]{2}-(north|south|east|west|central|northeast|southeast)-[0-9]".r,
      "arn:aws".r,
      "amazonaws\\.com".r,
      "\\b[0-9]{12}\\b".r,
      "s3://[a-z0-9]".r
    )
    for
      p <- sources
      text = String(Files.readAllBytes(p), StandardCharsets.UTF_8)
      re <- forbidden
    do assert(re.findFirstIn(text).isEmpty, s"$p matches $re")
  }

/** Live AWS tests: tagged AwsLive (excluded unless SCHOLARCHAIN_AWS_LIVE_TESTS=1 when sbt starts)
  * and skipped unless the variable is set. Bounded: one tiny object and one disposable session row.
  * Nothing is deleted; the object key is fixed, so a rerun reports Unchanged.
  */
class LiveAwsSuite extends munit.FunSuite:
  private val Live = new munit.Tag("AwsLive")

  private def liveConfig() =
    assume(sys.env.get("SCHOLARCHAIN_AWS_LIVE_TESTS").contains("1"), "live AWS tests are disabled")
    ConfigLoader
      .loadFromProcessEnvironment()
      .fold(es => fail(es.map(_.message).mkString("; ")), identity)

  test("live S3: put twice (second Unchanged) and read back".tag(Live)) {
    val cfg = liveConfig()
    val s = S3ObjectBackend
      .store(cfg.storage, cfg.emulator)
      .fold(es => fail(es.map(_.message).mkString("; ")), identity)
    val l =
      S3Layout.logKey(GraphRunId, "live-test/probe.txt").fold(es => fail(es.mkString), identity)
    val p = ObjectProvenance(GraphRunId, "s3-layout-v1", "storage-live-test")
    val b = "probe".getBytes(StandardCharsets.UTF_8)
    val first = s.put(l, b, p)
    assert(
      first.isInstanceOf[PutResult.Written] || first.isInstanceOf[PutResult.Unchanged],
      first.toString
    )
    assert(s.put(l, b, p).isInstanceOf[PutResult.Unchanged])
    assertEquals(s.get(l).map(_.map(_.byteArray.toVector)), Right(Some(b.toVector)))
  }

  test("live DynamoDB: a disposable QuerySession row round-trips".tag(Live)) {
    val cfg = liveConfig()
    val t =
      KeyValueTables
        .live(cfg.storage, cfg.emulator)
        .fold(es => fail(es.map(_.message).mkString("; ")), identity)
    val s = session("qry-live-test")
    val w = t.querySession.put(s)
    assert(
      w == WriteOutcome.Written || w == WriteOutcome.Unchanged || w == WriteOutcome.Updated,
      w.toString
    )
    assertEquals(t.querySession.get(ItemKey(s.queryId, "session")), Right(Some(s)))
  }
