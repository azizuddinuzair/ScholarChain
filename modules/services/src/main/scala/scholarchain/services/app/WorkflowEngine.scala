package scholarchain.services.app

import scala.util.control.NonFatal

import scholarchain.core.api.{ApiErrorCode, ApiProblem, QueryRequest, TraceIds}
import scholarchain.core.runtime.AnswerResponse
import scholarchain.rag.runtime.llm.GuardedLlm
import scholarchain.rag.runtime.plan.{AnalysisShape, RequestConstraints, StructuredRequest}
import scholarchain.rag.runtime.workflow.QueryWorkflow
import scholarchain.services.http.{JsonLog, ServiceMetrics}
import scholarchain.services.resilience.{CircuitBreaker, LlmBudget}

/** The Phase 9 query workflows a service runs: `live` with the guarded LLM (None when no LLM
  * provider is configured), `dry` without any LLM (structured plans and the deterministic draft).
  * Both share the graph, vector, and audit ports.
  */
final case class WorkflowSet(
    live: Option[QueryWorkflow],
    dry: QueryWorkflow,
    llm: Option[GuardedLlm]
)

/** Runs one API query through the Phase 9 QueryWorkflow entry point. It holds no retrieval,
  * planning, synthesis, or verification logic: it maps the REST request onto the workflow's
  * structured request, checks admission (circuit breakers and the LLM budget) before the workflow
  * starts, and maps the outcome onto the typed error model.
  */
final class WorkflowEngine(
    workflows: WorkflowSet,
    graphBreaker: CircuitBreaker,
    llmBreaker: CircuitBreaker,
    budget: Option[LlmBudget],
    metrics: ServiceMetrics,
    log: JsonLog
):
  def llm: Option[GuardedLlm] = workflows.llm

  /** A problem when the query must not start: the graph breaker is open; or the request needs the
    * LLM and none is configured (422), its breaker is open (503), or the budget is used (429).
    */
  def admit(r: QueryRequest): Option[ApiProblem] =
    if graphBreaker.isOpen then
      Some(ApiProblem(ApiErrorCode.CIRCUIT_OPEN, "the graph circuit is open; retry later"))
    else if r.dryRun then None
    else if workflows.live.isEmpty then
      Some(
        ApiProblem(
          ApiErrorCode.UNSUPPORTED_RETRIEVAL_MODE,
          "LLM synthesis is not enabled in this deployment; send a dryRun request"
        )
      )
    else if llmBreaker.isOpen then
      Some(ApiProblem(ApiErrorCode.CIRCUIT_OPEN, "the LLM circuit is open; retry later"))
    else budget.flatMap(_.check())

  /** Runs the workflow for `queryId` under the request's trace ID: the workflow writes `traceId` on
    * every audit record it creates (query-audit-v5), so the explain record and the audit trail show
    * the trace ID of the response header (Phase 10 Session B repair 02, ruling R1). Left only for
    * the workflow's Left (typed by [[WorkflowFailure.classify]]: a store that failed is 502
    * DOWNSTREAM_FAILURE, retryable; a record the store refused, a conflicting or differing stored
    * record, or an assembly failure is 500 INTERNAL; the cause category is logged as
    * `workflow-failed`, never its text, except the value-free detail of AUDIT_RECORD_INVALID,
    * [[WorkflowFailure.logDetail]]), a trace ID that is not a valid workflow trace ID (500; the
    * HTTP layer and the job-message contract only produce valid ones), or an unexpected exception
    * (500). Every abstention is a Right answer with its reason codes; a failed retrieval stage is
    * also counted (`workflow.stageFailures`) and named on the `workflow` log line.
    */
  def run(queryId: String, r: QueryRequest, traceId: String): Either[ApiProblem, AnswerResponse] =
    val wf = if r.dryRun then Some(workflows.dry) else workflows.live
    (wf, TraceIds.context(traceId)) match
      case (None, _) =>
        Left(
          ApiProblem(
            ApiErrorCode.UNSUPPORTED_RETRIEVAL_MODE,
            "LLM synthesis is not enabled in this deployment; send a dryRun request"
          )
        )
      case (_, Left(_)) =>
        metrics.increment("workflow.failures")
        log.error(traceId, "workflow-trace-invalid", "queryId" -> queryId)
        Left(ApiProblem(ApiErrorCode.INTERNAL, "the request's trace ID cannot reach the workflow"))
      case (Some(w), Right(context)) =>
        val t0 = System.nanoTime()
        try
          w.answer(WorkflowEngine.toStructured(queryId, r), context) match
            case Left(cause) =>
              val f = WorkflowFailure.classify(cause)
              metrics.increment("workflow.failures")
              metrics.increment(s"workflow.failures.${f.category}")
              log.warn(
                traceId,
                "workflow-failed",
                WorkflowFailure.logFields(
                  queryId,
                  f,
                  cause,
                  (System.nanoTime() - t0) / 1000000L
                )*
              )
              Left(f.problem)
            case Right(result) =>
              val a = result.response
              metrics.recordAnswer(a)
              result.stageFailure.foreach(_ => metrics.increment("workflow.stageFailures"))
              val stage: Seq[(String, ujson.Value)] = result.stageFailure.toSeq.flatMap(s =>
                Seq(
                  "failedStage" -> ujson.Str(s.stage),
                  "stageErrorClass" -> ujson.Str(s.errorClass),
                  "stageRetryable" -> ujson.Bool(s.retryable)
                )
              )
              log.info(
                traceId,
                "workflow",
                (Seq[(String, ujson.Value)](
                  "queryId" -> queryId,
                  "dryRun" -> r.dryRun,
                  "abstained" -> a.abstained,
                  "abstentionReasons" -> ujson.Arr.from(
                    a.abstentionReasons.map(x => ujson.Str(x.toString))
                  ),
                  "verifiedClaims" -> a.verifiedClaims.size.toDouble,
                  "labelledClaims" -> a.labelledClaims.size.toDouble,
                  "removedClaims" -> a.removedClaims.size.toDouble,
                  "latencyMs" -> ((System.nanoTime() - t0) / 1000000L).toDouble
                ) ++ stage)*
              )
              Right(a)
        catch
          case NonFatal(e) =>
            metrics.increment("workflow.failures")
            log.error(
              traceId,
              "workflow-exception",
              "queryId" -> queryId,
              "exception" -> e.getClass.getSimpleName
            )
            Left(ApiProblem(ApiErrorCode.INTERNAL, "the query workflow failed unexpectedly"))

