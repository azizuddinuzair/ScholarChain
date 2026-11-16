package scholarchain.entityresolutionllm.smoke

import java.net.InetAddress
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.config.{ConfigKeys, ConfigLoader, ScholarChainConfig}
import scholarchain.entityresolution.adjudication.{
  Adjudication,
  AdjudicationReply,
  AdjudicationRequest
}
import scholarchain.entityresolution.scoring.{Decider, MatchDecisions, ScoringPolicy}
import scholarchain.entityresolutionllm.cache.{AdjudicationCacheStore, CachingAdjudicationPort}
import scholarchain.entityresolutionllm.ollama.{LoopbackEndpoint, OllamaAdapter}

/** The live client smoke test: at most [[MaxLiveCalls]] adjudication calls through the Ollama
  * adapter, on [[SyntheticPairs]] only.
  *
  * Steps, printed as they happen:
  *   1. Refusals that use no adjudication call: a wrong pinned digest (one `/api/tags` request, no
  *      chat request); a non-loopback endpoint refused by `core` configuration validation, by
  *      [[LoopbackEndpoint]], and by the adapter (no network use); and a loopback host name that
  *      resolves to a non-loopback address (no network use).
  *   1. Pass 1: the three synthetic pairs through the caching port: digest check, one chat call per
  *      pair, the cache file written before the response is used, the response validated and
  *      applied.
  *   1. Pass 2: a new adapter and caching port over the same cache directory: every pair is served
  *      from the cache with zero calls and the same outcomes.
  *
  * The cache directory must be under a `target` directory and must not exist yet (the committed
  * adjudication cache is never used for synthetic pairs). The adapter's budget is capped at
  * [[MaxLiveCalls]] whatever the configuration says.
  */
