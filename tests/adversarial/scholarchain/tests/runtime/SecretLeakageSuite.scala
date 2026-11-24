package scholarchain.tests.runtime

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scholarchain.core.api.{ApiPaths, QueryAnswer}
import scholarchain.core.config.LlmProvider
import scholarchain.core.runtime.AbstentionReason
import scholarchain.core.wire.Wire
import scholarchain.rag.runtime.llm.{AnthropicClient, LlmFailure, LlmMessage, LlmRequest, LlmRole}

/** Phase 11 step 1, item 3: secret leakage. The API bearer token, a provider API key, and
  * Authorization header values never appear in logs, response bodies (errors included), explain
  * records, evidence views, metrics, the audit store, or the LLM spend ledger.
  */
class SecretLeakageSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(180, "s")

  /** A provider-key-shaped value used only in this suite (never a real key). */
  val FakeKey: String = "sk-ant-api03-P11FakeKeyDoNotUse" + "x" * 40
  val WrongToken: String = "p11-wrong-token-" + "q" * 30

  private def surfaces(h: RtHarness, bodies: Seq[String]): Map[String, String] =
    Map(
      "logs" -> h.logs,
      "bodies" -> bodies.mkString("\n"),
      "metrics" -> h.getQuery("/metrics").body,
      "graph metrics" -> h.getGraph("/metrics").body,
      "audit store" -> h.filesText(h.auditRoot),
      "llm ledger" -> h.filesText(h.llmDir)
    )

  private def assertAbsent(where: Map[String, String], secrets: Seq[String]): Unit =
    for
      (name, text) <- where
      s <- secrets
    do assert(!text.contains(s), s"'${s.take(12)}...' appears in $name")

  test("the API token and wrong tokens never appear in logs, bodies, explain, or metrics") {
    RtHarness.using(RtHarness()) { h =>
      val bodies = Vector.newBuilder[String]
      def keep(r: HttpResult): HttpResult =
        bodies += r.body
        r.headers.foreach((k, v) => bodies += s"$k: $v")
        r
      val ok = keep(h.postQuery(Bodies.path(question = s"Is my token ${h.Token} valid?")))
      assertEquals(ok.status, 200, ok.body)
      val a = Wire.decode[QueryAnswer](ok.body).toOption.get
      keep(h.getQuery(a.links.explain))
      keep(h.getQuery(a.links.evidence))
      a.answer.verifiedClaims
        .flatMap(_.evidenceIds)
        .foreach(id => keep(h.getGraph(s"${ApiPaths.evidence(id)}?queryId=${a.queryId}")))
      // Wrong, malformed, and key-shaped credentials, on both services.
      val wrong = Seq(
        s"Bearer $WrongToken",
        s"Bearer $FakeKey",
        s"Basic ${h.Token}",
        s"Bearer ${h.Token}x",
        s"Bearer ${h.Token.dropRight(1)}",
        s"Token ${h.Token}"
      )
      wrong.foreach { auth =>
        val r = keep(
          TestHttp.send(h.queryPort, "GET", "/v1/jobs/job-1", None, Seq("Authorization" -> auth))
        )
        assertEquals(r.status, 401, auth.take(8))
        keep(
          TestHttp.send(
            h.graphPort,
            "GET",
            ApiPaths.node(RtGraph.Ada),
            None,
            Seq(
              "Authorization" -> auth
            )
          )
        )
      }
      // A key-shaped value in other headers and in a malformed body.
      keep(h.postQuery(s"""{"question": "$FakeKey""", "X-Api-Key" -> FakeKey))
      keep(h.postQuery(s"""{"question": "q", "apiKey": "$FakeKey"}"""))
      val all = bodies.result()
      assertAbsent(surfaces(h, all), Seq(h.Token, WrongToken, FakeKey, "sk-ant-api03"))
      // The answer still echoes the question nowhere outside the answer record.
      assert(!h.logs.contains("Is my token"), "a question reached the logs")
    }
  }

  test("a provider failure whose reason carries a key never leaks it (fake adapter)") {
    // The reason violates the adapter contract on purpose: the guard and the services are the
    // backstop that must keep the key out of every record and response.
    val raw =
      s"401 from upstream; x-api-key: $FakeKey; Authorization: Bearer $FakeKey; key=$FakeKey"
    RtHarness.using(RtHarness(llmReply = Some(_ => Left(LlmFailure.Transient(raw))))) { h =>
      val r = h.postQuery(Bodies.path())
      assertEquals(r.status, 200, r.body)
      val a = Wire.decode[QueryAnswer](r.body).toOption.get
      assert(a.answer.abstentionReasons.contains(AbstentionReason.LLM_PROVIDER_ERROR), a.answer)
      val ex = h.getQuery(a.links.explain)
      assertEquals(ex.status, 200, ex.body)
      assertAbsent(
        surfaces(h, Seq(r.body, ex.body, h.getQuery(a.links.evidence).body)),
        Seq(FakeKey, "sk-ant-api03", "Bearer sk-")
      )
    }
  }

  /** A stub Anthropic endpoint on 127.0.0.1 that echoes the presented key and the request body in
    * its error message and headers (a hostile or broken provider).
    */
  private final class EchoingProvider(status: Int):
    val calls = AtomicInteger(0)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (ex: HttpExchange) =>
        calls.incrementAndGet()
        val key = Option(ex.getRequestHeaders.getFirst("x-api-key")).getOrElse("")
        val body = String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        val msg =
          s"invalid x-api-key $key; Authorization: Bearer $key; request was ${body.take(300)}"
        val out = ujson
          .write(
            ujson.Obj(
              "type" -> "error",
              "error" -> ujson.Obj("type" -> "authentication_error", "message" -> msg)
            )
          )
          .getBytes(StandardCharsets.UTF_8)
        ex.getResponseHeaders.set("x-echo-key", key)
        ex.getResponseHeaders.set("content-type", "application/json")
        ex.sendResponseHeaders(status, out.length.toLong)
        ex.getResponseBody.write(out)
        ex.close()
    )
    server.start()
    val port: Int = server.getAddress.getPort
    def stop(): Unit = server.stop(0)

  private def anthropic(port: Int): AnthropicClient =
    val base = RtFixtures.config
    val cfg = base.copy(
      switches = base.switches.copy(llmProvider = LlmProvider.ANTHROPIC),
      llm = base.llm.copy(
        model = Some("claude-p11-stub"),
        messagesEndpoint = s"http://127.0.0.1:$port/v1/messages",
        countTokensEndpoint = s"http://127.0.0.1:$port/v1/messages/count_tokens",
        requestTimeoutMs = 5000L
      )
    )
    AnthropicClient
      .create(cfg, Map(base.llm.apiKeyEnvVar -> FakeKey))
      .fold(e => fail(s"adapter refused: $e"), identity)

  test("the real Anthropic adapter redacts a key echoed by the provider (401 and 500)") {
    Seq(401, 500).foreach { status =>
      val p = EchoingProvider(status)
      try
        val c = anthropic(p.port)
        assert(!c.toString.contains(FakeKey))
        val req = LlmRequest(
          "synthesis",
          Some("qry-p11-secret"),
          "system text",
          Vector(LlmMessage(LlmRole.USER, "user text")),
          100,
          None
        )
        val f = c.send(req).fold(identity, r => fail(s"unexpected success: $r"))
        assertEquals(p.calls.get, 1, "one request, no retry inside the adapter")
        val text = f.toString + " " + f.message
        assert(!text.contains(FakeKey), s"status $status: the failure carries the key")
        assert(
          !text.contains("sk-ant-api03"),
          s"status $status: the failure carries the key prefix"
        )
        val transient = f match
          case _: LlmFailure.Transient => true
          case _                       => false
        assertEquals(transient, status == 500, f.toString)
      finally p.stop()
    }
  }

  test("through the services, a key echoed by the provider reaches no response, log, or ledger") {
    val p = EchoingProvider(401)
    try
      val c = anthropic(p.port)
      RtHarness.using(RtHarness(llmReply = Some(r => c.send(r).map(_.text)))) { h =>
        val r = h.postQuery(Bodies.path())
        assertEquals(r.status, 200, r.body)
        val a = Wire.decode[QueryAnswer](r.body).toOption.get
        assert(a.answer.abstentionReasons.contains(AbstentionReason.LLM_PROVIDER_ERROR), a.answer)
        val ex = h.getQuery(a.links.explain)
        assertEquals(ex.status, 200, ex.body)
        assertAbsent(surfaces(h, Seq(r.body, ex.body)), Seq(FakeKey, "sk-ant-api03"))
      }
    finally p.stop()
  }

  test("a missing API token stops the service with a message naming the variable, not a value") {
    val v = RtFixtures.config.api.tokenEnvVar
    val missing = scholarchain.services.http.BearerAuth.fromEnv(Map.empty, v)
    assert(missing.left.exists(m => m.contains(v)), missing)
    val blank = scholarchain.services.http.BearerAuth.fromEnv(Map(v -> "   "), v)
    assert(blank.isLeft, blank)
    val other = scholarchain.services.http.BearerAuth.fromEnv(Map("OTHER" -> FakeKey), v)
    assert(other.left.exists(m => !m.contains(FakeKey)), other)
  }
