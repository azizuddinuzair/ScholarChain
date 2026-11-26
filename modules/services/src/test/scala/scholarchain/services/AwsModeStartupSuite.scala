package scholarchain.services

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import scholarchain.core.api.ApiPaths
import scholarchain.core.config.*
import scholarchain.core.embedding.*
import scholarchain.core.ids.TextHash
import scholarchain.core.model.SourceType
import scholarchain.core.storage.*
import scholarchain.services.app.*
import scholarchain.services.compose.*
import scholarchain.services.http.*
import scholarchain.services.resilience.GuardedGraphStore
import scholarchain.storage.Retrier
import scholarchain.storage.graph.GraphStore
import scholarchain.storage.keyvalue.KeyValueTables
import scholarchain.storage.objectstore.{ObjectProvenance, ObjectStore}
import scholarchain.storage.service.*
import scholarchain.storage.vector.{InProcessVectorStore, VectorRecordV2, VectorSubsetSnapshot}

/** AWS-mode start-up of the API services (Phase 14 window repair 03, R1): with graph backend
  * neptune, stores aws, vector backend inprocess and vector-subset source s3, and no local graph
  * folder or local vector directory, evidence-graph-api and query-api load their graph run from the
  * S3 manifest, the graph port from Neptune, the vector subset and texts from S3, and the audit
  * store from DynamoDB, and `/readyz` turns 200. A missing manifest or an unreachable Neptune keeps
  * `/readyz` at 503 with `failed`. Fakes only (in-memory S3, Neptune, DynamoDB); no AWS call.
  */
