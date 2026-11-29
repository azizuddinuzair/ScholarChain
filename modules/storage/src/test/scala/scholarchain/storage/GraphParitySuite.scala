package scholarchain.storage

import scholarchain.core.ids.NameKey
import scholarchain.core.model.PathStatus
import scholarchain.core.storage.{NeptuneLabel, NeptuneLoadContract, NeptuneRelType, NeptuneValue}
import scholarchain.storage.ParityGraph.*
import scholarchain.storage.graph.*

/** The GraphStore contract (Phase 14 retrieval repair, step 2): the SAME assertions run against the
  * local backend ([[LocalGraphStore]]), the Neptune fake ([[InMemoryGraphStore]]), and the live
  * Neptune adapter ([[NeptuneGraphStore]] over [[RecordedNeptuneClient]]: hand-listed Neptune HTTPS
  * response bodies through the SDK document conversion and the live client's error classification),
  * on one small known graph ([[ParityGraph]]). Expected values are hand-checked, never computed by
  * a store.
  */
class GraphParitySuite extends munit.FunSuite:
  private def ok[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)

  private lazy val localStore = ParityGraph.local()
  private lazy val fakeStore = ParityGraph.inMemory()
  private lazy val (neptuneStore, neptuneHttp) = RecordedNeptuneClient.store()

  private val stores: Vector[(String, () => GraphStore)] = Vector(
    "local" -> (() => localStore),
    "in-memory fake" -> (() => fakeStore),
    "Neptune adapter (recorded HTTPS)" -> (() => neptuneStore)
  )

  private def ids(ns: Vector[GraphNode]) = ns.map(_.id)

  stores.foreach { (name, store) =>
    def g = store()

    test(s"$name: T1 researcher by ID, typed neptune-load-v2 properties, nameKeys a ';' String") {
      val p = ok(g.researcherById(P)).getOrElse(fail("P missing"))
      assertEquals(p.label, "Researcher")
      assertEquals(p.str("displayName"), Some("Pia Park"))
      assertEquals(p.properties.get("identityConfidence"), Some(NeptuneValue.DoubleV(1.0)))
      assertEquals(p.str("graphRunId"), Some(Fixtures.GraphRunId))
      val q = ok(g.researcherById(Q)).getOrElse(fail("Q missing"))
      assertEquals(q.properties.get("identityConfidence"), Some(NeptuneValue.DoubleV(0.875)))
      // neptune-load-v2: nameKeys is ONE String (no array type), keys joined with ';'.
      assertEquals(q.properties.get("nameKeys"), Some(NeptuneValue.Str(keysOf(QNames))))
      assert(keysOf(QNames).contains(NameKey.ListDelimiter), keysOf(QNames))
      assertEquals(q.nameKeys, NameKey.decodeList(keysOf(QNames)).toOption.get)
      assertEquals(ok(g.researcherById(Missing)), None)
      assert(g.researcherById("orcid:x') DETACH DELETE r //").isLeft)
    }

    test(s"$name: T2 exact delimited name-key match, every candidate, by ID") {
      assertEquals(ids(ok(g.researchersByNameKey("pia park", 10))), Vector(P, S))
      assertEquals(ids(ok(g.researchersByNameKey("pia park", 1))), Vector(P))
      val qKeys = NameKey.decodeList(keysOf(QNames)).toOption.get
      assert(qKeys.size >= 2, qKeys)
      qKeys.foreach(k => assertEquals(ids(ok(g.researchersByNameKey(k, 10))), Vector(Q), k))
      // A prefix of a stored key is not a key.
      assertEquals(ok(g.researchersByNameKey("quinn", 10)), Vector.empty)
      assert(g.researchersByNameKey("Pia Park", 10).isLeft) // not a normalized key
    }

    test(s"$name: T3 metrics by researcher and window, typed Long, Int, Double, Bool") {
      val m = ok(g.metrics(P, W)).getOrElse(fail("P metrics missing"))
      assertEquals(m.id, metricsId(P, W))
      assertEquals(m.label, "ResearcherMetrics")
      assertEquals(m.properties.get("publicationCount"), Some(NeptuneValue.LongV(4L)))
      assertEquals(m.properties.get("windowStartYear"), Some(NeptuneValue.IntV(2015)))
      assertEquals(m.properties.get("averageCoauthorsPerPaper"), Some(NeptuneValue.DoubleV(1.5)))
      assertEquals(m.properties.get("inLargestComponent"), Some(NeptuneValue.BoolV(true)))
      assertEquals(m.str("communityId"), Some(C1))
      assertEquals(m.str("researcherId"), Some(P))
      assertEquals(m.properties.get("participationCoefficient"), None) // empty field: absent
      val old = ok(g.metrics(P, W2)).getOrElse(fail("P W2 metrics missing"))
      assertEquals(old.properties.get("inLargestComponent"), Some(NeptuneValue.BoolV(false)))
      assertEquals(ok(g.metrics(U, W)), None)
    }

    test(s"$name: T4 coauthors in the window by joint count, then ID; window-filtered") {
      val hits = ok(g.coauthors(P, W, 10))
      assertEquals(hits.map(_.coauthor.id), Vector(Q, R))
      assertEquals(hits.map(_.edge.long("jointPublicationCount")), Vector(Some(3L), Some(1L)))
      assertEquals(hits.map(_.edge.id), Vector(edgeId(W, P, Q), edgeId(W, P, R)))
      assert(hits.forall(_.edge.relType == "COAUTHORED_WITH"))
      assert(hits.forall(_.edge.str("windowId").contains(W)))
      assertEquals(
        hits.head.edge.str("representativeWorkIds"),
        Some(NeptuneLoadContract.jsonStrings(Vector(Work1)))
      )
      assertEquals((hits.head.edge.startId, hits.head.edge.endId), (P, Q))
      assertEquals(ok(g.coauthors(P, W, 1)).map(_.coauthor.id), Vector(Q))
      assertEquals(ok(g.coauthors(Q, W, 10)).map(_.coauthor.id), Vector(P, S))
      assertEquals(ok(g.coauthors(P, W2, 10)).map(_.coauthor.id), Vector(U))
      assertEquals(ok(g.coauthors(U, W, 10)), Vector.empty)
      assert(g.coauthors(P, W, 0).isLeft)
    }

    test(s"$name: T5 shortest path, smallest-ID parent tie-break, not-connected, one hop") {
      val ps = ok(g.shortestPath(P, S, W, 3))
      assertEquals(ps.status, PathStatus.CONNECTED)
      assertEquals(ps.researcherIds, Vector(P, Q, S))
      assertEquals(ps.edges.map(_.id), Vector(edgeId(W, P, Q), edgeId(W, Q, S)))
      assertEquals(ps.hopCount, Some(2))
      assertEquals(ps.shortestPathsSeen, 2)
      assert(ps.tieBreakExhaustive)
      val pu = ok(g.shortestPath(P, U, W, 3))
      assertEquals(pu.status, PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH)
      assertEquals(pu.researcherIds, Vector.empty)
      val pq = ok(g.shortestPath(P, Q, W, 1))
      assertEquals(pq.researcherIds, Vector(P, Q))
      assertEquals(pq.edges.map(_.long("jointPublicationCount")), Vector(Some(3L)))
      assert(g.shortestPath(P, P, W, 3).isLeft)
      assert(g.shortestPath(P, S, W, 7).isLeft)
    }

    test(s"$name: T6 community members of the window, by researcher ID, with metrics") {
      val c1 = ok(g.communityMembers(C1, W, 10))
      assertEquals(c1.map(_.researcher.id), Vector(P, Q))
      assertEquals(c1.map(_.metrics.id), Vector(metricsId(P, W), metricsId(Q, W)))
      assertEquals(ok(g.communityMembers(C1, W, 1)).map(_.researcher.id), Vector(P))
      assertEquals(ok(g.communityMembers(C2, W, 10)).map(_.researcher.id), Vector(R, S))
    }

    test(s"$name: T7 ranking by value descending, then researcher ID; absent metric skipped") {
      val wd = ok(g.topResearchers(RankMetric.WEIGHTED_DEGREE, W, 3))
      assertEquals(wd.map(r => (r.rank, r.researcher.id)), Vector((1, P), (2, Q), (3, R)))
      assertEquals(
        wd.map(_.value),
        Vector(NeptuneValue.LongV(4), NeptuneValue.LongV(4), NeptuneValue.LongV(2))
      )
      assertEquals(wd.map(_.metrics.id), Vector(metricsId(P, W), metricsId(Q, W), metricsId(R, W)))
      val pubs = ok(g.topResearchers(RankMetric.PUBLICATIONS, W, 4))
      assertEquals(pubs.map(_.researcher.id), Vector(P, Q, R, S))
      assertEquals(
        ok(g.topResearchers(RankMetric.CORENESS, W, 2)).map(_.value),
        Vector(NeptuneValue.IntV(1), NeptuneValue.IntV(1))
      )
      assertEquals(ok(g.topResearchers(RankMetric.PARTICIPATION_COEFFICIENT, W, 3)), Vector.empty)
      assert(g.topResearchers(RankMetric.PUBLICATIONS, W, 101).isLeft)
    }

    test(s"$name: T8 work by ID, T9 institutions, graph run IDs") {
      val w = ok(g.workById(Work1)).getOrElse(fail("W01 missing"))
      assertEquals(w.str("title"), Some("Parity work one"))
      assertEquals(w.properties.get("year"), Some(NeptuneValue.IntV(2020)))
      assertEquals(ok(g.workById("dblp:conf/px/W99")), None)
      val inst = ok(g.institutions(P, 10))
      assertEquals(inst.map(_.institution.id), Vector(Inst))
      assertEquals(
        inst.map(h => (h.edge.relType, h.edge.startId, h.edge.endId)),
        Vector(
          ("AFFILIATED_WITH", P, Inst)
        )
      )
      assertEquals(inst.head.institution.str("countryCode"), Some("NL"))
      assertEquals(ok(g.institutions(Q, 10)), Vector.empty)
      assertEquals(ok(g.researcherGraphRunIds(10)), Set(Fixtures.GraphRunId))
    }
  }

  test(
    "the three stores return EQUAL results (nodes, relationships, typed values) for every read"
  ) {
    def all(g: GraphStore): Vector[Any] = Vector(
      g.researcherById(P),
      g.researcherById(Q),
      g.researchersByNameKey("pia park", 10),
      g.metrics(P, W),
      g.metrics(S, W),
      g.coauthors(P, W, 10),
      g.coauthors(Q, W, 10),
      g.shortestPath(P, S, W, 3),
      g.shortestPath(P, U, W, 3),
      g.communityMembers(C1, W, 10),
      g.communityMembers(C2, W, 10),
      g.workById(Work1),
      g.institutions(P, 10),
      g.researcherGraphRunIds(10)
    ) ++ RankMetric.values.toVector.map(m => g.topResearchers(m, W, 4))
    val expected = all(localStore)
    assert(expected.forall(_.asInstanceOf[Either[String, ?]].isRight), expected)
    assertEquals(all(fakeStore), expected)
    assertEquals(all(neptuneStore), expected)
  }

  test("the Neptune adapter sends only allowlisted texts, values as parameters, T5 as levels") {
    val (g, http) = RecordedNeptuneClient.store()
    ok(g.researchersByNameKey("pia park", 10))
    ok(g.shortestPath(P, S, W, 3))
    ok(g.topResearchers(RankMetric.WEIGHTED_DEGREE, W, 3))
    val cypher = http.seen.filter(_.path.endsWith("/opencypher"))
    assert(cypher.nonEmpty)
    cypher.foreach { r =>
      val text = r.cypherText.getOrElse(fail(s"no query in ${r.body}"))
      assert(GraphTemplates.allCypherTexts.contains(text), text)
      assert(!text.contains(P) && !text.contains("pia park") && !text.contains(W), text)
    }
    assertEquals(
      cypher.head.cypherParams,
      ujson.Obj(
        "nameKey" -> "pia park",
        "nameKeyPrefix" -> "pia park;",
        "nameKeySuffix" -> ";pia park",
        "nameKeyInfix" -> ";pia park;",
        "limit" -> 10
      )
    )
    val levels = http.seen.flatMap(_.gremlinText).flatMap(ParityGraph.parseT5)
    assertEquals(levels.map(_._4).toVector, Vector(1, 2))
    // Every level runs within the remaining share of ONE query-timeout budget.
    assert(levels.forall(_._1 <= Fixtures.storage.neptune.queryTimeoutMs), levels)
  }

  // ---- the neptune-load-v2 schema the Neptune queries must match ---------------------------------

  /** The CSV headers of the neptune-load-v2 files loaded into Neptune in AWS window 1, copied
    * verbatim from `target/load-v2/run=e45b5aee.../neptune/{nodes,edges}/<element>/part-00000.csv`.
    */
  private val LoadV2Headers: Map[String, String] = Map(
    "Researcher" -> (":ID,:LABEL,displayName:String,dblpPersonNames:String,nameKeys:String," +
      "externalIds:String,mergeStatus:String,identityStatus:String,identityConfidence:Double," +
      "graphRunId:String"),
    "ResearcherMetrics" -> (":ID,:LABEL,researcherId:String,windowId:String,windowStartYear:Int," +
      "windowEndYear:Int,publicationCount:Long,distinctCoauthorCount:Long," +
      "totalCoauthorOccurrences:Long,averageCoauthorsPerPaper:Double," +
      "maximumCoauthorsOnOnePaper:Long,maximumTeamWorkIds:String,maximumTeamWorkCount:Long," +
      "weightedDegree:Long,componentId:String,componentSize:Long,inLargestComponent:Bool," +
      "communityId:String,communitySize:Long,approximateBetweenness:Double," +
      "crossCommunityDegree:Long,distinctOtherCommunityCount:Long," +
      "participationCoefficient:Double,bridgeScore:Double,coreness:Int,graphRunId:String"),
    "Work" -> ":ID,:LABEL,title:String,year:Int,venueId:String,doi:String,dblpKey:String",
    "Institution" -> ":ID,:LABEL,name:String,rorId:String,countryCode:String",
    "COAUTHORED_WITH" -> (":ID,:START_ID,:END_ID,:TYPE,windowId:String," +
      "jointPublicationCount:Long,firstCollaborationYear:Int,lastCollaborationYear:Int," +
      "representativeWorkIds:String,supportRowCount:Long"),
    "HAS_METRICS" -> ":ID,:START_ID,:END_ID,:TYPE,windowId:String",
    "AFFILIATED_WITH" -> ":ID,:START_ID,:END_ID,:TYPE"
  )

  /** name -> type of the property columns of one element. */
  private def columns(element: String): Map[String, String] =
    LoadV2Headers(element)
      .split(",")
      .toVector
      .filterNot(_.startsWith(":"))
      .map(h => h.substring(0, h.lastIndexOf(':')) -> h.substring(h.lastIndexOf(':') + 1))
      .toMap

  test("core's neptune-load headers equal the load-v2 files loaded into Neptune") {
    Vector(
      NeptuneLabel.Researcher,
      NeptuneLabel.ResearcherMetrics,
      NeptuneLabel.Work,
      NeptuneLabel.Institution
    ).foreach(l => assertEquals(NeptuneLoadContract.nodeHeaderLine(l), LoadV2Headers(l.toString)))
    Vector(
      NeptuneRelType.COAUTHORED_WITH,
      NeptuneRelType.HAS_METRICS,
      NeptuneRelType.AFFILIATED_WITH
    ).foreach(t => assertEquals(NeptuneLoadContract.relHeaderLine(t), LoadV2Headers(t.toString)))
  }

  test("every label, relationship type, and property in every query exists in load-v2 headers") {
    val NodePat = "\\((\\w+):(\\w+)\\)".r
    val RelPat = "\\[(\\w*):(\\w+)\\]".r
    val PropRef = "(?<![\\w$])([a-z]\\w*)\\.([A-Za-z]\\w*)".r
    GraphTemplates.allCypherTexts.foreach { text =>
      val vars = NodePat.findAllMatchIn(text).map(m => m.group(1) -> m.group(2)).toMap ++
        RelPat.findAllMatchIn(text).filter(_.group(1).nonEmpty).map(m => m.group(1) -> m.group(2))
      (NodePat.findAllMatchIn(text).map(_.group(2)) ++ RelPat.findAllMatchIn(text).map(_.group(2)))
        .foreach(l => assert(LoadV2Headers.contains(l), s"unknown label or type $l in: $text"))
      PropRef.findAllMatchIn(text).foreach { m =>
        val element = vars.getOrElse(m.group(1), fail(s"unbound variable ${m.group(1)} in: $text"))
        assert(
          columns(element).contains(m.group(2)),
          s"$element has no property ${m.group(2)} in: $text"
        )
      }
    }
    // Types the texts rely on: string operations on nameKeys (a ';'-joined String, not a list),
    // equality on String IDs, and a numeric column for every T7 metric.
    assertEquals(columns("Researcher")("nameKeys"), "String")
    assertEquals(columns("ResearcherMetrics")("windowId"), "String")
    assertEquals(columns("ResearcherMetrics")("communityId"), "String")
    assertEquals(columns("ResearcherMetrics")("researcherId"), "String")
    assertEquals(columns("COAUTHORED_WITH")("windowId"), "String")
    assertEquals(columns("COAUTHORED_WITH")("jointPublicationCount"), "Long")
    RankMetric.values.foreach(m =>
      assert(
        Set("Int", "Long", "Double").contains(columns("ResearcherMetrics")(m.property)),
        m.toString
      )
    )
    // The T5 Gremlin text uses the same label, relationship type, and window property.
    val req = ok(GraphTemplates(Fixtures.storage.neptune).pathRequest(P, S, W, 3))
    val gremlin = ok(GraphTemplates(Fixtures.storage.neptune).pathAtDepth(req, 2)).text
    assert(
      gremlin.contains("hasLabel('Researcher')") && gremlin.contains("bothE('COAUTHORED_WITH')")
    )
    assert(gremlin.contains("has('windowId', ") && columns("COAUTHORED_WITH").contains("windowId"))
  }

  test("T6 and T7 select and limit metrics nodes BEFORE expanding and projecting researchers") {
    val texts = GraphTemplates.TopResearcherTexts.values.toVector :+
      GraphTemplates.CypherTexts(TemplateId.T6_COMMUNITY_MEMBERS)
    texts.foreach { t =>
      val limitFirst = t.indexOf("LIMIT $limit")
      val expand = t.indexOf("MATCH (r:Researcher)")
      assert(t.startsWith("MATCH (m:ResearcherMetrics) WHERE m.windowId = $windowId"), t)
      assert(limitFirst > 0 && expand > limitFirst, t)
      assert(t.indexOf("properties(") > expand, t)
      assert(t.trim.endsWith("LIMIT $limit"), t)
    }
  }
