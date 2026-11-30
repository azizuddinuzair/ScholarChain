package scholarchain.rag.runtime.workflow

import java.time.Instant

import scala.collection.mutable

import scholarchain.core.runtime.{
  AbstentionReason,
  AnswerClaim,
  AnswerResponse,
  QueryAuditRecord,
  QueryEvidence,
  QueryEvidenceBundle,
  QueryPlan,
  ResolutionReason,
  ResolutionResult,
  ResolutionStatus,
  StageTokens,
  VerificationCounts,
  VerificationStatus,
  WorkflowContext
}
import scholarchain.core.runtime.{
  LlmCallFailure,
  LlmCallOutcome,
  LlmCallStatus,
  LlmFailureDetail,
  LlmOperation,
  LlmSpendLedgerLine
}
import scholarchain.core.validation.ValidationError
import scholarchain.core.wire.SchemaVersions
import scholarchain.rag.runtime.answer.*
import scholarchain.rag.runtime.evidence.{EvidenceBuilderAgent, EvidenceRenderer}
import scholarchain.rag.runtime.llm.LlmSpendLedger
import scholarchain.rag.runtime.plan.{
  ConstraintHandling,
  ConstraintKind,
  PlannerOutcome,
  QueryPlannerAgent,
  StructuredRequest,
  WindowResolver
}
import scholarchain.rag.runtime.prompt.Prompts
import scholarchain.rag.runtime.resolve.{ResearcherResolverAgent, ResolutionStage}
import scholarchain.rag.runtime.retrieval.{
  EvidenceFactory,
  RetrievalCoordinator,
  RetrievalResult,
  SecondaryOrdering,
  StageFailure,
  StageFailureEvent,
  StageFailurePolicy
}
import scholarchain.storage.keyvalue.{QueryAuditStore, QueryAuditWrite}

/** Everything one query produced.
  *
  * @param audit
  *   the audit record written through the audit port and read back equal: query-audit-v5 carrying
  *   the run's trace ID when the run had one ([[WorkflowContext]]), query-audit-v4 otherwise. Every
  *   query that returns an AnswerResponse has one: the planned shape when the planner produced a
  *   plan, the unplanned shape (no plan, no bundle) when it abstained before or during planning.
  * @param issues
  *   ScholarChain's internal messages (validation details, stage failures) for the operator; never
  *   part of the answer.
  * @param synthesisInput
  *   the exact input the synthesis stage received (bundle, orderings, notes), when synthesis ran;
  *   used to count the input tokens a live synthesis call would send ([[PromptTokenCounter]]).
  * @param stageFailure
  *   the typed stage failure when a stage failed (stage name, error class, retryable, template;
  *   never a store message), so a caller can log or map it (Phase 14 retrieval repair).
  */
final case class WorkflowResult(
    response: AnswerResponse,
    plannerOutcome: PlannerOutcome,
    resolution: Option[ResolutionStage],
    bundle: Option[QueryEvidenceBundle],
    orderings: Vector[SecondaryOrdering],
    audit: QueryAuditRecord,
    auditWrite: QueryAuditWrite,
    issues: Vector[String],
    synthesisInput: Option[SynthesisInput] = None,
    stageFailure: Option[StageFailure] = None
)

