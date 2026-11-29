package scholarchain.services.app

import java.time.{Duration, Instant}
import java.util.UUID
import java.util.concurrent.{
  CompletableFuture,
  ExecutionException,
  ExecutorService,
  RejectedExecutionException,
  TimeUnit,
  TimeoutException
}

import scholarchain.core.api.*
import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.runtime.AnswerResponse
import scholarchain.services.http.{Http, JsonLog, Response, ServiceMetrics}
import scholarchain.storage.service.{
  AnswerPut,
  IdempotencyClaim,
  JobCreate,
  JobQueue,
  JobUpdate,
  ServiceStores
}

/** The query-api application service: `POST /v1/query`, the job reads, explain, and a query's
  * evidence list. Routes call it after nothing but path and header extraction.
  *
  * `POST /v1/query`:
  *   1. Parse and validate the body (400), check it against the configured limits (422), check the
  *      Idempotency-Key header form (400).
  *   1. With an Idempotency-Key: claim it conditionally. A COMPLETED record with the same request
  *      hash replays the stored response (`Idempotent-Replayed: true`); a different hash is 409
  *      IDEMPOTENCY_CONFLICT; a running one 409 IDEMPOTENCY_IN_PROGRESS.
  *   1. Admission before any work: breakers (503) and the hourly LLM budget (429).
  *   1. `mode=async`: create the QUEUED job record, enqueue the job message, return 202 with
  *      query-accepted-v1.
  *   1. `mode=sync`: run the workflow on the bounded workflow pool and wait at most
  *      `api.synchronousDeadlineMs`. An answer is stored (for replay and explain) and returned with
  *      200. Past the deadline the running workflow is handed to a job: a job record is created and
  *      claimed (RUNNING) on behalf of the running workflow, the job message is enqueued (so a
  *      worker takes over if this process dies before the claim goes stale), the workflow finishes
  *      the job when it completes, and the client gets 202. A handoff that cannot be recorded is
  *      504 WORKFLOW_TIMEOUT.
  *   1. The idempotency record is completed with a reference to the response returned, or marked
  *      FAILED after an error so a repeat may run again.
  */