object WorkflowEngine:
  /** The workflow's structured request for an API request (field for field; the retrieval limits
    * were checked against the configured ones before, `QueryRequest.checkSupported`).
    */
  def toStructured(queryId: String, r: QueryRequest): StructuredRequest =
    val c = r.constraints
    val a = r.analysis
    val s = r.structured
    StructuredRequest(
      queryId,
      r.question,
      s.operations,
      s.researcherNames,
      s.researcherIds,
      s.windowId,
      s.comparisonWindowIds,
      s.k,
      r.retrieval.maxPathDepth,
      r.retrieval.graphLimit,
      RequestConstraints(c.yearFrom, c.yearTo, c.topics, c.institutions, c.venues),
      AnalysisShape(
        a.rankingMetric,
        a.includeTeamSize,
        a.includeBridgeMetrics,
        a.includeCommunities,
        a.includePaths,
        a.secondaryOrderings
      )
    )

/** Why the Phase 9 workflow returned Left (Phase 14 retrieval repair). The workflow's Left is a
  * free-text message that may hold store messages, so the service keeps only one of these
  * categories: it is logged (`workflow-failed`, field `cause`), counted
  * (`workflow.failures.<category>`), and decides the typed API error. The text itself is never
  * returned, and never logged except the value-free rule and size detail of AUDIT_RECORD_INVALID
  * (`WorkflowFailure.logDetail`, Phase 14 audit fix).
  */
enum WorkflowFailureCategory:
  /** The run's trace context was refused before any stage ran. */
  case CONTEXT_INVALID

  /** The audit record failed its own contract before the write. */
  case AUDIT_RECORD_INVALID

  /** The store refused the audit or bundle item as invalid (a contract failure). */
  case AUDIT_WRITE_REJECTED

  /** A different audit or bundle item is already stored for the query (never overwritten). */
  case AUDIT_WRITE_CONFLICT

  /** The evidence bundle could not be stored (a store call failed), so the audit was not written.
    */
  case AUDIT_BUNDLE_WRITE_FAILED

  /** The audit item write failed at the store. */
  case AUDIT_WRITE_FAILED

  /** The audit write was refused for another reason (audit and bundle disagree). */
  case AUDIT_WRITE_REFUSED

  /** The audit read-back failed at the store. */
  case AUDIT_READBACK_FAILED

  /** The audit read-back found no record right after the write. */
  case AUDIT_READBACK_MISSING

  /** The audit read back differs from the record written. */
  case AUDIT_READBACK_MISMATCH

  /** Any other workflow Left (for example answer assembly). */
  case WORKFLOW_INTERNAL

/** A classified workflow failure: its category and the typed API problem it maps to. */
final case class WorkflowFailure(category: WorkflowFailureCategory, problem: ApiProblem)

