package scholarchain.entityresolutionllm

import java.io.ByteArrayOutputStream
import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scholarchain.core.config.LlmAdjudicationConfig
import scholarchain.core.model.{MatchEntityKind, MatchRefKind, SourceRef, SourceType}
import scholarchain.entityresolution.adjudication.{AdjudicationInput, AdjudicationRequest}
import scholarchain.entityresolution.features.WorkFeatureInput
import scholarchain.entityresolution.scoring.{Decider, PairDecision, PairEvidence, ScoringPolicy}

object LlmTestSupport:

  val Digest = "357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b"

  def llm(endpoint: String = "http://127.0.0.1:11434"): LlmAdjudicationConfig =
    LlmAdjudicationConfig(
      endpoint = endpoint,
      model = "qwen2.5:3b",
      modelDigest = Digest,
      numCtx = 2048,
      numPredict = 200,
      temperature = 0.0,
      seed = 441,
      requestTimeoutMs = 2000,
      maxAdjudicationsPerRun = 300,
      cacheDir = "target/test-cache",
      promptFieldTokenBudget = 64
    )

  /** The `er-v1` policy at the Phase 5 thresholds. */
  val Policy: ScoringPolicy =
    ScoringPolicy.of("er-v1", 0.93, 0.35, 0.65, 0.93).fold(e => sys.error(e.mkString), identity)

  val Sources: Vector[SourceRef] = Vector(
    SourceRef(SourceType.CROSSREF, "10.5555/t.1", "s"),
    SourceRef(SourceType.DBLP, "conf/t/T1", "s")
  )

  /** An LLM-eligible work decision and its adjudication request. */
  def bandRequest(
      cfg: LlmAdjudicationConfig = llm(),
      target: String = "doi:10.5555/t.1"
  ): (PairDecision, AdjudicationRequest) =
    val ev = PairEvidence(
      MatchEntityKind.WORK,
      MatchRefKind.SOURCE_RECORD,
      "CROSSREF:10.5555/t.1",
      MatchRefKind.WORK,
      target,
      "mf-v3",
      Map(
        "title_jaro_winkler" -> 0.95,
        "title_token_jaccard" -> 0.8,
        "year_difference" -> 1.0,
        "author_jaccard" -> 0.5,
        "shared_venue" -> 1.0
      ),
      Sources
    )
    val d = Decider.decide(Policy, ev).fold(e => sys.error(e.mkString), identity)
    assert(d.llmEligible, d)
    val input = AdjudicationInput.WorkPair(
      WorkFeatureInput(
        ev.sourceId,
        "Graph Embeddings",
        Some(2024),
        None,
        None,
        None,
        None,
        None,
        Seq("A B")
      ),
      WorkFeatureInput(
        target,
        "Graph embeddings",
        Some(2023),
        None,
        None,
        None,
        None,
        None,
        Seq("A B")
      )
    )
    (d, AdjudicationRequest.build(d, input, cfg).fold(e => sys.error(e.mkString), identity))

  def validResponse(r: AdjudicationRequest, decision: String = "ACCEPT"): String =
    val reason = if decision == "ACCEPT" then "CONSISTENT_TITLE_AND_AUTHORS" else "DIFFERENT_WORK"
    s"""{"leftId":"${r.leftId}","rightId":"${r.rightId}","decision":"$decision",""" +
      s""""citedFields":["title"],"reasonCode":"$reason","confidence":0.9}"""

  // ---- Hadoop Snappy encoding (literal-only raw Snappy; for test inputs) -------------------

  private def varint(n: Int, out: ByteArrayOutputStream): Unit =
    var v = n
    while v >= 0x80 do
      out.write((v & 0x7f) | 0x80)
      v >>>= 7
    out.write(v)

  def rawSnappyLiteral(data: Array[Byte]): Array[Byte] =
    val out = new ByteArrayOutputStream()
    varint(data.length, out)
    data.grouped(60).foreach { g =>
      out.write((g.length - 1) << 2)
      out.write(g)
    }
    out.toByteArray

  private def int(n: Int, out: ByteArrayOutputStream): Unit =
    out.write(n >>> 24); out.write(n >>> 16); out.write(n >>> 8); out.write(n)

  /** Hadoop block stream of `text`, one block per `blockSize` bytes, `chunks` chunks per block. */
  def hadoopSnappy(text: String, blockSize: Int = 1 << 16, chunks: Int = 1): Array[Byte] =
    val out = new ByteArrayOutputStream()
    text.getBytes(StandardCharsets.UTF_8).grouped(blockSize).foreach { block =>
      int(block.length, out)
      val per = math.max(1, (block.length + chunks - 1) / chunks)
      block.grouped(per).foreach { c =>
        val raw = rawSnappyLiteral(c)
        int(raw.length, out)
        out.write(raw)
      }
    }
    out.toByteArray

  def writePart(dir: Path, name: String, lines: Seq[String]): Path =
    Files.createDirectories(dir)
    val p = dir.resolve(name)
    Files.write(p, hadoopSnappy(lines.map(_ + "\n").mkString, blockSize = 700, chunks = 2))
    p

  // ---- fake Ollama server on the loopback interface ---------------------------------------

  final class FakeOllama(
      var servedDigest: String = Digest,
      var chatStatus: Int = 200,
      var chatContent: String => String = _ => "{}",
      var chatDelayMs: Long = 0,
      var redirectChat: Boolean = false
  ):
    val server: HttpServer =
      HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val tags = new AtomicInteger(0)
    val chats = new AtomicInteger(0)
    val redirectTargetHits = new AtomicInteger(0)
    val inFlight = new AtomicInteger(0)
    val maxInFlight = new AtomicInteger(0)
    @volatile var lastChatBody: String = ""
    server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8))

    private def reply(ex: HttpExchange, status: Int, body: String): Unit =
      val b = body.getBytes(StandardCharsets.UTF_8)
      ex.sendResponseHeaders(status, if b.isEmpty then -1 else b.length.toLong)
      if b.nonEmpty then ex.getResponseBody.write(b)
      ex.close()

    server.createContext(
      "/api/tags",
      ex => {
        tags.incrementAndGet()
        reply(
          ex,
          200,
          s"""{"models":[{"name":"qwen2.5:3b","model":"qwen2.5:3b","digest":"$servedDigest"}]}"""
        )
      }
    )
    server.createContext(
      "/api/chat",
      ex => {
        chats.incrementAndGet()
        val now = inFlight.incrementAndGet()
        maxInFlight.accumulateAndGet(now, math.max)
        try
          lastChatBody = new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
          if chatDelayMs > 0 then Thread.sleep(chatDelayMs)
          if redirectChat then
            ex.getResponseHeaders.add("Location", s"http://127.0.0.1:$port/elsewhere")
            reply(ex, 302, "")
          else
            val content = ujson.Str(chatContent(lastChatBody)).render()
            reply(
              ex,
              chatStatus,
              s"""{"model":"qwen2.5:3b","message":{"role":"assistant","content":$content},""" +
                s""""done":true,"done_reason":"stop","prompt_eval_count":321,"eval_count":45}"""
            )
        finally inFlight.decrementAndGet()
      }
    )
    server.createContext(
      "/elsewhere",
      ex => {
        redirectTargetHits.incrementAndGet()
        reply(ex, 200, "{}")
      }
    )
    server.start()

    def port: Int = server.getAddress.getPort
    def endpoint: String = s"http://127.0.0.1:$port"
    def stop(): Unit = server.stop(0)
