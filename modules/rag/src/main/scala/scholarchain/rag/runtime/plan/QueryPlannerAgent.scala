package scholarchain.rag.runtime.plan

import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{
  AbstentionReason,
  PlanSource,
  QueryAuditRecord,
  QueryOperation,
  QueryPlan
}
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.rag.runtime.llm.{GuardedLlm, LlmFailure, LlmMessage, LlmRequest, LlmRole}
import scholarchain.rag.runtime.prompt.{DataBlock, Prompts, VersionedText}

/** Which constraint a note is about. */
enum ConstraintKind:
  case VENUE, TOPIC, INSTITUTION

/** How the runtime handles a constraint.
  *   - UNSUPPORTED_CONSTRAINT: no filter exists (venues); the answer abstains on it.
  *   - SEMANTIC_CANDIDATES_UNCERTAIN: topic filters become SEMANTIC_TOPIC_CANDIDATES (vector scores
  *     over the subset, then graph metrics); every topic association is labelled uncertain.
  *   - GRAPH_WHERE_EVIDENCE_EXISTS: institution filters use graph AFFILIATED_WITH evidence where it
  *     exists (Phase 6 coverage: 1 researcher) and are labelled unavailable otherwise.
  */
enum ConstraintHandling:
  case UNSUPPORTED_CONSTRAINT, SEMANTIC_CANDIDATES_UNCERTAIN, GRAPH_WHERE_EVIDENCE_EXISTS

final case class ConstraintNote(kind: ConstraintKind, handling: ConstraintHandling, text: String)

/** The planner's result. `plan` is None when the planner abstained (invalid request, invalid LLM
  * output after the retry, a cap, or a window that is not materialized: no metrics then, and
  * `availableWindowIds` lists the configured windows).
  *
  * @param issues
  *   ScholarChain's own validation messages and planning decisions (for the audit record); never
  *   sent back to the LLM.
  */
final case class PlannerOutcome(
    queryId: String,
    plan: Option[QueryPlan],
    abstentionReasons: Vector[AbstentionReason],
    constraintNotes: Vector[ConstraintNote],
    availableWindowIds: Vector[String],
    windowRule: Option[String],
    issues: Vector[String],
    llmCalls: Int,
    promptVersion: Option[String],
    modelVersion: Option[String]
)

/** Planner settings (from configuration).
  *
  * @param graphLimit
  *   `retrieval.graphLimit`: the default and the bound of `k`.
  * @param maxPathDepth
  *   `retrieval.maxPathDepth`: the default and the bound of `maxDepth`.
  * @param maxSecondaryOrderings
  *   `retrieval.maxSecondaryOrderings`: the bound of `secondaryOrderings` (checked by the
  *   five-argument `QueryPlan.validateAgainst`).
  */
final case class PlannerSettings(
    windows: WindowResolver,
    graphLimit: Int,
    maxPathDepth: Int,
    maxOutputTokens: Int,
    temperature: Option[Double],
    malformedOutputRetries: Int,
    maxSecondaryOrderings: Int
)

object PlannerSettings:
  def from(config: ScholarChainConfig): PlannerSettings =
    PlannerSettings(
      WindowResolver(config.spark.windows, config.spark.allYearsWindowId),
      config.retrieval.graphLimit,
      config.retrieval.maxPathDepth,
      config.llm.maxOutputTokens.planner,
      config.llm.temperatureOption,
      config.llm.malformedOutputRetries,
      config.retrieval.maxSecondaryOrderings
    )

