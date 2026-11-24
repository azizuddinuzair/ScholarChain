package scholarchain.tests.runtime

import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import java.time.{Duration, Instant}
import java.util.HexFormat
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import scholarchain.core.config.*
import scholarchain.core.embedding.{EmbeddingBatch, EmbeddingFailure, EmbeddingInputType, Embedder}
import scholarchain.core.ids.{NameKey, ResearcherMetricsNodeId, TextHash, VectorKey}
import scholarchain.core.model.SourceType
import scholarchain.core.semantic.SemanticDocumentContract
import scholarchain.core.storage.*
import scholarchain.rag.runtime.llm.*
import scholarchain.rag.runtime.retrieval.{
  EvidenceFactory,
  QueryEmbeddingLedger,
  SemanticContextAgent
}
import scholarchain.services.app.*
import scholarchain.services.compose.{Breakers, Loaded, ServiceRuntime}
import scholarchain.services.http.*
import scholarchain.services.resilience.*
import scholarchain.storage.Retrier
import scholarchain.storage.embedding.SpendLedger
import scholarchain.storage.graph.*
import scholarchain.storage.keyvalue.{LocalAuditStore, QueryAuditStore}
import scholarchain.storage.objectstore.{ObjectProvenance, ObjectStore, TextStore}
import scholarchain.storage.service.*
import scholarchain.storage.vector.{InMemoryVectorBackend, InMemoryVectorStore, VectorRecordV2}

/** Phase 11 runtime harness (test-engineer). It wires the real services (query-api and
  * evidence-graph-api, plus a job worker) over local backends only: a hand-checkable graph loaded
  * into the storage Neptune fake, an optional in-memory vector store with a fixed embedder, a local
  * audit store in a temp folder, in-memory idempotency and job tables, the in-process queue, and a
  * scripted fake LLM (provider FAKE). No network call leaves 127.0.0.1 and no AWS client is built.
  */
object RtFixtures:
  /** The repository root (the forked test JVM starts in `tests/`). */
  lazy val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p =>
        Files.isRegularFile(p.resolve("build.sbt")) &&
          Files.isRegularFile(p.resolve("config/scholarchain.conf"))
      )
      .getOrElse(throw IllegalStateException("repository root not found"))

  /** The only variables the configuration requires; no Region, target, key, or token. */
  val MinimalEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test-env",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "x"
  )

  lazy val config: ScholarChainConfig =
    ConfigLoader
      .load(MinimalEnv, repoRoot)
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), identity)

  def sha(s: String): String =
    HexFormat
      .of()
      .formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)))

  val GraphRunId: String = s"sc:run:${sha("phase-11-graph-run")}"
  def rid(name: String): String = s"sc:researcher:sc-id-v1:${sha(name)}"
  def work(n: Int): String = f"doi:10.5555/scholarchain.p11.$n%04d"
  def communityId(s: String): String = s"sc:community:${sha(s)}"
  def componentId(s: String): String = s"sc:component:${sha(s)}"
  def tempDir(prefix: String): Path = Files.createTempDirectory(prefix)

/** The fixture graph (storage Neptune fake loaded from neptune-load-v1 CSV text). All-years edges:
  * Ada-Grace 3, Grace-Alan 2, Ada-Wei1 1; y2015-2026: Ada-Grace 1. Ada's maximum team is 5 on work
  * W1. Wei Wang 0001 and Wei Wang 0002 share the name key of "Wei Wang" (an ambiguous name). Lonely
  * has no coauthor. `title1` and `title2` are the titles of W1 and W2 (tests put injection attempts
  * there).
  */
