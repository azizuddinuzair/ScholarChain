package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.Duration
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

import software.amazon.awssdk.services.dynamodb.model.{AttributeValue, PutItemRequest}

import scholarchain.core.api.*
import scholarchain.core.config.{
  QueueBackend,
  RuntimeOutputConfig,
  ScholarChainConfig,
  StoreBackend
}
import scholarchain.storage.Fixtures.recordingRetrier
import scholarchain.storage.ServiceFixtures.*
import scholarchain.storage.service.*

/** Phase 10 service stores: the versioned-table port, the idempotency, job, and answer stores over
  * it, run with the same expectations over the in-memory table, the local file adapter, and the
  * DynamoDB adapter against a fake SDK client (parity), plus adapter-specific behaviour and the
  * config selection. No AWS call is made.
  */
class ServiceStoresSuite extends munit.FunSuite:
  private val Ttl = 86400L
  private val RecordTtl = 604800L
  private val Stale = Duration.ofSeconds(300)

  private def tmp(): Path = Files.createTempDirectory("svc-stores")

  /** (idempotency table, jobs table) of one adapter. */
  private val adapters: Vector[(String, () => (VersionedTable, VersionedTable))] = Vector(
    "in-memory" -> (() => (InMemoryVersionedTable(), InMemoryVersionedTable())),
    "local file" -> (() =>
      val d = tmp()
      (
        FileVersionedTable(d.resolve("idempotency.jsonl")),
        FileVersionedTable(d.resolve("jobs.jsonl"))
      )
    ),
    "DynamoDB (fake client)" -> (() =>
      val c = FakeDynamoDbClient()
      (DynamoVersionedTable(c, "test-idempotency"), DynamoVersionedTable(c, "test-jobs"))
    )
  )

  private def stores(make: () => (VersionedTable, VersionedTable)): ServiceStores =
    val (i, j) = make()
    ServiceStores.over(i, j, recordingRetrier()._1, Ttl, RecordTtl)

  private def right[A](e: Either[StoreError, A]): A =
    e.fold(err => fail(s"unexpected store error: $err"), identity)

  for (name, make) <- adapters do
    test(s"$name: versioned table writes are conditional (create once, replace by version)") {
      val (t, _) = make()
      assert(t.create("k", "{\"a\":1}", 10L))
      assert(!t.create("k", "{\"a\":2}", 10L), "a second create never overwrites")
      assertEquals(t.get("k").map(i => (i.body, i.version)), Some(("{\"a\":1}", 1L)))
      assert(!t.replace("k", "{\"a\":3}", 10L, 2L), "a stale version is refused")
      assert(t.replace("k", "{\"a\":3}", 10L, 1L))
      assertEquals(t.get("k").map(i => (i.body, i.version)), Some(("{\"a\":3}", 2L)))
      assert(!t.replace("absent", "{}", 10L, 1L), "replace never creates")
      assertEquals(t.get("absent"), None)
      assertEquals(t.get("k").get.bodySha256, Digests.sha256Hex("{\"a\":3}"))
    }

    test(s"$name: two writers of an identical item: only the first wins (no false success)") {
      val (t, _) = make()
      val ops = VersionedOps(t, recordingRetrier()._1, "test")
      assertEquals(ops.create("k", "{\"same\":1}", 10L), Right(true))
      assertEquals(ops.create("k", "{\"same\":1}", 10L), Right(false))
      assertEquals(ops.replace("k", "{\"same\":2}", 10L, 1L), Right(true))
      assertEquals(ops.replace("k", "{\"same\":2}", 10L, 1L), Right(false))
    }

    test(s"$name: idempotency claim, replay, conflict, and in-progress follow core's rules") {
      val s = stores(make).idempotency
      val c1 = right(s.claim("idem-1", HashA, "qry-a", T0))
      val created = c1 match
        case IdempotencyClaim.Created(r) => r
        case other                       => fail(s"expected Created, got $other")
      assertEquals(created.state, IdempotencyState.IN_PROGRESS)
      assertEquals(created.queryId, "qry-a")
      assertEquals(created.expiresAt, T0.plusSeconds(Ttl).toString)
      // Same body while running: in progress (409, retryable); different body: conflict.
      assert(
        right(s.claim("idem-1", HashA, "qry-b", T0.plusSeconds(1)))
          .isInstanceOf[IdempotencyClaim.InProgress]
      )
      assertEquals(
        right(s.claim("idem-1", HashB, "qry-b", T0.plusSeconds(1))),
        IdempotencyClaim.Conflict
      )
      val ref = ResponseRef.accepted("qry-a", "job-a")
      val done = right(s.complete("idem-1", ref, T0.plusSeconds(2)))
      assertEquals(done.state, IdempotencyState.COMPLETED)
      assertEquals(right(s.complete("idem-1", ref, T0.plusSeconds(3))), done, "complete repeats")
      right(s.claim("idem-1", HashA, "qry-c", T0.plusSeconds(4))) match
        case IdempotencyClaim.Replay(r, got) =>
          assertEquals(got, ref)
          assertEquals(r.queryId, "qry-a", "the replay names the original query")
        case other => fail(s"expected Replay, got $other")
      assertEquals(
        right(s.claim("idem-1", HashB, "qry-c", T0.plusSeconds(4))),
        IdempotencyClaim.Conflict
      )
      // Completing with another query's response is refused.
      assert(s.complete("idem-1", ResponseRef.answer("qry-x"), T0).isLeft)
      assertEquals(right(s.get("idem-1")).map(_.state), Some(IdempotencyState.COMPLETED))
      assertEquals(right(s.get("idem-unknown")), None)
    }

    test(s"$name: a FAILED record is taken over with its query ID; an expired one is replaced") {
      val s = stores(make).idempotency
      right(s.claim("idem-2", HashA, "qry-a", T0))
      assertEquals(right(s.fail("idem-2", T0.plusSeconds(1))).state, IdempotencyState.FAILED)
      assertEquals(right(s.fail("idem-2", T0.plusSeconds(2))).state, IdempotencyState.FAILED)
      right(s.claim("idem-2", HashA, "qry-new", T0.plusSeconds(3))) match
        case IdempotencyClaim.Created(r) =>
          assertEquals(r.state, IdempotencyState.IN_PROGRESS)
          assertEquals(r.queryId, "qry-a", "a retry keeps the original query ID")
        case other => fail(s"expected Created (retry), got $other")
      // After expiry the key is free, even for another body.
      val later = T0.plusSeconds(Ttl + 10)
      right(s.claim("idem-2", HashB, "qry-later", later)) match
        case IdempotencyClaim.Created(r) =>
          assertEquals((r.queryId, r.requestHash), ("qry-later", HashB))
        case other => fail(s"expected Created after expiry, got $other")
      assertEquals(right(s.claim("idem-2", HashA, "qry-z", later)), IdempotencyClaim.Conflict)
    }

    test(s"$name: idempotency inputs are checked (malformed key, unknown key)") {
      val s = stores(make).idempotency
      assertEquals(
        s.claim("bad key!", HashA, "qry-a", T0).left.map(_.kind),
        Left(StoreErrorKind.INVALID)
      )
      assertEquals(
        s.claim("idem-3", "not-a-hash", "qry-a", T0).left.map(_.kind),
        Left(StoreErrorKind.INVALID)
      )
      assertEquals(
        s.complete("idem-none", ResponseRef.answer("qry-a"), T0).left.map(_.kind),
        Left(StoreErrorKind.NOT_FOUND)
      )
    }

    test(s"$name: concurrent claims of one key: exactly one request owns it") {
      val s = stores(make).idempotency
      val pool = Executors.newFixedThreadPool(8)
      given ExecutionContext = ExecutionContext.fromExecutor(pool)
      try
        val start = CountDownLatch(1)
        val all = (1 to 8).map(i =>
          Future {
            start.await()
            s.claim("idem-race", HashA, s"qry-$i", T0)
          }
        )
        start.countDown()
        val results = Await.result(Future.sequence(all), 60.seconds)
        val owners = results.collect { case Right(IdempotencyClaim.Created(r)) => r.queryId }
        assertEquals(owners.size, 1, results.toString)
        assert(
          results.forall {
            case Right(IdempotencyClaim.Created(_)) | Right(IdempotencyClaim.InProgress(_)) => true
            case Left(e) => e.kind == StoreErrorKind.CONTENDED
            case _       => false
          },
          results.toString
        )
        assertEquals(right(s.get("idem-race")).map(_.queryId), Some(owners.head))
      finally
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS)
    }

    test(s"$name: job records move only QUEUED->RUNNING->SUCCEEDED|FAILED, conditionally") {
      val s = stores(make).jobs
      val q = job("job-1")
      assertEquals(right(s.create(q)), JobCreate.Created(q))
      assertEquals(right(s.create(q)), JobCreate.Created(q), "an identical create repeats")
      val other = JobRecord.queued("job-1", "qry-other", HashB, T0)
      assertEquals(
        right(s.create(other)),
        JobCreate.Exists(q),
        "a different record never overwrites"
      )
      val running = right(s.claim("job-1", T0.plusSeconds(1), Stale)) match
        case JobUpdate.Applied(r) => r
        case other                => fail(s"expected Applied, got $other")
      assertEquals((running.state, running.attempts), (JobState.RUNNING, 1))
      // A fresh RUNNING job belongs to another worker (a duplicate delivery).
      assert(right(s.claim("job-1", T0.plusSeconds(2), Stale)).isInstanceOf[JobUpdate.Refused])
      // Re-delivery after the visibility timeout takes it over.
      val again = right(s.claim("job-1", T0.plusSeconds(400), Stale)) match
        case JobUpdate.Applied(r) => r
        case other                => fail(s"expected Applied, got $other")
      assertEquals(again.attempts, 2)
      right(s.reportStage("job-1", "CLAIM_VERIFICATION", T0.plusSeconds(401)))
      val ok = right(s.succeed("job-1", T0.plusSeconds(402))) match
        case JobUpdate.Applied(r) => r
        case other                => fail(s"expected Applied, got $other")
      assertEquals(ok.state, JobState.SUCCEEDED)
      assertEquals(ok.stage, Some("CLAIM_VERIFICATION"))
      assertEquals(ok.resultUrl, Some(ApiPaths.jobResult("job-1")))
      val err = ApiError.of(ApiErrorCode.values.head, "x", "trace-1")
      right(s.fail("job-1", err, T0.plusSeconds(403))) match
        case JobUpdate.Refused(_, current) => assertEquals(current, ok)
        case other                         => fail(s"a terminal job never changes: $other")
      assertEquals(right(s.get("job-1")), Some(ok))
      // QUEUED -> FAILED (dead-letter) is allowed; QUEUED -> SUCCEEDED is not.
      right(s.create(job("job-2")))
      assert(right(s.succeed("job-2", T0.plusSeconds(5))).isInstanceOf[JobUpdate.Refused])
      assert(right(s.fail("job-2", err, T0.plusSeconds(5))).isInstanceOf[JobUpdate.Applied])
      assertEquals(right(s.get("job-2")).map(_.state), Some(JobState.FAILED))
    }

    test(s"$name: job store refusals (identity change, not QUEUED, unknown job, malformed ID)") {
      val s = stores(make).jobs
      right(s.create(job("job-3")))
      right(s.update("job-3", r => Right(r.copy(queryId = "qry-hijack")))) match
        case JobUpdate.Refused(reason, _) => assert(reason.contains("identity"), reason)
        case other                        => fail(s"expected Refused, got $other")
      val running = job("job-4").claim(T0).toOption.get
      assertEquals(s.create(running).left.map(_.kind), Left(StoreErrorKind.INVALID))
      assertEquals(s.claim("job-none", T0, Stale).left.map(_.kind), Left(StoreErrorKind.NOT_FOUND))
      assertEquals(s.get("bad id!").left.map(_.kind), Left(StoreErrorKind.INVALID))
    }

    test(s"$name: concurrent claims of one QUEUED job: exactly one worker runs it") {
      val s = stores(make).jobs
      right(s.create(job("job-race")))
      val pool = Executors.newFixedThreadPool(6)
      given ExecutionContext = ExecutionContext.fromExecutor(pool)
      try
        val start = CountDownLatch(1)
        val all = (1 to 6).map(_ =>
          Future {
            start.await()
            s.claim("job-race", T0.plusSeconds(1), Stale)
          }
        )
        start.countDown()
        val results = Await.result(Future.sequence(all), 60.seconds)
        assertEquals(
          results.count(_.exists(_.isInstanceOf[JobUpdate.Applied])),
          1,
          results.toString
        )
        assertEquals(right(s.get("job-race")).map(_.attempts), Some(1))
      finally
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS)
    }

    test(s"$name: answers are write-once by query ID") {
      val s = stores(make).answers
      assertEquals(right(s.put(answer, T0)), AnswerPut.Stored)
      assertEquals(
        right(s.put(answer, T0.plusSeconds(5))),
        AnswerPut.Stored,
        "a repeat is idempotent"
      )
      val changed = answer.copy(answer = answer.answer.copy(uncertaintyNotes = Vector("Other.")))
      assertEquals(QueryAnswer.validate(changed), Vector.empty, "the changed answer is valid")
      assertEquals(right(s.put(changed, T0)), AnswerPut.Conflict)
      assertEquals(right(s.get(answer.queryId)), Some(answer))
      assertEquals(right(s.get("qry-none")), None)
      assertEquals(s.get("bad id!").left.map(_.kind), Left(StoreErrorKind.INVALID))
    }

    test(s"$name: readiness probe reads without writing") {
      val st = stores(make)
      assertEquals(st.ping(), Right(()))
      st.close()
    }

  // ---- DynamoDB adapter specifics ---------------------------------------------------------------

  private def dynamo() =
    val c = FakeDynamoDbClient()
    val (retrier, sleeps) = recordingRetrier()
    (
      c,
      ServiceStores.over(
        DynamoVersionedTable(c, "t-idem"),
        DynamoVersionedTable(c, "t-jobs"),
        retrier,
        Ttl,
        RecordTtl
      ),
      sleeps
    )

  test("DynamoDB: items carry the service item schema, content hash, version, and TTL") {
    val (c, s, _) = dynamo()
    right(s.jobs.create(job("job-9")))
    val item = c.item("t-jobs", "job#job-9").get
    assertEquals(item.keySet, Set("pk", "body", "version", "expiresAt", "bodySha256", "itemSchema"))
    assertEquals(item("version").n(), "1")
    assertEquals(item("itemSchema").s(), "dynamodb-service-items-v1")
    assertEquals(item("bodySha256").s(), Digests.sha256Hex(item("body").s()))
    assertEquals(item("expiresAt").n().toLong, T0.getEpochSecond + RecordTtl)
    right(s.idempotency.claim("idem-9", HashA, "qry-9", T0))
    assertEquals(c.item("t-idem", "idem-9").get("expiresAt").n().toLong, T0.getEpochSecond + Ttl)
    val puts = c.requests.collect { case p: PutItemRequest => p.conditionExpression() }.toSet
    assertEquals(puts, Set(DynamoVersionedTable.CreateCondition))
    right(s.jobs.claim("job-9", T0.plusSeconds(1), Stale))
    assertEquals(c.item("t-jobs", "job#job-9").get("version").n(), "2")
    assertEquals(
      c.item("t-jobs", "job#job-9").get("expiresAt").n().toLong,
      T0.getEpochSecond + RecordTtl,
      "a transition keeps the record's expiry"
    )
  }

  test(
    "DynamoDB: transient failures are retried with backoff and counted; exhaustion is UNAVAILABLE"
  ) {
    val (c, s, sleeps) = dynamo()
    c.failNext(2)
    assert(s.jobs.create(job("job-10")).isRight)
    assertEquals(sleeps.size, 2)
    c.failNext(100)
    val e = s.jobs.get("job-10").left.toOption.get
    assertEquals((e.kind, e.retryable), (StoreErrorKind.UNAVAILABLE, true))
    assert(!e.message.contains("job-10"), "errors never repeat record contents")
  }

  test("DynamoDB: a retried conditional write whose first response was lost counts as written") {
    val (c, s, _) = dynamo()
    c.loseNextResponses(1)
    assertEquals(right(s.jobs.create(job("job-11"))), JobCreate.Created(job("job-11")))
    c.loseNextResponses(1)
    assert(right(s.jobs.claim("job-11", T0.plusSeconds(1), Stale)).isInstanceOf[JobUpdate.Applied])
    assertEquals(
      right(s.jobs.get("job-11")).map(r => (r.state, r.attempts)),
      Some((JobState.RUNNING, 1))
    )
    c.loseNextResponses(1)
    assert(
      right(s.idempotency.claim("idem-11", HashA, "qry-11", T0))
        .isInstanceOf[IdempotencyClaim.Created]
    )
  }

  test("DynamoDB: a tampered item is CORRUPT, never served") {
    val (c, s, _) = dynamo()
    right(s.jobs.create(job("job-12")))
    c.tamper("t-jobs", "job#job-12", "body", AttributeValue.builder().s("{\"x\":1}").build())
    assertEquals(s.jobs.get("job-12").left.map(_.kind), Left(StoreErrorKind.CORRUPT))
  }

  // ---- Local file adapter specifics -------------------------------------------------------------

  test("local file: two instances (two processes) share one file and its conditions") {
    val f = tmp().resolve("jobs.jsonl")
    val a = FileVersionedTable(f)
    val b = FileVersionedTable(f)
    assert(a.create("k", "{\"v\":1}", 1L))
    assert(!b.create("k", "{\"v\":2}", 1L), "b sees a's write")
    assert(b.replace("k", "{\"v\":3}", 1L, 1L))
    assert(!a.replace("k", "{\"v\":4}", 1L, 1L), "a's stale version is refused")
    assertEquals(a.get("k").map(_.body), Some("{\"v\":3}"))
    a.close()
    b.close()
    val reopened = FileVersionedTable(f)
    assertEquals(reopened.get("k").map(i => (i.body, i.version)), Some(("{\"v\":3}", 2L)))
    assertEquals(Files.readAllLines(f).size, 2, "append-only: one line per write")
    reopened.close()
  }

  test("local file: a torn last line is refused, never skipped") {
    val f = tmp().resolve("jobs.jsonl")
    val a = FileVersionedTable(f)
    assert(a.create("k", "{}", 1L))
    a.close()
    Files.write(f, "{\"key\":\"x\"".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND)
    val s = ServiceStores.over(
      InMemoryVersionedTable(),
      FileVersionedTable(f),
      recordingRetrier()._1,
      Ttl,
      RecordTtl
    )
    assertEquals(s.jobs.get("job-1").left.map(_.kind), Left(StoreErrorKind.UNAVAILABLE))
  }

  // ---- Config selection -------------------------------------------------------------------------

  private def withSwitches(c: ScholarChainConfig, stores: StoreBackend, queue: QueueBackend) =
    c.copy(switches = c.switches.copy(stores = stores, queue = queue))

  test("config: stores=local opens the shared files under <runtimeOutput.root>/service-stores") {
    val root = tmp()
    val cfg = Fixtures.config.copy(runtimeOutput = RuntimeOutputConfig(root.toString))
    assertEquals(cfg.switches.stores, StoreBackend.LOCAL, "local is the default")
    val st = ServiceStores.fromConfig(cfg).fold(es => fail(es.toString), identity)
    right(st.jobs.create(job("job-20")))
    st.close()
    assert(Files.isRegularFile(root.resolve("service-stores/jobs.jsonl")))
    // A second process opening the same configuration sees the record.
    val other = ServiceStores.fromConfig(cfg).fold(es => fail(es.toString), identity)
    assertEquals(right(other.jobs.get("job-20")).map(_.jobId), Some("job-20"))
    other.close()
  }

  test("config: stores=aws refuses to start without the Region and both service tables") {
    val cfg = withSwitches(Fixtures.config, StoreBackend.AWS, QueueBackend.LOCAL)
    val vars = ServiceStores.fromConfig(cfg).left.toOption.get.flatMap(_.envVar).toSet
    assertEquals(
      vars,
      Set(
        "AWS_REGION",
        "SCHOLARCHAIN_DYNAMODB_IDEMPOTENCY_TABLE",
        "SCHOLARCHAIN_DYNAMODB_JOBS_TABLE"
      )
    )
  }

  test(
    "config: queue=local selects the in-process or shared-file queue; queue=sqs needs its names"
  ) {
    val root = tmp()
    val cfg = Fixtures.config.copy(runtimeOutput = RuntimeOutputConfig(root.toString))
    assertEquals(cfg.switches.queue, QueueBackend.LOCAL, "local is the default")
    assert(
      JobQueues.fromConfig(cfg, LocalQueueMode.IN_PROCESS).exists(_.isInstanceOf[InProcessJobQueue])
    )
    val shared =
      JobQueues.fromConfig(cfg, LocalQueueMode.SHARED_FILE).fold(es => fail(es.toString), identity)
    assert(shared.isInstanceOf[FileJobQueue])
    assertEquals(
      shared.asInstanceOf[FileJobQueue].file,
      root.resolve("service-stores/job-queue.jsonl").toAbsolutePath.normalize
    )
    shared.close()
    val sqs = withSwitches(Fixtures.config, StoreBackend.LOCAL, QueueBackend.SQS)
    assertEquals(
      JobQueues
        .fromConfig(sqs, LocalQueueMode.IN_PROCESS)
        .left
        .toOption
        .get
        .flatMap(_.envVar)
        .toSet,
      Set("AWS_REGION", "SCHOLARCHAIN_JOBS_QUEUE_NAME", "SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME")
    )
  }
