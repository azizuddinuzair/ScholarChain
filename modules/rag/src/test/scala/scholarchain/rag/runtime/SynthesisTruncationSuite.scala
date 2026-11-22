package scholarchain.rag.runtime

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.runtime.{
  AbstentionReason,
  AnswerResponse,
  LlmCallOutcome,
  LlmCallStatus,
  LlmFailureDetail,
  LlmSpendLedgerLine,
  QueryAuditRecord,
  QueryOperation,
  VerificationStatus
}
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.rag.runtime.answer.AnswerSynthesisAgent
import scholarchain.rag.runtime.llm.*
import scholarchain.rag.runtime.workflow.WorkflowResult

import GraphFixture.*
import WorkflowFixture.*

/** Phase 9 repair 05, items 2a, 2b, and 2e. Against a local JDK HttpServer stub on 127.0.0.1 (never
  * the real API, never a real key), replying `end_turn` or `max_tokens`:
  *
  *   - 2a: every ledger line of a sent request records the provider's stop reason, a
  *     MALFORMED_OUTPUT line the parser's reason redacted (no ID, hash, or 40+ token-character
  *     run), and the audit's `llmCalls` holds one entry per request in send order;
  *   - 2b: a synthesis reply cut off at `max_tokens` is SYNTHESIS_TRUNCATED; its single retry asks
  *     for a shorter draft; a planner reply cut off at `max_tokens` stays INVALID_LLM_OUTPUT;
  *   - 2e: a draft after which no claim is shown abstains with NO_VERIFIED_CLAIMS.
  */
