package scholarchain.storage.service

import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

import scala.util.Try

import upickle.default.{read, write}

import scholarchain.core.api.JobMessage
import scholarchain.core.config.JobsConfig

/** Queue settings from `jobs` (config-v8).
  *
  * @param capacity
  *   bound of a local queue (`jobs.localQueueCapacity`); the dead-letter path of a local queue has
  *   the same bound. SQS queues are bounded by SQS, not here.
  */
final case class JobQueueSettings(
    visibilityTimeoutSeconds: Int,
    maxReceives: Int,
    receiveWaitSeconds: Int,
    capacity: Int
)

object JobQueueSettings:
  def from(jobs: JobsConfig): JobQueueSettings =
    JobQueueSettings(
      jobs.visibilityTimeoutSeconds,
      jobs.maxReceives,
      jobs.receiveWaitSeconds,
      jobs.localQueueCapacity
    )

/** One received message.
  *
  * @param receipt
  *   the handle that deletes this delivery (a later delivery of the same message gets a new one;
  *   deleting with an old one does nothing, as in SQS).
  * @param receiveCount
  *   deliveries of the message so far, this one included.
  * @param message
  *   the decoded job message, or Left (a short reason, never the body) for a poison body. Leave a
  *   poison message undeleted: after `maxReceives` deliveries it moves to the dead-letter path.
  */
final case class ReceivedJob(
    messageId: String,
    receipt: String,
    receiveCount: Int,
    message: Either[String, JobMessage]
)

/** Exact counters of one queue instance (for `/metrics`). `sendFailures` and `deleteFailures` count
  * calls that returned Left; `deadLettered` counts moves to the dead-letter path this instance
  * performed (local queues only; SQS moves messages itself).
  */
final case class QueueStats(
    sent: Long,
    sendFailures: Long,
    received: Long,
    deleted: Long,
    deleteFailures: Long,
    deadLettered: Long,
    deadLetterReceived: Long
)

/** Port: the job queue of the asynchronous query path (job-message-v1 bodies). At-least-once
  * delivery with a visibility timeout: a received message is invisible for
  * `visibilityTimeoutSeconds` and is delivered again unless deleted; a message delivered
  * `maxReceives` times without being deleted moves to the dead-letter path, where
  * [[receiveDeadLetters]] finds it (the worker marks its job FAILED, then deletes it there).
  *
  * Adapters: [[InProcessJobQueue]] (one JVM), [[FileJobQueue]] (local processes sharing a file),
  * and [[SqsJobQueue]] (SQS with a redrive policy). Retries: only deletes and read-only lookups are
  * retried; a send or receive is never retried (a retried send could duplicate a message).
  */
trait JobQueue extends AutoCloseable:
  /** Enqueues a valid message; Right(message ID). FULL when a local queue is at capacity. */
  def send(message: JobMessage): Either[StoreError, String]

  /** Up to `maxMessages` (1..[[JobQueue.MaxBatch]]) visible messages, waiting up to
    * `receiveWaitSeconds` when none is visible. Empty when none arrived.
    */
  def receive(maxMessages: Int): Either[StoreError, Vector[ReceivedJob]]

  /** Deletes the delivery `receipt` (the job is done, successfully or not). */
  def delete(receipt: String): Either[StoreError, Unit]

  /** Up to `maxMessages` visible dead-lettered messages (no wait). */
  def receiveDeadLetters(maxMessages: Int): Either[StoreError, Vector[ReceivedJob]]

  /** Deletes a dead-lettered delivery after its job was marked FAILED. */
  def deleteDeadLetter(receipt: String): Either[StoreError, Unit]

  /** Readiness: Right when the queue is reachable (no message is sent or received). */
  def ping(): Either[StoreError, Unit]

  def stats: QueueStats

