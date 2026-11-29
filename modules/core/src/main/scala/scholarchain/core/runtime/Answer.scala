package scholarchain.core.runtime

import upickle.default.ReadWriter

import scholarchain.core.ids.IdFormats
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** What a claim asserts. TOPIC_ASSOCIATION claims must cite SEMANTIC_CONTEXT evidence and carry an
  * uncertainty label; every other factual type cites graph evidence.
  */
enum ClaimType derives ReadWriter:
  case METRIC, RANKING, TEAM_SIZE, COAUTHORSHIP, PATH, COMPONENT, COMMUNITY, BRIDGE, TEMPORAL,
    IDENTITY, TOPIC_ASSOCIATION, INSTITUTION, EXPLANATION

/** One checkable statement inside a claim: the claim says evidence `evidenceId` has `value` in
  * field `field`. Every number, researcher ID, work ID, year, window, and path hop in a claim's
  * text must appear as an assertion.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class Assertion(field: String, value: String, evidenceId: String) derives ReadWriter

/** One claim as the LLM drafts it (no ID, no status: the verifier assigns those). */
@upickle.implicits.allowUnknownKeys(false)
final case class DraftClaim(
    text: String,
    evidenceIds: Vector[String],
    claimType: ClaimType,
    assertions: Vector[Assertion]
) derives ReadWriter

/** The LLM output schema of answer synthesis (answer-draft-v1). Strict: unknown keys, missing keys,
  * and non-canonical values fail to decode. A draft is only a proposal; only verified claim texts
  * reach an answer.
  *
  * @param missingEvidence
  *   short statements of evidence the bundle lacks for the question.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class AnswerDraft(
    schemaVersion: String,
    claims: Vector[DraftClaim],
    missingEvidence: Vector[String]
) derives ReadWriter

/** Outcome of the deterministic claim verifier.
  *   - VERIFIED: every check passes.
  *   - PARTIALLY_SUPPORTED: every assertion passes, some non-factual text is uncovered; shown with
  *     a label.
  *   - UNSUPPORTED: missing evidence, or a factual token is not covered by an assertion; removed.
  *   - CONFLICTING: an assertion value contradicts the cited evidence; removed.
  */
enum VerificationStatus derives ReadWriter:
  case VERIFIED, PARTIALLY_SUPPORTED, UNSUPPORTED, CONFLICTING

/** A verified (or rejected) claim (answer-claim-v2).
  *
  * @param label
  *   uncertainty label shown with the claim: required for PARTIALLY_SUPPORTED and for shown
  *   TOPIC_ASSOCIATION claims.
  * @param findings
  *   verifier finding codes; required for UNSUPPORTED and CONFLICTING.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class AnswerClaim(
    schemaVersion: String,
    claimId: String,
    text: String,
    claimType: ClaimType,
    evidenceIds: Vector[String],
    assertions: Vector[Assertion],
    status: VerificationStatus,
    label: Option[String],
    findings: Vector[String]
) derives ReadWriter:
  def shown: Boolean =
    status == VerificationStatus.VERIFIED || status == VerificationStatus.PARTIALLY_SUPPORTED

  /** The line this claim contributes to an answer: its text, prefixed by `[label] ` if labelled. */
  def displayLine: String = label.fold(text)(l => s"[$l] $text")

