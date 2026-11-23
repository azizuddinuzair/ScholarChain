package scholarchain.core.api

import java.nio.charset.StandardCharsets

import upickle.default.ReadWriter

import scholarchain.core.runtime.LlmFailureDetail
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** Typed API error codes (Phase 10), each mapped to one HTTP status of the course spec's error
  * table and to whether a client may retry the same request unchanged.
  *
  *   - 400 MALFORMED_REQUEST: the body is not JSON, or not a JSON object.
  *   - 400 INVALID_FIELD: a field is missing, unknown, of the wrong type, or out of range; also an
  *     unknown query parameter or a cursor that does not belong to the request.
  *   - 400 REQUEST_TOO_LARGE: the body exceeds `api.maxRequestBytes`.
  *   - 401 UNAUTHENTICATED: no bearer token, or a wrong one.
  *   - 403 FORBIDDEN: the token lacks the scope a route needs.
  *   - 404 NOT_FOUND: unknown query, job, node, evidence ID, or route.
  *   - 409 IDEMPOTENCY_CONFLICT: the Idempotency-Key was used with a different request body.
  *   - 409 IDEMPOTENCY_IN_PROGRESS: the same request under that key is still running.
  *   - 409 JOB_NOT_FINISHED: a job result was requested before the job finished.
  *   - 409 INCOMPATIBLE_STATE: the resource is in a state that cannot serve the request (for
  *     example the result of a FAILED job).
  *   - 422 UNSUPPORTED_CONSTRAINT: valid JSON with a constraint this deployment cannot apply.
  *   - 422 UNSUPPORTED_RETRIEVAL_MODE: valid JSON with a retrieval plan this deployment cannot run.
  *   - 429 RATE_LIMITED: the per-token rate limit is exceeded.
  *   - 429 LLM_BUDGET_EXCEEDED: the hourly LLM budget is exhausted.
  *   - 502 DOWNSTREAM_FAILURE: a downstream service (graph, vector, store, queue, LLM) failed.
  *   - 503 NOT_READY: the service is not ready, or its request pool is full.
  *   - 503 CIRCUIT_OPEN: the circuit breaker of a downstream is open.
  *   - 504 WORKFLOW_TIMEOUT: the workflow exceeded its deadline.
  *   - 504 DOWNSTREAM_TIMEOUT: a downstream call timed out.
  *   - 500 INTERNAL: an unexpected failure (the trace ID identifies it in the logs).
  *
  * Retryable (Phase 10 Session B repair 02, ruling R2): exactly the 429, 502, 503, and 504 codes.
  * Every 400, 401, 403, 404, 409, and 422 code is never retryable, including the two 409s that
  * describe a state that may change later (IDEMPOTENCY_IN_PROGRESS, JOB_NOT_FINISHED: the client
  * polls the job or replays the key on its own schedule, it does not retry blindly). 500 INTERNAL
  * is not retryable: an unexpected failure is not known to be transient, and a permanent
  * inconsistency (for example a SUCCEEDED job whose answer record is missing) is INTERNAL, not
  * DOWNSTREAM_FAILURE.
  */
