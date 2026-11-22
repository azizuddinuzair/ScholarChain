package scholarchain.core.runtime

import java.time.Instant

import scala.util.Try

import upickle.default.ReadWriter

import scholarchain.core.config.{LlmPrices, LlmProvider, PriceTier}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** The provider API an LLM ledger line records. MESSAGES: a generation call (charged).
  * COUNT_TOKENS: the token-counting endpoint (free; recorded at $0).
  */
enum LlmOperation derives ReadWriter:
  case MESSAGES, COUNT_TOKENS

/** Outcome of one LLM request.
  *   - SUCCEEDED: a schema-valid response.
  *   - MALFORMED_OUTPUT: the provider answered (usage charged) but the output failed the schema.
  *   - TRANSIENT_FAILURE, PERMANENT_FAILURE: no usable response; tokens are 0 unless the provider
  *     reported usage.
  *   - REFUSED_BY_CAP: no request was sent because the next call could pass a run cap.
  */
enum LlmCallStatus derives ReadWriter:
  case SUCCEEDED, MALFORMED_OUTPUT, TRANSIENT_FAILURE, PERMANENT_FAILURE, REFUSED_BY_CAP

object LlmCallStatus:
  /** The statuses of a request that got no usable response from the provider; only these may carry
    * an [[LlmFailureDetail]].
    */
  val Failures: Set[LlmCallStatus] = Set(TRANSIENT_FAILURE, PERMANENT_FAILURE)

/** What went wrong in a provider request that produced no usable response.
  *   - HTTP_ERROR_STATUS: the provider answered with a non-2xx HTTP status.
  *   - MALFORMED_RESPONSE: a 2xx response whose envelope could not be parsed or failed the
  *     transport's checks (not a stage-schema failure, which is MALFORMED_OUTPUT on the ledger).
  *   - OVERSIZED_RESPONSE: the response body exceeded the transport's size limit.
  *   - TIMEOUT, CONNECTION_FAILED, INTERRUPTED: no HTTP response was received.
  *   - CLIENT_EXCEPTION: any other failure inside the client.
  */
enum LlmFailureKind derives ReadWriter:
  case HTTP_ERROR_STATUS, MALFORMED_RESPONSE, OVERSIZED_RESPONSE, TIMEOUT, CONNECTION_FAILED,
    INTERRUPTED, CLIENT_EXCEPTION