/** QueryWorkflow: the runtime entry point (used by the Phase 10 services and by [[QueryMain]]).
  *
  * Stages, in order: QueryPlannerAgent -> ResearcherResolverAgent -> RetrievalCoordinator (graph
  * stages, SemanticContextAgent) -> EvidenceBuilderAgent -> secondary orderings restricted to the
  * bundle -> AnswerSynthesisAgent (or the dry-run deterministic draft) plus code-built ordering
  * claims -> ClaimVerificationAgent -> answer assembly -> audit stage.
  *
  * Abstention (an abstaining AnswerResponse with reason codes):
  *   - no plan (WINDOW_NOT_MATERIALIZED, PLAN_INVALID, INVALID_LLM_OUTPUT, LLM_CAP_REACHED,
  *     LLM_PROVIDER_ERROR);
  *   - an unsupported constraint (UNSUPPORTED_CONSTRAINT): nothing is retrieved, because an answer
  *     without the filter would misstate the question;
  *   - a plan name that is AMBIGUOUS (AMBIGUOUS_NAME, every candidate listed) or NOT_FOUND
  *     (NAME_NOT_FOUND); evidence of the other researchers is still answered;
  *   - empty evidence (EMPTY_EVIDENCE): only when every scheduled stage succeeded and found
  *     nothing;
  *   - a failed stage (resolver, a graph or semantic retrieval stage, or the evidence builder):
  *     RETRIEVAL_STAGE_UNAVAILABLE when its typed error is retryable (timeout, throttling,
  *     unavailable), RETRIEVAL_STAGE_FAILED otherwise; the note names the stage and error class,
  *     the failure is logged through `stageFailures.log` with the trace ID, and no evidence is used
  *     (Phase 14 retrieval repair);
  *   - synthesis output still invalid after the retry (INVALID_LLM_OUTPUT), cut off at its output
  *     token limit also after the retry (SYNTHESIS_TRUNCATED, repair 05), a cap (LLM_CAP_REACHED),
  *     or a provider error (LLM_PROVIDER_ERROR, not retried): no claim is shown. Every failed
  *     provider request of the query is recorded in the audit's `llmFailures`, with the detail
  *     stored on its ledger line, and every LLM request in `llmCalls`, with its stop reason and
  *     redacted rejection reason (repair 05);
  *   - a draft after which no claim is shown (no verified and no labelled claim):
  *     NO_VERIFIED_CLAIMS (repair 05), instead of an empty answer text; removed claims stay listed.
  *
  * Trace (Phase 10 Session B repair 02, ruling R1): `answer(request, context)` copies
  * `context.traceId` onto the audit record of the run (query-audit-v5; query-audit-v4 when the run
  * has no trace ID), and records that audit version under `QueryAudit` in its `schemaVersions`. The
  * trace ID is a per-call argument, never instance state, so one workflow serves concurrent
  * requests. A context whose trace ID does not have [[WorkflowContext.TraceIdForm]] fails the run
  * (Left) before any stage runs, with a message that does not echo the value.
  *
  * Audit: every query that returns an AnswerResponse gets an audit record written ONLY through
  * `QueryAuditStore.record(audit, bundleOption)`, including a planner abstention (window not
  * materialized, invalid plan, planner output invalid after the retry, cap), which gets the
  * unplanned shape with no bundle. The record holds `QueryRequestHash` of the structured request
  * ([[QueryRequestFile.toJson]]) and `QuestionHash` of the raw question, never the question text.
  * The write counts only when `.complete` is true, and the record is read back with `readQuery` and
  * compared. A failed or mismatching audit write fails the query (Left): no answer is returned
  * without its audit record.
  *
  * Left is returned only for infrastructure failures (invalid query ID, audit store failure).
  */
