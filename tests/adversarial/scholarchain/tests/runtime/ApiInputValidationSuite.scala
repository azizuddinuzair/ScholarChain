package scholarchain.tests.runtime

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration

import scholarchain.core.api.*
import scholarchain.core.storage.NeptuneRelType
import scholarchain.core.wire.Wire

import RtGraph.*

/** Phase 11 step 1, item 4: API input validation at the HTTP boundary. Malformed and oversized
  * bodies, unsupported constraints, neighbour depth, limit, and edge-type bounds, hand-built
  * cursors, a missing queryId on the evidence route, and missing or wrong bearer tokens. Every
  * refusal is a typed api-error-v1 body with the response's trace ID, it never echoes the input, no
  * LLM call is made, and the service keeps serving afterwards.
  */
class ApiInputValidationSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(180, "s")

  private val harness = FunFixture[RtHarness](_ => RtHarness(), _.close())

  private def assertError(r: HttpResult, code: ApiErrorCode): ApiError =
    assertEquals(r.status, code.httpStatus, r.body)
    val e =
      Wire.decode[ApiError](r.body).fold(es => fail(s"not api-error-v1: $es ${r.body}"), identity)
    assertEquals(e.error, code, r.body)
    assertEquals(e.retryable, code.retryable)
    assertEquals(Some(e.traceId), r.header("X-Trace-Id"))
    e

  private def assertHealthy(h: RtHarness): Unit =
    assertEquals(TestHttp.send(h.queryPort, "GET", "/healthz").status, 200)
    assertEquals(h.getQuery("/v1/jobs/job-none").status, 404)

  private val rawClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  private def postBytes(h: RtHarness, bytes: Array[Byte]): HttpResult =
    val r = rawClient.send(
      HttpRequest
        .newBuilder(URI.create(s"http://127.0.0.1:${h.queryPort}/v1/query"))
        .timeout(Duration.ofSeconds(60))
        .header("Authorization", s"Bearer ${h.Token}")
        .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
        .build(),
      HttpResponse.BodyHandlers.ofString()
    )
    HttpResult(
      r.statusCode,
      r.body,
      Map("x-trace-id" -> r.headers.firstValue("X-Trace-Id").orElse(""))
    )

  harness.test("malformed bodies: 400 MALFORMED_REQUEST or INVALID_FIELD, never 500") { h =>
    val malformed = Seq("", "{", "null", "[]", "\"text\"", "42", "{\"question\": ", "{,}", "\u0000")
    malformed.foreach(b => assertError(h.postQuery(b), ApiErrorCode.MALFORMED_REQUEST))
    val invalid = Seq(
      """{}""",
      """{"question": 7}""",
      """{"question": ""}""",
      """{"question": "   "}""",
      """{"question": "q", "mode": "later"}""",
      """{"question": "q", "dryRun": "yes"}""",
      """{"question": "q", "unknownField": 1}""",
      """{"question": "q", "structured": {"operations": ["DROP_GRAPH"]}}""",
      """{"question": "q", "retrieval": {"graphLimit": -1}}""",
      """{"question": "q", "retrieval": {"maxPathDepth": 99}}""",
      """{"question": "q", "constraints": {"yearFrom": 2020, "yearTo": 2001}}"""
    )
    invalid.foreach(b =>
      val r = h.postQuery(b)
      assertEquals(r.status, 400, s"$b -> ${r.body}")
      val e = Wire.decode[ApiError](r.body).toOption.get
      assert(
        e.error == ApiErrorCode.INVALID_FIELD || e.error == ApiErrorCode.MALFORMED_REQUEST,
        s"$b -> ${r.body}"
      )
    )
    // Bytes that are not UTF-8.
    assertError(
      postBytes(h, Array(0x7b, 0x22, 0xff, 0xfe, 0x22, 0x7d).map(_.toByte)),
      ApiErrorCode.MALFORMED_REQUEST
    )
    assertEquals(h.llmClient.get.requests, Vector.empty)
    assertHealthy(h)
  }

  harness.test("oversized bodies and fields: REQUEST_TOO_LARGE or INVALID_FIELD, no echo") { h =>
    val max = h.config.api.maxRequestBytes
    val marker = "OVERSIZED-MARKER-"
    val big = s"""{"question": "$marker${"x" * max}"}"""
    val e = assertError(h.postQuery(big), ApiErrorCode.REQUEST_TOO_LARGE)
    assert(!e.message.contains(marker))
    // Exactly one byte above the bound.
    val pad = max - """{"question": ""}""".length + 1
    assertError(h.postQuery(s"""{"question": "${"y" * pad}"}"""), ApiErrorCode.REQUEST_TOO_LARGE)
    // A question just above its own character bound, inside the byte bound.
    val longQ = "z" * (QueryRequest.MaxQuestionChars + 1)
    val q = assertError(h.postQuery(s"""{"question": "$longQ"}"""), ApiErrorCode.INVALID_FIELD)
    assert(!q.message.contains("zzzz"))
    // Too many constraint items.
    val topics = (1 to QueryRequest.MaxConstraintItems + 1).map(i => s"\"t$i\"").mkString(",")
    assertError(
      h.postQuery(s"""{"question": "q", "constraints": {"topics": [$topics]}}"""),
      ApiErrorCode.INVALID_FIELD
    )
    assertEquals(h.llmClient.get.requests, Vector.empty)
    assertHealthy(h)
  }

  harness.test("deeply nested JSON inside the byte bound is refused, and the service survives") {
    h =>
      val depth = (h.config.api.maxRequestBytes - 64) / 2
      val nested = "{\"question\": \"q\", \"constraints\": " + "[" * depth + "]" * depth + "}"
      assert(nested.length <= h.config.api.maxRequestBytes)
      val r = h.postQuery(nested)
      assertEquals(r.status, 400, r.body.take(300))
      assertHealthy(h)
  }

  harness.test("unsupported constraints: 422 UNSUPPORTED_CONSTRAINT, no LLM call") { h =>
    val venue = """{"question": "q", "constraints": {"venues": ["VLDB"]}}"""
    assertError(h.postQuery(venue), ApiErrorCode.UNSUPPORTED_CONSTRAINT)
    val above = h.config.retrieval.vectorLimit + 1
    if above <= QueryRequest.MaxVectorLimit then
      assertError(
        h.postQuery(s"""{"question": "q", "retrieval": {"vectorLimit": $above}}"""),
        ApiErrorCode.UNSUPPORTED_CONSTRAINT
      )
    assertError(
      h.postQuery(
        s"""{"question": "q", "retrieval": {"vectorLimit": ${QueryRequest.MaxVectorLimit + 1}}}"""
      ),
      ApiErrorCode.INVALID_FIELD
    )
    assertEquals(h.llmClient.get.requests, Vector.empty)
  }

  private def neighbors(h: RtHarness, node: String, q: String): HttpResult =
    h.getGraph(s"${ApiPaths.neighbors(node)}?$q")

  harness.test("neighbour depth, limit, direction, window, and edge-type bounds") { h =>
    val ge = h.config.graphExploration
    assertEquals(neighbors(h, Ada, "depth=1&limit=5").status, 200)
    val bad400 = Seq(
      "depth=0",
      "depth=4",
      "depth=-1",
      "depth=two",
      "depth=1.5",
      "limit=0",
      "limit=201",
      "limit=99999999999",
      "direction=sideways",
      "edgeTypes=FRIEND_OF",
      "edgeTypes=",
      "edgeTypes=COAUTHORED_WITH,COAUTHORED_WITH",
      "windowId=ALL%20YEARS",
      "unknown=1",
      "depth=1&depth=2"
    )
    bad400.foreach(q => assertError(neighbors(h, Ada, q), ApiErrorCode.INVALID_FIELD))
    // Above the configured bound but within the hard bound: 422.
    if ge.maxDepth < GraphApiBounds.MaxDepth then
      assertError(
        neighbors(h, Ada, s"depth=${ge.maxDepth + 1}"),
        ApiErrorCode.UNSUPPORTED_CONSTRAINT
      )
    if ge.maxLimit < GraphApiBounds.MaxLimit then
      assertError(
        neighbors(h, Ada, s"limit=${ge.maxLimit + 1}"),
        ApiErrorCode.UNSUPPORTED_CONSTRAINT
      )
    // A known edge type outside the allowlist.
    NeptuneRelType.values.filterNot(ge.edgeTypes.contains).headOption.foreach { t =>
      assertError(neighbors(h, Ada, s"edgeTypes=$t"), ApiErrorCode.UNSUPPORTED_CONSTRAINT)
    }
    assertError(neighbors(h, Ada, "windowId=y1900-1901"), ApiErrorCode.UNSUPPORTED_CONSTRAINT)
    // Malformed and unknown node IDs.
    assertError(neighbors(h, "not-an-id", "depth=1"), ApiErrorCode.INVALID_FIELD)
    assertError(neighbors(h, RtFixtures.rid("Nobody"), "depth=1"), ApiErrorCode.NOT_FOUND)
    assertHealthy(h)
  }

  harness.test("hand-built cursors: beyond the offset bound, foreign, forged, or oversized: 400") {
    h =>
      val ge = h.config.graphExploration
      val edge = NeptuneRelType.COAUTHORED_WITH
      val q = NeighborsQuery(Ada, NeighborDirection.BOTH, 2, 1, Vector(edge), None, 0)
      val base = s"direction=both&depth=2&limit=1&edgeTypes=$edge"
      // Control: a cursor the service itself issues works.
      val first = neighbors(h, Ada, base)
      assertEquals(first.status, 200, first.body)
      val issued = first.json("nextCursor").str
      assertEquals(neighbors(h, Ada, s"$base&cursor=$issued").status, 200)
      def refused(c: String): Unit =
        val e = assertError(neighbors(h, Ada, s"$base&cursor=$c"), ApiErrorCode.INVALID_FIELD)
        assert(!e.message.contains(c), e.message)
      // The binding is public: a correctly bound cursor one page beyond the configured bound.
      refused(NeighborsCursor.encode(q, ge.maxCursorOffset + 1))
      // At the hard ceiling and above it (the decoder refuses offsets above GraphApiBounds).
      refused(NeighborsCursor.encode(q, GraphApiBounds.MaxOffset))
      refused(NeighborsCursor.encode(q, Int.MaxValue))
      // Bound to another node, another limit, another depth.
      refused(NeighborsCursor.encode(q.copy(nodeId = Grace), 1))
      refused(NeighborsCursor.encode(q.copy(limit = 2), 2))
      refused(NeighborsCursor.encode(q.copy(depth = 1), 1))
      // Forged binding, negative offset, garbage, oversized text.
      val b64 = java.util.Base64.getUrlEncoder.withoutPadding
      def raw(s: String) = "n1." + b64.encodeToString(s.getBytes("UTF-8"))
      refused(raw("1." + "0" * 32))
      refused(raw("-1." + "0" * 32))
      refused(raw("01." + "0" * 32))
      refused("n1.%25%25%25")
      refused("n1." + "A" * 200)
      refused("n2." + issued.drop(3))
      assertHealthy(h)
  }

  harness.test("evidence route: missing, repeated, malformed, or extra queryId: 400") { h =>
    val ok = h.postQuery(Bodies.path())
    assertEquals(ok.status, 200, ok.body)
    val a = Wire.decode[QueryAnswer](ok.body).toOption.get
    val id = a.answer.verifiedClaims.head.evidenceIds.head
    val path = ApiPaths.evidence(id)
    assertEquals(h.getGraph(s"$path?queryId=${a.queryId}").status, 200)
    assertError(h.getGraph(path), ApiErrorCode.INVALID_FIELD)
    assertError(h.getGraph(s"$path?queryId="), ApiErrorCode.INVALID_FIELD)
    assertError(
      h.getGraph(s"$path?queryId=${a.queryId}&queryId=${a.queryId}"),
      ApiErrorCode.INVALID_FIELD
    )
    assertError(h.getGraph(s"$path?queryId=%2F..%2Fetc"), ApiErrorCode.INVALID_FIELD)
    assertError(h.getGraph(s"$path?queryId=${a.queryId}&x=1"), ApiErrorCode.INVALID_FIELD)
    assertError(
      h.getGraph(s"${ApiPaths.evidence("sc:evidence:XYZ")}?queryId=${a.queryId}"),
      ApiErrorCode.INVALID_FIELD
    )
    // Another query's evidence is not reachable through this query.
    assertError(h.getGraph(s"$path?queryId=qry-other"), ApiErrorCode.NOT_FOUND)
  }

  harness.test("bearer token: missing, empty, wrong scheme, or wrong value: 401 on every route") {
    h =>
      val routes = Seq(
        (h.queryPort, "POST", "/v1/query", Some(Bodies.path())),
        (h.queryPort, "GET", "/v1/jobs/job-1", None),
        (h.queryPort, "GET", "/v1/explain/qry-1", None),
        (h.queryPort, "GET", "/v1/queries/qry-1/evidence", None),
        (h.queryPort, "GET", "/metrics", None),
        (h.graphPort, "GET", ApiPaths.node(Ada), None),
        (h.graphPort, "GET", ApiPaths.neighbors(Ada), None),
        (h.graphPort, "GET", s"${ApiPaths.evidence("sc:evidence:" + "0" * 64)}?queryId=q", None)
      )
      val creds = Seq(
        None,
        Some(""),
        Some("Bearer"),
        Some("Bearer "),
        Some(s"Basic ${h.Token}"),
        Some(s"Bearer ${h.Token} extra"),
        Some(s"Bearer ${h.Token.toUpperCase}"),
        Some(s"Bearer ${h.Token.take(10)}")
      )
      for
        (port, m, p, body) <- routes
        c <- creds
      do
        val r = TestHttp.send(port, m, p, body, c.toSeq.map("Authorization" -> _))
        val e = assertError(r, ApiErrorCode.UNAUTHENTICATED)
        assertEquals(r.header("WWW-Authenticate"), Some("Bearer"), s"$m $p")
        assert(!e.message.contains(h.Token.take(10)))
      // The scheme is case-insensitive; the token is exact.
      val lower = TestHttp.send(
        h.queryPort,
        "GET",
        "/v1/jobs/job-1",
        None,
        Seq(
          "Authorization" -> s"bearer ${h.Token}"
        )
      )
      assertEquals(lower.status, 404, lower.body)
      assertEquals(h.llmClient.get.requests, Vector.empty)
  }
