package scholarchain.services

import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import java.time.{Duration, Instant}
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicReference

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import scholarchain.core.config.*
import scholarchain.core.ids.{NameKey, ResearcherMetricsNodeId}
import scholarchain.core.storage.*
import scholarchain.rag.runtime.llm.*
import scholarchain.rag.runtime.workflow.QueryWorkflowBuilder
import scholarchain.services.app.*
import scholarchain.services.compose.{Breakers, Loaded, ServiceRuntime}
import scholarchain.services.http.*
import scholarchain.services.resilience.*
import scholarchain.storage.Retrier
import scholarchain.storage.graph.*
import scholarchain.storage.keyvalue.{KeyValueTables, LocalAuditStore, QueryAuditStore}
import scholarchain.storage.objectstore.{ObjectProvenance, ObjectStore}
import scholarchain.storage.service.*

/** The repository configuration and small ID helpers (the core stable-ID forms). */
object Fixtures:
  lazy val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p =>
        Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("config"))
      )
      .getOrElse(throw IllegalStateException("repository root not found"))

  /** The variables the configuration requires; no storage target, key, or token is set. */
  val MinimalEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test-env",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "x"
  )

  lazy val config: ScholarChainConfig =
    ConfigLoader
      .load(MinimalEnv, repoRoot)
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), identity)

  val GraphRunId = "sc:run:f78720f646636bb16d2c0aec8e0b5d90f94e4effc54623dd5d6a99d4db995b5c"

  def sha(s: String): String =
    HexFormat
      .of()
      .formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)))

  def rid(name: String): String = s"sc:researcher:sc-id-v1:${sha(name)}"
  def work(n: Int): String = f"doi:10.5555/scholarchain.test.$n%04d"
  def communityId(s: String): String = s"sc:community:${sha(s)}"
  def componentId(s: String): String = s"sc:component:${sha(s)}"

  def tempDir(prefix: String): Path = Files.createTempDirectory(prefix)

  /** A frozen core wire example (read-only). */
  def frozen(name: String): ujson.Value =
    ujson.read(Files.readString(repoRoot.resolve(s"modules/core/src/test/resources/$name")))

/** A hand-checkable graph loaded through the storage Neptune fake from neptune-load-v1 CSV text
  * (the rag fixture graph). All-years edges: Ada-Grace 3, Grace-Alan 2, Ada-Wei1 1; y2015-2026:
  * Ada-Grace 1. Ada is affiliated with one institution. Lonely has no coauthor.
  */