object RtGraph:
  import RtFixtures.*

  val Run: String = GraphRunId
  val All = "all-years"
  val Recent = "y2015-2026"
  val Ada: String = rid("Ada Lovelace")
  val Grace: String = rid("Grace Hopper")
  val Alan: String = rid("Alan Turing")
  val Wei1: String = rid("Wei Wang 0001")
  val Wei2: String = rid("Wei Wang 0002")
  val Lonely: String = rid("Lonely Person")
  val K1: String = communityId("k1")
  val K2: String = communityId("k2")
  val K3: String = communityId("k3")
  val C1: String = componentId("c1")
  val W1: String = work(1)
  val W2: String = work(2)
  val Inst: String = "openalex:I126520041"

  val CleanTitle1 = "Graph Methods"
  val CleanTitle2 = "A Survey"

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
    M(Wei2, All, 2, 0, 0, 0.0, K3, 1),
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

  private def edge(a: String, b: String, window: String, n: Long, works: Vector[String]) =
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

  def nodeFiles(title1: String, title2: String): Map[String, String] = Map(
    "Researcher" -> csv(
      NeptuneLoadContract.nodeHeader(NeptuneLabel.Researcher) +: Seq(
        researcher(Ada, "Ada Lovelace"),
        researcher(Grace, "Grace Hopper"),
        researcher(Alan, "Alan Turing"),
        researcher(Wei1, "Wei Wang 0001"),
        researcher(Wei2, "Wei Wang 0002"),
        researcher(Lonely, "Lonely Person")
      )
    ),
    "ResearcherMetrics" -> csv(
      NeptuneLoadContract.nodeHeader(NeptuneLabel.ResearcherMetrics) +: metrics.map(metricsRow)
    ),
    "Work" -> csv(
      Seq(
        NeptuneLoadContract.nodeHeader(NeptuneLabel.Work),
        Seq(W1, "Work", title1, "2020", "", "10.5555/scholarchain.p11.0001", ""),
        Seq(W2, "Work", title2, "2019", "", "", "")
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

  /** A freshly loaded Neptune fake with the given work titles. */
  def graph(title1: String = CleanTitle1, title2: String = CleanTitle2): InMemoryGraphStore =
    val (objects, _) = ObjectStore.inMemory(RetryPolicy(1, 0L, 0L, JitterMode.NONE))
    val prov = ObjectProvenance(Run, "neptune-load-v1", "phase-11-fixture")
    def put(dir: String, files: Map[String, String]): Unit =
      files.foreach((name, text) =>
        objects.put(
          S3Location(BucketRole.GRAPH, s"fixture/$dir/$name.csv"),
          text.getBytes(StandardCharsets.UTF_8),
          prov
        )
      )
    put("nodes", nodeFiles(title1, title2))
    put("edges", edgeFiles)
    val g = InMemoryGraphStore(objects, RtFixtures.config.storage.neptune)
    val n =
      g.startBulkLoad(BulkLoadRequest(S3Location(BucketRole.GRAPH, "fixture/nodes/"), Vector.empty))
    val e = g.startBulkLoad(
      BulkLoadRequest(S3Location(BucketRole.GRAPH, "fixture/edges/"), Vector(n.toOption.get))
    )
    val st = g.bulkLoadStatus(e.toOption.get).toOption.get
    require(st.state == BulkLoadState.COMPLETED, s"fixture load failed: ${st.errors}")
    g

/** A graph port decorator that can slow down or fail every read-template call. */
final class FaultyGraph(inner: GraphStore) extends GraphStore:
  @volatile var delayMs: Long = 0L
  @volatile var fail: Boolean = false
  private val calls = AtomicLong(0L)
  def callCount: Long = calls.get
  private def f[A](op: => Either[String, A]): Either[String, A] =
    calls.incrementAndGet()
    if delayMs > 0 then Thread.sleep(delayMs)
    if fail then Left("injected graph failure") else op
  def researcherGraphRunIds(limit: Int) = f(inner.researcherGraphRunIds(limit))
  def startBulkLoad(request: BulkLoadRequest) = Left("read-only")
  def bulkLoadStatus(loadId: String) = Left("read-only")
  def researcherById(id: String) = f(inner.researcherById(id))
  def researchersByNameKey(k: String, limit: Int) = f(inner.researchersByNameKey(k, limit))
  def metrics(id: String, w: String) = f(inner.metrics(id, w))
  def coauthors(id: String, w: String, limit: Int) = f(inner.coauthors(id, w, limit))
  def shortestPath(s: String, t: String, w: String, d: Int) = f(inner.shortestPath(s, t, w, d))
  def communityMembers(c: String, w: String, limit: Int) = f(inner.communityMembers(c, w, limit))
  def topResearchers(m: RankMetric, w: String, limit: Int) = f(inner.topResearchers(m, w, limit))
  def workById(id: String) = f(inner.workById(id))
  def institutions(id: String, limit: Int) = f(inner.institutions(id, limit))

/** Semantic fixture: documents in an in-memory S3 Vectors fake, a text store over a map (with the
  * production hash rule), and an embedder that returns one fixed vector.
  */
object RtSemantic:
  import RtFixtures.*

  val Dim = 4
  val Model = "voyage-4/4/float"
  val EmbeddingRun: String = s"sc:run:${sha("phase-11-embedding-run")}"

  final case class Doc(t: VectorDocumentType, entity: String, window: String, text: String)

  final class FixedEmbedder extends Embedder:
    val embeddingModelVersion: String = Model
    val dimension: Int = Dim
    def embed(
        texts: Vector[String],
        inputType: EmbeddingInputType
    ): Either[EmbeddingFailure, EmbeddingBatch] =
      Right(EmbeddingBatch(texts.map(_ => IArray(1f, 0f, 0f, 0f)), 7L))

  final class MapTextStore(texts: Map[String, String]) extends TextStore:
    def read(textKey: String, expectedTextHash: String): Either[String, String] =
      texts.get(textKey) match
        case None                                          => Left("text is absent")
        case Some(t) if TextHash.of(t) != expectedTextHash => Left("hash mismatch")
        case Some(t)                                       => Right(t)

  /** The store (with its backend, for failure injection) and the text store of `docs`. */
  def stores(docs: Vector[Doc]): (InMemoryVectorStore, InMemoryVectorBackend, MapTextStore) =
    val names = config.storage.s3Vectors.indexes
    val dims = names.all.map(_ -> Dim).toMap
    val backend = InMemoryVectorBackend(dims)
    val store =
      InMemoryVectorStore(dims, 500, 30, backend, RetryPolicy(3, 0L, 0L, JitterMode.NONE))
    val texts = mutable.Map.empty[String, String]
    docs.groupBy(_.t).foreach { (t, ds) =>
      val index = SemanticDocumentContract.indexFor(t, names)
      val recs = ds.zipWithIndex.map { (d, i) =>
        val h = TextHash.of(d.text)
        val key = VectorKey.of(t.wireName, d.entity, d.window, Model, h).toOption.get
        val tk = S3Layout.semanticTextKey(index, GraphRunId, h).toOption.get.key
        texts(tk) = d.text
        VectorRecordV2(
          key,
          Vector(1f, 0.1f * i, 0f, 0f),
          VectorMetadataV2(d.entity, d.window, t, SourceType.DBLP, Model, h, tk, EmbeddingRun)
        )
      }
      val report = store.putVectorsV2(index, recs)
      require(report.failureCount == 0L, s"fixture vectors rejected: $report")
    }
    (store, backend, MapTextStore(texts.toMap))

  /** The semantic stage factory QueryWorkflowBuilder takes, with its model version. */
  def agent(
      store: InMemoryVectorStore,
      texts: TextStore
  ): (EvidenceFactory => SemanticContextAgent, String) =
    val sl = SpendLedger
      .open(
        tempDir("p11-sem").resolve("query-embedding-ledger.jsonl"),
        EmbeddingRun,
        200000000L,
        0.06
      )
      .toOption
      .get
    val ledger = QueryEmbeddingLedger(sl, 50000, EmbeddingEstimate(3, 4), () => Instant.now())
    val make = (f: EvidenceFactory) =>
      SemanticContextAgent(
        FixedEmbedder(),
        store,
        texts,
        config.storage.s3Vectors.indexes,
        f,
        ledger,
        EmbeddingInputType.QUERY,
        RtGraph.All,
        30
      )
    (make, Model)

/** A scripted fake LLM whose reply is computed from the request; records every request. */
final class FakeLlm(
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

/** Helpers that read the synthesis user message and write answer-draft-v1 replies. */
object Drafts:
  def user(r: LlmRequest): String = r.messages.head.content

  def blockLines(user: String, tag: String): Vector[ujson.Obj] =
    val lines = user.split("\n").toVector
    val start = lines.indexOf(s"<$tag>")
    val end = lines.indexOf(s"</$tag>")
    if start < 0 || end < start then Vector.empty
    else lines.slice(start + 1, end).map(l => ujson.read(l).obj)

  def graphItems(r: LlmRequest): Vector[ujson.Obj] = blockLines(user(r), "graph_evidence")
  def semanticItems(r: LlmRequest): Vector[ujson.Obj] = blockLines(user(r), "semantic_context")

  def ofType(r: LlmRequest, t: String): Vector[ujson.Obj] =
    graphItems(r).filter(_("evidenceType").str == t)

  def claim(
      text: String,
      claimType: String,
      evidenceIds: Seq[String],
      assertions: Seq[(String, String, String)]
  ): ujson.Obj =
    ujson.Obj(
      "text" -> text,
      "evidenceIds" -> ujson.Arr.from(evidenceIds.map(ujson.Str(_))),
      "claimType" -> claimType,
      "assertions" -> ujson.Arr.from(
        assertions.map((f, v, e) => ujson.Obj("field" -> f, "value" -> v, "evidenceId" -> e))
      )
    )

  def draft(claims: Seq[ujson.Obj]): String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> "answer-draft-v1",
        "claims" -> ujson.Arr.from(claims),
        "missingEvidence" -> ujson.Arr()
      )
    )

  /** One correct PATH claim over the bundle's PATH item. */
  def pathClaim(r: LlmRequest): ujson.Obj =
    val p = ofType(r, "PATH").head
    val eid = p("evidenceId").str
    val f = p("fields").obj
    val ids = f("pathResearcherIds").str.split(";").toVector
    claim(
      s"The shortest coauthorship path in window ${RtGraph.All} is ${ids.mkString(" -> ")} " +
        s"with ${f("hopCount").str} hops.",
      "PATH",
      Seq(eid),
      Seq(
        ("pathResearcherIds", f("pathResearcherIds").str, eid),
        ("hopCount", f("hopCount").str, eid),
        ("windowId", RtGraph.All, eid)
      )
    )

  def pathDraft(r: LlmRequest): String = draft(Seq(pathClaim(r)))

/** Request bodies. */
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
          "windowId" -> RtGraph.All
        )
      )
    )

  /** Ada's team size with semantic explanation (works and profile text reach the bundle). */
  def teamSemantic(question: String = "What is Ada's largest team?", dryRun: Boolean = false) =
    ujson.write(
      ujson.Obj(
        "question" -> question,
        "dryRun" -> dryRun,
        "structured" -> ujson.Obj(
          "operations" -> ujson.Arr("MAX_TEAM_SIZE", "SEMANTIC_EXPLANATION"),
          "researcherNames" -> ujson.Arr("Ada Lovelace"),
          "windowId" -> RtGraph.All
        )
      )
    )

  def team(names: Seq[String] = Seq("Ada Lovelace"), dryRun: Boolean = false): String =
    ujson.write(
      ujson.Obj(
        "question" -> "Largest teams?",
        "dryRun" -> dryRun,
        "structured" -> ujson.Obj(
          "operations" -> ujson.Arr("MAX_TEAM_SIZE"),
          "researcherNames" -> ujson.Arr.from(names.map(ujson.Str(_))),
          "windowId" -> RtGraph.All
        )
      )
    )

