package scholarchain.services

import java.time.Instant

import scholarchain.core.api.*
import scholarchain.core.config.ServiceName
import scholarchain.services.app.{Downstream, JobOutcome, JobWorker, PollResult, ReceiveBackoff}
import scholarchain.services.http.ServiceMetrics
import scholarchain.storage.service.*

/** A local queue that starts from a planted state (for bodies the send port would refuse). */
final class PlantedQueue(settings: JobQueueSettings, initial: QueueState)
    extends LocalJobQueue(
      settings,
      () => System.currentTimeMillis(),
      _ => (),
      LocalJobQueue.systemIds
    ):
  private var state = initial
  protected def transact[A](f: QueueState => (Vector[QueueEvent], A)): Either[StoreError, A] =
    synchronized {
      val (events, a) = f(state)
      state = events.foldLeft(state)(_.applyEvent(_))
      Right(a)
    }
  def snapshot: QueueState = synchronized(state)
  def ping(): Either[StoreError, Unit] = Right(())
  def close(): Unit = ()

/** A local queue whose every call fails (UNAVAILABLE) until `healthy` is set; counts the calls. */
final class FailingQueue(settings: JobQueueSettings)
    extends LocalJobQueue(
      settings,
      () => System.currentTimeMillis(),
      _ => (),
      LocalJobQueue.systemIds
    ):
  val calls = java.util.concurrent.atomic.AtomicInteger(0)
  @volatile var healthy: Boolean = false
  private var state = QueueState.empty
  protected def transact[A](f: QueueState => (Vector[QueueEvent], A)): Either[StoreError, A] =
    calls.incrementAndGet()
    if !healthy then Left(StoreError(StoreErrorKind.UNAVAILABLE, "injected queue failure", true))
    else
      synchronized {
        val (events, a) = f(state)
        state = events.foldLeft(state)(_.applyEvent(_))
        Right(a)
      }
  def ping(): Either[StoreError, Unit] = Right(())
  def close(): Unit = ()

/** job-worker over local queues: dead-letter after max receives (poison messages and jobs that
  * never finish), duplicate deliveries, messages that do not match their job, and the bounded
  * receive backoff (ruling R4).
  */