object GraphFixture:
  import Fixtures.*

  val Run: String = GraphRunId
  val All = "all-years"
  val Recent = "y2015-2026"
  val Ada: String = rid("Ada Lovelace")
  val Grace: String = rid("Grace Hopper")
  val Alan: String = rid("Alan Turing")
  val Wei1: String = rid("Wei Wang 0001")
  val Lonely: String = rid("Lonely Person")
  val K1: String = communityId("k1")
  val K2: String = communityId("k2")
  val K3: String = communityId("k3")
  val C1: String = componentId("c1")
  val W1: String = work(1)
  val W2: String = work(2)
  val Inst: String = "openalex:I126520041"

  private def csv(rows: Seq[Seq[String]]): String =
    rows.map(Rfc4180.formatRecord).mkString("", "\n", "\n")

  private def researcher(id: String, name: String): Seq[String] =
    Seq(
      id,
      "Researcher",
      name,
      ujson.write(ujson.Arr(name)),
      NameKey.normalize(name),
      "[]",
      "UNMERGED",
      "ACCEPTED",
      "1.0",
      Run
    )

  final case class M(
      id: String,
      window: String,
      p: Long,
      c: Long,
      w: Long,
      pc: Double,
      community: String,
      communitySize: Long,
      teamWorks: Vector[String] = Vector.empty,
      maxTeam: Long = 2
  )

  val metrics: Vector[M] = Vector(
    M(Ada, All, 10, 2, 4, 0.5, K1, 2, Vector(W1), 5),
    M(Grace, All, 8, 2, 5, 0.25, K1, 2),
    M(Alan, All, 4, 1, 2, 0.0, K2, 2),
    M(Wei1, All, 3, 1, 1, 0.0, K2, 2),
    M(Lonely, All, 1, 0, 0, 0.0, K3, 1),
    M(Ada, Recent, 2, 1, 1, 0.0, K1, 2),
    M(Grace, Recent, 1, 1, 1, 0.0, K1, 2)
  )

  def metricsNodeId(r: String, w: String): String = ResearcherMetricsNodeId.of(r, w).toOption.get

  private def metricsRow(m: M): Seq[String] =
    val (s, e) = if m.window == All then ("1000", "9999") else ("2015", "2026")
    Seq(
      metricsNodeId(m.id, m.window),
      "ResearcherMetrics",
      m.id,
      m.window,
      s,
      e,
      m.p.toString,
      m.c.toString,
      (m.c * 2).toString,
      "2.5",
      m.maxTeam.toString,
      ujson.write(ujson.Arr.from(m.teamWorks.map(ujson.Str(_)))),
      m.teamWorks.size.toString,
      m.w.toString,
      C1,
      "7",
      "true",
      m.community,
      m.communitySize.toString,
      "0.125",
      (if m.pc > 0 then 1 else 0).toString,
      (if m.pc > 0 then 1 else 0).toString,
      m.pc.toString,
      "0.0",
      "1",
      Run
    )

  private def edge(
      a: String,
      b: String,
      window: String,
      n: Long,
      works: Vector[String]
  ): Seq[String] =
    Seq(
      s"sc:coauthor-edge:${sha(s"$a|$b|$window")}",
      a,
      b,
      "COAUTHORED_WITH",
      window,
      n.toString,
      "2001",
      "2020",
      ujson.write(ujson.Arr.from(works.map(ujson.Str(_)))),
      n.toString
    )

  def nodeFiles: Map[String, String] = Map(
    "Researcher" -> csv(
      NeptuneLoadContract.nodeHeader(NeptuneLabel.Researcher) +: Seq(
        researcher(Ada, "Ada Lovelace"),
        researcher(Grace, "Grace Hopper"),
        researcher(Alan, "Alan Turing"),
        researcher(Wei1, "Wei Wang 0001"),
        researcher(Lonely, "Lonely Person")
      )
    ),
    "ResearcherMetrics" -> csv(
      NeptuneLoadContract.nodeHeader(NeptuneLabel.ResearcherMetrics) +: metrics.map(metricsRow)
    ),
    "Work" -> csv(
      Seq(
        NeptuneLoadContract.nodeHeader(NeptuneLabel.Work),
        Seq(W1, "Work", "Graph Methods", "2020", "", "10.5555/scholarchain.test.0001", ""),
        Seq(W2, "Work", "A Survey", "2019", "", "", "")
      )
    ),
    "Institution" -> csv(
      Seq(
        NeptuneLoadContract.nodeHeader(NeptuneLabel.Institution),
        Seq(Inst, "Institution", "Example University", "", "CN")
      )
    )
  )

  def edgeFiles: Map[String, String] = Map(
    "COAUTHORED_WITH" -> csv(
      NeptuneLoadContract.relHeader(NeptuneRelType.COAUTHORED_WITH) +: Seq(
        edge(Ada, Grace, All, 3, Vector(W1)),
        edge(Grace, Alan, All, 2, Vector(W2)),
        edge(Ada, Wei1, All, 1, Vector(W2)),
        edge(Ada, Grace, Recent, 1, Vector(W1))
      )
    ),
    "HAS_METRICS" -> csv(
      NeptuneLoadContract.relHeader(NeptuneRelType.HAS_METRICS) +: metrics.map(m =>
        Seq(
          s"rel-${sha(m.id + m.window)}",
          m.id,
          metricsNodeId(m.id, m.window),
          "HAS_METRICS",
          m.window
        )
      )
    ),
    "AFFILIATED_WITH" -> csv(
      Seq(
        NeptuneLoadContract.relHeader(NeptuneRelType.AFFILIATED_WITH),
        Seq("rel-aff-1", Ada, Inst, "AFFILIATED_WITH")
      )
    )
  )

  /** A freshly loaded Neptune fake. */
  def graph(): InMemoryGraphStore =
    val (objects, _) = ObjectStore.inMemory(RetryPolicy(1, 0L, 0L, JitterMode.NONE))
    val prov = ObjectProvenance(Run, "neptune-load-v1", "fixture")
    def put(dir: String, files: Map[String, String]): Unit =
      files.foreach((name, text) =>
        objects.put(
          S3Location(BucketRole.GRAPH, s"fixture/$dir/$name.csv"),
          text.getBytes(StandardCharsets.UTF_8),
          prov
        )
      )
    put("nodes", nodeFiles)
    put("edges", edgeFiles)
    val g = InMemoryGraphStore(objects, Fixtures.config.storage.neptune)
    val n =
      g.startBulkLoad(BulkLoadRequest(S3Location(BucketRole.GRAPH, "fixture/nodes/"), Vector.empty))
    val e = g.startBulkLoad(
      BulkLoadRequest(S3Location(BucketRole.GRAPH, "fixture/edges/"), Vector(n.toOption.get))
    )
    val st = g.bulkLoadStatus(e.toOption.get).toOption.get
    require(st.state == BulkLoadState.COMPLETED, s"fixture load failed: ${st.errors}")
    g

