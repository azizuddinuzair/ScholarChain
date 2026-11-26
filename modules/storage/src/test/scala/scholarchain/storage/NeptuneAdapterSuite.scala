package scholarchain.storage

import scala.collection.mutable

import scholarchain.core.config.ConfigLoader
import scholarchain.core.storage.{BucketRole, NeptuneValue, S3Layout, S3Location}
import scholarchain.storage.PhaseSixGraph.*
import scholarchain.storage.graph.*

/** A stub `neptunedata` client that answers the allowlisted queries from the Phase 6 fixture (via
  * the fake), encoding results as Neptune returns them, and records every call. Anything not on the
  * allowlist fails the test.
  */
final class FixtureNeptuneClient(fake: InMemoryGraphStore) extends NeptuneDataClient:
  val cypherCalls = mutable.ArrayBuffer.empty[(String, ujson.Value)]
  val gremlinCalls = mutable.ArrayBuffer.empty[String]
  val loaderJobs = mutable.ArrayBuffer.empty[LoaderJobSpec]
  var transientFailures = 0
  var permanentFailure: Option[String] = None
  var statusPayload: ujson.Value = ujson.Obj()

  /** Reverses the order of returned paths (tie-break must not depend on response order). */
  var reversePaths = true

  private def failMaybe(): Unit =
    permanentFailure.foreach(m => throw IllegalStateException(m))
    if transientFailures > 0 then
      transientFailures -= 1
      throw TransientStorageException("throttled")

  private def json(v: NeptuneValue): ujson.Value = v match
    case NeptuneValue.Str(s)     => ujson.Str(s)
    case NeptuneValue.IntV(i)    => ujson.Num(i)
    case NeptuneValue.LongV(l)   => ujson.Num(l.toDouble)
    case NeptuneValue.DoubleV(d) => ujson.Num(d)
    case NeptuneValue.BoolV(b)   => ujson.Bool(b)

  private def props(m: Map[String, NeptuneValue]) =
    ujson.Obj.from(m.toVector.map((k, v) => k -> json(v)))
  private def node(n: GraphNode) = ujson.Obj("nodeId" -> n.id, "props" -> props(n.properties))
  private def rm(r: ResearcherWithMetrics) = ujson.Obj(
    "nodeId" -> r.researcher.id,
    "props" -> props(r.researcher.properties),
    "metricsId" -> r.metrics.id,
    "metricsProps" -> props(r.metrics.properties)
  )
  private def rel(e: GraphRel) = ujson.Obj(
    "edgeId" -> e.id,
    "startId" -> e.startId,
    "endId" -> e.endId,
    "edgeProps" -> props(e.properties)
  )
  private def get[A](e: Either[String, A]): A =
    e.fold(m => throw IllegalStateException(m), identity)

  private lazy val allEdges: Map[String, GraphRel] =
    (for
      (wid, _) <- Windows
      r <- researchers.values.map(_._1)
      h <- get(fake.coauthors(r, wid, 100))
    yield h.edge.id -> h.edge).toMap

  def openCypher(query: String, parametersJson: String, timeoutMs: Long): ujson.Value =
    failMaybe()
    val p = ujson.read(parametersJson)
    cypherCalls += query -> p
    def s(k: String) = p(k).str
    def n(k: String) = p(k).num.toInt
    val T = GraphTemplates.CypherTexts
    val rows: Seq[ujson.Value] =
      if query == T(TemplateId.T1_RESEARCHER_BY_ID) then
        get(fake.researcherById(s("researcherId"))).map(node).toSeq
      else if query == T(TemplateId.T2_RESEARCHERS_BY_NAME_KEY) then
        get(fake.researchersByNameKey(s("nameKey"), n("limit"))).map(node)
      else if query == T(TemplateId.T3_METRICS_BY_RESEARCHER_AND_WINDOW) then
        // The fake looks metrics up by (researcher, window); find the node by its ID instead.
        researchers.values
          .map(_._1)
          .toSeq
          .flatMap(r => Windows.flatMap(w => get(fake.metrics(r, w._1))))
          .filter(_.id == s("metricsNodeId"))
          .map(node)
      else if query == T(TemplateId.T4_COAUTHORS_IN_WINDOW) then
        get(fake.coauthors(s("researcherId"), s("windowId"), n("limit"))).map { h =>
          ujson.Obj(
            "coauthorId" -> h.coauthor.id,
            "coauthorProps" -> props(h.coauthor.properties),
            "edgeId" -> h.edge.id,
            "startId" -> h.edge.startId,
            "endId" -> h.edge.endId,
            "edgeProps" -> props(h.edge.properties)
          )
        }
      else if query == T(TemplateId.T5_PATH_EDGES) then
        p("edgeIds").arr.toSeq.flatMap(e => allEdges.get(e.str)).map(rel)
      else if query == T(TemplateId.T6_COMMUNITY_MEMBERS) then
        get(fake.communityMembers(s("communityId"), s("windowId"), n("limit"))).map(rm)
      else if query == T(TemplateId.T8_WORK_BY_ID) then
        get(fake.workById(s("workId"))).map(node).toSeq
      else if query == T(TemplateId.T9_INSTITUTIONS_OF_RESEARCHER) then
        get(fake.institutions(s("researcherId"), n("limit"))).map { h =>
          ujson.Obj(
            "institutionId" -> h.institution.id,
            "institutionProps" -> props(h.institution.properties),
            "edgeId" -> h.edge.id,
            "startId" -> h.edge.startId,
            "endId" -> h.edge.endId,
            "edgeProps" -> props(h.edge.properties)
          )
        }
      else if query == T(TemplateId.GUARD_RESEARCHER_GRAPH_RUN_IDS) then
        get(fake.researcherGraphRunIds(n("limit"))).toSeq.map(id => ujson.Obj("graphRunId" -> id))
      else
        RankMetric.values.find(m => GraphTemplates.TopResearcherTexts(m) == query) match
          case Some(m) =>
            get(fake.topResearchers(m, s("windowId"), n("limit")))
              .map(r =>
                rm(ResearcherWithMetrics(r.researcher, r.metrics)).obj
                  .addOne("value" -> json(r.value))
              )
              .map(o => ujson.Obj.from(o))
          case None => throw IllegalStateException(s"query not on the allowlist: $query")
    ujson.Arr.from(rows)

  private val GremlinForm =
    ("g\\.with\\('evaluationTimeout', ([0-9]+)L\\)\\.V\\('([A-Za-z0-9:._\\-]+)'\\)\\.hasLabel\\('Researcher'\\)" +
      "\\.repeat\\(bothE\\('COAUTHORED_WITH'\\)\\.has\\('windowId', '([a-z0-9\\-]+)'\\)\\.otherV\\(\\)" +
      "\\.hasLabel\\('Researcher'\\)\\.simplePath\\(\\)\\)\\.times\\(([0-9]+)\\)\\.hasId\\('([A-Za-z0-9:._\\-]+)'\\)" +
      "\\.path\\(\\)\\.by\\(T\\.id\\)\\.limit\\(([0-9]+)\\)").r

  def gremlin(query: String, timeoutMs: Long): ujson.Value =
    failMaybe()
    gremlinCalls += query
    query match
      case GremlinForm(_, src, wid, depth, tgt, cap) =>
        val adj = allEdges.values.filter(_.str("windowId").contains(wid)).toVector
        def walk(path: Vector[String], k: Int): Vector[Vector[String]] =
          if k == 0 then (if path.last == tgt then Vector(path) else Vector.empty)
          else
            adj.flatMap { e =>
              val here = path.last
              val other = if e.startId == here then Some(e.endId)
              else if e.endId == here then Some(e.startId)
              else None
              other.filterNot(path.contains).toVector.flatMap(o => walk(path :+ e.id :+ o, k - 1))
            }
        val all = walk(Vector(src), depth.toInt).take(cap.toInt)
        val ordered =
          if reversePaths then all.sortBy(_.toString).reverse else all.sortBy(_.toString)
        // GraphSON 3 untyped: {"data": [{"labels": [...], "objects": [...]}], "meta": {}}
        ujson.Obj(
          "data" -> ujson.Arr.from(
            ordered.map(p =>
              ujson.Obj(
                "labels" -> ujson.Arr.from(p.map(_ => ujson.Arr())),
                "objects" -> ujson.Arr.from(p.map(ujson.Str(_)))
              )
            )
          ),
          "meta" -> ujson.Obj()
        )
      case _ => throw IllegalStateException(s"Gremlin text not of the T5 form: $query")

  def startLoaderJob(job: LoaderJobSpec): String =
    failMaybe()
    loaderJobs += job
    s"load-${loaderJobs.size}"

  def loaderJobStatus(loadId: String): ujson.Value =
    failMaybe()
    statusPayload

  def close(): Unit = ()