class WorkerSuite extends munit.FunSuite:
  /** A message visible again at once and dead-lettered on its 2nd receive; no receive wait. */
  private val Settings = JobQueueSettings(0, 1, 0, 100)

  private def withHarness[A](h: => Harness)(f: Harness => A): A =
    val harness = h
    try f(harness)
    finally harness.close()

  private def accepted(h: Harness): QueryAccepted =
    val r = h.postQuery(Bodies.path(mode = "async", dryRun = true))
    assertEquals(r.status, 202, r.body)
    scholarchain.core.wire.Wire.decode[QueryAccepted](r.body).toOption.get

  test("poison message: left undeleted, dead-lettered after max receives, kept there") {
    withHarness(Harness(queueSettings = Some(Settings))) { h =>
      val q =
        PlantedQueue(Settings, QueueState.empty.applyEvent(QueueEvent.Sent("m-1", "{not json")))
      val metrics = ServiceMetrics(ServiceName.JOB_WORKER)
      val worker = JobWorker(
        h.config,
        () => Right(h.engine),
        h.stores,
        q,
        Downstream(h.config.api, h.pool, h.workerLog),
        metrics,
        h.workerLog
      )
      assertEquals(worker.pollOnce(), Vector(JobOutcome.Poison))
      assertEquals(q.snapshot.main.map(_.receiveCount), Vector(1), "not deleted")
      assertEquals(worker.pollOnce(), Vector.empty, "the second receive dead-letters it")
      assertEquals(q.snapshot.dead.map(_.id), Vector("m-1"))
      assertEquals(worker.drainDeadLettersOnce(), 0)
      assertEquals(q.snapshot.dead.map(_.id), Vector("m-1"), "a poison dead letter is kept")
      assertEquals(metrics.counter("jobs.poison"), 1L)
    }
  }

  test("a job that never finishes is dead-lettered and marked FAILED; the dead letter is deleted") {
    withHarness(Harness(queueSettings = Some(Settings))) { h =>
      val acc = accepted(h)
      // Another worker holds a fresh claim, so this worker defers every delivery.
      assert(h.stores.jobs.claim(acc.jobId, Instant.now(), java.time.Duration.ofHours(1)).isRight)
      assertEquals(h.worker.pollOnce(), Vector(JobOutcome.Deferred))
      assertEquals(h.worker.pollOnce(), Vector.empty, "the second receive dead-letters it")
      assertEquals(h.queue.snapshot.dead.size, 1)
      assertEquals(h.worker.drainDeadLettersOnce(), 1)
      val job = h.stores.jobs.get(acc.jobId).toOption.flatten.get
      assertEquals(job.state, JobState.FAILED)
      assertEquals(job.error.map(_.error), Some(ApiErrorCode.INTERNAL))
      assertEquals(h.queue.snapshot.dead, Vector.empty)
      val res = h.getQuery(ApiPaths.jobResult(acc.jobId))
      assertEquals(res.status, 409)
      assertEquals(res.json("error").str, "INCOMPATIBLE_STATE")
    }
  }

  test("a duplicate delivery of a finished job is deleted without running it again") {
    withHarness(Harness(queueSettings = Some(Settings))) { h =>
      val acc = accepted(h)
      val m =
        JobMessage.of(acc.jobId, acc.queryId, "trace-d", QueryRequest.question("q"), Instant.now())
      assertEquals(h.worker.pollOnce(), Vector(JobOutcome.Succeeded))
      val dup = ReceivedJob("m-dup", "r-dup", 1, Right(m))
      assertEquals(h.worker.process(h.engine, dup), JobOutcome.Duplicate)
      assertEquals(h.stores.jobs.get(acc.jobId).toOption.flatten.get.attempts, 1)
    }
  }

  private val Jobs = Fixtures.config.jobs
  private val AlmostOne = 0.999999

  test("R4: backoff delays grow exponentially from the minimum, are capped, and reset") {
    assertEquals((Jobs.receiveBackoffMinMs, Jobs.receiveBackoffMaxMs), (250L, 30000L))
    val top = ReceiveBackoff(Jobs, () => AlmostOne)
    val delays = Vector.fill(12)(top.failed())
    assertEquals(
      delays,
      Vector(250L, 500L, 1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 30000L, 30000L, 30000L)
    )
    assertEquals(delays, (1 to 12).map(Jobs.receiveBackoffCeilingMs).toVector)
    assertEquals(top.consecutiveFailures, 12)
    top.succeeded()
    assertEquals(top.consecutiveFailures, 0)
    assertEquals(top.failed(), 250L, "a success resets the backoff")
    // The jitter's low end is the minimum, never 0; out-of-range jitter values are clamped.
    val low = ReceiveBackoff(Jobs, () => 0.0)
    assertEquals(Vector.fill(10)(low.failed()), Vector.fill(10)(250L))
    Seq(-1.0, Double.NaN, 1.0, 7.5).foreach { r =>
      val b = ReceiveBackoff(Jobs, () => r)
      (1 to 20).foreach { n =>
        val d = b.failed()
        assert(d >= Jobs.receiveBackoffMinMs && d <= Jobs.receiveBackoffCeilingMs(n), s"$r $n $d")
      }
    }
    // Uniform jitter stays within [min, ceiling(n)].
    val rnd = scala.util.Random(7)
    val jit = ReceiveBackoff(Jobs, () => rnd.nextDouble())
    (1 to 50).foreach { n =>
      val d = jit.failed()
      assert(d >= 250L && d <= Jobs.receiveBackoffCeilingMs(n), s"$n $d")
    }
  }

  test("R4: a loop over a failing queue pauses after every failed receive; success resets it") {
    withHarness(Harness(queueSettings = Some(Settings))) { h =>
      val q = FailingQueue(Settings)
      val sleeps = scala.collection.mutable.ArrayBuffer.empty[Long]
      val metrics = ServiceMetrics(ServiceName.JOB_WORKER)
      val worker = JobWorker(
        h.config,
        () => Right(h.engine),
        h.stores,
        q,
        Downstream(h.config.api, h.pool, h.workerLog),
        metrics,
        h.workerLog,
        () => Instant.now(),
        ms => sleeps += ms,
        () => AlmostOne
      )
      val backoff = worker.newBackoff()
      val results = Vector.fill(10)(worker.loopOnce(backoff))
      assert(results.forall(_ == PollResult.ReceiveFailed))
      assertEquals(q.calls.get, 10, "one receive per iteration")
      assertEquals(sleeps.size, 10, "a pause after every failed receive")
      assert(sleeps.forall(_ >= Jobs.receiveBackoffMinMs), sleeps)
      assert(sleeps.zip(sleeps.tail).forall(_ <= _), "non-decreasing")
      assertEquals(sleeps.max, Jobs.receiveBackoffMaxMs, "capped")
      assertEquals(sleeps.toVector, (1 to 10).map(Jobs.receiveBackoffCeilingMs).toVector)
      assertEquals(metrics.counter("jobs.receiveFailures"), 10L)
      // A successful (empty) receive resets the backoff and does not pause.
      q.healthy = true
      assertEquals(worker.loopOnce(backoff), PollResult.Received(Vector.empty))
      assertEquals(sleeps.size, 10)
      assertEquals(backoff.consecutiveFailures, 0)
      q.healthy = false
      worker.loopOnce(backoff)
      assertEquals(sleeps.last, Jobs.receiveBackoffMinMs, "the next failure starts at the minimum")
      // The dead-letter loop backs off too (at least one receive wait, at least the backoff).
      val dl = worker.newBackoff()
      worker.deadLetterLoopOnce(dl)
      assertEquals(dl.consecutiveFailures, 1)
      assert(sleeps.last >= Jobs.receiveBackoffMinMs)
    }
  }

  test("R4: started worker threads do not busy-loop on a failing queue") {
    withHarness(Harness(queueSettings = Some(Settings))) { h =>
      val cfg = h.config.copy(jobs =
        h.config.jobs.copy(receiveBackoffMinMs = 20L, receiveBackoffMaxMs = 80L)
      )
      val q = FailingQueue(Settings)
      val worker = JobWorker(
        cfg,
        () => Right(h.engine),
        h.stores,
        q,
        Downstream(cfg.api, h.pool, h.workerLog),
        ServiceMetrics(ServiceName.JOB_WORKER),
        h.workerLog
      )
      val t0 = System.nanoTime()
      worker.start()
      try Thread.sleep(600)
      finally worker.stop()
      val elapsedMs = (System.nanoTime() - t0) / 1000000L
      // Each loop thread (workerConcurrency of them, plus the dead-letter thread) waits at least
      // receiveBackoffMinMs between attempts; a spinning loop would make thousands of calls.
      val threads = cfg.jobs.workerConcurrency + 1
      val bound = threads * (elapsedMs / 20L + 2L)
      assert(q.calls.get > 0)
      assert(q.calls.get <= bound, s"${q.calls.get} receives in $elapsedMs ms (bound $bound)")
    }
  }

  test("a message that does not match its job record fails the job") {
    withHarness(Harness(queueSettings = Some(Settings))) { h =>
      val acc = accepted(h)
      val other =
        JobMessage.of(acc.jobId, "qry-other", "trace-x", QueryRequest.question("q"), Instant.now())
      assertEquals(
        h.worker.process(h.engine, ReceivedJob("m-x", "r-x", 1, Right(other))),
        JobOutcome.Failed
      )
      val job = h.stores.jobs.get(acc.jobId).toOption.flatten.get
      assertEquals(job.state, JobState.FAILED)
      assert(h.stores.jobs.claim(acc.jobId, Instant.now(), java.time.Duration.ZERO).exists {
        case JobUpdate.Refused(_, _) => true
        case _                       => false
      })
    }
  }
