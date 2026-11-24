package scholarchain.core.api

import upickle.default.ReadWriter

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.Provenance
import scholarchain.core.runtime.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** One evidence item as `GET /v1/evidence/{evidenceId}` returns it (evidence-view-v1): the
  * query-evidence-v1 item with its provenance, source references, and graph template call or text
  * pointer, but with the retrieved text cut to a bounded excerpt. The evidence ID does not depend
  * on the text, so validation still recomputes it from the type, subjects, source version, and
  * content hash.
  *
  * @param textExcerpt
  *   the first characters of the retrieved text (SEMANTIC_CONTEXT only), at most the configured
  *   `api.evidenceExcerptChars`. The full text is identified by `semantic.textKey` and
  *   `semantic.textHash`.
  * @param textTruncated
  *   true when the excerpt is shorter than the retrieved text; false when there is no excerpt.
  * @param evidenceBundleId
  *   the bundle the item was served from, when known.
  * @param provenance
  *   the item's provenance (its `schemaVersion` is query-evidence-v1, the item's record version).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class EvidenceView(
    schemaVersion: String,
    evidenceId: String,
    evidenceType: QueryEvidenceType,
    subjectIds: Vector[String],
    fields: Map[String, String],
    graph: Option[GraphEvidenceRef],
    semantic: Option[SemanticEvidenceRef],
    textExcerpt: Option[String],
    textTruncated: Boolean,
    evidenceBundleId: Option[String],
    provenance: Provenance
) derives ReadWriter

object EvidenceView:
  given WireContract[EvidenceView] =
    WireContract("EvidenceView", SchemaVersions.EvidenceView, true, validate)

  /** The view of `e`, its text cut to `maxExcerptChars` (`api.evidenceExcerptChars`). */
  def of(e: QueryEvidence, evidenceBundleId: Option[String], maxExcerptChars: Int): EvidenceView =
    val excerpt = e.text.map(t => Text.truncate(t, math.max(1, maxExcerptChars)))
    EvidenceView(
      SchemaVersions.EvidenceView,
      e.evidenceId,
      e.evidenceType,
      e.subjectIds,
      e.fields,
      e.graph,
      e.semantic,
      excerpt,
      excerpt.exists(x => e.text.exists(_.length > x.length)),
      evidenceBundleId,
      e.provenance
    )

  def validate(v: EvidenceView): Vector[ValidationError] =
    val c = Checks("EvidenceView")
    c.schema(v.schemaVersion, SchemaVersions.EvidenceView)
    c.matches("evidenceId", v.evidenceId, "evidence ID", IdFormats.EvidenceIdForm)
    if v.evidenceType == null || v.subjectIds == null || v.fields == null || v.graph == null ||
      v.semantic == null || v.textExcerpt == null || v.evidenceBundleId == null
    then
      c.add(BlankField("a field is JVM null"))
      return c.result
    v.evidenceBundleId.foreach(
      c.matches("evidenceBundleId", _, "evidence bundle ID", IdFormats.EvidenceBundleIdForm)
    )
    v.textExcerpt.foreach { t =>
      c.require(
        t.nonEmpty && t.length <= QueryEvidence.MaxTextChars,
        "textExcerpt",
        s"must be 1 to ${QueryEvidence.MaxTextChars} characters"
      )
      c.require(
        v.evidenceType == QueryEvidenceType.SEMANTIC_CONTEXT,
        "textExcerpt",
        "only SEMANTIC_CONTEXT carries text"
      )
    }
    c.require(v.textExcerpt.isDefined || !v.textTruncated, "textTruncated", "needs an excerpt")
    // The item rules are query-evidence-v1's: check them on the item the view shows (without its
    // text, which the evidence ID does not cover).
    val item = QueryEvidence(
      SchemaVersions.QueryEvidence,
      v.evidenceId,
      v.evidenceType,
      v.subjectIds,
      v.fields,
      v.graph,
      v.semantic,
      None,
      v.provenance
    )
    QueryEvidence.validate(item).foreach(c.add)
    c.result