class SynthesisTruncationSuite extends munit.FunSuite:
  private val TestKey = "sk-ant-test-STUBKEY-0123456789"
  private val Model = "claude-haiku-5-5"
  private val env = Map("SCHOLARCHAIN_ANTHROPIC_API_KEY" -> TestKey)

  /** What the stub saw of one request: the stage (by its system text) and the user message. */
  final case class Seen(stage: String, user: String)

  /** A stub whose reply is computed from the request it received (stage, user message, count). */
  final class Stub(respond: (Seen, Int) => String):
    val requests = AtomicInteger(0)
    val seen = mutable.ArrayBuffer.empty[Seen]
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (ex: HttpExchange) =>
        val n = requests.incrementAndGet()
        val j = ujson.read(String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8))
        val stage = if j("system").str.contains("answer writer") then "synthesis" else "planner"
        val s = Seen(stage, j("messages")(0)("content").str)
        seen.synchronized(seen += s)
        val bytes = respond(s, n).getBytes(StandardCharsets.UTF_8)
        ex.sendResponseHeaders(200, bytes.length.toLong)
        ex.getResponseBody.write(bytes)
        ex.close()
    )
    server.start()
    def base: String = s"http://127.0.0.1:${server.getAddress.getPort}"
    def stop(): Unit = server.stop(0)

  private def withStub(respond: (Seen, Int) => String)(body: Stub => Unit): Unit =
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

  /** An Anthropic Messages reply with `text` and `stop`. */
  private def reply(text: String, stop: String, out: Int = 200): String =
    ujson.write(
      ujson.Obj(
        "model" -> Model,
        "content" -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> text)),
        "stop_reason" -> stop,
        "usage" -> ujson.Obj("input_tokens" -> 1000, "output_tokens" -> out)
      )
    )

  private val EndTurn = "end_turn"
  private val MaxTokens = LlmCallOutcome.MaxTokens

  /** The PATH item of the synthesis user message. */
  private def pathItem(user: String): ujson.Obj =
    blockLines(user, "graph_evidence").find(_("evidenceType").str == "PATH").get

  /** A valid draft: one verified PATH claim citing the bundle's PATH item. */
  private def validDraft(user: String): String =
    val p = pathItem(user)
    val eid = p("evidenceId").str
    val f = p("fields")
    draftJson(
      Seq(
        claimJson(
          s"The shortest path in window $All is " +
            f("pathResearcherIds").str.split(";").mkString(" -> ") +
            s" with ${f("hopCount").str} hops.",
          "PATH",
          Seq(eid),
          Seq(
            ("pathResearcherIds", f("pathResearcherIds").str, eid),
            ("hopCount", f("hopCount").str, eid),
            ("windowId", All, eid)
          )
        )
      )
    )

  /** A draft cut off inside its claims: the valid draft's first 70 percent (incomplete JSON). */
  private def truncatedDraft(user: String): String =
    val d = validDraft(user)
    d.take(d.length * 7 / 10)

  private def synthesisRequest(id: String) =
    request(id, Vector(QueryOperation.SHORTEST_PATH), Vector("Ada Lovelace", "Alan Turing"))

  private def planningQuestion(id: String) =
    request(id, windowId = None, question = Some("How is Ada Lovelace connected to Alan Turing?"))

  /** The query's ledger lines, checked as one ledger and re-read from the file. */
  private def ledgerOf(s: Setup, queryId: String): Vector[LlmSpendLedgerLine] =
    val all = s.llm.get.ledger.lines
    assertEquals(
      LlmSpendLedgerLine.validateLedger(all, GraphFixture.config.llm.prices),
      Vector.empty
    )
    assertEquals(LlmSpendLedger.read(s.llm.get.ledger.path).fold(e => fail(e), identity), all)
    all.foreach(l => assertEquals(l.schemaVersion, SchemaVersions.LlmSpendLedger))
    all.filter(_.queryId.contains(queryId))

  /** The audit validates, encodes, was written and read back, and its `llmCalls` mirror the ledger
    * lines of the query in order.
    */
  private def checkAudit(s: Setup, res: WorkflowResult, lines: Vector[LlmSpendLedgerLine]): Unit =
    val a = res.audit
    assertEquals(a.schemaVersion, "query-audit-v4")
    assertEquals(QueryAuditRecord.validate(a), Vector.empty)
    assert(Wire.encode(a).isRight)
    assert(res.auditWrite.complete)
    assertEquals(s.audit.queryAudit.readQuery(a.queryId).toOption.flatten.map(_.audit), Some(a))
    assertEquals(
      a.llmCalls,
      lines.map(l => LlmCallOutcome(l.stage, l.status, l.stopReason, l.rejectionReason))
    )
    assertEquals(AnswerResponse.validate(res.response), Vector.empty)

  // ---- 2a ---------------------------------------------------------------------------------------

  test("2a: an end_turn reply records stopReason end_turn on the ledger line and in llmCalls") {
    withStub((seen, _) => reply(validDraft(seen.user), EndTurn)) { stub =>
      val s = setup(Some(client(stub)), label = "tr-endturn")
      val res = s.workflow.answer(synthesisRequest("qry-tr-ok")).fold(e => fail(e), identity)
      assert(!res.response.abstained, res.response.abstentionReasons)
      val lines = ledgerOf(s, "qry-tr-ok")
      assertEquals(
        lines.map(l => (l.stage, l.status, l.stopReason, l.rejectionReason)),
        Vector(("synthesis", LlmCallStatus.SUCCEEDED, Some(EndTurn), None))
      )
      assertEquals(
        res.audit.llmCalls,
        Vector(LlmCallOutcome("synthesis", LlmCallStatus.SUCCEEDED, Some(EndTurn), None))
      )
      checkAudit(s, res, lines)
    }
  }

  test("2a: a rejection reason holding full IDs and hashes is redacted, so the line is written") {
    // A complete reply whose evidence ID is a 64-character non-hex value: the parser's message
    // repeats it ('sc:evidence:zzz...'), which is a 40+ token-character run.
    val badId = "sc:evidence:" + ("z" * 64)
    withStub { (seen, _) =>
      val d = validDraft(seen.user).replace(pathItem(seen.user)("evidenceId").str, badId)
      reply(d, EndTurn)
    } { stub =>
      val s = setup(Some(client(stub)), label = "tr-redact")
      val res = s.workflow.answer(synthesisRequest("qry-tr-red")).fold(e => fail(e), identity)
      // The ledger line was written (not a provider error): the output was invalid twice.
      assertEquals(res.response.abstentionReasons, Vector(AbstentionReason.INVALID_LLM_OUTPUT))
      val lines = ledgerOf(s, "qry-tr-red")
      assertEquals(lines.map(_.status), Vector.fill(2)(LlmCallStatus.MALFORMED_OUTPUT))
      assertEquals(lines.map(_.stopReason), Vector.fill(2)(Some(EndTurn)))
      lines.flatMap(_.rejectionReason).foreach { r =>
        assert(!r.contains("zzzzzzzzzz") && !r.contains(Ada), r)
        assert(!LlmFailureDetail.looksSecret(r), r)
        assert(r.length <= LlmCallOutcome.MaxRejectionReasonChars && !r.contains("\n"), r)
        assert(r.startsWith("answer-draft-v1:"), r)
      }
      assertEquals(lines.count(_.rejectionReason.isDefined), 2)
      checkAudit(s, res, lines)
    }
  }

  test("2a: redaction removes IDs, hashes, long runs, quoted values, copies, and line breaks") {
    val user = "<graph_evidence>\n{\"title\":\"A copied stretch of the request text here\"}"
    val raw =
      s"answer-draft-v1: claims[0].evidenceIds: '${"sc:evidence:" + ("a" * 64)}' is not a " +
        s"well-formed evidence ID;\nsubject $Ada; hash sha256:${"b" * 64}; blob ${"Q" * 45}; " +
        "copied: A copied stretch of the request text here; " + ("tail " * 80)
    val r = HttpSafety.rejectionReason(raw, Seq(user))
    assertEquals(
      LlmCallOutcome.validate(
        LlmCallOutcome("synthesis", LlmCallStatus.MALFORMED_OUTPUT, Some(MaxTokens), Some(r))
      ),
      Vector.empty
    )
    Vector("aaaaaaaaaa", Ada, "bbbbbbbbbb", "QQQQQQQQQQ", "copied stretch of the request", "\n")
      .foreach(x => assert(!r.contains(x), s"'$x' in: $r"))
    assert(r.startsWith("answer-draft-v1: claims[0].evidenceIds: '[value]' is not"), r)
    assert(r.contains("[id]") && r.contains("[masked]") && r.contains("[request text]"), r)
    assert(r.length <= LlmCallOutcome.MaxRejectionReasonChars, r.length.toString)
    // Nothing safe left: a fixed reason (never blank, never key-shaped).
    assertEquals(HttpSafety.rejectionReason("   \n ", Nil), HttpSafety.WithheldRejectionReason)
    assertEquals(HttpSafety.stopReason(Some("Bad Reason!")), None)
    assertEquals(HttpSafety.stopReason(Some(MaxTokens)), Some(MaxTokens))
  }

  // ---- 2b ---------------------------------------------------------------------------------------

  test("2b: max_tokens twice -> SYNTHESIS_TRUNCATED; the one retry asks for a shorter draft") {
    withStub((seen, _) => reply(truncatedDraft(seen.user), MaxTokens, 8000)) { stub =>
      val s = setup(Some(client(stub)), label = "tr-trunc")
      val res = s.workflow.answer(synthesisRequest("qry-tr-tr")).fold(e => fail(e), identity)
      val r = res.response
      assert(r.abstained)
      assertEquals(r.abstentionReasons, Vector(AbstentionReason.SYNTHESIS_TRUNCATED))
      assertEquals(r.verifiedClaims ++ r.labelledClaims, Vector.empty)
      assert(r.uncertaintyNotes.exists(_.contains("cut off at its output token limit")), r)
      // Exactly the existing retry budget: two requests, the second asks for a shorter draft.
      assertEquals(stub.requests.get, 2)
      assertEquals(stub.seen.map(_.stage).toVector, Vector("synthesis", "synthesis"))
      assert(!stub.seen(0).user.contains(AnswerSynthesisAgent.ShorterDraftSentence))
      assert(stub.seen(1).user.endsWith(AnswerSynthesisAgent.ShorterDraftSentence))
      assert(!stub.seen(1).user.contains("did not satisfy the"), "not the schema sentence")
      val lines = ledgerOf(s, "qry-tr-tr")
      assertEquals(
        lines.map(l => (l.status, l.stopReason, l.outputTokens)),
        Vector.fill(2)((LlmCallStatus.MALFORMED_OUTPUT, Some(MaxTokens), 8000L))
      )
      assert(lines.forall(_.rejectionReason.exists(_.startsWith("answer-draft-v1:"))), lines)
      assertEquals(res.audit.abstentionReasons, Vector(AbstentionReason.SYNTHESIS_TRUNCATED))
      assertEquals(res.audit.llmCalls.map(_.stopReason), Vector.fill(2)(Some(MaxTokens)))
      checkAudit(s, res, lines)
    }
  }

  test("2b: max_tokens then a valid end_turn draft -> the shorter retry is answered") {
    withStub { (seen, n) =>
      if n == 1 then reply(truncatedDraft(seen.user), MaxTokens, 8000)
      else reply(validDraft(seen.user), EndTurn)
    } { stub =>
      val s = setup(Some(client(stub)), label = "tr-retry-ok")
      val res = s.workflow.answer(synthesisRequest("qry-tr-ro")).fold(e => fail(e), identity)
      assert(!res.response.abstained, res.response.abstentionReasons)
      assertEquals(res.response.verifiedClaims.size, 1)
      assert(stub.seen(1).user.endsWith(AnswerSynthesisAgent.ShorterDraftSentence))
      val lines = ledgerOf(s, "qry-tr-ro")
      assertEquals(
        lines.map(l => (l.status, l.stopReason, l.rejectionReason.isDefined)),
        Vector(
          (LlmCallStatus.MALFORMED_OUTPUT, Some(MaxTokens), true),
          (LlmCallStatus.SUCCEEDED, Some(EndTurn), false)
        )
      )
      checkAudit(s, res, lines)
    }
  }

  test("2b: max_tokens then invalid end_turn output -> INVALID_LLM_OUTPUT (last failure)") {
    withStub { (seen, n) =>
      if n == 1 then reply(truncatedDraft(seen.user), MaxTokens, 8000)
      else reply("I cannot produce JSON today.", EndTurn)
    } { stub =>
      val s = setup(Some(client(stub)), label = "tr-retry-bad")
      val res = s.workflow.answer(synthesisRequest("qry-tr-rb")).fold(e => fail(e), identity)
      assertEquals(res.response.abstentionReasons, Vector(AbstentionReason.INVALID_LLM_OUTPUT))
      assertEquals(stub.requests.get, 2)
      assert(stub.seen(1).user.endsWith(AnswerSynthesisAgent.ShorterDraftSentence))
      checkAudit(s, res, ledgerOf(s, "qry-tr-rb"))
    }
  }

  test("2b: a planner reply cut off at max_tokens stays INVALID_LLM_OUTPUT (core rule)") {
    withStub((_, _) => reply("{\"schemaVersion\": \"plan-proposal-v2\", \"oper", MaxTokens, 1500)) {
      stub =>
        val s = setup(Some(client(stub)), label = "tr-planner")
        val res = s.workflow.answer(planningQuestion("qry-tr-pl")).fold(e => fail(e), identity)
        assertEquals(res.response.abstentionReasons, Vector(AbstentionReason.INVALID_LLM_OUTPUT))
        assert(!res.audit.isPlanned)
        assertEquals(stub.requests.get, 2)
        val lines = ledgerOf(s, "qry-tr-pl")
        assertEquals(
          lines.map(l => (l.stage, l.status, l.stopReason)),
          Vector.fill(2)(("planner", LlmCallStatus.MALFORMED_OUTPUT, Some(MaxTokens)))
        )
        assert(lines.forall(_.rejectionReason.isDefined), lines)
        checkAudit(s, res, lines)
    }
  }

  // ---- 2e ---------------------------------------------------------------------------------------

  test("2e: a draft whose every claim is removed abstains with NO_VERIFIED_CLAIMS") {
    withStub { (seen, _) =>
      val eid = pathItem(seen.user)("evidenceId").str
      reply(
        draftJson(
          Seq(claimJson(s"Researcher $Lonely has 42 coauthors.", "METRIC", Seq(eid), Seq()))
        ),
        EndTurn
      )
    } { stub =>
      val s = setup(Some(client(stub)), label = "tr-none")
      val res = s.workflow.answer(synthesisRequest("qry-tr-nv")).fold(e => fail(e), identity)
      val r = res.response
      assert(r.abstained)
      assertEquals(r.abstentionReasons, Vector(AbstentionReason.NO_VERIFIED_CLAIMS))
      assertEquals(r.answerText, "")
      assertEquals(r.verifiedClaims ++ r.labelledClaims, Vector.empty)
      // The removed claim stays listed.
      assertEquals(r.removedClaims.map(_.status), Vector(VerificationStatus.UNSUPPORTED))
      assertEquals(res.audit.abstentionReasons, Vector(AbstentionReason.NO_VERIFIED_CLAIMS))
      assert(res.audit.abstained)
      checkAudit(s, res, ledgerOf(s, "qry-tr-nv"))
    }
  }

  test("2e: a draft with zero claims abstains with NO_VERIFIED_CLAIMS, not an empty answer") {
    withStub((_, _) => reply(draftJson(Seq.empty), EndTurn)) { stub =>
      val s = setup(Some(client(stub)), label = "tr-zero")
      val res = s.workflow.answer(synthesisRequest("qry-tr-z")).fold(e => fail(e), identity)
      val r = res.response
      assert(r.abstained)
      assertEquals(r.abstentionReasons, Vector(AbstentionReason.NO_VERIFIED_CLAIMS))
      assertEquals((r.answerText, r.removedClaims), ("", Vector.empty))
      assert(r.uncertaintyNotes.exists(_.contains("returned no claim")), r.uncertaintyNotes)
      checkAudit(s, res, ledgerOf(s, "qry-tr-z"))
    }
  }

  test("2e: an answer with a shown claim does not carry NO_VERIFIED_CLAIMS") {
    val res = setup(label = "tr-dry").workflow
      .answer(synthesisRequest("qry-tr-dry"))
      .fold(e => fail(e), identity)
    assert((res.response.verifiedClaims ++ res.response.labelledClaims).nonEmpty)
    assert(!res.response.abstentionReasons.contains(AbstentionReason.NO_VERIFIED_CLAIMS))
  }
