package scholarchain.core.api

import java.time.Instant

import scala.util.Try

import upickle.default.ReadWriter

import scholarchain.core.ids.IdFormats
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** State of an asynchronous query job. Allowed transitions ([[JobState.canTransition]]):
  *   - QUEUED -> RUNNING: a worker received the message and claimed the job;
  *   - RUNNING -> RUNNING: the message was received again after its visibility timeout (a worker
  *     died); the claim increases `attempts`;
  *   - RUNNING -> SUCCEEDED, RUNNING -> FAILED: the workflow finished;
  *   - QUEUED -> FAILED: the message went to the dead-letter path before any run finished.
  *
  * SUCCEEDED and FAILED are terminal.
  */
enum JobState derives ReadWriter:
  case QUEUED, RUNNING, SUCCEEDED, FAILED

  def terminal: Boolean = this == JobState.SUCCEEDED || this == JobState.FAILED

object JobState:
  def canTransition(from: JobState, to: JobState): Boolean = (from, to) match
    case (QUEUED, RUNNING) | (RUNNING, RUNNING) | (RUNNING, SUCCEEDED) | (RUNNING, FAILED) |
        (QUEUED, FAILED) =>
      true
    case _ => false

/** An asynchronous query job (job-record-v1), as `GET /v1/jobs/{jobId}` returns it and the job
  * store holds it. No provenance: it describes a request's processing, not data.
  *
  * @param stage
  *   the workflow stage last reported (upper-case name, for example `CLAIM_VERIFICATION`); None
  *   before a worker reports one.
  * @param attempts
  *   times a worker claimed the job (0 while QUEUED and never claimed).
  * @param createdAt
  *   ISO-8601 instant of acceptance; `updatedAt` is never earlier.
  * @param resultUrl
  *   `GET /v1/jobs/{jobId}/result`; present exactly when SUCCEEDED.
  * @param error
  *   the typed error; present exactly when FAILED.
  * @param requestHash
  *   [[QueryRequest.requestHash]] of the request the job runs.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class JobRecord(
    schemaVersion: String,
    jobId: String,
    queryId: String,
    state: JobState,
    stage: Option[String],
    attempts: Int,
    createdAt: String,
    updatedAt: String,
    resultUrl: Option[String],
    error: Option[ApiError],
    requestHash: String
) derives ReadWriter:
  private def at(now: Instant): String =
    val prev = Try(Instant.parse(updatedAt)).toOption
    prev.filter(_.isAfter(now)).getOrElse(now).toString

  private def move(to: JobState, now: Instant)(
      f: JobRecord => JobRecord
  ): Either[String, JobRecord] =
    if JobState.canTransition(state, to) then Right(f(copy(state = to, updatedAt = at(now))))
    else Left(s"job state cannot move from $state to $to")

  /** A worker claims the job (QUEUED -> RUNNING, or RUNNING -> RUNNING on re-delivery). */
  def claim(now: Instant): Either[String, JobRecord] =
    move(JobState.RUNNING, now)(r => r.copy(attempts = attempts + 1))

  /** The running workflow reports a stage (no state change). */
  def withStage(stage: String, now: Instant): Either[String, JobRecord] =
    if state != JobState.RUNNING then Left(s"only a RUNNING job reports a stage, not $state")
    else if stage == null || !JobRecord.StageForm.matches(stage) then Left("malformed stage")
    else Right(copy(stage = Some(stage), updatedAt = at(now)))

  /** The workflow finished with an answer (RUNNING -> SUCCEEDED). */
  def succeed(now: Instant): Either[String, JobRecord] =
    move(JobState.SUCCEEDED, now)(r => r.copy(resultUrl = Some(ApiPaths.jobResult(jobId))))

  /** The job failed (RUNNING -> FAILED, or QUEUED -> FAILED on dead-letter). */
  def fail(error: ApiError, now: Instant): Either[String, JobRecord] =
    move(JobState.FAILED, now)(r => r.copy(error = Some(error)))