/** The live Neptune adapter (query building, decoding, retries, refusal) without AWS. */
class NeptuneAdapterSuite extends munit.FunSuite:
  private lazy val fake = PhaseSixGraph.loadedFake()
  private val templates = GraphTemplates(Fixtures.storage.neptune)

  private def live(
      target: Option[NeptuneGraphStore.LoadTarget] = None
  ): (NeptuneGraphStore, FixtureNeptuneClient, mutable.ArrayBuffer[Long]) =
    val client = FixtureNeptuneClient(fake)
    val (retrier, sleeps) = Fixtures.recordingRetrier()
    (NeptuneGraphStore(client, templates, retrier, target), client, sleeps)

  private def ok[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)

  test("live and fake return the same results for T1 to T8 on the fixture") {
    val (g, _, _) = live()
    assertEquals(ok(g.researcherById(id("D"))), ok(fake.researcherById(id("D"))))
    assertEquals(
      ok(g.researchersByNameKey("xi xu", 10)),
      ok(fake.researchersByNameKey("xi xu", 10))
    )
    assertEquals(ok(g.metrics(id("B"), "all-years")), ok(fake.metrics(id("B"), "all-years")))
    assertEquals(
      ok(g.coauthors(id("C1"), "all-years", 10)),
      ok(fake.coauthors(id("C1"), "all-years", 10))
    )
    assertEquals(
      ok(g.shortestPath(id("C3"), id("A2"), "all-years", 4)),
      ok(fake.shortestPath(id("C3"), id("A2"), "all-years", 4))
    )
    assertEquals(
      ok(g.shortestPath(id("S"), id("D"), "all-years", 6)),
      ok(fake.shortestPath(id("S"), id("D"), "all-years", 6))
    )
    val community = communityId("all-years", "C2")
    assertEquals(
      ok(g.communityMembers(community, "all-years", 10)),
      ok(fake.communityMembers(community, "all-years", 10))
    )
    RankMetric.values.foreach { m =>
      assertEquals(
        ok(g.topResearchers(m, "all-years", 5)),
        ok(fake.topResearchers(m, "all-years", 5)),
        m.toString
      )
    }
    assertEquals(ok(g.workById(workId(4))), ok(fake.workById(workId(4))))
    assertEquals(ok(g.researcherGraphRunIds(10)), Set(Fixtures.GraphRunId))
    assertEquals(ok(g.institutions(id("A1"), 10)), ok(fake.institutions(id("A1"), 10)))
  }

  test("T9 sends its allowlisted constant text with the researcher ID and limit as parameters") {
    val (g, client, _) = live()
    ok(g.institutions(id("A1"), 5))
    val (text, params) = client.cypherCalls.last
    assertEquals(text, GraphTemplates.CypherTexts(TemplateId.T9_INSTITUTIONS_OF_RESEARCHER))
    assertEquals(params, ujson.Obj("researcherId" -> id("A1"), "limit" -> 5))
    assert(!text.contains(id("A1")))
    assert(templates.institutionsOfResearcher("orcid:x') DETACH DELETE r //", 5).isLeft)
    assert(templates.institutionsOfResearcher(id("A1"), 0).isLeft)
    assert(templates.institutionsOfResearcher(id("A1"), 101).isLeft)
    // The three Phase 9 T7 metrics have their own constant texts, like the first six.
    assertEquals(GraphTemplates.TopResearcherTexts.size, 9)
    assert(
      GraphTemplates
        .TopResearcherTexts(RankMetric.CROSS_COMMUNITY_DEGREE)
        .contains("m.crossCommunityDegree IS NOT NULL")
    )
  }

  test(
    "T5 runs depth 1, 2, 3 and stops at the first depth with a path; tie-break ignores response order"
  ) {
    val (g, client, _) = live()
    val p = ok(g.shortestPath(id("C3"), id("A2"), "all-years", 4))
    assertEquals(p.researcherIds.map(lbl), Vector("C3", "C2", "B", "A2"))
    assertEquals(
      client.gremlinCalls.map(q => "times\\(([0-9])\\)".r.findFirstMatchIn(q).get.group(1)),
      mutable.ArrayBuffer("1", "2", "3")
    )
    client.reversePaths = false
    assertEquals(
      ok(g.shortestPath(id("C3"), id("A2"), "all-years", 4)).researcherIds.map(lbl),
      Vector("C3", "C2", "B", "A2")
    )
  }

  test("openCypher texts are allowlisted constants; every value travels as a parameter") {
    val (g, client, _) = live()
    // A DOI work ID may contain quotes and braces: it must never appear in the query text.
    val hostile = "doi:10.1234/x'})DETACH-DELETE(n)//\"{$limit"
    assert(scholarchain.core.ids.IdFormats.isWorkId(hostile))
    ok(g.workById(hostile))
    ok(g.researchersByNameKey("dan dee", 10))
    ok(g.coauthors(id("C1"), "all-years", 7))
    ok(g.topResearchers(RankMetric.CORENESS, "w2010", 3))
    client.cypherCalls.foreach { (text, params) =>
      assert(GraphTemplates.allCypherTexts.contains(text), text)
      assert(!text.contains(hostile) && !text.contains("dan dee") && !text.contains(id("C1")), text)
    }
    assertEquals(client.cypherCalls.head._2, ujson.Obj("workId" -> hostile))
    assertEquals(
      client.cypherCalls(1)._2,
      ujson.Obj(
        "nameKey" -> "dan dee",
        "nameKeyPrefix" -> "dan dee;",
        "nameKeySuffix" -> ";dan dee",
        "nameKeyInfix" -> ";dan dee;",
        "limit" -> 10
      )
    )
    // No template text mutates the graph or interpolates anything.
    GraphTemplates.allCypherTexts.foreach { t =>
      assert(!"(?i)\\b(CREATE|MERGE|DELETE|SET|REMOVE|CALL|LOAD)\\b".r.findFirstIn(t).isDefined, t)
      assert(t.contains("LIMIT"), t)
    }
  }

  test("the Gremlin template is built only from validated IDs and bounded integers") {
    val req = ok(templates.pathRequest(id("C3"), id("A2"), "all-years", 4))
    val q = ok(templates.pathAtDepth(req, 2))
    assertEquals(
      q.text,
      s"g.with('evaluationTimeout', ${Fixtures.storage.neptune.queryTimeoutMs}L).V('${id("C3")}')" +
        ".hasLabel('Researcher').repeat(bothE('COAUTHORED_WITH').has('windowId', 'all-years')" +
        ".otherV().hasLabel('Researcher').simplePath()).times(2)" +
        s".hasId('${id("A2")}').path().by(T.id).limit(${Fixtures.storage.neptune.maxResultLimit})"
    )
    val hostile = Vector(
      "orcid:0000-0002-1825-0097').drop().V('",
      "openalex:A1'",
      "sc:researcher:sc-id-v1:abc\\",
      "x",
      null
    )
    hostile.foreach { h =>
      assert(templates.pathRequest(h, id("A2"), "all-years", 3).isLeft, String.valueOf(h))
      assert(templates.pathRequest(id("A2"), h, "all-years", 3).isLeft, String.valueOf(h))
    }
    assert(templates.pathRequest(id("C3"), id("A2"), "all-years').drop()", 3).isLeft)
    assert(templates.pathRequest(id("C3"), id("A2"), "all-years", 0).isLeft)
    assert(templates.pathRequest(id("C3"), id("A2"), "all-years", 7).isLeft)
    assert(templates.pathAtDepth(req, 5).isLeft) // beyond the request's maxDepth
    assert(templates.pathAtDepth(req.copy(sourceId = "x'"), 1).isLeft)
    assert(templates.pathAtDepth(req.copy(candidateCap = 1000), 1).isLeft)
    val (g, client, _) = live()
    assert(g.shortestPath("orcid:0000-0002-1825-0097').drop()", id("A2"), "all-years", 3).isLeft)
    assertEquals(client.gremlinCalls.size, 0)
  }

  test(
    "every template has a limit within [1, maxResultLimit] (T7 at most 100) and the query timeout"
  ) {
    val max = Fixtures.storage.neptune.maxResultLimit
    assert(templates.researchersByNameKey("dan dee", max).isRight)
    assert(templates.researchersByNameKey("dan dee", max + 1).isLeft)
    assert(templates.coauthorsInWindow(id("C1"), "all-years", 0).isLeft)
    assert(templates.communityMembers(communityId("all-years", "C2"), "all-years", max + 1).isLeft)
    assert(templates.topResearchers(RankMetric.WEIGHTED_DEGREE, "all-years", 101).isLeft)
    assert(templates.topResearchers(null, "all-years", 5).isLeft)
    assert(templates.pathEdges(Vector.fill(7)(edgeId("all-years", "A1", "A2"))).isLeft)
    assert(templates.pathEdges(Vector("sc:neptune-rel:x")).isLeft)
    val q = ok(templates.researcherById(id("A1")))
    assertEquals(q.timeoutMs, Fixtures.storage.neptune.queryTimeoutMs)
  }

  test("transient read failures are retried with the configured backoff; permanent ones are not") {
    val (g, client, sleeps) = live()
    client.transientFailures = 2
    assert(ok(g.researcherById(id("A1"))).isDefined)
    assertEquals(sleeps.size, 2)
    client.transientFailures = 99
    val r = g.researcherById(id("A1"))
    assert(r.left.exists(_.contains("after retries")), r.toString)
    client.transientFailures = 0
    client.permanentFailure = Some("MalformedQueryException")
    val before = client.cypherCalls.size
    assert(g.workById(workId(1)).isLeft)
    assertEquals(client.cypherCalls.size, before)
  }

  test("a READ adapter refuses loads; a LOAD adapter starts each job once (never retried)") {
    val (readOnly, c0, _) = live()
    val src = S3Layout.neptuneNodesPrefix(Fixtures.GraphRunId).toOption.get
    assert(readOnly.startBulkLoad(BulkLoadRequest(src, Vector.empty)).isLeft)
    assertEquals(c0.loaderJobs.size, 0)
    val target =
      NeptuneGraphStore.LoadTarget("example-graph-bucket", "example-loader-role", "example-region")
    val (g, client, _) = live(Some(target))
    assertEquals(g.startBulkLoad(BulkLoadRequest(src, Vector("load-0"))), Right("load-1"))
    assertEquals(
      client.loaderJobs.head,
      LoaderJobSpec(
        s"s3://example-graph-bucket/${src.key}",
        "example-loader-role",
        "example-region",
        Vector("load-0")
      )
    )
    client.transientFailures = 1
    assert(g.startBulkLoad(BulkLoadRequest(src, Vector.empty)).isLeft)
    assertEquals(client.loaderJobs.size, 1)
    assert(
      g.startBulkLoad(BulkLoadRequest(S3Location(BucketRole.RAG, src.key), Vector.empty)).isLeft
    )
  }

  test("loader status payloads decode to job states, record counts, and error samples") {
    def status(s: String, extra: (String, ujson.Value)*) =
      NeptuneGraphStore.decodeStatus(
        "L1",
        ujson.Obj("overallStatus" -> ujson.Obj.from(Seq("status" -> ujson.Str(s)) ++ extra))
      )
    assertEquals(status("LOAD_IN_QUEUE").map(_.state), Right(BulkLoadState.QUEUED))
    assertEquals(status("LOAD_IN_PROGRESS").map(_.state), Right(BulkLoadState.RUNNING))
    assertEquals(
      status("LOAD_COMPLETED", "totalRecords" -> ujson.Num(42)).map(s =>
        (s.state, s.recordsLoaded, s.errorCount)
      ),
      Right((BulkLoadState.COMPLETED, 42L, 0L))
    )
    val failed = NeptuneGraphStore
      .decodeStatus(
        "L2",
        ujson.Obj(
          "overallStatus" -> ujson
            .Obj("status" -> "LOAD_FAILED", "parsingErrors" -> 2, "insertErrors" -> 1),
          "errors" -> ujson.Obj(
            "errorLogs" -> ujson.Arr(
              ujson.Obj(
                "errorCode" -> "PARSING_ERROR",
                "errorMessage" -> "bad",
                "fileName" -> "f.csv",
                "recordNum" -> 3
              )
            )
          )
        )
      )
      .fold(fail(_), identity)
    assertEquals((failed.state, failed.errorCount), (BulkLoadState.FAILED, 3L))
    assertEquals(
      failed.errors,
      Vector("overall status LOAD_FAILED", "PARSING_ERROR f.csv record 3: bad")
    )
    assertEquals(
      status("LOAD_S3_ACCESS_DENIED_ERROR").map(s => (s.state, s.errorCount)),
      Right((BulkLoadState.FAILED, 1L))
    )
    assert(NeptuneGraphStore.decodeStatus("L3", ujson.Obj()).isLeft)
  }

  test("the live Neptune and S3 Vectors adapters refuse to start without configuration") {
    def vars(e: Either[Vector[scholarchain.core.config.ConfigError], ?]) =
      e.left.toOption.get.flatMap(_.envVar).toSet
    val noEmulator = scholarchain.storage.aws.AwsClients.NoEmulator
    assertEquals(
      vars(NeptuneGraphStore.create(Fixtures.storage, GraphAccess.READ, noEmulator)),
      Set("AWS_REGION", "SCHOLARCHAIN_NEPTUNE_ENDPOINT")
    )
    assertEquals(
      vars(NeptuneGraphStore.create(Fixtures.storage, GraphAccess.LOAD, noEmulator)),
      Set(
        "AWS_REGION",
        "SCHOLARCHAIN_NEPTUNE_ENDPOINT",
        "SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN",
        "SCHOLARCHAIN_GRAPH_BUCKET"
      )
    )
    assertEquals(
      vars(scholarchain.storage.vector.S3VectorsBackend.create(Fixtures.storage, noEmulator)),
      Set("AWS_REGION", "SCHOLARCHAIN_VECTOR_BUCKET")
    )
    assert(scholarchain.storage.vector.S3VectorsBackend.store(Fixtures.storage, noEmulator).isLeft)
    // Partly configured: the endpoint alone is not enough for LOAD.
    val env = Fixtures.MinimalEnv ++ Map(
      "AWS_REGION" -> "eu-west-1",
      "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "graph.example.internal"
    )
    val cfg = ConfigLoader
      .load(env, Fixtures.repoRoot)
      .fold(es => fail(es.map(_.message).mkString("; ")), identity)
    assertEquals(
      vars(NeptuneGraphStore.create(cfg.storage, GraphAccess.LOAD, cfg.emulator)),
      Set("SCHOLARCHAIN_NEPTUNE_LOADER_ROLE_ARN", "SCHOLARCHAIN_GRAPH_BUCKET")
    )
  }