/** Why an answer (or part of it) abstains.
  *   - INVALID_LLM_OUTPUT: the provider answered, but the stage output failed its schema after the
  *     allowed retry.
  *   - LLM_PROVIDER_ERROR: a provider request got no usable response (an HTTP error status, a
  *     malformed or oversized response envelope, a timeout, a connection failure, an interruption,
  *     or a client exception; see [[LlmFailureKind]]). Not a schema failure of the output.
  *   - SYNTHESIS_TRUNCATED (Phase 9 repair 05): the answer writer's reply stopped at its output
  *     token limit (provider stop reason `max_tokens`), also after the allowed retry. Not a
  *     planning abstention reason.
  *   - NO_VERIFIED_CLAIMS (Phase 9 repair 05): after verification no claim is shown (no verified
  *     and no labelled claim), so the answer abstains instead of returning empty text. An answer
  *     with this reason abstains and shows no claim.
  *   - EMPTY_EVIDENCE: every scheduled retrieval stage succeeded, and together they found no
  *     evidence. Never used for a failed stage (Phase 14 retrieval repair).
  *   - RETRIEVAL_STAGE_FAILED (Phase 14 retrieval repair): a deterministic retrieval stage (a
  *     graph, metric, path, community, or semantic read) failed with a typed error that a retry of
  *     the same request will not fix (for example a rejected query, a response that does not match
  *     the expected schema, or a client or configuration error). Not retryable.
  *   - RETRIEVAL_STAGE_UNAVAILABLE (Phase 14 retrieval repair): a deterministic retrieval stage
  *     failed with a transient typed error (a timeout, throttling, or the store being unavailable).
  *     Retryable: the same request may succeed later.
  *
  * An answer with either retrieval-stage reason abstains, shows no claim, carries at least one
  * uncertainty note (which names the failed stage and its error class, never a raw store message),
  * and never also lists EMPTY_EVIDENCE.
  */
enum AbstentionReason derives ReadWriter:
  case AMBIGUOUS_NAME, NAME_NOT_FOUND, EMPTY_EVIDENCE, WINDOW_NOT_MATERIALIZED,
    UNSUPPORTED_CONSTRAINT, INVALID_LLM_OUTPUT, PLAN_INVALID, LLM_CAP_REACHED, LLM_PROVIDER_ERROR,
    SYNTHESIS_TRUNCATED, NO_VERIFIED_CLAIMS, RETRIEVAL_STAGE_FAILED, RETRIEVAL_STAGE_UNAVAILABLE

object AbstentionReason:
  /** The reasons that mean a retrieval stage failed (not that retrieval found nothing). */
  val RetrievalStageFailures: Set[AbstentionReason] =
    Set(RETRIEVAL_STAGE_FAILED, RETRIEVAL_STAGE_UNAVAILABLE)

  /** The retrieval-stage reasons a client may retry: only RETRIEVAL_STAGE_UNAVAILABLE. */
  val RetryableRetrievalStageFailures: Set[AbstentionReason] = Set(RETRIEVAL_STAGE_UNAVAILABLE)