object JobRecord:
  given WireContract[JobRecord] =
    WireContract("JobRecord", SchemaVersions.JobRecord, false, validate)

  /** Stage names: upper-case letters, digits, `_`, starting with a letter. */
  val StageForm: scala.util.matching.Regex = "[A-Z][A-Z0-9_]{0,63}".r

  /** A new QUEUED job. */
  def queued(jobId: String, queryId: String, requestHash: String, now: Instant): JobRecord =
    JobRecord(
      SchemaVersions.JobRecord,
      jobId,
      queryId,
      JobState.QUEUED,
      None,
      0,
      now.toString,
      now.toString,
      None,
      None,
      requestHash
    )

  private def instant(s: String): Option[Instant] =
    Option(s).flatMap(x => Try(Instant.parse(x)).toOption)

  def validate(r: JobRecord): Vector[ValidationError] =
    val c = Checks("JobRecord")
    c.schema(r.schemaVersion, SchemaVersions.JobRecord)
    c.matches("jobId", r.jobId, "job ID", ApiIds.Form)
    c.matches("queryId", r.queryId, "query ID", ApiIds.Form)
    c.matches("requestHash", r.requestHash, "sha256 hash", IdFormats.TextHashForm)
    if r.state == null then c.add(BlankField("state"))
    if r.stage == null || r.resultUrl == null || r.error == null then
      c.add(BlankField("an optional field is JVM null"))
      return c.result
    r.stage.foreach(s => c.matches("stage", s, "stage name", StageForm))
    c.require(r.attempts >= 0, "attempts", "must be >= 0")
    if r.state == JobState.RUNNING then
      c.require(r.attempts >= 1, "attempts", "a RUNNING job was claimed")
    val created = instant(r.createdAt)
    val updated = instant(r.updatedAt)
    if created.isEmpty then c.add(InvalidField("createdAt", "must be an ISO-8601 instant"))
    if updated.isEmpty then c.add(InvalidField("updatedAt", "must be an ISO-8601 instant"))
    for cr <- created; up <- updated do
      c.require(!up.isBefore(cr), "updatedAt", "must not be before createdAt")
    if r.state != null then
      c.require(
        r.resultUrl.isDefined == (r.state == JobState.SUCCEEDED),
        "resultUrl",
        "is present exactly when the job SUCCEEDED"
      )
      c.require(
        r.error.isDefined == (r.state == JobState.FAILED),
        "error",
        "is present exactly when the job FAILED"
      )
    if r.jobId != null then
      r.resultUrl.foreach(u =>
        c.require(u == ApiPaths.jobResult(r.jobId), "resultUrl", "must be the job's result path")
      )
    r.error.foreach(e =>
      if e == null then c.add(BlankField("error"))
      else ApiError.validate(e).foreach(x => c.add(InvalidField("error", x.message)))
    )
    c.result

/** The job queue message (job-message-v1): what the query API enqueues and the job worker consumes.
  * It carries the full request, so the worker needs no other store to run it.
  *
  * @param traceId
  *   the trace ID of the accepting request; the worker propagates it into the workflow and audit.
  * @param requestHash
  *   [[QueryRequest.requestHash]] of `request` (validation recomputes it).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class JobMessage(
    schemaVersion: String,
    jobId: String,
    queryId: String,
    traceId: String,
    requestHash: String,
    request: QueryRequest,
    enqueuedAt: String
) derives ReadWriter

object JobMessage:
  given WireContract[JobMessage] =
    WireContract("JobMessage", SchemaVersions.JobMessage, false, validate)

  def of(
      jobId: String,
      queryId: String,
      traceId: String,
      request: QueryRequest,
      now: Instant
  ): JobMessage =
    JobMessage(
      SchemaVersions.JobMessage,
      jobId,
      queryId,
      traceId,
      QueryRequest.requestHash(request),
      request,
      now.toString
    )

  def validate(m: JobMessage): Vector[ValidationError] =
    val c = Checks("JobMessage")
    c.schema(m.schemaVersion, SchemaVersions.JobMessage)
    c.matches("jobId", m.jobId, "job ID", ApiIds.Form)
    c.matches("queryId", m.queryId, "query ID", ApiIds.Form)
    c.matches("traceId", m.traceId, "trace ID", TraceIds.Form)
    c.matches("requestHash", m.requestHash, "sha256 hash", IdFormats.TextHashForm)
    if Option(m.enqueuedAt).flatMap(s => Try(Instant.parse(s)).toOption).isEmpty then
      c.add(InvalidField("enqueuedAt", "must be an ISO-8601 instant"))
    if m.request == null then c.add(BlankField("request"))
    else
      val errors = QueryRequest.validate(m.request)
      errors.foreach(e => c.add(InvalidField("request", ApiProblem.safeMessage(e))))
      if errors.isEmpty then
        c.require(
          m.requestHash == QueryRequest.requestHash(m.request),
          "requestHash",
          "must be the request's hash"
        )
    c.result
