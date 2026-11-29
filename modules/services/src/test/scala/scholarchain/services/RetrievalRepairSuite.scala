package scholarchain.services

import scholarchain.core.api.*
import scholarchain.core.config.{JitterMode, RateLimitConfig, RetryPolicy}
import scholarchain.core.runtime.AbstentionReason
import scholarchain.core.wire.Wire
import scholarchain.rag.runtime.llm.LlmRequest
import scholarchain.services.app.{
  GraphProbeService,
  JobOutcome,
  WorkflowFailure,
  WorkflowFailureCategory
}
import scholarchain.services.compose.{Loaded, ServiceRuntime}
import scholarchain.services.resilience.{GuardedGraphStore, TimedVectorStore}
import scholarchain.storage.graph.{GraphError, GraphErrorClass, TemplateId}
import scholarchain.storage.keyvalue.{InMemoryDynamoBackend, KeyValueTables}

/** Phase 14 retrieval repair, service side (work order step 4): no bare 502 (every workflow failure
  * is a typed error with the trace ID, and its cause category is logged without store text),
  * retrieval-stage failures typed through the services' guard-aware classifier and logged under the
  * request's trace ID, AWS-shaped stores (the DynamoDB audit store code path) for the window-1
  * query shapes, async jobs that finish with the answer or a typed error, and the authenticated,
  * rate-limited graph-query probe endpoint.
  */
