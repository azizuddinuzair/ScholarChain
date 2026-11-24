package scholarchain.tests.endtoend

import scholarchain.core.api.*
import scholarchain.core.runtime.VerificationStatus
import scholarchain.core.wire.Wire
import scholarchain.tests.runtime.{Bodies, RtHarness}

/** Phase 11 step 1, item 8: one end-to-end case through both services with local backends and the
  * scripted fake LLM. POST /v1/query with a W3C traceparent, then claims with evidence IDs, then
  * GET evidence for one claim, then GET explain; the same trace ID throughout: response headers,
  * the explain record (from the audit record the workflow wrote), and every request log line.
  */
class QueryTraceLifecycleSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(120, "s")

  val TraceId = "0af7651916cd43dd8448eb211c80319c"
  val Traceparent = s"00-$TraceId-b7ad6b7169203331-01"

  private def sameTrace(r: HttpResultLike): Unit =
    assertEquals(r.header("X-Trace-Id"), Some(TraceId), r.body)
    assertEquals(r.header("X-Request-Id"), Some(TraceId), r.body)

  private type HttpResultLike = scholarchain.tests.runtime.HttpResult

  test("query -> claims with evidence IDs -> evidence for one claim -> explain, one trace ID") {
    RtHarness.using(RtHarness()) { h =>
      val tp = "traceparent" -> Traceparent
      // 1. POST /v1/query.
      val q = h.postQuery(Bodies.path(), tp)
      assertEquals(q.status, 200, q.body)
      sameTrace(q)
      val a = Wire.decode[QueryAnswer](q.body).fold(es => fail(es.toString), identity)
      assertEquals(a.mode, ResponseMode.SYNCHRONOUS)
      assert(!a.answer.abstained, a.answer)
      // 2. Claims with evidence IDs.
      val claims = a.answer.verifiedClaims
      assertEquals(claims.map(_.claimType.toString), Vector("PATH"))
      val claim = claims.head
      assert(claim.evidenceIds.nonEmpty)
      assertEquals(claim.status, VerificationStatus.VERIFIED)
      // 3. GET the evidence of that claim from evidence-graph-api.
      val id = claim.evidenceIds.head
      val ev = h.getGraph(s"${ApiPaths.evidence(id)}?queryId=${a.queryId}", tp)
      assertEquals(ev.status, 200, ev.body)
      sameTrace(ev)
      val view = Wire.decode[EvidenceView](ev.body).fold(es => fail(es.toString), identity)
      assertEquals(view.evidenceId, id)
      assertEquals(view.evidenceBundleId, a.answer.evidenceBundleId)
      assert(view.graph.isDefined, "graph evidence names its template call")
      assert(view.provenance.sources.nonEmpty)
      // Every assertion of the claim holds against the stored evidence item.
      claim.assertions.filter(_.evidenceId == id).foreach { as =>
        view.fields.get(as.field).foreach(v => assertEquals(v, as.value, as.field))
      }
      // 4. GET explain.
      val ex = h.getQuery(a.links.explain, tp)
      assertEquals(ex.status, 200, ex.body)
      sameTrace(ex)
      val e = Wire.decode[ExplainView](ex.body).fold(es => fail(es.toString), identity)
      assertEquals(e.queryId, a.queryId)
      assertEquals(e.traceId, Some(TraceId), "the audit record carries the request's trace ID")
      assert(claim.evidenceIds.toSet.subsetOf(e.evidenceIds.toSet))
      assertEquals(
        e.claimOutcomes.map(o => (o.claimId, o.status)),
        Vector(
          claim.claimId -> VerificationStatus.VERIFIED
        )
      )
      assertEquals(e.evidenceBundleId, a.answer.evidenceBundleId)
      assert(e.templateIds.nonEmpty)
      // The query's evidence list holds the claim's evidence too.
      val list = h.getQuery(a.links.evidence, tp)
      sameTrace(list)
      val items = Wire.decode[EvidenceList](list.body).toOption.get.items.map(_.evidenceId)
      assert(claim.evidenceIds.forall(items.contains))
      // Every request log line of the four calls carries the same trace ID.
      val lines = h.logs.split("\n").toVector.filter(_.nonEmpty).map(l => ujson.read(l).obj)
      val requests = lines.filter(_("event").str == "request")
      assertEquals(requests.size, 4, requests)
      assert(requests.forall(_("traceId").str == TraceId), requests)
      assert(lines.filter(_("event").str == "workflow").forall(_("traceId").str == TraceId))
      assertEquals(lines.count(_("event").str == "workflow"), 1)
      // The stored audit record has the trace ID as well.
      val stored = h.audit.readQuery(a.queryId).toOption.flatten.get
      assertEquals(stored.audit.traceId, Some(TraceId))
    }
  }

  test("an invalid traceparent is replaced by a fresh trace ID that is still used throughout") {
    RtHarness.using(RtHarness()) { h =>
      val bad = "traceparent" -> "00-00000000000000000000000000000000-0000000000000000-01"
      val q = h.postQuery(Bodies.path(), bad)
      assertEquals(q.status, 200, q.body)
      val t = q.header("X-Trace-Id").get
      assert(t.matches("[0-9a-f]{32}") && t != "0" * 32, t)
      val a = Wire.decode[QueryAnswer](q.body).toOption.get
      val ex = h.getQuery(a.links.explain)
      val e = Wire.decode[ExplainView](ex.body).fold(es => fail(es.toString), identity)
      assertEquals(e.traceId, Some(t))
    }
  }
