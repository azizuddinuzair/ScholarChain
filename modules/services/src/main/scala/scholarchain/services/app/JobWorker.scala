package scholarchain.services.app

import java.time.{Duration, Instant}
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean

import scala.util.control.NonFatal

import scholarchain.core.api.*
import scholarchain.core.config.{JobsConfig, ScholarChainConfig}
import scholarchain.services.http.{JsonLog, Pools, ServiceMetrics}
import scholarchain.storage.service.{AnswerPut, JobQueue, JobUpdate, ReceivedJob, ServiceStores}

/** What the worker did with one delivery (tests and metrics). */
enum JobOutcome:
  case Succeeded, Failed, Duplicate, Poison, Deferred

/** The job-worker: consumes the job queue and runs each job through the Phase 9 QueryWorkflow.
  *
  * For one delivery:
  *   - A body that is not a valid job-message-v1 (poison) is left undeleted, so the queue moves it
  *     to the dead-letter path after `jobs.maxReceives` deliveries.
  *   - The job is claimed conditionally (QUEUED -> RUNNING, or RUNNING -> RUNNING when the previous
  *     claim is older than the visibility timeout). A claim refused because the job is terminal
  *     deletes the duplicate message; refused because another worker runs it leaves it.
  *   - A message that does not match its job record (query ID or request hash) fails the job.
  *   - Admission (breakers, LLM budget): a retryable refusal leaves the message for a later
  *     delivery; a permanent one fails the job.
  *   - The workflow's answer is stored, then the job SUCCEEDED, then the message deleted; a
  *     workflow failure marks the job FAILED (with its typed error) and deletes the message.
  *   - A store failure before the job is terminal leaves the message for redelivery.
  *
  * Dead letters: each decodable dead-lettered message marks its job FAILED (QUEUED or RUNNING ->
  * FAILED; a terminal job is left as it is) and is then deleted from the dead-letter path. A poison
  * dead letter is left there for inspection.
  *
  * Bounded: `jobs.workerConcurrency` loop threads, one message per receive. A loop thread pauses
  * after every failed receive with a bounded exponential backoff with jitter ([[ReceiveBackoff]],
  * `jobs.receiveBackoffMinMs` to `jobs.receiveBackoffMaxMs`), reset by a successful receive.
  */
