package scholarchain.services

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.time.Instant

import scholarchain.core.api.{ApiErrorCode, QueryRequest}
import scholarchain.core.config.*
import scholarchain.core.runtime.*
import scholarchain.services.app.WorkflowEngine
import scholarchain.services.compose.MainOptions
import scholarchain.services.http.*
import scholarchain.services.resilience.*

/** Units of the HTTP and resilience layer: circuit breaker states, timeouts, bounded read retries,
  * token bucket, bearer-token checks, the hourly LLM budget, route templates, body bounds, the
  * request mapping onto the workflow, and main options.
  */
class ResilienceSuite extends munit.FunSuite:
  private val cfg = CircuitBreakerConfig(failureThreshold = 2, openMs = 1000L, halfOpenMaxCalls = 1)

  test(
    "circuit breaker: opens at the threshold, refuses while open, half-opens, closes or reopens"
  ) {
    var now = 0L
    val b = CircuitBreaker("x", cfg, () => now)
    assert(b.tryAcquire())
    b.onFailure()
    assertEquals(b.stateName, "CLOSED")
    b.onFailure()
    assertEquals(b.stateName, "OPEN")
    assert(!b.tryAcquire())
    now = 1000L
    assert(b.tryAcquire(), "one trial call after openMs")
    assert(!b.tryAcquire(), "only halfOpenMaxCalls trials")
    b.onFailure()
    assertEquals(b.stateName, "OPEN")
    assertEquals(b.timesOpened, 2L)
    now = 2000L
    assert(b.tryAcquire())
    b.onSuccess()
    assertEquals(b.stateName, "CLOSED")
    assert(b.tryAcquire())
  }

  test("timed calls: a slow call times out and is cancelled; a throwing call reports its class") {
    val pool = Pools.bounded("t", 2, 2)
    try
      assertEquals(Timed.call(pool, 50L) { Thread.sleep(2000); 1 }, Left(CallFailure.TimedOut))
      assertEquals(Timed.call(pool, 1000L)(42), Right(42))
      assertEquals(
        Timed.call(pool, 1000L)(throw IllegalStateException("boom")),
        Left(CallFailure.Threw("IllegalStateException"))
      )
    finally pool.shutdownNow()
  }

  test("timed calls: a full pool rejects instead of queueing without bound") {
    val pool = Pools.bounded("full", 1, 0)
    try
      val latch = java.util.concurrent.CountDownLatch(1)
      val blocker: Runnable = () => latch.await()
      pool.execute(blocker)
      assertEquals(Timed.call(pool, 100L)(1), Left(CallFailure.Rejected))
      latch.countDown()
    finally pool.shutdownNow()
  }

  test("read retry: retries only retryable failures, at most maxAttempts times, with backoff") {
    val sleeps = scala.collection.mutable.ArrayBuffer.empty[Long]
    val r = ReadRetry(RetryPolicy(3, 100L, 150L, JitterMode.NONE), sleeps += _)
    var calls = 0
    assertEquals(r.run[String, Int](_ == "retry") { calls += 1; Left("retry") }, Left("retry"))
    assertEquals(calls, 3)
    assertEquals(sleeps.toVector, Vector(100L, 150L))
    calls = 0
    assertEquals(r.run[String, Int](_ == "retry") { calls += 1; Left("final") }, Left("final"))
    assertEquals(calls, 1)
  }

  test("rate limiter: burst, then refill at the configured rate, per caller") {
    var now = 0L
    val rl = RateLimiter(RateLimitConfig(60, 2), () => now)
    assert(rl.acquire("a").isRight && rl.acquire("a").isRight)
    assertEquals(rl.acquire("a").left.map(_.code), Left(ApiErrorCode.RATE_LIMITED))
    assert(rl.acquire("b").isRight, "callers have separate buckets")
    now = 1000L
    assert(rl.acquire("a").isRight, "one token per second at 60 per minute")
  }

  test("bearer auth: exact token only; scheme case-insensitive; blank tokens refused at start") {
    val a = BearerAuth.of("s3cret-token").toOption.get
    assert(a.check(Some("Bearer s3cret-token")).isRight)
    assert(a.check(Some("bearer s3cret-token")).isRight)
    assert(a.check(Some("Bearer s3cret-tokenx")).isLeft)
    assert(a.check(Some("Bearer s3cret-toke")).isLeft)
    assert(a.check(Some("Basic s3cret-token")).isLeft)
    assert(a.check(None).isLeft)
    assert(a.check(Some("Bearer ")).isLeft)
    assert(!a.check(Some("Bearer s3cret-token")).toOption.get.contains("s3cret"))
    assert(BearerAuth.of("  ").isLeft)
    val missing = BearerAuth.fromEnv(Map.empty, "SCHOLARCHAIN_API_TOKEN")
    assert(missing.left.exists(_.contains("SCHOLARCHAIN_API_TOKEN")))
  }

  private def line(t: Instant, cost: Double): LlmSpendLedgerLine =
    LlmSpendLedgerLine(
      "llm-spend-ledger-v3",
      "run",
      1L,
      t.toString,
      LlmProvider.FAKE,
      "m",
      LlmOperation.MESSAGES,
      "synthesis",
      Some("q"),
      10L,
      10L,
      PriceTier.STANDARD,
      cost,
      1L,
      cost,
      LlmCallStatus.SUCCEEDED,
      None,
      Some("end_turn"),
      None
    )

  test("LLM budget: calls and dollars of the last hour only; a stopped guard; zero budget") {
    val now = Instant.parse("2026-11-22T12:00:00Z")
    val old = line(now.minusSeconds(7200), 1.0)
    val recent = line(now.minusSeconds(60), 0.01)
    val b = LlmBudget(LlmBudgetConfig(2, 0.25), () => Vector(old, recent), () => None, () => now)
    assertEquals(b.lastHour, (1L, 0.01))
    assertEquals(b.check(), None)
    val full = LlmBudget(LlmBudgetConfig(1, 0.25), () => Vector(recent), () => None, () => now)
    assertEquals(full.check().map(_.code), Some(ApiErrorCode.LLM_BUDGET_EXCEEDED))
    val dollars = LlmBudget(LlmBudgetConfig(9, 0.005), () => Vector(recent), () => None, () => now)
    assertEquals(dollars.check().map(_.code), Some(ApiErrorCode.LLM_BUDGET_EXCEEDED))
    val stopped =
      LlmBudget(LlmBudgetConfig(9, 1.0), () => Vector.empty, () => Some("cap"), () => now)
    assertEquals(stopped.check().map(_.code), Some(ApiErrorCode.LLM_BUDGET_EXCEEDED))
    val zero = LlmBudget(LlmBudgetConfig(0, 1.0), () => Vector.empty, () => None, () => now)
    assertEquals(zero.check().map(_.code), Some(ApiErrorCode.LLM_BUDGET_EXCEEDED))
  }

  test("route templates: literal match, percent-decoded parameters, malformed segments refused") {
    val t = RouteTemplate("/v1/graph/nodes/{nodeId}/neighbors")
    assertEquals(
      t.matchPath("/v1/graph/nodes/doi:10.1%2Fx/neighbors"),
      Some(Right(Map("nodeId" -> "doi:10.1/x")))
    )
    assertEquals(t.matchPath("/v1/graph/nodes/a"), None)
    assertEquals(t.matchPath("/v1/graph/nodes//neighbors"), None)
    assertEquals(
      t.matchPath("/v1/graph/nodes/%zz/neighbors").map(_.left.map(_.code)),
      Some(Left(ApiErrorCode.INVALID_FIELD))
    )
  }

  test("trace IDs: a valid traceparent wins, then a well-formed X-Request-Id, else generated") {
    val tp = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
    assertEquals(
      Http.traceIdOf(Headers(Map("traceparent" -> Vector(tp), "X-Request-Id" -> Vector("r-1")))),
      "4bf92f3577b34da6a3ce929d0e0e4736"
    )
    assertEquals(Http.traceIdOf(Headers(Map("x-request-id" -> Vector("r-1")))), "r-1")
    val gen = Http.traceIdOf(Headers(Map("X-Request-Id" -> Vector("bad id with spaces"))))
    assert(gen.matches("[0-9a-f]{32}"), gen)
  }

  test("body bounds: declared or actual size above the limit; strict UTF-8") {
    def in(s: Array[Byte]) = ByteArrayInputStream(s)
    val ok = "{}".getBytes(StandardCharsets.UTF_8)
    assertEquals(Http.readBody(in(ok), None, 10), Right("{}"))
    assertEquals(
      Http.readBody(in(ok), Some("11"), 10).left.map(_.code),
      Left(ApiErrorCode.REQUEST_TOO_LARGE)
    )
    assertEquals(
      Http.readBody(in(Array.fill(11)('a'.toByte)), Some("2"), 10).left.map(_.code),
      Left(ApiErrorCode.REQUEST_TOO_LARGE)
    )
    assertEquals(
      Http.readBody(in(Array(0xff.toByte, 0xfe.toByte)), None, 10).left.map(_.code),
      Left(ApiErrorCode.MALFORMED_REQUEST)
    )
  }

  test("the REST request maps field for field onto the workflow's structured request") {
    val body = Fixtures.frozen("api/query-request-spec-body.json")
    val r = QueryRequest.parse(ujson.write(body)).toOption.get
    val s = WorkflowEngine.toStructured("qry-1", r)
    assertEquals(s.queryId, "qry-1")
    assertEquals(s.question, r.question)
    assertEquals(s.constraints.yearFrom, Some(2015))
    assertEquals(s.constraints.topics, Vector("distributed systems"))
    assertEquals(s.analysis.rankingMetric, r.analysis.rankingMetric)
    assert(s.analysis.includeTeamSize && s.analysis.includeBridgeMetrics)
    assertEquals(s.graphLimit, Some(100))
    assertEquals(s.maxDepth, Some(6))
  }

  test("background load: thrown errors become failures; a JVM error is fatal (never 'loading')") {
    import scholarchain.services.compose.ServiceMain.{attemptLoad, LoadFailure}
    assertEquals(attemptLoad(Right(1)), Right(1))
    assertEquals(attemptLoad[Int](Left("no subset")), Left(LoadFailure("no subset", fatal = false)))
    assertEquals(
      attemptLoad[Int](throw IllegalStateException("x")),
      Left(LoadFailure("IllegalStateException", fatal = false))
    )
    assertEquals(
      attemptLoad[Int](throw OutOfMemoryError("Java heap space")),
      Left(LoadFailure("OutOfMemoryError", fatal = true))
    )
  }

  test("main options: caps and --no-semantic; unknown or repeated arguments refused") {
    assertEquals(
      MainOptions.parse(Seq("--cap-dollars", "0.08", "--cap-calls", "4", "--no-semantic")),
      Right(MainOptions(Some(0.08), Some(4), semantic = false))
    )
    assertEquals(MainOptions.parse(Nil), Right(MainOptions(None, None, semantic = true)))
    assert(MainOptions.parse(Seq("--cap-calls", "x")).isLeft)
    assert(MainOptions.parse(Seq("--cap-calls", "1", "--cap-calls", "2")).isLeft)
    assert(MainOptions.parse(Seq("--run")).isLeft)
  }
