package scholarchain.tests.runtime

import scholarchain.core.api.{ApiError, ApiErrorCode}
import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.wire.Wire
import scholarchain.storage.Retrier
import scholarchain.storage.service.{
  InMemoryVersionedTable,
  ServiceStores,
  VersionedItem,
  VersionedTable
}

/** A versioned table whose writes of answer records (`answer#<queryId>`) stall for `delayMs`, as a
  * write does when the JVM is paused by GC or paging under memory pressure.
  */
final class StallingAnswerTable(inner: VersionedTable) extends VersionedTable:
  @volatile var delayMs: Long = 0L
  private def stall(key: String): Unit =
    if key.startsWith("answer#") && delayMs > 0 then Thread.sleep(delayMs)
  def get(key: String): Option[VersionedItem] = inner.get(key)
  def create(key: String, body: String, expiresAt: Long): Boolean =
    stall(key)
    inner.create(key, body, expiresAt)
  def replace(key: String, body: String, expiresAt: Long, expectedVersion: Long): Boolean =
    stall(key)
    inner.replace(key, body, expiresAt, expectedVersion)
  def close(): Unit = inner.close()

/** Phase 11 step 1, item 7 (I14): the QueryApiSuite "504 instead of 200" under memory pressure.
  *
  * Mechanism reproduced here, scaled down: a synchronous query whose workflow already finished
  * still makes one store call, the answer write (`QueryService.storeAnswer` through
  * `Downstream.store`), bounded by `api.timeouts.storeMs` (2000 ms by default) on the shared
  * bounded pool. If that call (including its wait for a pool thread) takes longer, the request is
  * 504 DOWNSTREAM_TIMEOUT although the synchronous deadline (15000 ms) was never reached and no
  * handoff happened. QueryApiSuite's Harness runs with the default 2000 ms store timeout, so a GC
  * or paging stall of about 2 s during that write flips the expected 200 into 504.
  */
class SyncStoreTimeoutSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(120, "s")

  private def harness(storeMs: Long): (RtHarness, StallingAnswerTable) =
    val jobs = StallingAnswerTable(InMemoryVersionedTable())
    val cfg = RtFixtures.config
    val stores = ServiceStores.over(
      InMemoryVersionedTable(),
      jobs,
      Retrier.system(cfg.storage.retry),
      cfg.api.idempotencyTtlSeconds,
      cfg.jobs.recordTtlSeconds
    )
    val tweak = (c: ScholarChainConfig) =>
      c.copy(api = c.api.copy(timeouts = c.api.timeouts.copy(storeMs = storeMs)))
    (RtHarness(tweak = tweak, storesOverride = Some(stores), generousTimeouts = false), jobs)

  test("the default deadlines the services (and QueryApiSuite) run with") {
    val api = RtFixtures.config.api
    assertEquals(api.timeouts.storeMs, 2000L)
    assertEquals(api.synchronousDeadlineMs, 15000L)
  }

  test("I14 reproduced: an answer write slower than storeMs turns a finished query into 504") {
    val (h, table) = harness(storeMs = 150L)
    try
      table.delayMs = 600L
      val r = h.postQuery(Bodies.path())
      assertEquals(r.status, 504, r.body)
      val e = Wire.decode[ApiError](r.body).toOption.get
      assertEquals(e.error, ApiErrorCode.DOWNSTREAM_TIMEOUT)
      // The workflow itself finished: it made its one synthesis call.
      assertEquals(h.llmClient.get.requests.map(_.stage), Vector("synthesis"))
      // Not the synchronous-deadline path: no handoff to a job.
      assertEquals(h.queryMetrics.counter("jobs.handedOff"), 0L)
      assert(!h.logs.contains("\"handoff\""), h.logs)
    finally h.close()
  }

  test("control: the same query with a prompt answer write is 200") {
    val (h, table) = harness(storeMs = 150L)
    try
      table.delayMs = 0L
      val r = h.postQuery(Bodies.path())
      assertEquals(r.status, 200, r.body)
    finally h.close()
  }

  test("after such a 504 the key is FAILED, keeps its query ID, and that query's audit exists") {
    val (h, table) = harness(storeMs = 150L)
    try
      table.delayMs = 600L
      assertEquals(h.postQuery(Bodies.path(), "Idempotency-Key" -> "i14-key").status, 504)
      val rec = h.stores.idempotency.get("i14-key").toOption.flatten.get
      assertEquals(rec.state.toString, "FAILED")
      // The workflow wrote its audit record under the key's query ID before the write timed out.
      assert(h.audit.readQuery(rec.queryId).toOption.flatten.isDefined)
    finally h.close()
  }

  // Finding P11-F3 (owner service-engineer; IdempotencyRecord.retry in core keeps the query ID):
  // a retry with the same Idempotency-Key after a failure that happened once the workflow had run
  // (here the I14 answer-write timeout) reruns the workflow under the SAME query ID, whose audit
  // record already exists, so the rerun fails with 502 DOWNSTREAM_FAILURE ("the query workflow
  // failed at a downstream store"), and so does every further retry until the key expires.
  // Expected failure (munit .fail) until a retry either replays or uses a fresh query ID.
  test("P11-F3: a client retry with the same Idempotency-Key after the 504 succeeds".fail) {
    val (h, table) = harness(storeMs = 150L)
    try
      table.delayMs = 600L
      val first = h.postQuery(Bodies.path(), "Idempotency-Key" -> "i14-key-2")
      table.delayMs = 0L
      val retry = h.postQuery(Bodies.path(), "Idempotency-Key" -> "i14-key-2")
      assert(first.status == 504, first.body)
      assertEquals(retry.status, 200, retry.body)
    finally h.close()
  }