final class JobWorker(
    config: ScholarChainConfig,
    engine: () => Either[ApiProblem, WorkflowEngine],
    stores: ServiceStores,
    queue: JobQueue,
    downstream: Downstream,
    metrics: ServiceMetrics,
    log: JsonLog,
    now: () => Instant = () => Instant.now(),
    sleep: Long => Unit = ms => Thread.sleep(ms),
    random: () => Double = () => ThreadLocalRandom.current().nextDouble()
):
  private val visibility = Duration.ofSeconds(config.jobs.visibilityTimeoutSeconds.toLong)
  private val receiveTimeoutMs =
    config.jobs.receiveWaitSeconds.toLong * 1000L + downstream.queueMs
  private val running = AtomicBoolean(false)

  private def count(o: JobOutcome): JobOutcome =
    metrics.increment(s"jobs.${o.toString.toLowerCase(java.util.Locale.ROOT)}")
    o

  private def delete(rj: ReceivedJob, traceId: String): Unit =
    downstream
      .queue(downstream.queueMs)(queue.delete(rj.receipt))
      .left
      .foreach(p => log.warn(traceId, "message-delete-failed", "error" -> p.code.toString))

  private def failJob(m: JobMessage, error: ApiError): Either[ApiProblem, JobUpdate] =
    downstream.store(stores.jobs.fail(m.jobId, error, now()))

  /** Processes one delivery (see the class comment). */
  def process(eng: WorkflowEngine, rj: ReceivedJob): JobOutcome =
    rj.message match
      case Left(_) =>
        log.warn(rj.messageId, "poison-message", "receiveCount" -> rj.receiveCount.toDouble)
        count(JobOutcome.Poison)
      case Right(m) =>
        val trace = m.traceId
        downstream.store(stores.jobs.claim(m.jobId, now(), visibility)) match
          case Left(p) =>
            log.warn(trace, "job-claim-failed", "jobId" -> m.jobId, "error" -> p.code.toString)
            count(JobOutcome.Deferred)
          case Right(JobUpdate.Refused(_, current)) if current.state.terminal =>
            delete(rj, trace)
            count(JobOutcome.Duplicate)
          case Right(JobUpdate.Refused(_, _)) =>
            log.info(trace, "job-running-elsewhere", "jobId" -> m.jobId)
            count(JobOutcome.Deferred)
          case Right(JobUpdate.Applied(rec)) =>
            log.info(trace, "job-claimed", "jobId" -> m.jobId, "attempts" -> rec.attempts.toDouble)
            if rec.queryId != m.queryId || rec.requestHash != m.requestHash then
              finish(
                rj,
                m,
                failJob(
                  m,
                  ApiError
                    .of(ApiErrorCode.INTERNAL, "the job message does not match its job", trace)
                ),
                JobOutcome.Failed
              )
            else run(eng, rj, m)

  private def run(eng: WorkflowEngine, rj: ReceivedJob, m: JobMessage): JobOutcome =
    val trace = m.traceId
    downstream.store(stores.jobs.reportStage(m.jobId, JobWorker.WorkflowStage, now()))
    eng.admit(m.request) match
      case Some(p) if p.code.retryable =>
        log.info(trace, "job-deferred", "jobId" -> m.jobId, "error" -> p.code.toString)
        count(JobOutcome.Deferred)
      case Some(p) => finish(rj, m, failJob(m, p.toError(trace)), JobOutcome.Failed)
      case None    =>
        eng.run(m.queryId, m.request, trace) match
          case Left(p)       => finish(rj, m, failJob(m, p.toError(trace)), JobOutcome.Failed)
          case Right(answer) =>
            val qa = QueryAnswer.of(answer, ResponseMode.ASYNCHRONOUS)
            val stored = downstream.store(stores.answers.put(qa, now())).flatMap {
              case AnswerPut.Stored   => downstream.store(stores.jobs.succeed(m.jobId, now()))
              case AnswerPut.Conflict =>
                failJob(
                  m,
                  ApiError
                    .of(ApiErrorCode.INTERNAL, "a different answer is stored for the query", trace)
                )
            }
            finish(rj, m, stored, JobOutcome.Succeeded)

  /** Deletes the message once the job's terminal state is recorded; otherwise leaves it. */
  private def finish(
      rj: ReceivedJob,
      m: JobMessage,
      recorded: Either[ApiProblem, JobUpdate],
      outcome: JobOutcome
  ): JobOutcome =
    recorded match
      case Right(JobUpdate.Applied(r)) if r.state.terminal =>
        delete(rj, m.traceId)
        log.info(m.traceId, "job-finished", "jobId" -> m.jobId, "state" -> r.state.toString)
        count(if r.state == JobState.SUCCEEDED then outcome else JobOutcome.Failed)
      case Right(JobUpdate.Refused(_, current)) if current.state.terminal =>
        delete(rj, m.traceId)
        count(JobOutcome.Duplicate)
      case other =>
        log.warn(
          m.traceId,
          "job-not-recorded",
          "jobId" -> m.jobId,
          "error" -> other.left.toOption.map(_.code.toString).getOrElse("REFUSED")
        )
        count(JobOutcome.Deferred)

  /** One receive and the processing of what it returned. */
  def poll(): PollResult =
    engine() match
      case Left(_)    => PollResult.NotReady
      case Right(eng) =>
        downstream.queue(receiveTimeoutMs)(queue.receive(1)) match
          case Left(p) =>
            log.warn("job-worker", "receive-failed", "error" -> p.code.toString)
            PollResult.ReceiveFailed
          case Right(batch) => PollResult.Received(batch.map(process(eng, _)))

  /** One receive and the processing of what it returned (empty when the engine is not ready or the
    * receive failed).
    */
  def pollOnce(): Vector[JobOutcome] =
    poll() match
      case PollResult.Received(outcomes) => outcomes
      case _                             => Vector.empty

  /** One iteration of a loop thread (ruling R4): poll once, then pause. A failed receive (or an
    * exception while polling) pauses for `backoff.failed()`, a bounded exponential delay with
    * jitter that grows with each consecutive failure and is capped at `jobs.receiveBackoffMaxMs`; a
    * successful receive (even an empty one) resets the backoff and does not pause; an engine that
    * is not ready pauses for one receive wait. So a loop never retries a failing queue without a
    * pause of at least `jobs.receiveBackoffMinMs`.
    */
  def loopOnce(backoff: ReceiveBackoff): PollResult =
    val result =
      try poll()
      catch
        case NonFatal(e) =>
          log.error("job-worker", "loop-error", "exception" -> e.getClass.getSimpleName)
          PollResult.ReceiveFailed
    result match
      case PollResult.NotReady =>
        sleep(notReadyPauseMs)
      case PollResult.ReceiveFailed =>
        val pause = backoff.failed()
        metrics.increment("jobs.receiveFailures")
        log.warn(
          "job-worker",
          "receive-backoff",
          "consecutiveFailures" -> backoff.consecutiveFailures.toDouble,
          "pauseMs" -> pause.toDouble
        )
        sleep(pause)
      case PollResult.Received(_) =>
        backoff.succeeded()
    result

  private def notReadyPauseMs: Long = config.jobs.receiveWaitSeconds.toLong * 1000L + 1L

  /** The dead letters handled by one receive, or None when the receive failed. */
  private def drainDeadLetters(): Option[Int] =
    downstream.queue(downstream.queueMs)(queue.receiveDeadLetters(JobQueue.MaxBatch)) match
      case Left(p) =>
        log.warn("job-worker", "dead-letter-receive-failed", "error" -> p.code.toString)
        None
      case Right(batch) => Some(handleDeadLetters(batch))

  /** Marks the jobs of decodable dead letters FAILED and deletes those dead letters; returns how
    * many were handled.
    */
  def drainDeadLettersOnce(): Int = drainDeadLetters().getOrElse(0)

  private def handleDeadLetters(batch: Vector[ReceivedJob]): Int =
    batch.count { rj =>
      rj.message match
        case Left(_) =>
          log.warn(
            rj.messageId,
            "poison-dead-letter-kept",
            "receiveCount" -> rj.receiveCount.toDouble
          )
          false
        case Right(m) =>
          val error = ApiError.of(
            ApiErrorCode.INTERNAL,
            s"the job message reached the dead-letter path after ${config.jobs.maxReceives} deliveries",
            m.traceId
          )
          val marked = failJob(m, error) match
            case Right(_)                                    => true
            case Left(p) if p.code == ApiErrorCode.NOT_FOUND => true
            case Left(_)                                     => false
          if marked then
            downstream.queue(downstream.queueMs)(queue.deleteDeadLetter(rj.receipt))
            metrics.increment("jobs.deadLettered")
            log.warn(m.traceId, "job-dead-lettered", "jobId" -> m.jobId)
          marked
    }

  /** A fresh backoff for one loop thread (each thread keeps its own failure count). */
  def newBackoff(): ReceiveBackoff = ReceiveBackoff(config.jobs, random)

  /** One iteration of the dead-letter thread: drain once, then pause one receive wait; after a
    * failed dead-letter receive the pause is at least the thread's backoff delay (ruling R4).
    */
  def deadLetterLoopOnce(backoff: ReceiveBackoff): Unit =
    val handled =
      try drainDeadLetters()
      catch
        case NonFatal(e) =>
          log.error("job-worker", "dead-letter-error", "exception" -> e.getClass.getSimpleName)
          None
    handled match
      case Some(_) =>
        backoff.succeeded()
        sleep(notReadyPauseMs)
      case None =>
        sleep(math.max(notReadyPauseMs, backoff.failed()))

  /** Starts the loop threads and the dead-letter thread (daemon threads). */
  def start(): Unit =
    if running.compareAndSet(false, true) then
      val factory = Pools.daemonFactory("job-worker")
      (1 to config.jobs.workerConcurrency).foreach { _ =>
        factory
          .newThread { () =>
            val backoff = newBackoff()
            while running.get do loopOnce(backoff)
          }
          .start()
      }
      factory
        .newThread { () =>
          val backoff = newBackoff()
          while running.get do deadLetterLoopOnce(backoff)
        }
        .start()

  def stop(): Unit = running.set(false)

