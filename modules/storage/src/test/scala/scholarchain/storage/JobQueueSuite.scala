package scholarchain.storage

import java.nio.file.{Files, Path}

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.api.JobMessage
import scholarchain.storage.Fixtures.recordingRetrier
import scholarchain.storage.ServiceFixtures.*
import scholarchain.storage.service.*

/** Phase 10 job queue port: the same contract over the in-process queue and the shared-file queue
  * (manual clock, no sleeping), and the SQS adapter against a fake SDK client with a redrive
  * policy. No AWS call is made.
  */
class JobQueueSuite extends munit.FunSuite:
  private val Settings = JobQueueSettings(
    visibilityTimeoutSeconds = 30,
    maxReceives = 2,
    receiveWaitSeconds = 0,
    capacity = 3
  )

  /** A manual clock that `sleep` advances, and the sleeps it saw. */
  final class Clock:
    var now: Long = 5000000L
    val sleeps: ArrayBuffer[Long] = ArrayBuffer.empty
    def sleep(ms: Long): Unit =
      sleeps += ms
      now += ms
    def advanceSeconds(s: Int): Unit = now += s * 1000L

  private def ids(): () => String =
    var n = 0
    () => { n += 1; s"id-$n" }

  private def tmp(): Path = Files.createTempDirectory("job-queue")

  private val locals: Vector[(String, (JobQueueSettings, Clock) => LocalJobQueue)] = Vector(
    "in-process" -> ((s, c) => InProcessJobQueue(s, () => c.now, c.sleep, ids())),
    "shared file" -> ((s, c) =>
      FileJobQueue(tmp().resolve("job-queue.jsonl"), s, () => c.now, c.sleep, ids())
    )
  )

  private def right[A](e: Either[StoreError, A]): A =
    e.fold(err => fail(s"unexpected queue error: $err"), identity)

  for (name, make) <- locals do
    test(s"$name: at-least-once delivery with visibility timeout and receipt-based delete") {
      val c = Clock()
      val q = make(Settings, c)
      val m1 = message("job-1")
      val m2 = message("job-2", "Who bridges communities?")
      right(q.send(m1))
      right(q.send(m2))
      val first = right(q.receive(10))
      assertEquals(first.map(_.message), Vector(Right(m1), Right(m2)), "send order")
      assertEquals(first.map(_.receiveCount), Vector(1, 1))
      assertEquals(right(q.receive(10)), Vector.empty, "received messages are invisible")
      right(q.delete(first(1).receipt))
      c.advanceSeconds(31)
      val again = right(q.receive(10))
      assertEquals(again.map(_.messageId), Vector(first(0).messageId), "undeleted message returns")
      assertEquals(again.head.receiveCount, 2)
      assertNotEquals(again.head.receipt, first(0).receipt, "each delivery has a new receipt")
      right(q.delete(first(0).receipt))
      c.advanceSeconds(31)
      assertEquals(right(q.receive(10)).size, 0, "the message moved on after max receives")
      assertEquals(right(q.receiveDeadLetters(10)).map(_.messageId), Vector(first(0).messageId))
      q.close()
    }

    test(s"$name: dead-letter path after maxReceives, then delete there") {
      val c = Clock()
      val q = make(Settings, c)
      right(q.send(message("job-poison")))
      (1 to Settings.maxReceives).foreach { i =>
        assertEquals(right(q.receive(1)).map(_.receiveCount), Vector(i))
        c.advanceSeconds(31)
      }
      assertEquals(right(q.receive(1)), Vector.empty)
      val dead = right(q.receiveDeadLetters(10))
      assertEquals(dead.map(_.message.map(_.jobId)), Vector(Right("job-poison")))
      assertEquals(right(q.receiveDeadLetters(10)), Vector.empty, "dead letters are invisible too")
      right(q.deleteDeadLetter(dead.head.receipt))
      c.advanceSeconds(31)
      assertEquals(right(q.receiveDeadLetters(10)), Vector.empty)
      assertEquals(q.stats.deadLettered, 1L)
      assertEquals(q.stats.received, Settings.maxReceives.toLong)
      q.close()
    }

    test(s"$name: bounded: a send beyond capacity is FULL (retryable) and counted") {
      val q = make(Settings, Clock())
      (1 to Settings.capacity).foreach(i => right(q.send(message(s"job-$i"))))
      val e = q.send(message("job-over")).left.toOption.get
      assertEquals((e.kind, e.retryable), (StoreErrorKind.FULL, true))
      assertEquals((q.stats.sent, q.stats.sendFailures), (Settings.capacity.toLong, 1L))
      q.close()
    }

    test(s"$name: invalid input is refused (bad message, batch size, receipt)") {
      val q = make(Settings, Clock())
      val bad = message("job-1").copy(requestHash = HashB)
      assertEquals(q.send(bad).left.map(_.kind), Left(StoreErrorKind.INVALID))
      assertEquals(q.receive(0).left.map(_.kind), Left(StoreErrorKind.INVALID))
      assertEquals(q.receive(11).left.map(_.kind), Left(StoreErrorKind.INVALID))
      assertEquals(q.delete("").left.map(_.kind), Left(StoreErrorKind.INVALID))
      assertEquals(q.delete("unknown-receipt"), Right(()), "an unknown receipt deletes nothing")
      assertEquals(q.ping(), Right(()))
      q.close()
    }

    test(s"$name: an empty receive waits up to receiveWaitSeconds in bounded polls") {
      val c = Clock()
      val q = make(Settings.copy(receiveWaitSeconds = 1), c)
      assertEquals(right(q.receive(1)), Vector.empty)
      assertEquals(c.sleeps.sum, 1000L)
      assert(c.sleeps.forall(_ <= LocalJobQueue.PollMs))
      q.close()
    }

  test("shared file: separate instances (processes) share messages, receipts, and restarts") {
    val f = tmp().resolve("job-queue.jsonl")
    val c = Clock()
    val api =
      FileJobQueue(f, Settings, () => c.now, c.sleep, () => java.util.UUID.randomUUID.toString)
    val worker =
      FileJobQueue(f, Settings, () => c.now, c.sleep, () => java.util.UUID.randomUUID.toString)
    right(api.send(message("job-1")))
    val got = right(worker.receive(10))
    assertEquals(got.map(_.message.map(_.jobId)), Vector(Right("job-1")))
    assertEquals(right(api.receive(10)), Vector.empty, "invisible to every process")
    right(api.delete(got.head.receipt))
    api.close()
    worker.close()
    val restarted = FileJobQueue(f, Settings, () => c.now + 60000L, c.sleep)
    assertEquals(right(restarted.snapshot).main, Vector.empty, "the delete survived the restart")
    restarted.close()
  }

  test("decode never repeats a poison body") {
    val secret = "do-not-echo-this-body"
    val e = JobQueue.decode(s"""{"x":"$secret"}""").left.toOption.get
    assert(!e.contains(secret), e)
    assert(JobQueue.decode("not json").isLeft)
    assertEquals(JobQueue.decode(upickle.default.write(message())), Right(message()))
  }

  // ---- SQS adapter against the fake client ------------------------------------------------------

  private val SqsSettings = Settings.copy(receiveWaitSeconds = 5)

  private def sqs(
      redrive: Boolean = true,
      maxReceiveCount: Int = 2,
      dlqName: String = "jobs-dlq"
  ): (FakeSqsClient, Either[String, SqsJobQueue], ArrayBuffer[Long]) =
    val fake = FakeSqsClient()
    fake.addQueue("jobs-dlq")
    fake.addQueue("jobs", if redrive then fake.redrive(dlqName, maxReceiveCount) else Map.empty)
    val (retrier, sleeps) = recordingRetrier()
    (fake, SqsJobQueue.connect(fake, "jobs", "jobs-dlq", SqsSettings, retrier, 1000L), sleeps)

  test("SQS: connect resolves both queues and verifies the redrive policy") {
    val (_, q, _) = sqs()
    assertEquals(
      q.map(x => (x.queueUrl, x.deadLetterQueueUrl)),
      Right(("fake://sqs/jobs", "fake://sqs/jobs-dlq"))
    )
    assert(sqs(redrive = false)._2.left.exists(_.contains("RedrivePolicy")))
    assert(sqs(dlqName = "elsewhere")._2.left.exists(_.contains("dead-letter queue")))
    assert(sqs(maxReceiveCount = 5)._2.left.exists(_.contains("maxReceiveCount")))
    val fake = FakeSqsClient()
    val missing =
      SqsJobQueue.connect(fake, "jobs", "jobs-dlq", SqsSettings, recordingRetrier()._1, 1000L)
    assert(missing.left.exists(_.contains("jobs.queueName")), missing.toString)
  }

  test("SQS: send, receive with visibility timeout and long poll, delete") {
    val (fake, connected, _) = sqs()
    val q = connected.toOption.get
    val id = right(q.send(message("job-1")))
    assertEquals(fake.messages("fake://sqs/jobs").map(_.id), Vector(id))
    assertEquals(
      JobQueue.decode(fake.messages("fake://sqs/jobs").head.body),
      Right(message("job-1")),
      "the body is the job-message-v1 document"
    )
    val got = right(q.receive(10))
    assertEquals(got.map(r => (r.messageId, r.receiveCount)), Vector((id, 1)))
    assertEquals(got.head.message, Right(message("job-1")))
    val req = fake.receiveRequests.last
    assertEquals(
      (req.visibilityTimeout().toInt, req.waitTimeSeconds().toInt, req.maxNumberOfMessages().toInt),
      (30, 5, 10)
    )
    assert(req.messageSystemAttributeNamesAsStrings().contains("ApproximateReceiveCount"))
    assertEquals(
      req.overrideConfiguration().get.apiCallTimeout().get.toMillis,
      1000L + 5000L,
      "a long poll gets its wait on top of the API call timeout"
    )
    right(q.delete(got.head.receipt))
    assertEquals(fake.messages("fake://sqs/jobs"), Vector.empty)
    assertEquals(q.ping(), Right(()))
    assertEquals(q.receive(11).left.map(_.kind), Left(StoreErrorKind.INVALID))
  }

  test("SQS: redrive moves an undeleted message to the dead-letter queue after maxReceives") {
    val (fake, connected, _) = sqs()
    val q = connected.toOption.get
    right(q.send(message("job-poison")))
    (1 to 2).foreach { i =>
      assertEquals(right(q.receive(1)).map(_.receiveCount), Vector(i))
      fake.nowMs += 31000L
    }
    assertEquals(right(q.receive(1)), Vector.empty)
    val dead = right(q.receiveDeadLetters(10))
    assertEquals(dead.map(_.message.map(_.jobId)), Vector(Right("job-poison")))
    assertEquals(
      fake.receiveRequests.last.waitTimeSeconds().toInt,
      0,
      "dead letters do not long-poll"
    )
    right(q.deleteDeadLetter(dead.head.receipt))
    assertEquals(fake.messages("fake://sqs/jobs-dlq"), Vector.empty)
  }

  test("SQS: a poison body is delivered as Left without its contents") {
    val (fake, connected, _) = sqs()
    val q = connected.toOption.get
    fake.plant("fake://sqs/jobs", "secret-poison-body")
    val got = right(q.receive(10))
    assertEquals(got.size, 1)
    assert(got.head.message.left.exists(e => !e.contains("secret-poison-body")))
  }

  test("SQS: deletes are retried, sends and receives never are") {
    val (fake, connected, sleeps) = sqs()
    val q = connected.toOption.get
    fake.failNext(1)
    val e = q.send(message("job-1")).left.toOption.get
    assertEquals((e.kind, e.retryable), (StoreErrorKind.UNAVAILABLE, true))
    assertEquals(fake.sendCalls.size, 1, "a failed send is not retried (it could duplicate)")
    assertEquals(q.stats.sendFailures, 1L)
    right(q.send(message("job-1")))
    fake.failNext(1)
    assert(q.receive(1).isLeft, "a failed receive is not retried")
    val got = right(q.receive(1))
    val before = sleeps.size
    fake.failNext(1)
    right(q.delete(got.head.receipt))
    assertEquals(sleeps.size, before + 1, "one retry with backoff")
    assertEquals(fake.messages("fake://sqs/jobs"), Vector.empty)
    assertEquals(q.stats.deleted, 1L)
  }

  test("SQS: an invalid message is refused before any call") {
    val (fake, connected, _) = sqs()
    val q = connected.toOption.get
    val bad: JobMessage = message("job-1").copy(requestHash = HashB)
    assertEquals(q.send(bad).left.map(_.kind), Left(StoreErrorKind.INVALID))
    assertEquals(fake.sendCalls.size, 0)
  }
