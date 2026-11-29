package scholarchain.storage

import java.io.IOException

import software.amazon.awssdk.core.exception.{ApiCallTimeoutException, SdkClientException}

import scholarchain.storage.ParityGraph.*
import scholarchain.storage.graph.*

/** Typed Neptune read errors (Phase 14 retrieval repair, step 2): through the live client's
  * classification over recorded Neptune responses and SDK failures, a timeout, a bad query,
  * throttling, refused access, an unreachable store, an undecodable response, and a missing
  * required row are DISTINCT error classes; an empty result is not an error; no raw store message
  * reaches the port's Left.
  */
class NeptuneErrorTypingSuite extends munit.FunSuite:
  private val Raw = "RAW-STORE-DETAIL-9c1e host=db.cluster-internal.example"

  private def T(t: TemplateId) = t.toString

  /** The healthy responder, except `fail` answers the template it returns Some for. */
  private def faulty(fail: (String, SeenRequest) => Option[RecordedResponse]) =
    (req: SeenRequest) =>
      val template =
        req.cypherText.flatMap(ParityGraph.templateOf).orElse(req.gremlinText.map(_ => "T5"))
      template.flatMap(t => fail(t, req)).getOrElse(RecordedNeptuneClient.parity(req))

  private def typed(e: Either[String, ?]): GraphError =
    e match
      case Left(m)  => GraphError.parse(m).getOrElse(fail(s"untyped error: $m"))
      case Right(v) => fail(s"expected a failure, got $v")

  private def assertClean(e: Either[String, ?]): Unit =
    val m = e.left.getOrElse("")
    assert(!m.contains(Raw), m)
    assert(!m.contains("db.cluster-internal"), m)
    assert(!m.contains("detailedMessage"), m)

  test("an empty result is Right (None or empty), never an error") {
    val (g, _) = RecordedNeptuneClient.store()
    assertEquals(g.researcherById(Missing), Right(None))
    assertEquals(g.coauthors(U, W, 10), Right(Vector.empty))
    assertEquals(g.topResearchers(RankMetric.PARTICIPATION_COEFFICIENT, W, 3), Right(Vector.empty))
  }

  test("Neptune's own query time limit (TimeLimitExceededException) is TIMEOUT, not retried") {
    val (g, http) = RecordedNeptuneClient.store(faulty { (t, _) =>
      Option.when(t.startsWith("T7_TOP_RESEARCHERS"))(
        RecordedResponse.error(500, "TimeLimitExceededException", Raw)
      )
    })
    val r = g.topResearchers(RankMetric.WEIGHTED_DEGREE, W, 3)
    val e = typed(r)
    assertEquals(e.errorClass, GraphErrorClass.TIMEOUT)
    assertEquals(e.template, T(TemplateId.T7_TOP_RESEARCHERS))
    assert(e.retryable)
    assert(e.detail.contains("TimeLimitExceededException"), e.detail)
    assertEquals(http.seen.size, 1) // a timeout is never retried
    assertClean(r)
  }

  test("the client API call timeout (ApiCallTimeoutException) is TIMEOUT, not retried") {
    val (g, http) = RecordedNeptuneClient.store(
      faulty((t, _) =>
        Option.when(t == T(TemplateId.T6_COMMUNITY_MEMBERS))(
          RecordedResponse.raise {
            val e = ApiCallTimeoutException.create(Fixtures.storage.neptune.queryTimeoutMs)
            e.addSuppressed(RuntimeException(Raw))
            e
          }
        )
      )
    )
    val r = g.communityMembers(C1, W, 10)
    val e = typed(r)
    assertEquals(e.errorClass, GraphErrorClass.TIMEOUT)
    assertEquals(e.template, T(TemplateId.T6_COMMUNITY_MEMBERS))
    assert(e.detail.contains("ApiCallTimeoutException"), e.detail)
    assertEquals(http.seen.size, 1)
    assertClean(r)
  }

  test("a malformed query (HTTP 400) is BAD_QUERY, not retried, without the store's message") {
    val (g, http) = RecordedNeptuneClient.store(faulty { (t, _) =>
      Option.when(t == T(TemplateId.T4_COAUTHORS_IN_WINDOW))(
        RecordedResponse.error(400, "MalformedQueryException", Raw)
      )
    })
    val r = g.coauthors(P, W, 10)
    val e = typed(r)
    assertEquals(e.errorClass, GraphErrorClass.BAD_QUERY)
    assert(!e.retryable)
    assert(e.detail.contains("MalformedQueryException"), e.detail)
    assertEquals(http.seen.size, 1)
    assertClean(r)
  }

  test("an HTTP 400 without an error code is still BAD_QUERY (status fallback)") {
    val (g, _) = RecordedNeptuneClient.store(faulty { (t, _) =>
      Option.when(t == T(TemplateId.T1_RESEARCHER_BY_ID))(
        RecordedResponse(400, s"""{"x":"$Raw"}""")
      )
    })
    val r = g.researcherById(P)
    assertEquals(typed(r).errorClass, GraphErrorClass.BAD_QUERY)
    assertClean(r)
  }

  test("throttling (HTTP 429) is retried with the configured policy, then THROTTLED") {
    val (retrier, sleeps) = Fixtures.recordingRetrier()
    val (g, http) = RecordedNeptuneClient.store(
      faulty((t, _) =>
        Option.when(t == T(TemplateId.T3_METRICS_BY_RESEARCHER_AND_WINDOW))(
          RecordedResponse.error(429, "ThrottlingException", Raw)
        )
      ),
      retrier = retrier
    )
    val r = g.metrics(P, W)
    val e = typed(r)
    assertEquals(e.errorClass, GraphErrorClass.THROTTLED)
    assert(e.detail.contains("after retries"), e.detail)
    assertEquals(http.seen.size, Fixtures.storage.retry.maxAttempts)
    assertEquals(sleeps.size, Fixtures.storage.retry.maxAttempts - 1)
    assertClean(r)
  }

  test("a throttled read that recovers within the retry budget succeeds") {
    var failures = 2
    val (g, http) = RecordedNeptuneClient.store(faulty { (t, _) =>
      if t == T(TemplateId.T1_RESEARCHER_BY_ID) && failures > 0 then
        failures -= 1
        Some(RecordedResponse.error(429, "ThrottlingException", Raw))
      else None
    })
    assert(g.researcherById(P).exists(_.isDefined))
    assertEquals(http.seen.size, 3)
  }

  test("refused access (HTTP 403) is ACCESS_DENIED; an internal failure is STORE_FAILURE") {
    val (g, _) = RecordedNeptuneClient.store(faulty { (t, _) =>
      if t == T(TemplateId.T8_WORK_BY_ID) then
        Some(RecordedResponse.error(403, "AccessDeniedException", Raw))
      else if t == T(TemplateId.T9_INSTITUTIONS_OF_RESEARCHER) then
        Some(RecordedResponse.error(500, "InternalFailureException", Raw))
      else None
    })
    val denied = g.workById(Work1)
    assertEquals(typed(denied).errorClass, GraphErrorClass.ACCESS_DENIED)
    val internal = g.institutions(P, 10)
    assertEquals(typed(internal).errorClass, GraphErrorClass.STORE_FAILURE)
    assert(!typed(internal).retryable)
    assertClean(denied)
    assertClean(internal)
  }

  test("an unreachable store (connection failure) is retried, then UNAVAILABLE, no raw text") {
    val (g, http) = RecordedNeptuneClient.store(faulty { (t, _) =>
      Option.when(t == T(TemplateId.T1_RESEARCHER_BY_ID))(
        RecordedResponse.raise(
          SdkClientException
            .builder()
            .message(s"Unable to execute HTTP request: $Raw")
            .cause(IOException(Raw))
            .build()
        )
      )
    })
    val r = g.researcherById(P)
    val e = typed(r)
    assertEquals(e.errorClass, GraphErrorClass.UNAVAILABLE)
    assert(e.retryable)
    assertEquals(http.seen.size, Fixtures.storage.retry.maxAttempts)
    assertClean(r)
  }

  test("an undecodable response is BAD_RESPONSE and quotes no row value") {
    val badValue = s"not-a-number $Raw"
    val (g, _) = RecordedNeptuneClient.store(faulty { (t, req) =>
      if t == T(TemplateId.T3_METRICS_BY_RESEARCHER_AND_WINDOW) then
        Some(
          RecordedResponse.ok(
            ujson.Obj(
              "results" -> ujson.Arr(
                ujson.Obj(
                  "nodeId" -> metricsId(P, W),
                  "props" -> ujson.Obj("publicationCount" -> badValue)
                )
              )
            )
          )
        )
      else if t == T(TemplateId.T1_RESEARCHER_BY_ID) then
        Some(RecordedResponse.ok(ujson.Obj("results" -> ujson.Obj("nodeId" -> Raw))))
      else if t == T(TemplateId.T8_WORK_BY_ID) then
        Some(RecordedResponse.ok(ujson.Obj("results" -> ujson.Arr(ujson.Obj("props" -> Raw)))))
      else None
    })
    val typeMismatch = g.metrics(P, W)
    val e = typed(typeMismatch)
    assertEquals(e.errorClass, GraphErrorClass.BAD_RESPONSE)
    assert(e.detail.contains("publicationCount"), e.detail)
    assert(!e.detail.contains("not-a-number"), e.detail)
    assertClean(typeMismatch)
    val notRows = g.researcherById(P)
    assertEquals(typed(notRows).errorClass, GraphErrorClass.BAD_RESPONSE)
    assertClean(notRows)
    val noColumn = g.workById(Work1)
    assertEquals(typed(noColumn).errorClass, GraphErrorClass.BAD_RESPONSE)
    assert(typed(noColumn).detail.contains("nodeId"), typed(noColumn).detail)
    assertClean(noColumn)
  }

  test("a path edge missing from the T5 edge read is EMPTY_RESULT (distinct from empty paths)") {
    val (g, _) = RecordedNeptuneClient.store(faulty { (t, _) =>
      Option.when(t == T(TemplateId.T5_PATH_EDGES))(
        RecordedResponse.ok(ujson.Obj("results" -> ujson.Arr()))
      )
    })
    val r = g.shortestPath(P, S, W, 3)
    val e = typed(r)
    assertEquals(e.errorClass, GraphErrorClass.EMPTY_RESULT)
    assertEquals(e.template, T(TemplateId.T5_PATH_EDGES))
    // No path at all is a result, not an error.
    assertEquals(g.shortestPath(P, U, W, 3).map(_.researcherIds), Right(Vector.empty))
  }

  test("T5 levels share one query-timeout budget and stop with TIMEOUT when it is spent") {
    // A fake clock: every reading advances 3 000 ms; the budget is the configured query timeout.
    val budget = Fixtures.storage.neptune.queryTimeoutMs
    var now = 0L
    val clock = () =>
      now += 3000L * 1_000_000L
      now
    val (g, http) = RecordedNeptuneClient.store(nanoTime = clock)
    val r = g.shortestPath(P, U, W, 6)
    val e = typed(r)
    assertEquals(e.errorClass, GraphErrorClass.TIMEOUT)
    assertEquals(e.template, T(TemplateId.T5_SHORTEST_PATH))
    val levels = http.seen.flatMap(_.gremlinText).flatMap(ParityGraph.parseT5)
    assert(levels.size < 6, levels)
    assert(levels.forall((t, _, _, _, _, _) => t >= 1 && t <= budget), levels)
  }

  test("a validation failure is INVALID_REQUEST and sends nothing") {
    val (g, http) = RecordedNeptuneClient.store()
    assertEquals(typed(g.researcherById("x' OR 1=1")).errorClass, GraphErrorClass.INVALID_REQUEST)
    assertEquals(typed(g.coauthors(P, W, 0)).errorClass, GraphErrorClass.INVALID_REQUEST)
    assertEquals(
      typed(g.shortestPath(P, "q').drop()", W, 2)).errorClass,
      GraphErrorClass.INVALID_REQUEST
    )
    assertEquals(http.seen.size, 0)
  }

  test("SDK exceptions thrown by a non-classifying client are typed by the adapter too") {
    val client = new NeptuneDataClient:
      def openCypher(query: String, parametersJson: String, timeoutMs: Long): ujson.Value =
        val e = ApiCallTimeoutException.create(timeoutMs)
        e.addSuppressed(RuntimeException(Raw))
        throw e
      def gremlin(query: String, timeoutMs: Long): ujson.Value = throw IllegalStateException(Raw)
      def startLoaderJob(job: LoaderJobSpec): String = throw IllegalStateException(Raw)
      def loaderJobStatus(loadId: String): ujson.Value = throw IllegalStateException(Raw)
      def close(): Unit = ()
    val g = NeptuneGraphStore(
      client,
      GraphTemplates(Fixtures.storage.neptune),
      Fixtures.recordingRetrier()._1,
      None
    )
    val t = g.topResearchers(RankMetric.WEIGHTED_DEGREE, W, 3)
    assertEquals(typed(t).errorClass, GraphErrorClass.TIMEOUT)
    assertClean(t)
    val other = g.shortestPath(P, S, W, 2)
    assertEquals(typed(other).errorClass, GraphErrorClass.STORE_FAILURE)
    assert(typed(other).detail.contains("IllegalStateException"), typed(other).detail)
    assertClean(other)
  }

  test("rendered errors parse back; foreign messages classify as STORE_FAILURE") {
    GraphErrorClass.values.foreach { c =>
      val e = GraphError("T4_COAUTHORS_IN_WINDOW", c, "query failed (X)")
      assertEquals(GraphError.parse(e.render), Some(e))
      assertEquals(GraphError.classify(e.render), c)
    }
    assertEquals(GraphError.parse("graph template call timed out"), None)
    assertEquals(
      GraphError.classify("graph template call timed out"),
      GraphErrorClass.STORE_FAILURE
    )
    assertEquals(GraphError.classify(null), GraphErrorClass.STORE_FAILURE)
    // Distinct classes for the three cases the work order names.
    assertEquals(
      Set(GraphErrorClass.TIMEOUT, GraphErrorClass.BAD_QUERY, GraphErrorClass.EMPTY_RESULT).size,
      3
    )
  }

  test("the local backend's T5 timeout is typed TIMEOUT too") {
    val local = ParityGraph.local(Fixtures.storage.neptune.copy(queryTimeoutMs = -1))
    val r = local.shortestPath(P, S, W, 3)
    assertEquals(typed(r).errorClass, GraphErrorClass.TIMEOUT)
    assert(r.left.exists(_.contains("query timeout")), r.toString)
  }