object OllamaSmoke:

  val MaxLiveCalls = 3

  private def line(s: String): Unit = println(s)

  def main(args: Array[String]): Unit =
    val cacheDir = args.toSeq match
      case Seq("--cache-dir", d) => Paths.get(d)
      case _                     =>
        System.err.println("usage: OllamaSmoke --cache-dir target/<dir>")
        sys.exit(2)
    if !cacheDir.toAbsolutePath.normalize.iterator.asScala.exists(_.toString == "target") then
      sys.error(s"$cacheDir is not under a target directory")
    if Files.exists(cacheDir) then sys.error(s"$cacheDir already exists")
    val config = ConfigLoader.loadFromProcessEnvironment() match
      case Right(c) => c
      case Left(es) => sys.error(es.map(_.message).mkString("; "))
    run(config, cacheDir)

  def run(config: ScholarChainConfig, cacheDir: Path): Unit =
    val llm = config.entityResolution.llm.copy(maxAdjudicationsPerRun = MaxLiveCalls)
    val policy =
      ScoringPolicy.fromConfig(config.entityResolution).fold(e => sys.error(e.mkString), identity)
    line(s"pinned model: ${llm.model}@${llm.modelDigest}; endpoint ${llm.endpoint}")
    line(
      s"policy ${policy.policyVersion}: accept ${policy.acceptThreshold}, reject " +
        s"${policy.rejectThreshold}, LLM band [${policy.llmBandMin}, ${policy.llmBandMax}]"
    )

    val pairs = SyntheticPairs.all.map { p =>
      val d = Decider.decide(policy, p.evidence).fold(e => sys.error(e.mkString), identity)
      if !d.llmEligible then sys.error(s"synthetic pair '${p.name}' is not LLM-eligible: $d")
      (p, d)
    }

    // ---- 1. refusals ------------------------------------------------------------------------
    line("\n== refusal: wrong pinned digest")
    val wrongLlm = llm.copy(modelDigest = "0" * 64)
    val wrong = new OllamaAdapter(wrongLlm)
    val (p0, d0) = pairs.head
    val wrongReq =
      AdjudicationRequest.build(d0, p0.input, wrongLlm).fold(e => sys.error(e.mkString), identity)
    val wrongReply = wrong.adjudicate(wrongReq)
    line(s"reply: $wrongReply; served digest seen: ${wrong.calls.flatMap(_.servedDigest).mkString}")
    line(s"digest checks (/api/tags): ${wrong.digestChecks}; chat calls: ${wrong.chatCalls}")
    require(
      wrongReply == AdjudicationReply.Unavailable(
        scholarchain.entityresolution.adjudication.UnavailableReason.DIGEST_MISMATCH
      ) && wrong.chatCalls == 0
    )

    line("\n== refusal: non-loopback endpoint")
    val bad = "http://192.0.2.10:11434"
    val conf = cacheDir.resolveSibling(cacheDir.getFileName.toString + "-nonloopback.conf")
    Files.createDirectories(conf.getParent)
    val text = Files.readString(Paths.get(ConfigKeys.DefaultConfigFile))
    val marker = s"endpoint = \"${llm.endpoint}\""
    require(text.contains(marker), "config endpoint line not found")
    Files.writeString(conf, text.replace(marker, s"endpoint = \"$bad\""))
    ConfigLoader.load(
      Map(ConfigKeys.ConfigFileEnvVar -> conf.toAbsolutePath.toString),
      Paths.get("").toAbsolutePath
    ) match
      case Left(es) =>
        line("core configuration validation: REFUSED")
        es.filter(_.message.contains("endpoint")).foreach(e => line(s"  ${e.message}"))
      case Right(_) => sys.error("core configuration accepted a non-loopback endpoint")
    line(s"LoopbackEndpoint.check($bad): ${LoopbackEndpoint.check(bad)}")
    val adapterRefusal =
      try
        new OllamaAdapter(llm.copy(endpoint = bad))
        "ACCEPTED"
      catch case NonFatal(e) => s"REFUSED (${e.getMessage})"
    line(s"OllamaAdapter($bad): $adapterRefusal")
    val rebound: String => Seq[InetAddress] = _ => Seq(InetAddress.getByName("192.0.2.10"))
    line(
      "localhost resolving to 192.0.2.10: " +
        LoopbackEndpoint.check("http://localhost:11434", rebound)
    )
    require(adapterRefusal.startsWith("REFUSED"))

    // ---- 2. pass 1 --------------------------------------------------------------------------
    line(s"\n== pass 1: live calls through the caching port (cache: $cacheDir)")
    val store = new AdjudicationCacheStore(cacheDir)
    val adapter1 = new OllamaAdapter(llm)
    val port1 = new CachingAdjudicationPort(store, adapter1)
    val results1 = pairs.map((p, d) => adjudicate(policy, llm, port1, p, d))
    line(
      s"chat calls: ${adapter1.chatCalls}; digest checks (/api/tags): ${adapter1.digestChecks}; " +
        s"cache hits: ${port1.cacheHits}; misses: ${port1.cacheMisses}"
    )
    adapter1.calls.foreach { c =>
      line(
        s"  call ${c.cacheKeyId.take(12)}: ${c.outcome} served=${c.servedDigest.getOrElse("-")} " +
          s"http=${c.httpStatus.getOrElse("-")} estimatedPromptTokens=${c.estimatedPromptTokens} " +
          s"prompt_eval_count=${c.promptEvalCount.getOrElse("-")} eval_count=${c.evalCount.getOrElse("-")} " +
          s"done_reason=${c.doneReason.getOrElse("-")}"
      )
    }
    line("cache files:")
    store.entryFiles.foreach(f => line(s"  $f (${Files.size(f)} bytes)"))
    require(adapter1.chatCalls <= MaxLiveCalls)

    // ---- 3. pass 2 --------------------------------------------------------------------------
    line("\n== pass 2: rerun from the cache (new adapter and port)")
    val adapter2 = new OllamaAdapter(llm)
    val port2 = new CachingAdjudicationPort(new AdjudicationCacheStore(cacheDir), adapter2)
    val results2 = pairs.map((p, d) => adjudicate(policy, llm, port2, p, d))
    line(
      s"chat calls: ${adapter2.chatCalls}; digest checks (/api/tags): ${adapter2.digestChecks}; " +
        s"cache hits: ${port2.cacheHits}; misses: ${port2.cacheMisses}"
    )
    line(s"same outcomes as pass 1: ${results1 == results2}")
    line(
      s"total live chat calls in this run: ${wrong.chatCalls + adapter1.chatCalls + adapter2.chatCalls}"
    )

  private def adjudicate(
      policy: ScoringPolicy,
      llm: scholarchain.core.config.LlmAdjudicationConfig,
      port: CachingAdjudicationPort,
      p: SyntheticPairs.Pair,
      d: scholarchain.entityresolution.scoring.PairDecision
  ): String =
    val req = AdjudicationRequest.build(d, p.input, llm).fold(e => sys.error(e.mkString), identity)
    val reply = port.adjudicate(req)
    val interpreted = Adjudication.interpret(req, reply)
    val applied =
      Adjudication
        .applyOutcome(policy, d, req, interpreted)
        .fold(e => sys.error(e.mkString), identity)
    val record = MatchDecisions.toRecord(applied, "2026-11-16T00:00:00Z", "sc:run:" + "0" * 64)
    val summary =
      s"${p.name}: score ${d.score.map(s => f"$s%.3f").getOrElse("-")} -> ${applied.outcome} " +
        s"via ${applied.path}, confidence ${applied.confidence}; reasons " +
        applied.reasonCodes.filter(_.startsWith("LLM")).mkString("|") +
        s"; match-decision-v4 valid: ${record.isRight}"
    line(
      s"  [${req.cacheKey.id.take(12)}] estimated prompt tokens ${req.prompt.estimatedTokens}; $summary"
    )
    summary
