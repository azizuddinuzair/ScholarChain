package scholarchain.rag.runtime

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient
import software.amazon.awssdk.services.bedrockruntime.model.{
  ContentBlock,
  ConversationRole,
  ConverseOutput,
  ConverseRequest,
  ConverseResponse,
  Message,
  ThrottlingException,
  TokenUsage,
  ValidationException
}

import scholarchain.core.config.{LlmProvider, ScholarChainConfig}
import scholarchain.rag.runtime.answer.SynthesisSettings
import scholarchain.rag.runtime.llm.*
import scholarchain.rag.runtime.plan.PlannerSettings

/** The Anthropic adapter against a local JDK HttpServer stub on 127.0.0.1 (never the real API, and
  * never a real key), and the Bedrock adapter against a fake BedrockRuntimeClient (never live).
  */
class LlmAdapterSuite extends munit.FunSuite:
  private val TestKey = "sk-ant-test-STUBKEY-0123456789"
  private val Model = "claude-haiku-5-5"

  final case class Seen(path: String, keyOk: Boolean, version: String, body: ujson.Value)

  final class Stub(respond: Int => (Int, Map[String, String], String)):
    val requests = AtomicInteger(0)
    val last = AtomicReference[Seen](null)
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (ex: HttpExchange) =>
        val n = requests.incrementAndGet()
        val body = String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        last.set(
          Seen(
            ex.getRequestURI.getPath,
            Option(ex.getRequestHeaders.getFirst("x-api-key")).contains(TestKey),
            Option(ex.getRequestHeaders.getFirst("anthropic-version")).getOrElse(""),
            scala.util.Try(ujson.read(body)).getOrElse(ujson.Null)
          )
        )
        val (status, headers, out) = respond(n)
        headers.foreach((k, v) => ex.getResponseHeaders.add(k, v))
        val bytes = out.getBytes(StandardCharsets.UTF_8)
        ex.sendResponseHeaders(status, if bytes.isEmpty then -1 else bytes.length.toLong)
        if bytes.nonEmpty then ex.getResponseBody.write(bytes)
        ex.close()
    )
    server.start()
    def base: String = s"http://127.0.0.1:${server.getAddress.getPort}"
    def stop(): Unit = server.stop(0)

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

  private val env = Map("SCHOLARCHAIN_ANTHROPIC_API_KEY" -> TestKey)

  private def ok(text: String, model: String = Model): String =
    ujson.write(
      ujson.Obj(
        "model" -> model,
        "content" -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> text)),
        "stop_reason" -> "end_turn",
        "usage" -> ujson.Obj("input_tokens" -> 321, "output_tokens" -> 45)
      )
    )

  private val req = LlmRequest(
    "planner",
    Some("q1"),
    "SYSTEM TEXT",
    Vector(LlmMessage(LlmRole.USER, "<question_data>\n\"hi\"\n</question_data>")),
    1500,
    Some(0.0)
  )

  private def withStub(respond: Int => (Int, Map[String, String], String))(
      body: Stub => Unit
  ): Unit =
    val s = Stub(respond)
    try body(s)
    finally s.stop()

  test("Anthropic: headers, body fields, and usage are mapped exactly") {
    withStub(_ => (200, Map.empty, ok("{\"a\":1}"))) { s =>
      val c = AnthropicClient.create(configFor(s.base), env).toOption.get
      val r = c.send(req)
      assertEquals(
        r.map(x => (x.text, x.inputTokens, x.outputTokens)),
        Right(("{\"a\":1}", 321L, 45L))
      )
      val seen = s.last.get
      assertEquals(seen.path, "/v1/messages")
      assert(seen.keyOk)
      assertEquals(seen.version, "2023-06-01")
      assertEquals(seen.body("model").str, Model)
      assertEquals(seen.body("max_tokens").num, 1500.0)
      assertEquals(seen.body("temperature").num, 0.0)
      assertEquals(seen.body("system").str, "SYSTEM TEXT")
      assertEquals(seen.body("messages")(0)("role").str, "user")
    }
  }

  /** The temperature each LLM stage (synthesis, planner) puts in its requests, from the stage
    * settings built from `cfg`.
    */
  private def stageTemperatures(cfg: ScholarChainConfig): Vector[Option[Double]] =
    Vector(SynthesisSettings.from(cfg).temperature, PlannerSettings.from(cfg).temperature)

  private def withTemperature(base: String, t: Option[Double]): ScholarChainConfig =
    val c = configFor(base)
    c.copy(llm = c.llm.copy(temperatureOption = t))

  test("Anthropic: unset llm.temperatureOption sends no temperature field (stub server)") {
    withStub(_ => (200, Map.empty, ok("{}"))) { s =>
      val cfg = withTemperature(s.base, None)
      val c = AnthropicClient.create(cfg, env).toOption.get
      val temps = stageTemperatures(cfg)
      assertEquals(temps, Vector(None, None))
      temps.foreach { t =>
        assert(c.send(req.copy(temperature = t)).isRight)
        val body = s.last.get.body.obj
        assert(!body.contains("temperature"), s"temperature field present: ${body.keys}")
        assertEquals(body("max_tokens").num, 1500.0)
        assertEquals(body("model").str, Model)
      }
      assertEquals(s.requests.get, 2)
    }
  }

  test("Anthropic: set llm.temperatureOption sends temperature with that value (stub server)") {
    withStub(_ => (200, Map.empty, ok("{}"))) { s =>
      val cfg = withTemperature(s.base, Some(0.3))
      val c = AnthropicClient.create(cfg, env).toOption.get
      val temps = stageTemperatures(cfg)
      assertEquals(temps, Vector(Some(0.3), Some(0.3)))
      temps.foreach { t =>
        assert(c.send(req.copy(temperature = t)).isRight)
        val body = s.last.get.body.obj
        assert(body.contains("temperature"), s"temperature field missing: ${body.keys}")
        assertEquals(body("temperature").num, 0.3)
      }
      assertEquals(s.requests.get, 2)
    }
  }

  test("Anthropic: 429 and 529 are transient, 400 is permanent, and the echoed key is redacted") {
    val bodies = Map(
      1 -> (429, ujson.write(ujson.Obj("error" -> ujson.Obj("message" -> "slow down")))),
      2 -> (529, "{}"),
      3 -> (
        400,
        ujson.write(ujson.Obj("error" -> ujson.Obj("message" -> s"bad key $TestKey\nline")))
      )
    )
    withStub(n => (bodies(n)._1, Map.empty, bodies(n)._2)) { s =>
      val c = AnthropicClient.create(configFor(s.base), env).toOption.get
      assert(c.send(req).left.exists(_.isInstanceOf[LlmFailure.Transient]))
      assert(c.send(req).left.exists(_.isInstanceOf[LlmFailure.Transient]))
      val third = c.send(req)
      assert(third.left.exists(_.isInstanceOf[LlmFailure.Permanent]))
      val msg = third.left.toOption.get.message
      assert(!msg.contains(TestKey), msg)
      assert(msg.contains("[redacted]") && !msg.contains("\n"), msg)
      assert(!c.toString.contains(TestKey))
    }
  }

  test("Anthropic: redirects are never followed") {
    withStub(_ => (302, Map("Location" -> "http://127.0.0.1:1/elsewhere"), "")) { s =>
      val c = AnthropicClient.create(configFor(s.base), env).toOption.get
      assert(c.send(req).left.exists(_.isInstanceOf[LlmFailure.Permanent]))
      assertEquals(s.requests.get, 1)
    }
  }

  test("Anthropic: a response naming another model or lacking usage is permanent") {
    val replies = Map(
      1 -> ok("x", model = "other-model"),
      2 -> "{\"content\":[],\"model\":\"claude-haiku-5-5\"}"
    )
    withStub(n => (200, Map.empty, replies(n))) { s =>
      val c = AnthropicClient.create(configFor(s.base), env).toOption.get
      assert(c.send(req).left.exists(_.isInstanceOf[LlmFailure.Permanent]))
      assert(c.send(req).left.exists(_.isInstanceOf[LlmFailure.Permanent]))
    }
  }

  test("Anthropic: count_tokens posts to its endpoint and returns input_tokens") {
    withStub(_ => (200, Map.empty, "{\"input_tokens\":777}")) { s =>
      val c = AnthropicClient.create(configFor(s.base), env).toOption.get
      assertEquals(c.countTokens(req), Right(777L))
      assertEquals(s.last.get.path, "/v1/messages/count_tokens")
      assert(s.last.get.keyOk)
      assert(!s.last.get.body.obj.contains("max_tokens"))
    }
  }

  test(
    "Anthropic: refuses to start without the key, with a plain ANTHROPIC_API_KEY, or a placeholder"
  ) {
    val c = configFor("http://127.0.0.1:9")
    assert(AnthropicClient.create(c, Map.empty).isLeft)
    val plain = AnthropicClient.create(c, env + ("ANTHROPIC_API_KEY" -> "x"))
    assert(plain.left.exists(_.contains("ANTHROPIC_API_KEY")), plain)
    val placeholder = c.copy(llm = c.llm.copy(model = Some("PLACEHOLDER_MODEL")))
    assert(AnthropicClient.create(placeholder, env).isLeft)
    val noModel = c.copy(llm = c.llm.copy(model = None))
    assert(AnthropicClient.create(noModel, env).isLeft)
    val badVar = c.copy(llm = c.llm.copy(apiKeyEnvVar = "ANTHROPIC_API_KEY"))
    assert(AnthropicClient.create(badVar, Map("ANTHROPIC_API_KEY" -> TestKey)).isLeft)
    // No refusal message ever shows the key value.
    Vector(plain).foreach(r => assert(!r.left.toOption.get.contains(TestKey)))
  }

  test("Anthropic: refuses an http endpoint that is not loopback") {
    val c = configFor("http://example.com")
    assert(AnthropicClient.create(c, env).left.exists(_.contains("https")))
  }

  // ---- Bedrock against a fake client ------------------------------------------------------------

  final class FakeBedrock(reply: ConverseRequest => ConverseResponse) extends BedrockRuntimeClient:
    val seen = AtomicReference[ConverseRequest](null)
    override def serviceName(): String = "bedrock-runtime"
    override def close(): Unit = ()
    override def converse(r: ConverseRequest): ConverseResponse =
      seen.set(r)
      reply(r)

  private def converseOk(text: String): ConverseResponse =
    ConverseResponse
      .builder()
      .output(
        ConverseOutput.fromMessage(
          Message
            .builder()
            .role(ConversationRole.ASSISTANT)
            .content(ContentBlock.fromText(text))
            .build()
        )
      )
      .usage(TokenUsage.builder().inputTokens(11).outputTokens(5).totalTokens(16).build())
      .stopReason("end_turn")
      .build()

  test("Bedrock: Converse request mapping and response parsing (fake client)") {
    val fake = FakeBedrock(_ => converseOk("{}"))
    val c = BedrockClient(fake, "anthropic.claude-test")
    assertEquals(c.provider, LlmProvider.BEDROCK)
    val r = c.send(req)
    assertEquals(r.map(x => (x.text, x.inputTokens, x.outputTokens)), Right(("{}", 11L, 5L)))
    val sent = fake.seen.get
    assertEquals(sent.modelId, "anthropic.claude-test")
    assertEquals(sent.system.get(0).text, "SYSTEM TEXT")
    assertEquals(sent.messages.get(0).role, ConversationRole.USER)
    assertEquals(sent.inferenceConfig.maxTokens.intValue, 1500)
    assertEquals(sent.inferenceConfig.temperature.floatValue, 0.0f)
    // Unset temperature: no temperature in the inference configuration.
    assert(c.send(req.copy(temperature = None)).isRight)
    assertEquals(fake.seen.get.inferenceConfig.temperature, null)
  }

  test(
    "Bedrock: throttling is transient, validation is permanent, and SDK messages are not copied"
  ) {
    val throttled = FakeBedrock(_ =>
      throw ThrottlingException.builder().message("secret detail A").statusCode(429).build()
    )
    val invalid = FakeBedrock(_ =>
      throw ValidationException
        .builder()
        .message("secret detail B")
        .awsErrorDetails(AwsErrorDetails.builder().errorMessage("secret detail B").build())
        .statusCode(400)
        .build()
    )
    val t = BedrockClient(throttled, "m").send(req)
    val v = BedrockClient(invalid, "m").send(req)
    assert(t.left.exists(_.isInstanceOf[LlmFailure.Transient]), t)
    assert(v.left.exists(_.isInstanceOf[LlmFailure.Permanent]), v)
    assert(
      !t.left.toOption.get.message.contains("secret") && !v.left.toOption.get.message
        .contains("secret")
    )
  }

  test("Bedrock: live creation is refused without the bedrock switch, model ID, and Region") {
    val c = GraphFixture.config
    assert(BedrockClient.create(c, Map.empty).isLeft)
  }
