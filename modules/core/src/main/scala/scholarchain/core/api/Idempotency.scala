package scholarchain.core.api

import java.time.Instant

import scala.util.Try

import upickle.default.ReadWriter

import scholarchain.core.ids.IdFormats
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** State of an idempotency record.
  *   - IN_PROGRESS: the first request under the key is running.
  *   - COMPLETED: it finished; `responseRef` names the stored response a repeat replays.
  *   - FAILED: it failed with a retryable error and stored no response; a repeat with the same body
  *     may take the key over and run again.
  */
enum IdempotencyState derives ReadWriter:
  case IN_PROGRESS, COMPLETED, FAILED

/** The kind of a stored response a repeat replays. */
enum ResponseKind derives ReadWriter:
  /** A query-answer-v1 (HTTP 200), stored by query ID. */
  case QUERY_ANSWER

  /** A query-accepted-v1 (HTTP 202), rebuilt from the query and job IDs. */
  case QUERY_ACCEPTED

/** A reference to the response of a completed request: enough to return the same response again.
  *
  * @param httpStatus
  *   200 for QUERY_ANSWER, 202 for QUERY_ACCEPTED.
  * @param jobId
  *   present exactly for QUERY_ACCEPTED.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ResponseRef(
    kind: ResponseKind,
    httpStatus: Int,
    queryId: String,
    jobId: Option[String]
) derives ReadWriter

object ResponseRef:
  def answer(queryId: String): ResponseRef =
    ResponseRef(ResponseKind.QUERY_ANSWER, 200, queryId, None)

  def accepted(queryId: String, jobId: String): ResponseRef =
    ResponseRef(ResponseKind.QUERY_ACCEPTED, 202, queryId, Some(jobId))

/** What a request with an Idempotency-Key must do, given the record stored under the key. */
enum IdempotencyDecision:
  /** No live record (none, or expired): create an IN_PROGRESS record (conditionally) and run. */
  case Proceed

  /** COMPLETED with the same request hash: return the stored response again. */
  case Replay(ref: ResponseRef)

  /** IN_PROGRESS with the same request hash: 409 IDEMPOTENCY_IN_PROGRESS (retryable). */
  case InProgress

  /** FAILED with the same request hash: take the record over (conditionally) and run again. */
  case Retry

  /** A live record with a different request hash: 409 IDEMPOTENCY_CONFLICT. */
  case Conflict

/** One idempotency record (idempotency-record-v1), keyed by the client's Idempotency-Key. The
  * request hash is [[QueryRequest.requestHash]] (canonical JSON), so only a semantically different
  * body conflicts. The query ID is created with the record, before the workflow starts. No
  * provenance: it describes a request, not data.
  *
  * @param responseRef
  *   present exactly when COMPLETED.
  * @param expiresAt
  *   `createdAt + api.idempotencyTtlSeconds`; after it the record is dead and the key is free.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class IdempotencyRecord(
    schemaVersion: String,
    idempotencyKey: String,
    requestHash: String,
    state: IdempotencyState,
    queryId: String,
    responseRef: Option[ResponseRef],
    createdAt: String,
    updatedAt: String,
    expiresAt: String
) derives ReadWriter:
  /** True while `now` is before `expiresAt` (an unparseable expiry counts as expired). */
  def live(now: Instant): Boolean =
    Try(Instant.parse(expiresAt)).toOption.exists(now.isBefore)

  private def at(now: Instant): String =
    Try(Instant.parse(updatedAt)).toOption.filter(_.isAfter(now)).getOrElse(now).toString

  /** IN_PROGRESS -> COMPLETED with the response to replay. */
  def complete(ref: ResponseRef, now: Instant): Either[String, IdempotencyRecord] =
    if state != IdempotencyState.IN_PROGRESS then
      Left(s"only an IN_PROGRESS record completes, not $state")
    else if ref == null || ref.queryId != queryId then Left("the response belongs to another query")
    else
      Right(copy(state = IdempotencyState.COMPLETED, responseRef = Some(ref), updatedAt = at(now)))

  /** IN_PROGRESS -> FAILED (a retryable failure; no response is stored). */
  def failed(now: Instant): Either[String, IdempotencyRecord] =
    if state != IdempotencyState.IN_PROGRESS then
      Left(s"only an IN_PROGRESS record fails, not $state")
    else Right(copy(state = IdempotencyState.FAILED, updatedAt = at(now)))

  /** FAILED -> IN_PROGRESS (a repeat with the same body takes the key over). */
  def retry(now: Instant): Either[String, IdempotencyRecord] =
    if state != IdempotencyState.FAILED then Left(s"only a FAILED record is retried, not $state")
    else Right(copy(state = IdempotencyState.IN_PROGRESS, updatedAt = at(now)))