/** What one poll of the job queue did. */
enum PollResult:
  case NotReady
  case ReceiveFailed
  case Received(outcomes: Vector[JobOutcome])

/** Bounded exponential backoff with jitter between failed receives of one worker loop thread (Phase
  * 10 Session B repair 02, ruling R4). After the n-th consecutive failure the pause is drawn
  * uniformly from `[receiveBackoffMinMs, ceiling(n)]`, where `ceiling(n) = min(receiveBackoffMaxMs,
  * receiveBackoffMinMs * 2^(n-1))` (`JobsConfig.receiveBackoffCeilingMs`), so it is never below the
  * configured minimum and never above the configured maximum; a successful receive resets `n` to 0.
  * Not thread-safe: one instance per loop thread.
  *
  * @param random
  *   a source of values in [0, 1) (the jitter); values outside are clamped.
  */
final class ReceiveBackoff(jobs: JobsConfig, random: () => Double):
  private var failures = 0

  def consecutiveFailures: Int = failures

  /** Records one more failure and returns the pause before the next receive, in ms. */
  def failed(): Long =
    if failures < Int.MaxValue then failures += 1
    val ceiling = math.max(1L, jobs.receiveBackoffCeilingMs(failures))
    val floor = math.max(1L, math.min(jobs.receiveBackoffMinMs, ceiling))
    val r = random()
    val u = if r.isNaN || r < 0.0 then 0.0 else if r >= 1.0 then 1.0 else r
    math.min(ceiling, floor + math.floor((ceiling - floor + 1).toDouble * u).toLong)

  /** A successful receive: the next failure starts from the minimum again. */
  def succeeded(): Unit = failures = 0

object JobWorker:
  /** The stage a job reports while its workflow runs. */
  val WorkflowStage: String = "QUERY_WORKFLOW"
