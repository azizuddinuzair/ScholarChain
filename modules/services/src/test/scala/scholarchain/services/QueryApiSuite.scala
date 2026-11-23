package scholarchain.services

import scholarchain.core.api.*
import scholarchain.core.config.{JitterMode, RetryPolicy}
import scholarchain.core.runtime.{AbstentionReason, ClaimType, VerificationStatus}
import scholarchain.core.wire.Wire
import scholarchain.rag.runtime.llm.LlmFailure
import scholarchain.services.compose.Loaded
import scholarchain.storage.keyvalue.KeyValueTables

/** query-api over fakes: the course spec's required API tests (successful synchronous query,
  * asynchronous path through the local queue and worker, invalid JSON, unsupported constraint,
  * missing evidence, idempotent and conflicting repeats, timeout and downstream failure,
  * unauthorized, health versus readiness, full query-to-evidence lifecycle), plus the typed error
  * model, trace IDs, rate limit, LLM budget, circuit breaker, request bounds, and log redaction.
  */
class QueryApiSuite extends munit.FunSuite:
  private def withHarness[A](h: => Harness)(f: Harness => A): A =
    val harness = h
    try f(harness)
    finally harness.close()

  private def error(r: HttpResult): ApiError =
    Wire.decode[ApiError](r.body).fold(es => fail(s"not an api-error-v1 body: $es"), identity)

  /** Every error carries the response's trace ID and the code's status and retryable flag. */
  private def assertError(r: HttpResult, code: ApiErrorCode): ApiError =
    assertEquals(r.status, code.httpStatus, r.body)
    val e = error(r)
    assertEquals(e.error, code)
    assertEquals(e.retryable, code.retryable)
    assertEquals(Some(e.traceId), r.header("X-Trace-Id"))
    e

  private def answer(r: HttpResult): QueryAnswer =
    Wire.decode[QueryAnswer](r.body).fold(es => fail(s"not a query-answer-v1 body: $es"), identity)

  private val Traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"

  test("successful synchronous query: 200 query-answer-v1 with verified claims and evidence IDs") {
    withHarness(Harness()) { h =>
      val r = h.postQuery(Bodies.path(), "traceparent" -> Traceparent)
      assertEquals(r.status, 200, r.body)
      assertEquals(r.header("X-Trace-Id"), Some("4bf92f3577b34da6a3ce929d0e0e4736"))
      assertEquals(r.header("X-Request-Id"), Some("4bf92f3577b34da6a3ce929d0e0e4736"))
      val a = answer(r)
      assertEquals(a.mode, ResponseMode.SYNCHRONOUS)
      assert(!a.answer.abstained, a.answer.abstentionReasons)
      assertEquals(a.answer.verifiedClaims.map(_.claimType), Vector(ClaimType.PATH))
      assert(a.answer.verifiedClaims.forall(_.evidenceIds.nonEmpty))
      assertEquals(a.links, QueryLinks.of(a.queryId))
      assert(a.queryId.startsWith("qry-"))
      assertEquals(h.llmClient.get.requests.map(_.stage), Vector("synthesis"))
    }
  }

  test("asynchronous path end to end through the local queue and the worker (dry run)") {
    withHarness(Harness()) { h =>
      val r = h.postQuery(Bodies.path(mode = "async", dryRun = true))
      assertEquals(r.status, 202, r.body)
      val acc = Wire.decode[QueryAccepted](r.body).toOption.get
      assertEquals(acc.status, JobState.QUEUED)
      assertEquals(r.header("Location"), Some(acc.statusUrl))
      val queued = Wire.decode[JobRecord](h.getQuery(acc.statusUrl).body).toOption.get
      assertEquals(queued.state, JobState.QUEUED)
      assertError(h.getQuery(ApiPaths.jobResult(acc.jobId)), ApiErrorCode.JOB_NOT_FINISHED)
      assertEquals(h.worker.pollOnce(), Vector(scholarchain.services.app.JobOutcome.Succeeded))
      val done = Wire.decode[JobRecord](h.getQuery(acc.statusUrl).body).toOption.get
      assertEquals(done.state, JobState.SUCCEEDED)
      assertEquals(done.attempts, 1)
      assertEquals(done.stage, Some("QUERY_WORKFLOW"))
      assertEquals(done.resultUrl, Some(ApiPaths.jobResult(acc.jobId)))
      val res = h.getQuery(ApiPaths.jobResult(acc.jobId))
      assertEquals(res.status, 200, res.body)
      val a = answer(res)
      assertEquals(a.mode, ResponseMode.ASYNCHRONOUS)
      assertEquals(a.queryId, acc.queryId)
      assert(a.answer.verifiedClaims.nonEmpty, a.answer)
      assert(h.llmClient.get.requests.isEmpty, "a dry run makes no LLM call")
      assertEquals(h.queue.snapshot.main, Vector.empty, "the message was deleted")
    }
  }

  test("invalid JSON: 400 MALFORMED_REQUEST with the trace ID; a wrong field type: 400") {
    withHarness(Harness()) { h =>
      val e = assertError(
        h.postQuery("{not json", "X-Request-Id" -> "req-123"),
        ApiErrorCode.MALFORMED_REQUEST
      )
      assertEquals(e.traceId, "req-123")
      assertError(h.postQuery("""{"question": 7}"""), ApiErrorCode.INVALID_FIELD)
      assertError(h.postQuery("""{"question": "q", "extra": 1}"""), ApiErrorCode.INVALID_FIELD)
      assertError(h.postQuery("[]"), ApiErrorCode.MALFORMED_REQUEST)
    }
  }

  test(
    "unsupported query constraint: 422 UNSUPPORTED_CONSTRAINT (venue filter, limit above config)"
  ) {
    // A deployment configured below the hard bound (vectorLimit 10 of at most 30).
    withHarness(Harness(tweak = c => c.copy(retrieval = c.retrieval.copy(vectorLimit = 10)))) { h =>
      val venue = """{"question": "q", "constraints": {"venues": ["VLDB"]}}"""
      assertError(h.postQuery(venue), ApiErrorCode.UNSUPPORTED_CONSTRAINT)
      val limit = """{"question": "q", "retrieval": {"vectorLimit": 20}}"""
      assertError(h.postQuery(limit), ApiErrorCode.UNSUPPORTED_CONSTRAINT)
      val hard = """{"question": "q", "retrieval": {"vectorLimit": 31}}"""
      assertError(h.postQuery(hard), ApiErrorCode.INVALID_FIELD)
      assert(h.llmClient.get.requests.isEmpty)
    }
  }

  test("missing evidence and unknown IDs: 404 NOT_FOUND; malformed IDs: 400") {
    withHarness(Harness()) { h =>
      assertError(h.getQuery("/v1/queries/qry-unknown/evidence"), ApiErrorCode.NOT_FOUND)
      assertError(h.getQuery("/v1/explain/qry-unknown"), ApiErrorCode.NOT_FOUND)
      assertError(h.getQuery("/v1/jobs/job-unknown"), ApiErrorCode.NOT_FOUND)
      assertError(h.getQuery("/v1/jobs/job-unknown/result"), ApiErrorCode.NOT_FOUND)
      assertError(h.getQuery("/v1/jobs/%2Fbad"), ApiErrorCode.INVALID_FIELD)
      assertError(h.getQuery("/v1/nothing-here"), ApiErrorCode.NOT_FOUND)
      val a = answer(h.postQuery(Bodies.path()))
      val missing = "sc:evidence:" + "0" * 64
      assertError(
        h.getGraph(s"${ApiPaths.evidence(missing)}?queryId=${a.queryId}"),
        ApiErrorCode.NOT_FOUND
      )
      assertError(
        h.getGraph(s"${ApiPaths.evidence(missing)}?queryId=qry-unknown"),
        ApiErrorCode.NOT_FOUND
      )
      assertError(h.getGraph(ApiPaths.evidence(missing)), ApiErrorCode.INVALID_FIELD)
    }
  }

  test("idempotent repeat replays the stored response; a different body with the key is 409") {
    withHarness(Harness()) { h =>
      val key = "Idempotency-Key" -> "key-001"
      val first = h.postQuery(Bodies.path(), key)
      assertEquals(first.status, 200, first.body)
      // Same request, different whitespace and key order: same canonical hash.
      val reordered = ujson.write(ujson.read(Bodies.path()), indent = 2)
      val again = h.postQuery(reordered, key)
      assertEquals(again.status, 200)
      assertEquals(again.body, first.body)
      assertEquals(again.header("Idempotent-Replayed"), Some("true"))
      assertEquals(h.llmClient.get.requests.size, 1, "the replay ran nothing")
      val conflict = h.postQuery(Bodies.path(question = "Something else?"), key)
      assertError(conflict, ApiErrorCode.IDEMPOTENCY_CONFLICT)
      assertError(
        h.postQuery(Bodies.path(), "Idempotency-Key" -> "bad key!"),
        ApiErrorCode.INVALID_FIELD
      )
      // An asynchronous request replays its 202 with the same job.
      val k2 = "Idempotency-Key" -> "key-002"
      val acc = h.postQuery(Bodies.path(mode = "async", dryRun = true), k2)
      val acc2 = h.postQuery(Bodies.path(mode = "async", dryRun = true), k2)
      assertEquals((acc.status, acc2.status), (202, 202))
      assertEquals(acc2.body, acc.body)
      assertEquals(h.queue.snapshot.main.size, 1, "one job only")
    }
  }

  test("timeout: past the synchronous deadline the running workflow is handed to a job (202)") {
    val slow = (r: scholarchain.rag.runtime.llm.LlmRequest) =>
      Thread.sleep(800)
      Right(Drafts.pathDraft(r))
    withHarness(
      Harness(Some(slow), c => c.copy(api = c.api.copy(synchronousDeadlineMs = 100)))
    ) { h =>
      val r = h.postQuery(Bodies.path(), "Idempotency-Key" -> "slow-1")
      assertEquals(r.status, 202, r.body)
      val acc = Wire.decode[QueryAccepted](r.body).toOption.get
      val running = Wire.decode[JobRecord](h.getQuery(acc.statusUrl).body).toOption.get
      assertEquals(running.state, JobState.RUNNING, "claimed for the running workflow")
      // The handed-off workflow finishes the job by itself.
      val deadline = System.currentTimeMillis() + 10000
      var state = running.state
      while state != JobState.SUCCEEDED && System.currentTimeMillis() < deadline do
        Thread.sleep(50)
        state = Wire.decode[JobRecord](h.getQuery(acc.statusUrl).body).toOption.get.state
      assertEquals(state, JobState.SUCCEEDED)
      assertEquals(
        answer(h.getQuery(ApiPaths.jobResult(acc.jobId))).mode,
        ResponseMode.ASYNCHRONOUS
      )
      // A duplicate delivery of the handed-off job is deleted, not run again.
      assertEquals(h.worker.pollOnce(), Vector(scholarchain.services.app.JobOutcome.Duplicate))
      assertEquals(h.llmClient.get.requests.size, 1)
      // The idempotency key replays the 202.
      val again = h.postQuery(Bodies.path(), "Idempotency-Key" -> "slow-1")
      assertEquals((again.status, again.body), (202, r.body))
    }
  }

  test("downstream failure: an audit store that fails gives 502 DOWNSTREAM_FAILURE, retryable") {
    val (tables, backend) = KeyValueTables.inMemory(
      Fixtures.config.storage.dynamodb,
      RetryPolicy(1, 0L, 0L, JitterMode.NONE)
    )
    backend.failNext(1000)
    withHarness(Harness(auditStore = Some(tables.queryAudit))) { h =>
      val e = assertError(h.postQuery(Bodies.path(dryRun = true)), ApiErrorCode.DOWNSTREAM_FAILURE)
      assert(e.retryable)
      assertError(h.getQuery("/v1/explain/qry-any"), ApiErrorCode.DOWNSTREAM_FAILURE)
    }
  }

  test("R2: a missing answer behind a SUCCEEDED job or a completed key is 500, not retryable") {
    withHarness(Harness()) { h =>
      val now = java.time.Instant.now()
      val req = QueryRequest.parse(Bodies.path()).toOption.get
      val hash = QueryRequest.requestHash(req)
      // A SUCCEEDED job whose answer record was never stored.
      assert(
        h.stores.jobs.create(JobRecord.queued("job-r2-gone", "qry-r2-gone", hash, now)).isRight
      )
      assert(h.stores.jobs.claim("job-r2-gone", now, java.time.Duration.ofMinutes(5)).isRight)
      assert(h.stores.jobs.succeed("job-r2-gone", now).isRight)
      (1 to 2).foreach { _ =>
        val e = assertError(h.getQuery(ApiPaths.jobResult("job-r2-gone")), ApiErrorCode.INTERNAL)
        assert(!e.retryable)
      }
      // A completed Idempotency-Key whose stored answer is missing.
      assert(h.stores.idempotency.claim("key-r2", hash, "qry-r2-key", now).isRight)
      assert(h.stores.idempotency.complete("key-r2", ResponseRef.answer("qry-r2-key"), now).isRight)
      val e = assertError(
        h.postQuery(Bodies.path(), "Idempotency-Key" -> "key-r2"),
        ApiErrorCode.INTERNAL
      )
      assert(!e.retryable)
      assert(h.llmClient.get.requests.isEmpty, "nothing was rerun")
    }
  }

  test("R2: 4xx responses are never retryable; 429, 502, 503, 504 are; 500 is not") {
    withHarness(Harness()) { h =>
      // 409 IDEMPOTENCY_IN_PROGRESS: a key still claimed by a running request.
      val now = java.time.Instant.now()
      val hash = QueryRequest.requestHash(QueryRequest.parse(Bodies.path()).toOption.get)
      assert(h.stores.idempotency.claim("key-busy", hash, "qry-busy", now).isRight)
      val busy = assertError(
        h.postQuery(Bodies.path(), "Idempotency-Key" -> "key-busy"),
        ApiErrorCode.IDEMPOTENCY_IN_PROGRESS
      )
      assert(!busy.retryable)
      // 409 JOB_NOT_FINISHED.
      val acc = Wire
        .decode[QueryAccepted](h.postQuery(Bodies.path(mode = "async", dryRun = true)).body)
        .toOption
        .get
      val pending =
        assertError(h.getQuery(ApiPaths.jobResult(acc.jobId)), ApiErrorCode.JOB_NOT_FINISHED)
      assert(!pending.retryable)
      // 400, 401, 404, 422 from the API.
      assert(!assertError(h.postQuery("{"), ApiErrorCode.MALFORMED_REQUEST).retryable)
      assert(
        !assertError(
          TestHttp.send(h.queryPort, "GET", "/v1/jobs/job-1"),
          ApiErrorCode.UNAUTHENTICATED
        ).retryable
      )
      assert(!assertError(h.getQuery("/v1/jobs/job-none"), ApiErrorCode.NOT_FOUND).retryable)
      assert(
        !assertError(
          h.postQuery("""{"question": "q", "constraints": {"venues": ["X"]}}"""),
          ApiErrorCode.UNSUPPORTED_CONSTRAINT
        ).retryable
      )
      // The status table of every code: retryable exactly for 429, 502, 503, 504.
      ApiErrorCode.values.foreach { c =>
        assertEquals(c.retryable, Set(429, 502, 503, 504).contains(c.httpStatus), c.toString)
      }
    }
  }

  test("unauthorized: 401 without or with a wrong token; health endpoints need none") {
    withHarness(Harness()) { h =>
      val none = TestHttp.send(h.queryPort, "POST", "/v1/query", Some(Bodies.path()))
      assertError(none, ApiErrorCode.UNAUTHENTICATED)
      assertEquals(none.header("WWW-Authenticate"), Some("Bearer"))
      val wrong = TestHttp.send(
        h.queryPort,
        "GET",
        "/v1/jobs/job-1",
        None,
        Seq("Authorization" -> "Bearer not-the-token")
      )
      assertError(wrong, ApiErrorCode.UNAUTHENTICATED)
      assertError(TestHttp.send(h.queryPort, "GET", "/metrics"), ApiErrorCode.UNAUTHENTICATED)
      assertError(
        TestHttp.send(h.graphPort, "GET", "/v1/graph/nodes/x"),
        ApiErrorCode.UNAUTHENTICATED
      )
      assertEquals(TestHttp.send(h.queryPort, "GET", "/healthz").status, 200)
      assert(h.llmClient.get.requests.isEmpty)
    }
  }

  test("health versus readiness: liveness answers while loading; readiness is 503 until loaded") {
    withHarness(Harness()) { h =>
      h.loaded.set(Loaded.Loading)
      val live = TestHttp.send(h.queryPort, "GET", "/healthz")
      assertEquals(live.status, 200)
      assertEquals(live.json("status").str, "ok")
      val notReady = TestHttp.send(h.queryPort, "GET", "/readyz")
      assertEquals(notReady.status, 503)
      assertEquals(notReady.json("checks")("graph").str, "loading")
      assertError(h.postQuery(Bodies.path()), ApiErrorCode.NOT_READY)
      h.loaded.set(Loaded.Ready(h.engine))
      val ready = TestHttp.send(h.queryPort, "GET", "/readyz")
      assertEquals(ready.status, 200, ready.body)
      assertEquals(ready.json("status").str, "ready")
      assertEquals(
        ready.json("checks").obj.keySet.toSet,
        Set("graph", "stores", "queue", "audit")
      )
      // Health bodies name statuses only: no token, path, or endpoint.
      Seq(live.body, notReady.body, ready.body).foreach { b =>
        assert(!b.contains(h.Token) && !b.contains("/") && !b.contains("target"), b)
      }
    }
  }

  test("full lifecycle with fakes: query -> claims with evidence IDs -> evidence -> explain") {
    withHarness(Harness()) { h =>
      val a = answer(h.postQuery(Bodies.path()))
      val cited = a.answer.verifiedClaims.flatMap(_.evidenceIds).distinct
      assert(cited.nonEmpty)
      cited.foreach { id =>
        val r = h.getGraph(s"${ApiPaths.evidence(id)}?queryId=${a.queryId}")
        assertEquals(r.status, 200, r.body)
        val v = Wire.decode[EvidenceView](r.body).fold(es => fail(es.toString), identity)
        assertEquals(v.evidenceId, id)
        assertEquals(v.evidenceBundleId, a.answer.evidenceBundleId)
        assert(v.provenance.sources.nonEmpty)
        assert(v.graph.isDefined, "graph evidence names its template call")
      }
      val list = Wire.decode[EvidenceList](h.getQuery(a.links.evidence).body).toOption.get
      assert(cited.toSet.subsetOf(list.items.map(_.evidenceId).toSet))
      val ex = h.getQuery(a.links.explain)
      assertEquals(ex.status, 200, ex.body)
      val view = Wire.decode[ExplainView](ex.body).fold(es => fail(es.toString), identity)
      assertEquals(view.queryId, a.queryId)
      assert(cited.toSet.subsetOf(view.evidenceIds.toSet))
      assert(view.templateIds.nonEmpty)
      assertEquals(view.claimOutcomes.map(_.status), Vector(VerificationStatus.VERIFIED))
      assertEquals(view.promptVersions("synthesis"), "synthesis-v4")
      assertEquals(view.counters.llmCalls, 1)
      assert(!ex.body.contains("How is Ada connected"), "no question text in explain")
    }
  }

  test("rate limit: requests beyond the bucket are 429 RATE_LIMITED, retryable") {
    withHarness(
      Harness(tweak = c => c.copy(api = c.api.copy(rateLimit = c.api.rateLimit.copy(1, 2))))
    ) { h =>
      assertEquals(h.getQuery("/v1/jobs/job-1").status, 404)
      assertEquals(h.getQuery("/v1/jobs/job-1").status, 404)
      assertError(h.getQuery("/v1/jobs/job-1"), ApiErrorCode.RATE_LIMITED)
    }
  }

  test("LLM budget: a deployment with no hourly LLM budget refuses live queries with 429") {
    withHarness(
      Harness(tweak =
        c => c.copy(api = c.api.copy(llmBudget = c.api.llmBudget.copy(maxCallsPerHour = 0)))
      )
    ) { h =>
      assertError(h.postQuery(Bodies.path()), ApiErrorCode.LLM_BUDGET_EXCEEDED)
      assertEquals(h.postQuery(Bodies.path(dryRun = true)).status, 200)
      assert(h.llmClient.get.requests.isEmpty)
    }
  }

  test("circuit breaker: provider failures open the LLM breaker; then 503 CIRCUIT_OPEN, no call") {
    val failing =
      (_: scholarchain.rag.runtime.llm.LlmRequest) => Left(LlmFailure.Transient("overloaded"))
    withHarness(
      Harness(
        Some(failing),
        c =>
          c.copy(api = c.api.copy(circuitBreaker = c.api.circuitBreaker.copy(failureThreshold = 1)))
      )
    ) { h =>
      val first = answer(h.postQuery(Bodies.path()))
      assert(first.answer.abstentionReasons.contains(AbstentionReason.LLM_PROVIDER_ERROR))
      assertEquals(h.breakers.llm.stateName, "OPEN")
      assertError(h.postQuery(Bodies.path()), ApiErrorCode.CIRCUIT_OPEN)
      assertEquals(h.llmClient.get.requests.size, 1)
      assertEquals(h.postQuery(Bodies.path(dryRun = true)).status, 200, "dry runs need no LLM")
    }
  }

  test("request bounds: a body above api.maxRequestBytes is 400 REQUEST_TOO_LARGE") {
    withHarness(Harness()) { h =>
      val big = s"""{"question": "${"x" * (h.config.api.maxRequestBytes + 10)}"}"""
      assertError(h.postQuery(big), ApiErrorCode.REQUEST_TOO_LARGE)
    }
  }

  test("logs: one JSON line per event, each with a traceId; no token or question text") {
    withHarness(Harness()) { h =>
      h.postQuery(Bodies.path(question = "SECRET-QUESTION-TEXT about Ada?"))
      TestHttp.send(
        h.queryPort,
        "GET",
        "/v1/jobs/j",
        None,
        Seq("Authorization" -> "Bearer wrong-token-xyz")
      )
      val lines = h.logs.split("\n").toVector.filter(_.nonEmpty)
      assert(lines.nonEmpty)
      lines.foreach { l =>
        val o = ujson.read(l).obj
        assert(o("traceId").str.nonEmpty, l)
        assert(o.contains("service") && o.contains("event"), l)
      }
      assert(!h.logs.contains(h.Token) && !h.logs.contains("wrong-token-xyz"))
      assert(!h.logs.contains("SECRET-QUESTION-TEXT"))
    }
  }

  test("metrics: request counts by route and status, latency percentiles, LLM usage, claims") {
    withHarness(Harness()) { h =>
      h.postQuery(Bodies.path())
      h.getQuery("/v1/jobs/job-x")
      val m = h.getQuery("/metrics")
      assertEquals(m.status, 200, m.body)
      val j = m.json
      assertEquals(j("requests")("/v1/query")("200").num, 1.0)
      assertEquals(j("requests")("/v1/jobs/{jobId}")("404").num, 1.0)
      assert(j("latencyMs")("/v1/query")("p99").num >= j("latencyMs")("/v1/query")("p50").num)
      assertEquals(j("llm")("calls").num, 1.0)
      assertEquals(j("counters")("claims.verified").num, 1.0)
      assert(!m.body.contains(h.Token))
    }
  }

  test("contracts: responses match the frozen query-answer, accepted, job, and error examples") {
    withHarness(Harness(Some(r => Right(Drafts.empty(r))))) { h =>
      def keys(v: ujson.Value) = v.obj.keySet.toSet
      // The course spec's request example, as frozen in core, is accepted as is.
      val spec = ujson.write(Fixtures.frozen("api/query-request-spec-body.json"))
      val r = h.postQuery(spec)
      assertEquals(r.status, 200, r.body)
      assertEquals(keys(r.json), keys(Fixtures.frozen("wire/query-answer-v1.json")))
      assertEquals(
        keys(r.json("answer")),
        keys(Fixtures.frozen("wire/query-answer-v1.json")("answer"))
      )
      val acc = h.postQuery(Bodies.path(mode = "async", dryRun = true))
      assertEquals(keys(acc.json), keys(Fixtures.frozen("wire/query-accepted-v1.json")))
      val job = h.getQuery(acc.json("statusUrl").str)
      assertEquals(keys(job.json), keys(Fixtures.frozen("wire/job-record-v1-queued.json")))
      val err = h.postQuery("""{"question": "q", "constraints": {"venues": ["X"]}}""")
      assertEquals(keys(err.json), keys(Fixtures.frozen("wire/api-error-v1.json")))
      assertEquals(
        err.json("message").str,
        Fixtures.frozen("wire/api-error-v1.json")("message").str
      )
    }
  }
