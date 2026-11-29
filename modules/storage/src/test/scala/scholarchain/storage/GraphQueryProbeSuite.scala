package scholarchain.storage

import scholarchain.storage.ParityGraph.*
import scholarchain.storage.graph.*

/** GraphQueryProbe (Phase 14 retrieval repair, step 2): every read template once, limit 1, for one
  * researcher; per read {name, ok, rows, latencyMs, errorClass}; no raw store message.
  */
class GraphQueryProbeSuite extends munit.FunSuite:
  private val Raw = "RAW-PROBE-DETAIL-41aa host=db.cluster-internal.example"

  private val Names = Vector(
    "GUARD_RESEARCHER_GRAPH_RUN_IDS",
    "T1_RESEARCHER_BY_ID",
    "T2_RESEARCHERS_BY_NAME_KEY",
    "T3_METRICS_BY_RESEARCHER_AND_WINDOW",
    "T4_COAUTHORS_IN_WINDOW",
    "T5_SHORTEST_PATH",
    "T6_COMMUNITY_MEMBERS",
    "T7_TOP_RESEARCHERS:DISTINCT_COAUTHORS",
    "T8_WORK_BY_ID",
    "T9_INSTITUTIONS_OF_RESEARCHER"
  )

  /** A clock that advances 7 ms per reading (each probed read takes two readings). */
  private def clock(): () => Long =
    var now = 0L
    () =>
      now += 7_000_000L
      now

  private def ok[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)

  test("healthy Neptune: every read runs once with limit 1 and succeeds, in probe order") {
    val (g, http) = RecordedNeptuneClient.store()
    val report = ok(GraphQueryProbe.run(g, P, W, nanoTime = clock()))
    assertEquals(report.results.map(_.name), Names)
    assert(report.allOk, report)
    assertEquals(report.results.map(_.rows), Vector(1, 1, 1, 1, 1, 1, 1, 1, 1, 1))
    assert(report.results.forall(_.latencyMs == 7L), report)
    assert(report.results.forall(_.errorClass.isEmpty), report)
    // Limit 1 on every limited openCypher read; T5 at one hop (one Gremlin level).
    val cypher = http.seen.filter(_.path.endsWith("/opencypher"))
    cypher.foreach { r =>
      r.cypherParams.obj.get("limit").foreach(l => assertEquals(l.num, 1d, r.cypherText.toString))
    }
    val levels = http.seen.flatMap(_.gremlinText).flatMap(ParityGraph.parseT5)
    assertEquals(levels.map(_._4).toVector, Vector(1))
    // Each template (T5 counts its edge read separately) is sent exactly once.
    val templates = cypher.flatMap(_.cypherText).flatMap(ParityGraph.templateOf)
    assertEquals(templates.distinct.size, templates.size, templates)
  }

  test("the local backend probes the same reads with the same row counts") {
    val neptune = ok(GraphQueryProbe.run(RecordedNeptuneClient.store()._1, P, W))
    val local = ok(GraphQueryProbe.run(ParityGraph.local(), P, W))
    assertEquals(
      local.results.map(r => (r.name, r.ok, r.rows)),
      neptune.results.map(r => (r.name, r.ok, r.rows))
    )
  }

  test("a failing read is reported by class only (TIMEOUT, BAD_QUERY); the others still run") {
    val (g, _) = RecordedNeptuneClient.store((req: SeenRequest) =>
      req.cypherText.flatMap(ParityGraph.templateOf) match
        case Some(t) if t.startsWith("T7_TOP_RESEARCHERS") =>
          RecordedResponse.error(500, "TimeLimitExceededException", Raw)
        case Some("T9_INSTITUTIONS_OF_RESEARCHER") =>
          RecordedResponse.error(400, "MalformedQueryException", Raw)
        case _ => RecordedNeptuneClient.parity(req)
    )
    val report = ok(GraphQueryProbe.run(g, P, W, nanoTime = clock()))
    assert(!report.allOk)
    val byName = report.results.map(r => r.name -> r).toMap
    assertEquals(
      byName("T7_TOP_RESEARCHERS:DISTINCT_COAUTHORS"),
      ProbeResult("T7_TOP_RESEARCHERS:DISTINCT_COAUTHORS", false, 0, 7L, Some("TIMEOUT"))
    )
    assertEquals(byName("T9_INSTITUTIONS_OF_RESEARCHER").errorClass, Some("BAD_QUERY"))
    assertEquals(report.results.count(_.ok), Names.size - 2)
    val json = ujson.write(report.toJson)
    assert(!json.contains(Raw) && !json.contains("db.cluster-internal"), json)
    assert(!json.contains("MalformedQueryException"), json) // class only, not even the code
  }

  test("reads without an input (no coauthor, no metrics in the window) are NO_INPUT, not ok") {
    val (g, _) = RecordedNeptuneClient.store()
    val report = ok(GraphQueryProbe.run(g, U, W))
    val byName = report.results.map(r => r.name -> r).toMap
    assert(byName("T1_RESEARCHER_BY_ID").ok)
    assertEquals(byName("T4_COAUTHORS_IN_WINDOW").rows, 0)
    assert(byName("T4_COAUTHORS_IN_WINDOW").ok)
    Vector("T5_SHORTEST_PATH", "T6_COMMUNITY_MEMBERS", "T8_WORK_BY_ID").foreach { n =>
      assertEquals(byName(n).errorClass, Some(GraphQueryProbe.NoInput), n)
      assert(!byName(n).ok, n)
    }
    assert(!report.allOk)
  }

  test("an invalid researcher ID or window is refused before any read") {
    val (g, http) = RecordedNeptuneClient.store()
    assert(GraphQueryProbe.run(g, "x') DETACH DELETE r //", W).isLeft)
    assert(GraphQueryProbe.run(g, P, "y2015'); drop").isLeft)
    assert(GraphQueryProbe.run(g, P, W, rankMetrics = Vector.empty).isLeft)
    assertEquals(http.seen.size, 0)
  }

  test("several T7 metrics are each probed once; a wrapper's messages use the given classifier") {
    val (g, _) = RecordedNeptuneClient.store()
    val report = ok(
      GraphQueryProbe.run(
        g,
        P,
        W,
        rankMetrics = Vector(RankMetric.WEIGHTED_DEGREE, RankMetric.MAX_TEAM_SIZE)
      )
    )
    assertEquals(
      report.results.map(_.name).filter(_.startsWith("T7")),
      Vector("T7_TOP_RESEARCHERS:WEIGHTED_DEGREE", "T7_TOP_RESEARCHERS:MAX_TEAM_SIZE")
    )
    // A guard in front of the store answers with its own text: classified by the caller.
    val guarded = new GraphStore:
      private val inner = ParityGraph.local()
      private val Guard = "graph template call timed out"
      def researcherGraphRunIds(limit: Int) = inner.researcherGraphRunIds(limit)
      def startBulkLoad(r: BulkLoadRequest) = Left("read-only")
      def bulkLoadStatus(id: String) = Left("read-only")
      def researcherById(id: String) = inner.researcherById(id)
      def researchersByNameKey(k: String, l: Int) = inner.researchersByNameKey(k, l)
      def metrics(r: String, w: String) = inner.metrics(r, w)
      def coauthors(r: String, w: String, l: Int) = Left(Guard)
      def shortestPath(a: String, b: String, w: String, d: Int) = inner.shortestPath(a, b, w, d)
      def communityMembers(c: String, w: String, l: Int) = inner.communityMembers(c, w, l)
      def topResearchers(m: RankMetric, w: String, l: Int) = inner.topResearchers(m, w, l)
      def workById(id: String) = inner.workById(id)
      def institutions(r: String, l: Int) = throw IllegalStateException(Raw)
    val classified = ok(
      GraphQueryProbe.run(
        guarded,
        P,
        W,
        classify = m =>
          if m == "graph template call timed out" then GraphErrorClass.TIMEOUT
          else GraphError.classify(m)
      )
    )
    val byName = classified.results.map(r => r.name -> r).toMap
    assertEquals(byName("T4_COAUTHORS_IN_WINDOW").errorClass, Some("TIMEOUT"))
    // An exception thrown by a store is caught and classified, never propagated or quoted.
    assertEquals(byName("T9_INSTITUTIONS_OF_RESEARCHER").errorClass, Some("STORE_FAILURE"))
    assert(!ujson.write(classified.toJson).contains(Raw))
    // T5 and T8 needed T4's coauthor; T8 falls back to the metrics' maximum-team work.
    assertEquals(byName("T5_SHORTEST_PATH").errorClass, Some(GraphQueryProbe.NoInput))
    assert(byName("T8_WORK_BY_ID").ok, byName("T8_WORK_BY_ID").toString)
  }