/** A complete answer (answer-response-v2). The answer text is built only from claim texts: it must
  * equal [[AnswerResponse.renderAnswer]] of the verified and labelled claims, so no free prose can
  * bypass verification. `abstentionReasons` may hold LLM_PROVIDER_ERROR since Phase 9 repair 04,
  * and SYNTHESIS_TRUNCATED and NO_VERIFIED_CLAIMS since Phase 9 repair 05 (added enum cases; the
  * version is unchanged, see SchemaVersions). A NO_VERIFIED_CLAIMS answer abstains and has no
  * verified or labelled claim. RETRIEVAL_STAGE_FAILED and RETRIEVAL_STAGE_UNAVAILABLE were added by
  * the Phase 14 retrieval repair (added enum cases; the version is unchanged): an answer with
  * either abstains, has no verified or labelled claim, has at least one uncertainty note, and does
  * not also list EMPTY_EVIDENCE.
  *
  * @param windowId
  *   the window of every metric in the answer, when the plan had one that is materialized.
  * @param ambiguousNames
  *   the AMBIGUOUS resolutions, with every candidate, for names the answer abstained on.
  * @param availableWindowIds
  *   the configured windows, listed when the requested range is not one (WINDOW_NOT_MATERIALIZED).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class AnswerResponse(
    schemaVersion: String,
    queryId: String,
    windowId: Option[String],
    answerText: String,
    verifiedClaims: Vector[AnswerClaim],
    labelledClaims: Vector[AnswerClaim],
    removedClaims: Vector[AnswerClaim],
    abstained: Boolean,
    abstentionReasons: Vector[AbstentionReason],
    ambiguousNames: Vector[ResolutionResult],
    uncertaintyNotes: Vector[String],
    availableWindowIds: Vector[String],
    evidenceBundleId: Option[String],
    graphRunId: String,
    promptVersions: Map[String, String],
    modelVersions: Map[String, String]
) derives ReadWriter

object AnswerDraft:
  given WireContract[AnswerDraft] =
    WireContract("AnswerDraft", SchemaVersions.AnswerDraft, false, validate)

  val MaxClaims: Int = 30
  val MaxClaimTextChars: Int = 1000
  val MaxAssertionsPerClaim: Int = 40
  val MaxEvidenceIdsPerClaim: Int = 40
  val MaxMissingEvidence: Int = 10
  val MaxNoteChars: Int = 500

  def validate(d: AnswerDraft): Vector[ValidationError] =
    val c = Checks("AnswerDraft")
    c.schema(d.schemaVersion, SchemaVersions.AnswerDraft)
    if d.claims == null || d.missingEvidence == null then
      c.add(BlankField("claims/missingEvidence"))
      return c.result
    c.require(d.claims.size <= MaxClaims, "claims", s"at most $MaxClaims claims")
    d.claims.zipWithIndex.foreach { (cl, i) =>
      if cl == null then c.add(BlankField(s"claims[$i]"))
      else claimShape(c, s"claims[$i]", cl.text, cl.claimType, cl.evidenceIds, cl.assertions)
    }
    c.require(
      d.missingEvidence.size <= MaxMissingEvidence,
      "missingEvidence",
      s"at most $MaxMissingEvidence entries"
    )
    d.missingEvidence.zipWithIndex.foreach { (m, i) =>
      c.require(
        m != null && m.trim.nonEmpty && m.length <= MaxNoteChars,
        s"missingEvidence[$i]",
        s"must be 1 to $MaxNoteChars characters"
      )
    }
    c.result

  /** Shape rules shared by draft claims and answer claims. */
  private[runtime] def claimShape(
      c: Checks,
      f: String,
      text: String,
      claimType: ClaimType,
      evidenceIds: Vector[String],
      assertions: Vector[Assertion]
  ): Unit =
    c.require(
      text != null && text.trim.nonEmpty && text.length <= MaxClaimTextChars,
      s"$f.text",
      s"must be 1 to $MaxClaimTextChars characters"
    )
    c.require(
      text == null || !text.exists(ch => ch.isControl && ch != '\n'),
      s"$f.text",
      "must not contain control characters"
    )
    if claimType == null then c.add(BlankField(s"$f.claimType"))
    if evidenceIds == null || assertions == null then
      c.add(BlankField(s"$f.evidenceIds/assertions"))
    else
      c.require(
        evidenceIds.size <= MaxEvidenceIdsPerClaim,
        s"$f.evidenceIds",
        s"at most $MaxEvidenceIdsPerClaim"
      )
      evidenceIds.foreach(c.matches(s"$f.evidenceIds", _, "evidence ID", IdFormats.EvidenceIdForm))
      c.require(
        evidenceIds.distinct.size == evidenceIds.size,
        s"$f.evidenceIds",
        "must be distinct"
      )
      c.require(
        assertions.size <= MaxAssertionsPerClaim,
        s"$f.assertions",
        s"at most $MaxAssertionsPerClaim"
      )
      assertions.zipWithIndex.foreach { (a, j) =>
        val g = s"$f.assertions[$j]"
        if a == null then c.add(BlankField(g))
        else
          c.matches(s"$g.field", a.field, "evidence field name", QueryEvidence.FieldNameForm)
          c.require(
            a.value != null && a.value.trim.nonEmpty &&
              a.value.length <= QueryEvidence.MaxFieldValueChars,
            s"$g.value",
            s"must be 1 to ${QueryEvidence.MaxFieldValueChars} characters"
          )
          c.require(
            a.evidenceId != null && evidenceIds.contains(a.evidenceId),
            s"$g.evidenceId",
            "must be one of the claim's evidenceIds"
          )
      }