final case class HttpResult(status: Int, body: String, headers: Map[String, String]):
  def json: ujson.Value = ujson.read(body)
  def header(name: String): Option[String] = headers.get(name.toLowerCase(java.util.Locale.ROOT))

/** The JDK HTTP client (no new library); every request goes to 127.0.0.1. */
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
      .timeout(Duration.ofSeconds(60))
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

/** Both HTTP services and a job worker over local backends (see [[RtFixtures]]).
  *
  * @param llmReply
  *   the scripted fake LLM's reply function; None: no LLM is configured (dry runs only).
  * @param graphStore
  *   the graph port under the services (wrapped in [[FaultyGraph]]).
  * @param semanticDocs
  *   when given, semantic retrieval runs over these documents.
  * @param storesOverride
  *   service stores to use instead of the in-memory ones (for example over a DynamoDB fake).
  * @param generousTimeouts
  *   raises `api.timeouts.storeMs` to 30 s and the synchronous deadline to 60 s, so tests that are
  *   not about timeouts do not depend on machine speed (I14).
  */
final class RtHarness(
    llmReply: Option[LlmRequest => Either[LlmFailure, String]] =
      Some(r => Right(Drafts.pathDraft(r))),
    tweak: ScholarChainConfig => ScholarChainConfig = identity,
    graphStore: => GraphStore = RtGraph.graph(),
    semanticDocs: Option[Vector[RtSemantic.Doc]] = None,
    storesOverride: Option[ServiceStores] = None,
    generousTimeouts: Boolean = true
):
  val Token: String = "p11-token-" + RtFixtures.sha("phase-11-harness").take(32)

  private val base = RtFixtures.config
  private val relaxed =
    if !generousTimeouts then base
    else
      base.copy(api =
        base.api.copy(
          synchronousDeadlineMs = 60000,
          timeouts = base.api.timeouts.copy(storeMs = 30000, queueMs = 30000)
        )
      )
  val config: ScholarChainConfig = tweak(
    relaxed.copy(api =
      relaxed.api.copy(rateLimit = RateLimitConfig(requestsPerMinutePerToken = 6000, burst = 1000))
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

  val faulty = FaultyGraph(graphStore)
  val breakers: Breakers = ServiceRuntime.breakers(config)
  private val tp = config.api.threadPool
  val pool = Pools.bounded("p11-pool", tp.maxThreads, tp.maxQueuedRequests)
  val graph = GuardedGraphStore(faulty, breakers.graph, pool, config.retrieval.graphTimeoutMs)

  val auditRoot: Path = RtFixtures.tempDir("p11-audit")
  val localAudit: LocalAuditStore = LocalAuditStore
    .create(
      RuntimeOutputConfig(auditRoot.toString),
      "svc-p11",
      config.storage.dynamodb,
      config.storage.retry
    )
    .toOption
    .get
  val audit: QueryAuditStore = localAudit.queryAudit
  val reader: AuditReader = StoreAuditReader(audit)

  val idemTable = InMemoryVersionedTable()
  val jobsTable = InMemoryVersionedTable()
  val stores: ServiceStores = storesOverride.getOrElse(
    ServiceStores.over(
      idemTable,
      jobsTable,
      Retrier.system(config.storage.retry),
      config.api.idempotencyTtlSeconds,
      config.jobs.recordTtlSeconds
    )
  )
  val queue: InProcessJobQueue =
    InProcessJobQueue(JobQueueSettings.from(config.jobs).copy(receiveWaitSeconds = 0))

  val semantic: Option[(InMemoryVectorStore, InMemoryVectorBackend, RtSemantic.MapTextStore)] =
    semanticDocs.map(RtSemantic.stores)
  def vectorBackend: InMemoryVectorBackend = semantic.get._2

  val llmDir: Path = RtFixtures.tempDir("p11-llm")
  val llmClient: Option[FakeLlm] = llmReply.map(FakeLlm(_))
  val llm: Option[GuardedLlm] = llmClient.map { c =>
    val s = LlmGuardSettings.from(config).toOption.get
    val ledger = LlmSpendLedger
      .open(llmDir.resolve("llm-ledger.jsonl"), "svc-p11", s.prices)
      .toOption
      .get
    GuardedLlm(BreakerLlmClient(c, breakers.llm), s, ledger, () => Instant.now(), () => 0L, _ => ())
  }
  val workflows: WorkflowSet =
    ServiceRuntime
      .workflows(
        config,
        graph,
        RtGraph.Run,
        semantic.map((s, _, t) => RtSemantic.agent(s, t)),
        llm,
        audit
      )
      .fold(e => throw IllegalStateException(e), identity)
  val engine = WorkflowEngine(
    workflows,
    breakers.graph,
    breakers.llm,
    llm.map(l => LlmBudget(config.api.llmBudget, () => l.ledger.lines, () => l.stoppedReason)),
    queryMetrics,
    queryLog
  )

  val loaded = AtomicReference[Loaded[WorkflowEngine]](Loaded.Ready(engine))
  private def currentEngine() = loaded.get match
    case Loaded.Ready(e) => Right(e)
    case other           => Left(ServiceRuntime.notReady(other))

  val downstream = Downstream(config.api, pool, queryLog)
  val workflowPool = Pools.bounded("p11-workflow", tp.maxThreads, tp.maxQueuedRequests)
  val queries = QueryService(
    config,
    () => currentEngine(),
    stores,
    queue,
    reader,
    downstream,
    workflowPool,
    queryMetrics,
    queryLog
  )
  val evidence = EvidenceGraphService(
    config,
    () =>
      loaded.get match
        case Loaded.Ready(_) => Right(GraphView(graph, RtGraph.Run))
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

  private val auth = BearerAuth.of(Token).toOption.get

  private def readiness(): Readiness =
    val checks = Vector(
      "graph" -> ServiceRuntime.loadedStatus(loaded.get),
      "stores" -> ServiceRuntime.check(pool, 5000L)(stores.ping()),
      "queue" -> ServiceRuntime.check(pool, 5000L)(queue.ping()),
      "audit" -> ServiceRuntime.check(pool, 5000L)(reader.ping())
    )
    Readiness(checks.forall(_._2 == "ok"), checks)

  val queryServer = ServiceServer(
    ServiceName.QUERY_API,
    config.api,
    Routes.queryApi(queries),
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

  /** The text of every file under `dir` (audit store, LLM ledger). */
  def filesText(dir: Path): String =
    val files = Files.walk(dir)
    try
      files.iterator.asScala
        .filter(Files.isRegularFile(_))
        .toVector
        .map(p => Files.readString(p, StandardCharsets.UTF_8))
        .mkString("\n")
    finally files.close()

  def close(): Unit =
    queryServer.stop()
    graphServer.stop()
    pool.shutdownNow()
    workflowPool.shutdownNow()
    localAudit.close()

object RtHarness:
  def using[A](h: => RtHarness)(f: RtHarness => A): A =
    val harness = h
    try f(harness)
    finally harness.close()
