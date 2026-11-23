package scholarchain.core.runtime

import java.time.Instant

import scala.util.Try

import upickle.default.ReadWriter

import scholarchain.core.ids.{IdFormats, StableHash, TextHash}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** LLM tokens of one workflow stage, from the provider-reported usage. */
@upickle.implicits.allowUnknownKeys(false)
final case class StageTokens(stage: String, calls: Int, inputTokens: Long, outputTokens: Long)
    derives ReadWriter

/** Claim counts by verifier status. */
@upickle.implicits.allowUnknownKeys(false)
final case class VerificationCounts(
    verified: Int,
    partiallySupported: Int,
    unsupported: Int,
    conflicting: Int
) derives ReadWriter:
  def total: Int = verified + partiallySupported + unsupported + conflicting

/** The request context a workflow run carries besides its request (Phase 10 Session B repair 02,
  * ruling R1). Not a wire record: it is an in-process value the caller (a service route, the job
  * worker, or the CLI) passes into the workflow, which copies `traceId` onto every audit record it
  * writes ([[QueryAuditRecord.planned]], [[QueryAuditRecord.unplanned]], or
  * [[QueryAuditRecord.withTraceId]]).
  *
  * @param traceId
  *   the request's trace ID ([[WorkflowContext.TraceIdForm]]): the W3C `traceparent` trace-id, the
  *   `X-Request-Id` header, or the one the service generated (`scholarchain.core.api.TraceIds`).
  *   None for a run with no request trace (the Phase 9 CLI and batch runs).
  */
final case class WorkflowContext(traceId: Option[String])

object WorkflowContext:
  /** The trace ID form: 1 to 128 letters, digits, `.`, `_`, `:`, `-`, starting with a letter or
    * digit. `scholarchain.core.api.TraceIds.Form` is this same pattern.
    */
  val TraceIdForm: scala.util.matching.Regex = "[A-Za-z0-9][A-Za-z0-9._:\\-]{0,127}".r

  /** A run with no request trace. */
  val untraced: WorkflowContext = WorkflowContext(None)

  /** The context of a request with trace ID `traceId`; Left (value-free message) when the ID does
    * not have [[TraceIdForm]].
    */
  def traced(traceId: String): Either[String, WorkflowContext] =
    if traceId != null && TraceIdForm.matches(traceId) then Right(WorkflowContext(Some(traceId)))
    else Left("traceId must be 1 to 128 letters, digits, '.', '_', ':', '-'")

  def validate(c: WorkflowContext): Vector[ValidationError] =
    if c == null || c.traceId == null then Vector(BlankField("WorkflowContext.traceId"))
    else
      c.traceId
        .filterNot(TraceIdForm.matches)
        .map(_ => InvalidField("traceId", "must be a trace ID"))
        .toVector

