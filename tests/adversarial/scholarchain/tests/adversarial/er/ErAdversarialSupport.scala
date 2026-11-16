package scholarchain.tests.adversarial.er

import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.atomic.AtomicInteger

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scholarchain.core.config.{ConfigKeys, ConfigLoader, LlmAdjudicationConfig}
import scholarchain.core.model.{MatchEntityKind, MatchRefKind, SourceRef, SourceType}
import scholarchain.entityresolution.adjudication.*
import scholarchain.entityresolution.features.ResearcherFeatureInput
import scholarchain.entityresolution.scoring.*

/** Shared values for the Phase 5 entity-resolution adversarial suites (test-engineer). Policy and
  * LLM settings come from the real configuration files (`config/local-placeholders.conf`, which
  * includes `config/scholarchain.conf`), so these tests follow the configured thresholds and pins.
  * No suite here calls a real model: every network test uses a fake server on 127.0.0.1.
  */
object ErAdversarialSupport:

  /** The repository root (the forked test JVM starts in `tests/`). */
  lazy val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("config/scholarchain.conf")))
      .getOrElse(throw new IllegalStateException("repository root not found"))

  /** The configuration as the step 5 runner loads it (no AWS values needed). */
  lazy val config =
    ConfigLoader
      .load(Map(ConfigKeys.ConfigFileEnvVar -> "config/local-placeholders.conf"), repoRoot)
      .fold(e => sys.error(e.map(_.message).mkString("; ")), identity)

  lazy val Policy: ScoringPolicy =
    ScoringPolicy.fromConfig(config.entityResolution).fold(e => sys.error(e.mkString), identity)

  lazy val Llm: LlmAdjudicationConfig = config.entityResolution.llm

  /** The human-pinned digest (Session B decision 1), written out independently of the config. */
  val PinnedDigest = "357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b"

  val RunId: String = "sc:run:" + "cd" * 32
  val DecidedAt = "2026-11-16T00:00:00Z"

  val MentionA: String = "sc:mention:" + "a" * 64
  val MentionB: String = "sc:mention:" + "b" * 64

  val ResearcherSources: Vector[SourceRef] = Vector(
    SourceRef(SourceType.DBLP, "conf/x/Wang20", "2026-11-01"),
    SourceRef(SourceType.DBLP, "journals/y/Wang21", "2026-11-01")
  )

  val WorkSources: Vector[SourceRef] = Vector(
    SourceRef(SourceType.CROSSREF, "10.5555/adv.1", "2026-11-01"),
    SourceRef(SourceType.DBLP, "conf/adv/A1", "2026-11-01")
  )

  def researcherEvidence(features: Map[String, Double], fs: String = "mf-v3"): PairEvidence =
    PairEvidence(
      MatchEntityKind.RESEARCHER,
      MatchRefKind.MENTION,
      MentionA,
      MatchRefKind.MENTION,
      MentionB,
      fs,
      features,
      ResearcherSources
    )

  def workEvidence(features: Map[String, Double], fs: String = "mf-v3"): PairEvidence =
    PairEvidence(
      MatchEntityKind.WORK,
      MatchRefKind.SOURCE_RECORD,
      "CROSSREF:10.5555/adv.1",
      MatchRefKind.WORK,
      "doi:10.5555/adv.1",
      fs,
      features,
      WorkSources
    )

  def decide(ev: PairEvidence, policy: ScoringPolicy = Policy): PairDecision =
    Decider.decide(policy, ev).fold(e => throw new AssertionError(e.mkString("; ")), identity)

  /** Identical full names with no corroborating feature at all: name-only evidence. */
  val NameOnly: Map[String, Double] = Map(
    "name_jaro_winkler" -> 1.0,
    "name_token_jaccard" -> 1.0,
    "family_name_equal" -> 1.0,
    "given_names_compatible" -> 1.0,
    "initials_equal" -> 1.0,
    "initials_prefix_compatible" -> 1.0
  )

  def researcherInput(id: String, coauthors: Seq[String]): ResearcherFeatureInput =
    ResearcherFeatureInput(
      id,
      "Wei Wang",
      None,
      None,
      None,
      Seq("Tsinghua University"),
      coauthors,
      Seq("ICDE"),
      Seq(2020)
    )

  /** An LLM-eligible researcher decision (name-only evidence, capped into the LLM band) and its
    * request.
    */
  def bandRequest(llm: LlmAdjudicationConfig = Llm): (PairDecision, AdjudicationRequest) =
    val d = decide(researcherEvidence(NameOnly))
    assert(d.llmEligible, s"fixture is not LLM-eligible: $d")
    val input = AdjudicationInput.ResearcherPair(
      researcherInput(MentionA, Seq("Jian Pei")),
      researcherInput(MentionB, Seq("Xuemin Lin"))
    )
    val req = AdjudicationRequest.build(d, input, llm).fold(e => sys.error(e.mkString), identity)
    (d, req)

  /** A schema-valid response body for `r`, with members overridable as raw JSON text. */
  def response(r: AdjudicationRequest, overrides: (String, String)*): String =
    val base = Vector(
      "leftId" -> ujson.Str(r.leftId).render(),
      "rightId" -> ujson.Str(r.rightId).render(),
      "decision" -> "\"ACCEPT\"",
      "citedFields" -> "[\"name\",\"coauthors\"]",
      "reasonCode" -> "\"CONSISTENT_NAME_AND_CONTEXT\"",
      "confidence" -> "0.95"
    )
    val o = overrides.toMap
    val keys = base.map(_._1) ++ o.keys.filterNot(base.map(_._1).contains).toVector.sorted
    keys
      .flatMap(k => o.get(k).orElse(base.toMap.get(k)).filter(_ != null).map(v => s""""$k":$v"""))
      .mkString("{", ",", "}")

  /** A port test double: answers every request with `reply` and counts the calls. */
  final class ScriptedPort(reply: AdjudicationRequest => AdjudicationReply)
      extends AdjudicationPort:
    val calls = new AtomicInteger(0)
    def adjudicate(request: AdjudicationRequest): AdjudicationReply =
      calls.incrementAndGet()
      reply(request)

  /** A fake Ollama server on 127.0.0.1 (ephemeral port). */
  final class FakeOllama(
      @volatile var servedDigest: String = PinnedDigest,
      @volatile var tagsBody: Option[String] = None,
      @volatile var tagsStatus: Int = 200,
      @volatile var tagsLocation: Option[String] = None,
      @volatile var chatStatus: Int = 200,
      @volatile var chatLocation: Option[String] = None,
      @volatile var chatDelayMs: Long = 0,
      @volatile var chatContent: String = "{}"
  ):
    val server: HttpServer =
      HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val tags = new AtomicInteger(0)
    val chats = new AtomicInteger(0)
    val otherHits = new AtomicInteger(0)
    server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4))

    private def reply(ex: HttpExchange, status: Int, body: String): Unit =
      val b = body.getBytes(StandardCharsets.UTF_8)
      ex.sendResponseHeaders(status, if b.isEmpty then -1 else b.length.toLong)
      if b.nonEmpty then ex.getResponseBody.write(b)
      ex.close()

    server.createContext(
      "/api/tags",
      ex => {
        tags.incrementAndGet()
        tagsLocation.foreach(l => ex.getResponseHeaders.add("Location", l))
        val body = tagsBody.getOrElse(
          s"""{"models":[{"name":"qwen2.5:3b","model":"qwen2.5:3b","digest":"$servedDigest"}]}"""
        )
        reply(ex, tagsStatus, body)
      }
    )
    server.createContext(
      "/api/chat",
      ex => {
        chats.incrementAndGet()
        ex.getRequestBody.readAllBytes()
        if chatDelayMs > 0 then Thread.sleep(chatDelayMs)
        chatLocation.foreach(l => ex.getResponseHeaders.add("Location", l))
        val content = ujson.Str(chatContent).render()
        reply(
          ex,
          chatStatus,
          s"""{"model":"qwen2.5:3b","message":{"role":"assistant","content":$content},""" +
            s""""done":true,"done_reason":"stop"}"""
        )
      }
    )
    server.createContext(
      "/",
      ex => {
        otherHits.incrementAndGet()
        reply(ex, 200, s"""{"models":[{"name":"qwen2.5:3b","digest":"$PinnedDigest"}]}""")
      }
    )
    server.start()

    def port: Int = server.getAddress.getPort
    def endpoint: String = s"http://127.0.0.1:$port"
    def stop(): Unit = server.stop(0)