object JobQueue:
  /** Most messages one receive returns (the SQS limit). */
  val MaxBatch: Int = 10

  /** Largest message body in bytes (the classic SQS limit, 256 KiB). */
  val MaxMessageBytes: Int = 262144

  /** The body of a valid message, refused (INVALID) when it fails job-message-v1 or is too large.
    */
  def encode(m: JobMessage): Either[StoreError, String] =
    if m == null then Left(StoreError.invalid("job queue: null message"))
    else
      val errors = JobMessage.validate(m)
      if errors.nonEmpty then
        Left(StoreError.invalid(s"job queue: ${errors.map(_.message).mkString("; ")}"))
      else
        val body = write(m)
        if body.getBytes(StandardCharsets.UTF_8).length > MaxMessageBytes then
          Left(StoreError.invalid(s"job queue: message larger than $MaxMessageBytes bytes"))
        else Right(body)

  /** Decodes and validates a body; Left is a short reason that never repeats the body. */
  def decode(body: String): Either[String, JobMessage] =
    Try(read[JobMessage](body)).toOption match
      case None    => Left("the message body is not a job-message-v1 document")
      case Some(m) =>
        if JobMessage.validate(m).isEmpty then Right(m)
        else Left("the message fails the job-message-v1 contract")

  private[service] def checkBatch(n: Int): Either[StoreError, Unit] =
    if n >= 1 && n <= MaxBatch then Right(())
    else Left(StoreError.invalid(s"job queue: maxMessages must be in [1, $MaxBatch]"))

  private[service] def checkReceipt(r: String): Either[StoreError, Unit] =
    if r != null && r.nonEmpty && r.length <= 1024 then Right(())
    else Left(StoreError.invalid("job queue: malformed receipt"))

/** Counters shared by the adapters. */
private[service] final class QueueCounters:
  val sent, sendFailures, received, deleted, deleteFailures, deadLettered, deadLetterReceived =
    AtomicLong(0L)

  def snapshot: QueueStats =
    QueueStats(
      sent.get,
      sendFailures.get,
      received.get,
      deleted.get,
      deleteFailures.get,
      deadLettered.get,
      deadLetterReceived.get
    )

  def count[A](ok: AtomicLong, failed: AtomicLong)(
      r: Either[StoreError, A]
  ): Either[StoreError, A] =
    r.fold(_ => failed.incrementAndGet(), _ => ok.incrementAndGet())
    r

// ---- Local queues: one pure state machine, two homes -----------------------------------------

/** One message of a local queue. `receipt` is the handle of the latest delivery. */
final case class QueuedMessage(
    id: String,
    body: String,
    receiveCount: Int,
    invisibleUntilMs: Long,
    receipt: Option[String]
):
  def visibleAt(nowMs: Long): Boolean = invisibleUntilMs <= nowMs

/** The events that change a local queue (the file queue's log lines). */
enum QueueEvent:
  case Sent(id: String, body: String)
  case Received(dead: Boolean, id: String, receipt: String, invisibleUntilMs: Long)
  case Deleted(dead: Boolean, id: String)
  case DeadLettered(id: String)

object QueueEvent:
  def toLine(e: QueueEvent): String = ujson.write(e match
    case Sent(id, body)               => ujson.Obj("e" -> "sent", "id" -> id, "body" -> body)
    case Received(dead, id, r, until) =>
      ujson.Obj(
        "e" -> "received",
        "dead" -> dead,
        "id" -> id,
        "receipt" -> r,
        "until" -> until.toDouble
      )
    case Deleted(dead, id) => ujson.Obj("e" -> "deleted", "dead" -> dead, "id" -> id)
    case DeadLettered(id)  => ujson.Obj("e" -> "deadLettered", "id" -> id))

  def fromLine(line: String): Either[String, QueueEvent] =
    Try {
      val o = ujson.read(line).obj
      o("e").str match
        case "sent"     => Sent(o("id").str, o("body").str)
        case "received" =>
          Received(o("dead").bool, o("id").str, o("receipt").str, o("until").num.toLong)
        case "deleted"      => Deleted(o("dead").bool, o("id").str)
        case "deadLettered" => DeadLettered(o("id").str)
    }.toEither.left.map(_ => "not a queue event line")

/** The state of a local queue: the main queue and the dead-letter path, each in send order. Pure:
  * operations return the events to apply, so the in-process and file queues behave identically.
  */