/** The audit record of one query (query-audit-v4 or query-audit-v5). Holds no user text and no
  * hidden model reasoning: hashes of the request and of the raw question, the validated plan when
  * there is one, IDs, versions, counts, latencies, the redacted failures of provider requests, the
  * stop reason and redacted parser rejection reason of LLM requests, and the answer hash. Every
  * query that returns an AnswerResponse gets one, including an abstention before or during
  * planning.
  *
  * Two shapes (build them with [[QueryAuditRecord.planned]] and [[QueryAuditRecord.unplanned]]):
  *   - planned: `queryPlan` is Some, everything else as in query-audit-v1 (whose field was `plan`);
  *   - unplanned (the planner produced no plan): `queryPlan` is None, the query abstained with at
  *     least one reason, every reason is one of [[QueryAuditRecord.PlanningAbstentionReasons]], no
  *     researcher, bundle, or evidence is named, every verification count is 0, the planner stage
  *     latency is recorded under [[QueryAuditRecord.PlannerStage]], and if a planner call was sent
  *     (a `planner` token-count entry with `calls` > 0) the planner prompt version, model version
  *     (key `planner` in `promptVersions` and `modelVersions`) and plan output schema version (key
  *     `PlanProposal` in `schemaVersions`) are recorded and are not [[QueryAuditRecord.NotUsed]].
  *
  * Both shapes carry `llmFailures`: at most [[QueryAuditRecord.MaxLlmFailures]] valid
  * [[LlmCallFailure]] entries, and at least one whenever `abstentionReasons` holds
  * LLM_PROVIDER_ERROR (an abstention on a provider error names the failure it abstained on). Both
  * shapes carry `llmCalls`: at most [[QueryAuditRecord.MaxLlmCalls]] valid [[LlmCallOutcome]]
  * entries.
  *
  * query-audit-v1 (plan required, no request or question hash), query-audit-v2 (no `llmFailures`),
  * and query-audit-v3 (no `llmCalls`) are retired and rejected.
  *
  * Two current versions (Phase 10 Session B repair 02, ruling R1, backward compatible):
  *   - query-audit-v4 ([[SchemaVersions.QueryAudit]]): an audit without a request trace. Its wire
  *     form is unchanged and has no `traceId` key; `traceId` is None. Every existing v4 record
  *     still decodes and re-encodes byte for byte.
  *   - query-audit-v5 ([[SchemaVersions.QueryAuditTraced]]): query-audit-v4 plus a required,
  *     non-null `traceId` key ([[WorkflowContext.TraceIdForm]]).
  *
  * The version follows from `traceId` alone ([[QueryAuditRecord.schemaVersionFor]]): the factories
  * pick it, and validation rejects a v4 record with a trace ID or a v5 record without one.
  *
  * @param requestHash
  *   [[QueryRequestHash]] of the request as received (never the request itself).
  * @param questionHash
  *   [[QuestionHash]] of the raw question text, when the request had one. The question text itself
  *   is never stored in the audit.
  * @param queryPlan
  *   the validated plan; None when the planner produced none (abstention before or during
  *   planning). JSON key `queryPlan` (null when None).
  * @param resolvedResearcherIds
  *   researcher IDs the names resolved to (RESOLVED only), plus structured IDs.
  * @param evidenceIds
  *   every evidence ID of the bundle (both sections).
  * @param metricVersions
  *   metric version by name (for example `graphPolicyVersion` -> `graph-v1`).
  * @param promptVersions
  *   prompt version by stage (for example `planner` -> `planner-v1`).
  * @param schemaVersions
  *   schema version by record (for example `AnswerDraft` -> `answer-draft-v1`).
  * @param modelVersions
  *   model ID or version by role (for example `llm` -> the LLM model ID, `embedding` -> the
  *   embedding model version).
  * @param stageLatenciesMs
  *   wall time by stage, in milliseconds (measurements).
  * @param llmFailures
  *   the provider requests of this query that got no usable response (TRANSIENT_FAILURE or
  *   PERMANENT_FAILURE), in the order they were sent, each with its redacted [[LlmFailureDetail]]
  *   as on the ledger line; at most [[QueryAuditRecord.MaxLlmFailures]]; empty when none failed.
  *   Required (non-empty) when `abstentionReasons` holds LLM_PROVIDER_ERROR.
  * @param llmCalls
  *   (query-audit-v4, Phase 9 repair 05) the LLM requests of this query with their status, the
  *   provider's stop reason, and the redacted parser rejection reason, where available, in the
  *   order they were sent, as on their ledger lines; at most [[QueryAuditRecord.MaxLlmCalls]];
  *   empty when none is recorded. Each entry follows the [[LlmCallOutcome]] rules.
  * @param answerHash
  *   [[QueryAuditRecord.answerHash]] of the AnswerResponse.
  * @param recordedAt
  *   ISO-8601 instant; a measurement, never an input of any ID.
  * @param traceId
  *   (query-audit-v5, Phase 10 Session B repair 02) the trace ID of the request that ran the query,
  *   the same value the service returned in its `X-Trace-Id` header and error bodies; None (no key
  *   on the wire, query-audit-v4) for a run with no request trace.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryAuditRecord(
    schemaVersion: String,
    queryId: String,
    requestHash: String,
    questionHash: Option[String],
    queryPlan: Option[QueryPlan],
    resolvedResearcherIds: Vector[String],
    evidenceBundleId: Option[String],
    evidenceIds: Vector[String],
    metricVersions: Map[String, String],
    graphRunId: String,
    promptVersions: Map[String, String],
    schemaVersions: Map[String, String],
    modelVersions: Map[String, String],
    tokenCounts: Vector[StageTokens],
    stageLatenciesMs: Map[String, Long],
    verificationCounts: VerificationCounts,
    abstained: Boolean,
    abstentionReasons: Vector[AbstentionReason],
    llmFailures: Vector[LlmCallFailure],
    llmCalls: Vector[LlmCallOutcome],
    answerHash: String,
    recordedAt: String,
    traceId: Option[String]
):
  /** True for the planned shape (a validated plan exists). */
  def isPlanned: Boolean = queryPlan.isDefined

  /** This record with trace ID `traceId` and the matching schema version
    * ([[QueryAuditRecord.schemaVersionFor]]); every other field unchanged.
    */
  def withTraceId(traceId: Option[String]): QueryAuditRecord =
    copy(schemaVersion = QueryAuditRecord.schemaVersionFor(traceId), traceId = traceId)

  /** Transitional accessor for callers written against query-audit-v1, where the plan was required.
    * Throws NoSuchElementException on an unplanned audit; use [[queryPlan]] instead. Remove it once
    * no caller remains.
    */
  def plan: QueryPlan =
    queryPlan.getOrElse(
      throw java.util.NoSuchElementException(s"query audit $queryId is unplanned: it has no plan")
    )