class RetrievalRepairSuite extends munit.FunSuite:
  private def withHarness[A](h: => Harness)(f: Harness => A): A =
    val harness = h
    try f(harness)
    finally harness.close()

  private def error(r: HttpResult): ApiError =
    Wire.decode[ApiError](r.body).fold(es => fail(s"not an api-error-v1 body: $es"), identity)

  private def assertError(r: HttpResult, code: ApiErrorCode): ApiError =
    assertEquals(r.status, code.httpStatus, r.body)
    val e = error(r)
    assertEquals(e.error, code)
    assertEquals(e.retryable, code.retryable)
    assertEquals(Some(e.traceId), r.header("X-Trace-Id"))
    e

  private def answer(r: HttpResult): QueryAnswer =
    Wire.decode[QueryAnswer](r.body).fold(es => fail(s"not a query-answer-v1 body: $es"), identity)

  private def job(h: Harness, url: String): JobRecord =
    Wire.decode[JobRecord](h.getQuery(url).body).toOption.get

  private def logLines(h: Harness): Vector[ujson.Value] =
    h.logs.linesIterator.filter(_.trim.nonEmpty).map(l => ujson.read(l)).toVector

  private def events(h: Harness, name: String): Vector[ujson.Value] =
    logLines(h).filter(_("event").str == name)

  /** The DynamoDB code path of the audit store (the same `QueryAuditStore` the AWS mode uses over
    * `LiveDynamoBackend`), over the in-memory DynamoDB fake.
    */
  private def awsAudit(): (KeyValueTables, InMemoryDynamoBackend) =
    KeyValueTables.inMemory(
      Fixtures.config.storage.dynamodb,
      RetryPolicy(1, 0L, 0L, JitterMode.NONE)
    )

  private val shortTimeout = (c: scholarchain.core.config.ScholarChainConfig) =>
    c.copy(retrieval = c.retrieval.copy(graphTimeoutMs = 300))

  private def structured(op: String, names: Seq[String], dryRun: Boolean = true): String =
    ujson.write(
      ujson.Obj(
        "question" -> "What does the graph say about this researcher?",
        "mode" -> "sync",
        "dryRun" -> dryRun,
        "structured" -> ujson.Obj(
          "operations" -> ujson.Arr(op),
          "researcherNames" -> ujson.Arr.from(names.map(ujson.Str(_))),
          "windowId" -> GraphFixture.All
        )
      )
    )

  // ---- 1. no bare 502: workflow failures are typed, their cause is logged without store text ---

  test(
    "a resolved-researcher query whose path stage times out is 200, RETRIEVAL_STAGE_UNAVAILABLE"
  ) {
    withHarness(Harness(tweak = shortTimeout)) { h =>
      h.faulty.slowOps = Set("shortestPath")
      h.faulty.delayMs = 1500L
      val r = h.postQuery(Bodies.path(), "X-Request-Id" -> "trace-stage-timeout")
      assertEquals(r.status, 200, r.body)
      val a = answer(r).answer
      assert(a.abstained)
      assertEquals(a.abstentionReasons, Vector(AbstentionReason.RETRIEVAL_STAGE_UNAVAILABLE))
      assert(!a.abstentionReasons.contains(AbstentionReason.EMPTY_EVIDENCE))
      val note = a.uncertaintyNotes.head
      assert(note.contains("PathFinderAgent") && note.contains("TIMEOUT"), note)
      assert(h.llmClient.get.requests.isEmpty, "no synthesis without evidence")
      // One service log line names the stage and class under the request's trace ID.
      val sf = events(h, "retrieval-stage-failed")
      assertEquals(sf.size, 1, h.logs)
      assertEquals(sf.head("traceId").str, "trace-stage-timeout")
      assertEquals(sf.head("stage").str, "PathFinderAgent")
      assertEquals(sf.head("errorClass").str, "TIMEOUT")
      assertEquals(sf.head("retryable").bool, true)
      assertEquals(sf.head("abstentionReason").str, "RETRIEVAL_STAGE_UNAVAILABLE")
      val wf = events(h, "workflow").head
      assertEquals(wf("failedStage").str, "PathFinderAgent")
      assertEquals(wf("stageErrorClass").str, "TIMEOUT")
      assertEquals(h.queryMetrics.counter("workflow.stageFailures"), 1L)
      assertEquals(h.queryMetrics.counter("workflow.failures"), 0L)
    }
  }

  test("t01/x01 shape over the DynamoDB audit path: a failed stage is 200 FAILED, no store text") {
    val (tables, _) = awsAudit()
    withHarness(Harness(auditStore = Some(tables.queryAudit))) { h =>
      h.faulty.failOps = Set("shortestPath")
      val r = h.postQuery(Bodies.path(dryRun = true), "X-Request-Id" -> "trace-stage-failed")
      assertEquals(r.status, 200, r.body)
      val a = answer(r).answer
      assertEquals(a.abstentionReasons, Vector(AbstentionReason.RETRIEVAL_STAGE_FAILED))
      assert(!r.body.contains(FaultyGraph.RawMarker))
      assert(!h.logs.contains(FaultyGraph.RawMarker), "no store text in any log line")
      assertEquals(events(h, "retrieval-stage-failed").head("errorClass").str, "STORE_FAILURE")
      // The abstention was audited through the DynamoDB code path and reads back.
      val explain = h.getQuery(ApiPaths.explain(answer(r).queryId))
      assertEquals(explain.status, 200, explain.body)
    }
  }

  test("AWS-shaped audit store: the known-answer path query answers with bundle evidence IDs") {
    val (tables, _) = awsAudit()
    withHarness(Harness(auditStore = Some(tables.queryAudit))) { h =>
      val r = h.postQuery(Bodies.path())
      assertEquals(r.status, 200, r.body)
      val a = answer(r)
      assert(!a.answer.abstained, a.answer.abstentionReasons)
      assert(a.answer.verifiedClaims.nonEmpty)
      assert(a.answer.verifiedClaims.forall(_.evidenceIds.nonEmpty))
      val listed = h.getQuery(ApiPaths.queryEvidence(a.queryId))
      assertEquals(listed.status, 200, listed.body)
      a.answer.verifiedClaims.flatMap(_.evidenceIds).foreach(id => assert(listed.body.contains(id)))
    }
  }

  test("t01 (MAX_TEAM_SIZE) and x01 (RESEARCHER_PROFILE) shapes over the DynamoDB audit: 200") {
    val (tables, _) = awsAudit()
    withHarness(Harness(auditStore = Some(tables.queryAudit))) { h =>
      Seq("MAX_TEAM_SIZE", "RESEARCHER_PROFILE").foreach { op =>
        val r = h.postQuery(structured(op, Seq("Ada Lovelace")))
        assertEquals(r.status, 200, s"$op: ${r.body}")
        val a = answer(r).answer
        assert(!a.abstained, s"$op: ${a.abstentionReasons}")
        assert(a.verifiedClaims.nonEmpty && a.verifiedClaims.forall(_.evidenceIds.nonEmpty), op)
      }
      assertEquals(h.queryMetrics.counter("workflow.failures"), 0L)
    }
  }

  test("a failing audit store is a typed 502 with the trace ID; the log names only the cause") {
    val (tables, backend) = awsAudit()
    backend.failNext(1000)
    withHarness(Harness(auditStore = Some(tables.queryAudit))) { h =>
      val e = assertError(
        h.postQuery(Bodies.path(dryRun = true), "X-Request-Id" -> "trace-audit-down"),
        ApiErrorCode.DOWNSTREAM_FAILURE
      )
      assertEquals(e.traceId, "trace-audit-down")
      assert(e.retryable)
      val f = events(h, "workflow-failed")
      assertEquals(f.size, 1, h.logs)
      assertEquals(f.head("traceId").str, "trace-audit-down")
      assert(
        Set("AUDIT_BUNDLE_WRITE_FAILED", "AUDIT_WRITE_FAILED").contains(f.head("cause").str),
        f.head
      )
      assertEquals(f.head("error").str, "DOWNSTREAM_FAILURE")
      // Only these fields: the workflow's own message (with store text) is never logged.
      assertEquals(
        f.head.obj.keySet.toSet,
        Set("ts", "level", "service", "event", "traceId", "queryId", "cause", "error", "latencyMs")
      )
      assertEquals(h.queryMetrics.counter("workflow.failures"), 1L)
      assertEquals(h.queryMetrics.counter(s"workflow.failures.${f.head("cause").str}"), 1L)
    }
  }

  test("workflow Left categories: store failures 502 retryable, contract failures 500") {
    import WorkflowFailureCategory.*
    val cases = Vector(
      "workflow context is invalid: traceId: malformed" -> CONTEXT_INVALID,
      "audit record is invalid: QueryAudit: x" -> AUDIT_RECORD_INVALID,
      "audit write is incomplete: audit not written: its evidence bundle is not complete; " +
        "QueryAuditWrite(Some(BundleWrite(WriteReport(0,0,0,0,Vector()),None,Vector(x))),None," +
        "Vector(audit not written: its evidence bundle is not complete))" ->
        AUDIT_BUNDLE_WRITE_FAILED,
      "audit write is incomplete: QueryAuditWrite(None,Some(Failed(DynamoDB PutItem: timeout))," +
        "Vector())" -> AUDIT_WRITE_FAILED,
      "audit write is incomplete: QueryAuditWrite(None,Some(Rejected(Vector(bad))),Vector())" ->
        AUDIT_WRITE_REJECTED,
      "audit write is incomplete: QueryAuditWrite(None,Some(Conflict(differs)),Vector())" ->
        AUDIT_WRITE_CONFLICT,
      "audit write is incomplete: QueryAuditWrite(None,None,Vector(names no bundle))" ->
        AUDIT_WRITE_REFUSED,
      "audit read-back failed: GetItem failed" -> AUDIT_READBACK_FAILED,
      "audit read-back found nothing" -> AUDIT_READBACK_MISSING,
      "audit read-back differs from the record written" -> AUDIT_READBACK_MISMATCH,
      "AnswerResponse: abstentionReasons: invalid" -> WORKFLOW_INTERNAL,
      (null: String) -> WORKFLOW_INTERNAL
    )
    cases.foreach { (msg, cat) =>
      val f = WorkflowFailure.classify(msg)
      assertEquals(f.category, cat, String.valueOf(msg))
      val expected =
        if Set(AUDIT_BUNDLE_WRITE_FAILED, AUDIT_WRITE_FAILED, AUDIT_READBACK_FAILED)(cat) ||
          cat == AUDIT_READBACK_MISSING
        then ApiErrorCode.DOWNSTREAM_FAILURE
        else ApiErrorCode.INTERNAL
      assertEquals(f.problem.code, expected, cat.toString)
      assert(msg == null || !f.problem.message.contains(msg), "the message is never returned")
    }
  }

  test("guard-aware classifiers: guard timeouts are retryable, rendered graph errors keep class") {
    assertEquals(GuardedGraphStore.errorClass(GuardedGraphStore.TimedOut), GraphErrorClass.TIMEOUT)
    assertEquals(
      GuardedGraphStore.errorClass(GuardedGraphStore.CircuitOpen),
      GraphErrorClass.UNAVAILABLE
    )
    assertEquals(
      GuardedGraphStore.errorClass(GuardedGraphStore.PoolFull),
      GraphErrorClass.UNAVAILABLE
    )
    assertEquals(
      GuardedGraphStore.errorClass(
        GraphError("T7_TOP_RESEARCHERS", GraphErrorClass.BAD_QUERY, "query failed").render
      ),
      GraphErrorClass.BAD_QUERY
    )
    assertEquals(
      GuardedGraphStore.errorClass("graph call failed (NullPointerException)"),
      GraphErrorClass.STORE_FAILURE
    )
    assertEquals(TimedVectorStore.errorClass(TimedVectorStore.TimedOut), GraphErrorClass.TIMEOUT)
    assertEquals(
      TimedVectorStore.errorClass(TimedVectorStore.PoolFull),
      GraphErrorClass.UNAVAILABLE
    )
    assertEquals(TimedVectorStore.errorClass("something else"), GraphErrorClass.STORE_FAILURE)
    val p = ServiceRuntime.stageFailurePolicy(None)
    assert(p.classifyGraph(GuardedGraphStore.TimedOut).retryable)
    assert(!p.classifyGraph("unknown").retryable)
  }

  // ---- 2. async jobs finish with the answer or a typed error ---------------------------------

  test(
    "async (d01/p01 shape) over the DynamoDB audit path: the job result is the finished answer"
  ) {
    val (tables, _) = awsAudit()
    withHarness(Harness(auditStore = Some(tables.queryAudit))) { h =>
      val r = h.postQuery(Bodies.path(mode = "async"), "X-Request-Id" -> "trace-async-ok")
      assertEquals(r.status, 202, r.body)
      val acc = Wire.decode[QueryAccepted](r.body).toOption.get
      assertError(h.getQuery(ApiPaths.jobResult(acc.jobId)), ApiErrorCode.JOB_NOT_FINISHED)
      assertEquals(h.worker.pollOnce(), Vector(JobOutcome.Succeeded))
      assertEquals(job(h, acc.statusUrl).state, JobState.SUCCEEDED)
      val res = h.getQuery(ApiPaths.jobResult(acc.jobId))
      assertEquals(res.status, 200, res.body)
      val a = answer(res)
      assertEquals(a.mode, ResponseMode.ASYNCHRONOUS)
      assert(
        a.answer.verifiedClaims.nonEmpty && a.answer.verifiedClaims.forall(_.evidenceIds.nonEmpty)
      )
    }
  }

  test("async: a stage failure finishes the job with a typed abstention, logged under its trace") {
    withHarness(Harness(tweak = shortTimeout)) { h =>
      h.faulty.slowOps = Set("shortestPath")
      h.faulty.delayMs = 1500L
      val r =
        h.postQuery(Bodies.path(mode = "async", dryRun = true), "X-Request-Id" -> "trace-job-sf")
      val acc = Wire.decode[QueryAccepted](r.body).toOption.get
      assertEquals(h.worker.pollOnce(), Vector(JobOutcome.Succeeded))
      val res = h.getQuery(ApiPaths.jobResult(acc.jobId))
      assertEquals(res.status, 200, res.body)
      assertEquals(
        answer(res).answer.abstentionReasons,
        Vector(AbstentionReason.RETRIEVAL_STAGE_UNAVAILABLE)
      )
      assertEquals(events(h, "retrieval-stage-failed").head("traceId").str, "trace-job-sf")
    }
  }

  test("async: a workflow failure fails the job; the result is 409 naming the job's error code") {
    val (tables, backend) = awsAudit()
    backend.failNext(1000)
    withHarness(Harness(auditStore = Some(tables.queryAudit))) { h =>
      val r =
        h.postQuery(Bodies.path(mode = "async", dryRun = true), "X-Request-Id" -> "trace-job-f")
      val acc = Wire.decode[QueryAccepted](r.body).toOption.get
      assertEquals(h.worker.pollOnce(), Vector(JobOutcome.Failed))
      val j = job(h, acc.statusUrl)
      assertEquals(j.state, JobState.FAILED)
      assertEquals(j.error.map(_.error), Some(ApiErrorCode.DOWNSTREAM_FAILURE))
      assertEquals(j.error.map(_.traceId), Some("trace-job-f"))
      val e =
        assertError(h.getQuery(ApiPaths.jobResult(acc.jobId)), ApiErrorCode.INCOMPATIBLE_STATE)
      assert(e.message.contains("DOWNSTREAM_FAILURE"), e.message)
      assert(!h.logs.contains("TransientStorageException: "), "no store text")
    }
  }

  test(
    "deadline handoff then failure: the handed-off job fails with its typed error, not 409 forever"
  ) {
    val slow = (r: LlmRequest) =>
      Thread.sleep(800)
      Right(Drafts.pathDraft(r))
    val (tables, backend) = awsAudit()
    backend.failNext(1000)
    withHarness(
      Harness(
        Some(slow),
        c => c.copy(api = c.api.copy(synchronousDeadlineMs = 100)),
        auditStore = Some(tables.queryAudit)
      )
    ) { h =>
      val r = h.postQuery(Bodies.path(), "X-Request-Id" -> "trace-handoff-f")
      assertEquals(r.status, 202, r.body)
      val acc = Wire.decode[QueryAccepted](r.body).toOption.get
      val deadline = System.currentTimeMillis() + 10000
      var j = job(h, acc.statusUrl)
      while !j.state.terminal && System.currentTimeMillis() < deadline do
        Thread.sleep(50)
        j = job(h, acc.statusUrl)
      assertEquals(j.state, JobState.FAILED)
      assertEquals(j.error.map(_.error), Some(ApiErrorCode.DOWNSTREAM_FAILURE))
      assertEquals(j.error.map(_.traceId), Some("trace-handoff-f"))
      val e =
        assertError(h.getQuery(ApiPaths.jobResult(acc.jobId)), ApiErrorCode.INCOMPATIBLE_STATE)
      assert(e.message.contains("DOWNSTREAM_FAILURE"), e.message)
      assertEquals(events(h, "workflow-failed").head("traceId").str, "trace-handoff-f")
    }
  }

  // ---- 3. GET /v1/query/graph-probe --------------------------------------------------------------

  /** The literal probe path (repair 01, R1). The tests use this literal, not the constant, so
    * moving the route back off an ALB-routed prefix fails them.
    */
  private val ProbePath: String = "/v1/query/graph-probe"
  private def probePath(q: String): String = s"$ProbePath?$q"
  private def adaQuery: String = s"researcherId=${GraphFixture.Ada}"

  private val ExpectedReads: Vector[String] = Vector(
    TemplateId.GUARD_RESEARCHER_GRAPH_RUN_IDS.toString,
    TemplateId.T1_RESEARCHER_BY_ID.toString,
    TemplateId.T2_RESEARCHERS_BY_NAME_KEY.toString,
    TemplateId.T3_METRICS_BY_RESEARCHER_AND_WINDOW.toString,
    TemplateId.T4_COAUTHORS_IN_WINDOW.toString,
    TemplateId.T5_SHORTEST_PATH.toString,
    TemplateId.T6_COMMUNITY_MEMBERS.toString,
    s"${TemplateId.T7_TOP_RESEARCHERS}:DISTINCT_COAUTHORS",
    TemplateId.T8_WORK_BY_ID.toString,
    TemplateId.T9_INSTITUTIONS_OF_RESEARCHER.toString
  )

  /** The ALB path patterns per target service, copied from infra/terraform/modules/ingress/main.tf
    * (`local.routes`). A copy, not a read: services tests do not read infra files. If the ingress
    * routes change, this list and the probe path must be reviewed together.
    */
  private val AlbQueryApiPatterns: Vector[String] =
    Vector("/v1/query*", "/v1/jobs*", "/v1/explain*", "/v1/queries*")
  private val AlbEvidenceGraphPatterns: Vector[String] = Vector("/v1/evidence*", "/v1/graph*")

  /** ALB path-pattern match: `*` matches any run of characters, `?` one character. */
  private def albMatches(pattern: String, path: String): Boolean =
    val rx = pattern.flatMap {
      case '*' => ".*"
      case '?' => "."
      case c   => java.util.regex.Pattern.quote(c.toString)
    }
    path.matches(rx)

  test("graph probe: the path is one the ALB forwards to query-api, the service that hosts it") {
    assertEquals(GraphProbeService.Path, ProbePath)
    assert(AlbQueryApiPatterns.exists(albMatches(_, ProbePath)), ProbePath)
    assert(!AlbEvidenceGraphPatterns.exists(albMatches(_, ProbePath)), ProbePath)
    assert(!albMatches("/v1/query*", "/v1/admin/graph-probe"), "matcher sanity")
    withHarness(Harness()) { h =>
      // Hosted by query-api ...
      assertEquals(h.getQuery(probePath(adaQuery)).status, 200)
      // ... and not by evidence-graph-api.
      assertError(h.getGraph(probePath(adaQuery)), ApiErrorCode.NOT_FOUND)
    }
  }

  test("graph probe: the old /v1/admin/graph-probe path is gone (404 even with the token)") {
    withHarness(Harness()) { h =>
      val before = h.faulty.callCount
      assertError(h.getQuery(s"/v1/admin/graph-probe?$adaQuery"), ApiErrorCode.NOT_FOUND)
      assertEquals(h.faulty.callCount, before)
    }
  }

  test("graph probe: no collision with POST /v1/query (other methods on the probe path are 404)") {
    withHarness(Harness()) { h =>
      val post = TestHttp.send(
        h.queryPort,
        "POST",
        probePath(adaQuery),
        Some("{}"),
        Seq(h.authHeader)
      )
      assertError(post, ApiErrorCode.NOT_FOUND)
      // POST /v1/query is still the query route: a bad body is a validation error, not 404.
      val q = h.postQuery("{}")
      assertNotEquals(q.status, 404, q.body)
    }
  }

  test("graph probe: 401 without the token or with a wrong one, before any graph call") {
    withHarness(Harness()) { h =>
      val before = h.faulty.callCount
      val none = TestHttp.send(h.queryPort, "GET", probePath(adaQuery))
      assertError(none, ApiErrorCode.UNAUTHENTICATED)
      assertEquals(none.header("WWW-Authenticate"), Some("Bearer"))
      val wrong = TestHttp.send(
        h.queryPort,
        "GET",
        probePath(adaQuery),
        headers = Seq("Authorization" -> "Bearer not-the-token")
      )
      assertError(wrong, ApiErrorCode.UNAUTHENTICATED)
      assertEquals(h.faulty.callCount, before)
    }
  }

  test("graph probe: every read once with limit 1 for a fixture researcher, all ok") {
    withHarness(Harness()) { h =>
      val r = h.getQuery(probePath(adaQuery), "X-Request-Id" -> "trace-probe-ok")
      assertEquals(r.status, 200, r.body)
      assertEquals(r.header("X-Trace-Id"), Some("trace-probe-ok"))
      val j = r.json
      assertEquals(j("researcherId").str, GraphFixture.Ada)
      assertEquals(j("windowId").str, Fixtures.config.spark.allYearsWindowId)
      assertEquals(j("graphRunId").str, GraphFixture.Run)
      val results = j("results").arr.toVector
      assertEquals(results.map(_("name").str), ExpectedReads)
      results.foreach { x =>
        assert(x("ok").bool, x)
        assert(x("rows").num >= 0 && x("rows").num <= 1, x)
        assert(x("latencyMs").num >= 0, x)
        assertEquals(x("errorClass"), ujson.Null)
        assertEquals(x.obj.keySet.toSet, Set("name", "ok", "rows", "latencyMs", "errorClass"))
      }
      assertEquals(j("allOk").bool, true)
      val line = events(h, "graph-probe").head
      assertEquals(line("traceId").str, "trace-probe-ok")
      assertEquals(line("allOk").bool, true)
      assertEquals(h.queryMetrics.counter("graphProbe.runs"), 1L)
      // An explicit window is used as given.
      val recent = h.getQuery(probePath(s"$adaQuery&windowId=${GraphFixture.Recent}"))
      assertEquals(recent.json("windowId").str, GraphFixture.Recent)
    }
  }

  test("graph probe: a failing graph is reported by class only; the user breaker stays closed") {
    withHarness(Harness()) { h =>
      h.faulty.fail = true
      (1 to 3).foreach { _ =>
        val r = h.getQuery(probePath(adaQuery))
        assertEquals(r.status, 200, r.body)
        assert(!r.body.contains(FaultyGraph.RawMarker), r.body)
        val j = r.json
        assertEquals(j("allOk").bool, false)
        j("results").arr.foreach { x =>
          assert(!x("ok").bool)
          assert(Set("STORE_FAILURE", "UNAVAILABLE", "NO_INPUT").contains(x("errorClass").str), x)
        }
      }
      assertEquals(h.breakers.graph.stateName, "CLOSED", "the probe has its own breaker")
      assert(!h.logs.contains(FaultyGraph.RawMarker))
      assertEquals(h.queryMetrics.counter("graphProbe.failedRuns"), 3L)
    }
  }

  test("graph probe: a read slower than retrieval.graphTimeoutMs is reported as TIMEOUT") {
    withHarness(Harness(tweak = shortTimeout)) { h =>
      h.faulty.slowOps = Set("researcherById")
      h.faulty.delayMs = 1000L
      val r = h.getQuery(probePath(adaQuery))
      assertEquals(r.status, 200, r.body)
      val t1 = r.json("results").arr.find(_("name").str == "T1_RESEARCHER_BY_ID").get
      assertEquals(t1("ok").bool, false)
      assertEquals(t1("errorClass").str, "TIMEOUT")
      assert(t1("latencyMs").num < 1000, "bounded by the template timeout")
      assertEquals(
        r.json("results")
          .arr
          .find(_("name").str == "T2_RESEARCHERS_BY_NAME_KEY")
          .get("errorClass")
          .str,
        "NO_INPUT"
      )
    }
  }

  test("graph probe: invalid or unknown parameters are 400 with the trace ID and no graph call") {
    withHarness(Harness()) { h =>
      val before = h.faulty.callCount
      Seq(
        "",
        "researcherId=not-a-researcher",
        "researcherId=",
        s"$adaQuery&researcherId=${GraphFixture.Grace}",
        s"$adaQuery&windowId=ALL%20YEARS",
        s"$adaQuery&windowId=${"w" * 65}",
        s"$adaQuery&limit=5"
      ).foreach { q =>
        val path = if q.isEmpty then ProbePath else probePath(q)
        val e = assertError(h.getQuery(path), ApiErrorCode.INVALID_FIELD)
        assert(!e.message.contains("not-a-researcher"), "request values are not echoed")
      }
      assertEquals(h.faulty.callCount, before)
    }
  }

  test("graph probe: rate-limited like other routes (429), and 503 while loading") {
    val tight = (c: scholarchain.core.config.ScholarChainConfig) =>
      c.copy(api =
        c.api.copy(rateLimit = RateLimitConfig(requestsPerMinutePerToken = 1, burst = 1))
      )
    withHarness(Harness(tweak = tight)) { h =>
      assertEquals(h.getQuery(probePath(adaQuery)).status, 200)
      assertError(h.getQuery(probePath(adaQuery)), ApiErrorCode.RATE_LIMITED)
    }
    withHarness(Harness()) { h =>
      h.loaded.set(Loaded.Loading)
      assertError(h.getQuery(probePath(adaQuery)), ApiErrorCode.NOT_READY)
    }
  }
