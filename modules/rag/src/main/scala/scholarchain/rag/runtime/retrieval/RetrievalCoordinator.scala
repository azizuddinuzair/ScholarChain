package scholarchain.rag.runtime.retrieval

import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{
  QueryEvidence,
  QueryEvidenceType,
  QueryOperation,
  QueryPlan,
  ResolutionStatus
}
import scholarchain.core.storage.VectorDocumentType
import scholarchain.rag.runtime.resolve.ResolutionStage
import scholarchain.storage.graph.{GraphError, GraphErrorClass}

/** Everything the retrieval stages produced for one plan, with latency per stage (ms).
  *
  * @param secondaryOrderings
  *   the plan's secondary orderings of the RANK_RESEARCHERS result set, in plan order, each a sort
  *   in code over the retrieved METRIC_RECORD values ([[SecondaryOrdering]]); every position cites
  *   the record it was read from.
  */
final case class RetrievalResult(
    graphEvidence: Vector[QueryEvidence],
    semanticEvidence: Vector[QueryEvidence],
    notes: Vector[RetrievalNote],
    stageLatencyMs: Map[String, Long],
    templateCalls: Int,
    queryEmbeddingInputType: Option[EmbeddingInputType],
    queryEmbeddingTokens: Long,
    secondaryOrderings: Vector[SecondaryOrdering]
)

/** Dispatches each allowlisted operation of a validated plan to its stage. Only resolved
  * researchers reach a graph template; an operation that needs a researcher whose name is AMBIGUOUS
  * or NOT_FOUND is skipped with a note (metrics abstain for that name). Every graph value comes
  * from a template call with typed parameters; plan texts never reach a template.
  *
  * Stages and what they run:
  *   - CollaborationMetricsAgent: RANK_RESEARCHERS (T7), MAX_TEAM_SIZE (T3 or T7, plus T8 works),
  *     BRIDGE_RANKING (T7, participation coefficient by default), COMPONENT_LOOKUP (T3),
  *     TEMPORAL_COMPARISON (T3 or T7 per configured window), RESEARCHER_PROFILE (T3, T9), topic
  *     candidates' metrics (T3), and the institution constraint (T9).
  *   - PathFinderAgent: DIRECT_COAUTHORS (T4), SHORTEST_PATH (T5), RESEARCHER_PROFILE coauthors.
  *   - CommunityAnalystAgent: COMMUNITY_LOOKUP and COMMUNITY_COMPARE (T3, T6).
  *   - SemanticContextAgent: SEMANTIC_EXPLANATION and SEMANTIC_TOPIC_CANDIDATES (one query
  *     embedding per query).
  *
  * Analysis flags (query-plan-v3) apply to the plan's researcher set: the resolved named
  * researchers (plan order), then the RANK_RESEARCHERS result set (rank order). Each researcher's
  * METRIC_RECORD in the plan window is the T7 ranking row or an already retrieved record, otherwise
  * T1 + T3. Data already retrieved by an operation is not fetched again.
  *   - includeTeamSize: M_r and the stored maximum-team work IDs are in the record; the works are
  *     fetched with T8 (at most `graphLimit` in total, in set order).
  *   - includeBridgeMetrics: the participation coefficient and cross-community degree are in the
  *     record; a missing value is a BRIDGE_METRICS_ABSENT note.
  *   - includeCommunities: one T6 COMMUNITY_RECORD per distinct community of the set.
  *   - includePaths: a bounded T5 shortest path (plan `maxDepth`) between every pair of the first
  *     [[QueryPlan.MaxResearchers]] researchers of the set (at most 6 pairs).
  *
  * Secondary orderings ([[SecondaryOrdering]]) are deterministic sorts in code over the
  * RANK_RESEARCHERS rows; no model orders researchers.
  *
  * Stage failures (Phase 14 retrieval repair): a failed stage stops retrieval and `run` returns a
  * typed [[StageFailure]] naming the stage, the error class (from `classifyGraph` for graph stages,
  * `classifySemantic` for the semantic stage), whether it is retryable, and the latency of every
  * stage that ran, including the failed one. A failure is never turned into empty evidence, and the
  * store's message is never kept.
  *
  * @param profileCoauthorLimit
  *   coauthors listed by RESEARCHER_PROFILE when the plan gives no `k` (the resolution candidate
  *   bound, `ResolutionResult.MaxTopCoauthors`).
  */