enum ApiErrorCode(val httpStatus: Int, val retryable: Boolean) derives ReadWriter:
  case MALFORMED_REQUEST extends ApiErrorCode(400, false)
  case INVALID_FIELD extends ApiErrorCode(400, false)
  case REQUEST_TOO_LARGE extends ApiErrorCode(400, false)
  case UNAUTHENTICATED extends ApiErrorCode(401, false)
  case FORBIDDEN extends ApiErrorCode(403, false)
  case NOT_FOUND extends ApiErrorCode(404, false)
  case IDEMPOTENCY_CONFLICT extends ApiErrorCode(409, false)
  case IDEMPOTENCY_IN_PROGRESS extends ApiErrorCode(409, false)
  case JOB_NOT_FINISHED extends ApiErrorCode(409, false)
  case INCOMPATIBLE_STATE extends ApiErrorCode(409, false)
  case UNSUPPORTED_CONSTRAINT extends ApiErrorCode(422, false)
  case UNSUPPORTED_RETRIEVAL_MODE extends ApiErrorCode(422, false)
  case RATE_LIMITED extends ApiErrorCode(429, true)
  case LLM_BUDGET_EXCEEDED extends ApiErrorCode(429, true)
  case DOWNSTREAM_FAILURE extends ApiErrorCode(502, true)
  case NOT_READY extends ApiErrorCode(503, true)
  case CIRCUIT_OPEN extends ApiErrorCode(503, true)
  case WORKFLOW_TIMEOUT extends ApiErrorCode(504, true)
  case DOWNSTREAM_TIMEOUT extends ApiErrorCode(504, true)
  case INTERNAL extends ApiErrorCode(500, false)

object ApiErrorCode:
  /** The HTTP statuses of the course spec's error table, in table order. Every code maps to one of
    * them, and each of them has at least one code.
    */
  val StatusTable: Vector[Int] = Vector(400, 401, 403, 404, 409, 422, 429, 502, 503, 504, 500)

  def forStatus(status: Int): Vector[ApiErrorCode] = values.toVector.filter(_.httpStatus == status)

  /** The statuses whose codes are retryable (ruling R2); every other status's codes are not. */
  val RetryableStatuses: Set[Int] = Set(429, 502, 503, 504)

/** An API error without its trace ID: what a pure check returns. A route turns it into an
  * [[ApiError]] with the request's trace ID.
  *
  * @param message
  *   a short, value-free message: it names fields and rules, never echoes request values.
  */
final case class ApiProblem(code: ApiErrorCode, message: String):
  def toError(traceId: String): ApiError = ApiError.of(code, message, traceId)

object ApiProblem:
  /** A value-free message for one validation error: field names and rules only, never the offending
    * value (a request value must not be reflected into an error body or a log line).
    */
  def safeMessage(e: ValidationError): String = e match
    case MissingProvenance(t)                => s"$t: provenance is missing"
    case MissingSchemaVersion(t)             => s"$t: schemaVersion is missing"
    case UnsupportedSchemaVersion(t, _, sup) =>
      s"$t: unsupported schemaVersion (supported: ${sup.toVector.sorted.mkString(", ")})"
    case SchemaVersionMismatch(t, _, _)    => s"$t: provenance.schemaVersion does not match"
    case ConfidenceOutOfRange(f, _)        => s"$f: confidence is outside [0, 1]"
    case MalformedStableId(f, _, expected) => s"$f: must be a well-formed $expected"
    case StableIdMismatch(f, _, _)         => s"$f: does not match the stable ID of the record"
    case NonCanonicalPairOrder(f, _, _)    => s"$f: pair is not in canonical order"
    case SelfPair(f, _)                    => s"$f: self-pair is not allowed"
    case InvalidTimeWindow(f, _, _)        => s"$f: start year is after end year"
    case BlankField(f)                     => s"$f: must not be blank"
    case InvalidField(f, reason)           => s"$f: $reason"
    case MalformedJson(t, _)               => s"$t: malformed JSON"

  /** One problem from validation errors: their value-free messages, joined and bounded to
    * [[ApiError.MaxMessageChars]].
    */
  def fromValidation(code: ApiErrorCode, errors: Vector[ValidationError]): ApiProblem =
    ApiProblem(code, ApiError.bounded(errors.map(safeMessage).distinct.mkString("; ")))

