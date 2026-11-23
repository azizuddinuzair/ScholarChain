package scholarchain.storage.service

import java.time.Instant

import scala.annotation.tailrec
import scala.util.Try

import upickle.default.{read, write, ReadWriter}

import scholarchain.core.api.{
  ApiError,
  ApiIds,
  IdempotencyDecision,
  IdempotencyRecord,
  IdempotencyState,
  JobRecord,
  JobState,
  QueryAnswer,
  ResponseRef
}
import scholarchain.core.validation.ValidationError
import scholarchain.storage.Retrier

/** Bound on read-decide-write rounds of one store call when concurrent writers keep winning the
  * conditional write; after it the call fails with CONTENDED (retryable).
  */
private[service] val MaxContentionRounds: Int = 4

private[service] def parseRecord[A: ReadWriter](
    what: String,
    body: String,
    validate: A => Vector[ValidationError]
): Either[StoreError, A] =
  Try(read[A](body)).toOption
    .filter(a => validate(a).isEmpty)
    .toRight(StoreError.corrupt(s"$what: a stored record fails its wire contract"))

private[service] def checkRecord[A](
    what: String,
    a: A,
    validate: A => Vector[ValidationError]
): Either[StoreError, A] =
  val errors = validate(a)
  if errors.isEmpty then Right(a)
  else Left(StoreError.invalid(s"$what: ${errors.map(_.message).mkString("; ")}"))

private[service] def epochSeconds(iso: String): Long =
  Try(Instant.parse(iso).getEpochSecond).getOrElse(0L)

// ---- Idempotency ---------------------------------------------------------------------------

/** The outcome of claiming an Idempotency-Key. */
enum IdempotencyClaim:
  /** This request now owns the key (a new IN_PROGRESS record, or an expired or FAILED record taken
    * over by a conditional write). Run the request under `record.queryId` (a FAILED record taken
    * over keeps its original query ID), then call `complete` or `fail`.
    */
  case Created(record: IdempotencyRecord)

  /** COMPLETED with the same request hash: return the stored response `ref` again. */
  case Replay(record: IdempotencyRecord, ref: ResponseRef)

  /** IN_PROGRESS with the same request hash: 409 IDEMPOTENCY_IN_PROGRESS (retryable). */
  case InProgress(record: IdempotencyRecord)

  /** A live record with a different request hash: 409 IDEMPOTENCY_CONFLICT. */
  case Conflict

/** Port: idempotency records (idempotency-record-v1), keyed by the client's Idempotency-Key. Every
  * write is conditional (create-if-absent or replace-if-version-matches), so two concurrent
  * requests with the same key can never both own it. The decision rules are core's
  * [[IdempotencyRecord.decide]].
  */
trait IdempotencyStore:
  /** Claims `key` for a request with `requestHash`; `queryId` is used when a new record is created.
    */
  def claim(
      key: String,
      requestHash: String,
      queryId: String,
      now: Instant
  ): Either[StoreError, IdempotencyClaim]

  /** IN_PROGRESS -> COMPLETED with the response to replay (repeating it with the same `ref` returns
    * the record unchanged).
    */
  def complete(key: String, ref: ResponseRef, now: Instant): Either[StoreError, IdempotencyRecord]

  /** IN_PROGRESS -> FAILED after a retryable failure; a repeat may take the key over. */
  def fail(key: String, now: Instant): Either[StoreError, IdempotencyRecord]

  def get(key: String): Either[StoreError, Option[IdempotencyRecord]]

object IdempotencyStore:
  /** The store over a [[VersionedTable]] (local file, DynamoDB, or in-memory) with `ttlSeconds` =
    * `api.idempotencyTtlSeconds`.
    */
  def over(table: VersionedTable, retrier: Retrier, ttlSeconds: Long): IdempotencyStore =
    VersionedIdempotencyStore(VersionedOps(table, retrier, "idempotency store"), ttlSeconds)