final case class QueueState(main: Vector[QueuedMessage], dead: Vector[QueuedMessage]):
  import QueueEvent.*

  def applyEvent(e: QueueEvent): QueueState = e match
    case Sent(id, body) => copy(main = main :+ QueuedMessage(id, body, 0, 0L, None))
    case Received(d, id, receipt, until) =>
      def upd(v: Vector[QueuedMessage]) = v.map(m =>
        if m.id == id then
          m.copy(
            receiveCount = m.receiveCount + 1,
            invisibleUntilMs = until,
            receipt = Some(receipt)
          )
        else m
      )
      if d then copy(dead = upd(dead)) else copy(main = upd(main))
    case Deleted(d, id) =>
      if d then copy(dead = dead.filterNot(_.id == id)) else copy(main = main.filterNot(_.id == id))
    case DeadLettered(id) =>
      main
        .find(_.id == id)
        .fold(this)(m =>
          copy(
            main = main.filterNot(_.id == id),
            dead = dead :+ m.copy(receiveCount = 0, invisibleUntilMs = 0L, receipt = None)
          )
        )

  def send(id: String, body: String, capacity: Int): Either[StoreError, QueueEvent] =
    if main.size >= capacity then Left(StoreError.full(s"job queue: full ($capacity messages)"))
    else Right(Sent(id, body))

  /** Events of one receive: visible messages that reached `maxReceives` move to the dead-letter
    * path (while it has room; otherwise they stay, undelivered), the next visible ones are
    * delivered.
    */
  def receive(
      nowMs: Long,
      max: Int,
      visibilityMs: Long,
      maxReceives: Int,
      deadCapacity: Int,
      newReceipt: () => String
  ): Vector[QueueEvent] =
    val out = Vector.newBuilder[QueueEvent]
    var delivered = 0
    var deadRoom = deadCapacity - dead.size
    val it = main.iterator
    while delivered < max && it.hasNext do
      val m = it.next()
      if m.visibleAt(nowMs) then
        if m.receiveCount >= maxReceives then
          if deadRoom > 0 then
            out += DeadLettered(m.id)
            deadRoom -= 1
        else
          out += Received(false, m.id, newReceipt(), nowMs + visibilityMs)
          delivered += 1
    out.result()

  def receiveDead(nowMs: Long, max: Int, visibilityMs: Long, newReceipt: () => String) =
    dead.iterator
      .filter(_.visibleAt(nowMs))
      .take(max)
      .map(m => Received(true, m.id, newReceipt(), nowMs + visibilityMs))
      .toVector

  /** The delete of the delivery `receipt`, if it is the latest delivery of a message. */
  def delete(dead: Boolean, receipt: String): Option[QueueEvent] =
    (if dead then this.dead else main)
      .find(_.receipt.contains(receipt))
      .map(m => Deleted(dead, m.id))

object QueueState:
  val empty: QueueState = QueueState(Vector.empty, Vector.empty)

/** Base of the local queues: the [[QueueState]] logic, the receive wait, and the counters.
  *
  * @param nowMs
  *   wall clock in ms (tests pass a manual clock).
  * @param sleep
  *   pauses while a receive waits (tests record instead of sleeping).
  * @param ids
  *   message IDs and receipts (UUIDs by default).
  */