/** The evidence of one query as `GET /v1/queries/{queryId}/evidence` returns it (evidence-list-v1):
  * every item of its bundle (graph section first), each as an [[EvidenceView]]. Empty when the
  * query has no bundle (it abstained before retrieval).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class EvidenceList(
    schemaVersion: String,
    queryId: String,
    evidenceBundleId: Option[String],
    items: Vector[EvidenceView]
) derives ReadWriter

object EvidenceList:
  given WireContract[EvidenceList] =
    WireContract("EvidenceList", SchemaVersions.EvidenceList, false, validate)

  def of(queryId: String, bundle: Option[QueryEvidenceBundle], maxExcerptChars: Int): EvidenceList =
    EvidenceList(
      SchemaVersions.EvidenceList,
      queryId,
      bundle.map(_.bundleId),
      bundle.toVector.flatMap(b =>
        b.allEvidence.map(e => EvidenceView.of(e, Some(b.bundleId), maxExcerptChars))
      )
    )

  def validate(l: EvidenceList): Vector[ValidationError] =
    val c = Checks("EvidenceList")
    c.schema(l.schemaVersion, SchemaVersions.EvidenceList)
    c.matches("queryId", l.queryId, "query ID", ApiIds.Form)
    if l.evidenceBundleId == null || l.items == null then
      c.add(BlankField("evidenceBundleId/items"))
      return c.result
    l.evidenceBundleId.foreach(
      c.matches("evidenceBundleId", _, "evidence bundle ID", IdFormats.EvidenceBundleIdForm)
    )
    c.require(l.evidenceBundleId.isDefined || l.items.isEmpty, "items", "items need a bundle")
    l.items.zipWithIndex.foreach { (v, i) =>
      if v == null then c.add(BlankField(s"items[$i]"))
      else
        EvidenceView.validate(v).foreach(e => c.add(InvalidField(s"items[$i]", e.message)))
        c.require(
          v.evidenceBundleId == l.evidenceBundleId,
          s"items[$i].evidenceBundleId",
          "must be the list's bundle"
        )
    }
    val ids = l.items.filter(_ != null).map(_.evidenceId)
    c.require(ids.distinct.size == ids.size, "items", "duplicate evidenceId")
    c.result

/** How evidence was retrieved: deterministic graph templates, or vector similarity. */
enum RetrievalMode derives ReadWriter:
  case GRAPH, SEMANTIC

/** One workflow stage of a query: its latency and LLM usage. */
@upickle.implicits.allowUnknownKeys(false)
final case class StageView(
    stage: String,
    latencyMs: Option[Long],
    llmCalls: Int,
    inputTokens: Long,
    outputTokens: Long
) derives ReadWriter

/** The verifier's outcome for one claim (no claim text: the answer has it). */
@upickle.implicits.allowUnknownKeys(false)
final case class ClaimOutcome(
    claimId: String,
    claimType: ClaimType,
    status: VerificationStatus,
    evidenceIds: Vector[String],
    findings: Vector[String]
) derives ReadWriter

