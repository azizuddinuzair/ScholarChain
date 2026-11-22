package scholarchain.rag.runtime

import java.nio.file.Files

import scala.util.Random

import scholarchain.core.config.EmbeddingEstimate
import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{
  PlanSource,
  QueryEvidence,
  QueryEvidenceType,
  QueryOperation,
  QueryPlan
}
import scholarchain.core.storage.VectorDocumentType as D
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.rag.RagFixtures
import scholarchain.rag.runtime.evidence.EvidenceBuilderAgent
import scholarchain.rag.runtime.llm.*
import scholarchain.rag.runtime.plan.*
import scholarchain.rag.runtime.resolve.ResearcherResolverAgent
import scholarchain.rag.runtime.retrieval.*
import scholarchain.storage.embedding.SpendLedger
import scholarchain.storage.graph.{NameIndex, TemplateId}

import GraphFixture.*
import SemanticFixture.*

/** query-plan-v3 analysis retrieval: the secondary data of the plan's researcher set (team size
  * with M_r works, bridge metrics, communities, paths), deterministic secondary orderings with
  * every position cited to a METRIC_RECORD in the bundle, and the spec's representative request end
  * to end through planning and retrieval (scripted fake LLM, fixture graph).
  */
class AnalysisRetrievalSuite extends munit.FunSuite:
  private val config = GraphFixture.config
  private val C = CollaborationMetric

  private def setup(withSemantic: Boolean = false) =
    val graph = RecordingGraph(GraphFixture.graph())
    val f = GraphFixture.factory
    val metrics = CollaborationMetricsAgent(graph, f, 100)
    val paths = PathFinderAgent(graph, f, 100, 6)
    val communities = CommunityAnalystAgent(graph, f, metrics, 100)
    val sem = Option.when(withSemantic)(semanticAgent())
    val coordinator = RetrievalCoordinator(metrics, paths, communities, sem, All, 10)
    val resolver = ResearcherResolverAgent(graph, NameIndex(graph, All, 100, 10), f, All, 100, 10)
    (graph, coordinator, resolver)

  private def semanticAgent(): SemanticContextAgent =
    val docs = Vector(
      Doc(
        D.RESEARCHER_PROFILE,
        Ada,
        All,
        "Ada Lovelace: distributed systems.",
        Vector(1f, 0f, 0f, 0f)
      ),
      Doc(D.RESEARCHER_PROFILE, Grace, All, "Grace Hopper: compilers.", Vector(0.6f, 0.4f, 0f, 0f))
    )
    val (store, texts) = stores(docs)
    val sl =
      SpendLedger.open(ledgerPath(tempDir("analysis")), EmbeddingRun, 200000000L, 0.06).toOption.get
    SemanticContextAgent(
      FixedEmbedder(Vector(1f, 0f, 0f, 0f)),
      store,
      texts,
      config.storage.s3Vectors.indexes,
      GraphFixture.factory,
      QueryEmbeddingLedger(sl, 50000, EmbeddingEstimate(3, 4), Clocks.fixedInstant),
      EmbeddingInputType.QUERY,
      All,
      30
    )

  private def rankPlan(
      metric: CollaborationMetric,
      k: Int,
      orderings: Vector[CollaborationMetric] = Vector.empty,
      flags: (Boolean, Boolean, Boolean, Boolean) = (false, false, false, false),
      window: String = All,
      ops: Vector[QueryOperation] = Vector(QueryOperation.RANK_RESEARCHERS),
      names: Vector[String] = Vector.empty
  ): QueryPlan =
    val p = new QueryPlan(
      SchemaVersions.QueryPlan,
      "qry-a",
      ops,
      names,
      Vector.empty,
      window,
      Vector.empty,
      Some(metric),
      orderings,
      flags._1,
      flags._2,
      flags._3,
      flags._4,
      Some(k),
      Option.when(flags._4)(6),
      None,
      None,
      None,
      PlanSource.STRUCTURED,
      None,
      None
    )
    val errors = QueryPlan.validate(p) ++ QueryPlan.validateAgainst(
      p,
      settingsWindows,
      config.retrieval.graphLimit,
      config.retrieval.maxPathDepth,
      config.retrieval.maxSecondaryOrderings
    )
    assertEquals(errors, Vector.empty)
    p

  private def settingsWindows: Set[String] =
    PlannerSettings.from(config).windows.windowIds.toSet

  private def row(id: String, rank: Int, fields: (String, String)*): QueryEvidence =
    GraphFixture.factory
      .graph(
        QueryEvidenceType.METRIC_RECORD,
        Vector(id),
        Map(
          "researcherId" -> id,
          "rank" -> rank.toString,
          "rankMetric" -> "DISTINCT_COAUTHOR_COUNT"
        ) ++ fields,
        Some(All),
        TemplateId.T7_TOP_RESEARCHERS,
        Map("metric" -> "DISTINCT_COAUTHORS", "windowId" -> All, "limit" -> "10")
      )
      .toOption
      .get

  private def ids(o: SecondaryOrdering): Vector[String] = o.positions.map(_.researcherId)

  // ---- secondary orderings (pure) ----

  test(
    "ordering: value descending by exact decimal, ties by primary rank then researcher ID, absent last"
  ) {
    val Vector(a, b, c, d, e, f) = Vector("A", "B", "C", "D", "E", "F").map(RagFixtures.rid)
    val rows = Vector(
      row(a, 1, "coreness" -> "9"),
      row(b, 2, "coreness" -> "10"), // 10 > 9: decimal, not string, comparison
      row(c, 3, "coreness" -> "9.0"), // equal to 9: tie broken by primary rank (1 before 3)
      row(d, 4), // no stored value: last
      row(e, 5, "coreness" -> "0.25"),
      row(f, 4, "coreness" -> "0.250") // equal to 0.25; primary rank 4 < 5, so f before e
    )
    val o = SecondaryOrdering.order(C.CORENESS, All, rows).toOption.get
    assertEquals(ids(o), Vector(b, a, c, f, e, d))
    assertEquals(o.positions.map(_.position), Vector(1, 2, 3, 4, 5, 6))
    assertEquals(
      o.positions.map(_.value),
      Vector(Some("10"), Some("9"), Some("9.0"), Some("0.250"), Some("0.25"), None)
    )
    assertEquals(o.property, "coreness")
    assertEquals(o.tieBreakRule, SecondaryOrdering.TieBreakRule)
    assertEquals(o.version, "secondary-ordering-v1")
    // Equal value and equal primary rank: researcher ID ascending (the last tie-break).
    val (y, z) = (RagFixtures.rid("Y"), RagFixtures.rid("Z"))
    val same = Vector(row(z, 1, "coreness" -> "3"), row(y, 1, "coreness" -> "3"))
    assertEquals(
      ids(SecondaryOrdering.order(C.CORENESS, All, same).toOption.get),
      Vector(y, z).sorted
    )
    assertEquals(
      ids(SecondaryOrdering.order(C.CORENESS, All, same.reverse).toOption.get),
      Vector(y, z).sorted
    )
  }

  test("ordering is deterministic: any input order gives the same positions") {
    val rid = (1 to 12).map(i => i -> RagFixtures.rid(s"Researcher $i")).toMap
    val rows =
      (1 to 12).toVector.map(i => row(rid(i), i, "weightedDegree" -> (i % 3).toString))
    val expected = SecondaryOrdering.order(C.WEIGHTED_DEGREE, All, rows).toOption.get
    (1 to 20).foreach { seed =>
      val shuffled = Random(seed).shuffle(rows)
      assertEquals(SecondaryOrdering.order(C.WEIGHTED_DEGREE, All, shuffled), Right(expected))
    }
    // Ties at each value keep primary rank order: values 2 (ranks 2,5,8,11), 1, then 0.
    assertEquals(
      ids(expected).take(4),
      Vector(2, 5, 8, 11).map(rid)
    )
  }

  test("ordering fails closed on a non-decimal stored value or a metric without a stored value") {
    val bad = Vector(row(RagFixtures.rid("A"), 1, "coreness" -> "high"))
    assert(SecondaryOrdering.order(C.CORENESS, All, bad).isLeft)
    assert(SecondaryOrdering.order(C.JOINT_PUBLICATION_COUNT, All, bad).isLeft)
  }

  // ---- retrieval of the secondary data for the ranked set ----

  test("flags fetch team works, communities, and paths for the ranked set with typed templates") {
    val (graph, coordinator, resolver) = setup()
    val p = rankPlan(
      C.DISTINCT_COAUTHOR_COUNT,
      4,
      Vector(C.MAXIMUM_COAUTHORS_ON_ONE_PAPER, C.PARTICIPATION_COEFFICIENT),
      (true, true, true, true)
    )
    val r = coordinator.run(p, resolver.resolveAll(p).toOption.get, None).toOption.get
    val ranked = r.graphEvidence
      .filter(_.graph.exists(_.templateId == "T7_TOP_RESEARCHERS"))
      .sortBy(_.fields("rank").toInt)
      .map(_.subjectIds.head)
    assertEquals(ranked.toSet, Set(Ada, Grace, Alan, Wei1))
    // Team size: Ada's stored maximum-team work W1 is fetched (T8); no separate MAX_TEAM_SIZE set.
    assertEquals(
      r.graphEvidence.filter(_.evidenceType == QueryEvidenceType.WORK).map(_.subjectIds),
      Vector(Vector(W1))
    )
    assert(!graph.calls.exists(c => c._1 == "T7" && c._2.head == "MAX_TEAM_SIZE"))
    // Communities: one T6 record per distinct community of the set (k1, k2).
    assertEquals(
      r.graphEvidence
        .filter(_.evidenceType == QueryEvidenceType.COMMUNITY_RECORD)
        .map(_.subjectIds.head)
        .toSet,
      Set(K1, K2)
    )
    assertEquals(graph.calls.count(_._1 == "T6"), 2)
    // Paths: every pair of the (at most 4) set members, bounded by maxDepth 6.
    assertEquals(graph.calls.count(_._1 == "T5"), 6)
    assert(graph.calls.filter(_._1 == "T5").forall(c => c._2(2) == All && c._2(3) == "6"))
    // Bridge metrics are stored in every ranked record, so no absence note.
    assert(!r.notes.exists(_.code == NoteCode.BRIDGE_METRICS_ABSENT), r.notes)
    r.graphEvidence
      .filter(_.graph.exists(_.templateId == "T7_TOP_RESEARCHERS"))
      .foreach(e =>
        assert(
          e.fields.contains("participationCoefficient") && e.fields.contains("crossCommunityDegree")
        )
      )
    // Only the read-only graph templates were called.
    assert(
      graph.calls.forall(c => Set("T1", "T3", "T5", "T6", "T7", "T8").contains(c._1)),
      graph.calls
    )
  }

  test("orderings re-order the ranked set only, and each position cites its METRIC_RECORD") {
    val (_, coordinator, resolver) = setup()
    val p = rankPlan(
      C.DISTINCT_COAUTHOR_COUNT,
      4,
      Vector(C.MAXIMUM_COAUTHORS_ON_ONE_PAPER, C.PARTICIPATION_COEFFICIENT),
      (true, true, false, false)
    )
    val r = coordinator.run(p, resolver.resolveAll(p).toOption.get, None).toOption.get
    val primary = r.graphEvidence
      .filter(_.graph.exists(_.templateId == "T7_TOP_RESEARCHERS"))
      .sortBy(_.fields("rank").toInt)
      .map(_.subjectIds.head)
    assertEquals(r.secondaryOrderings.map(_.metric), p.secondaryOrderings)
    val Vector(byTeam, byBridge) = r.secondaryOrderings
    // M_r: Ada 5, the others 2 (tied, so primary rank order).
    assertEquals(ids(byTeam), Ada +: primary.filterNot(_ == Ada))
    // Participation: Ada 0.5, Grace 0.25, Alan and Wei Wang 0001 0 (tied, primary rank order).
    assertEquals(ids(byBridge), Vector(Ada, Grace) ++ primary.filterNot(Set(Ada, Grace)))
    // The same researchers as the primary set: an ordering never changes who is in it.
    r.secondaryOrderings.foreach(o => assertEquals(ids(o).toSet, primary.toSet))
    val byId = r.graphEvidence.map(e => e.evidenceId -> e).toMap
    r.secondaryOrderings.flatMap(o => o.positions.map(o -> _)).foreach { (o, pos) =>
      val e = byId(pos.evidenceId)
      assertEquals(e.evidenceType, QueryEvidenceType.METRIC_RECORD)
      assertEquals(e.subjectIds.head, pos.researcherId)
      assertEquals(pos.value, e.fields.get(o.property)) // copied verbatim, never computed
      assertEquals(pos.primaryRank, e.fields("rank").toInt)
    }
  }

  test("every ordered position cites a METRIC_RECORD evidence ID present in the built bundle") {
    val (_, coordinator, resolver) = setup()
    val p = rankPlan(
      C.WEIGHTED_DEGREE,
      5,
      Vector(C.CORENESS, C.PUBLICATION_COUNT),
      (true, true, true, true)
    )
    val r = coordinator.run(p, resolver.resolveAll(p).toOption.get, None).toOption.get
    val built = EvidenceBuilderAgent(
      config.retrieval.contextTokenBudget,
      config.embedding.estimate.conservativeCharsPerToken
    ).build("qry-a", Run, "graph-v1", r.graphEvidence, r.semanticEvidence, None).toOption.get
    val (kept, notes) = SecondaryOrdering.restrictToBundle(r.secondaryOrderings, built.bundle)
    assertEquals((kept, notes), (r.secondaryOrderings, Vector.empty))
    val metricIds = built.bundle.graphEvidence
      .filter(_.evidenceType == QueryEvidenceType.METRIC_RECORD)
      .map(_.evidenceId)
      .toSet
    assert(kept.nonEmpty && kept.forall(_.positions.size == 5))
    kept.foreach(o => o.positions.foreach(pos => assert(metricIds.contains(pos.evidenceId), pos)))
  }

  test("an ordering whose cited record was truncated out of the bundle is withdrawn with a note") {
    val (_, coordinator, resolver) = setup()
    val p = rankPlan(C.WEIGHTED_DEGREE, 3, Vector(C.CORENESS))
    val r = coordinator.run(p, resolver.resolveAll(p).toOption.get, None).toOption.get
    val b = EvidenceBuilderAgent(100000, config.embedding.estimate.conservativeCharsPerToken)
    val full = b.build("qry-a", Run, "graph-v1", r.graphEvidence, Vector.empty, None).toOption.get
    // One token less than the full bundle: truncation-v1 drops the last-retrieved METRIC_RECORD.
    val tight = EvidenceBuilderAgent(
      full.bundle.estimatedTokens - 1,
      config.embedding.estimate.conservativeCharsPerToken
    ).build("qry-a", Run, "graph-v1", r.graphEvidence, Vector.empty, None).toOption.get
    assert(tight.bundle.droppedEvidenceIds.nonEmpty)
    val (kept, notes) = SecondaryOrdering.restrictToBundle(r.secondaryOrderings, tight.bundle)
    assertEquals(kept, Vector.empty)
    assertEquals(notes.map(_.code), Vector(NoteCode.ORDERING_WITHDRAWN_EVIDENCE_TRUNCATED))
  }

  test("named researchers: flags reuse what the operations retrieved (no duplicate fetches)") {
    val (graph, coordinator, resolver) = setup()
    val p = rankPlan(
      C.DISTINCT_COAUTHOR_COUNT,
      1,
      flags = (true, true, true, false),
      ops = Vector(QueryOperation.COMMUNITY_LOOKUP),
      names = Vector("Ada Lovelace", "Grace Hopper")
    )
    val st = resolver.resolveAll(p).toOption.get
    graph.calls.clear() // count only the retrieval calls (the resolver reads T2 and T3 too)
    val r = coordinator.run(p, st, None).toOption.get
    // COMMUNITY_LOOKUP read T3 for both and T6 for k1; the flag pass adds only the T8 work.
    assertEquals(graph.calls.count(_._1 == "T3"), 2)
    assertEquals(graph.calls.count(_._1 == "T6"), 2)
    assertEquals(graph.calls.toVector.filter(_._1 == "T8").map(_._2), Vector(Vector(W1)))
    assertEquals(r.secondaryOrderings, Vector.empty)
  }

  test("flags without any researcher set give a note; unresolved names are skipped with a note") {
    val (graph, coordinator, resolver) = setup()
    val p = rankPlan(
      C.DISTINCT_COAUTHOR_COUNT,
      1,
      flags = (false, false, true, true),
      ops = Vector(QueryOperation.COMMUNITY_LOOKUP),
      names = Vector("Wei Wang")
    )
    val r = coordinator.run(p, resolver.resolveAll(p).toOption.get, None).toOption.get
    assert(r.notes.exists(_.code == NoteCode.ANALYSIS_TARGETS_INSUFFICIENT), r.notes)
    assert(r.notes.exists(_.code == NoteCode.RESEARCHER_UNRESOLVED_SKIPPED), r.notes)
    assert(!graph.calls.exists(c => c._1 == "T5" || c._1 == "T6"), graph.calls)
  }

  // ---- the spec's representative request, end to end ----

  private val SpecQuestion =
    "Which researchers have the most distinct coauthors in distributed systems since 2015, which " +
      "of them participated in the largest author teams, and which are the strongest bridges " +
      "between collaboration communities?"

  private def frozenSpecPlan: QueryPlan =
    val path = RagFixtures.repoRoot
      .resolve("modules/core/src/test/resources/wire/query-plan-v3-spec-question.json")
    Wire.decode[QueryPlan](Files.readString(path)).toOption.get

  private def plannerWith(replies: Vector[Either[LlmFailure, String]]) =
    val s = LlmGuardSettings.from(config).toOption.get
    val ledger =
      LlmSpendLedger.open(tempDir("spec").resolve("l.jsonl"), "spec-test", s.prices).toOption.get
    val client = ScriptedLlmClient(replies)
    val g = GuardedLlm(client, s, ledger, Clocks.fixedInstant, () => 0L, _ => ())
    (QueryPlannerAgent.create(PlannerSettings.from(config), Some(g)).toOption.get, client)

  private def runSpec(plan: QueryPlan) =
    val (graph, coordinator, resolver) = setup(withSemantic = true)
    val st = resolver.resolveAll(plan).toOption.get
    (graph, coordinator.run(plan, st, Some(SpecQuestion)).toOption.get)

  test("spec request (structured): planned without an LLM call into the frozen query-plan-v3") {
    val (planner, client) = plannerWith(Vector.empty)
    val request = StructuredRequest(
      "qry-spec-1",
      Some(SpecQuestion),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      None,
      Vector.empty,
      None,
      None,
      Some(100),
      RequestConstraints(
        Some(2015),
        Some(2026),
        Vector("distributed systems"),
        Vector.empty,
        Vector.empty
      ),
      AnalysisShape(Some(C.DISTINCT_COAUTHOR_COUNT), true, true, true, true)
    )
    val o = planner.plan(request)
    assertEquals(o.plan, Some(frozenSpecPlan))
    assertEquals((o.llmCalls, client.requests.size), (0, 0))
    val (graph, r) = runSpec(o.plan.get)
    // The ranked set in y2015-2026: only Ada and Grace have metrics there.
    val primary = r.graphEvidence
      .filter(_.graph.exists(_.templateId == "T7_TOP_RESEARCHERS"))
      .sortBy(_.fields("rank").toInt)
    assertEquals(primary.map(_.subjectIds.head).toSet, Set(Ada, Grace))
    assert(primary.forall(_.graph.get.windowId.contains(Recent)))
    // Secondary orderings: M_r 2 and 2, participation 0 and 0 (ties keep primary rank order).
    assertEquals(
      r.secondaryOrderings.map(o => (o.metric, ids(o))),
      Vector(
        C.MAXIMUM_COAUTHORS_ON_ONE_PAPER -> primary.map(_.subjectIds.head),
        C.PARTICIPATION_COEFFICIENT -> primary.map(_.subjectIds.head)
      )
    )
    // Secondary data: k1's community record, the Ada-Grace path in the window, no team works.
    assertEquals(
      r.graphEvidence
        .filter(_.evidenceType == QueryEvidenceType.COMMUNITY_RECORD)
        .map(_.subjectIds.head),
      Vector(K1)
    )
    val path = r.graphEvidence.filter(_.evidenceType == QueryEvidenceType.PATH)
    assertEquals(path.map(_.fields("hopCount")), Vector("1"))
    assertEquals(path.head.graph.get.windowId, Some(Recent))
    assert(!graph.calls.exists(_._1 == "T8"))
    // Topic candidates: semantic evidence (uncertain), their metrics from the graph only.
    assert(r.semanticEvidence.nonEmpty)
    assert(r.notes.exists(_.code == NoteCode.TOPIC_ASSOCIATION_UNCERTAIN), r.notes)
    // The topic text and question never reach a graph template.
    assert(!graph.allArguments.exists(a => a.contains("distributed") || a.contains("coauthors")))
    // Bundle: every ordered position cites a METRIC_RECORD in the bundle.
    val built = EvidenceBuilderAgent(
      config.retrieval.contextTokenBudget,
      config.embedding.estimate.conservativeCharsPerToken
    ).build(
      "qry-spec-1",
      Run,
      "graph-v1",
      r.graphEvidence,
      r.semanticEvidence,
      r.queryEmbeddingInputType
    ).toOption
      .get
    val (kept, notes) = SecondaryOrdering.restrictToBundle(r.secondaryOrderings, built.bundle)
    assertEquals((kept.size, notes), (2, Vector.empty))
    val inBundle = built.bundle.byId
    kept
      .flatMap(_.positions)
      .foreach(pos =>
        assertEquals(inBundle(pos.evidenceId).evidenceType, QueryEvidenceType.METRIC_RECORD)
      )
  }

  test("spec request (free text): the scripted LLM proposal yields the same plan and retrieval") {
    val reply = ujson.write(
      ujson.Obj(
        "schemaVersion" -> "plan-proposal-v2",
        "operations" -> ujson.Arr("RANK_RESEARCHERS", "SEMANTIC_TOPIC_CANDIDATES"),
        "researcherNames" -> ujson.Arr(),
        "windowId" -> ujson.Null,
        "yearFrom" -> 2015,
        "yearTo" -> ujson.Null,
        "comparisonWindowIds" -> ujson.Arr(),
        "metric" -> "DISTINCT_COAUTHOR_COUNT",
        "secondaryOrderings" -> ujson
          .Arr("MAXIMUM_COAUTHORS_ON_ONE_PAPER", "PARTICIPATION_COEFFICIENT"),
        "includeTeamSize" -> true,
        "includeBridgeMetrics" -> true,
        "includeCommunities" -> true,
        "includePaths" -> true,
        "k" -> 100,
        "maxDepth" -> 6,
        "topicText" -> "distributed systems",
        "institutionText" -> ujson.Null,
        "venueText" -> ujson.Null
      )
    )
    val (planner, client) = plannerWith(Vector(Right(reply)))
    val o = planner.plan(StructuredRequest.question("qry-spec-1", SpecQuestion))
    val expected = frozenSpecPlan.copy(
      planSource = PlanSource.LLM,
      plannerPromptVersion = Some("planner-v2"),
      plannerModelVersion = Some("scripted-fake-v1")
    )
    assertEquals(o.plan, Some(expected))
    assertEquals((o.llmCalls, client.requests.size), (1, 1))
    assertEquals(o.windowRule, Some("since 2015"))
    val (_, r) = runSpec(o.plan.get)
    assertEquals(r.secondaryOrderings.map(_.metric), expected.secondaryOrderings)
    assert(r.secondaryOrderings.forall(_.positions.size == 2))
  }