/** Why one provider request failed (no provenance: it describes a call, not data). Holds the HTTP
  * status, the provider's error type, and a provider message that the writer has already redacted:
  * never a key, a header, a request body, a prompt, or a response text. Validation is a backstop,
  * not the redaction: it bounds the message and rejects control characters and key-shaped strings
  * ([[LlmFailureDetail.looksSecret]]).
  *
  * @param httpStatus
  *   100 to 599 when present. HTTP_ERROR_STATUS requires a non-2xx status; MALFORMED_RESPONSE, when
  *   present, a 2xx status (a non-2xx response is HTTP_ERROR_STATUS whatever its body); TIMEOUT,
  *   CONNECTION_FAILED, and INTERRUPTED require none.
  * @param providerErrorType
  *   the provider's error type (Anthropic `error.type`, for example `invalid_request_error`;
  *   Bedrock the exception's error code), in [[QueryAuditRecord.NameForm]].
  * @param message
  *   the redacted provider message: 1 to [[LlmFailureDetail.MaxMessageChars]] characters, not
  *   blank, no control or Unicode format characters, nothing key-shaped.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class LlmFailureDetail(
    kind: LlmFailureKind,
    httpStatus: Option[Int],
    providerErrorType: Option[String],
    message: Option[String]
) derives ReadWriter

object LlmFailureDetail:
  val MaxMessageChars: Int = 300

  /** Kinds in which no HTTP response was received, so `httpStatus` is None. */
  val NoResponseKinds: Set[LlmFailureKind] =
    Set(LlmFailureKind.TIMEOUT, LlmFailureKind.CONNECTION_FAILED, LlmFailureKind.INTERRUPTED)

  /** Key-shaped and credential-shaped text that a stored failure field must never contain. A
    * heuristic backstop behind the writer's redaction, so it errs towards rejecting: an Anthropic
    * key prefix, an `sk-` or `pa-` prefixed token, an AWS access key ID, a bearer token, a
    * credential header or assignment, a private-key block, and any run of 40 or more token
    * characters without a space or other separator (an opaque key, token, or encoded blob).
    */
  val SecretShapes: Vector[scala.util.matching.Regex] = Vector(
    "(?i)sk-ant-".r,
    "(?i)(?<![A-Za-z0-9])sk-[A-Za-z0-9_\\-]{16,}".r,
    "(?<![A-Za-z0-9])pa-[A-Za-z0-9_\\-]{20,}".r,
    "(?<![A-Z0-9])(?:AKIA|ASIA)[A-Z0-9]{16}(?![A-Z0-9])".r,
    "(?i)bearer\\s+[A-Za-z0-9._~+/=\\-]{8,}".r,
    "(?i)(?:x-api-key|authorization|api[_-]?key|secret[_-]?access[_-]?key)\\s*[:=]".r,
    "(?i)-----BEGIN [A-Z ]*PRIVATE KEY".r,
    "[A-Za-z0-9+/=_\\-]{40,}".r
  )

  /** True when `s` contains any of [[SecretShapes]]. */
  def looksSecret(s: String): Boolean = SecretShapes.exists(_.findFirstIn(s).isDefined)

  private def badChar(ch: Char): Boolean =
    ch.isControl || Character.getType(ch) == Character.FORMAT

  def validate(d: LlmFailureDetail): Vector[ValidationError] =
    val c = Checks("LlmFailureDetail")
    if d.kind == null then c.add(BlankField("kind"))
    if d.httpStatus == null || d.providerErrorType == null || d.message == null then
      c.add(BlankField("an optional field is JVM null"))
      return c.result
    d.httpStatus.foreach(s => c.require(s >= 100 && s <= 599, "httpStatus", "must be 100 to 599"))
    val success = d.httpStatus.exists(s => s >= 200 && s <= 299)
    d.kind match
      case LlmFailureKind.HTTP_ERROR_STATUS =>
        c.require(
          d.httpStatus.isDefined && !success,
          "httpStatus",
          "HTTP_ERROR_STATUS requires a non-2xx status"
        )
      case LlmFailureKind.MALFORMED_RESPONSE =>
        c.require(
          d.httpStatus.forall(_ => success),
          "httpStatus",
          "MALFORMED_RESPONSE has a 2xx status or none (a non-2xx is HTTP_ERROR_STATUS)"
        )
      case k if NoResponseKinds.contains(k) =>
        c.require(d.httpStatus.isEmpty, "httpStatus", s"$k received no HTTP response")
      case _ => ()
    d.providerErrorType.foreach { t =>
      c.require(
        t != null && QueryAuditRecord.NameForm.matches(t),
        "providerErrorType",
        "must be a name (a letter, then letters, digits, '_', '.', '-'; at most 64)"
      )
      c.require(t == null || !looksSecret(t), "providerErrorType", "must not look like a key")
    }
    d.message.foreach { m =>
      c.require(
        m != null && m.trim.nonEmpty && m.length <= MaxMessageChars,
        "message",
        s"must be 1 to $MaxMessageChars characters and not blank"
      )
      c.require(
        m == null || !m.exists(badChar),
        "message",
        "must not contain control or format characters"
      )
      c.require(m == null || !looksSecret(m), "message", "must not contain a key-shaped string")
    }
    c.result

