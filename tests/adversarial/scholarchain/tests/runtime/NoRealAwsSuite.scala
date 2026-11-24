package scholarchain.tests.runtime

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.*
import scholarchain.rag.runtime.llm.{BedrockClient, LlmProviders}
import scholarchain.storage.graph.{GraphAccess, NeptuneGraphStore}
import scholarchain.storage.keyvalue.{KeyValueTables, LiveDynamoBackend}
import scholarchain.storage.objectstore.S3ObjectBackend
import scholarchain.storage.service.{ServiceStores, SqsJobQueue}
import scholarchain.storage.vector.S3VectorsBackend

/** Phase 11 step 1, item 6 (carried item Q2): no test in the repository can reach real AWS.
  *
  * Two independent arguments, both checked here:
  *   1. Dynamic: the configuration every test builds (an explicit environment map, never the
  *      process environment) holds no Region, no AWS target, and no emulator profile, and selects
  *      local backends. With it, every live AWS factory refuses before an SDK client exists.
  *   2. Static: every test source that reads the process environment, starts a process, names an
  *      AWS endpoint or credentials provider, or calls a live AWS factory is in a reviewed list
  *      with the reason it cannot reach AWS. A new file that does so fails this suite until
  *      reviewed.
  *
  * The one test that can reach AWS by design is LiveAwsSuite (storage-engineer): tagged `AwsLive`,
  * excluded by the build unless SCHOLARCHAIN_AWS_LIVE_TESTS=1 when sbt starts, and skipped by its
  * own `assume` unless the same variable is set in the test JVM.
  */