object QueryAuditRecord:
  /** The JSON key of the trace ID (present exactly in query-audit-v5). */
  val TraceIdKey: String = "traceId"

  /** The versions a reader accepts: query-audit-v4 (no trace) and query-audit-v5 (traced). */
  val SupportedVersions: Set[String] =
    Set(SchemaVersions.QueryAudit, SchemaVersions.QueryAuditTraced)

  /** The schema version of an audit with trace ID `traceId`: query-audit-v5 with one,
    * query-audit-v4 without.
    */
  def schemaVersionFor(traceId: Option[String]): String =
    if traceId != null && traceId.isDefined then SchemaVersions.QueryAuditTraced
    else SchemaVersions.QueryAudit

  private val fieldsRw: ReadWriter[QueryAuditRecord] = upickle.default.macroRW

  /** The wire codec: the derived field codec, except that the `traceId` key exists only in a
    * query-audit-v5 object. Writing any other version omits it; reading an object that is not
    * query-audit-v5 and has no `traceId` key reads it as None. A v4 object that does carry the key
    * re-encodes without it, so `Wire.decode` rejects it as not canonical; a v5 object without the
    * key fails to read.
    */
  given ReadWriter[QueryAuditRecord] =
    upickle.default
      .readwriter[ujson.Value]
      .bimap[QueryAuditRecord](
        r =>
          upickle.default.writeJs(r)(using fieldsRw) match
            case o: ujson.Obj if r.schemaVersion != SchemaVersions.QueryAuditTraced =>
              ujson.Obj.from(o.value.toSeq.filterNot(_._1 == TraceIdKey))
            case other => other
        ,
        {
          case o: ujson.Obj
              if !o.value.contains(TraceIdKey) &&
                !o.value
                  .get("schemaVersion")
                  .contains(ujson.Str(SchemaVersions.QueryAuditTraced)) =>
            upickle.default.read[QueryAuditRecord](
              ujson.Obj.from(o.value.toSeq :+ (TraceIdKey -> ujson.Null))
            )(using fieldsRw)
          case other => upickle.default.read[QueryAuditRecord](other)(using fieldsRw)
        }
      )

  given WireContract[QueryAuditRecord] =
    WireContract("QueryAuditRecord", SchemaVersions.QueryAudit, false, validate)

  /** Stage and map-key names: a letter, then letters, digits, `_`, `.`, `-`. */
  val NameForm: scala.util.matching.Regex = "[A-Za-z][A-Za-z0-9_.\\-]{0,63}".r

  /** The planner's key in `promptVersions`, `modelVersions`, `tokenCounts` (stage), and
    * `stageLatenciesMs`.
    */
  val PlannerStage: String = "planner"

  /** The key of the planner's output schema version in `schemaVersions`. */
  val PlannerSchemaKey: String = "PlanProposal"

  /** Recorded as the version of a stage that did not run. */
  val NotUsed: String = "not-used"

  /** The abstention reasons an unplanned audit may carry: the ones that can stop a query before or
    * during planning.
    */
  val PlanningAbstentionReasons: Set[AbstentionReason] = Set(
    AbstentionReason.WINDOW_NOT_MATERIALIZED,
    AbstentionReason.PLAN_INVALID,
    AbstentionReason.INVALID_LLM_OUTPUT,
    AbstentionReason.LLM_CAP_REACHED,
    AbstentionReason.UNSUPPORTED_CONSTRAINT,
    AbstentionReason.LLM_PROVIDER_ERROR
  )

  /** Most entries `llmFailures` may hold (a query sends at most a few requests per stage). */
  val MaxLlmFailures: Int = 8

  /** Most entries `llmCalls` may hold: 16, above the largest configurable `llm.maxCallsPerQuery`
    * (10), so every sent request and a few refused ones fit.
    */
  val MaxLlmCalls: Int = 16

  /** `sha256:<hex>` of the AnswerResponse's uPickle JSON (the canonical wire form). */
  def answerHash(response: AnswerResponse): String =
    TextHash.of(upickle.default.write(response))

  /** The audit of a query that has a validated plan (planned shape; query-audit-v5 with a trace ID,
    * query-audit-v4 without).
    *
    * @param llmFailures
    *   the query's failed provider requests (see the class documentation); the trailing default
    *   keeps callers written before query-audit-v3 compiling, and such callers record none.
    * @param llmCalls
    *   the query's LLM requests with stop reason and rejection reason (see the class
    *   documentation); the trailing default keeps callers written before query-audit-v4 compiling,
    *   and such callers record none.
    * @param traceId
    *   the request's trace ID (`WorkflowContext.traceId`); the trailing default keeps callers
    *   written before query-audit-v5 compiling, and such callers write an untraced v4 record.
    */
  def planned(
      queryId: String,
      requestHash: String,
      questionHash: Option[String],
      plan: QueryPlan,
      resolvedResearcherIds: Vector[String],
      evidenceBundleId: Option[String],
      evidenceIds: Vector[String],
      metricVersions: Map[String, String],
      graphRunId: String,
      promptVersions: Map[String, String],
      schemaVersions: Map[String, String],
      modelVersions: Map[String, String],
      tokenCounts: Vector[StageTokens],
      stageLatenciesMs: Map[String, Long],
      verificationCounts: VerificationCounts,
      abstained: Boolean,
      abstentionReasons: Vector[AbstentionReason],
      answerHash: String,
      recordedAt: String,
      llmFailures: Vector[LlmCallFailure] = Vector.empty,
      llmCalls: Vector[LlmCallOutcome] = Vector.empty,
      traceId: Option[String] = None
  ): QueryAuditRecord =
    new QueryAuditRecord(
      schemaVersionFor(traceId),
      queryId,
      requestHash,
      questionHash,
      Some(plan),
      resolvedResearcherIds,
      evidenceBundleId,
      evidenceIds,
      metricVersions,
      graphRunId,
      promptVersions,
      schemaVersions,
      modelVersions,
      tokenCounts,
      stageLatenciesMs,
      verificationCounts,
      abstained,
      abstentionReasons,
      llmFailures,
      llmCalls,
      answerHash,
      recordedAt,
      traceId
    )

  /** The audit of a query whose planner produced no plan (unplanned shape; query-audit-v5 with a
    * trace ID, query-audit-v4 without): an abstention before or during planning. No researcher,
    * bundle, or evidence is named, the verification counts are 0, and `abstained` is true.
    *
    * @param graphRunId
    *   the graph run the workflow serves (its windows are what the request was planned against).
    * @param promptVersions
    *   must hold [[PlannerStage]] (the planner prompt version, or [[NotUsed]] when no call was
    *   made).
    * @param tokenCounts
    *   the planner's provider-reported usage under stage [[PlannerStage]] when a call was made.
    * @param stageLatenciesMs
    *   must hold [[PlannerStage]].
    * @param llmFailures
    *   the query's failed provider requests; required (non-empty) when `abstentionReasons` holds
    *   LLM_PROVIDER_ERROR. The trailing default keeps callers written before query-audit-v3
    *   compiling.
    * @param llmCalls
    *   the query's LLM requests with stop reason and rejection reason; the trailing default keeps
    *   callers written before query-audit-v4 compiling.
    * @param traceId
    *   the request's trace ID (`WorkflowContext.traceId`); the trailing default keeps callers
    *   written before query-audit-v5 compiling, and such callers write an untraced v4 record.
    */
  def unplanned(
      queryId: String,
      requestHash: String,
      questionHash: Option[String],
      metricVersions: Map[String, String],
      graphRunId: String,
      promptVersions: Map[String, String],
      schemaVersions: Map[String, String],
      modelVersions: Map[String, String],
      tokenCounts: Vector[StageTokens],
      stageLatenciesMs: Map[String, Long],
      abstentionReasons: Vector[AbstentionReason],
      answerHash: String,
      recordedAt: String,
      llmFailures: Vector[LlmCallFailure] = Vector.empty,
      llmCalls: Vector[LlmCallOutcome] = Vector.empty,
      traceId: Option[String] = None
  ): QueryAuditRecord =
    new QueryAuditRecord(
      schemaVersionFor(traceId),
      queryId,
      requestHash,
      questionHash,
      None,
      Vector.empty,
      None,
      Vector.empty,
      metricVersions,
      graphRunId,
      promptVersions,
      schemaVersions,
      modelVersions,
      tokenCounts,
      stageLatenciesMs,
      VerificationCounts(0, 0, 0, 0),
      true,
      abstentionReasons,
      llmFailures,
      llmCalls,
      answerHash,
      recordedAt,
      traceId
    )

  /** Transitional construction path with the query-audit-v1 parameter list (plan required, no
    * request or question hash), kept only so callers written against query-audit-v1 keep compiling
    * until they move to [[planned]] / [[unplanned]]. It builds a current-version (query-audit-v4)
    * record whose `requestHash` is [[QueryRequestHash]] of the plan's wire JSON (the plan stands in
    * for a request the caller did not supply), whose `questionHash` is None, and whose
    * `llmFailures` and `llmCalls` are empty. New code must not use it: it cannot record the real
    * request, the question, or any provider failure (so a record built with LLM_PROVIDER_ERROR
    * among its reasons fails validation). Remove it once no caller remains.
    *
    * DEPRECATED (Phase 10 step 1, D76): no main code calls it. Its last caller outside core is
    * `modules/storage/src/test/scala/scholarchain/storage/QueryAuditStoreSuite.scala`
    * (`AuditFixtures.auditOf`), owned by `storage-engineer`; it is removed after that test moves to
    * [[planned]] / [[unplanned]].
    */
  @deprecated("use QueryAuditRecord.planned or QueryAuditRecord.unplanned", "query-audit-v4")
  def apply(
      schemaVersion: String,
      queryId: String,
      plan: QueryPlan,
      resolvedResearcherIds: Vector[String],
      evidenceBundleId: Option[String],
      evidenceIds: Vector[String],
      metricVersions: Map[String, String],
      graphRunId: String,
      promptVersions: Map[String, String],
      schemaVersions: Map[String, String],
      modelVersions: Map[String, String],
      tokenCounts: Vector[StageTokens],
      stageLatenciesMs: Map[String, Long],
      verificationCounts: VerificationCounts,
      abstained: Boolean,
      abstentionReasons: Vector[AbstentionReason],
      answerHash: String,
      recordedAt: String
  ): QueryAuditRecord =
    new QueryAuditRecord(
      schemaVersion,
      queryId,
      if plan == null then "" else QueryRequestHash.of(upickle.default.writeJs(plan)),
      None,
      Option(plan),
      resolvedResearcherIds,
      evidenceBundleId,
      evidenceIds,
      metricVersions,
      graphRunId,
      promptVersions,
      schemaVersions,
      modelVersions,
      tokenCounts,
      stageLatenciesMs,
      verificationCounts,
      abstained,
      abstentionReasons,
      Vector.empty,
      Vector.empty,
      answerHash,
      recordedAt,
      None
    )

  def validate(r: QueryAuditRecord): Vector[ValidationError] =
    val c = Checks("QueryAuditRecord")
    c.schema(r.schemaVersion, SchemaVersions.QueryAudit)
    if r.traceId == null then c.add(BlankField("traceId"))
    else
      r.traceId.foreach(c.matches("traceId", _, "trace ID", WorkflowContext.TraceIdForm))
      if r.schemaVersion == SchemaVersions.QueryAuditTraced then
        c.require(r.traceId.isDefined, "traceId", "a query-audit-v5 record carries a trace ID")
      else if r.schemaVersion == SchemaVersions.QueryAudit then
        c.require(
          r.traceId.isEmpty,
          "traceId",
          "a query-audit-v4 record carries no trace ID (a traced audit is query-audit-v5)"
        )
    c.token("queryId", r.queryId)
    c.matches("requestHash", r.requestHash, "sha256 hash", IdFormats.TextHashForm)
    c.matches("graphRunId", r.graphRunId, "run ID", IdFormats.RunIdForm)
    c.matches("answerHash", r.answerHash, "sha256 hash", IdFormats.TextHashForm)
    if Option(r.recordedAt).flatMap(s => Try(Instant.parse(s)).toOption).isEmpty then
      c.add(InvalidField("recordedAt", "must be an ISO-8601 instant"))
    if r.resolvedResearcherIds == null || r.evidenceIds == null || r.evidenceBundleId == null ||
      r.metricVersions == null || r.promptVersions == null || r.schemaVersions == null ||
      r.modelVersions == null || r.tokenCounts == null || r.stageLatenciesMs == null ||
      r.verificationCounts == null || r.abstentionReasons == null || r.queryPlan == null ||
      r.questionHash == null || r.queryPlan.contains(null) || r.llmFailures == null ||
      r.llmCalls == null
    then
      c.add(BlankField("a collection or optional field is JVM null"))
      return c.result
    r.questionHash.foreach(c.matches("questionHash", _, "sha256 hash", IdFormats.TextHashForm))
    r.queryPlan match
      case Some(p) =>
        QueryPlan.validate(p).foreach(e => c.add(InvalidField("queryPlan", e.message)))
        c.require(p.queryId == r.queryId, "queryPlan.queryId", "must be the audit's queryId")
      case None => unplannedChecks(r, c)
    r.resolvedResearcherIds.foreach(c.researcherId("resolvedResearcherIds", _))
    r.evidenceIds.foreach(c.matches("evidenceIds", _, "evidence ID", IdFormats.EvidenceIdForm))
    c.require(r.evidenceIds.distinct.size == r.evidenceIds.size, "evidenceIds", "must be distinct")
    r.evidenceBundleId.foreach(
      c.matches("evidenceBundleId", _, "evidence bundle ID", IdFormats.EvidenceBundleIdForm)
    )
    Vector(
      "metricVersions" -> r.metricVersions,
      "promptVersions" -> r.promptVersions,
      "schemaVersions" -> r.schemaVersions,
      "modelVersions" -> r.modelVersions
    ).foreach { (name, m) =>
      m.foreach { (k, v) =>
        c.require(k != null && NameForm.matches(k), name, s"key '$k' is malformed")
        c.require(v != null && v.trim.nonEmpty, s"$name.$k", "must not be blank")
      }
    }
    r.tokenCounts.zipWithIndex.foreach { (t, i) =>
      if t == null then c.add(BlankField(s"tokenCounts[$i]"))
      else
        c.require(
          t.stage != null && NameForm.matches(t.stage),
          s"tokenCounts[$i].stage",
          "malformed"
        )
        c.require(
          t.calls >= 0 && t.inputTokens >= 0 && t.outputTokens >= 0,
          s"tokenCounts[$i]",
          "counts must be >= 0"
        )
    }
    val stages = r.tokenCounts.filter(_ != null).map(_.stage)
    c.require(stages.distinct.size == stages.size, "tokenCounts", "stages must be distinct")
    r.stageLatenciesMs.foreach { (k, v) =>
      c.require(k != null && NameForm.matches(k), "stageLatenciesMs", s"key '$k' is malformed")
      c.require(v >= 0, s"stageLatenciesMs.$k", "must be >= 0")
    }
    val v = r.verificationCounts
    c.require(
      v.verified >= 0 && v.partiallySupported >= 0 && v.unsupported >= 0 && v.conflicting >= 0,
      "verificationCounts",
      "counts must be >= 0"
    )
    c.require(
      !r.abstained || r.abstentionReasons.nonEmpty,
      "abstentionReasons",
      "an abstaining query lists its reasons"
    )
    c.require(
      r.llmFailures.size <= MaxLlmFailures,
      "llmFailures",
      s"must hold at most $MaxLlmFailures entries"
    )
    r.llmFailures.zipWithIndex.foreach { (f, i) =>
      if f == null then c.add(BlankField(s"llmFailures[$i]"))
      else
        LlmCallFailure.validate(f).foreach(e => c.add(InvalidField(s"llmFailures[$i]", e.message)))
    }
    c.require(
      !r.abstentionReasons.contains(AbstentionReason.LLM_PROVIDER_ERROR) || r.llmFailures.nonEmpty,
      "llmFailures",
      "an abstention on LLM_PROVIDER_ERROR names at least one failed provider request"
    )
    c.require(
      r.llmCalls.size <= MaxLlmCalls,
      "llmCalls",
      s"must hold at most $MaxLlmCalls entries"
    )
    r.llmCalls.zipWithIndex.foreach { (o, i) =>
      if o == null then c.add(BlankField(s"llmCalls[$i]"))
      else LlmCallOutcome.validate(o).foreach(e => c.add(InvalidField(s"llmCalls[$i]", e.message)))
    }
    c.result

  /** The unplanned shape's rules (plan None): see the class documentation. */
  private def unplannedChecks(r: QueryAuditRecord, c: Checks): Unit =
    c.require(r.abstained, "abstained", "an unplanned audit (no plan) must be an abstention")
    c.require(
      r.abstentionReasons.nonEmpty && r.abstentionReasons.forall(
        PlanningAbstentionReasons.contains
      ),
      "abstentionReasons",
      "an unplanned audit lists only planning abstention reasons (" +
        PlanningAbstentionReasons.map(_.toString).toVector.sorted.mkString(", ") + ")"
    )
    c.require(
      r.resolvedResearcherIds.isEmpty,
      "resolvedResearcherIds",
      "an unplanned audit resolves no researcher"
    )
    c.require(
      r.evidenceBundleId.isEmpty && r.evidenceIds.isEmpty,
      "evidenceIds",
      "an unplanned audit names no bundle and no evidence"
    )
    c.require(
      r.verificationCounts.total == 0,
      "verificationCounts",
      "an unplanned audit verified no claim"
    )
    c.require(
      r.stageLatenciesMs.contains(PlannerStage),
      "stageLatenciesMs",
      s"an unplanned audit records the '$PlannerStage' latency"
    )
    val plannerCalls =
      r.tokenCounts.filter(t => t != null && t.stage == PlannerStage).map(_.calls.toLong).sum
    if plannerCalls > 0 then
      Vector(
        "promptVersions" -> r.promptVersions.get(PlannerStage),
        "modelVersions" -> r.modelVersions.get(PlannerStage),
        "schemaVersions" -> r.schemaVersions.get(PlannerSchemaKey)
      ).foreach { (name, v) =>
        c.require(
          v.exists(x => x != null && x != NotUsed),
          name,
          "a planner call was made, so its version must be recorded"
        )
      }