/** One failed provider request of a query, as the audit records it (`llmFailures`, since
  * query-audit-v3).
  *
  * @param stage
  *   the workflow stage that sent the request, in [[QueryAuditRecord.NameForm]].
  * @param status
  *   TRANSIENT_FAILURE or PERMANENT_FAILURE ([[LlmCallStatus.Failures]]), as on the ledger line.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class LlmCallFailure(stage: String, status: LlmCallStatus, detail: LlmFailureDetail)
    derives ReadWriter

object LlmCallFailure:
  def validate(f: LlmCallFailure): Vector[ValidationError] =
    val c = Checks("LlmCallFailure")
    c.require(
      f.stage != null && QueryAuditRecord.NameForm.matches(f.stage),
      "stage",
      "must be a stage name"
    )
    c.require(
      f.status != null && LlmCallStatus.Failures.contains(f.status),
      "status",
      "must be TRANSIENT_FAILURE or PERMANENT_FAILURE"
    )
    if f.detail == null then c.add(BlankField("detail"))
    else LlmFailureDetail.validate(f.detail).foreach(e => c.add(InvalidField("detail", e.message)))
    c.result

/** The provider's stop reason and the redacted parser rejection reason of one LLM request (Phase 9
  * repair 05): the two values that llm-spend-ledger-v3 lines and query-audit-v4 `llmCalls` entries
  * carry, with one set of rules.
  *
  * @param stage
  *   the workflow stage that sent the request, in [[QueryAuditRecord.NameForm]].
  * @param status
  *   the request's outcome, as on its ledger line.
  * @param stopReason
  *   the provider's stop reason as returned (Anthropic `stop_reason`, Bedrock `stopReason`), for
  *   example `end_turn`, `max_tokens`, `stop_sequence`: [[LlmCallOutcome.StopReasonForm]] (a
  *   lowercase letter, then lowercase letters, digits, `_`; at most 64 characters). Only on a
  *   request that was sent (never on REFUSED_BY_CAP).
  * @param rejectionReason
  *   why the caller's parser rejected the reply, already redacted by the writer: 1 to
  *   [[LlmCallOutcome.MaxRejectionReasonChars]] characters, not blank, no control or Unicode format
  *   characters, nothing [[LlmFailureDetail.looksSecret]] matches (so no ID, hash, or other run of
  *   40 or more token characters). Only on a MALFORMED_OUTPUT request.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class LlmCallOutcome(
    stage: String,
    status: LlmCallStatus,
    stopReason: Option[String],
    rejectionReason: Option[String]
) derives ReadWriter

object LlmCallOutcome:
  /** Provider stop reasons: snake_case tokens such as `end_turn` or `max_tokens`. */
  val StopReasonForm: scala.util.matching.Regex = "[a-z][a-z0-9_]{0,63}".r

  /** The Anthropic stop reason of a reply cut off at its output token limit. */
  val MaxTokens: String = "max_tokens"

  val MaxRejectionReasonChars: Int = 300

  private def badChar(ch: Char): Boolean =
    ch.isControl || Character.getType(ch) == Character.FORMAT

  /** The shared rules for a stop reason and a rejection reason recorded for a request with
    * `status`.
    */
  private[runtime] def checkNotes(
      c: Checks,
      status: LlmCallStatus,
      stopReason: Option[String],
      rejectionReason: Option[String]
  ): Unit =
    if stopReason == null || rejectionReason == null then
      c.add(BlankField("stopReason/rejectionReason is JVM null"))
      return
    stopReason.foreach { s =>
      c.require(
        s != null && StopReasonForm.matches(s),
        "stopReason",
        "must be a stop reason token (a lowercase letter, then lowercase letters, digits, '_'; " +
          "at most 64)"
      )
      c.require(
        status != LlmCallStatus.REFUSED_BY_CAP,
        "stopReason",
        "a call refused by a cap was not sent, so it has no stop reason"
      )
    }
    rejectionReason.foreach { m =>
      c.require(
        m != null && m.trim.nonEmpty && m.length <= MaxRejectionReasonChars,
        "rejectionReason",
        s"must be 1 to $MaxRejectionReasonChars characters and not blank"
      )
      c.require(
        m == null || !m.exists(badChar),
        "rejectionReason",
        "must not contain control or format characters"
      )
      c.require(
        m == null || !LlmFailureDetail.looksSecret(m),
        "rejectionReason",
        "must not contain a key-shaped string"
      )
      c.require(
        status == LlmCallStatus.MALFORMED_OUTPUT,
        "rejectionReason",
        "only a MALFORMED_OUTPUT request carries a parser rejection reason"
      )
    }

  def validate(o: LlmCallOutcome): Vector[ValidationError] =
    val c = Checks("LlmCallOutcome")
    c.require(
      o.stage != null && QueryAuditRecord.NameForm.matches(o.stage),
      "stage",
      "must be a stage name"
    )
    if o.status == null then c.add(BlankField("status"))
    checkNotes(c, o.status, o.stopReason, o.rejectionReason)
    c.result