object AnswerClaim:
  given WireContract[AnswerClaim] =
    WireContract("AnswerClaim", SchemaVersions.AnswerClaim, false, validate)

  val MaxLabelChars: Int = 200

  def validate(r: AnswerClaim): Vector[ValidationError] =
    val c = Checks("AnswerClaim")
    c.schema(r.schemaVersion, SchemaVersions.AnswerClaim)
    c.token("claimId", r.claimId)
    AnswerDraft.claimShape(c, "claim", r.text, r.claimType, r.evidenceIds, r.assertions)
    if r.status == null then c.add(BlankField("status"))
    if r.label == null || r.findings == null then
      c.add(BlankField("label/findings"))
      return c.result
    r.label.foreach(l =>
      c.require(
        l.trim.nonEmpty && l.length <= MaxLabelChars && !l.exists(_.isControl),
        "label",
        s"must be 1 to $MaxLabelChars characters without control characters"
      )
    )
    r.findings.foreach(f =>
      c.require(f != null && f.trim.nonEmpty, "findings", "must not be blank")
    )
    r.status match
      case VerificationStatus.VERIFIED =>
        c.require(
          r.evidenceIds != null && r.evidenceIds.nonEmpty,
          "evidenceIds",
          "a VERIFIED claim cites evidence"
        )
      case VerificationStatus.PARTIALLY_SUPPORTED =>
        c.require(r.label.isDefined, "label", "a PARTIALLY_SUPPORTED claim carries a label")
        c.require(
          r.evidenceIds != null && r.evidenceIds.nonEmpty,
          "evidenceIds",
          "a PARTIALLY_SUPPORTED claim cites evidence"
        )
      case VerificationStatus.UNSUPPORTED | VerificationStatus.CONFLICTING =>
        c.require(r.findings.nonEmpty, "findings", s"a ${r.status} claim lists its findings")
      case null => ()
    if r.claimType == ClaimType.TOPIC_ASSOCIATION && r.status != null && r.shown then
      c.require(r.label.isDefined, "label", "a shown TOPIC_ASSOCIATION claim carries a label")
    c.result