object WorkflowFailure:
  import WorkflowFailureCategory.*

  private val Downstream =
    ApiProblem(ApiErrorCode.DOWNSTREAM_FAILURE, "the query workflow failed at a downstream store")

  private val Internal =
    ApiProblem(ApiErrorCode.INTERNAL, "the query workflow could not record or assemble its answer")

  /** The problem of a category: a store call that failed is 502 DOWNSTREAM_FAILURE (retryable);
    * every contract, conflict, or consistency failure is 500 INTERNAL (repeating the same request
    * gives the same failure).
    */
  def problemOf(c: WorkflowFailureCategory): ApiProblem = c match
    case AUDIT_BUNDLE_WRITE_FAILED | AUDIT_WRITE_FAILED | AUDIT_READBACK_FAILED |
        AUDIT_READBACK_MISSING =>
      Downstream
    case CONTEXT_INVALID | AUDIT_RECORD_INVALID | AUDIT_WRITE_REJECTED | AUDIT_WRITE_CONFLICT |
        AUDIT_WRITE_REFUSED | AUDIT_READBACK_MISMATCH | WORKFLOW_INTERNAL =>
      Internal

  /** The category of a workflow Left message, by the fixed prefixes `QueryWorkflow` writes (its
    * audit stage and context check) and the outcome names of the storage write report.
    */
  def categoryOf(message: String): WorkflowFailureCategory =
    val m = Option(message).getOrElse("")
    if m.startsWith("workflow context is invalid") then CONTEXT_INVALID
    else if m.startsWith("audit record is invalid") then AUDIT_RECORD_INVALID
    else if m.startsWith("audit write is incomplete") then
      if m.contains("Rejected(") then AUDIT_WRITE_REJECTED
      else if m.contains("Conflict(") then AUDIT_WRITE_CONFLICT
      else if m.contains("evidence bundle is not complete") then AUDIT_BUNDLE_WRITE_FAILED
      else if m.contains("Failed(") then AUDIT_WRITE_FAILED
      else AUDIT_WRITE_REFUSED
    else if m.startsWith("audit read-back failed") then AUDIT_READBACK_FAILED
    else if m.startsWith("audit read-back found nothing") then AUDIT_READBACK_MISSING
    else if m.startsWith("audit read-back differs") then AUDIT_READBACK_MISMATCH
    else WORKFLOW_INTERNAL

  def classify(message: String): WorkflowFailure =
    val c = categoryOf(message)
    WorkflowFailure(c, problemOf(c))

  /** The workflow Left prefix of [[AUDIT_RECORD_INVALID]]. */
  val AuditRecordInvalidPrefix: String = "audit record is invalid"

  /** Upper bound on the `detail` field of a `workflow-failed` line (a log-safety bound, not a
    * tunable: the rag message names at most `QueryWorkflow.MaxNamedAuditRules` rules plus sizes).
    */
  val MaxDetailChars: Int = 1024

  /** The logged detail of a workflow Left (Phase 14 audit fix, work order step 2: the
    * `workflow-failed` log names the failed rule and the sizes or field names involved, never
    * values). Only [[AUDIT_RECORD_INVALID]] has one: its text after the prefix is value-free by
    * construction (`QueryWorkflow.invalidAuditMessage` names each rule by field and rule, list
    * sizes, and abstention reason codes; never an ID, hash, trace ID, or store message). Every
    * other category's text may hold store messages or values, so it is never logged (None). The
    * detail is stripped of control characters and bounded to [[MaxDetailChars]].
    */
  def logDetail(category: WorkflowFailureCategory, message: String): Option[String] =
    category match
      case AUDIT_RECORD_INVALID =>
        Option(message)
          .filter(_.startsWith(AuditRecordInvalidPrefix))
          .map(_.drop(AuditRecordInvalidPrefix.length).dropWhile(c => c == ':' || c == ' '))
          .map(_.map(c => if Character.isISOControl(c) then ' ' else c).trim)
          .filter(_.nonEmpty)
          .map(d => if d.length > MaxDetailChars then d.take(MaxDetailChars) + "..." else d)
      case _ => None

  /** The fields of one `workflow-failed` log line: queryId, cause category, API error code,
    * latency, and, only where [[logDetail]] gives one, `detail`.
    */
  def logFields(
      queryId: String,
      f: WorkflowFailure,
      message: String,
      latencyMs: Long
  ): Seq[(String, ujson.Value)] =
    Seq[(String, ujson.Value)](
      "queryId" -> queryId,
      "cause" -> f.category.toString,
      "error" -> f.problem.code.toString,
      "latencyMs" -> latencyMs.toDouble
    ) ++ logDetail(f.category, message).map(d => "detail" -> ujson.Str(d)).toSeq
