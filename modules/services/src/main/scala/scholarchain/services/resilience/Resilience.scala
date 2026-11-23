package scholarchain.services.resilience

import java.util.concurrent.{
  Callable,
  ExecutionException,
  ExecutorService,
  RejectedExecutionException,
  TimeUnit,
  TimeoutException
}

import scala.util.Random

import scholarchain.core.config.{CircuitBreakerConfig, JitterMode, RetryPolicy}

/** Why a timed call produced no value. */
enum CallFailure:
  /** The call did not finish within its timeout (it was cancelled and interrupted). */
  case TimedOut

  /** The bounded call pool was full; the call never started. */
  case Rejected

  /** The call threw (only the exception class is kept). */
  case Threw(exceptionClass: String)

/** Runs a downstream call on a bounded pool with a timeout: every dependency call of a request has
  * one (`api.timeouts`, `retrieval.graphTimeoutMs`).
  */
object Timed:
  def call[A](pool: ExecutorService, timeoutMs: Long)(op: => A): Either[CallFailure, A] =
    val task: Callable[A] = () => op
    val future =
      try Right(pool.submit(task))
      catch case _: RejectedExecutionException => Left(CallFailure.Rejected)
    future.flatMap { f =>
      try Right(f.get(math.max(1L, timeoutMs), TimeUnit.MILLISECONDS))
      catch
        case _: TimeoutException =>
          f.cancel(true)
          Left(CallFailure.TimedOut)
        case e: ExecutionException =>
          Left(CallFailure.Threw(Option(e.getCause).getOrElse(e).getClass.getSimpleName))
        case _: InterruptedException =>
          f.cancel(true)
          Thread.currentThread().interrupt()
          Left(CallFailure.TimedOut)
    }

/** A circuit breaker around one downstream (`api.circuitBreaker`): CLOSED counts consecutive
  * failures and opens at `failureThreshold`; OPEN refuses every call for `openMs`; then HALF_OPEN
  * lets at most `halfOpenMaxCalls` trial calls through: a success closes it, a failure reopens it.
  */
final class CircuitBreaker(
    val name: String,
    cfg: CircuitBreakerConfig,
    nowMs: () => Long = () => System.currentTimeMillis()
):
  private enum State:
    case Closed(failures: Int)
    case Open(untilMs: Long)
    case HalfOpen(inFlight: Int)

  private var state: State = State.Closed(0)
  private var opened = 0L

  /** True when the call may proceed (a HALF_OPEN trial takes one of the trial permits). */
  def tryAcquire(): Boolean = synchronized {
    state match
      case State.Closed(_)                      => true
      case State.Open(until) if nowMs() < until => false
      case State.Open(_)                        =>
        state = State.HalfOpen(1)
        true
      case State.HalfOpen(n) if n < cfg.halfOpenMaxCalls =>
        state = State.HalfOpen(n + 1)
        true
      case State.HalfOpen(_) => false
  }

  def onSuccess(): Unit = synchronized { state = State.Closed(0) }

  def onFailure(): Unit = synchronized {
    state match
      case State.Closed(f) if f + 1 < cfg.failureThreshold => state = State.Closed(f + 1)
      case State.Open(_)                                   => ()
      case _                                               =>
        state = State.Open(nowMs() + cfg.openMs)
        opened += 1
  }

  /** Returns a trial permit without an outcome (the call never started). */
  def release(): Unit = synchronized {
    state match
      case State.HalfOpen(n) if n > 0 => state = State.HalfOpen(n - 1)
      case _                          => ()
  }

  /** True while calls are refused. */
  def isOpen: Boolean = synchronized {
    state match
      case State.Open(until) => nowMs() < until
      case _                 => false
  }

  def stateName: String = synchronized {
    state match
      case State.Closed(_)                      => "CLOSED"
      case State.Open(until) if nowMs() < until => "OPEN"
      case State.Open(_) | State.HalfOpen(_)    => "HALF_OPEN"
  }

  /** Times the breaker opened since the process started. */
  def timesOpened: Long = synchronized(opened)

/** Bounded retries of idempotent reads only (`api.readRetry`), never of a write or an LLM call: at
  * most `maxAttempts` attempts, with a backoff ceiling `min(maxBackoffMs, baseBackoffMs * 2^(n-1))`
  * before retry n (full jitter when configured).
  */
final class ReadRetry(policy: RetryPolicy, sleep: Long => Unit = ms => Thread.sleep(ms)):
  def run[E, A](retryable: E => Boolean)(op: => Either[E, A]): Either[E, A] =
    var attempt = 1
    var result = op
    while result.left.exists(retryable) && attempt < policy.maxAttempts do
      val ceiling = math.min(
        policy.maxBackoffMs,
        policy.baseBackoffMs * (1L << math.min(30, attempt - 1))
      )
      val delay = policy.jitter match
        case JitterMode.FULL => (Random.nextDouble() * ceiling).toLong
        case _               => ceiling
      if delay > 0 then sleep(delay)
      attempt += 1
      result = op
    result