final class QueryWorkflow(
    planner: QueryPlannerAgent,
    resolver: ResearcherResolverAgent,
    retrieval: RetrievalCoordinator,
    builder: EvidenceBuilderAgent,
    synthesizer: AnswerSynthesizer,
    verifier: ClaimVerificationAgent,
    auditStore: QueryAuditStore,
    factory: EvidenceFactory,
    windows: WindowResolver,
    llmLedger: Option[LlmSpendLedger],
    embeddingModelVersion: Option[String],
    now: () => Instant = () => Instant.now(),
    clockMs: () => Long = () => System.nanoTime() / 1000000L,
    stageFailures: StageFailurePolicy = StageFailurePolicy.default
):
  import QueryWorkflow.*

  private def timed[A](lat: mutable.LinkedHashMap[String, Long], stage: String)(f: => A): A =
    val t0 = clockMs()
    val r = f
    lat(stage) = lat.getOrElse(stage, 0L) + math.max(0L, clockMs() - t0)
    r

  private def windowNote: String =
    "the requested time range is not a materialized window, so no metrics are given; available " +
      "windows: " + windows.describe.mkString(", ")

  /** The failed provider requests of a query (TRANSIENT_FAILURE or PERMANENT_FAILURE ledger lines),
    * in the order sent, with the detail stored on each line, at most
    * [[QueryAuditRecord.MaxLlmFailures]] (the first ones). The message is checked once more with
    * `LlmFailureDetail.looksSecret`.
    */
  private def llmFailures(queryId: String): Vector[LlmCallFailure] =
    llmLedger.toVector
      .flatMap(_.lines)
      .filter(l => l.queryId.contains(queryId) && LlmCallStatus.Failures.contains(l.status))
      .flatMap(l =>
        l.failure.map(d =>
          LlmCallFailure(
            l.stage,
            l.status,
            d.copy(message = d.message.filterNot(LlmFailureDetail.looksSecret))
          )
        )
      )
      .take(QueryAuditRecord.MaxLlmFailures)

  /** Every LLM request of a query (MESSAGES ledger lines, sent or refused by a cap), in the order
    * sent, with the stop reason and the redacted rejection reason stored on its ledger line
    * (query-audit-v4 `llmCalls`, repair 05), at most [[QueryAuditRecord.MaxLlmCalls]] (the first
    * ones). The rejection reason is checked once more with `LlmFailureDetail.looksSecret`.
    */
  private def llmCalls(queryId: String): Vector[LlmCallOutcome] =
    llmLedger.toVector
      .flatMap(_.lines)
      .filter(l => l.queryId.contains(queryId) && l.operation == LlmOperation.MESSAGES)
      .map(l =>
        LlmCallOutcome(
          l.stage,
          l.status,
          l.stopReason,
          l.rejectionReason.filterNot(LlmFailureDetail.looksSecret)
        )
      )
      .take(QueryAuditRecord.MaxLlmCalls)

  /** A note on a provider error of `stage`: the status and error type of its last failed request
    * (codes only, never the provider message), and that the failed request was not retried.
    */
  private def providerNote(queryId: String, stage: String, what: String, outcome: String): String =
    val last = llmFailures(queryId).filter(_.stage == stage).lastOption
    val codes = last.map { f =>
      val parts = Vector(
        Some(f.status.toString),
        f.detail.httpStatus.map(s => s"HTTP $s"),
        f.detail.providerErrorType,
        Option.when(f.detail.httpStatus.isEmpty)(f.detail.kind.toString)
      ).flatten
      s" (${parts.mkString(", ")})"
    }
    s"the $what request failed at the LLM provider${codes.getOrElse("")}; the failed request " +
      s"was not retried, so $outcome"

  /** The note on an LLM_CAP_REACHED abstention of `during` (Phase 14 audit fix): when the spend
    * ledger could not be written, the note says so (the exception class only), because the run was
    * stopped for that reason, not because a configured cap was reached.
    */
  private def capNote(during: String, outcome: String): String =
    llmLedger.flatMap(_.writeFailure) match
      case Some(cls) =>
        s"the LLM spend could not be recorded ($cls), so LLM calls are stopped and the reply " +
          s"was not used $during; $outcome"
      case None => s"an LLM run cap was reached $during; $outcome"

  private def plannerNotes(po: PlannerOutcome): Vector[String] =
    val reasons = po.abstentionReasons.map {
      case AbstentionReason.WINDOW_NOT_MATERIALIZED => windowNote
      case AbstentionReason.PLAN_INVALID            =>
        "the request could not be planned with the allowlisted operations and typed parameters"
      case AbstentionReason.INVALID_LLM_OUTPUT =>
        "the planner output stayed invalid after the allowed retry"
      case AbstentionReason.LLM_PROVIDER_ERROR =>
        providerNote(
          po.queryId,
          QueryAuditRecord.PlannerStage,
          "planner",
          "the query is not planned or answered"
        )
      case AbstentionReason.LLM_CAP_REACHED =>
        capNote("during planning", "the query is not planned or answered")
      case AbstentionReason.UNSUPPORTED_CONSTRAINT =>
        "venue filters are not supported (the graph has no venue filter), so the query is not " +
          "answered"
      case r => s"planning abstained: $r"
    }
    val constraints = po.constraintNotes.map(n =>
      (n.kind, n.handling) match
        case (ConstraintKind.TOPIC, _) =>
          "the topic constraint is answered from vector similarity over the vector subset; every " +
            "topic association is uncertain and is not a graph fact"
        case (ConstraintKind.INSTITUTION, _) =>
          "the institution constraint is answered from graph evidence only where it exists " +
            "(institution links exist for very few researchers)"
        case (ConstraintKind.VENUE, ConstraintHandling.UNSUPPORTED_CONSTRAINT) =>
          "venue filters are not supported (the graph has no venue filter)"
        case (k, h) => s"constraint $k handled as $h"
    )
    reasons ++ constraints

  private def resolutionNotes(rs: ResolutionStage): Vector[String] =
    rs.all.flatMap { r =>
      val base = r.status match
        case ResolutionStatus.AMBIGUOUS =>
          Vector(
            s"the name '${r.queryName}' matches ${r.candidates.size} researchers in the graph name " +
              "index; metrics abstain for it and every candidate is listed"
          )
        case ResolutionStatus.NOT_FOUND =>
          Vector(s"'${r.queryName}' matches no researcher in the graph name index")
        case ResolutionStatus.RESOLVED =>
          r.candidates
            .filterNot(_.identityCertain)
            .map(c =>
              s"the identity of ${c.researcherId} is uncertain (mergeStatus ${c.mergeStatus}, " +
                s"identityStatus ${c.identityStatus})"
            )
      val limit = Option
        .when(r.reasonCodes.contains(ResolutionReason.CANDIDATE_LIMIT_REACHED))(
          s"the name '${r.queryName}' reached the candidate limit; more candidates may exist"
        )
        .toVector
      base ++ limit
    }

  private def nameReasons(rs: ResolutionStage): Vector[AbstentionReason] =
    Vector(
      Option.when(rs.ambiguous.nonEmpty)(AbstentionReason.AMBIGUOUS_NAME),
      Option.when(rs.notFound.nonEmpty)(AbstentionReason.NAME_NOT_FOUND)
    ).flatten

  /** Evidence an answer may use: everything but the identity items of names that did not resolve
    * (the same rule that keeps them out of the synthesis input and makes citing them UNSUPPORTED).
    */
  private def answerable(b: QueryEvidenceBundle): Vector[QueryEvidence] =
    b.allEvidence.filterNot(ClaimVerificationAgent.withheldFromSynthesis)

  private def tokenCounts(queryId: String, embeddingTokens: Long): Vector[StageTokens] =
    val lines = llmLedger.toVector.flatMap(_.lines.filter(_.queryId.contains(queryId)))
    val llm = lines
      .groupBy(_.stage)
      .toVector
      .sortBy(_._1)
      .map((stage, ls) =>
        StageTokens(
          stage,
          ls.count(LlmSpendLedgerLine.sent),
          ls.map(_.inputTokens).sum,
          ls.map(_.outputTokens).sum
        )
      )
    val emb = Option
      .when(embeddingTokens > 0)(StageTokens("queryEmbedding", 1, embeddingTokens, 0L))
      .toVector
    llm ++ emb

  private def counts(r: AnswerResponse): VerificationCounts =
    val removed = r.removedClaims
    VerificationCounts(
      r.verifiedClaims.size,
      r.labelledClaims.size,
      removed.count(_.status == VerificationStatus.UNSUPPORTED),
      removed.count(_.status == VerificationStatus.CONFLICTING)
    )

  /** What one query used, recorded in the response and the audit record. */
  private final case class Used(
      planner: PlannerOutcome,
      synthesisRan: Boolean,
      semanticRan: Boolean,
      traceId: Option[String]
  ):
    def promptVersions: Map[String, String] = Map(
      QueryAuditRecord.PlannerStage -> planner.promptVersion.getOrElse(NotUsed),
      "synthesis" -> (if synthesisRan then synthesizer.promptVersion else NotUsed)
    )
    def modelVersions: Map[String, String] = Map(
      QueryAuditRecord.PlannerStage -> planner.modelVersion.getOrElse(NotUsed),
      "synthesis" ->
        (if synthesisRan then synthesizer.modelVersion.getOrElse(NoModel) else NotUsed),
      "embedding" -> (if semanticRan then embeddingModelVersion.getOrElse(NotUsed) else NotUsed)
    )

    /** The record schemas of this run; `QueryAudit` names the audit version actually written
      * (query-audit-v5 with a trace ID, query-audit-v4 without).
      */
    def schemaVersions: Map[String, String] =
      BaseSchemaVersions ++
        Map(QueryAuditKey -> QueryAuditRecord.schemaVersionFor(traceId)) ++
        Option.when(planner.promptVersion.isDefined)(
          QueryAuditRecord.PlannerSchemaKey -> planSchemaVersion
        ) ++
        Option.when(synthesisRan && synthesizer.usesLlm)(
          "AnswerDraftSchema" -> Prompts.AnswerDraftSchemaVersion
        )

  private def planSchemaVersion: String = Prompts.PlanProposalSchemaVersion

  private def respond(
      queryId: String,
      windowId: Option[String],
      claims: Vector[AnswerClaim],
      reasons: Vector[AbstentionReason],
      ambiguous: Vector[ResolutionResult],
      notes: Vector[String],
      availableWindows: Vector[String],
      bundle: Option[QueryEvidenceBundle],
      used: Used
  ): Either[String, AnswerResponse] =
    AnswerAssembler.assemble(
      queryId,
      windowId,
      claims,
      reasons,
      ambiguous,
      notes,
      availableWindows,
      bundle.map(_.bundleId),
      factory.graphRunId,
      used.promptVersions,
      used.modelVersions
    )

  private def metricVersions: Map[String, String] = Map(
    "graphPolicyVersion" -> factory.graphPolicyVersion,
    "secondaryOrdering" -> SecondaryOrdering.Version
  )

  /** The planned-shape audit (query-audit-v5 carrying `used.traceId`, or v4 untraced) of a query
    * whose planner produced `plan`, with the query's failed provider requests (`llmFailures`) and
    * its LLM requests (`llmCalls`).
    */
  private def plannedAudit(
      request: StructuredRequest,
      plan: QueryPlan,
      rs: Option[ResolutionStage],
      bundle: Option[QueryEvidenceBundle],
      response: AnswerResponse,
      used: Used,
      lat: mutable.LinkedHashMap[String, Long],
      embeddingTokens: Long
  ): Either[String, (QueryAuditRecord, QueryAuditWrite)] =
    writeAudit(
      QueryAuditRecord.planned(
        plan.queryId,
        QueryRequestFile.requestHash(request),
        QueryRequestFile.questionHash(request),
        plan,
        rs.map(_.resolvedIds).getOrElse(Vector.empty),
        bundle.map(_.bundleId),
        bundle.map(_.allEvidence.map(_.evidenceId)).getOrElse(Vector.empty),
        metricVersions,
        factory.graphRunId,
        used.promptVersions,
        used.schemaVersions,
        used.modelVersions,
        tokenCounts(plan.queryId, embeddingTokens),
        lat.toMap,
        counts(response),
        response.abstained,
        response.abstentionReasons,
        QueryAuditRecord.answerHash(response),
        now().toString,
        llmFailures(plan.queryId),
        llmCalls(plan.queryId),
        traceId = used.traceId
      ),
      bundle
    )

  /** The unplanned-shape audit (query-audit-v5 carrying `used.traceId`, or v4 untraced) of a query
    * whose planner abstained: no plan, no researcher, no bundle; the planner's versions, token
    * counts (from the spend ledger, when a call was made), latency, reasons, failed provider
    * requests, and the answer hash.
    */
  private def unplannedAudit(
      request: StructuredRequest,
      po: PlannerOutcome,
      response: AnswerResponse,
      used: Used,
      lat: mutable.LinkedHashMap[String, Long]
  ): Either[String, (QueryAuditRecord, QueryAuditWrite)] =
    writeAudit(
      QueryAuditRecord.unplanned(
        response.queryId,
        QueryRequestFile.requestHash(request),
        QueryRequestFile.questionHash(request),
        metricVersions,
        factory.graphRunId,
        used.promptVersions,
        used.schemaVersions,
        used.modelVersions,
        tokenCounts(response.queryId, 0L),
        lat.toMap,
        response.abstentionReasons,
        QueryAuditRecord.answerHash(response),
        now().toString,
        llmFailures(response.queryId),
        llmCalls(response.queryId),
        traceId = used.traceId
      ),
      None
    )

  /** The audit stage: validates the record, writes it with its bundle through the port, checks
    * `.complete`, and reads it back.
    */
  private def writeAudit(
      record: QueryAuditRecord,
      bundle: Option[QueryEvidenceBundle]
  ): Either[String, (QueryAuditRecord, QueryAuditWrite)] =
    QueryAuditRecord.validate(record) match
      case es if es.nonEmpty => Left(invalidAuditMessage(record, es))
      case _                 =>
        val w = auditStore.record(record, bundle)
        if !w.complete then
          Left("audit write is incomplete: " + (w.problems :+ w.toString).mkString("; "))
        else
          auditStore.readQuery(record.queryId) match
            case Left(es) =>
              Left("audit read-back failed: " + es.mkString("; "))
            case Right(None) => Left("audit read-back found nothing")
            case Right(Some(s)) if s.audit != record || s.bundle != bundle =>
              Left("audit read-back differs from the record written")
            case Right(Some(_)) => Right((record, w))

  /** Answers one request with no request trace (the Phase 9 CLI and batch runs): the audit is an
    * untraced query-audit-v4 record. Same as `answer(request, WorkflowContext.untraced)`.
    */
  def answer(request: StructuredRequest): Either[String, WorkflowResult] =
    answer(request, WorkflowContext.untraced)

  /** Answers one request in `context` (ruling R1): every audit record this run writes carries
    * `context.traceId`. An invalid context fails closed (Left) before any stage runs, so no LLM
    * call, retrieval, or audit write happens; the message names the field, never the value.
    */
  def answer(
      request: StructuredRequest,
      context: WorkflowContext
  ): Either[String, WorkflowResult] =
    WorkflowContext.validate(context) match
      case es if es.nonEmpty =>
        Left("workflow context is invalid: " + es.map(_.message).mkString("; "))
      case _ => answerTraced(request, context.traceId)

  private def answerTraced(
      request: StructuredRequest,
      traceId: Option[String]
  ): Either[String, WorkflowResult] =
    val lat = mutable.LinkedHashMap.empty[String, Long]
    val po = timed(lat, QueryAuditRecord.PlannerStage)(planner.plan(request))
    po.plan match
      case None =>
        val used = Used(po, synthesisRan = false, semanticRan = false, traceId)
        for
          r <- respond(
            po.queryId,
            None,
            Vector.empty,
            po.abstentionReasons,
            Vector.empty,
            plannerNotes(po),
            po.availableWindowIds,
            None,
            used
          )
          a <- unplannedAudit(request, po, r, used, lat)
        yield WorkflowResult(r, po, None, None, Vector.empty, a._1, a._2, po.issues)
      case Some(plan) if po.abstentionReasons.contains(AbstentionReason.UNSUPPORTED_CONSTRAINT) =>
        val used = Used(po, synthesisRan = false, semanticRan = false, traceId)
        for
          r <- respond(
            plan.queryId,
            Some(plan.windowId),
            Vector.empty,
            po.abstentionReasons,
            Vector.empty,
            plannerNotes(po),
            Vector.empty,
            None,
            used
          )
          a <- plannedAudit(request, plan, None, None, r, used, lat, 0L)
        yield WorkflowResult(r, po, None, None, Vector.empty, a._1, a._2, po.issues)
      case Some(plan) => planned(request, po, plan, lat, traceId)

  /** A failed stage (Phase 14 retrieval repair): logged once with the trace ID, query ID, stage
    * name, and error class; the answer abstains with RETRIEVAL_STAGE_UNAVAILABLE (retryable) or
    * RETRIEVAL_STAGE_FAILED, never EMPTY_EVIDENCE, and its first note names the stage and the error
    * class. The audit records every stage latency up to and including the failed stage. No store
    * message reaches the answer, the issue, or the log.
    */
  private def stageFailure(
      request: StructuredRequest,
      po: PlannerOutcome,
      plan: QueryPlan,
      rs: Option[ResolutionStage],
      lat: mutable.LinkedHashMap[String, Long],
      traceId: Option[String],
      failure: StageFailure
  ): Either[String, WorkflowResult] =
    failure.stageLatencyMs.foreach((k, v) => lat(k) = lat.getOrElse(k, 0L) + v)
    stageFailures.log(StageFailureEvent(traceId, plan.queryId, failure))
    val used = Used(po, synthesisRan = false, semanticRan = false, traceId)
    val reasons = po.abstentionReasons ++ rs.toVector.flatMap(nameReasons) :+ failure.reason
    for
      r <- respond(
        plan.queryId,
        Some(plan.windowId),
        Vector.empty,
        reasons,
        rs.toVector.flatMap(_.ambiguous),
        failure.note +: (plannerNotes(po) ++ rs.toVector.flatMap(resolutionNotes)),
        Vector.empty,
        None,
        used
      )
      a <- plannedAudit(request, plan, rs, None, r, used, lat, 0L)
    yield WorkflowResult(
      r,
      po,
      rs,
      None,
      Vector.empty,
      a._1,
      a._2,
      po.issues :+ failure.issue,
      stageFailure = Some(failure.copy(stageLatencyMs = Map.empty))
    )

  private def planned(
      request: StructuredRequest,
      po: PlannerOutcome,
      plan: QueryPlan,
      lat: mutable.LinkedHashMap[String, Long],
      traceId: Option[String]
  ): Either[String, WorkflowResult] =
    timed(lat, "resolver")(resolver.resolveAll(plan)) match
      case Left(e) =>
        val f = StageFailure.fromStore(StageFailure.Resolver, e, stageFailures.classifyGraph)
        stageFailure(request, po, plan, None, lat, traceId, f)
      case Right(rs) =>
        retrieval.run(plan, rs, request.question) match
          case Left(f) =>
            stageFailure(request, po, plan, Some(rs), lat, traceId, f)
          case Right(rr) =>
            rr.stageLatencyMs.foreach((k, v) => lat(k) = lat.getOrElse(k, 0L) + v)
            builder.build(
              plan.queryId,
              factory.graphRunId,
              factory.graphPolicyVersion,
              rs.evidence ++ rr.graphEvidence,
              rr.semanticEvidence,
              rr.queryEmbeddingInputType
            ) match
              case Left(_) =>
                stageFailure(
                  request,
                  po,
                  plan,
                  Some(rs),
                  lat,
                  traceId,
                  StageFailure.internal(StageFailure.EvidenceBuilder)
                )
              case Right(bb) =>
                lat("EvidenceBuilderAgent") = bb.latencyMs
                answerFromBundle(request, po, plan, rs, rr, bb.bundle, lat, traceId)

  private def answerFromBundle(
      request: StructuredRequest,
      po: PlannerOutcome,
      plan: QueryPlan,
      rs: ResolutionStage,
      rr: RetrievalResult,
      bundle: QueryEvidenceBundle,
      lat: mutable.LinkedHashMap[String, Long],
      traceId: Option[String]
  ): Either[String, WorkflowResult] =
    val (orderings, withdrawn) = SecondaryOrdering.restrictToBundle(rr.secondaryOrderings, bundle)
    val retrievalNotes = (rr.notes ++ withdrawn).map(_.message)
    val dropped = Option
      .when(bundle.droppedEvidenceIds.nonEmpty)(
        s"${bundle.droppedEvidenceIds.size} evidence items were left out to fit the context " +
          s"budget (${bundle.truncationPolicyVersion})"
      )
      .toVector
    val baseNotes = plannerNotes(po) ++ resolutionNotes(rs) ++ retrievalNotes ++ dropped
    val names = nameReasons(rs)
    val semanticRan = rr.queryEmbeddingInputType.isDefined
    val ctx = VerificationContext(
      bundle,
      plan.windowId,
      plan.topicText,
      (rs.ambiguous ++ rs.notFound).map(_.queryName),
      ClaimVerificationAgent.primaryRankMetric(plan)
    )
    val synthInput = Option.when(answerable(bundle).nonEmpty)(
      SynthesisInput(
        plan.queryId,
        request.question,
        plan,
        bundle,
        orderings,
        AnswerAssembler.cleanNotes(baseNotes)
      )
    )

    val (claims, reasons, synthNotes, synthIssues, synthesisRan) =
      if synthInput.isEmpty then
        val r =
          if names.nonEmpty then names else Vector(AbstentionReason.EMPTY_EVIDENCE)
        (
          Vector.empty[AnswerClaim],
          po.abstentionReasons ++ r,
          Vector("no evidence was retrieved that could answer the query"),
          Vector.empty[String],
          false
        )
      else
        timed(lat, "synthesis")(synthesizer.draft(synthInput.get)) match
          case SynthesisOutcome.Abstained(reason, issues, _) =>
            val note = reason match
              case AbstentionReason.LLM_CAP_REACHED =>
                capNote("before the answer was written", "no claim is shown")
              case AbstentionReason.LLM_PROVIDER_ERROR =>
                providerNote(plan.queryId, "synthesis", "answer writer", "no claim is shown")
              case AbstentionReason.INVALID_LLM_OUTPUT =>
                "the answer writer output stayed invalid after the allowed retry; no claim is shown"
              case AbstentionReason.SYNTHESIS_TRUNCATED =>
                "the answer writer reply was cut off at its output token limit, also after the " +
                  "allowed retry asked for a shorter draft; no claim is shown"
              case r => s"the answer writer abstained ($r); no claim is shown"
            (
              Vector.empty[AnswerClaim],
              po.abstentionReasons ++ names :+ reason,
              Vector(note),
              issues,
              true
            )
          case SynthesisOutcome.Drafted(drafted, _, _) =>
            val drafts =
              drafted.zipWithIndex.map((c, i) => f"claim-${i + 1}%03d" -> c) ++
                orderings
                  .flatMap(OrderingClaims.build)
                  .zipWithIndex
                  .map((c, i) => f"ordering-${i + 1}%03d" -> c)
            val verified = timed(lat, "verification")(
              drafts.map((id, c) => verifier.verify(id, c, ctx))
            )
            val removed = verified.count(c => !c.shown)
            val notes = Vector(
              Option.when(!synthesizer.usesLlm)(
                "dry run: the answer restates stored evidence values deterministically (no LLM " +
                  "synthesis)"
              ),
              Option.when(removed > 0)(
                s"$removed claims failed verification and are listed separately, not in the answer"
              ),
              Option.when(verified.nonEmpty && verified.forall(c => !c.shown))(
                "no claim passed verification"
              ),
              Option.when(verified.isEmpty)(
                "the answer writer returned no claim, so the query is not answered"
              )
            ).flatten
            // Repair 05: zero shown claims abstain (NO_VERIFIED_CLAIMS) instead of returning an
            // empty answer text; removed claims stay listed.
            val noneShown = Option
              .when(verified.forall(c => !c.shown))(AbstentionReason.NO_VERIFIED_CLAIMS)
              .toVector
            (
              verified,
              po.abstentionReasons ++ names ++ noneShown,
              notes,
              Vector.empty[String],
              true
            )

    val used = Used(po, synthesisRan, semanticRan, traceId)
    for
      r <- timed(lat, "assembly")(
        respond(
          plan.queryId,
          Some(plan.windowId),
          claims,
          reasons,
          rs.ambiguous,
          baseNotes ++ synthNotes,
          Vector.empty,
          Some(bundle),
          used
        )
      )
      a <- plannedAudit(
        request,
        plan,
        Some(rs),
        Some(bundle),
        r,
        used,
        lat,
        rr.queryEmbeddingTokens
      )
    yield WorkflowResult(
      r,
      po,
      Some(rs),
      Some(bundle),
      orderings,
      a._1,
      a._2,
      po.issues ++ synthIssues,
      synthInput
    )

