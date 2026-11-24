package scholarchain.core

import java.time.Instant

import scala.io.Source

import scholarchain.core.RuntimeTestData.*
import scholarchain.core.TestData.*
import scholarchain.core.api.*
import scholarchain.core.config.GraphExplorationConfig
import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.*
import scholarchain.core.storage.NeptuneRelType
import scholarchain.core.validation.ValidationError
import scholarchain.core.wire.{SchemaVersions, Wire, WireContract}

/** Phase 10 REST API contracts (package scholarchain.core.api): versions, frozen JSON examples, the
  * error-code mapping to the course spec's status table, the lenient request reader and its 400/422
  * split, job state transitions, idempotency decisions, bounded neighbors requests and cursors,
  * evidence and explain views, paths, and trace IDs.
  */
class ApiContractsSuite extends munit.FunSuite:

  private def resource(path: String): String =
    val stream = getClass.getResourceAsStream(path)
    assert(stream != null, s"missing test resource $path")
    val src = Source.fromInputStream(stream, "UTF-8")
    try src.mkString
    finally src.close()

  private def fixture(name: String): String = resource(s"/wire/$name")

  /** Frozen fixture: decoding gives the sample, and encoding the sample gives the fixture. */
  private def frozen[T](name: String, value: T)(using c: WireContract[T]): Unit =
    val text = fixture(name)
    assertEquals(Wire.decode[T](text), Right(value), s"decode $name")
    val encoded = Wire.encode(value).fold(es => fail(es.map(_.message).mkString("; ")), identity)
    assertEquals(ujson.read(encoded), ujson.read(text), s"encode $name")

  private def messages[T](value: T)(using c: WireContract[T]): Vector[String] =
    c.validate(value).map(_.message)

  private def valid[T](value: T)(using c: WireContract[T]): Unit =
    assertEquals(messages(value), Vector.empty)

  private def rejects[T](value: T, fragment: String)(using c: WireContract[T]): Unit =
    val m = messages(value)
    assert(m.exists(_.contains(fragment)), s"expected an error containing '$fragment', got $m")

  private val Trace = "4bf92f3577b34da6a3ce929d0e0e4736"
  private val Query = "qry-01JTEST"
  private val Job = "job-01JTEST"
  private val T0 = Instant.parse("2026-11-22T18:00:00Z")

  private val SpecQuestion =
    "Which researchers have the most distinct coauthors in distributed systems since 2015, which " +
      "of them participated in the largest author teams, and which are the strongest bridges " +
      "between collaboration communities?"

  /** The course spec's `POST /v1/query` example, in canonical form (mode sync by default). */
  private val specRequest = QueryRequest(
    SchemaVersions.QueryRequest,
    Some(SpecQuestion),
    RequestMode.SYNC,
    false,
    QueryConstraints(
      Some(2015),
      Some(2026),
      Vector("distributed systems"),
      Vector.empty,
      Vector.empty
    ),
    QueryAnalysis(
      Some(CollaborationMetric.DISTINCT_COAUTHOR_COUNT),
      includeTeamSize = true,
      includeBridgeMetrics = true,
      includeCommunities = true,
      includePaths = true,
      Vector.empty
    ),
    QueryRetrieval(Some(100), Some(30), Some(6)),
    QueryOutput.default,
    QueryStructured.empty
  )

  /** FROZEN (computed by `QueryRequest.requestHash` when this contract was introduced; not from an
    * independent generator): QueryRequest.requestHash(specRequest). A change means the canonical
    * request form changed, which needs a new query-request version.
    */
  private val SpecRequestHash =
    "sha256:2f279579cb8ff0d968a22cbc1bac0a3d3575dafd1a7a1686cdf33494817b0d33"

  private val dryRunRequest = QueryRequest(
    SchemaVersions.QueryRequest,
    None,
    RequestMode.ASYNC,
    true,
    QueryConstraints.empty,
    QueryAnalysis.empty.copy(rankingMetric = Some(CollaborationMetric.DISTINCT_COAUTHOR_COUNT)),
    QueryRetrieval(Some(10), None, None),
    QueryOutput.default,
    QueryStructured.empty.copy(windowId = Some("all-years"), k = Some(10))
  )

  private val apiError =
    ApiError.of(
      ApiErrorCode.UNSUPPORTED_CONSTRAINT,
      "constraints.venues: no venue filter exists in this deployment",
      Trace
    )

  private val queuedJob = JobRecord.queued(Job, Query, P9RequestHash, T0)

  private val gx = GraphExplorationConfig(
    3,
    1,
    100,
    50,
    Vector(NeptuneRelType.COAUTHORED_WITH, NeptuneRelType.AFFILIATED_WITH),
    1000
  )

  private def neighbors(params: (String, String)*) =
    NeighborsQuery.parse(R1, params.toVector.groupMap(_._1)(_._2), gx)

  // ---- versions ---------------------------------------------------------------------------------

  test("Phase 10 API schema versions: twelve records, all registered and distinct") {
    assertEquals(
      SchemaVersions.api,
      Vector(
        "query-request-v1",
        "query-accepted-v1",
        "query-answer-v1",
        "job-record-v1",
        "job-message-v1",
        "evidence-view-v1",
        "evidence-list-v1",
        "explain-view-v2", // repair 02 ruling R1: adds traceId; explain-view-v1 retired
        "graph-node-view-v1",
        "neighbors-page-v1",
        "api-error-v1",
        "idempotency-record-v1"
      )
    )
    val contracts = Vector(
      summon[WireContract[QueryRequest]],
      summon[WireContract[QueryAccepted]],
      summon[WireContract[QueryAnswer]],
      summon[WireContract[JobRecord]],
      summon[WireContract[JobMessage]],
      summon[WireContract[EvidenceView]],
      summon[WireContract[EvidenceList]],
      summon[WireContract[ExplainView]],
      summon[WireContract[GraphNodeView]],
      summon[WireContract[NeighborsPage]],
      summon[WireContract[ApiError]],
      summon[WireContract[IdempotencyRecord]]
    ).map(c => (c.recordType, c.schemaVersion, c.hasProvenance))
    assertEquals(contracts.map(_._2), SchemaVersions.api)
    // Only the evidence view shows data with provenance.
    assertEquals(contracts.filter(_._3).map(_._1), Vector("EvidenceView"))
    SchemaVersions.api.foreach { v =>
      assert(SchemaVersions.all.contains(v), v)
      if v != SchemaVersions.ExplainView then assert(!SchemaVersions.retired.contains(v), v)
      assertEquals(SchemaVersions.supported(v), Set(v))
    }
    assertEquals(SchemaVersions.retired(SchemaVersions.ExplainView), Set("explain-view-v1"))
    assertEquals(SchemaVersions.all.distinct.size, SchemaVersions.all.size)
    // The REST body version is not the Phase 9 question-file version.
    assert(SchemaVersions.QueryRequest != "query-requests-v1")
  }

  // ---- frozen examples --------------------------------------------------------------------------

  test("frozen examples: request, accepted, answer, error, idempotency") {
    frozen("query-request-v1.json", specRequest)
    frozen("query-accepted-v1.json", QueryAccepted.of(Query, Job))
    frozen("query-answer-v1.json", QueryAnswer.of(response, ResponseMode.SYNCHRONOUS))
    frozen("api-error-v1.json", apiError)
    val record = IdempotencyRecord
      .inProgress("client-key-0001", P9RequestHash, Query, T0, 86400L)
      .complete(ResponseRef.accepted(Query, Job), T0.plusSeconds(1))
      .fold(fail(_), identity)
    frozen("idempotency-record-v1.json", record)
  }

  test("frozen examples: job records through their transitions, and the job message") {
    frozen("job-record-v1-queued.json", queuedJob)
    val succeeded = (for
      running <- queuedJob.claim(T0.plusSeconds(1))
      staged <- running.withStage("CLAIM_VERIFICATION", T0.plusSeconds(10))
      done <- staged.succeed(T0.plusSeconds(12))
    yield done).fold(fail(_), identity)
    frozen("job-record-v1-succeeded.json", succeeded)
    val error = ApiError.of(
      ApiErrorCode.DOWNSTREAM_FAILURE,
      "the LLM provider failed after the allowed retries",
      Trace
    )
    val failed = (for
      a <- queuedJob.claim(T0.plusSeconds(1))
      b <- a.claim(T0.plusSeconds(100))
      c <- b.claim(T0.plusSeconds(200))
      d <- c.withStage("SYNTHESIS", T0.plusSeconds(250))
      e <- d.fail(error, T0.plusSeconds(300))
    yield e).fold(fail(_), identity)
    frozen("job-record-v1-failed.json", failed)
    frozen("job-message-v1.json", JobMessage.of(Job, Query, Trace, dryRunRequest, T0))
  }

  test("frozen examples: evidence view, evidence list, explain view, node view, neighbors page") {
    frozen("evidence-view-v1.json", EvidenceView.of(semanticEvidence, Some(P9BundleId), 40))
    frozen("evidence-list-v1.json", EvidenceList.of(P9Query, Some(bundle), 40))
    // explain-view-v2: the explain record of an untraced audit (traceId null) and of a traced one.
    frozen(
      "explain-view-v2.json",
      ExplainView.of(audit, Some(response), Some(bundle)).fold(fail(_), identity)
    )
    frozen(
      "explain-view-v2-traced.json",
      ExplainView.of(tracedAudit, Some(response), Some(bundle)).fold(fail(_), identity)
    )
    frozen(
      "graph-node-view-v1.json",
      GraphNodeView(
        SchemaVersions.GraphNodeView,
        R1,
        "Researcher",
        Map("displayName" -> "Josiah Carberry"),
        Some(GraphRunIdValue)
      )
    )
    val q = neighbors(
      "depth" -> "2",
      "limit" -> "2",
      "edgeTypes" -> "COAUTHORED_WITH",
      "windowId" -> WindowId
    )
      .fold(p => fail(p.message), identity)
    val page = NeighborsPage.of(
      q,
      Some(GraphRunIdValue),
      Vector(
        NeighborView(
          R2,
          "Researcher",
          "COAUTHORED_WITH",
          1,
          None,
          Some(EdgeId),
          Map("coauthoredWorkCount" -> "2")
        ),
        NeighborView(R3, "Researcher", "COAUTHORED_WITH", 2, Some(R2), None, Map.empty)
      ),
      Some(NeighborsCursor.encode(q, 2))
    )
    frozen("neighbors-page-v1.json", page)
  }

  // ---- error model ------------------------------------------------------------------------------

  test("every error code maps to the spec's status table, and every status has a code") {
    ApiErrorCode.values.foreach(c => assert(ApiErrorCode.StatusTable.contains(c.httpStatus), c))
    ApiErrorCode.StatusTable.foreach(s => assert(ApiErrorCode.forStatus(s).nonEmpty, s))
    assertEquals(
      ApiErrorCode.StatusTable,
      Vector(400, 401, 403, 404, 409, 422, 429, 502, 503, 504, 500)
    )
    val expected = Map(
      ApiErrorCode.MALFORMED_REQUEST -> 400,
      ApiErrorCode.INVALID_FIELD -> 400,
      ApiErrorCode.REQUEST_TOO_LARGE -> 400,
      ApiErrorCode.UNAUTHENTICATED -> 401,
      ApiErrorCode.FORBIDDEN -> 403,
      ApiErrorCode.NOT_FOUND -> 404,
      ApiErrorCode.IDEMPOTENCY_CONFLICT -> 409,
      ApiErrorCode.IDEMPOTENCY_IN_PROGRESS -> 409,
      ApiErrorCode.JOB_NOT_FINISHED -> 409,
      ApiErrorCode.INCOMPATIBLE_STATE -> 409,
      ApiErrorCode.UNSUPPORTED_CONSTRAINT -> 422,
      ApiErrorCode.UNSUPPORTED_RETRIEVAL_MODE -> 422,
      ApiErrorCode.RATE_LIMITED -> 429,
      ApiErrorCode.LLM_BUDGET_EXCEEDED -> 429,
      ApiErrorCode.DOWNSTREAM_FAILURE -> 502,
      ApiErrorCode.NOT_READY -> 503,
      ApiErrorCode.CIRCUIT_OPEN -> 503,
      ApiErrorCode.WORKFLOW_TIMEOUT -> 504,
      ApiErrorCode.DOWNSTREAM_TIMEOUT -> 504,
      ApiErrorCode.INTERNAL -> 500
    )
    assertEquals(ApiErrorCode.values.map(c => c -> c.httpStatus).toMap, expected)
  }

  test("retryable flags (repair 02 ruling R2): exactly 429, 502, 503, 504 are retryable") {
    ApiErrorCode.values.foreach { c =>
      val shouldRetry = Set(429, 502, 503, 504).contains(c.httpStatus)
      assertEquals(c.retryable, shouldRetry, c.toString)
    }
    assertEquals(ApiErrorCode.RetryableStatuses, Set(429, 502, 503, 504))
    // Every 4xx code, the two "try later" 409s included, and 500 are never retryable.
    Vector(400, 401, 403, 404, 409, 422, 500).foreach(s =>
      ApiErrorCode.forStatus(s).foreach(c => assert(!c.retryable, c.toString))
    )
    assert(!ApiErrorCode.IDEMPOTENCY_IN_PROGRESS.retryable)
    assert(!ApiErrorCode.JOB_NOT_FINISHED.retryable)
    assert(!ApiErrorCode.INTERNAL.retryable)
    // An error body follows its code's flag, so a 409 marked retryable is invalid.
    val inProgress = ApiError.of(ApiErrorCode.IDEMPOTENCY_IN_PROGRESS, "still running", Trace)
    assertEquals(inProgress.retryable, false)
    valid(inProgress)
    rejects(inProgress.copy(retryable = true), "retryable")
    rejects(
      ApiError.of(ApiErrorCode.JOB_NOT_FINISHED, "not yet", Trace).copy(retryable = true),
      "retryable"
    )
    valid(apiError)
    rejects(apiError.copy(retryable = true), "retryable")
    rejects(apiError.copy(traceId = "has space"), "trace ID")
    rejects(apiError.copy(message = ""), "message")
    rejects(apiError.copy(message = "bad\u0000char"), "control")
    rejects(apiError.copy(message = "token Bearer abcdefghijklmnop leaked"), "key-shaped")
    rejects(apiError.copy(message = "x" * 301), "message")
    // The wire body has the course spec's four fields (plus the schema version).
    val json = ujson.read(fixture("api-error-v1.json")).obj
    assertEquals(
      json.keySet.toSet,
      Set("schemaVersion", "error", "message", "traceId", "retryable")
    )
  }

  test("ApiError.of bounds and cleans its message and takes retryable from the code") {
    val e = ApiError.of(ApiErrorCode.WORKFLOW_TIMEOUT, "a\nb " + "word " * 100, Trace)
    assertEquals(e.retryable, true)
    assertEquals(e.message.length, ApiError.MaxMessageChars)
    assert(!e.message.contains("\n"))
    valid(e)
    assertEquals(ApiError.of(ApiErrorCode.INTERNAL, "  ", Trace).message, "error")
    assertEquals(ApiProblem(ApiErrorCode.NOT_FOUND, "unknown job").toError(Trace).httpStatus, 404)
  }

  test("safe messages name fields and rules, never the offending values") {
    val secretish = "sk-ant-should-never-be-echoed"
    val errors = Vector(
      ValidationError.MalformedStableId("structured.researcherIds[0]", secretish, "researcher ID"),
      ValidationError.UnsupportedSchemaVersion("QueryRequest", secretish, Set("query-request-v1")),
      ValidationError.InvalidTimeWindow("constraints.yearFrom", 2026, 2015)
    )
    val p = ApiProblem.fromValidation(ApiErrorCode.INVALID_FIELD, errors)
    assert(!p.message.contains(secretish), p.message)
    assert(!p.message.contains("2026"), p.message)
    assert(p.message.contains("structured.researcherIds[0]"), p.message)
    valid(p.toError(Trace))
  }

  // ---- request ----------------------------------------------------------------------------------

  test("the course spec's request body parses into the canonical request") {
    assertEquals(
      QueryRequest.parse(resource("/api/query-request-spec-body.json")),
      Right(specRequest)
    )
    valid(specRequest)
    assertEquals(QueryRequest.requestHash(specRequest), SpecRequestHash)
  }

  test("absent keys take their defaults; a question alone is a complete request") {
    val r = QueryRequest.parse("""{"question": "Who are the strongest bridges?"}""")
    assertEquals(r, Right(QueryRequest.question("Who are the strongest bridges?")))
    val async = QueryRequest.parse("""{"question": "q", "mode": "async", "dryRun": true}""")
    assertEquals(async.map(x => (x.mode, x.dryRun)), Right((RequestMode.ASYNC, true)))
    val output = QueryRequest.parse("""{"question": "q", "output": {"includeScores": false}}""")
    assertEquals(output.map(_.output), Right(QueryOutput(true, false, true)))
  }

  test("the request hash ignores whitespace, key order, and omitted defaults, and nothing else") {
    val compact = ujson.write(QueryRequest.toJson(specRequest))
    val reordered =
      """{"output":{"includeUncertainty":true,"includeScores":true,"includeEvidence":true},""" +
        """"retrieval":{"maxPathDepth":6,"vectorLimit":30,"graphLimit":100},"analysis":""" +
        """{"includePaths":true,"includeCommunities":true,"includeBridgeMetrics":true,""" +
        """"includeTeamSize":true,"rankingMetric":"DISTINCT_COAUTHOR_COUNT"},"constraints":""" +
        """{"venues":[],"institutions":[],"topics":["distributed systems"],"yearTo":2026,""" +
        s""""yearFrom":2015},"question":${ujson.write(ujson.Str(SpecQuestion))}}"""
    Vector(compact, reordered, resource("/api/query-request-spec-body.json")).foreach { body =>
      val r = QueryRequest.parse(body).fold(p => fail(p.message), identity)
      assertEquals(QueryRequest.requestHash(r), SpecRequestHash)
    }
    val other = specRequest.copy(mode = RequestMode.ASYNC)
    assertNotEquals(QueryRequest.requestHash(other), SpecRequestHash)
    assertNotEquals(
      QueryRequest.requestHash(
        specRequest.copy(retrieval = QueryRetrieval(Some(99), Some(30), Some(6)))
      ),
      SpecRequestHash
    )
  }

  test("invalid JSON is MALFORMED_REQUEST (400)") {
    Vector("{", "not json", "", "[1, 2]", "\"text\"").foreach { body =>
      val p = QueryRequest.parse(body).left.toOption.getOrElse(fail(s"parsed: $body"))
      assertEquals(p.code, ApiErrorCode.MALFORMED_REQUEST, body)
      assertEquals(p.code.httpStatus, 400)
    }
  }

  test("unknown keys, wrong types, and out-of-range fields are INVALID_FIELD (400), value-free") {
    val secret = "sk-ant-api03-zzzzzzzzzzzzzzzzzzzzzzzz"
    val cases = Vector(
      """{"question": "q", "debug": true}""",
      s"""{"question": "q", "constraints": {"$secret": 1}}""",
      """{"question": 5}""",
      """{"question": "q", "mode": "later"}""",
      """{"question": "q", "dryRun": "yes"}""",
      """{"question": "q", "retrieval": {"graphLimit": 1.5}}""",
      """{"question": "q", "retrieval": {"graphLimit": 0}}""",
      """{"question": "q", "retrieval": {"vectorLimit": 31}}""",
      """{"question": "q", "retrieval": {"maxPathDepth": 7}}""",
      """{"question": "q", "constraints": {"yearFrom": 2026, "yearTo": 2015}}""",
      """{"question": "q", "constraints": {"yearFrom": 999}}""",
      """{"question": "q", "analysis": {"rankingMetric": "MAGIC"}}""",
      s"""{"question": "q", "structured": {"researcherIds": ["$secret"]}}""",
      """{"question": "q", "structured": {"researcherNames": ["Robert'); DROP TABLE x;--"]}}""",
      """{"question": "q", "structured": {"operations": ["DELETE_ALL"]}}""",
      """{"question": "q", "structured": {"windowId": "All Years"}}""",
      """{"question": "   "}""",
      s"""{"question": "${"x" * 2001}"}""",
      """{}""",
      """{"schemaVersion": "query-request-v0", "question": "q"}"""
    )
    cases.foreach { body =>
      val p = QueryRequest.parse(body).left.toOption.getOrElse(fail(s"parsed: $body"))
      assertEquals(p.code, ApiErrorCode.INVALID_FIELD, body)
      assert(!p.message.contains(secret), p.message)
      assert(!p.message.contains("DROP TABLE"), p.message)
      valid(p.toError(Trace))
    }
  }

  test("unsupported constraints are UNSUPPORTED_CONSTRAINT (422) against the configured limits") {
    val limits =
      QueryLimits(graphLimit = 50, vectorLimit = 20, maxPathDepth = 4, maxSecondaryOrderings = 1)
    assertEquals(QueryRequest.checkSupported(specRequest, QueryLimits(100, 30, 6, 3)), Vector.empty)
    val tooMuch = QueryRequest.checkSupported(specRequest, limits)
    assertEquals(tooMuch.size, 3)
    tooMuch.foreach(p => assertEquals(p.code.httpStatus, 422))
    val venue =
      specRequest.copy(constraints = specRequest.constraints.copy(venues = Vector("VLDB")))
    val v = QueryRequest.checkSupported(venue, QueryLimits(100, 30, 6, 3))
    assertEquals(v.map(_.code), Vector(ApiErrorCode.UNSUPPORTED_CONSTRAINT))
    assert(!v.head.message.contains("VLDB"), v)
    val orderings = specRequest.copy(analysis =
      specRequest.analysis.copy(secondaryOrderings =
        Vector(CollaborationMetric.CORENESS, CollaborationMetric.WEIGHTED_DEGREE)
      )
    )
    assertEquals(QueryRequest.checkSupported(orderings, QueryLimits(100, 30, 6, 1)).size, 1)
    QueryLimits.from(
      scholarchain.core.config.RetrievalConfig(100, 30, 6, 12000, "fusion-v1", 5000L, 3)
    ) match
      case QueryLimits(g, vl, d, s) => assertEquals((g, vl, d, s), (100, 30, 6, 3))
  }

  // ---- accepted and answer ----------------------------------------------------------------------

  test("accepted and answer responses validate their links, mode, and state") {
    val accepted = QueryAccepted.of(Query, Job)
    valid(accepted)
    rejects(accepted.copy(statusUrl = "/v1/jobs/other"), "statusUrl")
    rejects(accepted.copy(status = JobState.RUNNING), "QUEUED")
    rejects(accepted.copy(mode = ResponseMode.SYNCHRONOUS), "asynchronous")
    rejects(accepted.copy(jobId = "job with space"), "job ID")
    val answer = QueryAnswer.of(response, ResponseMode.ASYNCHRONOUS)
    valid(answer)
    rejects(answer.copy(queryId = "qry-other"), "answer.queryId")
    rejects(answer.copy(links = QueryLinks("/v1/queries/x/evidence", "/v1/explain/x")), "links")
    rejects(answer.copy(answer = response.copy(answerText = "free prose")), "renderAnswer")
  }

  // ---- jobs -------------------------------------------------------------------------------------

  test("job state transitions: only the allowed moves, and records stay valid through them") {
    import JobState.*
    val allowed = Set(
      (QUEUED, RUNNING),
      (RUNNING, RUNNING),
      (RUNNING, SUCCEEDED),
      (RUNNING, FAILED),
      (QUEUED, FAILED)
    )
    for from <- JobState.values; to <- JobState.values do
      assertEquals(JobState.canTransition(from, to), allowed.contains((from, to)), s"$from -> $to")
    assert(SUCCEEDED.terminal && FAILED.terminal && !QUEUED.terminal && !RUNNING.terminal)
    valid(queuedJob)
    assert(queuedJob.succeed(T0).isLeft, "QUEUED cannot succeed")
    assert(queuedJob.withStage("PLANNING", T0).isLeft, "QUEUED reports no stage")
    val running = queuedJob.claim(T0.plusSeconds(1)).fold(fail(_), identity)
    valid(running)
    assertEquals(running.attempts, 1)
    assert(running.withStage("bad stage", T0).isLeft)
    val done = running.succeed(T0.plusSeconds(2)).fold(fail(_), identity)
    valid(done)
    assert(done.claim(T0.plusSeconds(3)).isLeft, "terminal")
    assert(done.fail(apiError, T0.plusSeconds(3)).isLeft, "terminal")
    // Dead-letter before any run finished.
    val dead = queuedJob.fail(apiError, T0.plusSeconds(5)).fold(fail(_), identity)
    valid(dead)
    // updatedAt never moves backwards.
    val clock = running.withStage("PLANNING", T0).fold(fail(_), identity)
    assertEquals(clock.updatedAt, running.updatedAt)
  }

  test("job record rules: result and error presence follow the state; instants are ordered") {
    val running = queuedJob.claim(T0.plusSeconds(1)).fold(fail(_), identity)
    rejects(running.copy(resultUrl = Some(ApiPaths.jobResult(Job))), "resultUrl")
    rejects(running.copy(error = Some(apiError)), "error")
    rejects(running.copy(attempts = 0), "claimed")
    rejects(queuedJob.copy(updatedAt = "2026-11-22T17:00:00Z"), "updatedAt")
    rejects(queuedJob.copy(createdAt = "yesterday"), "createdAt")
    rejects(queuedJob.copy(requestHash = "abc"), "requestHash")
    val done = running.succeed(T0.plusSeconds(2)).fold(fail(_), identity)
    rejects(done.copy(resultUrl = Some("/v1/jobs/other/result")), "result path")
    rejects(done.copy(resultUrl = None), "resultUrl")
  }

  test("the job message recomputes its request hash and validates its request") {
    val m = JobMessage.of(Job, Query, Trace, dryRunRequest, T0)
    valid(m)
    rejects(m.copy(requestHash = P9RequestHash), "requestHash")
    rejects(m.copy(request = dryRunRequest.copy(question = Some(""))), "request")
    rejects(m.copy(traceId = ""), "trace ID")
  }

  // ---- idempotency ------------------------------------------------------------------------------

  test("idempotency decisions: proceed, replay, in progress, retry, conflict, and expiry") {
    import IdempotencyDecision.*
    val fresh = IdempotencyRecord.inProgress("k-1", P9RequestHash, Query, T0, 3600L)
    val other = "sha256:" + "f" * 64
    assertEquals(IdempotencyRecord.decide(None, P9RequestHash, T0), Proceed)
    assertEquals(IdempotencyRecord.decide(Some(fresh), P9RequestHash, T0), InProgress)
    assertEquals(IdempotencyRecord.decide(Some(fresh), other, T0), Conflict)
    val done = fresh.complete(ResponseRef.answer(Query), T0.plusSeconds(1)).fold(fail(_), identity)
    assertEquals(
      IdempotencyRecord.decide(Some(done), P9RequestHash, T0),
      Replay(ResponseRef.answer(Query))
    )
    assertEquals(IdempotencyRecord.decide(Some(done), other, T0), Conflict)
    val failed = fresh.failed(T0.plusSeconds(1)).fold(fail(_), identity)
    assertEquals(IdempotencyRecord.decide(Some(failed), P9RequestHash, T0), Retry)
    assertEquals(IdempotencyRecord.decide(Some(failed), other, T0), Conflict)
    // After expiry the key is free, whatever the hash.
    assertEquals(IdempotencyRecord.decide(Some(done), other, T0.plusSeconds(3600)), Proceed)
    Vector(fresh, done, failed).foreach(valid(_))
    valid(failed.retry(T0.plusSeconds(2)).fold(fail(_), identity))
    assert(done.complete(ResponseRef.answer(Query), T0).isLeft)
    assert(fresh.complete(ResponseRef.answer("qry-other"), T0).isLeft)
    assert(fresh.retry(T0).isLeft)
  }

  test("idempotency record rules") {
    val fresh = IdempotencyRecord.inProgress("k-1", P9RequestHash, Query, T0, 3600L)
    rejects(fresh.copy(responseRef = Some(ResponseRef.answer(Query))), "COMPLETED")
    rejects(fresh.copy(idempotencyKey = "has space"), "Idempotency-Key")
    rejects(fresh.copy(idempotencyKey = "k" * 129), "Idempotency-Key")
    rejects(fresh.copy(expiresAt = fresh.createdAt), "expiresAt")
    val done = fresh.complete(ResponseRef.accepted(Query, Job), T0).fold(fail(_), identity)
    rejects(
      done.copy(responseRef =
        Some(ResponseRef(ResponseKind.QUERY_ACCEPTED, 200, Query, Some(Job)))
      ),
      "202"
    )
    rejects(
      done.copy(responseRef = Some(ResponseRef(ResponseKind.QUERY_ANSWER, 200, Query, Some(Job)))),
      "no job"
    )
    rejects(done.copy(responseRef = Some(ResponseRef.accepted("qry-other", Job))), "queryId")
  }

  // ---- graph exploration ------------------------------------------------------------------------

  test("neighbors defaults come from the configured bounds") {
    val q = neighbors().fold(p => fail(p.message), identity)
    assertEquals(q, NeighborsQuery(R1, NeighborDirection.BOTH, 1, 50, gx.edgeTypes, None, 0))
  }

  test("unbounded or malformed neighbors requests are 400; above the configured bounds is 422") {
    def code(params: (String, String)*): ApiErrorCode =
      neighbors(params*).left.toOption.getOrElse(fail(s"accepted $params")).code
    import ApiErrorCode.*
    assertEquals(code("depth" -> "0"), INVALID_FIELD)
    assertEquals(code("depth" -> "4"), INVALID_FIELD)
    assertEquals(code("depth" -> "*"), INVALID_FIELD)
    assertEquals(code("limit" -> "0"), INVALID_FIELD)
    assertEquals(code("limit" -> "201"), INVALID_FIELD)
    assertEquals(code("limit" -> "-1"), INVALID_FIELD)
    assertEquals(code("limit" -> "150"), UNSUPPORTED_CONSTRAINT) // hard bound 200, configured 100
    assertEquals(code("direction" -> "sideways"), INVALID_FIELD)
    assertEquals(code("edgeTypes" -> "KNOWS"), INVALID_FIELD)
    assertEquals(code("edgeTypes" -> "COAUTHORED_WITH,COAUTHORED_WITH"), INVALID_FIELD)
    assertEquals(code("edgeTypes" -> "HAS_TOPIC"), UNSUPPORTED_CONSTRAINT) // known, not allowlisted
    assertEquals(code("windowId" -> "All Years"), INVALID_FIELD)
    assertEquals(code("hops" -> "2"), INVALID_FIELD)
    val repeated = NeighborsQuery.parse(R1, Map("depth" -> Vector("1", "2")), gx)
    assertEquals(repeated.left.toOption.map(_.code), Some(INVALID_FIELD))
    val badNode = NeighborsQuery.parse("not an id", Map.empty, gx)
    assertEquals(badNode.left.toOption.map(_.code), Some(INVALID_FIELD))
    val shallow = gx.copy(maxDepth = 2, defaultDepth = 1)
    assertEquals(
      NeighborsQuery.parse(R1, Map("depth" -> Vector("3")), shallow).left.toOption.map(_.code),
      Some(UNSUPPORTED_CONSTRAINT)
    )
  }

  test("cursors decode only for the request they were issued for") {
    val q = neighbors("depth" -> "2", "limit" -> "10").fold(p => fail(p.message), identity)
    val cursor = NeighborsCursor.encode(q, 20)
    assert(NeighborsCursor.Form.matches(cursor), cursor)
    assertEquals(NeighborsCursor.decode(cursor, q), Some(20))
    val next = neighbors("depth" -> "2", "limit" -> "10", "cursor" -> cursor)
      .fold(p => fail(p.message), identity)
    assertEquals(next.offset, 20)
    // The same cursor on a wider or different request is refused (400).
    Vector(
      Vector("depth" -> "3", "limit" -> "10"),
      Vector("depth" -> "2", "limit" -> "11"),
      Vector("depth" -> "2", "limit" -> "10", "direction" -> "out"),
      Vector("depth" -> "2", "limit" -> "10", "edgeTypes" -> "COAUTHORED_WITH")
    ).foreach { params =>
      val r = neighbors((params :+ ("cursor" -> cursor))*)
      assertEquals(r.left.toOption.map(_.code), Some(ApiErrorCode.INVALID_FIELD), params.toString)
    }
    assertEquals(NeighborsCursor.decode("n1.AAAA", q), None)
    assertEquals(NeighborsCursor.decode("garbage", q), None)
    assertEquals(NeighborsCursor.decode(cursor + "x", q), None)
    val otherNode = q.copy(nodeId = R2)
    assertEquals(NeighborsCursor.decode(cursor, otherNode), None)
  }

  test("R3: a hand-built cursor for a huge offset is 400, even with a valid binding") {
    // The binding is public: anyone can build a cursor that decodes for this exact request.
    val params = Vector("depth" -> "3", "limit" -> "100")
    val q = neighbors(params*).fold(p => fail(p.message), identity)
    def problem(offset: Int): Option[ApiProblem] =
      val cursor = NeighborsCursor.encode(q, offset)
      assertEquals(NeighborsCursor.decode(cursor, q), Some(offset), s"binding of $offset")
      neighbors((params :+ ("cursor" -> cursor))*).left.toOption
    // The review's failing input: offset 1,000,000 (the old hard ceiling) is now refused.
    Vector(GraphApiBounds.MaxOffset, 1100, gx.maxCursorOffset + 100).foreach { o =>
      val p = problem(o).getOrElse(fail(s"accepted offset $o"))
      assertEquals(p.code, ApiErrorCode.INVALID_FIELD, o.toString)
      assertEquals(p.code.httpStatus, 400)
      assert(p.message.contains("beyond the largest page offset"), p.message)
      assert(p.message.contains(gx.maxCursorOffset.toString), p.message)
      // The error body built from it carries the trace ID and is valid.
      valid(p.toError(Trace))
    }
    // Positions the service never issues for this request: not a positive multiple of its limit.
    Vector(0, 1, 50, 150, 999).foreach { o =>
      val p = problem(o).getOrElse(fail(s"accepted offset $o"))
      assertEquals(p.code, ApiErrorCode.INVALID_FIELD, o.toString)
      assert(p.message.contains("does not belong to this request's pages"), p.message)
    }
    // Within the bound and on a page boundary: accepted, up to and including the maximum.
    Vector(100, 500, gx.maxCursorOffset).foreach { o =>
      assertEquals(problem(o), None, o.toString)
    }
    // A lower configured maximum is applied as configured.
    val tight = gx.copy(maxCursorOffset = 200)
    val c300 = NeighborsCursor.encode(q, 300)
    val r = NeighborsQuery.parse(R1, (params :+ ("cursor" -> c300)).groupMap(_._1)(_._2), tight)
    assertEquals(r.left.toOption.map(_.code), Some(ApiErrorCode.INVALID_FIELD))
  }

  test("R3: NeighborsCursor.next never issues a cursor beyond the configured maximum") {
    val q = neighbors("limit" -> "100").fold(p => fail(p.message), identity)
    val first = NeighborsCursor.next(q, gx.maxCursorOffset).getOrElse(fail("no next cursor"))
    assertEquals(NeighborsCursor.decode(first, q), Some(100))
    // Following next cursors reaches the maximum and then stops.
    val offsets = Iterator
      .iterate(Option(q))(_.flatMap { cur =>
        NeighborsCursor.next(cur, gx.maxCursorOffset).map { c =>
          neighbors("limit" -> "100", "cursor" -> c).fold(p => fail(p.message), identity)
        }
      })
      .takeWhile(_.isDefined)
      .flatten
      .map(_.offset)
      .toVector
    assertEquals(offsets, (0 to 1000 by 100).toVector)
    assertEquals(NeighborsCursor.next(q.copy(offset = 1000), gx.maxCursorOffset), None)
    assertEquals(NeighborsCursor.next(q.copy(offset = Int.MaxValue - 10), Int.MaxValue), None)
  }

  test("neighbors page rules") {
    val q = neighbors("depth" -> "2", "limit" -> "2").fold(p => fail(p.message), identity)
    val direct = NeighborView(R2, "Researcher", "COAUTHORED_WITH", 1, None, None, Map.empty)
    val page = NeighborsPage.of(q, None, Vector(direct), None)
    valid(page)
    rejects(page.copy(neighbors = Vector(direct, direct, direct)), "at most limit")
    rejects(page.copy(neighbors = Vector(direct.copy(hops = 3))), "hops")
    rejects(page.copy(neighbors = Vector(direct.copy(hops = 2))), "viaNodeId")
    rejects(page.copy(neighbors = Vector(direct.copy(viaNodeId = Some(R3)))), "viaNodeId")
    rejects(page.copy(neighbors = Vector(direct.copy(edgeType = "HAS_TOPIC"))), "edgeType")
    rejects(page.copy(neighbors = Vector(direct.copy(nodeLabel = "Person"))), "nodeLabel")
    rejects(page.copy(depth = 4), "depth")
    rejects(page.copy(limit = 201), "limit")
    rejects(page.copy(nextCursor = Some("next")), "cursor")
  }

  // ---- evidence and explain ---------------------------------------------------------------------

  test("evidence views keep the evidence ID checkable and bound the excerpt") {
    val full = EvidenceView.of(semanticEvidence, None, 8000)
    assertEquals(full.textExcerpt, semanticEvidence.text)
    assertEquals(full.textTruncated, false)
    valid(full)
    val cut = EvidenceView.of(semanticEvidence, Some(P9BundleId), 40)
    assertEquals(cut.textExcerpt.map(_.length), Some(40))
    assert(cut.textTruncated)
    valid(EvidenceView.of(metricEvidence, Some(P9BundleId), 40))
    // Any change to what the ID covers is caught, even though the text is not shown in full.
    rejects(cut.copy(subjectIds = Vector(R2)), "stable ID")
    rejects(
      EvidenceView
        .of(metricEvidence, None, 10)
        .copy(fields = metricFields + ("publicationCount" -> "9")),
      "stable ID"
    )
    rejects(cut.copy(provenance = null), "provenance")
    rejects(
      EvidenceView.of(metricEvidence, None, 10).copy(textExcerpt = Some("x")),
      "SEMANTIC_CONTEXT"
    )
    rejects(EvidenceView.of(metricEvidence, None, 10).copy(textTruncated = true), "excerpt")
    // A surrogate pair is never split.
    assertEquals(Text.truncate("ab😀cd", 3), "ab")
    assertEquals(EvidenceList.of(P9Query, None, 40).items, Vector.empty)
    valid(EvidenceList.of(P9Query, None, 40))
  }

  test("the explain view comes only from audit, answer, and bundle, and holds no prompt text") {
    val v = ExplainView.of(audit, Some(response), Some(bundle)).fold(fail(_), identity)
    valid(v)
    assertEquals(v.counters, ExplainCounters(2, 0, 0, 3165L))
    assertEquals(
      ExplainView.of(audit, Some(response.copy(queryId = "qry-other")), None).isLeft,
      true
    )
    assertEquals(ExplainView.of(audit, None, Some(bundle.copy(queryId = "qry-other"))).isLeft, true)
    // An unplanned audit (abstention before planning) still explains.
    val unplanned =
      ExplainView.of(unplannedAudit, Some(plannerAbstention), None).fold(fail(_), identity)
    valid(unplanned)
    assertEquals(unplanned.queryPlan, None)
    assertEquals(unplanned.retrievalModes, Vector.empty)
    // No field carries prompt or model reasoning text: the JSON keys are fixed.
    val keys = ujson.read(fixture("explain-view-v2.json")).obj.keySet.toSet
    assert(!keys.exists(k => k.toLowerCase.contains("prompt") && k != "promptVersions"), keys)
    assert(!keys.exists(_.toLowerCase.contains("reasoning")), keys)
    rejects(v.copy(templateIds = Vector("T9_X", "T1_Y")), "sorted")
    rejects(v.copy(counters = v.counters.copy(llmRetries = 5)), "retries")
    rejects(
      v.copy(claimOutcomes =
        v.claimOutcomes.map(_.copy(findings = Vector("Bearer abcdefghijklmnopqrst")))
      ),
      "finding"
    )
  }

  test("P11-F2: findings that name stable IDs explain; key-shaped findings are redacted by of") {
    val edgeId = "sc:coauthor-edge:" + "0123456789abcdef" * 4
    val idFindings = Vector(
      s"ASSERTION_VALUE_CONFLICT: claim names $R2 with distinctCoauthorCount=999",
      // A detail truncated by the verifier inside the hex part of an ID.
      ("SUBJECT_NOT_IN_EVIDENCE: subjectId " + R3).take(110) + "...",
      s"COAUTHOR_EDGE_MISSING: $edgeId",
      s"MISSING_EVIDENCE_ID: $P9MetricEvidenceId",
      "TEXT_HASH_MISMATCH: sha256:" + "ab" * 32
    )
    // Before the repair, each of these made validate reject the view (HTTP 500 on explain).
    idFindings.foreach(f => assert(ExplainView.findingAcceptable(f), f))
    val named = response.copy(removedClaims = Vector(removedClaim.copy(findings = idFindings)))
    val v = ExplainView.of(audit, Some(named), Some(bundle)).fold(fail(_), identity)
    valid(v)
    assertEquals(
      v.claimOutcomes.find(_.claimId == removedClaim.claimId).map(_.findings),
      Some(idFindings)
    )
    // The key-shape backstop still holds around IDs and on its own.
    val keyShaped = Vector(
      "UNSUPPORTED: Bearer abcdefghijklmnopqrst",
      "X: " + "A" * 45,
      s"X: $R2" + "Q" * 45,
      s"X: $R2 sk-ant-api03-abcdefghijklmnop",
      "X: sc:" + "k" * 40 + ":" + "ab" * 32,
      "X: sc:researcher:" + "v" * 40 + ":" + "ab" * 32
    )
    keyShaped.foreach(f => assert(!ExplainView.findingAcceptable(f), f))
    rejects(
      v.copy(claimOutcomes = v.claimOutcomes.map(_.copy(findings = keyShaped.take(1)))),
      "finding"
    )
    // of never builds a view that fails its contract: unacceptable findings become a fixed code.
    val bad = keyShaped ++ Vector("Y" * (ExplainView.MaxFindingChars + 1), "  ", "A\u0007B")
    val withBad =
      response.copy(removedClaims = Vector(removedClaim.copy(findings = bad :+ idFindings.head)))
    val redacted = ExplainView.of(audit, Some(withBad), Some(bundle)).fold(fail(_), identity)
    valid(redacted)
    assertEquals(
      redacted.claimOutcomes.find(_.claimId == removedClaim.claimId).map(_.findings),
      Some(bad.map(_ => ExplainView.RedactedFinding) :+ idFindings.head)
    )
  }

  test("R1: the explain view shows the audit's trace ID (null for an untraced audit)") {
    val untraced = ExplainView.of(audit, Some(response), Some(bundle)).fold(fail(_), identity)
    assertEquals(untraced.traceId, None)
    assertEquals(untraced.schemaVersion, "explain-view-v2")
    val traced = ExplainView.of(tracedAudit, Some(response), Some(bundle)).fold(fail(_), identity)
    assertEquals(traced.traceId, Some(P10TraceId))
    valid(traced)
    // Only the trace ID differs: the same query explained with and without a trace.
    assertEquals(traced.copy(traceId = None), untraced)
    val tracedUnplanned =
      ExplainView.of(tracedUnplannedAudit, Some(plannerAbstention), None).fold(fail(_), identity)
    assertEquals(tracedUnplanned.traceId, Some(P10TraceId))
    // The key is always present (null when absent), so the wire form is canonical either way.
    assertEquals(ujson.read(fixture("explain-view-v2.json"))("traceId"), ujson.Null)
    assertEquals(
      ujson.read(fixture("explain-view-v2-traced.json"))("traceId"),
      ujson.Str(P10TraceId)
    )
    rejects(traced.copy(traceId = Some("has space")), "trace ID")
    rejects(traced.copy(traceId = null), "null")
    // explain-view-v1 (no traceId) is retired and rejected.
    val v1 = Wire.decode[ExplainView](fixture("explain-view-v1.json"))
    assert(v1.left.toOption.exists(_.exists(_.message.contains("explain-view-v1"))), v1)
    val v1Upgraded = ujson.read(fixture("explain-view-v1.json"))
    v1Upgraded("schemaVersion") = "explain-view-v2"
    // The v1 body under the v2 version lacks the required key and is refused.
    assert(Wire.decode[ExplainView](ujson.write(v1Upgraded)).isLeft)
    v1Upgraded("traceId") = ujson.Null
    assertEquals(Wire.decode[ExplainView](ujson.write(v1Upgraded)), Right(untraced))
  }

  test("R1: TraceIds.context gives the workflow context of a request trace ID") {
    assertEquals(TraceIds.context(Trace), Right(WorkflowContext(Some(Trace))))
    assertEquals(TraceIds.Form.regex, WorkflowContext.TraceIdForm.regex)
    Vector("", "has space", "-leading-dash", "x" * 129, null).foreach(bad =>
      assert(TraceIds.context(bad).isLeft, String.valueOf(bad))
    )
    // A traceparent's trace-id and a valid X-Request-Id both become a context.
    val fromHeader = TraceIds
      .resolve(Some(s"00-$P10TraceId-00f067aa0ba902b7-01"), None)
      .getOrElse(fail("no trace"))
    assertEquals(TraceIds.context(fromHeader), Right(WorkflowContext(Some(P10TraceId))))
    assertEquals(WorkflowContext.untraced, WorkflowContext(None))
    assertEquals(WorkflowContext.validate(WorkflowContext.untraced), Vector.empty)
    assertEquals(WorkflowContext.validate(WorkflowContext(Some(P10TraceId))), Vector.empty)
    assert(WorkflowContext.validate(WorkflowContext(Some("bad id"))).nonEmpty)
    assert(WorkflowContext.validate(WorkflowContext(null)).nonEmpty)
  }

  // ---- paths and trace IDs ----------------------------------------------------------------------

  test("API paths are versioned and IDs are one percent-encoded segment") {
    assertEquals(ApiPaths.job(Job), "/v1/jobs/job-01JTEST")
    assertEquals(ApiPaths.jobResult(Job), "/v1/jobs/job-01JTEST/result")
    assertEquals(ApiPaths.explain(Query), "/v1/explain/qry-01JTEST")
    assertEquals(ApiPaths.queryEvidence(Query), "/v1/queries/qry-01JTEST/evidence")
    assertEquals(ApiPaths.evidence(P9MetricEvidenceId), s"/v1/evidence/$P9MetricEvidenceId")
    assertEquals(ApiPaths.node("doi:10.1234/x y"), "/v1/graph/nodes/doi:10.1234%2Fx%20y")
    assertEquals(ApiPaths.neighbors(R1), s"/v1/graph/nodes/$R1/neighbors")
    Vector("doi:10.1234/x y", R1, R2, "café:1", "a%b").foreach { id =>
      assertEquals(ApiPaths.decodeSegment(ApiPaths.segment(id)), Some(id), id)
    }
    assertEquals(ApiPaths.decodeSegment("a/b"), None)
    assertEquals(ApiPaths.decodeSegment("a%2"), None)
    assertEquals(ApiPaths.decodeSegment("a%zz"), None)
    assertEquals(ApiPaths.decodeSegment("%C3"), None) // truncated UTF-8
    assertEquals(ApiPaths.decodeSegment("%2F"), Some("/")) // an encoded slash stays in the segment
  }

  test("trace IDs come from a valid traceparent, else X-Request-Id, else the service generates") {
    val tp = s"00-$Trace-00f067aa0ba902b7-01"
    assertEquals(TraceIds.fromTraceparent(tp), Some(Trace))
    assertEquals(TraceIds.fromTraceparent(s"ff-$Trace-00f067aa0ba902b7-01"), None)
    assertEquals(TraceIds.fromTraceparent(s"00-${"0" * 32}-00f067aa0ba902b7-01"), None)
    assertEquals(TraceIds.fromTraceparent(s"00-$Trace-${"0" * 16}-01"), None)
    assertEquals(TraceIds.fromTraceparent("garbage"), None)
    assertEquals(TraceIds.fromRequestId(" req-123 "), Some("req-123"))
    assertEquals(TraceIds.fromRequestId("has space"), None)
    assertEquals(TraceIds.fromRequestId("x" * 129), None)
    assertEquals(TraceIds.resolve(Some(tp), Some("req-1")), Some(Trace))
    assertEquals(TraceIds.resolve(Some("bad"), Some("req-1")), Some("req-1"))
    assertEquals(TraceIds.resolve(None, None), None)
    assert(ApiIds.isQueryId(Query) && ApiIds.isJobId(Job) && ApiIds.isIdempotencyKey("k-1"))
    assert(!ApiIds.isIdempotencyKey("") && !ApiIds.isIdempotencyKey(null))
  }