/** A graph port decorator that can slow down or fail every template call, or only the calls of the
  * operations named in `slowOps` / `failOps` (port method names, for example `shortestPath`), with
  * a store message that carries [[FaultyGraph.RawMarker]] (tests only).
  */
final class FaultyGraph(inner: GraphStore) extends GraphStore:
  @volatile var delayMs: Long = 0L
  @volatile var fail: Boolean = false
  @volatile var slowOps: Set[String] = Set.empty
  @volatile var failOps: Set[String] = Set.empty
  private val calls = java.util.concurrent.atomic.AtomicLong(0L)

  /** Read-template calls made so far. */
  def callCount: Long = calls.get
  private def f[A](op: => Either[String, A]): Either[String, A] = g("any")(op)
  private def g[A](name: String)(op: => Either[String, A]): Either[String, A] =
    calls.incrementAndGet()
    if delayMs > 0 && (slowOps.isEmpty || slowOps(name)) then Thread.sleep(delayMs)
    if fail || failOps(name) then Left(s"injected graph failure ${FaultyGraph.RawMarker}")
    else op
  def researcherGraphRunIds(limit: Int) = f(inner.researcherGraphRunIds(limit))
  def startBulkLoad(request: BulkLoadRequest) = Left("read-only")
  def bulkLoadStatus(loadId: String) = Left("read-only")
  def researcherById(id: String) = g("researcherById")(inner.researcherById(id))
  def researchersByNameKey(k: String, limit: Int) =
    g("researchersByNameKey")(inner.researchersByNameKey(k, limit))
  def metrics(id: String, w: String) = g("metrics")(inner.metrics(id, w))
  def coauthors(id: String, w: String, limit: Int) = g("coauthors")(inner.coauthors(id, w, limit))
  def shortestPath(s: String, t: String, w: String, d: Int) =
    g("shortestPath")(inner.shortestPath(s, t, w, d))
  def communityMembers(c: String, w: String, limit: Int) =
    g("communityMembers")(inner.communityMembers(c, w, limit))
  def topResearchers(m: RankMetric, w: String, limit: Int) =
    g("topResearchers")(inner.topResearchers(m, w, limit))
  def workById(id: String) = g("workById")(inner.workById(id))
  def institutions(id: String, limit: Int) = g("institutions")(inner.institutions(id, limit))

object FaultyGraph:
  /** Text of every injected store message; it must never reach a response, log, or job record. */
  val RawMarker: String = "RAW-STORE-TEXT-7f3a"

/** An LLM client whose reply is computed from the request; records every request. No network. */
final class FunctionLlmClient(
    reply: LlmRequest => Either[LlmFailure, String],
    val model: String = "scripted-fake-v1"
) extends LlmClient:
  val provider: LlmProvider = LlmProvider.FAKE
  private val seen = mutable.ArrayBuffer.empty[LlmRequest]
  def requests: Vector[LlmRequest] = synchronized(seen.toVector)
  def send(request: LlmRequest): Either[LlmFailure, LlmResponse] =
    synchronized(seen += request)
    reply(request).map(t => LlmResponse(t, 1000L, 200L, model, Some("end_turn")))
  def countTokens(request: LlmRequest): Either[LlmFailure, Long] = Right(1L)