private final class VersionedIdempotencyStore(ops: VersionedOps, ttlSeconds: Long)
    extends IdempotencyStore:
  private val What = "idempotency store"

  private def checkKey(key: String): Either[StoreError, Unit] =
    if ApiIds.isIdempotencyKey(key) then Right(())
    else Left(StoreError.invalid(s"$What: malformed Idempotency-Key"))

  private def load(key: String): Either[StoreError, Option[(VersionedItem, IdempotencyRecord)]] =
    ops.read(key).flatMap {
      case None    => Right(None)
      case Some(i) =>
        parseRecord[IdempotencyRecord](What, i.body, IdempotencyRecord.validate).flatMap(r =>
          if r.idempotencyKey != key then Left(StoreError.corrupt(s"$What: key mismatch"))
          else Right(Some((i, r)))
        )
    }

  private def put(
      existing: Option[VersionedItem],
      r: IdempotencyRecord
  ): Either[StoreError, Boolean] =
    checkRecord(What, r, IdempotencyRecord.validate).flatMap { _ =>
      val body = write(r)
      val exp = epochSeconds(r.expiresAt)
      existing match
        case None    => ops.create(r.idempotencyKey, body, exp)
        case Some(i) => ops.replace(r.idempotencyKey, body, exp, i.version)
    }

  def claim(
      key: String,
      requestHash: String,
      queryId: String,
      now: Instant
  ): Either[StoreError, IdempotencyClaim] =
    @tailrec def round(n: Int): Either[StoreError, IdempotencyClaim] =
      if n > MaxContentionRounds then Left(StoreError.contended(s"$What: key contended"))
      else
        val step: Either[StoreError, Option[IdempotencyClaim]] = load(key).flatMap { current =>
          IdempotencyRecord.decide(current.map(_._2), requestHash, now) match
            case IdempotencyDecision.Proceed =>
              val fresh = IdempotencyRecord.inProgress(key, requestHash, queryId, now, ttlSeconds)
              put(current.map(_._1), fresh).map(ok =>
                Option.when(ok)(IdempotencyClaim.Created(fresh))
              )
            case IdempotencyDecision.Retry =>
              val (item, r) = current.get
              r.retry(now) match
                case Left(e)        => Left(StoreError.invalid(s"$What: $e"))
                case Right(retried) =>
                  put(Some(item), retried).map(ok =>
                    Option.when(ok)(IdempotencyClaim.Created(retried))
                  )
            case IdempotencyDecision.Replay(ref) =>
              Right(Some(IdempotencyClaim.Replay(current.get._2, ref)))
            case IdempotencyDecision.InProgress =>
              Right(Some(IdempotencyClaim.InProgress(current.get._2)))
            case IdempotencyDecision.Conflict => Right(Some(IdempotencyClaim.Conflict))
        }
        step match
          case Left(e)        => Left(e)
          case Right(Some(c)) => Right(c)
          case Right(None)    => round(n + 1)
    checkKey(key).flatMap(_ => round(1))

  private def transition(key: String)(
      done: IdempotencyRecord => Boolean,
      change: IdempotencyRecord => Either[String, IdempotencyRecord]
  ): Either[StoreError, IdempotencyRecord] =
    @tailrec def round(n: Int): Either[StoreError, IdempotencyRecord] =
      if n > MaxContentionRounds then Left(StoreError.contended(s"$What: key contended"))
      else
        val step: Either[StoreError, Option[IdempotencyRecord]] = load(key).flatMap {
          case None                    => Left(StoreError.notFound(s"$What: no record for the key"))
          case Some((_, r)) if done(r) => Right(Some(r))
          case Some((item, r))         =>
            change(r) match
              case Left(e)        => Left(StoreError.invalid(s"$What: $e"))
              case Right(updated) => put(Some(item), updated).map(ok => Option.when(ok)(updated))
        }
        step match
          case Left(e)        => Left(e)
          case Right(Some(r)) => Right(r)
          case Right(None)    => round(n + 1)
    checkKey(key).flatMap(_ => round(1))

  def complete(key: String, ref: ResponseRef, now: Instant): Either[StoreError, IdempotencyRecord] =
    transition(key)(
      r => r.state == IdempotencyState.COMPLETED && r.responseRef.contains(ref),
      _.complete(ref, now)
    )

  def fail(key: String, now: Instant): Either[StoreError, IdempotencyRecord] =
    transition(key)(_.state == IdempotencyState.FAILED, _.failed(now))

  def get(key: String): Either[StoreError, Option[IdempotencyRecord]] =
    checkKey(key).flatMap(_ => load(key).map(_.map(_._2)))

// ---- Jobs ----------------------------------------------------------------------------------

enum JobCreate:
  /** The QUEUED record is stored (written now, or the identical record was already stored). */
  case Created(record: JobRecord)

  /** A different record already has the job ID; nothing was written. */
  case Exists(current: JobRecord)

enum JobUpdate:
  /** The transition was written conditionally (or had already been written by this same change).
    */
  case Applied(record: JobRecord)

  /** The change is not allowed from the current record (for example claiming a SUCCEEDED job);
    * nothing was written.
    */
  case Refused(reason: String, current: JobRecord)