/** Counters of a query.
  *
  * @param llmCalls
  *   LLM requests sent (provider-reported, all stages).
  * @param llmRetries
  *   requests beyond the first of each stage that sent any (`llmCalls` minus the stages with
  *   calls).
  * @param llmFailures
  *   requests that got no usable response.
  * @param totalLatencyMs
  *   sum of the recorded stage latencies.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ExplainCounters(
    llmCalls: Int,
    llmRetries: Int,
    llmFailures: Int,
    totalLatencyMs: Long
) derives ReadWriter

/** The explain record of a query (explain-view-v2), as `GET /v1/explain/{queryId}` returns it: the
  * normalized plan, retrieval modes, template IDs, indexes, versions, evidence IDs, verification
  * outcomes, stages, counters, and the trace ID. Built only from the audit, the answer, and the
  * bundle ([[ExplainView.of]]). It has no field for prompt text, model reasoning, credentials, or
  * the question text: none can be returned.
  *
  * @param traceId
  *   (explain-view-v2, Phase 10 Session B repair 02) the audit's trace ID: the trace ID of the
  *   request that ran the query, as returned in that request's `X-Trace-Id` header; null when the
  *   audit has none (a query-audit-v4 record). It is not the trace ID of the explain request.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ExplainView(
    schemaVersion: String,
    queryId: String,
    queryPlan: Option[QueryPlan],
    retrievalModes: Vector[RetrievalMode],
    templateIds: Vector[String],
    indexes: Vector[String],
    graphRunId: String,
    evidenceBundleId: Option[String],
    evidenceIds: Vector[String],
    promptVersions: Map[String, String],
    modelVersions: Map[String, String],
    schemaVersions: Map[String, String],
    metricVersions: Map[String, String],
    stages: Vector[StageView],
    verification: VerificationCounts,
    claimOutcomes: Vector[ClaimOutcome],
    abstained: Boolean,
    abstentionReasons: Vector[AbstentionReason],
    counters: ExplainCounters,
    recordedAt: String,
    traceId: Option[String]
) derives ReadWriter

object ExplainView:
  given WireContract[ExplainView] =
    WireContract("ExplainView", SchemaVersions.ExplainView, false, validate)

  /** Longest verifier finding code. */
  val MaxFindingChars: Int = 200

  /** The fixed finding that [[of]] shows in place of a finding that [[findingAcceptable]] refuses
    * (Phase 11 finding P11-F2): the explain view never fails its contract because of finding text.
    */
  val RedactedFinding: String = "FINDING_REDACTED"

  /** A ScholarChain stable ID (or a sha256 text hash) inside free text: `sc:<kind>:` with an
    * optional identity version, then lowercase hex up to 64 digits that ends at a non-token
    * character. Fewer than 64 digits covers an ID the verifier truncated. Kind and version are
    * bounded to 32 characters, so masking never hides a long opaque run.
    */
  private val StableIdInText =
    ("(?:sc:[a-z][a-z0-9\\-]{0,31}:(?:[a-z0-9][a-z0-9.\\-]{0,31}:)?|sha256:)" +
      "[0-9a-f]{1,64}(?![A-Za-z0-9+/=_\\-])").r

  /** True when `f` is an acceptable finding code: not blank, at most [[MaxFindingChars]]
    * characters, no control character, and nothing key-shaped ([[LlmFailureDetail.looksSecret]])
    * once the ScholarChain stable IDs in it are masked. Before Phase 11 repair 01 the key check ran
    * on the raw text, so any 64-hex stable ID (a researcher ID in a removed claim's finding) made
    * `GET /v1/explain` fail its wire contract (P11-F2).
    */
  def findingAcceptable(f: String): Boolean =
    f != null && f.trim.nonEmpty && f.length <= MaxFindingChars && !f.exists(_.isControl) &&
      !LlmFailureDetail.looksSecret(StableIdInText.replaceAllIn(f, "sc:ID"))

  /** The explain view of a query from its audit record, its answer (claim outcomes), and its bundle
    * (template IDs, indexes, retrieval modes). Left when the answer or bundle belongs to another
    * query.
    */
  def of(
      audit: QueryAuditRecord,
      answer: Option[AnswerResponse],
      bundle: Option[QueryEvidenceBundle]
  ): Either[String, ExplainView] =
    if answer.exists(_.queryId != audit.queryId) then Left("the answer belongs to another query")
    else if bundle.exists(_.queryId != audit.queryId) then
      Left("the evidence bundle belongs to another query")
    else
      val graphItems = bundle.toVector.flatMap(_.graphEvidence)
      val semanticItems = bundle.toVector.flatMap(_.semanticEvidence)
      val tokens = audit.tokenCounts.map(t => t.stage -> t).toMap
      val stageNames =
        (audit.tokenCounts.map(_.stage) ++ audit.stageLatenciesMs.keys).distinct.sorted
      val stages = stageNames.map { s =>
        val t = tokens.get(s)
        StageView(
          s,
          audit.stageLatenciesMs.get(s),
          t.map(_.calls).getOrElse(0),
          t.map(_.inputTokens).getOrElse(0L),
          t.map(_.outputTokens).getOrElse(0L)
        )
      }
      val calls = audit.tokenCounts.map(_.calls).sum
      val stagesWithCalls = audit.tokenCounts.count(_.calls > 0)
      val claims =
        answer.toVector.flatMap(a => a.verifiedClaims ++ a.labelledClaims ++ a.removedClaims)
      Right(
        ExplainView(
          SchemaVersions.ExplainView,
          audit.queryId,
          audit.queryPlan,
          Vector(
            Option.when(graphItems.nonEmpty)(RetrievalMode.GRAPH),
            Option.when(semanticItems.nonEmpty)(RetrievalMode.SEMANTIC)
          ).flatten,
          graphItems.flatMap(_.graph.map(_.templateId)).distinct.sorted,
          semanticItems.flatMap(_.semantic.map(_.index)).distinct.sorted,
          audit.graphRunId,
          audit.evidenceBundleId,
          audit.evidenceIds,
          audit.promptVersions,
          audit.modelVersions,
          audit.schemaVersions,
          audit.metricVersions,
          stages,
          audit.verificationCounts,
          claims.map(cl =>
            ClaimOutcome(
              cl.claimId,
              cl.claimType,
              cl.status,
              cl.evidenceIds,
              cl.findings.map(f => if findingAcceptable(f) then f else RedactedFinding)
            )
          ),
          audit.abstained,
          audit.abstentionReasons,
          ExplainCounters(
            calls,
            math.max(0, calls - stagesWithCalls),
            audit.llmFailures.size,
            audit.stageLatenciesMs.values.sum
          ),
          audit.recordedAt,
          audit.traceId
        )
      )

  def validate(v: ExplainView): Vector[ValidationError] =
    val c = Checks("ExplainView")
    c.schema(v.schemaVersion, SchemaVersions.ExplainView)
    c.matches("queryId", v.queryId, "query ID", ApiIds.Form)
    c.matches("graphRunId", v.graphRunId, "run ID", IdFormats.RunIdForm)
    if v.queryPlan == null || v.retrievalModes == null || v.templateIds == null ||
      v.indexes == null || v.evidenceBundleId == null || v.evidenceIds == null ||
      v.promptVersions == null || v.modelVersions == null || v.schemaVersions == null ||
      v.metricVersions == null || v.stages == null || v.verification == null ||
      v.claimOutcomes == null || v.abstentionReasons == null || v.counters == null ||
      v.traceId == null
    then
      c.add(BlankField("a field is JVM null"))
      return c.result
    v.traceId.foreach(c.matches("traceId", _, "trace ID", TraceIds.Form))
    v.queryPlan.foreach { p =>
      if p == null then c.add(BlankField("queryPlan"))
      else
        QueryPlan.validate(p).foreach(e => c.add(InvalidField("queryPlan", e.message)))
        c.require(p.queryId == v.queryId, "queryPlan.queryId", "must be the view's queryId")
    }
    c.require(
      v.retrievalModes.distinct.size == v.retrievalModes.size && !v.retrievalModes.contains(null),
      "retrievalModes",
      "must be distinct"
    )
    v.templateIds.foreach(c.matches("templateIds", _, "template ID", QueryEvidence.TemplateIdForm))
    c.require(
      v.templateIds == v.templateIds.distinct.sorted,
      "templateIds",
      "must be distinct and sorted"
    )
    v.indexes.foreach(
      c.matches(
        "indexes",
        _,
        "index name",
        scholarchain.core.storage.VectorMetadataContract.IndexNameForm
      )
    )
    c.require(v.indexes == v.indexes.distinct.sorted, "indexes", "must be distinct and sorted")
    v.evidenceBundleId.foreach(
      c.matches("evidenceBundleId", _, "evidence bundle ID", IdFormats.EvidenceBundleIdForm)
    )
    v.evidenceIds.foreach(c.matches("evidenceIds", _, "evidence ID", IdFormats.EvidenceIdForm))
    c.require(v.evidenceIds.distinct.size == v.evidenceIds.size, "evidenceIds", "must be distinct")
    Vector(
      "promptVersions" -> v.promptVersions,
      "modelVersions" -> v.modelVersions,
      "schemaVersions" -> v.schemaVersions,
      "metricVersions" -> v.metricVersions
    ).foreach { (name, m) =>
      m.foreach { (k, x) =>
        c.require(k != null && QueryAuditRecord.NameForm.matches(k), name, "has a malformed key")
        c.require(x != null && x.trim.nonEmpty, name, "has a blank value")
      }
    }
    v.stages.zipWithIndex.foreach { (s, i) =>
      if s == null then c.add(BlankField(s"stages[$i]"))
      else
        c.require(
          s.stage != null && QueryAuditRecord.NameForm.matches(s.stage),
          s"stages[$i].stage",
          "malformed"
        )
        c.require(
          s.latencyMs != null && s.latencyMs.forall(_ >= 0) && s.llmCalls >= 0 &&
            s.inputTokens >= 0 && s.outputTokens >= 0,
          s"stages[$i]",
          "counts must be >= 0"
        )
    }
    val stageNames = v.stages.filter(_ != null).map(_.stage)
    c.require(stageNames.distinct.size == stageNames.size, "stages", "must be distinct")
    val vc = v.verification
    c.require(
      vc.verified >= 0 && vc.partiallySupported >= 0 && vc.unsupported >= 0 && vc.conflicting >= 0,
      "verification",
      "counts must be >= 0"
    )
    v.claimOutcomes.zipWithIndex.foreach { (o, i) =>
      if o == null || o.claimType == null || o.status == null || o.evidenceIds == null ||
        o.findings == null
      then c.add(BlankField(s"claimOutcomes[$i]"))
      else
        c.token(s"claimOutcomes[$i].claimId", o.claimId)
        o.evidenceIds.foreach(
          c.matches(s"claimOutcomes[$i].evidenceIds", _, "evidence ID", IdFormats.EvidenceIdForm)
        )
        o.findings.foreach(f =>
          c.require(
            findingAcceptable(f),
            s"claimOutcomes[$i].findings",
            s"must be finding codes of 1 to $MaxFindingChars characters"
          )
        )
    }
    val claimIds = v.claimOutcomes.filter(_ != null).map(_.claimId)
    c.require(claimIds.distinct.size == claimIds.size, "claimOutcomes", "duplicate claimId")
    c.require(
      !v.abstained || v.abstentionReasons.nonEmpty,
      "abstentionReasons",
      "an abstaining query lists its reasons"
    )
    val k = v.counters
    c.require(
      k.llmCalls >= 0 && k.llmRetries >= 0 && k.llmFailures >= 0 && k.totalLatencyMs >= 0 &&
        k.llmRetries <= k.llmCalls,
      "counters",
      "counts must be >= 0 and retries at most calls"
    )
    if Option(v.recordedAt)
        .flatMap(s => scala.util.Try(java.time.Instant.parse(s)).toOption)
        .isEmpty
    then c.add(InvalidField("recordedAt", "must be an ISO-8601 instant"))
    c.result