abstract class LocalJobQueue(
    settings: JobQueueSettings,
    nowMs: () => Long,
    sleep: Long => Unit,
    ids: () => String
) extends JobQueue:
  private val counters = QueueCounters()

  /** Runs `f` on the current state atomically and applies (and, for the file queue, persists) the
    * events it returns.
    */
  protected def transact[A](f: QueueState => (Vector[QueueEvent], A)): Either[StoreError, A]

  private def visibilityMs = settings.visibilityTimeoutSeconds.toLong * 1000L

  def send(message: JobMessage): Either[StoreError, String] =
    counters.count(counters.sent, counters.sendFailures)(
      JobQueue.encode(message).flatMap { body =>
        val id = ids()
        transact(s =>
          s.send(id, body, settings.capacity) match
            case Left(e)  => (Vector.empty, Left(e))
            case Right(e) => (Vector(e), Right(id))
        ).flatten
      }
    )

  private def deliveries(events: Vector[QueueEvent], s: QueueState): Vector[ReceivedJob] =
    val after = events.foldLeft(s)(_.applyEvent(_))
    events.collect { case QueueEvent.Received(d, id, receipt, _) =>
      val m = (if d then after.dead else after.main).find(_.id == id).get
      ReceivedJob(id, receipt, m.receiveCount, JobQueue.decode(m.body))
    }

  def receive(maxMessages: Int): Either[StoreError, Vector[ReceivedJob]] =
    JobQueue.checkBatch(maxMessages).flatMap { _ =>
      val waitMs = settings.receiveWaitSeconds.toLong * 1000L
      val start = nowMs()
      def once(): Either[StoreError, Vector[ReceivedJob]] = transact { s =>
        val events = s.receive(
          nowMs(),
          maxMessages,
          visibilityMs,
          settings.maxReceives,
          settings.capacity,
          ids
        )
        counters.deadLettered.addAndGet(events.count(_.isInstanceOf[QueueEvent.DeadLettered]))
        (events, deliveries(events, s))
      }
      var result = once()
      while result.exists(_.isEmpty) && nowMs() - start < waitMs do
        sleep(math.min(LocalJobQueue.PollMs, waitMs - (nowMs() - start)))
        result = once()
      result.foreach(r => counters.received.addAndGet(r.size))
      result
    }

  def delete(receipt: String): Either[StoreError, Unit] =
    counters.count(counters.deleted, counters.deleteFailures)(
      JobQueue
        .checkReceipt(receipt)
        .flatMap(_ => transact(s => (s.delete(false, receipt).toVector, ())))
    )

  def receiveDeadLetters(maxMessages: Int): Either[StoreError, Vector[ReceivedJob]] =
    JobQueue.checkBatch(maxMessages).flatMap { _ =>
      val r = transact { s =>
        val events = s.receiveDead(nowMs(), maxMessages, visibilityMs, ids)
        (events, deliveries(events, s))
      }
      r.foreach(v => counters.deadLetterReceived.addAndGet(v.size))
      r
    }

  def deleteDeadLetter(receipt: String): Either[StoreError, Unit] =
    counters.count(counters.deleted, counters.deleteFailures)(
      JobQueue
        .checkReceipt(receipt)
        .flatMap(_ => transact(s => (s.delete(true, receipt).toVector, ())))
    )

  def stats: QueueStats = counters.snapshot

object LocalJobQueue:
  /** Poll interval of a waiting local receive. */
  val PollMs: Long = 200L

  def systemIds: () => String = () => UUID.randomUUID().toString

  def systemSleep: Long => Unit = ms => if ms > 0 then Thread.sleep(ms)

/** The bounded in-process queue: one JVM only (query-api and job-worker in the same process, and
  * tests). Lost when the process exits.
  */
final class InProcessJobQueue(
    settings: JobQueueSettings,
    nowMs: () => Long = () => System.currentTimeMillis(),
    sleep: Long => Unit = LocalJobQueue.systemSleep,
    ids: () => String = LocalJobQueue.systemIds
) extends LocalJobQueue(settings, nowMs, sleep, ids):
  private var state = QueueState.empty

  protected def transact[A](f: QueueState => (Vector[QueueEvent], A)): Either[StoreError, A] =
    synchronized {
      val (events, a) = f(state)
      state = events.foldLeft(state)(_.applyEvent(_))
      Right(a)
    }

  /** Current state (test inspection). */
  def snapshot: QueueState = synchronized(state)

  def ping(): Either[StoreError, Unit] = Right(())
  def close(): Unit = ()

/** The bounded local queue shared by separate local processes (query-api and job-worker started as
  * separate JVMs): the [[QueueState]] events in one append-only file through [[LockedLog]], so it
  * survives restarts and its operations are atomic across processes. The file only grows (one line
  * per event); start a fresh file per local deployment when it gets large.
  */
final class FileJobQueue(
    path: Path,
    settings: JobQueueSettings,
    nowMs: () => Long = () => System.currentTimeMillis(),
    sleep: Long => Unit = LocalJobQueue.systemSleep,
    ids: () => String = LocalJobQueue.systemIds
) extends LocalJobQueue(settings, nowMs, sleep, ids):
  private var state = QueueState.empty
  private val log = LockedLog(
    path,
    line => QueueEvent.fromLine(line).map(e => state = state.applyEvent(e))
  )

  def file: Path = log.path

  protected def transact[A](f: QueueState => (Vector[QueueEvent], A)): Either[StoreError, A] =
    StoreError.guard("job queue")(log.locked { append =>
      val (events, a) = f(state)
      events.foreach(e => append(QueueEvent.toLine(e)))
      a
    })

  /** Current state after catching up with other processes (test inspection). */
  def snapshot: Either[StoreError, QueueState] = transact(s => (Vector.empty, s))

  def ping(): Either[StoreError, Unit] = StoreError.guard("job queue")(log.refresh())
  def close(): Unit = log.close()