/** Port: job records (job-record-v1). Every transition is a conditional write against the version
  * read, and must be one of core's [[JobState.canTransition]] moves (QUEUED->RUNNING,
  * RUNNING->RUNNING on re-delivery, RUNNING->SUCCEEDED|FAILED, QUEUED->FAILED on dead-letter), so
  * two workers can never both move a job, and a terminal job never changes. The job ID, query ID,
  * request hash, and creation time never change.
  */
trait JobStore:
  /** Writes a new QUEUED record (create-if-absent). */
  def create(record: JobRecord): Either[StoreError, JobCreate]

  def get(jobId: String): Either[StoreError, Option[JobRecord]]

  /** Applies `change` to the current record and writes the result conditionally (re-reading and
    * re-applying when another writer won, up to a bound). NOT_FOUND when no record exists.
    */
  def update(
      jobId: String,
      change: JobRecord => Either[String, JobRecord]
  ): Either[StoreError, JobUpdate]

  /** QUEUED -> RUNNING, or RUNNING -> RUNNING on re-delivery (attempts + 1). A RUNNING job is taken
    * over only when its last update is at least `runningStaleAfter` old (pass the queue's
    * visibility timeout): a fresher RUNNING job is being run by another worker (a duplicate
    * delivery), and the claim is Refused.
    */
  def claim(
      jobId: String,
      now: Instant,
      runningStaleAfter: java.time.Duration
  ): Either[StoreError, JobUpdate] =
    update(
      jobId,
      r =>
        val fresh = r.state == JobState.RUNNING &&
          Try(Instant.parse(r.updatedAt)).toOption.exists(u =>
            now.isBefore(u.plus(runningStaleAfter))
          )
        if fresh then Left("the job is running in another worker") else r.claim(now)
    )

  def reportStage(jobId: String, stage: String, now: Instant): Either[StoreError, JobUpdate] =
    update(jobId, _.withStage(stage, now))

  /** RUNNING -> SUCCEEDED (store the answer in [[QueryAnswerStore]] first). */
  def succeed(jobId: String, now: Instant): Either[StoreError, JobUpdate] =
    update(jobId, _.succeed(now))

  /** RUNNING -> FAILED, or QUEUED -> FAILED for a dead-lettered message. */
  def fail(jobId: String, error: ApiError, now: Instant): Either[StoreError, JobUpdate] =
    update(jobId, _.fail(error, now))

object JobStore:
  /** Partition key of a job record in the jobs table. */
  def keyOf(jobId: String): String = s"job#$jobId"

  /** The store over a [[VersionedTable]] with `ttlSeconds` = `jobs.recordTtlSeconds`. */
  def over(table: VersionedTable, retrier: Retrier, ttlSeconds: Long): JobStore =
    VersionedJobStore(VersionedOps(table, retrier, "job store"), ttlSeconds)

