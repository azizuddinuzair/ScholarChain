package scholarchain.services

import scholarchain.core.api.*
import scholarchain.core.wire.Wire

import GraphFixture.*

/** evidence-graph-api over the fixture graph: nodes, bounded and allowlisted neighbourhoods with
  * cursors, the 400/422 split for out-of-range requests, and graph timeouts, failures, and the
  * graph circuit breaker.
  */
class EvidenceGraphApiSuite extends munit.FunSuite:
  private def withHarness[A](h: => Harness)(f: Harness => A): A =
    val harness = h
    try f(harness)
    finally harness.close()

  private def assertError(r: HttpResult, code: ApiErrorCode): ApiError =
    assertEquals(r.status, code.httpStatus, r.body)
    val e = Wire.decode[ApiError](r.body).fold(es => fail(es.toString), identity)
    assertEquals(e.error, code)
    assertEquals(Some(e.traceId), r.header("X-Trace-Id"))
    e

  private def page(r: HttpResult): NeighborsPage =
    assertEquals(r.status, 200, r.body)
    Wire.decode[NeighborsPage](r.body).fold(es => fail(es.toString), identity)

  private def neighbors(id: String, q: String = "") =
    ApiPaths.neighbors(id) + (if q.isEmpty then "" else s"?$q")

  test("node: a researcher and a work by ID; unknown 404; malformed 400") {
    withHarness(Harness()) { h =>
      val r = h.getGraph(ApiPaths.node(Ada))
      assertEquals(r.status, 200, r.body)
      val n = Wire.decode[GraphNodeView](r.body).toOption.get
      assertEquals((n.nodeId, n.nodeLabel), (Ada, "Researcher"))
      assertEquals(n.graphRunId, Some(Run))
      val w = Wire.decode[GraphNodeView](h.getGraph(ApiPaths.node(W1)).body).toOption.get
      assertEquals(w.nodeLabel, "Work")
      assertEquals(keysOf(r), Fixtures.frozen("wire/graph-node-view-v1.json").obj.keySet.toSet)
      assertError(h.getGraph(ApiPaths.node(Fixtures.rid("Nobody"))), ApiErrorCode.NOT_FOUND)
      assertError(h.getGraph(ApiPaths.node("not an id")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(ApiPaths.node(Ada) + "?x=1"), ApiErrorCode.INVALID_FIELD)
    }
  }

  private def keysOf(r: HttpResult): Set[String] = r.json.obj.keySet.toSet

  test("neighbors depth 1: coauthors by joint publications, then the institution") {
    withHarness(Harness()) { h =>
      val p = page(h.getGraph(neighbors(Ada)))
      assertEquals(p.neighbors.map(_.nodeId), Vector(Grace, Wei1, Inst))
      assertEquals(
        p.neighbors.map(_.edgeType),
        Vector("COAUTHORED_WITH", "COAUTHORED_WITH", "AFFILIATED_WITH")
      )
      assert(p.neighbors.forall(n => n.hops == 1 && n.viaNodeId.isEmpty))
      assertEquals(p.neighbors.head.fields("edge.jointPublicationCount"), "3")
      assertEquals(p.depth, 1)
      assertEquals(p.edgeTypes, Vector("COAUTHORED_WITH", "AFFILIATED_WITH"))
      assertEquals(p.nextCursor, None)
      assertEquals(
        keysOf(h.getGraph(neighbors(Ada))),
        Fixtures.frozen("wire/neighbors-page-v1.json").obj.keySet.toSet
      )
    }
  }

  test("neighbors depth 2 reaches a coauthor's coauthor once, with its predecessor") {
    withHarness(Harness()) { h =>
      val p = page(h.getGraph(neighbors(Ada, "depth=2&edgeTypes=COAUTHORED_WITH")))
      assertEquals(
        p.neighbors.map(n => (n.nodeId, n.hops)),
        Vector(Grace -> 1, Wei1 -> 1, Alan -> 2)
      )
      assertEquals(p.neighbors.last.viaNodeId, Some(Grace))
      val recent = page(h.getGraph(neighbors(Ada, s"windowId=$Recent")))
      assertEquals(recent.neighbors.map(_.nodeId), Vector(Grace, Inst))
    }
  }

  test("direction: out keeps edges starting at the node, in those ending there") {
    withHarness(Harness()) { h =>
      val both =
        page(h.getGraph(neighbors(Grace, "edgeTypes=COAUTHORED_WITH"))).neighbors.map(_.nodeId)
      val out = page(h.getGraph(neighbors(Grace, "direction=out&edgeTypes=COAUTHORED_WITH")))
      val in = page(h.getGraph(neighbors(Grace, "direction=in&edgeTypes=COAUTHORED_WITH")))
      assertEquals((out.neighbors ++ in.neighbors).map(_.nodeId).toSet, both.toSet)
      assert(out.neighbors.map(_.nodeId).toSet.intersect(in.neighbors.map(_.nodeId).toSet).isEmpty)
    }
  }

  test("pagination: limit 1 pages through every neighbour with cursors bound to the request") {
    withHarness(Harness()) { h =>
      var seen = Vector.empty[String]
      var q = "limit=1"
      var pages = 0
      var cursor: Option[String] = Some("")
      while cursor.isDefined && pages < 10 do
        val p = page(h.getGraph(neighbors(Ada, q)))
        seen ++= p.neighbors.map(_.nodeId)
        cursor = p.nextCursor
        cursor.foreach(c => q = s"limit=1&cursor=$c")
        pages += 1
      assertEquals(seen, Vector(Grace, Wei1, Inst))
      val c = page(h.getGraph(neighbors(Ada, "limit=1"))).nextCursor.get
      assertError(h.getGraph(neighbors(Ada, s"limit=2&cursor=$c")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(neighbors(Grace, s"limit=1&cursor=$c")), ApiErrorCode.INVALID_FIELD)
    }
  }

  test(
    "unbounded or out-of-range exploration is rejected: 400 beyond hard bounds, 422 beyond config"
  ) {
    withHarness(Harness()) { h =>
      assertError(h.getGraph(neighbors(Ada, "depth=4")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(neighbors(Ada, "depth=0")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(neighbors(Ada, "limit=201")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(neighbors(Ada, "limit=-1")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(neighbors(Ada, "limit=all")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(neighbors(Ada, "limit=150")), ApiErrorCode.UNSUPPORTED_CONSTRAINT)
      assertError(
        h.getGraph(neighbors(Ada, "edgeTypes=AUTHORED")),
        ApiErrorCode.UNSUPPORTED_CONSTRAINT
      )
      assertError(h.getGraph(neighbors(Ada, "edgeTypes=FRIEND_OF")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(neighbors(Ada, "direction=up")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(neighbors(Ada, "depth=1&depth=2")), ApiErrorCode.INVALID_FIELD)
      assertError(h.getGraph(neighbors(Ada, "radius=9")), ApiErrorCode.INVALID_FIELD)
      assertError(
        h.getGraph(neighbors(Ada, "windowId=y1800-1801")),
        ApiErrorCode.UNSUPPORTED_CONSTRAINT
      )
      assertError(h.getGraph(neighbors(Fixtures.rid("Nobody"))), ApiErrorCode.NOT_FOUND)
    }
  }

  /** A cursor the client computed itself: the binding is public, so it decodes for the request. */
  private def handBuilt(h: Harness, params: Map[String, String], offset: Int): String =
    val exploration = h.config.graphExploration.boundedBy(h.config.storage.neptune.maxResultLimit)
    val q = NeighborsQuery
      .parse(Ada, params.map((k, v) => k -> Vector(v)), exploration)
      .fold(p => fail(p.message), identity)
    NeighborsCursor.encode(q, offset)

  test("R3: a hand-built cursor for a huge offset is 400 with a traceId, before any graph call") {
    withHarness(Harness()) { h =>
      val deep = Map("depth" -> "3", "limit" -> "100")
      assertEquals(h.config.graphExploration.maxCursorOffset, 1000)
      assertEquals(h.config.graphExploration.maxLimit, 100)
      val before = h.faulty.callCount
      Vector(1000000, 1100, 100000, 150, 1).foreach { offset =>
        val c = handBuilt(h, deep, offset)
        val r = h.getGraph(neighbors(Ada, s"depth=3&limit=100&cursor=$c"))
        val e = assertError(r, ApiErrorCode.INVALID_FIELD)
        assert(!e.retryable)
        assert(e.traceId.nonEmpty)
        assert(!r.body.contains(offset.toString + "."), "the cursor is not echoed")
      }
      assertEquals(h.faulty.callCount, before, "a refused cursor makes no graph call")
      // The same large cursor bound to a different depth, limit, or edge types is refused too.
      val c = handBuilt(h, deep, 1000)
      assertError(
        h.getGraph(neighbors(Ada, s"depth=2&limit=100&cursor=$c")),
        ApiErrorCode.INVALID_FIELD
      )
      assertError(
        h.getGraph(neighbors(Ada, s"depth=3&limit=50&cursor=$c")),
        ApiErrorCode.INVALID_FIELD
      )
      assertError(
        h.getGraph(neighbors(Ada, s"depth=3&limit=100&edgeTypes=COAUTHORED_WITH&cursor=$c")),
        ApiErrorCode.INVALID_FIELD
      )
      // At the configured maximum the cursor is accepted (an empty last page, no next cursor).
      val atMax = page(h.getGraph(neighbors(Ada, s"depth=3&limit=100&cursor=$c")))
      assertEquals(atMax.neighbors, Vector.empty)
      assertEquals(atMax.nextCursor, None)
    }
  }

  test("R3: no cursor is issued beyond graphExploration.maxCursorOffset; a lower maximum applies") {
    withHarness(
      Harness(tweak = c => c.copy(graphExploration = c.graphExploration.copy(maxCursorOffset = 1)))
    ) { h =>
      val first = page(h.getGraph(neighbors(Ada, "limit=1")))
      assertEquals(first.neighbors.map(_.nodeId), Vector(Grace))
      val c = first.nextCursor.getOrElse(fail("a cursor for offset 1"))
      val second = page(h.getGraph(neighbors(Ada, s"limit=1&cursor=$c")))
      assertEquals(second.neighbors.map(_.nodeId), Vector(Wei1))
      assertEquals(second.nextCursor, None, "offset 2 is above the configured maximum 1")
      assertError(
        h.getGraph(neighbors(Ada, s"limit=1&cursor=${handBuilt(h, Map("limit" -> "1"), 2)}")),
        ApiErrorCode.INVALID_FIELD
      )
    }
  }

  test("R3: the explorer refuses an offset above the maximum on its own, with no graph call") {
    withHarness(Harness()) { h =>
      val exploration =
        h.config.graphExploration.boundedBy(h.config.storage.neptune.maxResultLimit)
      val q = NeighborsQuery
        .parse(Ada, Map("depth" -> Vector("3"), "limit" -> Vector("100")), exploration)
        .toOption
        .get
      val explorer = scholarchain.services.app.GraphExplorer(h.config)
      val view = scholarchain.services.app.GraphView(h.graph, Run)
      val before = h.faulty.callCount
      Vector(1000000, 1100, 50, -100).foreach { offset =>
        val res = explorer.explore(view, q.copy(offset = offset))
        assertEquals(res.left.map(_.code), Left(ApiErrorCode.INVALID_FIELD), offset.toString)
      }
      assertEquals(h.faulty.callCount, before)
      assert(explorer.explore(view, q.copy(offset = 1000)).isRight)
    }
  }

  test("R7: GET /v1/evidence/{evidenceId} without the queryId parameter is 400 with a traceId") {
    withHarness(Harness()) { h =>
      val id = "sc:evidence:" + "0" * 64
      val e = assertError(
        h.getGraph(ApiPaths.evidence(id), "X-Request-Id" -> "req-r7"),
        ApiErrorCode.INVALID_FIELD
      )
      assertEquals(e.traceId, "req-r7")
      assert(e.message.contains("queryId"))
    }
  }

  test("graph timeout: a template call slower than retrieval.graphTimeoutMs is 504, retryable") {
    withHarness(Harness(tweak = c => c.copy(retrieval = c.retrieval.copy(graphTimeoutMs = 100)))) {
      h =>
        h.faulty.delayMs = 1000
        val e = assertError(h.getGraph(neighbors(Ada)), ApiErrorCode.DOWNSTREAM_TIMEOUT)
        assert(e.retryable)
    }
  }

  test("graph failure is 502; repeated failures open the graph breaker: 503 CIRCUIT_OPEN") {
    withHarness(Harness()) { h =>
      h.faulty.fail = true
      val threshold = h.config.api.circuitBreaker.failureThreshold
      (1 to threshold).foreach(_ =>
        assertError(h.getGraph(ApiPaths.node(Ada)), ApiErrorCode.DOWNSTREAM_FAILURE)
      )
      assertError(h.getGraph(ApiPaths.node(Ada)), ApiErrorCode.CIRCUIT_OPEN)
      // Queries are refused before the workflow starts while the graph breaker is open.
      assertError(h.postQuery(Bodies.path(dryRun = true)), ApiErrorCode.CIRCUIT_OPEN)
    }
  }
