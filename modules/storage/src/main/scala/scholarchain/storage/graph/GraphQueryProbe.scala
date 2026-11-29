package scholarchain.storage.graph

import scholarchain.core.ids.IdFormats

/** The outcome of one probed graph read.
  *
  * @param name
  *   the template ID (`T7_TOP_RESEARCHERS:<metric>` for each probed T7 metric).
  * @param ok
  *   true when the read returned without error (zero rows is still ok: the query ran).
  * @param rows
  *   rows (nodes, hits, or path hops) the read returned; 0 on failure.
  * @param errorClass
  *   on failure, the [[GraphErrorClass]] name, or [[GraphQueryProbe.NoInput]] when an input the
  *   read needs (a name key, coauthor, community, or work ID) was not found by an earlier read.
  *   Never a store message.
  */
final case class ProbeResult(
    name: String,
    ok: Boolean,
    rows: Int,
    latencyMs: Long,
    errorClass: Option[String]
):
  def toJson: ujson.Obj = ujson.Obj(
    "name" -> name,
    "ok" -> ok,
    "rows" -> rows,
    "latencyMs" -> latencyMs.toDouble,
    "errorClass" -> errorClass.fold[ujson.Value](ujson.Null)(ujson.Str(_))
  )

/** The probe of one researcher in one window: every result, in probe order. */
final case class ProbeReport(researcherId: String, windowId: String, results: Vector[ProbeResult]):
  def allOk: Boolean = results.forall(_.ok)

  def toJson: ujson.Obj = ujson.Obj(
    "researcherId" -> researcherId,
    "windowId" -> windowId,
    "allOk" -> allOk,
    "results" -> ujson.Arr.from(results.map(_.toJson))
  )

/** Graph query probe (Phase 14 retrieval repair): runs each read template once, with limit 1 (T5:
  * one hop) for one researcher, in a fixed order, and reports per read its name, whether it
  * succeeded, its row count, its latency, and its error class. Raw store messages never appear: a
  * failure is reported only by class ([[GraphError.classify]], or the caller's classifier for
  * messages of wrappers this module does not know).
  *
  * Order and inputs (each read runs exactly once):
  *   1. GUARD_RESEARCHER_GRAPH_RUN_IDS; 2. T1 (the researcher); 3. T2 (its first name key, from
  *      T1); 4. T3 (its metrics in the window); 5. T4 (its first coauthor in the window); 6. T5 (to
  *      that coauthor, max depth 1); 7. T6 (its community, from T3); 8. T7 for each requested
  *      metric; 9. T8 (the first work ID of the T4 edge's `representativeWorkIds`, else of the
  *      metrics' `maximumTeamWorkIds`); 10. T9 (its institutions).
  *
  * Read-only, bounded (every read has limit 1 or depth 1), no retries beyond the store's own.
  */
