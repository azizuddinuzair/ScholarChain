package scholarchain.rag.runtime

import scholarchain.core.config.{LlmProvider, LlmRunCaps}
import scholarchain.core.runtime.{LlmCallStatus, LlmOperation, LlmSpendLedgerLine}
import scholarchain.rag.runtime.llm.*

/** GuardedLlm: bounds, run caps before and after calls, the per-query limit, the throttle, and the
  * llm-spend-ledger-v1 lines (cost from configured prices and usage tokens). Scripted fake only.
  */
class LlmGuardSuite extends munit.FunSuite:
  private val config = GraphFixture.config

  private def settings(dollars: Double = 1.0, calls: Int = 200): LlmGuardSettings =
    LlmGuardSettings.from(config, Some(dollars), Some(calls)).toOption.get

  private def guard(
      replies: Vector[Either[LlmFailure, String]],
      s: LlmGuardSettings = settings(),
      time: Clocks.FakeTime = Clocks.FakeTime(),
      in: Long = 1000L,
      out: Long = 200L
  ): (GuardedLlm, ScriptedLlmClient, LlmSpendLedger) =
    val dir = tempDir("llm-guard")
    val ledger =
      LlmSpendLedger.open(dir.resolve("ledger.jsonl"), "ledger-test-1", s.prices).toOption.get
    val client = ScriptedLlmClient(replies, inputTokens = in, outputTokens = out)
    (GuardedLlm(client, s, ledger, Clocks.fixedInstant, time.monotonic, time.sleep), client, ledger)

  private def req(q: String = "q1", chars: Int = 100, maxOut: Int = 1500): LlmRequest =
    LlmRequest(
      "planner",
      Some(q),
      "s" * chars,
      Vector(LlmMessage(LlmRole.USER, "u")),
      maxOut,
      Some(0.0)
    )

  test("a successful call writes one SUCCEEDED line priced from usage tokens and config prices") {
    val (g, _, ledger) = guard(Vector(Right("ok")))
    assertEquals(g.call(req())(t => Right(t)), Right("ok"))
    val l = ledger.lines.head
    assertEquals(l.status, LlmCallStatus.SUCCEEDED)
    assertEquals(l.operation, LlmOperation.MESSAGES)
    assertEquals(l.provider, LlmProvider.FAKE)
    assertEquals((l.inputTokens, l.outputTokens), (1000L, 200L))
    // $0.10 / $0.50 per million: 1000 * 0.1e-6 + 200 * 0.5e-6
    assertEqualsDouble(l.costUsd, 0.0002, 1e-12)
    assertEquals(l.cumulativeCalls, 1L)
    assertEquals(LlmSpendLedgerLine.validateLedger(ledger.lines, config.llm.prices), Vector.empty)
  }

  test("ledger lines never contain the prompt or the response text") {
    val (g, _, ledger) = guard(Vector(Right("SECRET-RESPONSE-TEXT")))
    g.call(req(chars = 10).copy(system = "SECRET-PROMPT-TEXT"))(t => Right(t))
    val file = java.nio.file.Files.readString(ledger.path)
    assert(!file.contains("SECRET-PROMPT-TEXT") && !file.contains("SECRET-RESPONSE-TEXT"))
  }

  test(
    "malformed output is recorded as MALFORMED_OUTPUT with its usage and returned as Malformed"
  ) {
    val (g, _, ledger) = guard(Vector(Right("not json")))
    val r = g.call(req())(_ => Left("schema"))
    assert(r.left.exists(_.isInstanceOf[LlmFailure.Malformed]))
    assertEquals(ledger.lines.head.status, LlmCallStatus.MALFORMED_OUTPUT)
    assert(ledger.lines.head.costUsd > 0.0)
  }

  test(
    "transient and permanent provider failures are recorded with zero tokens and counted as sent"
  ) {
    val (g, _, ledger) =
      guard(Vector(Left(LlmFailure.Transient("HTTP 529")), Left(LlmFailure.Permanent("HTTP 400"))))
    g.call(req("a"))(t => Right(t))
    g.call(req("b"))(t => Right(t))
    assertEquals(
      ledger.lines.map(_.status),
      Vector(LlmCallStatus.TRANSIENT_FAILURE, LlmCallStatus.PERMANENT_FAILURE)
    )
    assertEquals(ledger.cumulativeCalls, 2L)
    assertEquals(ledger.cumulativeCostUsd, 0.0)
  }

  test("repair 04: every failure line carries a detail; an adapter detail is kept as given") {
    import scholarchain.core.runtime.{LlmFailureDetail, LlmFailureKind}
    val adapterDetail = LlmFailureDetail(
      LlmFailureKind.HTTP_ERROR_STATUS,
      Some(400),
      Some("invalid_request_error"),
      Some("bad")
    )
    val keyShaped = LlmFailureDetail(
      LlmFailureKind.HTTP_ERROR_STATUS,
      Some(401),
      Some("authentication_error"),
      Some("sk-ant-api03-ABCDEFGHIJKLMNOPQRSTUVWXYZ")
    )
    val (g, _, ledger) = guard(
      Vector(
        Left(LlmFailure.Permanent("HTTP 400", Some(adapterDetail))),
        Left(LlmFailure.Transient("connection failed (IOException)")),
        Left(LlmFailure.Permanent("HTTP 401", Some(keyShaped)))
      )
    )
    val r1 = g.call(req("a"))(t => Right(t))
    g.call(req("b"))(t => Right(t))
    g.call(req("c"))(t => Right(t))
    val ds = ledger.lines.map(_.failure)
    assertEquals(ds(0), Some(adapterDetail))
    assertEquals(
      r1,
      Left(LlmFailure.Permanent("HTTP 400", Some(adapterDetail))),
      "same detail returned"
    )
    // No adapter detail: a CLIENT_EXCEPTION detail from the redacted reason.
    assertEquals(
      ds(1),
      Some(
        LlmFailureDetail(
          LlmFailureKind.CLIENT_EXCEPTION,
          None,
          None,
          Some("connection failed (IOException)")
        )
      )
    )
    // A key-shaped message is never written: the line keeps status and type, message None.
    assertEquals(ds(2).map(d => (d.httpStatus, d.message)), Some((Some(401), None)))
    assert(!java.nio.file.Files.readString(ledger.path).contains("sk-ant-"))
    assertEquals(LlmSpendLedgerLine.validateLedger(ledger.lines, config.llm.prices), Vector.empty)
  }

  test("the call cap is checked before every call: a refused call sends nothing") {
    val (g, client, ledger) = guard(Vector(Right("1"), Right("2")), settings(calls = 1))
    assertEquals(g.call(req("a"))(t => Right(t)), Right("1"))
    val r = g.call(req("b"))(t => Right(t))
    assert(r.left.exists(_.isInstanceOf[LlmFailure.RefusedByCap]), r)
    assertEquals(client.requests.size, 1)
    assertEquals(ledger.lines.last.status, LlmCallStatus.REFUSED_BY_CAP)
    assertEquals(ledger.lines.last.costUsd, 0.0)
  }

  test("the dollar cap refuses a call whose worst-case cost could pass it") {
    // Worst case: 30000 input + 1500 output tokens = 0.003 + 0.00075 = 0.00375 dollars.
    val (g, client, _) = guard(Vector(Right("1")), settings(dollars = 0.003))
    assert(g.call(req())(t => Right(t)).left.exists(_.isInstanceOf[LlmFailure.RefusedByCap]))
    assertEquals(client.requests.size, 0)
  }

  test("the run caps are checked after every response: passing a cap stops the run") {
    // The fake reports usage far above the bound, so the ledger passes the dollar cap.
    val (g, client, ledger) =
      guard(Vector(Right("1"), Right("2")), settings(dollars = 0.01), in = 200000L, out = 1000L)
    val r = g.call(req("a"))(t => Right(t))
    assert(r.left.exists(_.isInstanceOf[LlmFailure.RefusedByCap]), r)
    assert(g.stoppedReason.isDefined)
    assert(g.call(req("b"))(t => Right(t)).left.exists(_.isInstanceOf[LlmFailure.RefusedByCap]))
    assertEquals(client.requests.size, 1)
    assert(ledger.cumulativeCostUsd > 0.01)
  }

  test("a query may make at most llm.maxCallsPerQuery calls") {
    val n = config.llm.maxCallsPerQuery
    val (g, client, _) = guard(Vector.fill(n + 1)(Right("x")))
    (1 to n).foreach(_ => assert(g.call(req("same"))(t => Right(t)).isRight))
    assert(g.call(req("same"))(t => Right(t)).left.exists(_.isInstanceOf[LlmFailure.RefusedByCap]))
    assert(g.call(req("other"))(t => Right(t)).isRight)
    assertEquals(client.requests.size, n + 1)
  }

  test("a prompt above llm.maxInputTokensPerCall is refused without a call or a ledger line") {
    val (g, client, ledger) = guard(Vector(Right("x")))
    val big =
      config.llm.maxInputTokensPerCall * config.embedding.estimate.conservativeCharsPerToken + 10
    assert(
      g.call(req(chars = big))(t => Right(t))
        .left
        .exists(_.isInstanceOf[LlmFailure.RefusedByBounds])
    )
    assertEquals((client.requests.size, ledger.lines.size), (0, 0))
  }

  test("output tokens above the configured maximum and temperature outside [0, 1] are refused") {
    val (g, _, _) = guard(Vector(Right("x")))
    assert(
      g.call(req(maxOut = 9000))(t => Right(t))
        .left
        .exists(_.isInstanceOf[LlmFailure.RefusedByBounds])
    )
    assert(
      g.call(req().copy(temperature = Some(1.5)))(t => Right(t))
        .left
        .exists(_.isInstanceOf[LlmFailure.RefusedByBounds])
    )
  }

  test("the throttle spaces requests by ceil(60000 / requestsPerMinute) ms") {
    val time = Clocks.FakeTime()
    val (g, _, _) = guard(Vector.fill(3)(Right("x")), time = time)
    (1 to 3).foreach(i => g.call(req(s"q$i"))(t => Right(t)))
    val interval = (60000L + config.llm.requestsPerMinute - 1) / config.llm.requestsPerMinute
    assertEquals(time.sleeps.toVector, Vector(interval, interval))
  }

  test("count_tokens is recorded at $0 and does not count as a call") {
    val (g, _, ledger) = guard(Vector.empty)
    val n = g.countTokens(req(chars = 400))
    assert(n.isRight)
    val l = ledger.lines.head
    assertEquals((l.operation, l.costUsd, l.cumulativeCalls), (LlmOperation.COUNT_TOKENS, 0.0, 0L))
  }

  test("caps may only be lowered") {
    assert(LlmGuardSettings.from(config, Some(1.5), None).isLeft)
    assert(LlmGuardSettings.from(config, None, Some(1000)).isLeft)
    assertEquals(
      LlmGuardSettings.from(config, Some(0.5), Some(10)).map(_.caps),
      Right(LlmRunCaps(0.5, 10))
    )
  }

  test("a reopened ledger keeps its running sums, and a ledger of another run is refused") {
    val dir = tempDir("llm-ledger")
    val p = dir.resolve("l.jsonl")
    val s = settings()
    val l1 = LlmSpendLedger.open(p, "run-a", s.prices).toOption.get
    val g = GuardedLlm(
      ScriptedLlmClient(Vector(Right("x"))),
      s,
      l1,
      Clocks.fixedInstant,
      () => 0L,
      _ => ()
    )
    g.call(req())(t => Right(t))
    val l2 = LlmSpendLedger.open(p, "run-a", s.prices).toOption.get
    assertEquals(l2.cumulativeCalls, 1L)
    assert(LlmSpendLedger.open(p, "run-b", s.prices).isLeft)
  }

  test("provider selection follows switches.llmProvider and never selects the fake") {
    import scholarchain.core.config.LlmProvider as P
    val anthropic = config.copy(switches = config.switches.copy(llmProvider = P.ANTHROPIC))
    // No key in the environment: the Anthropic adapter refuses to start (never a fallback).
    assert(LlmProviders.create(anthropic, Map.empty).isLeft)
    val fake = config.copy(switches = config.switches.copy(llmProvider = P.FAKE))
    assert(LlmProviders.create(fake, Map.empty).left.exists(_.contains("fake")))
  }