class AwsModeStartupSuite extends munit.FunSuite:
  private val RunHex = GraphFixture.Run.stripPrefix("sc:run:")
  private val Prefix = s"vector-subsets/run_id=$RunHex/"
  private val ManifestKey = Prefix + VectorSubsetContract.ManifestFileName
  private val RagBucket = "scholarchain-test-rag"

  private def deleteTree(d: Path): Unit =
    if Files.exists(d) then
      Files.walk(d).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))

  private val tmp = FunFixture[Path](_ => Files.createTempDirectory("sc-aws-mode"), deleteTree)

  /** The task environment of the course deployment, minus every local graph or vector folder. */
  private def awsConfig(runtimeRoot: Path): ScholarChainConfig =
    ConfigLoader
      .load(
        Fixtures.MinimalEnv ++ Map(
          "SCHOLARCHAIN_GRAPH_BACKEND" -> "neptune",
          "SCHOLARCHAIN_STORES" -> "aws",
          "SCHOLARCHAIN_VECTOR_BACKEND" -> "inprocess",
          "SCHOLARCHAIN_VECTOR_SUBSET_SOURCE" -> "s3",
          "SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY" -> ManifestKey,
          "SCHOLARCHAIN_RAG_BUCKET" -> RagBucket,
          "SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT" -> runtimeRoot.toString
        ),
        Fixtures.repoRoot
      )
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), identity)

  /** An in-memory RAG bucket holding a vector-subset snapshot of the fixture graph run, written
    * with the configured model version and dimension (no vectors), under [[Prefix]].
    */
  private def ragBucket(config: ScholarChainConfig, scratch: Path): ObjectStore =
    val expect = InProcessVectorStore.expectations(config)
    val index = config.storage.s3Vectors.indexes.researcherProfile
    val dt = VectorDocumentType.RESEARCHER_PROFILE
    val text = "researcher profile of openalex:A1001"
    val hash = TextHash.of(text)
    val v1 = VectorMetadata(
      "openalex:A1001",
      config.spark.allYearsWindowId,
      dt,
      SourceType.DBLP,
      expect.embeddingModelVersion,
      hash,
      s"s3://$RagBucket/texts/$index/run_id=$RunHex/${hash.stripPrefix("sha256:")}.json",
      "sc:run:" + Fixtures.sha("embedding-run")
    )
    val record = VectorRecordV2(
      VectorMetadataContract.keyOf(v1).fold(e => fail(e.message), identity),
      Vector.tabulate(expect.dimension)(i => if i == 0 then 1f else 0f),
      VectorMetadataV2Contract.fromV1(v1, RagBucket).fold(es => fail(es.toString), identity)
    )
    val snap = scratch.resolve("snapshot")
    VectorSubsetSnapshot
      .write(
        snap,
        VectorSubsetSnapshot.Header(
          "sc:run:" + Fixtures.sha("embedding-run"),
          Fixtures.sha("embedding-manifest"),
          GraphFixture.Run,
          expect.embeddingModelVersion,
          expect.dimension,
          "vector-subset-selection-v1",
          "sha256:" + Fixtures.sha("selection"),
          10,
          "2026-11-25T00:00:00Z"
        ),
        Vector((index, dt, Vector(record)))
      )
      .fold(e => fail(e), identity)
    val (objects, _) = ObjectStore.inMemory(config.storage.retry)
    val prov = ObjectProvenance(GraphFixture.Run, "vector-subset-v1", "vector-subset/test")
    Files.walk(snap).filter(Files.isRegularFile(_)).forEach { p =>
      objects.put(
        S3Location(BucketRole.RAG, Prefix + snap.relativize(p).toString),
        Files.readAllBytes(p),
        prov
      )
    }
    deleteTree(snap)
    objects

  private final class FakeEmbedder(val embeddingModelVersion: String, val dimension: Int)
      extends Embedder:
    def embed(
        texts: Vector[String],
        inputType: EmbeddingInputType
    ): Either[EmbeddingFailure, EmbeddingBatch] =
      Left(EmbeddingFailure.Permanent("not called at start-up"))

  /** Fake start-up ports that count how often each live dependency is opened. */
  private final class Ports(config: ScholarChainConfig, objects: Either[String, ObjectStore]):
    val s3Opens = AtomicInteger(0)
    val neptuneOpens = AtomicInteger(0)
    val tablesOpens = AtomicInteger(0)
    @volatile var neptune: Either[String, GraphStore] = Right(GraphFixture.graph())
    private val expect = InProcessVectorStore.expectations(config)
    val ports: StartupPorts = StartupPorts(
      () =>
        s3Opens.incrementAndGet()
        objects
      ,
      () =>
        neptuneOpens.incrementAndGet()
        neptune
      ,
      () =>
        tablesOpens.incrementAndGet()
        Right(KeyValueTables.inMemory(config.storage.dynamodb, config.storage.retry)._1)
      ,
      _ => Right(FakeEmbedder(expect.embeddingModelVersion, expect.dimension))
    )

  private final class Env(config: ScholarChainConfig):
    val logBuffer = ByteArrayOutputStream()
    private val out = PrintStream(logBuffer, true, StandardCharsets.UTF_8)
    val graphLog = JsonLog(ServiceName.EVIDENCE_GRAPH_API, out)
    val queryLog = JsonLog(ServiceName.QUERY_API, out)
    private val tp = config.api.threadPool
    val pool = Pools.bounded("aws-mode-test", tp.maxThreads, tp.maxQueuedRequests)
    val breakers: Breakers = ServiceRuntime.breakers(config)
    val token: String = "test-token-" + Fixtures.sha("aws-mode").take(24)
    val auth: BearerAuth = BearerAuth.of(token).toOption.get
    def logs: String = logBuffer.toString(StandardCharsets.UTF_8)

  private def noLocalFolders(config: ScholarChainConfig): Unit =
    assertEquals(config.switches.graphBackend, GraphBackend.NEPTUNE)
    assertEquals(config.switches.stores, StoreBackend.AWS)
    assertEquals(config.switches.vectorBackend, VectorBackend.INPROCESS)
    assertEquals(config.vectorSubset.serving.source, SubsetSource.S3)
    assertEquals(config.vectorSubset.serving.localDir, None)

  /** evidence-graph-api as `EvidenceGraphApiMain` composes it, over the given ports. */
  private def startEvidenceGraphApi(
      config: ScholarChainConfig,
      ports: StartupPorts,
      env: Env
  ): (ServiceServer, Int, AtomicReference[Loaded[GraphView]]) =
    val audit = ServiceRuntime
      .audit(config, "svc-test", writes = false, ports)
      .fold(e => fail(e), identity)
    val loaded = AtomicReference[Loaded[GraphView]](Loaded.Loading)
    val graph = () =>
      loaded.get match
        case Loaded.Ready(g) => Right(g)
        case other           => Left(ServiceRuntime.notReady(other))
    val svc =
      EvidenceGraphService(
        config,
        graph,
        audit.reader,
        Downstream(config.api, env.pool, env.graphLog),
        GraphExplorer(config)
      )
    val server = ServiceServer(
      ServiceName.EVIDENCE_GRAPH_API,
      config.api,
      Routes.evidenceGraphApi(svc),
      env.auth,
      RateLimiter(config.api.rateLimit),
      ServiceMetrics(ServiceName.EVIDENCE_GRAPH_API),
      env.graphLog,
      () =>
        ServiceRuntime.evidenceGraphApiReadiness(
          loaded.get,
          env.pool,
          config.api.timeouts.storeMs,
          audit.reader
        ),
      () => Vector.empty
    )
    val port = server.start(0)
    ServiceMain.loadInto(loaded, env.graphLog, "trace-test", "graph") {
      ServiceRuntime
        .loadGraph(config, ports)
        .map((g, runId) =>
          GraphView(
            GuardedGraphStore(g, env.breakers.graph, env.pool, config.retrieval.graphTimeoutMs),
            runId
          )
        )
    }
    (server, port, loaded)

  tmp.test("evidence-graph-api in AWS mode becomes ready with no local folder") { dir =>
    val config = awsConfig(dir.resolve("runtime"))
    noLocalFolders(config)
    val fakes = Ports(config, Right(ragBucket(config, dir)))
    val env = Env(config)
    val (server, port, loaded) = startEvidenceGraphApi(config, fakes.ports, env)
    try
      loaded.get match
        case Loaded.Ready(g) => assertEquals(g.graphRunId, GraphFixture.Run)
        case other           => fail(s"graph not loaded: $other\n${env.logs}")
      assertEquals(fakes.s3Opens.get, 1)
      assertEquals(fakes.neptuneOpens.get, 1)
      assertEquals(fakes.tablesOpens.get, 1)
      val ready = TestHttp.send(port, "GET", "/readyz")
      assertEquals(ready.status, 200, ready.body)
      assertEquals(ready.json("status").str, "ready")
      assertEquals(ready.json("checks")("graph").str, "ok")
      assertEquals(ready.json("checks")("audit").str, "ok")
      val node = TestHttp.send(
        port,
        "GET",
        ApiPaths.node(GraphFixture.Ada),
        None,
        Seq("Authorization" -> s"Bearer ${env.token}")
      )
      assertEquals(node.status, 200, node.body)
      assert(!env.logs.contains("SCHOLARCHAIN_VECTOR_SUBSET_DIR"), env.logs)
    finally
      server.stop()
      env.pool.shutdownNow()
  }

  tmp.test("evidence-graph-api in AWS mode: an absent S3 manifest keeps /readyz at 503") { dir =>
    val config = awsConfig(dir.resolve("runtime"))
    val (empty, _) = ObjectStore.inMemory(config.storage.retry)
    val fakes = Ports(config, Right(empty))
    val env = Env(config)
    val (server, port, loaded) = startEvidenceGraphApi(config, fakes.ports, env)
    try
      loaded.get match
        case Loaded.Failed(reason) => assert(clue(reason).contains("absent"))
        case other                 => fail(s"expected a failed load, got $other")
      assertEquals(fakes.neptuneOpens.get, 0)
      val r = TestHttp.send(port, "GET", "/readyz")
      assertEquals(r.status, 503, r.body)
      assertEquals(r.json("checks")("graph").str, "failed")
      assert(env.logs.contains("load-failed"), env.logs)
    finally
      server.stop()
      env.pool.shutdownNow()
  }

  tmp.test("evidence-graph-api in AWS mode: a Neptune that cannot be opened keeps 503") { dir =>
    val config = awsConfig(dir.resolve("runtime"))
    val fakes = Ports(config, Right(ragBucket(config, dir)))
    fakes.neptune = Left("SCHOLARCHAIN_NEPTUNE_ENDPOINT is not set")
    val env = Env(config)
    val (server, port, loaded) = startEvidenceGraphApi(config, fakes.ports, env)
    try
      assertEquals(loaded.get, Loaded.Failed("SCHOLARCHAIN_NEPTUNE_ENDPOINT is not set"))
      val r = TestHttp.send(port, "GET", "/readyz")
      assertEquals(r.status, 503, r.body)
      assertEquals(r.json("checks")("graph").str, "failed")
    finally
      server.stop()
      env.pool.shutdownNow()
  }

  tmp.test("query-api in AWS mode loads graph, S3 vectors and workflow and becomes ready") { dir =>
    val config = awsConfig(dir.resolve("runtime"))
    noLocalFolders(config)
    val fakes = Ports(config, Right(ragBucket(config, dir)))
    val env = Env(config)
    val audit = ServiceRuntime
      .audit(config, "svc-test", writes = true, fakes.ports)
      .fold(e => fail(e), identity)
    val stores = ServiceStores.over(
      InMemoryVersionedTable(),
      InMemoryVersionedTable(),
      Retrier.system(config.storage.retry),
      config.api.idempotencyTtlSeconds,
      config.jobs.recordTtlSeconds
    )
    val queue = InProcessJobQueue(JobQueueSettings.from(config.jobs).copy(receiveWaitSeconds = 0))
    val loaded = AtomicReference[Loaded[(WorkflowEngine, GraphView)]](Loaded.Loading)
    val opts = MainOptions(None, None, semantic = true)
    val server = ServiceServer(
      ServiceName.QUERY_API,
      config.api,
      Vector.empty,
      env.auth,
      RateLimiter(config.api.rateLimit),
      ServiceMetrics(ServiceName.QUERY_API),
      env.queryLog,
      () =>
        ServiceRuntime.workflowReadiness(
          loaded.get,
          opts.semantic,
          env.pool,
          config.api.timeouts.storeMs,
          stores,
          queue,
          audit.reader
        ),
      () => Vector.empty
    )
    val port = server.start(0)
    try
      val loading = TestHttp.send(port, "GET", "/readyz")
      assertEquals(loading.status, 503, loading.body)
      assertEquals(loading.json("checks")("vectors").str, "loading")
      ServiceMain.loadInto(loaded, env.queryLog, "trace-test", "workflow") {
        ServiceRuntime.engine(
          config,
          Map.empty,
          ServiceName.QUERY_API,
          "svc-test",
          opts,
          audit.writer.get,
          env.breakers,
          env.pool,
          env.pool,
          ServiceMetrics(ServiceName.QUERY_API),
          env.queryLog,
          "trace-test",
          fakes.ports
        )
      }
      loaded.get match
        case Loaded.Ready((_, g)) => assertEquals(g.graphRunId, GraphFixture.Run)
        case other                => fail(s"workflow not loaded: $other\n${env.logs}")
      assertEquals(fakes.neptuneOpens.get, 1)
      assert(fakes.s3Opens.get >= 2, "graph run and vector subset both come from S3")
      val ready = TestHttp.send(port, "GET", "/readyz")
      assertEquals(ready.status, 200, ready.body)
      assertEquals(
        ready.json("checks").obj.toMap.map((k, v) => k -> v.str),
        Map(
          "graph" -> "ok",
          "vectors" -> "ok",
          "stores" -> "ok",
          "queue" -> "ok",
          "audit" -> "ok"
        )
      )
      assert(!env.logs.contains("SCHOLARCHAIN_VECTOR_SUBSET_DIR"), env.logs)
    finally
      server.stop()
      env.pool.shutdownNow()
      queue.close()
      stores.close()
      audit.close()
  }

  tmp.test("query-api in AWS mode: an S3 store that cannot be opened keeps /readyz at 503") { dir =>
    val config = awsConfig(dir.resolve("runtime"))
    val fakes = Ports(config, Left("SCHOLARCHAIN_AWS_REGION is not set"))
    val env = Env(config)
    val loaded = AtomicReference[Loaded[(WorkflowEngine, GraphView)]](Loaded.Loading)
    val (tables, _) = KeyValueTables.inMemory(config.storage.dynamodb, config.storage.retry)
    try
      ServiceMain.loadInto(loaded, env.queryLog, "trace-test", "workflow") {
        ServiceRuntime.engine(
          config,
          Map.empty,
          ServiceName.QUERY_API,
          "svc-test",
          MainOptions(None, None, semantic = true),
          tables.queryAudit,
          env.breakers,
          env.pool,
          env.pool,
          ServiceMetrics(ServiceName.QUERY_API),
          env.queryLog,
          "trace-test",
          fakes.ports
        )
      }
      assertEquals(loaded.get, Loaded.Failed("SCHOLARCHAIN_AWS_REGION is not set"))
      assertEquals(fakes.neptuneOpens.get, 0)
      assertEquals(ServiceRuntime.loadedStatus(loaded.get), "failed")
    finally env.pool.shutdownNow()
  }