object AnswerResponse:
  given WireContract[AnswerResponse] =
    WireContract("AnswerResponse", SchemaVersions.AnswerResponse, false, validate)

  /** The only way to build answer text: the verified claims' display lines, then the labelled
    * claims' display lines, one per line.
    */
  def renderAnswer(verified: Vector[AnswerClaim], labelled: Vector[AnswerClaim]): String =
    (verified ++ labelled).map(_.displayLine).mkString("\n")

  def validate(r: AnswerResponse): Vector[ValidationError] =
    val c = Checks("AnswerResponse")
    c.schema(r.schemaVersion, SchemaVersions.AnswerResponse)
    c.token("queryId", r.queryId)
    c.matches("graphRunId", r.graphRunId, "run ID", IdFormats.RunIdForm)
    if r.verifiedClaims == null || r.labelledClaims == null || r.removedClaims == null ||
      r.abstentionReasons == null || r.ambiguousNames == null || r.uncertaintyNotes == null ||
      r.availableWindowIds == null || r.windowId == null || r.evidenceBundleId == null ||
      r.promptVersions == null || r.modelVersions == null || r.answerText == null
    then
      c.add(BlankField("a collection or optional field is JVM null"))
      return c.result
    r.windowId.foreach(c.windowId("windowId", _))
    r.evidenceBundleId.foreach(
      c.matches("evidenceBundleId", _, "evidence bundle ID", IdFormats.EvidenceBundleIdForm)
    )
    def claims(name: String, xs: Vector[AnswerClaim], ok: VerificationStatus => Boolean): Unit =
      xs.zipWithIndex.foreach { (cl, i) =>
        if cl == null then c.add(BlankField(s"$name[$i]"))
        else
          AnswerClaim.validate(cl).foreach(e => c.add(InvalidField(s"$name[$i]", e.message)))
          c.require(
            cl.status != null && ok(cl.status),
            s"$name[$i].status",
            s"wrong list for ${cl.status}"
          )
      }
    claims("verifiedClaims", r.verifiedClaims, _ == VerificationStatus.VERIFIED)
    claims("labelledClaims", r.labelledClaims, _ == VerificationStatus.PARTIALLY_SUPPORTED)
    claims(
      "removedClaims",
      r.removedClaims,
      s => s == VerificationStatus.UNSUPPORTED || s == VerificationStatus.CONFLICTING
    )
    val all = (r.verifiedClaims ++ r.labelledClaims ++ r.removedClaims).filter(_ != null)
    c.require(all.map(_.claimId).distinct.size == all.size, "claims", "duplicate claimId")
    if (r.verifiedClaims ++ r.labelledClaims).forall(_ != null) then
      c.require(
        r.answerText == renderAnswer(r.verifiedClaims, r.labelledClaims),
        "answerText",
        "must be built only from the verified and labelled claim texts (renderAnswer)"
      )
    c.require(
      !r.abstained || r.abstentionReasons.nonEmpty,
      "abstentionReasons",
      "an abstaining answer lists its reasons"
    )
    c.require(
      r.abstentionReasons.distinct.size == r.abstentionReasons.size,
      "abstentionReasons",
      "must be distinct"
    )
    c.require(
      !r.abstentionReasons.contains(AbstentionReason.AMBIGUOUS_NAME) || r.ambiguousNames.nonEmpty,
      "ambiguousNames",
      "AMBIGUOUS_NAME lists the candidates"
    )
    r.ambiguousNames.zipWithIndex.foreach { (a, i) =>
      if a == null then c.add(BlankField(s"ambiguousNames[$i]"))
      else
        ResolutionResult
          .validate(a)
          .foreach(e => c.add(InvalidField(s"ambiguousNames[$i]", e.message)))
        c.require(
          a.status == ResolutionStatus.AMBIGUOUS,
          s"ambiguousNames[$i].status",
          "must be AMBIGUOUS"
        )
    }
    c.require(
      !r.abstentionReasons.contains(AbstentionReason.WINDOW_NOT_MATERIALIZED) ||
        r.availableWindowIds.nonEmpty,
      "availableWindowIds",
      "WINDOW_NOT_MATERIALIZED lists the configured windows"
    )
    if r.abstentionReasons.contains(AbstentionReason.NO_VERIFIED_CLAIMS) then
      c.require(
        r.abstained && r.verifiedClaims.isEmpty && r.labelledClaims.isEmpty,
        "abstentionReasons",
        "NO_VERIFIED_CLAIMS is an abstention that shows no verified or labelled claim"
      )
    if r.abstentionReasons.exists(AbstentionReason.RetrievalStageFailures.contains) then
      c.require(
        r.abstained && r.verifiedClaims.isEmpty && r.labelledClaims.isEmpty,
        "abstentionReasons",
        "a retrieval-stage failure is an abstention that shows no verified or labelled claim"
      )
      c.require(
        !r.abstentionReasons.contains(AbstentionReason.EMPTY_EVIDENCE),
        "abstentionReasons",
        "a retrieval-stage failure is not EMPTY_EVIDENCE (retrieval did not succeed)"
      )
      c.require(
        r.uncertaintyNotes.nonEmpty,
        "uncertaintyNotes",
        "a retrieval-stage failure carries a note naming the failed stage"
      )
    r.availableWindowIds.foreach(c.windowId("availableWindowIds", _))
    r.uncertaintyNotes.foreach(n =>
      c.require(
        n != null && n.trim.nonEmpty && n.length <= AnswerDraft.MaxNoteChars,
        "uncertaintyNotes",
        s"must be 1 to ${AnswerDraft.MaxNoteChars} characters"
      )
    )
    c.result
