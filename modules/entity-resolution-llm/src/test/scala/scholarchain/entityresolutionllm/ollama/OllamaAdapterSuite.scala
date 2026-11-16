package scholarchain.entityresolutionllm.ollama

import java.net.{InetAddress, Proxy, URI}
import java.net.http.HttpClient

import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

import scholarchain.entityresolution.adjudication.{
  AdjudicationReply,
  ResponseSchema,
  UnavailableReason
}
import scholarchain.entityresolutionllm.LlmTestSupport.*

/** The adapter against a fake Ollama server on 127.0.0.1 (no other network use). */
class OllamaAdapterSuite extends munit.FunSuite:

  private val server = FunFixture[FakeOllama](_ => new FakeOllama(), _.stop())

  server.test("digest check, then one schema-constrained chat call with the pinned options") { s =>
    val cfg = llm(s.endpoint)
    val (_, req) = bandRequest(cfg)
    s.chatContent = _ => validResponse(req)
    val a = new OllamaAdapter(cfg)
    assertEquals(a.adjudicate(req), AdjudicationReply.Responded(validResponse(req), Digest))
    assertEquals((s.tags.get, s.chats.get, a.chatCalls, a.digestChecks), (1, 1, 1, 1))
    val body = ujson.read(s.lastChatBody)
    assertEquals(body("model").str, "qwen2.5:3b")
    assertEquals(body("stream").bool, false)
    assertEquals(body("format"), ujson.read(ResponseSchema.Json))
    assertEquals(body("options")("num_ctx").num, 2048.0)
    assertEquals(body("options")("num_predict").num, 200.0)
    assertEquals(body("options")("temperature").num, 0.0)
    assertEquals(body("options")("seed").num, 441.0)
    assertEquals(body("messages").arr.map(_("role").str).toVector, Vector("system", "user"))
    assertEquals(body("messages")(1)("content").str, req.prompt.user)
    val call = a.calls.head
    assertEquals(
      (call.promptEvalCount, call.evalCount, call.servedDigest),
      (Some(321L), Some(45L), Some(Digest))
    )
  }

  server.test("a served digest other than the pin is refused before any chat call") { s =>
    s.servedDigest = "e" * 64
    val cfg = llm(s.endpoint)
    val (_, req) = bandRequest(cfg)
    val a = new OllamaAdapter(cfg)
    assertEquals(
      a.adjudicate(req),
      AdjudicationReply.Unavailable(UnavailableReason.DIGEST_MISMATCH)
    )
    assertEquals((s.tags.get, s.chats.get, a.chatCalls), (1, 0, 0))
    val wrongPin = cfg.copy(modelDigest = "0" * 64)
    s.servedDigest = Digest
    val (_, req2) = bandRequest(wrongPin)
    assertEquals(
      new OllamaAdapter(wrongPin).adjudicate(req2),
      AdjudicationReply.Unavailable(UnavailableReason.DIGEST_MISMATCH)
    )
    assertEquals(s.chats.get, 0)
  }

  server.test("a request built for another pin is refused without network use") { s =>
    val cfg = llm(s.endpoint)
    val (_, other) = bandRequest(cfg.copy(modelDigest = "a" * 64))
    assertEquals(
      new OllamaAdapter(cfg).adjudicate(other),
      AdjudicationReply.Unavailable(UnavailableReason.DIGEST_MISMATCH)
    )
    assertEquals((s.tags.get, s.chats.get), (0, 0))
  }

  server.test("redirects are never followed") { s =>
    s.redirectChat = true
    val cfg = llm(s.endpoint)
    val (_, req) = bandRequest(cfg)
    val a = new OllamaAdapter(cfg)
    assertEquals(a.adjudicate(req), AdjudicationReply.Unavailable(UnavailableReason.HTTP_STATUS))
    assertEquals(s.redirectTargetHits.get, 0)
    assertEquals(a.httpClient.followRedirects, HttpClient.Redirect.NEVER)
  }

  server.test("the client uses no proxy, whatever the system properties say") { s =>
    val old = Option(System.getProperty("http.proxyHost"))
    System.setProperty("http.proxyHost", "192.0.2.99")
    try
      val cfg = llm(s.endpoint)
      val (_, req) = bandRequest(cfg)
      s.chatContent = _ => validResponse(req)
      val a = new OllamaAdapter(cfg)
      val selector = a.httpClient.proxy.get
      assertEquals(selector.select(URI.create(s.endpoint)).get(0), Proxy.NO_PROXY)
      assert(a.adjudicate(req).isInstanceOf[AdjudicationReply.Responded])
    finally
      old.fold(System.clearProperty("http.proxyHost"))(System.setProperty("http.proxyHost", _))
  }

  server.test("the timeout applies; a non-200 status and a bad envelope are unavailable") { s =>
    val cfg = llm(s.endpoint).copy(requestTimeoutMs = 300)
    val (_, req) = bandRequest(cfg)
    s.chatDelayMs = 1500
    assertEquals(
      new OllamaAdapter(cfg).adjudicate(req),
      AdjudicationReply.Unavailable(UnavailableReason.TIMEOUT)
    )
    s.chatDelayMs = 0
    s.chatStatus = 500
    assertEquals(
      new OllamaAdapter(cfg).adjudicate(req),
      AdjudicationReply.Unavailable(UnavailableReason.HTTP_STATUS)
    )
  }

  server.test("the budget caps chat calls; a budget of 0 makes none") { s =>
    val cfg = llm(s.endpoint).copy(maxAdjudicationsPerRun = 2)
    val (_, req) = bandRequest(cfg)
    s.chatContent = _ => validResponse(req)
    val a = new OllamaAdapter(cfg)
    val replies = (1 to 4).map(_ => a.adjudicate(req))
    assertEquals(replies.count(_.isInstanceOf[AdjudicationReply.Responded]), 2)
    assertEquals(
      replies.drop(2).toSet,
      Set(AdjudicationReply.Unavailable(UnavailableReason.BUDGET_EXHAUSTED))
    )
    assertEquals((s.chats.get, a.chatCalls), (2, 2))
    val zero = new OllamaAdapter(cfg.copy(maxAdjudicationsPerRun = 0))
    assertEquals(
      zero.adjudicate(req),
      AdjudicationReply.Unavailable(UnavailableReason.BUDGET_EXHAUSTED)
    )
    assertEquals((s.tags.get, s.chats.get), (2, 2))
  }

  server.test("calls run one at a time") { s =>
    val cfg = llm(s.endpoint)
    val (_, req) = bandRequest(cfg)
    s.chatContent = _ => validResponse(req)
    s.chatDelayMs = 50
    val a = new OllamaAdapter(cfg)
    given ExecutionContext =
      ExecutionContext.fromExecutor(java.util.concurrent.Executors.newFixedThreadPool(6))
    Await.result(Future.sequence((1 to 6).map(_ => Future(a.adjudicate(req)))), 30.seconds)
    assertEquals((s.chats.get, s.maxInFlight.get), (6, 1))
  }

  test("a non-loopback endpoint or resolution is refused at construction and per call") {
    intercept[IllegalArgumentException](new OllamaAdapter(llm("http://192.0.2.10:11434")))
    intercept[IllegalArgumentException](
      new OllamaAdapter(
        llm("http://localhost:11434"),
        _ => Seq(InetAddress.getByName("192.0.2.10"))
      )
    )
    var answer = Seq(InetAddress.getByName("127.0.0.1"))
    val a = new OllamaAdapter(llm("http://localhost:1"), _ => answer)
    answer = Seq(InetAddress.getByName("192.0.2.10"))
    val (_, req) = bandRequest(llm("http://localhost:1"))
    assertEquals(
      a.adjudicate(req),
      AdjudicationReply.Unavailable(UnavailableReason.ENDPOINT_REFUSED)
    )
    assertEquals((a.chatCalls, a.digestChecks), (0, 0))
  }

  test("a non-zero temperature is refused") {
    intercept[IllegalArgumentException](new OllamaAdapter(llm().copy(temperature = 0.7)))
  }