object GraphQueryProbe:
  /** Error class of a read that could not run because an earlier read found no input for it. */
  val NoInput: String = "NO_INPUT"

  /** The default T7 metric probed (one ranking: the T7 texts differ only in the property). */
  val DefaultRankMetrics: Vector[RankMetric] = Vector(RankMetric.DISTINCT_COAUTHORS)

  /** The first element of a JSON array of strings held in a String property (for example
    * `representativeWorkIds`), when it is a work ID.
    */
  private def firstWorkId(stored: Option[String]): Option[String] =
    stored
      .flatMap(s => scala.util.Try(ujson.read(s)).toOption)
      .flatMap(_.arrOpt)
      .flatMap(_.iterator.flatMap(_.strOpt).find(w => IdFormats.isWorkId(w)))

  /** Probes `researcherId` in `windowId`. Left (and no read) when the researcher ID is invalid.
    *
    * @param classify
    *   the error class of a port failure message; the default knows [[GraphError.render]] texts. A
    *   caller that wraps the store (for example with a timeout guard) passes a classifier that also
    *   knows the wrapper's messages.
    * @param nanoTime
    *   the clock of the latency measurement.
    */
  def run(
      graph: GraphStore,
      researcherId: String,
      windowId: String,
      rankMetrics: Vector[RankMetric] = DefaultRankMetrics,
      classify: String => GraphErrorClass = GraphError.classify,
      nanoTime: () => Long = () => System.nanoTime()
  ): Either[String, ProbeReport] =
    if researcherId == null || !IdFormats.isResearcherId(researcherId) then
      Left("researcherId is not a researcher ID")
    else if windowId == null || windowId.length > 64 || !IdFormats.WindowIdForm.matches(windowId)
    then Left("windowId is not a window ID")
    else if rankMetrics.isEmpty || rankMetrics.contains(null) then
      Left("at least one T7 rank metric is required")
    else
      val results = Vector.newBuilder[ProbeResult]

      /** Runs one read once; returns its value on success. */
      def probe[A](name: String)(rowsOf: A => Int)(op: => Either[String, A]): Option[A] =
        val start = nanoTime()
        val r =
          try op
          catch
            case scala.util.control.NonFatal(e) =>
              Left(NeptuneErrors.toGraphError(name, e).render)
        val ms = math.max(0L, (nanoTime() - start) / 1_000_000L)
        r match
          case Right(a) =>
            results += ProbeResult(name, ok = true, rowsOf(a), ms, None)
            Some(a)
          case Left(e) =>
            results += ProbeResult(name, ok = false, 0, ms, Some(classify(e).toString))
            None

      def skipped(name: String): Unit =
        results += ProbeResult(name, ok = false, 0, 0L, Some(NoInput))

      def withInput[I, A](name: String, input: Option[I])(rowsOf: A => Int)(
          op: I => Either[String, A]
      ): Option[A] =
        input match
          case Some(i) => probe(name)(rowsOf)(op(i))
          case None    =>
            skipped(name)
            None

      def T(t: TemplateId) = t.toString

      probe(T(TemplateId.GUARD_RESEARCHER_GRAPH_RUN_IDS))((s: Set[String]) => s.size)(
        graph.researcherGraphRunIds(1)
      )
      val researcher = probe(T(TemplateId.T1_RESEARCHER_BY_ID))((o: Option[GraphNode]) => o.size)(
        graph.researcherById(researcherId)
      ).flatten
      withInput(
        T(TemplateId.T2_RESEARCHERS_BY_NAME_KEY),
        researcher.flatMap(_.nameKeys.headOption)
      )((v: Vector[GraphNode]) => v.size)(k => graph.researchersByNameKey(k, 1))
      val metrics = probe(T(TemplateId.T3_METRICS_BY_RESEARCHER_AND_WINDOW))(
        (o: Option[GraphNode]) => o.size
      )(graph.metrics(researcherId, windowId)).flatten
      val coauthor =
        probe(T(TemplateId.T4_COAUTHORS_IN_WINDOW))((v: Vector[CoauthorHit]) => v.size)(
          graph.coauthors(researcherId, windowId, 1)
        ).flatMap(_.headOption)
      withInput(T(TemplateId.T5_SHORTEST_PATH), coauthor.map(_.coauthor.id))((p: CoauthorPath) =>
        p.edges.size
      )(c => graph.shortestPath(researcherId, c, windowId, 1))
      withInput(T(TemplateId.T6_COMMUNITY_MEMBERS), metrics.flatMap(_.str("communityId")))(
        (v: Vector[ResearcherWithMetrics]) => v.size
      )(c => graph.communityMembers(c, windowId, 1))
      rankMetrics.distinct.foreach { m =>
        probe(s"${T(TemplateId.T7_TOP_RESEARCHERS)}:$m")((v: Vector[RankedResearcher]) => v.size)(
          graph.topResearchers(m, windowId, 1)
        )
      }
      val work = firstWorkId(coauthor.flatMap(_.edge.str("representativeWorkIds")))
        .orElse(firstWorkId(metrics.flatMap(_.str("maximumTeamWorkIds"))))
      withInput(T(TemplateId.T8_WORK_BY_ID), work)((o: Option[GraphNode]) => o.size)(w =>
        graph.workById(w)
      )
      probe(T(TemplateId.T9_INSTITUTIONS_OF_RESEARCHER))((v: Vector[InstitutionHit]) => v.size)(
        graph.institutions(researcherId, 1)
      )
      Right(ProbeReport(researcherId, windowId, results.result()))