final class RetrievalCoordinator(
    metrics: CollaborationMetricsAgent,
    paths: PathFinderAgent,
    communities: CommunityAnalystAgent,
    semantic: Option[SemanticContextAgent],
    allYearsWindowId: String,
    profileCoauthorLimit: Int,
    clockMs: () => Long = () => System.nanoTime() / 1000000L,
    classifyGraph: String => GraphErrorClass = GraphError.classify,
    classifySemantic: String => GraphErrorClass = StageFailure.classifySemantic
):
  def run(
      plan: QueryPlan,
      resolution: ResolutionStage,
      question: Option[String]
  ): Either[StageFailure, RetrievalResult] =
    val t = Tracker()
    t.typed(collect(plan, resolution, question, t))

  /** Latency per stage and the typed failure of each stage Left of one run. Failures are keyed by
    * the Left message, so the Left that ends `run` is mapped to the stage that produced it; a Left
    * that no stage produced is a coordinator failure.
    */
  private final class Tracker:
    val lat: scala.collection.mutable.LinkedHashMap[String, Long] =
      scala.collection.mutable.LinkedHashMap.empty
    private val failures = scala.collection.mutable.LinkedHashMap.empty[String, StageFailure]

    def timed[A](stage: String, classify: String => GraphErrorClass)(
        f: => Either[String, A]
    ): Either[String, A] =
      val t0 = clockMs()
      val r = f
      lat(stage) = lat.getOrElse(stage, 0L) + math.max(0L, clockMs() - t0)
      r.left.foreach(e =>
        if !failures.contains(e) then failures(e) = StageFailure.fromStore(stage, e, classify)
      )
      r

    def typed[A](r: Either[String, A]): Either[StageFailure, A] =
      r.left.map(e =>
        failures
          .getOrElse(e, StageFailure.internal(StageFailure.Coordinator))
          .copy(stageLatencyMs = lat.toMap)
      )

  private def collect(
      plan: QueryPlan,
      resolution: ResolutionStage,
      question: Option[String],
      tracker: Tracker
  ): Either[String, RetrievalResult] =
    val lat = tracker.lat
    def timed(stage: String, classify: String => GraphErrorClass)(
        f: => Either[String, StageOutput]
    ): Either[String, StageOutput] = tracker.timed(stage, classify)(f)
    val ids = resolution.resolvedIds
    val unresolved = resolution.all.filter(_.status != ResolutionStatus.RESOLVED)
    val w = plan.windowId
    val k = plan.k.getOrElse(profileCoauthorLimit)
    def skip(op: QueryOperation, need: Int): StageOutput =
      StageOutput.note(
        NoteCode.RESEARCHER_UNRESOLVED_SKIPPED,
        s"$op needs $need resolved researcher(s); unresolved: " +
          unresolved.map(r => s"${r.status}").mkString(", "),
        Vector.empty,
        0
      )
    def m(f: => Either[String, StageOutput]) = timed(StageFailure.Metrics, classifyGraph)(f)
    def p(f: => Either[String, StageOutput]) = timed(StageFailure.Paths, classifyGraph)(f)
    def c(f: => Either[String, StageOutput]) = timed(StageFailure.Communities, classifyGraph)(f)
    val named = plan.researcherCount > 0
    val allResolved = unresolved.isEmpty

    def graphOp(op: QueryOperation): Either[String, StageOutput] = op match
      case QueryOperation.RANK_RESEARCHERS =>
        m(metrics.rank(plan.metric.get, w, k))
      case QueryOperation.BRIDGE_RANKING =>
        m(metrics.rank(plan.metric.getOrElse(CollaborationMetric.PARTICIPATION_COEFFICIENT), w, k))
      case QueryOperation.MAX_TEAM_SIZE =>
        if !named then m(metrics.topTeamSize(w, k))
        else if ids.isEmpty then Right(skip(op, 1))
        else m(StageOutput.each(ids)(metrics.teamSize(_, w)))
      case QueryOperation.DIRECT_COAUTHORS =>
        if ids.size != 1 || !allResolved then Right(skip(op, 1))
        else p(paths.coauthors(ids.head, w, k))
      case QueryOperation.SHORTEST_PATH =>
        if ids.size != 2 || !allResolved then Right(skip(op, 2))
        else p(paths.shortestPath(ids(0), ids(1), w, plan.maxDepth.get))
      case QueryOperation.COMPONENT_LOOKUP =>
        if ids.isEmpty then Right(skip(op, 1))
        else m(StageOutput.each(ids)(metrics.metricRecord(_, w)))
      case QueryOperation.COMMUNITY_LOOKUP =>
        if ids.isEmpty then Right(skip(op, 1))
        else c(StageOutput.each(ids)(communities.community(_, w)))
      case QueryOperation.COMMUNITY_COMPARE =>
        if ids.size != 2 || !allResolved then Right(skip(op, 2))
        else c(StageOutput.each(ids)(communities.community(_, w)))
      case QueryOperation.TEMPORAL_COMPARISON =>
        if named && ids.isEmpty then Right(skip(op, 1))
        else if named then
          m(
            StageOutput.each(plan.comparisonWindowIds)(cw =>
              StageOutput.each(ids)(metrics.metricRecord(_, cw))
            )
          )
        else
          m(StageOutput.each(plan.comparisonWindowIds)(cw => metrics.rank(plan.metric.get, cw, k)))
      case QueryOperation.RESEARCHER_PROFILE =>
        if ids.isEmpty then Right(skip(op, 1))
        else
          StageOutput.each(ids)(r =>
            for
              a <- m(metrics.metricRecord(r, w))
              b <- p(paths.coauthors(r, w, k))
            yield a ++ b
          )
      case QueryOperation.SEMANTIC_EXPLANATION | QueryOperation.SEMANTIC_TOPIC_CANDIDATES =>
        Right(StageOutput.empty)

    /** The analysis-flag pass over the plan's researcher set (see the class comment). */
    def analysis(sofar: Vector[QueryEvidence], primary: Vector[QueryEvidence]) =
      val anyFlag = plan.includeTeamSize || plan.includeBridgeMetrics ||
        plan.includeCommunities || plan.includePaths
      def recordIn(xs: Vector[QueryEvidence], id: String) = xs.find(e =>
        e.evidenceType == QueryEvidenceType.METRIC_RECORD &&
          e.subjectIds.headOption.contains(id) && e.graph.exists(_.windowId.contains(w))
      )
      def ofType(xs: Vector[QueryEvidence], t: QueryEvidenceType) = xs.filter(e =>
        e.evidenceType == t && (t == QueryEvidenceType.WORK || e.graph.exists(
          _.windowId.contains(w)
        ))
      )
      def missing(targets: Vector[(String, Option[QueryEvidence])], fs: String*) =
        targets.filter((_, r) => r.forall(e => fs.exists(f => !e.fields.contains(f)))).map(_._1)
      def noteIf(code: NoteCode, subjects: Vector[String], msg: String): StageOutput =
        if subjects.isEmpty then StageOutput.empty else StageOutput.note(code, msg, subjects, 0)

      if !anyFlag then Right(StageOutput.empty)
      else
        // Records of the named researchers: already retrieved, otherwise T1 + T3.
        val namedRecords = ids.foldLeft[
          Either[String, (Vector[(String, Option[QueryEvidence])], StageOutput)]
        ](Right((Vector.empty, StageOutput.empty))) { (acc, id) =>
          acc.flatMap { (v, out) =>
            recordIn(sofar, id) match
              case Some(e) => Right((v :+ (id -> Some(e)), out))
              case None    =>
                m(metrics.metricRecord(id, w)).map(o =>
                  (v :+ (id -> o.evidence.headOption), out ++ o)
                )
          }
        }
        namedRecords.flatMap { (namedTargets, namedOut) =>
          val ranked = primary.flatMap(e => e.fields.get("researcherId").map(_ -> Some(e)))
          val targets = (namedTargets ++ ranked).distinctBy(_._1)
          val have = sofar ++ namedOut.evidence
          val unresolvedNote =
            if unresolved.isEmpty then StageOutput.empty
            else
              StageOutput.note(
                NoteCode.RESEARCHER_UNRESOLVED_SKIPPED,
                "the analysis flags skip unresolved names: " +
                  unresolved.map(r => s"${r.status}").mkString(", "),
                Vector.empty,
                0
              )
          if targets.isEmpty then
            Right(
              namedOut ++ unresolvedNote ++ StageOutput.note(
                NoteCode.ANALYSIS_TARGETS_INSUFFICIENT,
                "the analysis flags apply to resolved named researchers or the RANK_RESEARCHERS " +
                  "result set, and this plan has neither",
                Vector.empty,
                0
              )
            )
          else
            val records = targets.flatMap(_._2)
            val team =
              if !plan.includeTeamSize then Right(StageOutput.empty)
              else
                val haveWorks = ofType(have, QueryEvidenceType.WORK).flatMap(_.subjectIds).toSet
                val workIds = records
                  .flatMap(e => GraphText.workIds(e.fields.get("maximumTeamWorkIds")))
                  .distinct
                  .filterNot(haveWorks.contains)
                val omitted = records
                  .filter(_.fields.contains("maximumTeamWorkIdsOmitted"))
                  .flatMap(_.subjectIds.headOption)
                val notes = noteIf(
                  NoteCode.TEAM_SIZE_ABSENT,
                  missing(targets, "maximumCoauthorsOnOnePaper"),
                  "no stored maximum team size (M_r) for these researchers in window " + w
                ) ++ noteIf(
                  NoteCode.WORK_ABSENT,
                  omitted,
                  "the maximum-team work IDs are too long to list for these researchers"
                )
                m(metrics.works(workIds, metrics.graphLimit)).map(notes ++ _)
            val bridge =
              if !plan.includeBridgeMetrics then StageOutput.empty
              else
                noteIf(
                  NoteCode.BRIDGE_METRICS_ABSENT,
                  missing(targets, "participationCoefficient", "crossCommunityDegree"),
                  "no stored participation coefficient or cross-community degree for these " +
                    s"researchers in window $w"
                )
            val comms =
              if !plan.includeCommunities then Right(StageOutput.empty)
              else
                val haveC =
                  ofType(have, QueryEvidenceType.COMMUNITY_RECORD).flatMap(_.subjectIds).toSet
                val todo = records
                  .flatMap(e => e.fields.get("communityId").map(_ -> e.fields.get("communitySize")))
                  .distinctBy(_._1)
                  .filterNot(x => haveC.contains(x._1))
                val note = noteIf(
                  NoteCode.COMMUNITY_ABSENT,
                  missing(targets, "communityId"),
                  s"no community for these researchers in window $w"
                )
                c(StageOutput.each(todo)((cid, size) => communities.communityRecord(cid, w, size)))
                  .map(note ++ _)
            val pathOut =
              if !plan.includePaths then Right(StageOutput.empty)
              else
                val set = targets.map(_._1).take(QueryPlan.MaxResearchers)
                if set.size < 2 then
                  Right(
                    StageOutput.note(
                      NoteCode.ANALYSIS_TARGETS_INSUFFICIENT,
                      "includePaths needs at least two researchers in the plan's set",
                      set,
                      0
                    )
                  )
                else
                  val done = ofType(have, QueryEvidenceType.PATH)
                    .flatMap(e => e.fields.get("sourceId").zip(e.fields.get("targetId")))
                    .flatMap((a, b) => Vector(a -> b, b -> a))
                    .toSet
                  val pairs = (for
                    i <- set.indices
                    j <- set.indices
                    if i < j
                  yield set(i) -> set(j)).toVector.filterNot(done.contains)
                  plan.maxDepth match
                    case None        => Left("includePaths needs maxDepth")
                    case Some(depth) =>
                      p(StageOutput.each(pairs)((a, b) => paths.shortestPath(a, b, w, depth)))
            for
              t <- team
              cm <- comms
              ps <- pathOut
            yield namedOut ++ unresolvedNote ++ t ++ bridge ++ cm ++ ps
        }

    /** The secondary orderings of the RANK_RESEARCHERS rows, in plan order. */
    def orderings(primary: Vector[QueryEvidence]): Either[String, Vector[SecondaryOrdering]] =
      plan.metric match
        case Some(pm) if plan.secondaryOrderings.nonEmpty =>
          val rows = SecondaryOrdering.primaryRows(primary, pm, w)
          plan.secondaryOrderings.foldLeft[Either[String, Vector[SecondaryOrdering]]](
            Right(Vector.empty)
          )((acc, sm) => acc.flatMap(v => SecondaryOrdering.order(sm, w, rows).map(v :+ _)))
        case _ => Right(Vector.empty)

    val perOp = plan.operations.foldLeft[Either[String, Vector[(QueryOperation, StageOutput)]]](
      Right(Vector.empty)
    )((acc, op) => acc.flatMap(v => graphOp(op).map(o => v :+ (op -> o))))

    val graphOut = perOp.flatMap { outs =>
      val out = outs.map(_._2).foldLeft(StageOutput.empty)(_ ++ _)
      val primary = outs.collect { case (QueryOperation.RANK_RESEARCHERS, o) => o.evidence }.flatten
      val withInstitution = plan.institutionText match
        case None                   => Right(out)
        case Some(_) if ids.isEmpty =>
          Right(
            out ++ StageOutput.note(
              NoteCode.INSTITUTION_EVIDENCE_UNAVAILABLE,
              "the institution constraint cannot be applied: the graph holds institution links " +
                "for very few researchers, and no researcher is named",
              Vector.empty,
              0
            )
          )
        case Some(_) => m(StageOutput.each(ids)(metrics.institutions)).map(out ++ _)
      for
        o <- withInstitution
        a <- analysis(o.evidence, primary)
        ord <- orderings(primary)
      yield (o ++ a, ord)
    }

    graphOut.flatMap { (g, ord) =>
      val wantsSemantic = plan.operations.exists(o =>
        o == QueryOperation.SEMANTIC_EXPLANATION || o == QueryOperation.SEMANTIC_TOPIC_CANDIDATES
      )
      if !wantsSemantic then
        Right(
          RetrievalResult(
            g.evidence,
            Vector.empty,
            g.notes,
            lat.toMap,
            g.templateCalls,
            None,
            0L,
            ord
          )
        )
      else
        semantic match
          case None =>
            val n = RetrievalNote(
              NoteCode.SEMANTIC_UNAVAILABLE,
              "no semantic context stage is configured",
              Vector.empty
            )
            Right(
              RetrievalResult(
                g.evidence,
                Vector.empty,
                g.notes :+ n,
                lat.toMap,
                g.templateCalls,
                None,
                0L,
                ord
              )
            )
          case Some(s) =>
            val topic = plan.operations.contains(QueryOperation.SEMANTIC_TOPIC_CANDIDATES)
            val text =
              if topic then plan.topicText.getOrElse("")
              else question.orElse(plan.topicText).getOrElse(plan.researcherNames.mkString(", "))
            // Entity targets: resolved researchers, and only all-years community IDs.
            val communityTargets =
              if w != allYearsWindowId then Vector.empty
              else
                g.evidence
                  .flatMap(_.fields.get("communityId"))
                  .distinct
                  .map(VectorDocumentType.COLLABORATION_COMMUNITY -> _)
            val req = SemanticRequest(
              text,
              ids.map(VectorDocumentType.RESEARCHER_PROFILE -> _) ++ communityTargets,
              if plan.operations.contains(QueryOperation.SEMANTIC_EXPLANATION) then
                Vector(VectorDocumentType.PAPER_ABSTRACT, VectorDocumentType.COLLABORATION_PATH)
              else Vector.empty,
              Option.when(topic)(plan.k.getOrElse(k)),
              w
            )
            tracker.timed(StageFailure.Semantic, classifySemantic)(s.retrieve(req)).flatMap { st =>
              // Topic candidates: metrics come from the graph, never from vector scores.
              val topicMetrics =
                if !topic then Right(StageOutput.empty)
                else m(StageOutput.each(st.topicCandidateIds)(metrics.metricRecord(_, w)))
              topicMetrics.map { tm =>
                RetrievalResult(
                  g.evidence ++ tm.evidence,
                  st.evidence,
                  g.notes ++ tm.notes ++ st.notes,
                  lat.toMap,
                  g.templateCalls + tm.templateCalls,
                  Some(st.inputType),
                  st.embeddingTokens,
                  ord
                )
              }
            }
    }