object IdempotencyRecord:
  given WireContract[IdempotencyRecord] =
    WireContract("IdempotencyRecord", SchemaVersions.IdempotencyRecord, false, validate)

  /** A new IN_PROGRESS record that expires `ttlSeconds` after `now`. */
  def inProgress(
      key: String,
      requestHash: String,
      queryId: String,
      now: Instant,
      ttlSeconds: Long
  ): IdempotencyRecord =
    IdempotencyRecord(
      SchemaVersions.IdempotencyRecord,
      key,
      requestHash,
      IdempotencyState.IN_PROGRESS,
      queryId,
      None,
      now.toString,
      now.toString,
      now.plusSeconds(ttlSeconds).toString
    )

  /** The decision for a request with `requestHash` when `existing` is stored under its key. */
  def decide(
      existing: Option[IdempotencyRecord],
      requestHash: String,
      now: Instant
  ): IdempotencyDecision =
    existing.filter(_.live(now)) match
      case None                                    => IdempotencyDecision.Proceed
      case Some(r) if r.requestHash != requestHash => IdempotencyDecision.Conflict
      case Some(r)                                 =>
        r.state match
          case IdempotencyState.COMPLETED =>
            r.responseRef.fold(IdempotencyDecision.InProgress)(IdempotencyDecision.Replay(_))
          case IdempotencyState.IN_PROGRESS => IdempotencyDecision.InProgress
          case IdempotencyState.FAILED      => IdempotencyDecision.Retry

  private def instant(s: String): Option[Instant] =
    Option(s).flatMap(x => Try(Instant.parse(x)).toOption)

  def validate(r: IdempotencyRecord): Vector[ValidationError] =
    val c = Checks("IdempotencyRecord")
    c.schema(r.schemaVersion, SchemaVersions.IdempotencyRecord)
    c.matches("idempotencyKey", r.idempotencyKey, "Idempotency-Key", ApiIds.Form)
    c.matches("requestHash", r.requestHash, "sha256 hash", IdFormats.TextHashForm)
    c.matches("queryId", r.queryId, "query ID", ApiIds.Form)
    if r.state == null then c.add(BlankField("state"))
    if r.responseRef == null then
      c.add(BlankField("responseRef"))
      return c.result
    if r.state != null then
      c.require(
        r.responseRef.isDefined == (r.state == IdempotencyState.COMPLETED),
        "responseRef",
        "is present exactly when COMPLETED"
      )
    r.responseRef.foreach { ref =>
      if ref == null || ref.kind == null || ref.jobId == null then c.add(BlankField("responseRef"))
      else
        c.require(ref.queryId == r.queryId, "responseRef.queryId", "must be the record's queryId")
        ref.kind match
          case ResponseKind.QUERY_ANSWER =>
            c.require(ref.httpStatus == 200, "responseRef.httpStatus", "QUERY_ANSWER is 200")
            c.require(ref.jobId.isEmpty, "responseRef.jobId", "QUERY_ANSWER has no job")
          case ResponseKind.QUERY_ACCEPTED =>
            c.require(ref.httpStatus == 202, "responseRef.httpStatus", "QUERY_ACCEPTED is 202")
            c.require(ref.jobId.isDefined, "responseRef.jobId", "QUERY_ACCEPTED names its job")
            ref.jobId.foreach(c.matches("responseRef.jobId", _, "job ID", ApiIds.Form))
    }
    val created = instant(r.createdAt)
    val updated = instant(r.updatedAt)
    val expires = instant(r.expiresAt)
    Vector("createdAt" -> created, "updatedAt" -> updated, "expiresAt" -> expires).foreach {
      (f, v) => if v.isEmpty then c.add(InvalidField(f, "must be an ISO-8601 instant"))
    }
    for cr <- created; up <- updated do
      c.require(!up.isBefore(cr), "updatedAt", "must not be before createdAt")
    for cr <- created; ex <- expires do
      c.require(ex.isAfter(cr), "expiresAt", "must be after createdAt")
    c.result