/** QueryPlannerAgent: turns a [[StructuredRequest]] into a validated query-plan-v3.
  *
  *   - Structured fields are used directly. When they (explicitly or through the analysis shape)
  *     name at least one operation, no LLM is called.
  *   - Otherwise the LLM fills a plan-proposal-v2 from the free-text question only; structured
  *     fields win on every conflict. The question is sent only as delimited, escaped data
  *     ([[DataBlock]]); the system text is the versioned prompt plus configured windows, metrics,
  *     and the output schema.
  *   - Analysis shape (query-plan-v3): the include flags and `secondaryOrderings` come from the
  *     structured `analysis` object when it is given (the whole object wins, like the time fields),
  *     otherwise from the LLM proposal. When no ordering is given and the plan has
  *     RANK_RESEARCHERS, includeTeamSize implies MAXIMUM_COAUTHORS_ON_ONE_PAPER and
  *     includeBridgeMetrics implies PARTICIPATION_COEFFICIENT, in that order and never the primary
  *     metric (recorded in `issues`). A ranking plus a bridge ranking of the same researchers is
  *     expressed this way; nothing is dropped. A plan core still rejects (for example
  *     RANK_RESEARCHERS by a non-bridge metric together with BRIDGE_RANKING) fails closed.
  *   - The planner never orders researchers and no proposal can carry an order: an ordering is a
  *     metric name, and the sort happens in retrieval code over stored values.
  *   - LLM output is decoded strictly, checked against the allowlist and character forms, guarded
  *     against database-code text ([[PlanTextGuard]]), merged, window-mapped, and validated as a
  *     [[QueryPlan]] (structure and configuration). Invalid output is retried
  *     `malformedOutputRetries` times (1), then the planner abstains (INVALID_LLM_OUTPUT). A
  *     provider error (a Transient or Permanent failure) is not retried: the planner abstains with
  *     LLM_PROVIDER_ERROR.
  *   - Windows: [[WindowResolver]]; any other range gives no plan and lists the available windows
  *     (WINDOW_NOT_MATERIALIZED).
  *   - Filters: a venue is UNSUPPORTED_CONSTRAINT; a topic adds SEMANTIC_TOPIC_CANDIDATES; an
  *     institution is kept and answered from the graph only where evidence exists.
  */