/** The error body of every non-2xx response (api-error-v1), with the course spec's fields `error`,
  * `message`, `traceId`, and `retryable`. No provenance: it describes a request, not data.
  *
  * @param message
  *   1 to [[ApiError.MaxMessageChars]] characters, no control or format characters, nothing
  *   key-shaped ([[LlmFailureDetail.looksSecret]]); it never echoes request values.
  * @param traceId
  *   the request's trace ID ([[TraceIds.Form]]), also returned in the response headers.
  * @param retryable
  *   equals `error.retryable`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ApiError(
    schemaVersion: String,
    error: ApiErrorCode,
    message: String,
    traceId: String,
    retryable: Boolean
) derives ReadWriter:
  def httpStatus: Int = error.httpStatus

object ApiError:
  given WireContract[ApiError] =
    WireContract("ApiError", SchemaVersions.ApiError, false, validate)

  val MaxMessageChars: Int = 300

  def of(code: ApiErrorCode, message: String, traceId: String): ApiError =
    ApiError(SchemaVersions.ApiError, code, bounded(message), traceId, code.retryable)

  /** `message` cut to [[MaxMessageChars]] characters (at a code-point boundary), control and format
    * characters replaced by spaces.
    */
  def bounded(message: String): String =
    val clean = Option(message).getOrElse("").map(ch => if badChar(ch) then ' ' else ch).trim
    Text.truncate(if clean.isEmpty then "error" else clean, MaxMessageChars)

  private def badChar(ch: Char): Boolean =
    ch.isControl || Character.getType(ch) == Character.FORMAT

  def validate(e: ApiError): Vector[ValidationError] =
    val c = Checks("ApiError")
    c.schema(e.schemaVersion, SchemaVersions.ApiError)
    if e.error == null then c.add(BlankField("error"))
    c.require(
      e.message != null && e.message.trim.nonEmpty && e.message.length <= MaxMessageChars,
      "message",
      s"must be 1 to $MaxMessageChars characters and not blank"
    )
    c.require(
      e.message == null || !e.message.exists(badChar),
      "message",
      "must not contain control or format characters"
    )
    c.require(
      e.message == null || !LlmFailureDetail.looksSecret(e.message),
      "message",
      "must not contain a key-shaped string"
    )
    c.matches("traceId", e.traceId, "trace ID", TraceIds.Form)
    if e.error != null then
      c.require(e.retryable == e.error.retryable, "retryable", s"must be ${e.error.retryable}")
    c.result

/** Trace and request IDs. A request's trace ID is the W3C `traceparent` trace-id when the header is
  * valid, else the `X-Request-Id` header when it has [[Form]], else one the service generates (the
  * generator is the service's; it must produce [[Form]]).
  */
object TraceIds:
  /** 1 to 128 letters, digits, `.`, `_`, `:`, `-`, starting with a letter or digit: the same form
    * the audit record and the workflow context use (`WorkflowContext.TraceIdForm`).
    */
  val Form: scala.util.matching.Regex = scholarchain.core.runtime.WorkflowContext.TraceIdForm

  /** The workflow context of a request with trace ID `traceId` (Phase 10 Session B repair 02): what
    * a route or the job worker passes into the workflow so that every audit record it writes
    * carries the trace ID. Left (value-free message) when `traceId` does not have [[Form]].
    */
  def context(traceId: String): Either[String, scholarchain.core.runtime.WorkflowContext] =
    scholarchain.core.runtime.WorkflowContext.traced(traceId)

  private val Traceparent = "([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})".r

  /** The trace-id of a valid W3C `traceparent` header (version not `ff`, trace-id and parent-id not
    * all zeros); None otherwise.
    */
  def fromTraceparent(header: String): Option[String] =
    Option(header).map(_.trim).collect {
      case Traceparent(version, traceId, parentId, _)
          if version != "ff" && traceId.exists(_ != '0') && parentId.exists(_ != '0') =>
        traceId
    }

  /** The `X-Request-Id` header when it has [[Form]] (trimmed); None otherwise. */
  def fromRequestId(header: String): Option[String] =
    Option(header).map(_.trim).filter(Form.matches)

  /** The trace ID of a request from its headers, or None when the service must generate one. */
  def resolve(traceparent: Option[String], requestId: Option[String]): Option[String] =
    traceparent.flatMap(fromTraceparent).orElse(requestId.flatMap(fromRequestId))

