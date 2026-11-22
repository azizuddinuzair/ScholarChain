package scholarchain.rag.runtime

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.runtime.{
  AbstentionReason,
  LlmCallStatus,
  LlmFailureDetail,
  LlmFailureKind,
  LlmSpendLedgerLine,
  QueryAuditRecord,
  QueryOperation
}
import scholarchain.core.wire.Wire
import scholarchain.rag.runtime.llm.*
import scholarchain.rag.runtime.workflow.QueryRunner

import WorkflowFixture.*

/** Phase 9 repair 04: provider failures keep their reason. Against a local JDK HttpServer stub on
  * 127.0.0.1 (never the real API, never a real key): a 4xx, a 5xx, and a 200 with an unparseable
  * body each produce a ledger `failure` detail, the LLM_PROVIDER_ERROR reason code (never
  * INVALID_LLM_OUTPUT), a note that claims no retry, the audit's `llmFailures`, and a run-log stop
  * line with the status, error type, and redacted message. A response echoing a key-shaped string,
  * a header value, or the request text is never stored as given.
  */
class ProviderFailureSuite extends munit.FunSuite:
  private val TestKey = "sk-ant-test-STUBKEY-0123456789"
  private val Model = "claude-haiku-5-5"
  private val env = Map("SCHOLARCHAIN_ANTHROPIC_API_KEY" -> TestKey)

  /** A stub whose reply is computed from the request body it received. */
  final class Stub(respond: String => (Int, String)):
    val requests = AtomicInteger(0)
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (ex: HttpExchange) =>
        requests.incrementAndGet()
        val body = String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        val (status, out) = respond(body)
        val bytes = out.getBytes(StandardCharsets.UTF_8)
        ex.sendResponseHeaders(status, if bytes.isEmpty then -1 else bytes.length.toLong)
        if bytes.nonEmpty then ex.getResponseBody.write(bytes)
        ex.close()
    )
    server.start()
    def base: String = s"http://127.0.0.1:${server.getAddress.getPort}"
    def stop(): Unit = server.stop(0)

  private def withStub(respond: String => (Int, String))(body: Stub => Unit): Unit =
    val s = Stub(respond)
    try body(s)
    finally s.stop()

  private def configFor(base: String): ScholarChainConfig =
    val c = GraphFixture.config
    c.copy(
      application = c.application.copy(environment = "local"),
      llm = c.llm.copy(
        model = Some(Model),
        messagesEndpoint = s"$base/v1/messages",
        countTokensEndpoint = s"$base/v1/messages/count_tokens",
        requestTimeoutMs = 2000
      )
    )

  private def client(s: Stub): AnthropicClient =
    AnthropicClient.create(configFor(s.base), env).fold(e => fail(e), identity)

  private def errorBody(errorType: String, message: String): String =
    ujson.write(
      ujson.Obj(
        "type" -> "error",
        "error" -> ujson.Obj("type" -> errorType, "message" -> message)
      )
    )

  private val Http400 = (400, errorBody("invalid_request_error", "max_tokens: value too large"))
  private val Http500 = (500, errorBody("api_error", "Internal server error"))
  private val Unparseable = (200, "this is not json <html>")

  private val req = LlmRequest(
    "planner",
    Some("q1"),
    "SYSTEM TEXT",
    Vector(LlmMessage(LlmRole.USER, "<question_data>\n\"hi\"\n</question_data>")),
    1500,
    Some(0.0)
  )

  private def detailOf(f: LlmFailure): Option[LlmFailureDetail] = f match
    case LlmFailure.Transient(_, d) => d
    case LlmFailure.Permanent(_, d) => d
    case _                          => None

  private def planningQuestion(id: String) =
    request(id, windowId = None, question = Some("Who bridges communities?"))

  private def synthesisRequest(id: String) =
    request(id, Vector(QueryOperation.SHORTEST_PATH), Vector("Ada Lovelace", "Alan Turing"))

  // ---- adapter ----------------------------------------------------------------------------------

  test("adapter: a 4xx is a Permanent HTTP_ERROR_STATUS with status, error type, and message") {
    withStub(_ => Http400) { s =>
      val f = client(s).send(req).left.toOption.get
      assert(f.isInstanceOf[LlmFailure.Permanent], f)
      assertEquals(
        detailOf(f),
        Some(
          LlmFailureDetail(
            LlmFailureKind.HTTP_ERROR_STATUS,
            Some(400),
            Some("invalid_request_error"),
            Some("max_tokens: value too large")
          )
        )
      )
      assertEquals(LlmFailureDetail.validate(detailOf(f).get), Vector.empty)
      assert(f.message.contains("HTTP 400 invalid_request_error"), f.message)
    }
  }

  test("adapter: a 5xx is a Transient HTTP_ERROR_STATUS with status and error type") {
    withStub(_ => Http500) { s =>
      val f = client(s).send(req).left.toOption.get
      assert(f.isInstanceOf[LlmFailure.Transient], f)
      val d = detailOf(f).get
      assertEquals(
        (d.kind, d.httpStatus, d.providerErrorType, d.message),
        (
          LlmFailureKind.HTTP_ERROR_STATUS,
          Some(500),
          Some("api_error"),
          Some("Internal server error")
        )
      )
    }
  }

  test("adapter: a 200 with an unparseable body is a Permanent MALFORMED_RESPONSE with HTTP 200") {
    withStub(_ => Unparseable) { s =>
      val f = client(s).send(req).left.toOption.get
      assert(f.isInstanceOf[LlmFailure.Permanent], f)
      val d = detailOf(f).get
      assertEquals(
        (d.kind, d.httpStatus, d.providerErrorType),
        (LlmFailureKind.MALFORMED_RESPONSE, Some(200), None)
      )
      assertEquals(d.message, Some("not a JSON object"))
      assert(!d.message.get.contains("<html>"), "the response text is never stored")
      assertEquals(LlmFailureDetail.validate(d), Vector.empty)
    }
  }

  test("adapter: a connection failure is a Transient CONNECTION_FAILED with no status") {
    val s = Stub(_ => Http400)
    val c = client(s)
    s.stop()
    val f = c.send(req).left.toOption.get
    assert(f.isInstanceOf[LlmFailure.Transient], f)
    val d = detailOf(f).get
    assertEquals((d.kind, d.httpStatus), (LlmFailureKind.CONNECTION_FAILED, None))
    assertEquals(LlmFailureDetail.validate(d), Vector.empty)
  }

  test("redaction: an echoed key, key-shaped token, header value, or request text is not stored") {
    val Token = "sk-ant-api03-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123"
    val longReq =
      req.copy(system = "SYSTEM TEXT: the planner prompt body that must never be stored")
    withStub { body =>
      val sys = ujson.read(body)("system").str
      (
        401,
        errorBody(
          "authentication_error",
          s"invalid x-api-key $TestKey; also $Token; version 2023-06-01; you sent: $sys; " +
            s"body ${body.take(60)}"
        )
      )
    } { s =>
      val f = client(s).send(longReq).left.toOption.get
      val d = detailOf(f).get
      val m = d.message.getOrElse("")
      assertEquals((d.kind, d.httpStatus), (LlmFailureKind.HTTP_ERROR_STATUS, Some(401)))
      Vector(TestKey, "sk-ant-", "STUBKEY", "2023-06-01", "planner prompt body", "\"model\"")
        .foreach(x => assert(!m.contains(x), s"stored message contains '$x': $m"))
      Vector(TestKey, "sk-ant-", "planner prompt body")
        .foreach(x => assert(!f.message.contains(x), s"reason contains '$x': ${f.message}"))
      assert(m.contains("[redacted]") && m.contains("[request text]"), m)
      assert(!LlmFailureDetail.looksSecret(m), m)
      assert(m.length <= LlmFailureDetail.MaxMessageChars)
      assertEquals(LlmFailureDetail.validate(d), Vector.empty)
    }
  }

  test("redaction: a long message is cut to the bound and control characters are removed") {
    val raw = "line one\u0000\nline two​ " + ("word " * 200)
    val m = HttpSafety.failureMessage(raw, None, Nil, Nil).get
    assert(m.length <= LlmFailureDetail.MaxMessageChars, m.length.toString)
    assert(!m.exists(ch => ch.isControl || Character.getType(ch) == Character.FORMAT), m)
    assert(m.startsWith("line one line two"), m)
    // Something that still looks like a key after masking is dropped, not stored.
    assertEquals(HttpSafety.failureMessage("   ", None, Nil, Nil), None)
  }

  // ---- ledger, reason code, notes, audit, run log -----------------------------------------------

  private def assertProviderAudit(
      s: Setup,
      res: scholarchain.rag.runtime.workflow.WorkflowResult,
      stage: String,
      status: LlmCallStatus,
      kind: LlmFailureKind,
      httpStatus: Int,
      errorType: Option[String]
  ): Unit =
    val r = res.response
    assert(r.abstained)
    assert(r.abstentionReasons.contains(AbstentionReason.LLM_PROVIDER_ERROR), r.abstentionReasons)
    assert(!r.abstentionReasons.contains(AbstentionReason.INVALID_LLM_OUTPUT), r.abstentionReasons)
    // The note names the status and error type and claims no retry that did not happen.
    val note =
      r.uncertaintyNotes
        .find(_.contains("failed at the LLM provider"))
        .getOrElse(fail(r.uncertaintyNotes.toString))
    assert(note.contains(s"HTTP $httpStatus") && note.contains(status.toString), note)
    errorType.foreach(t => assert(note.contains(t), note))
    assert(note.contains("was not retried"), note)
    assert(!r.uncertaintyNotes.exists(_.contains("after the allowed retry")), r.uncertaintyNotes)
    // The ledger line carries the detail.
    val lines = s.llm.get.ledger.lines.filter(_.queryId.contains(r.queryId))
    val failed = lines.filter(l => LlmCallStatus.Failures.contains(l.status))
    assertEquals(failed.map(l => (l.stage, l.status)), Vector((stage, status)))
    val d = failed.head.failure.getOrElse(fail("ledger failure detail is missing"))
    assertEquals((d.kind, d.httpStatus, d.providerErrorType), (kind, Some(httpStatus), errorType))
    assertEquals(
      LlmSpendLedgerLine.validateLedger(s.llm.get.ledger.lines, GraphFixture.config.llm.prices),
      Vector.empty
    )
    // The ledger file decodes back to the same detail (llm-spend-ledger-v2).
    val reread = LlmSpendLedger.read(s.llm.get.ledger.path).fold(e => fail(e), identity)
    assertEquals(reread.filter(_.queryId.contains(r.queryId)).flatMap(_.failure), Vector(d))
    // The audit records the same detail, validates, and was written and read back.
    val a = res.audit
    assertEquals(a.llmFailures.map(f => (f.stage, f.status, f.detail)), Vector((stage, status, d)))
    assertEquals(QueryAuditRecord.validate(a), Vector.empty)
    assert(res.auditWrite.complete)
    assertEquals(s.audit.queryAudit.readQuery(r.queryId).toOption.flatten.map(_.audit), Some(a))
    assert(Wire.encode(a).isRight)

  test("workflow: a planner 4xx -> LLM_PROVIDER_ERROR, ledger failure, audit llmFailures") {
    withStub(_ => Http400) { stub =>
      val s = setup(Some(client(stub)), label = "pf-plan-400")
      val res = s.workflow.answer(planningQuestion("qry-p400")).fold(e => fail(e), identity)
      assertEquals(res.response.abstentionReasons, Vector(AbstentionReason.LLM_PROVIDER_ERROR))
      assert(!res.audit.isPlanned)
      assertEquals(stub.requests.get, 1, "a provider error is not retried")
      assertProviderAudit(
        s,
        res,
        "planner",
        LlmCallStatus.PERMANENT_FAILURE,
        LlmFailureKind.HTTP_ERROR_STATUS,
        400,
        Some("invalid_request_error")
      )
    }
  }

  test("workflow: a planner 5xx -> LLM_PROVIDER_ERROR with a TRANSIENT_FAILURE line, no retry") {
    withStub(_ => Http500) { stub =>
      val s = setup(Some(client(stub)), label = "pf-plan-500")
      val res = s.workflow.answer(planningQuestion("qry-p500")).fold(e => fail(e), identity)
      assertEquals(stub.requests.get, 1)
      assertProviderAudit(
        s,
        res,
        "planner",
        LlmCallStatus.TRANSIENT_FAILURE,
        LlmFailureKind.HTTP_ERROR_STATUS,
        500,
        Some("api_error")
      )
      // The stop rule is unchanged: a transient failure does not stop the run.
      assertEquals(QueryRunner.llmStop(s.llm.get)(), None)
    }
  }

  test(
    "workflow: a planner 200 with an unparseable body -> LLM_PROVIDER_ERROR, MALFORMED_RESPONSE"
  ) {
    withStub(_ => Unparseable) { stub =>
      val s = setup(Some(client(stub)), label = "pf-plan-200")
      val res = s.workflow.answer(planningQuestion("qry-p200")).fold(e => fail(e), identity)
      assertEquals(stub.requests.get, 1)
      assertProviderAudit(
        s,
        res,
        "planner",
        LlmCallStatus.PERMANENT_FAILURE,
        LlmFailureKind.MALFORMED_RESPONSE,
        200,
        None
      )
    }
  }

  test("workflow: a synthesis 4xx, 5xx, or unparseable 200 -> planned audit with llmFailures") {
    val cases = Vector(
      (
        "pf-syn-400",
        Http400,
        LlmCallStatus.PERMANENT_FAILURE,
        LlmFailureKind.HTTP_ERROR_STATUS,
        400,
        Some("invalid_request_error")
      ),
      (
        "pf-syn-500",
        Http500,
        LlmCallStatus.TRANSIENT_FAILURE,
        LlmFailureKind.HTTP_ERROR_STATUS,
        500,
        Some("api_error")
      ),
      (
        "pf-syn-200",
        Unparseable,
        LlmCallStatus.PERMANENT_FAILURE,
        LlmFailureKind.MALFORMED_RESPONSE,
        200,
        None
      )
    )
    cases.foreach { (label, reply, status, kind, code, errorType) =>
      withStub(_ => reply) { stub =>
        val s = setup(Some(client(stub)), label = label)
        val res = s.workflow.answer(synthesisRequest(s"qry-$label")).fold(e => fail(e), identity)
        assert(res.audit.isPlanned, label)
        assertEquals(stub.requests.get, 1, s"$label: a provider error is not retried")
        assertEquals(res.response.verifiedClaims ++ res.response.labelledClaims, Vector.empty)
        assertProviderAudit(s, res, "synthesis", status, kind, code, errorType)
      }
    }
  }

  test("run log: the stop line and the query line name the status, error type, and message") {
    withStub(_ => Http400) { stub =>
      val s = setup(Some(client(stub)), label = "pf-runner")
      val logs = scala.collection.mutable.ArrayBuffer.empty[String]
      val out = tempDir("pf-runner").resolve("run=pf")
      val summary = QueryRunner
        .run(
          s.workflow,
          Vector(planningQuestion("qry-r1"), planningQuestion("qry-r2")),
          out,
          QueryRunner.llmStop(s.llm.get),
          logs += _
        )
        .fold(e => fail(e), identity)
      assertEquals(summary.queries, 2)
      assertEquals(Files.readAllLines(out.resolve("answers.jsonl")).size, 1, "stopped after one")
      val stopLine = summary.stoppedReason.getOrElse(fail("the run did not stop"))
      Vector(
        "query qry-r1",
        "stage planner",
        "PERMANENT_FAILURE",
        "HTTP_ERROR_STATUS",
        "HTTP 400",
        "type invalid_request_error",
        "message: max_tokens: value too large"
      ).foreach(x => assert(stopLine.contains(x), s"'$x' missing from: $stopLine"))
      val q = logs.find(_.startsWith("qry-r1:")).getOrElse(fail(logs.toString))
      assert(q.contains("reasons=LLM_PROVIDER_ERROR"), q)
      assert(
        q.contains("llmFailure=[stage planner, PERMANENT_FAILURE, HTTP_ERROR_STATUS, HTTP 400"),
        q
      )
      val summaryFile = Files.readString(out.resolve("run-summary.json"))
      assert(summaryFile.contains("invalid_request_error"), summaryFile)
      assert(!summaryFile.contains(TestKey))
    }
  }

  test("redaction end to end: an echoing provider leaves no key or request text in any record") {
    val echoed = java.util.concurrent.atomic.AtomicReference[String]("")
    withStub { body =>
      val j = ujson.read(body)
      // A stretch of the system prompt and of the user message (the question data block).
      val snippet = j("system").str.take(120) + " | " + j("messages")(0)("content").str.take(60)
      echoed.set(snippet)
      (400, errorBody("invalid_request_error", s"key $TestKey rejected; prompt was: $snippet"))
    } { stub =>
      val s = setup(Some(client(stub)), label = "pf-echo")
      val res = s.workflow.answer(planningQuestion("qry-echo")).fold(e => fail(e), identity)
      val ledgerText = Files.readString(s.llm.get.ledger.path)
      val auditText = Wire.encode(res.audit).fold(e => fail(e.toString), identity)
      val stop = QueryRunner.llmStop(s.llm.get)().getOrElse(fail("no stop"))
      val pieces = echoed.get.split(" \\| ").toVector.map(_.take(24)).filter(_.length >= 16)
      assertEquals(pieces.size, 2, echoed.get)
      Vector(ledgerText, auditText, stop, res.response.uncertaintyNotes.mkString("\n")).foreach {
        t =>
          assert(!t.contains(TestKey) && !t.contains("STUBKEY"), t)
          pieces.foreach(p => assert(!t.contains(p), s"'$p' stored in: $t"))
          assert(!t.contains("Who bridges communities"), t)
      }
      assert(ledgerText.contains("[redacted]") && ledgerText.contains("[request text]"), ledgerText)
      assertEquals(QueryAuditRecord.validate(res.audit), Vector.empty)
    }
  }