final class QueryService(
    config: ScholarChainConfig,
    engine: () => Either[ApiProblem, WorkflowEngine],
    stores: ServiceStores,
    queue: JobQueue,
    audit: AuditReader,
    downstream: Downstream,
    workflowPool: ExecutorService,
    metrics: ServiceMetrics,
    log: JsonLog,
    now: () => Instant = () => Instant.now(),
    newId: String => String = p => s"$p-${UUID.randomUUID()}"
):
  private val limits = QueryLimits.from(config.retrieval)
  private val visibility = Duration.ofSeconds(config.jobs.visibilityTimeoutSeconds.toLong)

  // ---- POST /v1/query -------------------------------------------------------------------------

  private def idempotencyKey(header: Option[String]): Either[ApiProblem, Option[String]] =
    header.map(_.trim) match
      case None                                  => Right(None)
      case Some(k) if ApiIds.isIdempotencyKey(k) => Right(Some(k))
      case Some(_)                               =>
        Left(
          ApiProblem(
            ApiErrorCode.INVALID_FIELD,
            "Idempotency-Key must be 1 to 128 letters, digits, '.', '_', ':', '-'"
          )
        )

  def postQuery(
      body: String,
      idempotencyHeader: Option[String],
      traceId: String
  ): Either[ApiProblem, Response] =
    for
      req <- QueryRequest.parse(body)
      _ <- QueryRequest.checkSupported(req, limits).headOption.toLeft(())
      key <- idempotencyKey(idempotencyHeader)
      eng <- engine()
      hash = QueryRequest.requestHash(req)
      response <- key match
        case None    => admitAndRun(eng, req, newId("qry"), None, traceId)
        case Some(k) =>
          downstream.store(stores.idempotency.claim(k, hash, newId("qry"), now())).flatMap {
            case IdempotencyClaim.Created(rec) =>
              admitAndRun(eng, req, rec.queryId, Some(k), traceId)
            case IdempotencyClaim.Replay(_, ref) => replay(ref, traceId)
            case IdempotencyClaim.InProgress(_)  =>
              Left(
                ApiProblem(
                  ApiErrorCode.IDEMPOTENCY_IN_PROGRESS,
                  "a request with this Idempotency-Key is still running; retry later"
                )
              )
            case IdempotencyClaim.Conflict =>
              Left(
                ApiProblem(
                  ApiErrorCode.IDEMPOTENCY_CONFLICT,
                  "this Idempotency-Key was used with a different request body"
                )
              )
          }
    yield response

  private def admitAndRun(
      eng: WorkflowEngine,
      req: QueryRequest,
      queryId: String,
      key: Option[String],
      traceId: String
  ): Either[ApiProblem, Response] =
    val outcome: Either[ApiProblem, (Response, ResponseRef)] =
      eng.admit(req).toLeft(()).flatMap { _ =>
        req.mode match
          case RequestMode.ASYNC =>
            enqueue(req, queryId, traceId)
              .flatMap(acc => accepted(acc).map(_ -> ResponseRef.accepted(acc.queryId, acc.jobId)))
          case RequestMode.SYNC => runSync(eng, req, queryId, traceId)
      }
    key.foreach { k =>
      val recorded = outcome match
        case Right((_, ref)) => downstream.store(stores.idempotency.complete(k, ref, now()))
        case Left(_)         => downstream.store(stores.idempotency.fail(k, now()))
      recorded.left.foreach(p =>
        log.warn(
          traceId,
          "idempotency-record-not-updated",
          "queryId" -> queryId,
          "error" -> p.code.toString
        )
      )
    }
    outcome.map(_._1)

  private def accepted(acc: QueryAccepted): Either[ApiProblem, Response] =
    Response.of(202, acc).map(r => r.copy(headers = r.headers :+ ("Location" -> acc.statusUrl)))

  /** Creates the QUEUED job record and enqueues its message. A failed send marks the job FAILED. */
  private def enqueue(
      req: QueryRequest,
      queryId: String,
      traceId: String
  ): Either[ApiProblem, QueryAccepted] =
    val jobId = newId("job")
    for
      _ <- createJob(jobId, queryId, req)
      _ <- downstream
        .queue(downstream.queueMs)(queue.send(JobMessage.of(jobId, queryId, traceId, req, now())))
        .left
        .map { p =>
          downstream.store(stores.jobs.fail(jobId, p.toError(traceId), now()))
          p
        }
    yield
      metrics.increment("jobs.enqueued")
      log.info(traceId, "job-enqueued", "queryId" -> queryId, "jobId" -> jobId)
      QueryAccepted.of(queryId, jobId)

  private def createJob(
      jobId: String,
      queryId: String,
      req: QueryRequest
  ): Either[ApiProblem, Unit] =
    downstream
      .store(
        stores.jobs.create(JobRecord.queued(jobId, queryId, QueryRequest.requestHash(req), now()))
      )
      .flatMap {
        case JobCreate.Created(_) => Right(())
        case JobCreate.Exists(_)  =>
          Left(ApiProblem(ApiErrorCode.INTERNAL, "a job ID collided with an existing job"))
      }

  private def storeAnswer(a: AnswerResponse, mode: ResponseMode): Either[ApiProblem, QueryAnswer] =
    val qa = QueryAnswer.of(a, mode)
    downstream.store(stores.answers.put(qa, now())).flatMap {
      case AnswerPut.Stored   => Right(qa)
      case AnswerPut.Conflict =>
        Left(ApiProblem(ApiErrorCode.INTERNAL, "a different answer is stored for this query"))
    }

  private def runSync(
      eng: WorkflowEngine,
      req: QueryRequest,
      queryId: String,
      traceId: String
  ): Either[ApiProblem, (Response, ResponseRef)] =
    val started =
      try
        Right(
          CompletableFuture.supplyAsync(() => eng.run(queryId, req, traceId), workflowPool)
        )
      catch
        case _: RejectedExecutionException =>
          Left(ApiProblem(ApiErrorCode.NOT_READY, "the workflow pool is full; retry later"))
    started.flatMap { cf =>
      val waited =
        try Right(cf.get(config.api.synchronousDeadlineMs, TimeUnit.MILLISECONDS))
        catch
          case _: TimeoutException   => Left(None)
          case _: ExecutionException =>
            Left(Some(ApiProblem(ApiErrorCode.INTERNAL, "the query workflow failed unexpectedly")))
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            Left(Some(ApiProblem(ApiErrorCode.INTERNAL, "the request was interrupted")))
      waited match
        case Right(Right(answer)) =>
          for
            qa <- storeAnswer(answer, ResponseMode.SYNCHRONOUS)
            r <- Response.of(200, qa)
          yield r -> ResponseRef.answer(queryId)
        case Right(Left(problem)) => Left(problem)
        case Left(Some(problem))  => Left(problem)
        case Left(None)           => handoff(req, queryId, traceId, cf)
    }

  /** The synchronous deadline passed: hand the running workflow to a job (see the class comment).
    */
  private def handoff(
      req: QueryRequest,
      queryId: String,
      traceId: String,
      running: CompletableFuture[Either[ApiProblem, AnswerResponse]]
  ): Either[ApiProblem, (Response, ResponseRef)] =
    val jobId = newId("job")
    val recorded = for
      _ <- createJob(jobId, queryId, req)
      claim <- downstream.store(stores.jobs.claim(jobId, now(), visibility))
      _ <- claim match
        case JobUpdate.Applied(_)    => Right(())
        case JobUpdate.Refused(_, _) =>
          Left(ApiProblem(ApiErrorCode.INTERNAL, "the new job could not be claimed"))
    yield ()
    recorded match
      case Left(p) =>
        log.warn(traceId, "handoff-failed", "queryId" -> queryId, "error" -> p.code.toString)
        Left(
          ApiProblem(
            ApiErrorCode.WORKFLOW_TIMEOUT,
            "the synchronous deadline passed and the query could not be handed to a job"
          )
        )
      case Right(()) =>
        downstream
          .queue(downstream.queueMs)(queue.send(JobMessage.of(jobId, queryId, traceId, req, now())))
          .left
          .foreach(p =>
            log
              .warn(traceId, "handoff-enqueue-failed", "jobId" -> jobId, "error" -> p.code.toString)
          )
        running.whenComplete((r, ex) =>
          finishHandoff(jobId, queryId, traceId, Option(r), Option(ex))
        )
        metrics.increment("jobs.handedOff")
        log.info(traceId, "handoff", "queryId" -> queryId, "jobId" -> jobId)
        val acc = QueryAccepted.of(queryId, jobId)
        accepted(acc).map(_ -> ResponseRef.accepted(queryId, jobId))

  private def finishHandoff(
      jobId: String,
      queryId: String,
      traceId: String,
      result: Option[Either[ApiProblem, AnswerResponse]],
      failure: Option[Throwable]
  ): Unit =
    val outcome = (result, failure) match
      case (Some(Right(a)), None) =>
        storeAnswer(a, ResponseMode.ASYNCHRONOUS).flatMap(_ =>
          downstream.store(stores.jobs.succeed(jobId, now()))
        )
      case (Some(Left(p)), _) =>
        downstream.store(stores.jobs.fail(jobId, p.toError(traceId), now()))
      case _ =>
        downstream.store(
          stores.jobs.fail(
            jobId,
            ApiError.of(ApiErrorCode.INTERNAL, "the query workflow failed unexpectedly", traceId),
            now()
          )
        )
    outcome.left.foreach(p =>
      log.warn(traceId, "handoff-finish-failed", "jobId" -> jobId, "error" -> p.code.toString)
    )

  private def replay(ref: ResponseRef, traceId: String): Either[ApiProblem, Response] =
    val replayed = ref.kind match
      case ResponseKind.QUERY_ANSWER =>
        downstream
          .read(stores.answers.get(ref.queryId))
          // A completed key whose answer record is missing is a permanent inconsistency (ruling
          // R2): 500 INTERNAL, not retryable. A failed read stays 502 through `downstream.read`.
          .flatMap(
            _.toRight(ApiProblem(ApiErrorCode.INTERNAL, "the stored response is not available"))
          )
          .flatMap(Response.of(200, _))
      case ResponseKind.QUERY_ACCEPTED =>
        ref.jobId
          .toRight(ApiProblem(ApiErrorCode.INTERNAL, "the stored response names no job"))
          .flatMap(j => accepted(QueryAccepted.of(ref.queryId, j)))
    metrics.increment("idempotency.replays")
    log.info(traceId, "idempotent-replay", "queryId" -> ref.queryId)
    replayed.map(r => r.copy(headers = r.headers :+ (Http.ReplayHeader -> "true")))

  // ---- reads ----------------------------------------------------------------------------------

  private def jobId(s: String): Either[ApiProblem, String] =
    Either.cond(ApiIds.isJobId(s), s, ApiProblem(ApiErrorCode.INVALID_FIELD, "jobId is malformed"))

  private def queryId(s: String): Either[ApiProblem, String] =
    Either.cond(
      ApiIds.isQueryId(s),
      s,
      ApiProblem(ApiErrorCode.INVALID_FIELD, "queryId is malformed")
    )

  private def loadJob(id: String): Either[ApiProblem, JobRecord] =
    jobId(id).flatMap(j =>
      downstream
        .read(stores.jobs.get(j))
        .flatMap(_.toRight(ApiProblem(ApiErrorCode.NOT_FOUND, "no job has this ID")))
    )

  def job(id: String): Either[ApiProblem, Response] = loadJob(id).flatMap(Response.of(200, _))

  def jobResult(id: String): Either[ApiProblem, Response] =
    loadJob(id).flatMap { j =>
      j.state match
        case JobState.SUCCEEDED =>
          downstream
            .read(stores.answers.get(j.queryId))
            // A SUCCEEDED job without its answer record is a permanent inconsistency (ruling R2):
            // 500 INTERNAL, not retryable. A failed read stays 502 through `downstream.read`.
            .flatMap(_.toRight(ApiProblem(ApiErrorCode.INTERNAL, "the job's answer is missing")))
            .flatMap(Response.of(200, _))
        case JobState.FAILED =>
          // Phase 14 retrieval repair: a finished, failed job is told apart from an unfinished one
          // (409 JOB_NOT_FINISHED) by its code and names the job's own typed error code, so a
          // poller stops instead of waiting out its budget; the job record has the full error
          // with the trace ID of the run that failed.
          val code = j.error.map(_.error.toString).getOrElse("an unrecorded error")
          Left(
            ApiProblem(
              ApiErrorCode.INCOMPATIBLE_STATE,
              s"the job failed with $code; GET the job for its error and trace ID"
            )
          )
        case JobState.QUEUED | JobState.RUNNING =>
          Left(ApiProblem(ApiErrorCode.JOB_NOT_FINISHED, "the job has not finished; retry later"))
    }

  private def stored(id: String, traceId: String) =
    queryId(id).flatMap(q =>
      downstream
        .audit(audit, q, traceId)
        .flatMap(_.toRight(ApiProblem(ApiErrorCode.NOT_FOUND, "no query has this ID")))
    )

  def explain(id: String, traceId: String): Either[ApiProblem, Response] =
    for
      s <- stored(id, traceId)
      answer <- downstream.read(stores.answers.get(s.audit.queryId))
      view <- ExplainView
        .of(s.audit, answer.map(_.answer), s.bundle)
        .left
        .map(_ => ApiProblem(ApiErrorCode.INTERNAL, "the stored query records do not agree"))
      r <- Response.of(200, view)
    yield r

  def queryEvidence(id: String, traceId: String): Either[ApiProblem, Response] =
    stored(id, traceId).flatMap(s =>
      Response.of(
        200,
        EvidenceList.of(s.audit.queryId, s.bundle, config.api.evidenceExcerptChars)
      )
    )