/** One line of the LLM spend ledger (llm-spend-ledger-v3, one JSON object per line). Counts,
  * tokens, money, for a failed request its redacted failure detail, and the provider's stop reason
  * and redacted parser rejection reason only: never a prompt, a response text, a key, or a header.
  *
  * llm-spend-ledger-v1 (no `failure` field) and llm-spend-ledger-v2 (no `stopReason` and
  * `rejectionReason` fields) are retired and rejected.
  *
  * @param ledgerRunId
  *   the run the ledger belongs to (a token ID chosen by the run).
  * @param sequence
  *   1-based and consecutive within the ledger.
  * @param inputTokens
  *   provider-reported input tokens (for COUNT_TOKENS: the counted tokens).
  * @param outputTokens
  *   provider-reported output tokens; 0 for COUNT_TOKENS.
  * @param costUsd
  *   `prices.dollars(inputTokens, outputTokens)` for MESSAGES; 0 for COUNT_TOKENS and for calls
  *   that were not sent.
  * @param cumulativeCalls
  *   MESSAGES requests actually sent in lines 1..sequence (the call cap counts these).
  * @param cumulativeCostUsd
  *   sum of `costUsd` over lines 1..sequence.
  * @param failure
  *   why the request failed; only on a TRANSIENT_FAILURE or PERMANENT_FAILURE line. JSON key
  *   `failure` (null when None). Every writer sets it on every such line; core does not yet reject
  *   a failure line without it, because the pre-v2 construction path (below) cannot supply one.
  * @param stopReason
  *   the provider's stop reason of a sent MESSAGES request, when the response carried one (rules:
  *   [[LlmCallOutcome]]); never on a COUNT_TOKENS or REFUSED_BY_CAP line. JSON key `stopReason`
  *   (null when None).
  * @param rejectionReason
  *   the redacted parser rejection reason of a MALFORMED_OUTPUT line (rules: [[LlmCallOutcome]]);
  *   JSON key `rejectionReason` (null when None).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class LlmSpendLedgerLine(
    schemaVersion: String,
    ledgerRunId: String,
    sequence: Long,
    time: String,
    provider: LlmProvider,
    model: String,
    operation: LlmOperation,
    stage: String,
    queryId: Option[String],
    inputTokens: Long,
    outputTokens: Long,
    priceTier: PriceTier,
    costUsd: Double,
    cumulativeCalls: Long,
    cumulativeCostUsd: Double,
    status: LlmCallStatus,
    failure: Option[LlmFailureDetail],
    stopReason: Option[String],
    rejectionReason: Option[String]
) derives ReadWriter:
  /** Transitional constructor with the llm-spend-ledger-v2 parameter list (no stop reason, no
    * rejection reason), kept only so callers written against v2 (`new LlmSpendLedgerLine(...)`)
    * keep compiling. It builds a current-version line whose `stopReason` and `rejectionReason` are
    * None, so it cannot record why a reply was cut off or rejected: new code must use the full
    * constructor. Remove it once no caller remains.
    */
  def this(
      schemaVersion: String,
      ledgerRunId: String,
      sequence: Long,
      time: String,
      provider: LlmProvider,
      model: String,
      operation: LlmOperation,
      stage: String,
      queryId: Option[String],
      inputTokens: Long,
      outputTokens: Long,
      priceTier: PriceTier,
      costUsd: Double,
      cumulativeCalls: Long,
      cumulativeCostUsd: Double,
      status: LlmCallStatus,
      failure: Option[LlmFailureDetail]
  ) =
    this(
      schemaVersion,
      ledgerRunId,
      sequence,
      time,
      provider,
      model,
      operation,
      stage,
      queryId,
      inputTokens,
      outputTokens,
      priceTier,
      costUsd,
      cumulativeCalls,
      cumulativeCostUsd,
      status,
      failure,
      None,
      None
    )