/** Scripted synthesis replies built from the evidence the request actually holds. */
object Drafts:
  def blockLines(user: String, tag: String): Vector[ujson.Obj] =
    val lines = user.split("\n").toVector
    val start = lines.indexOf(s"<$tag>")
    val end = lines.indexOf(s"</$tag>")
    if start < 0 || end < start then Vector.empty
    else lines.slice(start + 1, end).map(l => ujson.read(l).obj)

  def draft(claims: Seq[ujson.Obj]): String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> "answer-draft-v1",
        "claims" -> ujson.Arr.from(claims),
        "missingEvidence" -> ujson.Arr()
      )
    )

  /** One correct PATH claim over the bundle's path evidence. */
  def pathDraft(r: LlmRequest): String =
    val user = r.messages.head.content
    val p = blockLines(user, "graph_evidence").find(_("evidenceType").str == "PATH").get
    val eid = p("evidenceId").str
    val f = p("fields").obj
    val ids = f("pathResearcherIds").str.split(";").toVector
    draft(
      Seq(
        ujson.Obj(
          "text" -> s"The shortest coauthorship path in window ${GraphFixture.All} is ${ids
              .mkString(" -> ")} with ${f("hopCount").str} hops.",
          "evidenceIds" -> ujson.Arr(eid),
          "claimType" -> "PATH",
          "assertions" -> ujson.Arr(
            ujson.Obj(
              "field" -> "pathResearcherIds",
              "value" -> f("pathResearcherIds").str,
              "evidenceId" -> eid
            ),
            ujson.Obj("field" -> "hopCount", "value" -> f("hopCount").str, "evidenceId" -> eid),
            ujson.Obj("field" -> "windowId", "value" -> GraphFixture.All, "evidenceId" -> eid)
          )
        )
      )
    )

  /** A reply with no claim. */
  def empty(r: LlmRequest): String = draft(Seq.empty)

/** The structured path request of the tests (no planner call; one synthesis call). */
object Bodies:
  def path(
      mode: String = "sync",
      dryRun: Boolean = false,
      question: String = "How is Ada connected to Alan?"
  ): String =
    ujson.write(
      ujson.Obj(
        "question" -> question,
        "mode" -> mode,
        "dryRun" -> dryRun,
        "structured" -> ujson.Obj(
          "operations" -> ujson.Arr("SHORTEST_PATH"),
          "researcherNames" -> ujson.Arr("Ada Lovelace", "Alan Turing"),
          "windowId" -> GraphFixture.All
        )
      )
    )

/** Responses of the test HTTP client. */
final case class HttpResult(status: Int, body: String, headers: Map[String, String]):
  def json: ujson.Value = ujson.read(body)
  def header(name: String): Option[String] = headers.get(name.toLowerCase(java.util.Locale.ROOT))

/** The JDK HTTP client of the tests (no new HTTP library). */
object TestHttp:
  private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  def send(
      port: Int,
      method: String,
      path: String,
      body: Option[String] = None,
      headers: Seq[(String, String)] = Seq.empty
  ): HttpResult =
    val b = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .timeout(Duration.ofSeconds(30))
      .method(
        method,
        body.fold(HttpRequest.BodyPublishers.noBody())(s => HttpRequest.BodyPublishers.ofString(s))
      )
    headers.foreach((k, v) => b.header(k, v))
    val r = client.send(b.build(), HttpResponse.BodyHandlers.ofString())
    HttpResult(
      r.statusCode,
      r.body,
      r.headers.map.asScala.toMap.map((k, v) =>
        k.toLowerCase(java.util.Locale.ROOT) -> v.asScala.head
      )
    )

/** Both HTTP services of the tests over fakes: the fixture graph (Neptune fake), the scripted fake
  * LLM, a local audit store in a temp folder, in-memory idempotency/job/answer tables, and the
  * in-process job queue, plus a job worker over the same queue and stores.
  */