class NoRealAwsSuite extends munit.FunSuite:
  // Reading every test source under a loaded machine took 33 s in one sbt check (default 30 s).
  override val munitTimeout = scala.concurrent.duration.Duration(300, "s")
  private val cfg = RtFixtures.config

  test("the test configuration has no Region, no AWS target, no emulator, and local backends") {
    val t = cfg.storage.targets
    assertEquals(t.region, None)
    assertEquals(t.vectorBucket, None)
    assert(!cfg.emulator.active)
    assertEquals(cfg.switches.graphBackend, GraphBackend.LOCAL)
    assertEquals(cfg.switches.vectorBackend, VectorBackend.INPROCESS)
    assertEquals(cfg.switches.stores, StoreBackend.LOCAL)
    assertEquals(cfg.switches.queue, QueueBackend.LOCAL)
    assert(cfg.switches.llmProvider != LlmProvider.FAKE)
  }

  test("with the test configuration every live AWS factory refuses before building a client") {
    val s = cfg.storage
    val e = cfg.emulator
    val refusals: Seq[(String, Either[Any, Any])] = Seq(
      "S3ObjectBackend.create" -> S3ObjectBackend.create(s, e),
      "LiveDynamoBackend.create" -> LiveDynamoBackend.create(s, e),
      "KeyValueTables.live" -> KeyValueTables.live(s, e),
      "S3VectorsBackend.create" -> S3VectorsBackend.create(s, e),
      "NeptuneGraphStore.create" -> NeptuneGraphStore.create(s, GraphAccess.READ, e),
      "SqsJobQueue.create" -> SqsJobQueue.create(cfg),
      "ServiceStores.aws" -> ServiceStores.aws(cfg),
      "BedrockClient.create" -> BedrockClient.create(cfg, Map.empty),
      "LlmProviders.create" -> LlmProviders.create(cfg, Map.empty)
    )
    refusals.foreach((name, r) => assert(r.isLeft, s"$name built a client: $r"))
    // The refusals name environment variables (what a live run would have to set).
    val vars = S3ObjectBackend.create(s, e).left.toOption.get.flatMap(_.envVar).toSet
    assert(vars.contains("AWS_REGION"), vars)
  }

  // ---- static review of every test source ------------------------------------------------------

  private def testSources: Vector[Path] =
    val root = RtFixtures.repoRoot
    val dirs = Files
      .list(root.resolve("modules"))
      .iterator
      .asScala
      .map(_.resolve("src/test"))
      .filter(Files.isDirectory(_))
      .toVector ++
      // The tests project's source roots only (tests/target holds many generated files).
      Vector("contracts", "integration", "end-to-end", "adversarial")
        .map(d => root.resolve("tests").resolve(d))
        .filter(Files.isDirectory(_))
    dirs.flatMap { d =>
      val w = Files.walk(d)
      try
        w.iterator.asScala
          .filter(p =>
            Files.isRegularFile(p) && p.toString.endsWith(".scala") &&
              !root.relativize(p).toString.split('/').contains("target")
          )
          .toVector
      finally w.close()
    }

  private def rel(p: Path): String = RtFixtures.repoRoot.relativize(p).toString

  // Patterns are assembled from parts so that this file does not match its own patterns.
  private val envRead = Seq("sys" + ".env", "System" + ".getenv", "loadFromProcess" + "Environment")
  private val processStart = Seq("Process" + "Builder", "getRuntime" + ".exec")
  private val awsEndpoint = Seq("amazonaws" + ".com", "Credentials" + "Provider")
  private val liveFactory = (
    "(KeyValueTables\\.live|S3ObjectBackend\\.(create|store|client)|LiveDynamoBackend\\." +
      "(create|client)|S3VectorsBackend\\.(create|store|client)|NeptuneGraphStore\\.create|" +
      "SqsJobQueue\\.(create|client)|ServiceStores\\.aws|SdkNeptuneDataClient\\.sdkClient|" +
      "BedrockClient\\.create|[A-Za-z0-9]+Client\\.builder\\(\\))"
  ).r

  /** Reviewed files and why each cannot reach AWS (owner in brackets). */
  private val reviewed: Map[String, String] = Map(
    "modules/storage/src/test/scala/scholarchain/storage/LiveAdapterSuite.scala" ->
      "[storage-engineer] refusal tests; LiveAwsSuite is AwsLive-tagged and assume()-guarded",
    "modules/storage/src/test/scala/scholarchain/storage/EmulatorClientSuite.scala" ->
      "[storage-engineer] builds SDK clients and inspects their settings; makes no call",
    "modules/storage/src/test/scala/scholarchain/storage/NeptuneAdapterSuite.scala" ->
      "[storage-engineer] factory refusals only; the Neptune data client is a fake",
    "modules/rag/src/test/scala/scholarchain/rag/runtime/LlmAdapterSuite.scala" ->
      "[rag-engineer] BedrockClient over a fake runtime client; create() asserted to refuse",
    "modules/core/src/test/scala/scholarchain/core/StorageConfigSuite.scala" ->
      "[domain-engineer] a Neptune host name as a configuration value; no client",
    "modules/core/src/test/scala/scholarchain/core/ServiceConfigSuite.scala" ->
      "[domain-engineer] a real S3 endpoint as a value the emulator profile must refuse; no client",
    "modules/entity-resolution/src/test/scala/scholarchain/entityresolution/PuritySuite.scala" ->
      "[entity-resolution-engineer] the text appears as a forbidden pattern of a source scan",
    "modules/entity-resolution-llm/src/test/scala/scholarchain/entityresolutionllm/" +
      "ModuleBoundarySuite.scala" ->
      "[entity-resolution-engineer] the text appears as a forbidden pattern of a source scan",
    "modules/spark/src/test/scala/scholarchain/spark/SparkSubmitEntrySuite.scala" ->
      "[spark-engineer] child JVM with every SCHOLARCHAIN_* variable removed and file:// paths",
    "tests/adversarial/scholarchain/tests/runtime/NoRealAwsSuite.scala" ->
      "[test-engineer] this suite: calls the live factories only to assert that they refuse",
    "tests/integration/scholarchain/tests/emulator/EmulatorProfile.scala" ->
      ("[test-engineer] emulator profile: enabled only by SCHOLARCHAIN_ENVIRONMENT=emulator; " +
        "loopback endpoints from emulator-profile.properties (checked below); static dummy keys"),
    "tests/integration/scholarchain/tests/emulator/AwsEmulatorSuite.scala" ->
      ("[test-engineer] emulator suite: munitIgnore unless SCHOLARCHAIN_ENVIRONMENT=emulator; " +
        "every client comes from the emulator profile (loopback endpoint overrides)")
  )

  test("the emulator test profile names only loopback endpoints and no credential") {
    val f = RtFixtures.repoRoot.resolve("tests/integration/emulator/emulator-profile.properties")
    val p = java.util.Properties()
    val in = Files.newBufferedReader(f, StandardCharsets.UTF_8)
    try p.load(in)
    finally in.close()
    val urls = p.stringPropertyNames.asScala.toVector.sorted.collect {
      case k if p.getProperty(k).trim.matches("(?i)https?://.*") => k -> p.getProperty(k).trim
    }
    assert(urls.map(_._1).contains("endpoint"), urls)
    urls.foreach { (k, u) =>
      val host = java.net.URI.create(u).getHost
      assert(Set("127.0.0.1", "localhost", "::1", "[::1]").contains(host), s"$k -> $u")
    }
    val keys = p.stringPropertyNames.asScala.map(_.toLowerCase(java.util.Locale.ROOT))
    assert(!keys.exists(k => k.contains("secret") || k.contains("accesskey")), keys)
    // The emulator suite never builds a client unless the emulator environment is selected.
    val suite = Files.readString(
      RtFixtures.repoRoot
        .resolve("tests/integration/scholarchain/tests/emulator/AwsEmulatorSuite.scala")
    )
    assert(suite.contains("override def munitIgnore: Boolean = !EmulatorProfile.enabled"))
    val profile = Files.readString(
      RtFixtures.repoRoot
        .resolve("tests/integration/scholarchain/tests/emulator/EmulatorProfile.scala")
    )
    assert(profile.contains("sys.env.get(\"SCHOLARCHAIN_ENVIRONMENT\").contains(\"emulator\")"))
  }

  private def hits(text: String): Vector[String] =
    (envRead ++ processStart ++ awsEndpoint).filter(text.contains).toVector ++
      liveFactory.findAllIn(text).toVector.distinct

  test("every test source that could reach AWS or the process environment is reviewed") {
    val sources = testSources
    assert(sources.size > 50, s"found only ${sources.size} test sources")
    val flagged = sources.flatMap { p =>
      val h = hits(String(Files.readAllBytes(p), StandardCharsets.UTF_8))
      Option.when(h.nonEmpty)(rel(p) -> h)
    }.toMap
    val unreviewed = flagged.keySet -- reviewed.keySet
    assert(
      unreviewed.isEmpty,
      unreviewed.toVector.sorted.map(f => s"$f: ${flagged(f).mkString(", ")}").mkString("\n")
    )
    // The list does not rot: every reviewed file still exists and still needs the review.
    val stale = reviewed.keySet -- flagged.keySet
    assert(stale.isEmpty, s"reviewed but no longer flagged: $stale")
  }

  test("the only live AWS suite is AwsLive-tagged and guarded by SCHOLARCHAIN_AWS_LIVE_TESTS") {
    val liveTagged = testSources.filter(p =>
      String(Files.readAllBytes(p), StandardCharsets.UTF_8).contains("\"AwsLive\"")
    )
    assertEquals(
      liveTagged.map(rel),
      Vector("modules/storage/src/test/scala/scholarchain/storage/LiveAdapterSuite.scala")
    )
    val text = String(Files.readAllBytes(liveTagged.head), StandardCharsets.UTF_8)
    assert(text.contains("assume(sys.env.get(\"SCHOLARCHAIN_AWS_LIVE_TESTS\").contains(\"1\")"))
    // Every live test in it carries the tag.
    val liveTests = "test\\(\"live [^\"]*\"\\.tag\\(Live\\)\\)".r.findAllIn(text).size
    val allLive = "test\\(\"live ".r.findAllIn(text).size
    assertEquals(liveTests, allLive)
    assert(allLive >= 1)
    // The build excludes the tag unless the variable is exactly "1" when sbt starts.
    val policy = Files.readString(RtFixtures.repoRoot.resolve("project/BuildPolicy.scala"))
    assert(policy.contains("--exclude-tags=$AwsLiveTag"), "BuildPolicy no longer excludes AwsLive")
    assert(policy.contains("sys.env.get(AwsLiveTestsEnv).contains(\"1\")"))
  }

  test("the child JVM of SparkSubmitEntrySuite gets no SCHOLARCHAIN_* variable") {
    val f = RtFixtures.repoRoot.resolve(
      "modules/spark/src/test/scala/scholarchain/spark/SparkSubmitEntrySuite.scala"
    )
    val text = Files.readString(f)
    assert(text.contains("removeIf(_.startsWith(\"SCHOLARCHAIN_\"))"))
  }