object LlmSpendLedgerLine:
  given WireContract[LlmSpendLedgerLine] =
    WireContract("LlmSpendLedgerLine", SchemaVersions.LlmSpendLedger, false, validate)

  /** Transitional construction path with the llm-spend-ledger-v2 parameter list (see the auxiliary
    * constructor): `stopReason` and `rejectionReason` are None. Remove it once no caller remains.
    */
  def apply(
      schemaVersion: String,
      ledgerRunId: String,
      sequence: Long,
      time: String,
      provider: LlmProvider,
      model: String,
      operation: LlmOperation,
      stage: String,
      queryId: Option[String],
      inputTokens: Long,
      outputTokens: Long,
      priceTier: PriceTier,
      costUsd: Double,
      cumulativeCalls: Long,
      cumulativeCostUsd: Double,
      status: LlmCallStatus,
      failure: Option[LlmFailureDetail]
  ): LlmSpendLedgerLine =
    new LlmSpendLedgerLine(
      schemaVersion,
      ledgerRunId,
      sequence,
      time,
      provider,
      model,
      operation,
      stage,
      queryId,
      inputTokens,
      outputTokens,
      priceTier,
      costUsd,
      cumulativeCalls,
      cumulativeCostUsd,
      status,
      failure,
      None,
      None
    )

  /** Transitional construction path with the llm-spend-ledger-v1 parameter list (no failure
    * detail), kept only so callers written against v1 keep compiling. It builds a current-version
    * line whose `failure`, `stopReason`, and `rejectionReason` are None, so it cannot record why a
    * request failed: new code must use the full constructor. Remove it once no caller remains.
    */
  def apply(
      schemaVersion: String,
      ledgerRunId: String,
      sequence: Long,
      time: String,
      provider: LlmProvider,
      model: String,
      operation: LlmOperation,
      stage: String,
      queryId: Option[String],
      inputTokens: Long,
      outputTokens: Long,
      priceTier: PriceTier,
      costUsd: Double,
      cumulativeCalls: Long,
      cumulativeCostUsd: Double,
      status: LlmCallStatus
  ): LlmSpendLedgerLine =
    new LlmSpendLedgerLine(
      schemaVersion,
      ledgerRunId,
      sequence,
      time,
      provider,
      model,
      operation,
      stage,
      queryId,
      inputTokens,
      outputTokens,
      priceTier,
      costUsd,
      cumulativeCalls,
      cumulativeCostUsd,
      status,
      None,
      None,
      None
    )

  /** Dollar amounts are compared with this absolute tolerance (floating-point sums). */
  val DollarTolerance: Double = 1e-9

  private def money(c: Checks, field: String, v: Double): Unit =
    c.require(!v.isNaN && !v.isInfinite && v >= 0.0, field, "must be a finite amount >= 0")

  /** True when the line is a MESSAGES request that was actually sent. */
  def sent(l: LlmSpendLedgerLine): Boolean =
    l.operation == LlmOperation.MESSAGES && l.status != LlmCallStatus.REFUSED_BY_CAP

  def validate(l: LlmSpendLedgerLine): Vector[ValidationError] =
    val c = Checks("LlmSpendLedgerLine")
    c.schema(l.schemaVersion, SchemaVersions.LlmSpendLedger)
    c.token("ledgerRunId", l.ledgerRunId)
    c.require(l.sequence >= 1, "sequence", "must be >= 1")
    if Option(l.time).flatMap(s => Try(Instant.parse(s)).toOption).isEmpty then
      c.add(InvalidField("time", "must be an ISO-8601 instant"))
    if l.provider == null then c.add(BlankField("provider"))
    c.nonBlank("model", l.model)
    if l.operation == null then c.add(BlankField("operation"))
    c.require(
      l.stage != null && QueryAuditRecord.NameForm.matches(l.stage),
      "stage",
      "must be a stage name"
    )
    if l.queryId == null then c.add(BlankField("queryId"))
    else l.queryId.foreach(c.token("queryId", _))
    if l.priceTier == null then c.add(BlankField("priceTier"))
    if l.status == null then c.add(BlankField("status"))
    c.require(l.inputTokens >= 0 && l.outputTokens >= 0, "tokens", "must be >= 0")
    money(c, "costUsd", l.costUsd)
    money(c, "cumulativeCostUsd", l.cumulativeCostUsd)
    c.require(l.cumulativeCalls >= 0, "cumulativeCalls", "must be >= 0")
    c.require(
      l.cumulativeCostUsd + DollarTolerance >= l.costUsd,
      "cumulativeCostUsd",
      "must be at least costUsd"
    )
    if l.operation == LlmOperation.COUNT_TOKENS then
      c.require(l.costUsd == 0.0, "costUsd", "a COUNT_TOKENS call costs 0")
      c.require(l.outputTokens == 0, "outputTokens", "a COUNT_TOKENS call has no output")
    if l.status == LlmCallStatus.REFUSED_BY_CAP then
      c.require(
        l.inputTokens == 0 && l.outputTokens == 0 && l.costUsd == 0.0,
        "status",
        "a call refused by a cap sent nothing and costs 0"
      )
    if l.failure == null then c.add(BlankField("failure"))
    else
      l.failure.foreach { f =>
        c.require(
          l.status != null && LlmCallStatus.Failures.contains(l.status),
          "failure",
          "only a TRANSIENT_FAILURE or PERMANENT_FAILURE line carries a failure detail"
        )
        if f == null then c.add(BlankField("failure"))
        else LlmFailureDetail.validate(f).foreach(e => c.add(InvalidField("failure", e.message)))
      }
    LlmCallOutcome.checkNotes(c, l.status, l.stopReason, l.rejectionReason)
    if l.stopReason != null then
      c.require(
        l.stopReason.isEmpty || l.operation != LlmOperation.COUNT_TOKENS,
        "stopReason",
        "a COUNT_TOKENS call has no stop reason"
      )
    c.result

  /** Checks a whole ledger: valid lines, one run, sequence 1..n, non-decreasing times, cost and
    * tier from the configured prices, running sums of calls and dollars.
    */
  def validateLedger(
      lines: Vector[LlmSpendLedgerLine],
      prices: LlmPrices
  ): Vector[ValidationError] =
    val perLine = lines.zipWithIndex.flatMap((l, i) =>
      validate(l).map(e => InvalidField(s"lines[$i]", e.message))
    )
    if perLine.nonEmpty then perLine
    else
      val c = Checks("LlmSpendLedger")
      c.require(lines.map(_.ledgerRunId).distinct.size <= 1, "ledgerRunId", "must be the same")
      var calls = 0L
      var dollars = 0.0
      lines.zipWithIndex.foreach { (l, i) =>
        if sent(l) then calls += 1
        dollars += l.costUsd
        c.require(l.sequence == i + 1L, s"lines[$i].sequence", s"must be ${i + 1}")
        c.require(
          l.priceTier == prices.tierFor(l.inputTokens),
          s"lines[$i].priceTier",
          "must be the tier the input tokens select"
        )
        val expected =
          if l.operation == LlmOperation.MESSAGES then prices.dollars(l.inputTokens, l.outputTokens)
          else 0.0
        c.require(
          math.abs(l.costUsd - expected) <= DollarTolerance,
          s"lines[$i].costUsd",
          "must equal the configured price of the usage tokens"
        )
        c.require(l.cumulativeCalls == calls, s"lines[$i].cumulativeCalls", "running count")
        c.require(
          math.abs(l.cumulativeCostUsd - dollars) <= DollarTolerance,
          s"lines[$i].cumulativeCostUsd",
          "must be the running sum of costUsd"
        )
      }
      lines.map(l => Instant.parse(l.time)).sliding(2).zipWithIndex.foreach {
        case (Seq(a, b), i) =>
          c.require(!b.isBefore(a), s"lines[${i + 1}].time", "must not be before the previous line")
        case _ => ()
      }
      c.result