final class Harness(
    llmReply: Option[LlmRequest => Either[LlmFailure, String]] =
      Some(r => Right(Drafts.pathDraft(r))),
    tweak: ScholarChainConfig => ScholarChainConfig = identity,
    auditStore: Option[QueryAuditStore] = None,
    queueSettings: Option[JobQueueSettings] = None
):
  val Token: String = "test-token-" + Fixtures.sha("harness").take(24)
  // A generous rate limit unless a test sets its own (tests send many requests in a row).
  val config: ScholarChainConfig = tweak(
    Fixtures.config.copy(api =
      Fixtures.config.api
        .copy(rateLimit = RateLimitConfig(requestsPerMinutePerToken = 6000, burst = 1000))
    )
  )
  val logBuffer = ByteArrayOutputStream()
  private val logOut = PrintStream(logBuffer, true, StandardCharsets.UTF_8)
  val queryLog = JsonLog(ServiceName.QUERY_API, logOut)
  val graphLog = JsonLog(ServiceName.EVIDENCE_GRAPH_API, logOut)
  val workerLog = JsonLog(ServiceName.JOB_WORKER, logOut)
  val queryMetrics = ServiceMetrics(ServiceName.QUERY_API)
  val graphMetrics = ServiceMetrics(ServiceName.EVIDENCE_GRAPH_API)
  val workerMetrics = ServiceMetrics(ServiceName.JOB_WORKER)

  val faulty = FaultyGraph(GraphFixture.graph())
  val breakers: Breakers = ServiceRuntime.breakers(config)
  private val tp = config.api.threadPool
  val pool = Pools.bounded("test-pool", tp.maxThreads, tp.maxQueuedRequests)
  val graph = GuardedGraphStore(faulty, breakers.graph, pool, config.retrieval.graphTimeoutMs)

  val localAudit: LocalAuditStore = LocalAuditStore
    .create(
      RuntimeOutputConfig(Fixtures.tempDir("svc-audit").toString),
      "svc-test",
      config.storage.dynamodb,
      config.storage.retry
    )
    .toOption
    .get
  val audit: QueryAuditStore = auditStore.getOrElse(localAudit.queryAudit)
  val reader: AuditReader = StoreAuditReader(audit)

  val idemTable = InMemoryVersionedTable()
  val jobsTable = InMemoryVersionedTable()
  val stores: ServiceStores = ServiceStores.over(
    idemTable,
    jobsTable,
    Retrier.system(config.storage.retry),
    config.api.idempotencyTtlSeconds,
    config.jobs.recordTtlSeconds
  )
  val queue: InProcessJobQueue = InProcessJobQueue(
    queueSettings.getOrElse(JobQueueSettings.from(config.jobs).copy(receiveWaitSeconds = 0))
  )

  val llmClient: Option[FunctionLlmClient] = llmReply.map(FunctionLlmClient(_))
  val llm: Option[GuardedLlm] = llmClient.map { c =>
    val s = LlmGuardSettings.from(config).toOption.get
    val ledger = LlmSpendLedger
      .open(Fixtures.tempDir("svc-llm").resolve("llm-ledger.jsonl"), "svc-test", s.prices)
      .toOption
      .get
    GuardedLlm(BreakerLlmClient(c, breakers.llm), s, ledger, () => Instant.now(), () => 0L, _ => ())
  }
  val workflows: WorkflowSet =
    ServiceRuntime
      .workflows(config, graph, GraphFixture.Run, None, llm, audit, Some(queryLog))
      .toOption
      .get
  val engine = WorkflowEngine(
    workflows,
    breakers.graph,
    breakers.llm,
    llm.map(l => LlmBudget(config.api.llmBudget, () => l.ledger.lines, () => l.stoppedReason)),
    queryMetrics,
    queryLog
  )

  /** What the services see while loading (tests flip it to check readiness). */
  val loaded = AtomicReference[Loaded[WorkflowEngine]](Loaded.Ready(engine))
  private def currentEngine() = loaded.get match
    case Loaded.Ready(e) => Right(e)
    case other           => Left(ServiceRuntime.notReady(other))

  val downstream = Downstream(config.api, pool, queryLog)
  val queries = QueryService(
    config,
    () => currentEngine(),
    stores,
    queue,
    reader,
    downstream,
    Pools.bounded("test-workflow", tp.maxThreads, tp.maxQueuedRequests),
    queryMetrics,
    queryLog
  )
  val evidence = EvidenceGraphService(
    config,
    () =>
      loaded.get match
        case Loaded.Ready(_) => Right(GraphView(graph, GraphFixture.Run))
        case other           => Left(ServiceRuntime.notReady(other)),
    reader,
    Downstream(config.api, pool, graphLog),
    GraphExplorer(config)
  )
  val worker = JobWorker(
    config,
    () => currentEngine(),
    stores,
    queue,
    Downstream(config.api, pool, workerLog),
    workerMetrics,
    workerLog
  )

  /** The graph-query probe over the probe port (own breaker, same timeout), as query-api wires it.
    */
  val probeGraph: GraphStore = ServiceRuntime.probeGraph(config, faulty, pool)
  val probe = GraphProbeService(
    config,
    () =>
      loaded.get match
        case Loaded.Ready(_) => Right(GraphView(graph, GraphFixture.Run, Some(probeGraph)))
        case other           => Left(ServiceRuntime.notReady(other)),
    queryMetrics,
    queryLog
  )

  private val auth = BearerAuth.of(Token).toOption.get

  private def readiness(): Readiness =
    val checks = Vector(
      "graph" -> ServiceRuntime.loadedStatus(loaded.get),
      "stores" -> ServiceRuntime.check(pool, 1000L)(stores.ping()),
      "queue" -> ServiceRuntime.check(pool, 1000L)(queue.ping()),
      "audit" -> ServiceRuntime.check(pool, 1000L)(reader.ping())
    )
    Readiness(checks.forall(_._2 == "ok"), checks)

  val queryServer = ServiceServer(
    ServiceName.QUERY_API,
    config.api,
    Routes.queryApi(queries) ++ Routes.admin(probe),
    auth,
    RateLimiter(config.api.rateLimit),
    queryMetrics,
    queryLog,
    () => readiness(),
    () =>
      Vector(
        "llm" -> ServiceRuntime.llmMetrics(llm),
        "breakers" -> ServiceRuntime.breakerMetrics(breakers),
        "queue" -> ServiceRuntime.queueMetrics(queue)
      )
  )
  val graphServer = ServiceServer(
    ServiceName.EVIDENCE_GRAPH_API,
    config.api,
    Routes.evidenceGraphApi(evidence),
    auth,
    RateLimiter(config.api.rateLimit),
    graphMetrics,
    graphLog,
    () => readiness(),
    () => Vector("breakers" -> ServiceRuntime.breakerMetrics(breakers))
  )
  val queryPort: Int = queryServer.start(0)
  val graphPort: Int = graphServer.start(0)

  def authHeader: (String, String) = "Authorization" -> s"Bearer $Token"

  def postQuery(body: String, headers: (String, String)*): HttpResult =
    TestHttp.send(queryPort, "POST", "/v1/query", Some(body), authHeader +: headers)

  def getQuery(path: String, headers: (String, String)*): HttpResult =
    TestHttp.send(queryPort, "GET", path, None, authHeader +: headers)

  def getGraph(path: String, headers: (String, String)*): HttpResult =
    TestHttp.send(graphPort, "GET", path, None, authHeader +: headers)

  def logs: String = logBuffer.toString(StandardCharsets.UTF_8)

  /** Every line of the local audit store's files that holds an audit item (the audit records the
    * workflows wrote through this harness).
    */
  def storedAuditLines: Vector[String] =
    val files = Files.walk(localAudit.folder)
    try
      files.iterator.asScala
        .filter(p => Files.isRegularFile(p) && p.toString.endsWith(".jsonl"))
        .toVector
        .flatMap((p: Path) => Files.readAllLines(p, StandardCharsets.UTF_8).asScala)
        .filter(_.contains("auditSchemaVersion"))
    finally files.close()

  def close(): Unit =
    queryServer.stop()
    graphServer.stop()
    pool.shutdownNow()
    localAudit.close()