/** The audit's request hash: `sha256:` + `StableHash.hash("scholarchain:query-request",
  * Seq(canonical JSON of the request))`. The canonical JSON is
  * [[scholarchain.core.storage.QueryAuditContract.canonicalJson]]: compact, object keys sorted at
  * every depth, non-ASCII characters written as themselves. The request is the structured request
  * as received (the query-requests-v1 entry or the `/v1/query` body), question included. Use only
  * strings, integers of magnitude at most 2^53, booleans, null, arrays, and objects, so every JSON
  * implementation writes the same canonical bytes. Deterministic and timestamp-independent.
  */
object QueryRequestHash:
  val Tag: String = "scholarchain:query-request"

  def of(request: ujson.Value): String =
    // Rendering a ujson value cannot fail, so canonicalisation of its rendering cannot either.
    val canonical = scholarchain.core.storage.QueryAuditContract
      .canonicalJson(ujson.write(request))
      .fold(m => throw IllegalStateException(m), identity)
    "sha256:" + StableHash.hash(Tag, Seq(canonical))

  /** The request hash of a JSON text; Left when the text is not JSON. */
  def ofJson(json: String): Either[String, String] =
    scholarchain.core.storage.QueryAuditContract
      .canonicalJson(json)
      .map(canonical => "sha256:" + StableHash.hash(Tag, Seq(canonical)))

/** The audit's raw-question hash: `sha256:` + `StableHash.hash("scholarchain:query-question",
  * Seq(question))`, over the exact question text (no trimming, case folding, or Unicode
  * normalization). The question itself is never stored in the audit.
  */
object QuestionHash:
  val Tag: String = "scholarchain:query-question"

  def of(question: String): String = "sha256:" + StableHash.hash(Tag, Seq(question))
