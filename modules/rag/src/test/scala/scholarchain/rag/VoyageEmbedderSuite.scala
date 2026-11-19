package scholarchain.rag

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scholarchain.core.config.{EmbeddingConfig, EmbeddingProvider}
import scholarchain.core.embedding.*
import scholarchain.rag.RagFixtures.*
import scholarchain.rag.embedding.VoyageEmbedder

/** The Voyage adapter, tested ONLY against a local JDK HttpServer stub on 127.0.0.1. No test calls
  * the real API, and no real key is read: the key is a test value given through a fake environment.
  * The stub checks the Authorization header itself and records only whether it matched.
  */
class VoyageEmbedderSuite extends munit.FunSuite:
  private val TestKey = "pa-test-STUBKEY-0123456789abcdef"
  private val Dim = 4

  /** What the stub saw in its last request (never the header value). */
  final case class Seen(
      method: String,
      path: String,
      authOk: Boolean,
      contentType: String,
      body: ujson.Value
  )

  final class Stub(respond: (ujson.Value, Int) => (Int, Map[String, String], String)):
    val requests = AtomicInteger(0)
    val last = AtomicReference[Seen](null)
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (ex: HttpExchange) =>
        val n = requests.incrementAndGet()
        val body = String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        val json = scala.util.Try(ujson.read(body)).getOrElse(ujson.Null)
        val auth = Option(ex.getRequestHeaders.getFirst("Authorization"))
        last.set(
          Seen(
            ex.getRequestMethod,
            ex.getRequestURI.getPath,
            auth.contains(s"Bearer $TestKey"),
            Option(ex.getRequestHeaders.getFirst("Content-Type")).getOrElse(""),
            json
          )
        )
        val (status, headers, out) = respond(json, n)
        headers.foreach((k, v) => ex.getResponseHeaders.add(k, v))
        val bytes = out.getBytes(StandardCharsets.UTF_8)
        if status == -1 then
          Thread.sleep(3000) // longer than the test timeout
          ex.sendResponseHeaders(200, -1)
        else ex.sendResponseHeaders(status, if bytes.isEmpty then -1 else bytes.length.toLong)
        if bytes.nonEmpty then ex.getResponseBody.write(bytes)
        ex.close()
    )
    server.start()
    def url: String = s"http://127.0.0.1:${server.getAddress.getPort}/v1/embeddings"
    def stop(): Unit = server.stop(0)

  private def ok(
      json: ujson.Value,
      dim: Int = Dim,
      shuffle: Boolean = false,
      tokens: ujson.Value = ujson.Num(42)
  ): String =
    val n = json("input").arr.size
    val items = (0 until n).map(i =>
      ujson.Obj(
        "object" -> "embedding",
        "embedding" -> ujson.Arr.from((0 until dim).map(j => ujson.Num(i + j * 0.25))),
        "index" -> i
      )
    )
    ujson.write(
      ujson.Obj(
        "object" -> "list",
        "data" -> ujson.Arr.from(if shuffle then items.reverse else items),
        "model" -> "voyage-4",
        "usage" -> ujson.Obj("total_tokens" -> tokens)
      )
    )

  private def cfg(url: String, timeoutMs: Long = 60000): EmbeddingConfig =
    config.embedding.copy(endpoint = url, dimension = Dim, requestTimeoutMs = timeoutMs)

  private val env: String => Option[String] = Map("SCHOLARCHAIN_VOYAGE_API_KEY" -> TestKey).get

  private def withStub[A](respond: (ujson.Value, Int) => (Int, Map[String, String], String))(
      body: Stub => A
  ): A =
    val s = Stub(respond)
    try body(s)
    finally s.stop()

  private def embedder(url: String, timeoutMs: Long = 60000): VoyageEmbedder =
    VoyageEmbedder.create(cfg(url, timeoutMs), env).fold(e => fail(e), identity)

  test(
    "the configured endpoint is the documented Voyage URL and the key comes from a variable NAME"
  ) {
    assertEquals(config.embedding.endpoint, "https://api.voyageai.com/v1/embeddings")
    assertEquals(config.embedding.apiKeyEnvVar, "SCHOLARCHAIN_VOYAGE_API_KEY")
    assertEquals(config.embedding.embeddingModelVersion, "voyage-4/1024/float")
  }

  test(
    "a request names model, input_type, output_dimension and output_dtype, with the bearer key"
  ) {
    withStub((j, _) => (200, Map.empty, ok(j, shuffle = true))) { s =>
      val e = embedder(s.url)
      val r = e.embed(Vector("first text", "second text"), EmbeddingInputType.DOCUMENT)
      val b = r.fold(f => fail(f.message), identity)
      val seen = s.last.get
      assertEquals(seen.method, "POST")
      assertEquals(seen.path, "/v1/embeddings")
      assert(seen.authOk, "the stub did not receive the expected bearer key")
      assert(seen.contentType.startsWith("application/json"))
      assertEquals(seen.body("model").str, "voyage-4")
      assertEquals(seen.body("input_type").str, "document")
      assertEquals(seen.body("output_dimension").num, 4.0)
      assertEquals(seen.body("output_dtype").str, "float")
      assertEquals(seen.body("input").arr.map(_.str).toVector, Vector("first text", "second text"))
      assertEquals(
        seen.body.obj.keySet.toSet,
        Set("input", "model", "input_type", "output_dimension", "output_dtype")
      )
      // Vectors are returned in input order even when the response lists them out of order.
      assertEquals(
        b.vectors.map(_.toVector),
        Vector(Vector(0f, 0.25f, 0.5f, 0.75f), Vector(1f, 1.25f, 1.5f, 1.75f))
      )
      assertEquals(b.totalTokens, 42L)
      e.embed(Vector("q"), EmbeddingInputType.QUERY)
      assertEquals(s.last.get.body("input_type").str, "query")
      assertEquals(s.requests.get, 2)
    }
  }

  test("the adapter refuses to start without the key variable, and never shows a key") {
    val c = cfg("http://127.0.0.1:9/v1/embeddings")
    val missing = VoyageEmbedder.create(c, _ => None)
    assert(
      missing.left.exists(_.contains("SCHOLARCHAIN_VOYAGE_API_KEY is not set")),
      missing.toString
    )
    val blank = VoyageEmbedder.create(c, _ => Some(""))
    assert(blank.isLeft)
    val bad = VoyageEmbedder.create(c, _ => Some("has space " + TestKey))
    assert(
      bad.left.exists(m => m.contains("value not shown") && !m.contains(TestKey)),
      bad.toString
    )
    val e = VoyageEmbedder.create(c, env).fold(m => fail(m), identity)
    assert(!e.toString.contains(TestKey), e.toString)
    assert(!e.toString.contains("pa-test"), e.toString)
  }

  test("the adapter refuses another provider and a plain-http non-loopback endpoint") {
    assert(
      VoyageEmbedder
        .create(
          cfg("https://api.voyageai.com/v1/embeddings").copy(provider = EmbeddingProvider.FAKE),
          env
        )
        .isLeft
    )
    assert(VoyageEmbedder.create(cfg("http://api.voyageai.com/v1/embeddings"), env).isLeft)
    assert(VoyageEmbedder.create(cfg("https://user:pw@api.voyageai.com/v1/embeddings"), env).isLeft)
    assert(VoyageEmbedder.create(cfg("https://api.voyageai.com/v1/embeddings"), env).isRight)
  }

  test("an error response that echoes the key never puts the key in the failure reason") {
    withStub((_, _) =>
      (401, Map.empty, ujson.write(ujson.Obj("detail" -> s"Provided API key $TestKey is invalid.")))
    ) { s =>
      val f = embedder(s.url).embed(Vector("t"), EmbeddingInputType.DOCUMENT).left.toOption.get
      assert(!f.isTransient)
      assert(f.message.startsWith("HTTP 401"), f.message)
      assert(!f.message.contains(TestKey), f.message)
      assert(f.message.contains("[redacted]"), f.message)
    }
  }

  test("429 and 5xx are transient (with the Retry-After hint); other 4xx are permanent") {
    withStub((_, _) => (429, Map("Retry-After" -> "2"), """{"detail":"rate limited"}""")) { s =>
      assertEquals(
        embedder(s.url).embed(Vector("t"), EmbeddingInputType.DOCUMENT),
        Left(EmbeddingFailure.Transient("HTTP 429: rate limited", Some(2000L)))
      )
    }
    Vector(500, 502, 503).foreach { code =>
      withStub((_, _) => (code, Map.empty, "")) { s =>
        val f = embedder(s.url).embed(Vector("t"), EmbeddingInputType.DOCUMENT).left.toOption.get
        assert(f.isTransient, s"$code: $f")
      }
    }
    Vector(400, 403, 404, 422).foreach { code =>
      withStub((_, _) => (code, Map.empty, "")) { s =>
        val f = embedder(s.url).embed(Vector("t"), EmbeddingInputType.DOCUMENT).left.toOption.get
        assert(!f.isTransient, s"$code: $f")
      }
    }
  }

  test("a timeout is transient") {
    withStub((_, _) => (-1, Map.empty, "")) { s =>
      val f = embedder(s.url, timeoutMs = 300)
        .embed(Vector("t"), EmbeddingInputType.DOCUMENT)
        .left
        .toOption
        .get
      assert(f.isTransient, f.toString)
    }
  }

  test("a redirect is not followed and is permanent") {
    withStub((_, _) => (307, Map("Location" -> "http://127.0.0.1:9/elsewhere"), "")) { s =>
      val f = embedder(s.url).embed(Vector("t"), EmbeddingInputType.DOCUMENT).left.toOption.get
      assert(!f.isTransient)
      assertEquals(s.requests.get, 1)
    }
  }

  test(
    "wrong dimension, wrong count, missing usage, other model, or malformed JSON are permanent"
  ) {
    val cases: Vector[ujson.Value => String] = Vector(
      j => ok(j, dim = Dim + 1),
      j => ujson.write(ujson.Obj("data" -> ujson.Arr(), "usage" -> ujson.Obj("total_tokens" -> 1))),
      j => ujson.write(ujson.read(ok(j)).obj.addOne("usage" -> ujson.Obj())),
      j => ujson.write(ujson.read(ok(j)).obj.addOne("model" -> "voyage-3")),
      j => ok(j, tokens = ujson.Num(-1)),
      _ => "not json"
    )
    cases.zipWithIndex.foreach { (respond, i) =>
      withStub((j, _) => (200, Map.empty, respond(j))) { s =>
        val r = embedder(s.url).embed(Vector("a", "b"), EmbeddingInputType.DOCUMENT)
        assert(r.left.exists(!_.isTransient), s"case $i: $r")
      }
    }
  }

  test("more inputs than the request limit, or empty inputs, are refused without a request") {
    withStub((j, _) => (200, Map.empty, ok(j))) { s =>
      val e = embedder(s.url)
      assert(
        e.embed(
          Vector.fill(config.embedding.maxInputsPerRequest + 1)("x"),
          EmbeddingInputType.DOCUMENT
        ).isLeft
      )
      assert(e.embed(Vector.empty, EmbeddingInputType.DOCUMENT).isLeft)
      assert(e.embed(Vector("ok", ""), EmbeddingInputType.DOCUMENT).isLeft)
      assertEquals(s.requests.get, 0)
    }
  }