final class QueryPlannerAgent(
    settings: PlannerSettings,
    llm: Option[GuardedLlm],
    prompt: VersionedText,
    schema: VersionedText
):
  import QueryPlannerAgent.*

  private def needsK(f: Fields): Boolean =
    val n = f.names.size + f.ids.size
    f.operations.exists {
      case QueryOperation.RANK_RESEARCHERS | QueryOperation.DIRECT_COAUTHORS |
          QueryOperation.BRIDGE_RANKING | QueryOperation.SEMANTIC_TOPIC_CANDIDATES =>
        true
      case QueryOperation.MAX_TEAM_SIZE | QueryOperation.TEMPORAL_COMPARISON => n == 0
      case _                                                                 => false
    }

  /** Window mapping, constraints, defaults, and full plan validation. */
  private[plan] def build(
      f: Fields,
      request: StructuredRequest,
      source: PlanSource
  ): Either[Vector[String], Built] =
    val guard = (f.names.zipWithIndex.map((n, i) => s"researcherNames[$i]" -> n) ++
      Vector("topicText" -> f.topic, "institutionText" -> f.institution, "venueText" -> f.venue)
        .flatMap((k, v) => v.map(k -> _))).flatMap((k, v) => PlanTextGuard.check(k, v))
    if guard.nonEmpty then Left(guard)
    else
      val windows = settings.windows
      val unknownComparison = f.comparison.filterNot(windows.isConfigured)
      windows.resolve(f.windowId, f.yearFrom, f.yearTo) match
        case WindowChoice.NotMaterialized(what) => Right(Built.NotMaterialized(what))
        case WindowChoice.Window(_, _) if unknownComparison.nonEmpty =>
          Right(Built.NotMaterialized(s"comparison windows ${unknownComparison.mkString(", ")}"))
        case WindowChoice.Window(windowId, rule) =>
          val withTopic =
            if f.topic.isDefined && !f.operations.contains(QueryOperation.SEMANTIC_TOPIC_CANDIDATES)
            then f.operations :+ QueryOperation.SEMANTIC_TOPIC_CANDIDATES
            else f.operations
          val g = f.copy(operations = withTopic)
          val ranks = g.operations.exists(QueryPlan.PrimaryRankingOperations.contains)
          val implied =
            if g.orderings.nonEmpty || !ranks then Vector.empty
            else impliedOrderings(g.flags, g.metric)
          val orderings = if g.orderings.nonEmpty then g.orderings else implied
          val decisions = Option
            .when(implied.nonEmpty)(
              "secondaryOrderings implied by the analysis flags: " + implied.mkString(", ")
            )
            .toVector
          val k = g.k.orElse(
            Option.when(needsK(g))(
              math.min(request.graphLimit.getOrElse(settings.graphLimit), settings.graphLimit)
            )
          )
          val depth = g.maxDepth.orElse(
            Option.when(g.operations.contains(QueryOperation.SHORTEST_PATH) || g.flags.paths)(
              settings.maxPathDepth
            )
          )
          val llmUsed = source != PlanSource.STRUCTURED
          val plan = new QueryPlan(
            SchemaVersions.QueryPlan,
            request.queryId,
            g.operations,
            g.names,
            g.ids,
            windowId,
            g.comparison,
            g.metric,
            orderings,
            g.flags.teamSize,
            g.flags.bridge,
            g.flags.communities,
            g.flags.paths,
            k,
            depth,
            g.topic,
            g.institution,
            g.venue,
            source,
            Option.when(llmUsed)(prompt.version),
            Option.when(llmUsed)(llm.map(_.model).getOrElse("none"))
          )
          val errors = QueryPlan.validate(plan) ++ QueryPlan.validateAgainst(
            plan,
            windows.windowIds.toSet,
            settings.graphLimit,
            settings.maxPathDepth,
            settings.maxSecondaryOrderings
          )
          if errors.nonEmpty then Left(errors.map(_.message))
          else
            val notes = Vector(
              g.venue.map(
                ConstraintNote(ConstraintKind.VENUE, ConstraintHandling.UNSUPPORTED_CONSTRAINT, _)
              ),
              g.topic.map(
                ConstraintNote(
                  ConstraintKind.TOPIC,
                  ConstraintHandling.SEMANTIC_CANDIDATES_UNCERTAIN,
                  _
                )
              ),
              g.institution.map(
                ConstraintNote(
                  ConstraintKind.INSTITUTION,
                  ConstraintHandling.GRAPH_WHERE_EVIDENCE_EXISTS,
                  _
                )
              )
            ).flatten
            Right(Built.Planned(plan, notes, rule, decisions))

  private def outcome(
      request: StructuredRequest,
      built: Built,
      calls: Int,
      llmUsed: Boolean
  ): PlannerOutcome =
    val pv = Option.when(llmUsed)(prompt.version)
    val mv = Option.when(llmUsed)(llm.map(_.model)).flatten
    built match
      case Built.NotMaterialized(what) =>
        PlannerOutcome(
          request.queryId,
          None,
          Vector(AbstentionReason.WINDOW_NOT_MATERIALIZED),
          Vector.empty,
          settings.windows.windowIds,
          None,
          Vector(
            s"$what is not a configured window; available: " +
              settings.windows.describe.mkString(", ")
          ),
          calls,
          pv,
          mv
        )
      case Built.Planned(plan, notes, rule, decisions) =>
        val reasons = Option
          .when(notes.exists(_.handling == ConstraintHandling.UNSUPPORTED_CONSTRAINT))(
            AbstentionReason.UNSUPPORTED_CONSTRAINT
          )
          .toVector
        PlannerOutcome(
          request.queryId,
          Some(plan),
          reasons,
          notes,
          Vector.empty,
          Some(rule),
          decisions,
          calls,
          pv,
          mv
        )

  private def abstain(
      request: StructuredRequest,
      reason: AbstentionReason,
      issues: Vector[String],
      calls: Int,
      llmUsed: Boolean
  ): PlannerOutcome =
    PlannerOutcome(
      Option(request.queryId).getOrElse(""),
      None,
      Vector(reason),
      Vector.empty,
      Vector.empty,
      None,
      issues,
      calls,
      Option.when(llmUsed)(prompt.version),
      Option.when(llmUsed)(llm.map(_.model)).flatten
    )

  /** The system text: the versioned prompt, then configured windows, metrics, and the schema. */
  def systemText: String =
    prompt.text + "\nConfigured window IDs (id: start-end):\n" +
      settings.windows.describe.map("- " + _).mkString("\n") +
      "\n\nMetric names:\n" + MetricNames.map("- " + _).mkString("\n") +
      s"\n\nOutput schema (${schema.version}):\n" + schema.text

  private def request(queryId: String, question: String, retry: Boolean): LlmRequest =
    val first = LlmMessage(LlmRole.USER, DataBlock.wrap("question_data", question))
    val msgs =
      if !retry then Vector(first)
      else
        Vector(
          first.copy(content =
            first.content + "\n\nYour previous output was rejected: it did not satisfy the " +
              s"${schema.version} schema or the plan rules. Return only one valid JSON object."
          )
        )
    LlmRequest(
      // The audit's planner key: token counts of an unplanned audit are read under it.
      QueryAuditRecord.PlannerStage,
      Some(queryId),
      systemText,
      msgs,
      settings.maxOutputTokens,
      settings.temperature
    )

  /** Plans one request. Never throws; every failure is an abstaining outcome. */
  def plan(request: StructuredRequest): PlannerOutcome =
    val shape = StructuredRequest.validate(request)
    if shape.nonEmpty then abstain(request, AbstentionReason.PLAN_INVALID, shape, 0, false)
    else
      structuredFields(request) match
        case Left(issues) => abstain(request, AbstentionReason.PLAN_INVALID, issues, 0, false)
        case Right(s) if s.operations.nonEmpty =>
          build(s, request, PlanSource.STRUCTURED) match
            case Left(issues) => abstain(request, AbstentionReason.PLAN_INVALID, issues, 0, false)
            case Right(b)     => outcome(request, b, 0, false)
        case Right(s) =>
          (request.question, llm) match
            case (None, _) =>
              abstain(
                request,
                AbstentionReason.PLAN_INVALID,
                Vector("the request names no operation and has no question"),
                0,
                false
              )
            case (Some(_), None) =>
              abstain(
                request,
                AbstentionReason.PLAN_INVALID,
                Vector("the request names no operation and no planner LLM is configured"),
                0,
                false
              )
            case (Some(q), Some(g)) =>
              val source =
                if request.hasStructuredFields then PlanSource.MERGED else PlanSource.LLM
              val attempts = 1 + math.max(0, settings.malformedOutputRetries)
              def parse(text: String): Either[String, Built] =
                for
                  p <- Wire
                    .decode[PlanProposal](text.trim)
                    .left
                    .map(es => s"${schema.version}: " + es.map(_.message).mkString("; "))
                  b <- build(merge(s, fromProposal(p)), request, source).left.map(_.mkString("; "))
                yield b
              var calls = 0
              var issues = Vector.empty[String]
              var result: Option[PlannerOutcome] = None
              while result.isEmpty && calls < attempts do
                val r = g.call(this.request(request.queryId, q, calls > 0))(parse)
                calls += 1
                r match
                  case Right(b) => result = Some(outcome(request, b, calls, true))
                  // A planner reply cut off at max_tokens stays INVALID_LLM_OUTPUT (core rule).
                  case Left(LlmFailure.Malformed(w, _))     => issues :+= w
                  case Left(f @ LlmFailure.RefusedByCap(_)) =>
                    result = Some(
                      abstain(
                        request,
                        AbstentionReason.LLM_CAP_REACHED,
                        issues :+ f.message,
                        calls,
                        true
                      )
                    )
                  // A provider error is not an output failure, and it is not retried.
                  case Left(f @ (_: LlmFailure.Transient | _: LlmFailure.Permanent)) =>
                    result = Some(
                      abstain(
                        request,
                        AbstentionReason.LLM_PROVIDER_ERROR,
                        issues :+ f.message,
                        calls,
                        true
                      )
                    )
                  case Left(f) =>
                    result = Some(
                      abstain(
                        request,
                        AbstentionReason.INVALID_LLM_OUTPUT,
                        issues :+ f.message,
                        calls,
                        true
                      )
                    )
              result.getOrElse(
                abstain(request, AbstentionReason.INVALID_LLM_OUTPUT, issues, calls, true)
              )

