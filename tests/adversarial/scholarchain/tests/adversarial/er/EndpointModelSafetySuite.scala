package scholarchain.tests.adversarial.er

import java.net.InetAddress
import java.nio.file.Files

import scholarchain.core.config.{ConfigKeys, ConfigLoader}
import scholarchain.entityresolution.adjudication.{AdjudicationReply, UnavailableReason}
import scholarchain.entityresolutionllm.ollama.{LoopbackEndpoint, OllamaAdapter}

/** Work order step 6 item 4: endpoint and model safety. A digest mismatch, a non-loopback host, a
  * host name that resolves to a non-loopback address, and a redirect response are all refused, and
  * no chat call is made. Every server here is a fake on 127.0.0.1; no real model is called. Owner
  * of the behavior under test: `entity-resolution-engineer` (`OllamaAdapter`, `LoopbackEndpoint`);
  * configuration validation: `domain-engineer` (`ConfigLoader`).
  */
class EndpointModelSafetySuite extends munit.FunSuite:
  import ErAdversarialSupport.*

  private val server = FunFixture[FakeOllama](_ => new FakeOllama(), _.stop())

  private def ip(s: String): InetAddress = InetAddress.getByName(s)

  test("the configured endpoint and digest are the human pins") {
    assertEquals(Llm.modelDigest, PinnedDigest)
    assertEquals(Llm.model, "qwen2.5:3b")
    assert(LoopbackEndpoint.check(Llm.endpoint).isRight, Llm.endpoint)
  }

  server.test("control: the pinned digest gets exactly one digest check and one chat call") { s =>
    val cfg = Llm.copy(endpoint = s.endpoint)
    val (_, req) = bandRequest(cfg)
    s.chatContent = response(req)
    assertEquals(
      new OllamaAdapter(cfg).adjudicate(req),
      AdjudicationReply.Responded(response(req), PinnedDigest)
    )
    assertEquals((s.tags.get, s.chats.get), (1, 1))
  }

  // ---- digest mismatch -------------------------------------------------------------------------

  server.test("a served digest other than the pin is refused before any chat call") { s =>
    val cfg = Llm.copy(endpoint = s.endpoint)
    val (_, req) = bandRequest(cfg)
    val wrong = Vector(
      "0" * 64,
      PinnedDigest.toUpperCase,
      "sha256:" + PinnedDigest,
      PinnedDigest.take(12),
      PinnedDigest + "0",
      PinnedDigest.dropRight(1) + "f",
      ""
    )
    for d <- wrong do
      s.servedDigest = d
      val a = new OllamaAdapter(cfg)
      assertEquals(
        a.adjudicate(req),
        AdjudicationReply.Unavailable(UnavailableReason.DIGEST_MISMATCH),
        s"served '$d'"
      )
      assertEquals(a.chatCalls, 0)
    assertEquals(s.chats.get, 0)
    assertEquals(s.tags.get, wrong.size)
  }

  server.test("a server that does not list the pinned model, or lists it without a digest") { s =>
    val cfg = Llm.copy(endpoint = s.endpoint)
    val (_, req) = bandRequest(cfg)
    val bodies = Vector(
      """{"models":[]}""",
      s"""{"models":[{"name":"qwen2.5:7b","model":"qwen2.5:7b","digest":"$PinnedDigest"}]}""",
      """{"models":[{"name":"qwen2.5:3b","model":"qwen2.5:3b"}]}""",
      """not json"""
    )
    for b <- bodies do
      s.tagsBody = Some(b)
      val reply = new OllamaAdapter(cfg).adjudicate(req)
      assert(reply.isInstanceOf[AdjudicationReply.Unavailable], s"$b -> $reply")
    assertEquals(s.chats.get, 0)
  }

  server.test("a pin in the request that differs from the adapter's pin is refused offline") { s =>
    val cfg = Llm.copy(endpoint = s.endpoint)
    val (_, other) = bandRequest(cfg.copy(modelDigest = "1" * 64))
    assertEquals(
      new OllamaAdapter(cfg).adjudicate(other),
      AdjudicationReply.Unavailable(UnavailableReason.DIGEST_MISMATCH)
    )
    assertEquals((s.tags.get, s.chats.get), (0, 0))
  }

  // ---- non-loopback host -----------------------------------------------------------------------

  private val nonLoopbackEndpoints = Vector(
    "http://192.0.2.10:11434",
    "http://10.0.0.1:11434",
    "http://0.0.0.0:11434",
    "http://example.com:11434",
    "http://127.0.0.1.nip.io:11434",
    "http://localhost.example.com:11434",
    "http://127.1:11434",
    "http://2130706433:11434",
    "http://0x7f000001:11434",
    "http://[::ffff:127.0.0.1]:11434",
    "http://[0:0:0:0:0:0:0:1]:11434",
    "http://user@127.0.0.1:11434",
    "http://192.0.2.10:11434#@127.0.0.1",
    "http://127.0.0.1:11434/../../",
    "file:///127.0.0.1",
    "ftp://127.0.0.1:11434"
  )

  test("a non-loopback or non-literal host is refused by the endpoint check") {
    for e <- nonLoopbackEndpoints do
      assert(LoopbackEndpoint.check(e, _ => Seq(ip("127.0.0.1"))).isLeft, e)
  }

  test("a non-loopback host is refused by the adapter at construction") {
    for e <- nonLoopbackEndpoints do
      intercept[IllegalArgumentException](
        new OllamaAdapter(Llm.copy(endpoint = e), _ => Seq(ip("127.0.0.1")))
      )
  }

  test("a non-loopback host is refused by configuration validation") {
    val dir = repoRoot.resolve("target/test-engineer-er-config")
    Files.createDirectories(dir)
    val placeholders = repoRoot.resolve("config/local-placeholders.conf").toAbsolutePath
    for (e, i) <- Vector("http://192.0.2.10:11434", "http://example.com:11434").zipWithIndex do
      val f = dir.resolve(s"endpoint-$i.conf")
      Files.writeString(
        f,
        s"include \"${placeholders}\"\n" +
          s"scholarchain.entityResolution.llm.endpoint = \"$e\"\n"
      )
      val r = ConfigLoader.load(Map(ConfigKeys.ConfigFileEnvVar -> f.toString), repoRoot)
      assert(r.isLeft, s"$e accepted by configuration")
      assert(
        r.left.toOption.get.exists(_.message.contains("loopback")),
        r.left.toOption.get.map(_.message).mkString("; ")
      )
  }

  // ---- host name resolving to a non-loopback address -------------------------------------------

  test("localhost resolving to a non-loopback address is refused") {
    for answer <- Vector(
        Seq(ip("192.0.2.10")),
        Seq(ip("127.0.0.1"), ip("192.0.2.10")),
        Seq(ip("192.0.2.10"), ip("127.0.0.1")),
        Seq(ip("::1"), ip("2001:db8::1")),
        Seq(ip("0.0.0.0")),
        Seq.empty
      )
    do
      assert(LoopbackEndpoint.check("http://localhost:11434", _ => answer).isLeft, answer.toString)
      intercept[IllegalArgumentException](
        new OllamaAdapter(Llm.copy(endpoint = "http://localhost:11434"), _ => answer)
      )
  }

  server.test("a resolution that turns non-loopback after construction is refused per call") { s =>
    @volatile var answer = Seq(ip("127.0.0.1"))
    val cfg = Llm.copy(endpoint = s"http://localhost:${s.port}")
    val (_, req) = bandRequest(cfg)
    s.chatContent = response(req)
    val a = new OllamaAdapter(cfg, _ => answer)
    assert(a.adjudicate(req).isInstanceOf[AdjudicationReply.Responded])
    answer = Seq(ip("192.0.2.10"))
    assertEquals(
      a.adjudicate(req),
      AdjudicationReply.Unavailable(UnavailableReason.ENDPOINT_REFUSED)
    )
    assertEquals((s.tags.get, s.chats.get), (1, 1))
  }

  test("a resolver failure is refused") {
    assert(
      LoopbackEndpoint
        .check("http://localhost:11434", _ => throw new java.net.UnknownHostException("x"))
        .isLeft
    )
  }

  // ---- redirect responses ----------------------------------------------------------------------

  server.test("a redirect on the chat call is refused and not followed") { s =>
    val cfg = Llm.copy(endpoint = s.endpoint)
    val (_, req) = bandRequest(cfg)
    s.chatContent = response(req)
    for status <- Vector(301, 302, 303, 307, 308) do
      s.chatStatus = status
      s.chatLocation = Some(s"${s.endpoint}/elsewhere")
      assertEquals(
        new OllamaAdapter(cfg).adjudicate(req),
        AdjudicationReply.Unavailable(UnavailableReason.HTTP_STATUS),
        s"chat $status"
      )
    assertEquals(s.otherHits.get, 0)
  }

  server.test("a redirect on the digest check is refused, not followed, and no chat is made") { s =>
    val cfg = Llm.copy(endpoint = s.endpoint)
    val (_, req) = bandRequest(cfg)
    s.chatContent = response(req)
    for status <- Vector(301, 302, 303, 307, 308) do
      s.tagsStatus = status
      s.tagsLocation = Some(s"${s.endpoint}/elsewhere")
      assertEquals(
        new OllamaAdapter(cfg).adjudicate(req),
        AdjudicationReply.Unavailable(UnavailableReason.HTTP_STATUS),
        s"tags $status"
      )
    assertEquals((s.otherHits.get, s.chats.get), (0, 0))
  }

  server.test("a redirect to a non-loopback address is not followed") { s =>
    val cfg = Llm.copy(endpoint = s.endpoint)
    val (_, req) = bandRequest(cfg)
    s.chatStatus = 307
    s.chatLocation = Some("http://192.0.2.10:11434/api/chat")
    assertEquals(
      new OllamaAdapter(cfg).adjudicate(req),
      AdjudicationReply.Unavailable(UnavailableReason.HTTP_STATUS)
    )
  }

  server.test("a slow chat call times out and is unavailable") { s =>
    val cfg = Llm.copy(endpoint = s.endpoint, requestTimeoutMs = 300)
    val (_, req) = bandRequest(cfg)
    s.chatContent = response(req)
    s.chatDelayMs = 2000
    assertEquals(
      new OllamaAdapter(cfg).adjudicate(req),
      AdjudicationReply.Unavailable(UnavailableReason.TIMEOUT)
    )
  }