private final class VersionedJobStore(ops: VersionedOps, ttlSeconds: Long) extends JobStore:
  private val What = "job store"

  private def checkId(jobId: String): Either[StoreError, Unit] =
    if ApiIds.isJobId(jobId) then Right(())
    else Left(StoreError.invalid(s"$What: malformed job ID"))

  private def load(jobId: String): Either[StoreError, Option[(VersionedItem, JobRecord)]] =
    ops.read(JobStore.keyOf(jobId)).flatMap {
      case None    => Right(None)
      case Some(i) =>
        parseRecord[JobRecord](What, i.body, JobRecord.validate).flatMap(r =>
          if r.jobId != jobId then Left(StoreError.corrupt(s"$What: job ID mismatch"))
          else Right(Some((i, r)))
        )
    }

  def create(record: JobRecord): Either[StoreError, JobCreate] =
    for
      r <- checkRecord(What, record, JobRecord.validate)
      _ <- Either.cond(r.state == JobState.QUEUED, (), StoreError.invalid(s"$What: not QUEUED"))
      exp = epochSeconds(r.createdAt) + ttlSeconds
      ok <- ops.create(JobStore.keyOf(r.jobId), write(r), exp)
      out <-
        if ok then Right(JobCreate.Created(r))
        else
          load(r.jobId).flatMap {
            case Some((_, current)) if current == r => Right(JobCreate.Created(r))
            case Some((_, current))                 => Right(JobCreate.Exists(current))
            case None => Left(StoreError.contended(s"$What: create lost without a record"))
          }
    yield out

  def get(jobId: String): Either[StoreError, Option[JobRecord]] =
    checkId(jobId).flatMap(_ => load(jobId).map(_.map(_._2)))

  /** Why `next` is not an allowed successor of `prev`, if it is not. */
  private def refusal(prev: JobRecord, next: JobRecord): Option[String] =
    if next.jobId != prev.jobId || next.queryId != prev.queryId ||
      next.requestHash != prev.requestHash || next.createdAt != prev.createdAt
    then Some("a change may not alter the job's identity")
    else if next.state != prev.state && !JobState.canTransition(prev.state, next.state) then
      Some(s"job state cannot move from ${prev.state} to ${next.state}")
    else if prev.state.terminal then Some(s"a ${prev.state} job never changes")
    else JobRecord.validate(next).headOption.map(_.message)

  def update(
      jobId: String,
      change: JobRecord => Either[String, JobRecord]
  ): Either[StoreError, JobUpdate] =
    @tailrec def round(n: Int): Either[StoreError, JobUpdate] =
      if n > MaxContentionRounds then Left(StoreError.contended(s"$What: job contended"))
      else
        val step: Either[StoreError, Option[JobUpdate]] = load(jobId).flatMap {
          case None            => Left(StoreError.notFound(s"$What: no such job"))
          case Some((item, r)) =>
            change(r) match
              case Left(reason) => Right(Some(JobUpdate.Refused(reason, r)))
              case Right(next)  =>
                refusal(r, next) match
                  case Some(reason) => Right(Some(JobUpdate.Refused(reason, r)))
                  case None         =>
                    ops
                      .replace(
                        JobStore.keyOf(jobId),
                        write(next),
                        item.expiresAtEpochSeconds,
                        item.version
                      )
                      .map(ok => Option.when(ok)(JobUpdate.Applied(next)))
        }
        step match
          case Left(e)        => Left(e)
          case Right(Some(u)) => Right(u)
          case Right(None)    => round(n + 1)
    checkId(jobId).flatMap(_ => round(1))

// ---- Answers -------------------------------------------------------------------------------

enum AnswerPut:
  /** The answer is stored (written now, or the identical answer was already stored: a repeated put
    * is idempotent).
    */
  case Stored

  /** A different answer is stored under the query ID; nothing was written (never overwritten). */
  case Conflict

/** Port: query answers (query-answer-v1) by query ID, write-once: the response a synchronous query
  * replays under its Idempotency-Key and `GET /v1/jobs/{jobId}/result` returns. Kept in the jobs
  * table under `answer#<queryId>`. An answer larger than [[VersionedTable.MaxBodyBytes]] is refused
  * (INVALID).
  */
trait QueryAnswerStore:
  def put(answer: QueryAnswer, now: Instant): Either[StoreError, AnswerPut]
  def get(queryId: String): Either[StoreError, Option[QueryAnswer]]

object QueryAnswerStore:
  def keyOf(queryId: String): String = s"answer#$queryId"

  /** The store over a [[VersionedTable]]; answers expire `ttlSeconds` (`jobs.recordTtlSeconds`)
    * after they are stored.
    */
  def over(table: VersionedTable, retrier: Retrier, ttlSeconds: Long): QueryAnswerStore =
    VersionedAnswerStore(VersionedOps(table, retrier, "answer store"), ttlSeconds)

private final class VersionedAnswerStore(ops: VersionedOps, ttlSeconds: Long)
    extends QueryAnswerStore:
  private val What = "answer store"

  def put(answer: QueryAnswer, now: Instant): Either[StoreError, AnswerPut] =
    for
      a <- checkRecord(What, answer, QueryAnswer.validate)
      body = write(a)
      ok <- ops.create(QueryAnswerStore.keyOf(a.queryId), body, now.getEpochSecond + ttlSeconds)
      out <-
        if ok then Right(AnswerPut.Stored)
        else
          ops.read(QueryAnswerStore.keyOf(a.queryId)).map {
            case Some(i) if i.body == body => AnswerPut.Stored
            case _                         => AnswerPut.Conflict
          }
    yield out

  def get(queryId: String): Either[StoreError, Option[QueryAnswer]] =
    if !ApiIds.isQueryId(queryId) then Left(StoreError.invalid(s"$What: malformed query ID"))
    else
      ops.read(QueryAnswerStore.keyOf(queryId)).flatMap {
        case None    => Right(None)
        case Some(i) =>
          parseRecord[QueryAnswer](What, i.body, QueryAnswer.validate).flatMap(a =>
            if a.queryId != queryId then Left(StoreError.corrupt(s"$What: query ID mismatch"))
            else Right(Some(a))
          )
      }