/** Identifier forms of the API's runtime IDs (query IDs, job IDs, Idempotency-Key values). They are
  * runtime tokens chosen by the service (or, for idempotency keys, by the client), not stable data
  * IDs.
  */
object ApiIds:
  /** 1 to 128 letters, digits, `.`, `_`, `:`, `-`, starting with a letter or digit. */
  val Form: scala.util.matching.Regex = "[A-Za-z0-9][A-Za-z0-9._:\\-]{0,127}".r

  def isQueryId(s: String): Boolean = s != null && Form.matches(s)
  def isJobId(s: String): Boolean = s != null && Form.matches(s)
  def isIdempotencyKey(s: String): Boolean = s != null && Form.matches(s)

/** API paths (path-based versioning under `/v1`). IDs are written as one percent-encoded path
  * segment ([[ApiPaths.segment]]), so an ID with `/` (a DOI work ID) stays one segment.
  */
object ApiPaths:
  val Version: String = "/v1"
  val Query: String = s"$Version/query"
  val Healthz: String = "/healthz"
  val Readyz: String = "/readyz"
  val Metrics: String = "/metrics"

  def job(jobId: String): String = s"$Version/jobs/${segment(jobId)}"
  def jobResult(jobId: String): String = s"${job(jobId)}/result"
  def explain(queryId: String): String = s"$Version/explain/${segment(queryId)}"
  def queryEvidence(queryId: String): String = s"$Version/queries/${segment(queryId)}/evidence"
  def evidence(evidenceId: String): String = s"$Version/evidence/${segment(evidenceId)}"
  def node(nodeId: String): String = s"$Version/graph/nodes/${segment(nodeId)}"
  def neighbors(nodeId: String): String = s"${node(nodeId)}/neighbors"

  private val Hex = "0123456789ABCDEF"

  /** RFC 3986 `pchar` characters other than percent-encoded bytes. */
  private def keep(b: Int): Boolean =
    (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') ||
      "-._~:@!$&'()*+,;=".indexOf(b) >= 0

  /** `s` as one path segment: UTF-8 bytes outside RFC 3986 `pchar` percent-encoded (upper-case
    * hex).
    */
  def segment(s: String): String =
    val sb = StringBuilder()
    s.getBytes(StandardCharsets.UTF_8).foreach { byte =>
      val b = byte & 0xff
      if keep(b) then sb += b.toChar
      else sb ++= s"%${Hex(b >> 4)}${Hex(b & 0x0f)}"
    }
    sb.result()

  /** The inverse of [[segment]]; None for a raw `/` or non-ASCII character, a malformed escape, or
    * invalid UTF-8. An encoded `/` (`%2F`) decodes to `/` inside the one segment.
    */
  def decodeSegment(s: String): Option[String] =
    val out = java.io.ByteArrayOutputStream()
    var i = 0
    var ok = s != null
    while ok && i < s.length do
      val ch = s.charAt(i)
      if ch == '%' then
        if i + 2 < s.length then
          val h = Character.digit(s.charAt(i + 1), 16)
          val l = Character.digit(s.charAt(i + 2), 16)
          if h < 0 || l < 0 then ok = false else out.write(h * 16 + l)
          i += 3
        else ok = false
      else if ch > 0x7f || ch == '/' then ok = false
      else
        out.write(ch.toInt)
        i += 1
    if !ok then None
    else
      val decoder = StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
      try
        val text = decoder.decode(java.nio.ByteBuffer.wrap(out.toByteArray)).toString
        Some(text)
      catch case _: java.nio.charset.CharacterCodingException => None

/** Text helpers shared by the API contracts. */
object Text:
  /** The first `max` characters of `s`, never splitting a surrogate pair. */
  def truncate(s: String, max: Int): String =
    if s.length <= max then s
    else
      val cut = if Character.isHighSurrogate(s.charAt(max - 1)) then max - 1 else max
      s.substring(0, cut)