object QueryWorkflow:
  /** Recorded for a stage that did not run, or a version that does not apply (the core constant).
    */
  val NotUsed: String = QueryAuditRecord.NotUsed

  /** At most this many failed audit rules are named in an invalid-audit message. */
  val MaxNamedAuditRules: Int = 10

  /** A quoted value inside a validation message (core quotes the values it echoes). */
  private val QuotedValue = "'[^']*'".r

  /** One failed audit rule as field and rule, never a value (Phase 14 audit fix): values that core
    * puts in a message are dropped by error shape, and any quoted value left inside a nested
    * message is replaced by `'<value>'`.
    */
  private[rag] def ruleOf(e: ValidationError): String =
    import ValidationError.*
    val text = e match
      case UnsupportedSchemaVersion(t, _, _) => s"$t: unsupported schemaVersion"
      case SchemaVersionMismatch(t, _, _)    => s"$t: provenance schemaVersion mismatch"
      case ConfidenceOutOfRange(f, _)        => s"$f: confidence outside [0, 1]"
      case MalformedStableId(f, _, expected) => s"$f: not a well-formed $expected"
      case StableIdMismatch(f, _, _)         => s"$f: does not match the computed stable ID"
      case NonCanonicalPairOrder(f, _, _)    => s"$f: pair not in canonical order"
      case SelfPair(f, _)                    => s"$f: self-pair"
      case InvalidTimeWindow(f, _, _)        => s"$f: start year after end year"
      case other                             => other.message
    QuotedValue.replaceAllIn(text, "'<value>'")

  /** The workflow's Left for an audit record that fails validation. It keeps the prefix "audit
    * record is invalid" (the services map it to AUDIT_RECORD_INVALID), names every failed rule by
    * field and rule (at most [[MaxNamedAuditRules]]), and gives the sizes of the record's lists and
    * its abstention reason codes; never a value, an ID, a hash, or a message from a store.
    */
  private[rag] def invalidAuditMessage(r: QueryAuditRecord, es: Vector[ValidationError]): String =
    def size(v: Iterable[?]): String = Option(v).fold("null")(_.size.toString)
    val rules = es.take(MaxNamedAuditRules).map(ruleOf)
    val more = Option.when(es.size > MaxNamedAuditRules)(s"; ${es.size - MaxNamedAuditRules} more")
    val reasons = Option(r.abstentionReasons).fold("null")(_.map(_.toString).mkString(","))
    s"audit record is invalid (${es.size} rules): ${rules.mkString("; ")}${more.getOrElse("")} " +
      s"[sizes: evidenceIds ${size(r.evidenceIds)}, llmFailures ${size(r.llmFailures)}, " +
      s"llmCalls ${size(r.llmCalls)}, tokenCounts ${size(r.tokenCounts)}; " +
      s"abstentionReasons $reasons]"

  /** Recorded as the synthesis model of the deterministic dry-run draft. */
  val NoModel: String = "none-deterministic"

  /** The `schemaVersions` key under which a run records the audit version it wrote. */
  val QueryAuditKey: String = "QueryAudit"

  /** Record schemas and pipeline rule versions recorded with every query. `QueryAudit` here is the
    * untraced version; a traced run replaces it with query-audit-v5
    * ([[QueryAuditRecord.schemaVersionFor]]).
    */
  val BaseSchemaVersions: Map[String, String] = Map(
    "QueryPlan" -> SchemaVersions.QueryPlan,
    "ResolutionResult" -> SchemaVersions.ResolutionResult,
    "QueryEvidence" -> SchemaVersions.QueryEvidence,
    "QueryEvidenceBundle" -> SchemaVersions.QueryEvidenceBundle,
    "AnswerDraft" -> SchemaVersions.AnswerDraft,
    "AnswerClaim" -> SchemaVersions.AnswerClaim,
    "AnswerResponse" -> SchemaVersions.AnswerResponse,
    QueryAuditKey -> SchemaVersions.QueryAudit,
    "LlmSpendLedger" -> SchemaVersions.LlmSpendLedger,
    "evidenceRender" -> EvidenceRenderer.Version,
    "truncation" -> EvidenceBuilderAgent.TruncationPolicyVersion,
    "secondaryOrdering" -> SecondaryOrdering.Version,
    "orderingClaims" -> OrderingClaims.Version,
    "factTokens" -> FactTokens.Version,
    "claimVerifier" -> ClaimVerificationAgent.Version,
    "promptLeakGuard" -> PromptLeakGuard.Version,
    "answerAssembly" -> AnswerAssembler.Version
  )