object QueryPlannerAgent:
  /** Rankable metric names, sorted (listed in the planner system text). */
  val MetricNames: Vector[String] = QueryPlan.RankableMetrics.toVector.map(_.toString).sorted

  /** The planner over the packaged prompt and schema. */
  def create(
      settings: PlannerSettings,
      llm: Option[GuardedLlm]
  ): Either[String, QueryPlannerAgent] =
    for
      p <- Prompts.planner
      s <- Prompts.planProposalSchema
    yield QueryPlannerAgent(settings, llm, p, s)

  /** The four query-plan-v3 analysis flags. */
  private[runtime] final case class Flags(
      teamSize: Boolean,
      bridge: Boolean,
      communities: Boolean,
      paths: Boolean
  )

  private[runtime] object Flags:
    val none: Flags = Flags(false, false, false, false)

  /** Orderings implied by the flags when the plan ranks researchers and names no ordering:
    * includeTeamSize -> MAXIMUM_COAUTHORS_ON_ONE_PAPER, then includeBridgeMetrics ->
    * PARTICIPATION_COEFFICIENT (the default bridge metric, as for BRIDGE_RANKING); the primary
    * metric is never repeated.
    */
  def impliedOrderings(
      flags: Flags,
      primary: Option[CollaborationMetric]
  ): Vector[CollaborationMetric] =
    Vector(
      Option.when(flags.teamSize)(CollaborationMetric.MAXIMUM_COAUTHORS_ON_ONE_PAPER),
      Option.when(flags.bridge)(CollaborationMetric.PARTICIPATION_COEFFICIENT)
    ).flatten.filterNot(m => primary.contains(m))

  /** Plan fields before merging (empty means "not given").
    *
    * @param analysisGiven
    *   true when the source gave an analysis shape (a structured `analysis` object other than the
    *   empty one; always true for an LLM proposal, whose flags are required keys).
    */
  private[runtime] final case class Fields(
      operations: Vector[QueryOperation],
      names: Vector[String],
      ids: Vector[String],
      windowId: Option[String],
      yearFrom: Option[Int],
      yearTo: Option[Int],
      comparison: Vector[String],
      metric: Option[CollaborationMetric],
      orderings: Vector[CollaborationMetric],
      flags: Flags,
      analysisGiven: Boolean,
      k: Option[Int],
      maxDepth: Option[Int],
      topic: Option[String],
      institution: Option[String],
      venue: Option[String]
  )

  private[plan] enum Built:
    case Planned(
        plan: QueryPlan,
        notes: Vector[ConstraintNote],
        windowRule: String,
        decisions: Vector[String]
    )
    case NotMaterialized(requested: String)

  private def joined(field: String, xs: Vector[String]): Either[String, Option[String]] =
    val clean = xs.map(x => Option(x).map(_.trim).getOrElse(""))
    if clean.exists(_.isEmpty) then Left(s"$field must not contain blank entries")
    else if clean.isEmpty then Right(None)
    else
      val j = clean.distinct.mkString(", ")
      if j.length > QueryPlan.MaxTextChars then
        Left(s"$field must join to at most ${QueryPlan.MaxTextChars} characters")
      else Right(Some(j))

  /** The structured request as plan fields (structured fields win on merge). */
  private[runtime] def structuredFields(r: StructuredRequest): Either[Vector[String], Fields] =
    val parts = Vector(
      joined("topics", r.constraints.topics),
      joined("institutions", r.constraints.institutions),
      joined("venues", r.constraints.venues)
    )
    val errs = parts.collect { case Left(e) => e }
    if errs.nonEmpty then Left(errs)
    else
      val vs = parts.collect { case Right(v) => v }
      val (topic, inst, venue) = (vs(0), vs(1), vs(2))
      val ops = (r.operations ++ StructuredRequest.impliedOperations(r)).distinct
      val a = r.analysis
      Right(
        Fields(
          ops,
          r.researcherNames,
          r.researcherIds,
          r.windowId,
          r.constraints.yearFrom,
          r.constraints.yearTo,
          r.comparisonWindowIds,
          a.rankingMetric,
          a.secondaryOrderings,
          Flags(a.includeTeamSize, a.includeBridgeMetrics, a.includeCommunities, a.includePaths),
          a != AnalysisShape.empty,
          r.k,
          r.maxDepth,
          topic,
          inst,
          venue
        )
      )

  private[runtime] def fromProposal(p: PlanProposal): Fields =
    Fields(
      p.operations,
      p.researcherNames,
      Vector.empty,
      p.windowId,
      p.yearFrom,
      p.yearTo,
      p.comparisonWindowIds,
      p.metric,
      p.secondaryOrderings,
      Flags(p.includeTeamSize, p.includeBridgeMetrics, p.includeCommunities, p.includePaths),
      true,
      p.k,
      p.maxDepth,
      p.topicText,
      p.institutionText,
      p.venueText
    )

  /** Structured fields win: a structured value replaces the proposal's whenever it is given. The
    * time fields move together, so a structured window or year range replaces the whole proposed
    * time selection. The analysis shape moves together too: when the structured request gives an
    * `analysis` object, its flags and secondary orderings replace the proposal's entirely (a
    * structured `false` is then a decision, not a gap the LLM may fill).
    */
  private[runtime] def merge(s: Fields, p: Fields): Fields =
    def v[A](a: Vector[A], b: Vector[A]) = if a.nonEmpty then a else b
    val structuredTime = s.windowId.isDefined || s.yearFrom.isDefined || s.yearTo.isDefined
    val analysis = if s.analysisGiven then s else p
    Fields(
      v(s.operations, p.operations),
      if s.names.nonEmpty || s.ids.nonEmpty then s.names else p.names,
      s.ids,
      if structuredTime then s.windowId else p.windowId,
      if structuredTime then s.yearFrom else p.yearFrom,
      if structuredTime then s.yearTo else p.yearTo,
      v(s.comparison, p.comparison),
      s.metric.orElse(p.metric),
      analysis.orderings,
      analysis.flags,
      s.analysisGiven || p.analysisGiven,
      s.k.orElse(p.k),
      s.maxDepth.orElse(p.maxDepth),
      s.topic.orElse(p.topic),
      s.institution.orElse(p.institution),
      s.venue.orElse(p.venue)
    )
