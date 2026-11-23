package scholarchain.services

import scholarchain.core.api.*
import scholarchain.core.runtime.QueryAuditRecord
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.services.app.JobOutcome

/** Phase 10 Session B repair 02, ruling R1: the request's trace ID (from `traceparent`, else
  * `X-Request-Id`, else generated) reaches QueryWorkflow on the synchronous path, on the
  * asynchronous path (carried in the job message to the job worker), and on the deadline handoff,
  * and is stored on every audit record the workflow writes. So the response header, `GET
  * /v1/explain/{queryId}`, and the audit trail show the same trace ID. Scripted fake LLM only.
  */
class TracePropagationSuite extends munit.FunSuite:
  private def withHarness[A](h: => Harness)(f: Harness => A): A =
    val harness = h
    try f(harness)
    finally harness.close()

  private val TraceA = "0af7651916cd43dd8448eb211c80319c"
  private val TraceB = "4bf92f3577b34da6a3ce929d0e0e4736"
  private def traceparent(id: String) = "traceparent" -> s"00-$id-b7ad6b7169203331-01"

  private def explainOf(h: Harness, queryId: String): ExplainView =
    val r = h.getQuery(ApiPaths.explain(queryId))
    assertEquals(r.status, 200, r.body)
    Wire.decode[ExplainView](r.body).fold(es => fail(es.toString), identity)

  private def auditOf(h: Harness, queryId: String): QueryAuditRecord =
    h.audit
      .readQuery(queryId)
      .fold(es => fail(es.mkString("; ")), identity)
      .getOrElse(fail("no audit record"))
      .audit

  /** The header, the explain record, and the stored audit record carry `trace`; every audit line
    * the harness's store holds is a traced v5 record carrying one of `allowed`.
    */
  private def assertTraced(
      h: Harness,
      queryId: String,
      trace: String,
      allowed: Set[String]
  ): Unit =
    assertEquals(explainOf(h, queryId).traceId, Some(trace))
    val a = auditOf(h, queryId)
    assertEquals(a.traceId, Some(trace))
    assertEquals(a.schemaVersion, SchemaVersions.QueryAuditTraced)
    assertEquals(QueryAuditRecord.validate(a), Vector.empty)
    val lines = h.storedAuditLines
    assert(lines.nonEmpty)
    lines.foreach { l =>
      assert(!l.contains(SchemaVersions.QueryAudit), s"an untraced audit line: $l")
      assert(l.contains(SchemaVersions.QueryAuditTraced), s"not a v5 audit line: $l")
      assert(allowed.exists(t => l.contains(t)), s"an audit line without an allowed trace: $l")
    }

  test("sync path: a traceparent's trace ID is in the header, the explain record, and the audit") {
    withHarness(Harness()) { h =>
      val r = h.postQuery(Bodies.path(), traceparent(TraceA))
      assertEquals(r.status, 200, r.body)
      assertEquals(r.header("X-Trace-Id"), Some(TraceA))
      val a = Wire.decode[QueryAnswer](r.body).toOption.get
      assert(a.answer.verifiedClaims.nonEmpty, a.answer)
      assertTraced(h, a.queryId, TraceA, Set(TraceA))
      assert(
        h.llmClient.get.requests.forall(_.messages.forall(!_.content.contains(TraceA))),
        "the trace ID never enters a prompt"
      )
    }
  }

  test("async path: the trace ID travels in the job message to the worker and into the audit") {
    withHarness(Harness()) { h =>
      val r = h.postQuery(Bodies.path(mode = "async", dryRun = true), traceparent(TraceB))
      assertEquals(r.status, 202, r.body)
      assertEquals(r.header("X-Trace-Id"), Some(TraceB))
      val acc = Wire.decode[QueryAccepted](r.body).toOption.get
      val queued = h.queue.snapshot.main
      assertEquals(queued.size, 1)
      val msg = Wire.decode[JobMessage](queued.head.body).fold(es => fail(es.toString), identity)
      assertEquals(msg.traceId, TraceB)
      assertEquals(h.storedAuditLines, Vector.empty, "nothing runs before the worker")
      assertEquals(h.worker.pollOnce(), Vector(JobOutcome.Succeeded))
      assertEquals(
        Wire.decode[JobRecord](h.getQuery(acc.statusUrl).body).toOption.get.state,
        JobState.SUCCEEDED
      )
      // The status and explain reads carry their own trace IDs; the audit keeps the request's.
      assertTraced(h, acc.queryId, TraceB, Set(TraceB))
    }
  }

  test("X-Request-Id and a generated trace ID reach the audit the same way") {
    withHarness(Harness()) { h =>
      val byRequestId = h.postQuery(Bodies.path(dryRun = true), "X-Request-Id" -> "req-trace-42")
      assertEquals(byRequestId.status, 200, byRequestId.body)
      assertEquals(byRequestId.header("X-Trace-Id"), Some("req-trace-42"))
      val q1 = Wire.decode[QueryAnswer](byRequestId.body).toOption.get.queryId
      val generated = h.postQuery(Bodies.path(dryRun = true))
      assertEquals(generated.status, 200, generated.body)
      val g = generated.header("X-Trace-Id").getOrElse(fail("no trace header"))
      val q2 = Wire.decode[QueryAnswer](generated.body).toOption.get.queryId
      assertEquals(explainOf(h, q1).traceId, Some("req-trace-42"))
      assertEquals(auditOf(h, q1).traceId, Some("req-trace-42"))
      assertEquals(explainOf(h, q2).traceId, Some(g))
      assertEquals(auditOf(h, q2).traceId, Some(g))
      assertTraced(h, q2, g, Set("req-trace-42", g))
    }
  }

  test("two queries with different trace IDs: each audit carries its own, none untraced") {
    withHarness(Harness()) { h =>
      val a = Wire
        .decode[QueryAnswer](h.postQuery(Bodies.path(), traceparent(TraceA)).body)
        .toOption
        .get
      val b = Wire
        .decode[QueryAnswer](h.postQuery(Bodies.path(dryRun = true), traceparent(TraceB)).body)
        .toOption
        .get
      assertTraced(h, a.queryId, TraceA, Set(TraceA, TraceB))
      assertTraced(h, b.queryId, TraceB, Set(TraceA, TraceB))
      assertEquals(h.storedAuditLines.count(_.contains(TraceA)), 1)
      assertEquals(h.storedAuditLines.count(_.contains(TraceB)), 1)
    }
  }

  test("deadline handoff: the handed-off workflow keeps the request's trace ID") {
    val slow = (r: scholarchain.rag.runtime.llm.LlmRequest) =>
      Thread.sleep(800)
      Right(Drafts.pathDraft(r))
    withHarness(
      Harness(Some(slow), c => c.copy(api = c.api.copy(synchronousDeadlineMs = 100)))
    ) { h =>
      val r = h.postQuery(Bodies.path(), traceparent(TraceA))
      assertEquals(r.status, 202, r.body)
      assertEquals(r.header("X-Trace-Id"), Some(TraceA))
      val acc = Wire.decode[QueryAccepted](r.body).toOption.get
      val handoff = Wire
        .decode[JobMessage](h.queue.snapshot.main.head.body)
        .fold(es => fail(es.toString), identity)
      assertEquals(handoff.traceId, TraceA)
      val deadline = System.currentTimeMillis() + 10000
      var state = JobState.RUNNING
      while state != JobState.SUCCEEDED && System.currentTimeMillis() < deadline do
        Thread.sleep(50)
        state = Wire.decode[JobRecord](h.getQuery(acc.statusUrl).body).toOption.get.state
      assertEquals(state, JobState.SUCCEEDED)
      assertTraced(h, acc.queryId, TraceA, Set(TraceA))
    }
  }
