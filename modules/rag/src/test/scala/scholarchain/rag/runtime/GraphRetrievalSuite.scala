package scholarchain.rag.runtime

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{
  PlanSource,
  QueryEvidence,
  QueryEvidenceType,
  QueryOperation,
  QueryPlan,
  ResolutionStatus,
  TemplateParameterHash
}
import scholarchain.core.wire.SchemaVersions
import scholarchain.rag.runtime.resolve.ResearcherResolverAgent
import scholarchain.rag.runtime.retrieval.*
import scholarchain.storage.graph.NameIndex

import GraphFixture.*

/** Graph retrieval stages over the fixture: exact stored values with metric version, window, graph
  * run, template, and parameter hash; paths with every hop; community records; abstention for
  * unresolved names; and no plan text ever reaching a template.
  */
class GraphRetrievalSuite extends munit.FunSuite:
  private def setup() =
    val graph = RecordingGraph(GraphFixture.graph())
    val f = GraphFixture.factory
    val metrics = CollaborationMetricsAgent(graph, f, 100)
    val paths = PathFinderAgent(graph, f, 100, 6)
    val communities = CommunityAnalystAgent(graph, f, metrics, 100)
    val coordinator = RetrievalCoordinator(metrics, paths, communities, None, All, 10)
    val resolver = ResearcherResolverAgent(graph, NameIndex(graph, All, 100, 10), f, All, 100, 10)
    (graph, metrics, paths, communities, coordinator, resolver)

  private def plan(
      ops: Vector[QueryOperation],
      names: Vector[String] = Vector.empty,
      window: String = All,
      metric: Option[CollaborationMetric] = None,
      k: Option[Int] = None,
      depth: Option[Int] = None,
      comparison: Vector[String] = Vector.empty,
      topic: Option[String] = None,
      institution: Option[String] = None
  ): QueryPlan =
    new QueryPlan(
      SchemaVersions.QueryPlan,
      "qry-g",
      ops,
      names,
      Vector.empty,
      window,
      comparison,
      metric,
      Vector.empty,
      false,
      false,
      false,
      false,
      k,
      depth,
      topic,
      institution,
      None,
      PlanSource.STRUCTURED,
      None,
      None
    )

  private def only(out: StageOutput, t: QueryEvidenceType): Vector[QueryEvidence] =
    out.evidence.filter(_.evidenceType == t)

  test("a metric record carries exact stored values, metric version, window, run, and template") {
    val (_, metrics, _, _, _, _) = setup()
    val e = metrics.metricRecord(Ada, All).toOption.get.evidence.head
    assertEquals(e.evidenceType, QueryEvidenceType.METRIC_RECORD)
    assertEquals(e.fields("distinctCoauthorCount"), "2")
    assertEquals(e.fields("weightedDegree"), "4")
    assertEquals(e.fields("participationCoefficient"), "0.5")
    assertEquals(e.fields("averageCoauthorsPerPaper"), "2.5")
    assertEquals(e.fields("displayName"), "Ada Lovelace")
    val g = e.graph.get
    assertEquals((g.graphRunId, g.graphPolicyVersion, g.windowId), (Run, "graph-v1", Some(All)))
    assertEquals(g.templateId, "T3_METRICS_BY_RESEARCHER_AND_WINDOW")
    assertEquals(
      g.parameterHash,
      TemplateParameterHash.of(g.templateId, Map("researcherId" -> Ada, "windowId" -> All))
    )
    assertEquals(QueryEvidence.validate(e), Vector.empty)
    assertEquals(e.provenance.runId, Run)
  }

  test("ranking returns T7 rows in stored order with rank, metric, and value") {
    val (_, metrics, _, _, _, _) = setup()
    val out = metrics.rank(CollaborationMetric.WEIGHTED_DEGREE, All, 3).toOption.get
    assertEquals(out.evidence.map(_.subjectIds.head), Vector(Grace, Ada, Alan))
    assertEquals(out.evidence.map(_.fields("rank")), Vector("1", "2", "3"))
    assertEquals(out.evidence.map(_.fields("rankValue")), Vector("5", "4", "2"))
    assert(out.evidence.forall(_.graph.get.templateId == "T7_TOP_RESEARCHERS"))
  }

  test("a non-rankable metric is refused") {
    val (_, metrics, _, _, _, _) = setup()
    assert(metrics.rank(CollaborationMetric.JOINT_PUBLICATION_COUNT, All, 3).isLeft)
  }

  test("direct coauthors come from T4 ordered by joint count, with years and work IDs") {
    val (_, _, paths, _, _, _) = setup()
    val out = paths.coauthors(Ada, All, 10).toOption.get
    assertEquals(out.evidence.map(_.subjectIds), Vector(Vector(Ada, Grace), Vector(Ada, Wei1)))
    val e = out.evidence.head
    assertEquals(e.fields("jointPublicationCount"), "3")
    assertEquals(e.fields("firstCollaborationYear"), "2001")
    assertEquals(e.fields("representativeWorkIds"), ujson.write(ujson.Arr(W1)))
  }

  test("a shortest path lists every hop in order with endpoints, weights, and years") {
    val (_, _, paths, _, _, _) = setup()
    val e = paths.shortestPath(Wei1, Alan, All, 6).toOption.get.evidence.head
    assertEquals(e.evidenceType, QueryEvidenceType.PATH)
    assertEquals(e.subjectIds, Vector(Wei1, Ada, Grace, Alan))
    assertEquals(e.fields("hopCount"), "3")
    assertEquals((e.fields("hop1.from"), e.fields("hop1.to")), (Wei1, Ada))
    assertEquals((e.fields("hop3.from"), e.fields("hop3.to")), (Grace, Alan))
    assertEquals(e.fields("hop2.jointPublicationCount"), "3")
    assertEquals(e.fields("name0"), "Wei Wang 0001")
    assertEquals(QueryEvidence.validate(e), Vector.empty)
  }

  test("no path within the depth bound is a note, never a PATH item") {
    val (_, _, paths, _, _, _) = setup()
    val out = paths.shortestPath(Wei1, Alan, All, 2).toOption.get
    assertEquals(out.evidence, Vector.empty)
    assertEquals(out.notes.map(_.code), Vector(NoteCode.PATH_NOT_CONNECTED_WITHIN_DEPTH))
    val lonely = paths.shortestPath(Ada, Lonely, All, 6).toOption.get
    assertEquals(lonely.notes.map(_.code), Vector(NoteCode.PATH_NOT_CONNECTED_WITHIN_DEPTH))
  }

  test("the depth bound and result limits cannot exceed the configured maxima") {
    val (graph, _, paths, _, _, _) = setup()
    paths.shortestPath(Wei1, Alan, All, 60)
    paths.coauthors(Ada, All, 1000)
    assert(graph.calls.contains("T5" -> Vector(Wei1, Alan, All, "6")))
    assert(graph.calls.contains("T4" -> Vector(Ada, All, "100")))
  }

  test("a community record carries the community ID, size, and a bounded member sample") {
    val (_, _, _, communities, _, _) = setup()
    val out = communities.community(Ada, All).toOption.get
    val c = out.evidence.find(_.evidenceType == QueryEvidenceType.COMMUNITY_RECORD).get
    assertEquals(c.subjectIds, Vector(K1))
    assertEquals(c.fields("communitySize"), "2")
    assertEquals(c.fields("memberSampleIds").split(";").toSet, Set(Ada, Grace))
    // The metric record beside it holds the bridge metrics (distinct from direct degree).
    val m = out.evidence.find(_.evidenceType == QueryEvidenceType.METRIC_RECORD).get
    assertEquals((m.fields("crossCommunityDegree"), m.fields("distinctCoauthorCount")), ("1", "2"))
  }

  test(
    "maximum team size returns M_r with its stored work IDs and the works; titles are cleaned data"
  ) {
    val (_, metrics, _, _, _, _) = setup()
    val out = metrics.teamSize(Ada, All).toOption.get
    val m = out.evidence.head
    assertEquals(m.fields("maximumCoauthorsOnOnePaper"), "5")
    val w = out.evidence.find(_.evidenceType == QueryEvidenceType.WORK).get
    assertEquals(w.subjectIds, Vector(W1))
    assertEquals(w.fields("title"), InjectedTitle)
    assertEquals(w.fields("year"), "2020")
  }

  test("the coordinator skips operations of unresolved names and abstains from their metrics") {
    val (graph, _, _, _, coordinator, resolver) = setup()
    val p = plan(
      Vector(QueryOperation.SHORTEST_PATH),
      Vector("Ada Lovelace", "Wei Wang"),
      depth = Some(6)
    )
    val st = resolver.resolveAll(p).toOption.get
    assertEquals(st.nameResults(1).status, ResolutionStatus.AMBIGUOUS)
    val r = coordinator.run(p, st, None).toOption.get
    assertEquals(r.graphEvidence, Vector.empty)
    assertEquals(r.notes.map(_.code), Vector(NoteCode.RESEARCHER_UNRESOLVED_SKIPPED))
    assert(!graph.calls.exists(_._1 == "T5"))
  }

  test("temporal comparison reads the researcher's metrics in each configured window") {
    val (_, _, _, _, coordinator, resolver) = setup()
    val p = plan(
      Vector(QueryOperation.TEMPORAL_COMPARISON),
      Vector("Ada Lovelace"),
      comparison = Vector(All, Recent)
    )
    val r = coordinator.run(p, resolver.resolveAll(p).toOption.get, None).toOption.get
    assertEquals(r.graphEvidence.flatMap(_.graph.flatMap(_.windowId)), Vector(All, Recent))
    assertEquals(r.graphEvidence.map(_.fields("distinctCoauthorCount")), Vector("2", "1"))
  }

  test("a window without a metrics node is a note (no value is invented)") {
    val (_, metrics, _, _, _, _) = setup()
    val out = metrics.metricRecord(Alan, Recent).toOption.get
    assertEquals(
      (out.evidence, out.notes.map(_.code)),
      (Vector.empty, Vector(NoteCode.METRICS_ABSENT))
    )
  }

  test(
    "the institution constraint uses T9 where evidence exists and is labelled unavailable otherwise"
  ) {
    val (_, _, _, _, coordinator, resolver) = setup()
    val p = plan(
      Vector(QueryOperation.RESEARCHER_PROFILE),
      Vector("Ada Lovelace", "Grace Hopper"),
      institution = Some("Example University")
    )
    val r = coordinator.run(p, resolver.resolveAll(p).toOption.get, None).toOption.get
    val inst =
      r.graphEvidence.filter(_.graph.exists(_.templateId == "T9_INSTITUTIONS_OF_RESEARCHER"))
    assertEquals(inst.map(_.subjectIds.head), Vector(Ada))
    assertEquals(inst.head.fields("institutionNames"), "Example University")
    assert(
      r.notes.exists(n =>
        n.code == NoteCode.INSTITUTION_EVIDENCE_UNAVAILABLE && n.subjectIds == Vector(Grace)
      )
    )
    val ranking = plan(
      Vector(QueryOperation.RANK_RESEARCHERS),
      metric = Some(CollaborationMetric.CORENESS),
      k = Some(2),
      institution = Some("Example University")
    )
    val r2 = coordinator.run(ranking, resolver.resolveAll(ranking).toOption.get, None).toOption.get
    assert(r2.notes.exists(_.code == NoteCode.INSTITUTION_EVIDENCE_UNAVAILABLE))
  }

  test(
    "plan texts never reach a graph template: topic, institution, and venue are not parameters"
  ) {
    val (graph, _, _, _, coordinator, resolver) = setup()
    val p = plan(
      Vector(QueryOperation.RESEARCHER_PROFILE, QueryOperation.SEMANTIC_EXPLANATION),
      Vector("Ada Lovelace"),
      topic = Some("graph deletion"),
      institution = Some("Example University")
    )
    coordinator.run(p, resolver.resolveAll(p).toOption.get, Some("question text MATCH n DELETE n"))
    val args = graph.allArguments
    assert(
      !args.exists(a =>
        a.contains("graph deletion") || a.contains("Example University") || a.contains("MATCH")
      ),
      args
    )
    // The name reaches T2 only as its normalized name key.
    assert(graph.calls.filter(_._1 == "T2").forall(_._2.head == "ada lovelace"))
  }

  test("semantic operations without a semantic stage give a note, not an error") {
    val (_, _, _, _, coordinator, resolver) = setup()
    val p = plan(Vector(QueryOperation.SEMANTIC_EXPLANATION), Vector("Ada Lovelace"))
    val r = coordinator.run(p, resolver.resolveAll(p).toOption.get, Some("q")).toOption.get
    assertEquals(r.notes.map(_.code), Vector(NoteCode.SEMANTIC_UNAVAILABLE))
    assert(r.stageLatencyMs.isEmpty || r.stageLatencyMs.values.forall(_ >= 0))
  }

  test("bridge ranking defaults to the participation coefficient") {
    val (_, _, _, _, coordinator, resolver) = setup()
    val p = plan(Vector(QueryOperation.BRIDGE_RANKING), k = Some(2))
    val r = coordinator.run(p, resolver.resolveAll(p).toOption.get, None).toOption.get
    assertEquals(
      r.graphEvidence.map(_.fields("rankMetric")).distinct,
      Vector("PARTICIPATION_COEFFICIENT")
    )
    assertEquals(r.graphEvidence.head.subjectIds, Vector(Ada))
    assert(r.stageLatencyMs.contains("CollaborationMetricsAgent"))
  }
