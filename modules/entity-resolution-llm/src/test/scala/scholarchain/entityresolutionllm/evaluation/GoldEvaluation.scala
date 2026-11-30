package scholarchain.entityresolutionllm.evaluation

import java.io.{BufferedReader, InputStreamReader}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.zip.GZIPInputStream

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.{ConfigKeys, ConfigLoader, ScholarChainConfig}
import scholarchain.core.model.{
  MatchDecision,
  MatchEntityKind,
  MatchOutcome,
  MatchPath,
  RunManifest
}
import scholarchain.core.wire.Wire
import scholarchain.entityresolution.adjudication.{
  Adjudication,
  AdjudicationOutcome,
  AdjudicationPort,
  AdjudicationPrompt,
  AdjudicationReply,
  AdjudicationRequest,
  LlmDecision,
  ResponseSchema,
  UnavailableReason
}
import scholarchain.entityresolution.ids.ExactIdRules
import scholarchain.entityresolution.scoring.{
  CandidatePairId,
  Corroboration,
  Decider,
  PairDecision,
  ScoringPolicy,
  ScoringRules
}
import scholarchain.entityresolutionllm.cache.{AdjudicationCacheStore, CachingAdjudicationPort}
import scholarchain.entityresolutionllm.io.Csv
import scholarchain.entityresolutionllm.ollama.OllamaAdapter
import scholarchain.entityresolutionllm.runner.{AdjudicationInputs, DecisionRunner, ReviewFiles}

/** The Phase 5 gold-set evaluation harness (test code only; gold-label rule in `CLAUDE.md`). Run
  * with `entityResolutionLlm/Test/runMain
  * scholarchain.entityresolutionllm.evaluation.GoldEvaluation --repo-root <dir> --mode <mode>`.
  *
  * Every mode first checks: the committed configuration `config/local-placeholders.conf` (loaded
  * with no environment override) hashes to the run manifest's `configHash`; the run is the review
  * queue's ER run, under policy `er-v1` and the current scoring rules; the prompt file's
  * instruction and response schema equal what the adapter sends; and `gold-labels.csv` is valid.
  *
  * Modes:
  *   - `validate`: only the checks.
  *   - `split`: writes the dev/test split to `target/phase-05-eval/` (copied to
  *     `evaluation/entity-resolution/splits/` by the owner with the Write tool).
  *   - `adjudicate --max-live-calls <n>`: adjudicates the gold pairs whose system decision is
  *     PROBABILISTIC, UNRESOLVED, and LLM-eligible, through the cache in the configured `cacheDir`
  *     and the Ollama adapter. Requests carry only the pair's records: this mode reads the gold
  *     pair IDs, never a label or a note, into the request path. It stops before any call when the
  *     uncached pairs exceed `n` (at most 150).
  *   - `evaluate --split dev|test`: metrics for one split, with LLM outcomes recomputed from the
  *     cache only (no network port). `test` needs `--single-test-use confirmed` and the dev metrics
  *     written first.
  *   - `errors [--examples <n>]` (Phase 16 group 1): recomputes both splits from the cache only,
  *     checks them against the committed Phase 5 metrics, and writes error classes
  *     (`ErrorAnalysis`), classified rows, and run-level counts to `target/phase-16-eval/` (copied
  *     to `evaluation/entity-resolution/raw/group-1/` by the owner with the Write tool). Runs only
  *     after the single test use is recorded; chooses no parameter.
  */
object GoldEvaluation:

  val GoldFile = "evaluation/entity-resolution/gold-labels.csv"
  val QueueFile = "evaluation/entity-resolution/review-queue.csv"
  val MappingFile = "evaluation/entity-resolution/review-queue-system-decisions.csv"
  val QueueManifestFile = "evaluation/entity-resolution/review-queue-manifest.json"
  val PromptFile = "prompts/entity-resolution/adjudicate-v1.md"
  val SplitFile = "evaluation/entity-resolution/splits/phase-05-split.csv"
  val ConfigFile = "config/local-placeholders.conf"
  val OutDir = "target/phase-05-eval"
  val ExpectedGoldRows = 200
  val SessionLiveCallCap = 150

  final class EvalFailure(msg: String) extends RuntimeException(msg)
  private def fail(msg: String): Nothing = throw new EvalFailure(msg)
  private def say(s: String): Unit = println(s)

  // ---- checked context ------------------------------------------------------------------------

  final case class Context(
      root: Path,
      config: ScholarChainConfig,
      policy: ScoringPolicy,
      configHash: String,
      erRunId: String,
      inputRunId: String,
      erRunDir: Path,
      pipelineRunDir: Path,
      queue: Map[String, Map[String, String]],
      mapping: Map[String, Map[String, String]],
      gold: Vector[GoldRow]
  )

  private def read(root: Path, rel: String): String =
    Files.readString(root.resolve(rel), StandardCharsets.UTF_8)

  private def byPair(what: String, text: String): Map[String, Map[String, String]] =
    val rs = EvalCsv.records(text).fold(e => fail(s"$what: $e"), identity)
    val m = rs.map(r => r("candidate_pair_id") -> r).toMap
    if m.size != rs.size then fail(s"$what: duplicate candidate_pair_id")
    m

  /** The fenced block that follows `heading` in a Markdown text. */
  def fencedBlockAfter(md: String, heading: String, fence: String): Option[String] =
    val lines = md.split("\n", -1).toVector.map(_.stripSuffix("\r"))
    val start = lines.indexWhere(_.trim == heading)
    if start < 0 then None
    else
      val open = lines.indexWhere(_.trim == "```" + fence, start + 1)
      val close = if open < 0 then -1 else lines.indexWhere(_.trim == "```", open + 1)
      Option.when(open >= 0 && close > open)(lines.slice(open + 1, close).mkString("\n"))

  /** Work order step 2: the prompt file equals what the adapter sends. */
  def checkPrompt(
      root: Path,
      sample: Option[(OllamaAdapter, AdjudicationRequest)]
  ): Vector[String] =
    val md = read(root, PromptFile)
    val instruction = fencedBlockAfter(md, "## Instruction", "text")
    val schema = fencedBlockAfter(md, "## Response schema", "json")
    val base = Vector(
      Option.when(instruction.isEmpty)("prompt file: no instruction block"),
      Option.when(instruction.exists(_ != AdjudicationPrompt.Instruction))(
        "prompt file instruction differs from AdjudicationPrompt.Instruction"
      ),
      Option.when(schema.isEmpty)("prompt file: no response schema block"),
      Option.when(schema.exists(s => ujson.read(s) != ujson.read(ResponseSchema.Json)))(
        "prompt file response schema differs from ResponseSchema.Json"
      )
    ).flatten
    val sent = sample.toVector.flatMap { (adapter, req) =>
      val body = ujson.read(adapter.chatBody(req))
      Vector(
        Option.when(instruction.exists(_ != body("messages")(0)("content").str))(
          "the system message the adapter sends differs from the prompt file"
        ),
        Option.when(schema.exists(s => ujson.read(s) != body("format")))(
          "the format the adapter sends differs from the prompt file's schema"
        ),
        Option.when(body("messages")(1)("content").str != req.prompt.user)(
          "the user message the adapter sends is not the rendered INPUT"
        )
      ).flatten
    }
    base ++ sent

  def load(root: Path): Context =
    val config = ConfigLoader
      .load(Map(ConfigKeys.ConfigFileEnvVar -> ConfigFile), root)
      .fold(es => fail("configuration refused: " + es.map(_.message).mkString("; ")), identity)
    val policy =
      ScoringPolicy.fromConfig(config.entityResolution).fold(e => fail(e.mkString("; ")), identity)
    val qm = ujson.read(read(root, QueueManifestFile))
    val erRunId = qm("erRunId").str
    val inputRunId = qm("inputRunId").str
    val erRunDir =
      root.resolve("target/er-decisions").resolve("run=" + erRunId.stripPrefix("sc:run:"))
    val rm = Wire
      .decode[RunManifest](Files.readString(erRunDir.resolve("run-manifest.json")))
      .fold(e => fail(s"ER run manifest: ${e.map(_.message).mkString("; ")}"), identity)
    val configHash = DecisionRunner.configHash(config)
    val problems = Vector(
      Option.when(rm.runId != erRunId)(s"run manifest runId ${rm.runId} is not $erRunId"),
      Option.when(rm.configHash != configHash)(
        s"run manifest configHash ${rm.configHash} differs from the committed config's $configHash"
      ),
      Option.when(rm.policyVersions.get("entityResolution") != Some(policy.policyVersion))(
        s"run policy ${rm.policyVersions.get("entityResolution")} is not ${policy.policyVersion}"
      ),
      Option.when(rm.policyVersions.get("scoringRules") != Some(ScoringRules.Version))(
        s"run scoring rules ${rm.policyVersions.get("scoringRules")} are not ${ScoringRules.Version}"
      ),
      Option.when(policy.policyVersion != "er-v1")(s"policy is ${policy.policyVersion}, not er-v1")
    ).flatten
    if problems.nonEmpty then fail(problems.mkString("\n"))
    val snapRoot = root.resolve("target/scholarchain-local")
    val runName = "run=" + inputRunId.stripPrefix("sc:run:")
    val pipelineRunDir = Files
      .list(snapRoot)
      .iterator
      .asScala
      .map(_.resolve(runName))
      .find(Files.isDirectory(_))
      .getOrElse(fail(s"pipeline run $runName not found under $snapRoot"))
    val queue = byPair("review-queue.csv", read(root, QueueFile))
    val mapping = byPair("review-queue-system-decisions.csv", read(root, MappingFile))
    mapping.values.find(_("er_run_id") != erRunId).foreach { r =>
      fail(s"mapping row ${r("queue_row")} is of ER run ${r("er_run_id")}")
    }
    val gold = GoldSet
      .validate(read(root, GoldFile), queue.keySet, ExpectedGoldRows)
      .fold(
        es => fail("gold-labels.csv invalid (BLOCKED-ON human):\n" + es.mkString("\n")),
        identity
      )
    gold
      .find(g => !mapping.contains(g.pairId))
      .foreach(g => fail(s"${g.pairId} has no mapping row"))
    val promptProblems = checkPrompt(root, None)
    if promptProblems.nonEmpty then fail(promptProblems.mkString("\n"))
    Context(
      root,
      config,
      policy,
      configHash,
      erRunId,
      inputRunId,
      erRunDir,
      pipelineRunDir,
      queue,
      mapping,
      gold
    )

  // ---- decisions and adjudication -------------------------------------------------------------

  private def isEligible(m: Map[String, String]): Boolean =
    m("match_path") == "PROBABILISTIC" && m("decision") == "UNRESOLVED" && m(
      "llm_eligible"
    ) == "true"

  /** The ER run's decisions of `ids`, re-decided from their recorded evidence and checked. */
  def decisions(ctx: Context, ids: Set[String]): Map[String, PairDecision] =
    val kinds = ids.map(ctx.mapping(_)("entity_kind").toLowerCase(java.util.Locale.ROOT))
    val found = scala.collection.mutable.Map.empty[String, PairDecision]
    for kind <- kinds.toVector.sorted do
      val file = ctx.erRunDir.resolve(s"match-decision-v4/$kind/unresolved.jsonl.gz")
      val in = new BufferedReader(
        new InputStreamReader(
          new GZIPInputStream(Files.newInputStream(file), 1 << 16),
          StandardCharsets.UTF_8
        )
      )
      try
        in.lines.iterator.asScala.foreach { line =>
          val md = Wire
            .decode[MatchDecision](line)
            .fold(e => fail(s"$file: ${e.map(_.message).mkString("; ")}"), identity)
          val ev = AdjudicationInputs.evidenceOf(md)
          val id = CandidatePairId.of(ev)
          if ids.contains(id) then
            val d =
              Decider.decide(ctx.policy, ev).fold(e => fail(s"$id: ${e.mkString("; ")}"), identity)
            val recorded = md.features.get(Decider.DecisionScoreKey)
            if d.outcome != md.decision || d.path != md.matchPath || d.score != recorded ||
              !d.llmEligible
            then fail(s"$id: re-decided $d differs from the recorded decision")
            found(id) = d
        }
      finally in.close()
    val missing = ids -- found.keySet
    if missing.nonEmpty then fail(s"decisions not found: ${missing.toVector.sorted.mkString(", ")}")
    found.toMap

  /** An adjudication port that never uses the network (cache-only recomputation). */
  final class OfflinePort extends AdjudicationPort:
    var asked = 0
    def adjudicate(request: AdjudicationRequest): AdjudicationReply =
      asked += 1
      AdjudicationReply.Unavailable(UnavailableReason.TRANSPORT_ERROR)

  final case class Adjudicated(
      pairId: String,
      before: PairDecision,
      request: Option[AdjudicationRequest],
      result: LlmResult,
      after: PairDecision,
      millis: Long,
      cacheHit: Boolean
  )

  def result(policy: ScoringPolicy, o: AdjudicationOutcome): LlmResult = o match
    case AdjudicationOutcome.NotAnswered(r) => LlmResult("UNAVAILABLE", None, false, r.toString)
    case AdjudicationOutcome.Invalid(vs)    =>
      LlmResult("INVALID", None, false, vs.map(_.code).distinct.mkString("|"))
    case AdjudicationOutcome.Valid(r) =>
      val applied = r.decision != LlmDecision.ABSTAIN &&
        r.confidence >= policy.definition.llmMinConfidence
      LlmResult(
        r.decision.toString,
        Some(r.confidence),
        applied,
        s"${r.reasonCode}; cited ${r.citedFields.mkString("|")}"
      )

  def requests(
      ctx: Context,
      ds: Map[String, PairDecision]
  ): Map[String, Either[String, AdjudicationRequest]] =
    val ix = ReviewFiles.index(DecisionRunner.Inputs(ctx.pipelineRunDir), ds.values.toVector)
    ds.map { (id, d) =>
      id -> AdjudicationInputs
        .of(d, ix, ctx.config.pipeline.giantTeamThreshold)
        .flatMap(in =>
          AdjudicationRequest
            .build(d, in, ctx.config.entityResolution.llm)
            .left
            .map(_.mkString("; "))
        )
    }

  def adjudicateAll(
      ctx: Context,
      ds: Map[String, PairDecision],
      reqs: Map[String, Either[String, AdjudicationRequest]],
      port: CachingAdjudicationPort
  ): Vector[Adjudicated] =
    ds.keySet.toVector.sorted.map { id =>
      val d = ds(id)
      reqs(id) match
        case Left(why) =>
          Adjudicated(id, d, None, LlmResult("NOT_BUILT", None, false, why), d, 0L, false)
        case Right(req) =>
          val hits0 = port.cacheHits
          val t0 = System.nanoTime
          val reply = port.adjudicate(req)
          val ms = (System.nanoTime - t0) / 1000000L
          val outcome = Adjudication.interpret(req, reply)
          val after = Adjudication
            .applyOutcome(ctx.policy, d, req, outcome)
            .fold(e => fail(s"$id: ${e.mkString("; ")}"), identity)
          Adjudicated(
            id,
            d,
            Some(req),
            result(ctx.policy, outcome),
            after,
            ms,
            port.cacheHits > hits0
          )
    }

  private def store(ctx: Context): AdjudicationCacheStore =
    new AdjudicationCacheStore(ctx.root.resolve(ctx.config.entityResolution.llm.cacheDir))

  private def out(ctx: Context, name: String, text: String): Path =
    val p = ctx.root.resolve(OutDir).resolve(name)
    Files.createDirectories(p.getParent)
    Files.writeString(p, text, StandardCharsets.UTF_8)
    say(s"wrote $p")
    p

  private def eligibleGoldIds(ctx: Context): Set[String] =
    ctx.gold.map(_.pairId).filter(id => isEligible(ctx.mapping(id))).toSet

  // ---- modes ----------------------------------------------------------------------------------

  def header(ctx: Context): Unit =
    val llm = ctx.config.entityResolution.llm
    say(s"ER run ${ctx.erRunId} (input ${ctx.inputRunId})")
    say(s"config $ConfigFile: entityResolution configHash ${ctx.configHash} = run manifest: yes")
    say(
      s"policy ${ctx.policy.policyVersion}, rules ${ScoringRules.Version}: accept " +
        s"${ctx.policy.acceptThreshold}, reject ${ctx.policy.rejectThreshold}, LLM band " +
        s"[${ctx.policy.llmBandMin}, ${ctx.policy.llmBandMax}], llmMinConfidence " +
        s"${ctx.policy.definition.llmMinConfidence}"
    )
    say(
      s"model ${llm.model}@${llm.modelDigest}, endpoint ${llm.endpoint}, prompt ${AdjudicationPrompt.PromptVersion}"
    )
    val counts = ctx.gold.groupBy(g => (ctx.mapping(g.pairId)("entity_kind"), g.label))
    say(s"gold-labels.csv: valid, ${ctx.gold.size} rows, unique, all in review-queue.csv")
    for k <- Vector("RESEARCHER", "WORK") do
      say(
        s"  $k: " + GoldLabel.values
          .map(l => s"$l ${counts.getOrElse((k, l), Vector.empty).size}")
          .mkString(", ")
      )
    say("prompt file: instruction and response schema equal the code copies the adapter sends")

  def splitMode(ctx: Context): Unit =
    val pairs = ctx.gold.map(g => (g.pairId, ctx.mapping(g.pairId)("entity_kind")))
    val as = Split.assign(Split.Seed, pairs)
    as.groupBy(a => (a.entityKind, a.split))
      .toVector
      .sortBy(_._1)
      .foreach((k, v) => say(s"split $k: ${v.size}"))
    val text = Split.render(as)
    out(ctx, "phase-05-split.csv", text)
    out(
      ctx,
      "phase-05-split-manifest.json",
      ujson
        .Obj(
          "format" -> "er-gold-split-v1",
          "splitFile" -> "phase-05-split.csv",
          "splitFileSha256" -> scholarchain.core.ids.StableHash.plainSha256(text),
          "seed" -> Split.Seed,
          "method" -> Split.Method,
          "stratifiedBy" -> "entity_kind",
          "goldFile" -> GoldFile,
          "goldRows" -> ctx.gold.size,
          "counts" -> ujson.Obj.from(
            as.groupBy(a => s"${a.entityKind}/${a.split}")
              .toVector
              .sortBy(_._1)
              .map((k, v) => k -> ujson.Num(v.size))
          ),
          "harness" -> "scholarchain.entityresolutionllm.evaluation.GoldEvaluation --mode split"
        )
        .render(indent = 2) + "\n"
    )

  def adjudicateMode(ctx: Context, maxLive: Int): Unit =
    if maxLive < 0 || maxLive > SessionLiveCallCap then
      fail(s"--max-live-calls must be in 0..$SessionLiveCallCap")
    val ids = eligibleGoldIds(ctx)
    say(s"gold pairs PROBABILISTIC UNRESOLVED LLM-eligible: ${ids.size}")
    val ds = decisions(ctx, ids)
    say(
      s"decisions re-decided from the ER run's records: ${ds.size}, all equal to the recorded ones"
    )
    val reqs = requests(ctx, ds)
    val st = store(ctx)
    val uncached = reqs.values
      .collect { case Right(r) => r }
      .count(r => st.get(r).fold(e => fail(e.toString), _.isEmpty))
    say(
      s"requests built: ${reqs.values.count(_.isRight)}; not built: ${reqs.values.count(_.isLeft)}; uncached: $uncached"
    )
    if uncached > maxLive then
      fail(s"$uncached uncached requests exceed --max-live-calls $maxLive; no call made")
    val llm = ctx.config.entityResolution.llm.copy(maxAdjudicationsPerRun = maxLive)
    val adapter = new OllamaAdapter(llm)
    reqs.values.collectFirst { case Right(r) => r }.foreach { r =>
      val ps = checkPrompt(ctx.root, Some(adapter -> r))
      if ps.nonEmpty then fail(ps.mkString("\n"))
      say(
        "adapter chat body: system message and format equal the prompt file; user message is the rendered INPUT"
      )
    }
    val port = new CachingAdjudicationPort(st, adapter)
    val rs = adjudicateAll(ctx, ds, reqs, port)
    say(
      s"chat calls: ${adapter.chatCalls}; digest checks: ${adapter.digestChecks}; cache hits: " +
        s"${port.cacheHits}; misses: ${port.cacheMisses}"
    )
    if adapter.chatCalls > maxLive then fail("live call cap exceeded")
    val served = adapter.calls.flatMap(_.servedDigest).distinct
    say(s"served digests: ${served.mkString(", ")}")
    val live = rs.filter(r => !r.cacheHit && r.request.nonEmpty)
    val ms = live.map(_.millis)
    rs.foreach { r =>
      say(
        f"  ${r.pairId.take(20)}… ${r.result.status}%-11s conf=${r.result.confidence
            .fold("-")(c => f"$c%.2f")}%5s " +
          s"applied=${r.result.applied} -> ${r.after.outcome} (${r.millis} ms, ${
              if r.cacheHit then "cache" else "live"
            }) ${r.result.detail}"
      )
    }
    val statusCounts = rs.groupBy(_.result.status).view.mapValues(_.size).toMap
    out(
      ctx,
      "phase-05-adjudication-run.json",
      ujson
        .Obj(
          "format" -> "er-adjudication-run-v1",
          "erRunId" -> ctx.erRunId,
          "configHash" -> ctx.configHash,
          "model" -> llm.model,
          "modelDigest" -> llm.modelDigest,
          "servedDigests" -> ujson.Arr.from(served),
          "promptVersion" -> AdjudicationPrompt.PromptVersion,
          "policyVersion" -> ctx.policy.policyVersion,
          "eligibleGoldPairs" -> ids.size,
          "requestsBuilt" -> reqs.values.count(_.isRight),
          "chatCalls" -> adapter.chatCalls,
          "digestChecks" -> adapter.digestChecks,
          "cacheHits" -> port.cacheHits,
          "cacheMisses" -> port.cacheMisses,
          "liveCallMillis" -> ujson.Obj(
            "count" -> ms.size,
            "total" -> ms.sum.toDouble,
            "mean" -> (if ms.isEmpty then ujson.Null else ujson.Num(ms.sum.toDouble / ms.size)),
            "min" -> (if ms.isEmpty then ujson.Null else ujson.Num(ms.min.toDouble)),
            "max" -> (if ms.isEmpty then ujson.Null else ujson.Num(ms.max.toDouble))
          ),
          "statusCounts" -> ujson.Obj
            .from(statusCounts.toVector.sorted.map((k, v) => k -> ujson.Num(v))),
          "pairs" -> ujson.Arr.from(rs.map { r =>
            ujson.Obj(
              "candidatePairId" -> r.pairId,
              "cacheKeyId" -> r.request.fold[ujson.Value](ujson.Null)(q => q.cacheKey.id),
              "inputHash" -> r.request.fold[ujson.Value](ujson.Null)(q => q.cacheKey.inputHash),
              "estimatedPromptTokens" -> r.request.fold[ujson.Value](ujson.Null)(q =>
                q.prompt.estimatedTokens
              ),
              "status" -> r.result.status,
              "confidence" -> r.result.confidence.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
              "applied" -> r.result.applied,
              "detail" -> r.result.detail,
              "outcomeAfter" -> r.after.outcome.toString,
              "millis" -> r.millis.toDouble,
              "source" -> (if r.cacheHit then "cache" else "live")
            )
          })
        )
        .render(indent = 2) + "\n"
    )

  private def fmt(o: Option[Double]): String = o.fold("n/a")(d => f"$d%.3f")

  private def side(q: Map[String, String], prefix: String): ujson.Obj =
    ujson.Obj.from(
      q.toVector
        .filter((k, v) => k.startsWith(prefix) && v.nonEmpty)
        .map((k, v) => k.stripPrefix(prefix) -> ujson.Str(v))
        .sortBy(_._1)
    )

  final case class SplitRows(
      gold: Vector[GoldRow],
      rows: Vector[EvalRow],
      cacheHits: Int,
      cacheMisses: Int
  )

  /** The evaluated rows of one split, LLM outcomes recomputed from the cache only. */
  def splitRows(ctx: Context, split: String): SplitRows =
    val committed = Split.parse(read(ctx.root, SplitFile)).fold(fail, identity)
    val recomputed =
      Split.assign(Split.Seed, ctx.gold.map(g => (g.pairId, ctx.mapping(g.pairId)("entity_kind"))))
    if committed.toSet != recomputed.toSet then
      fail(s"$SplitFile differs from the recomputed split")
    say(s"$SplitFile: equal to the recomputed split (seed ${Split.Seed})")
    val inSplit = committed.filter(_.split == split).map(_.pairId).toSet
    val gold = ctx.gold.filter(g => inSplit.contains(g.pairId))
    val eligible = gold.map(_.pairId).filter(id => isEligible(ctx.mapping(id))).toSet
    val ds = decisions(ctx, eligible)
    val reqs = requests(ctx, ds)
    val offline = new OfflinePort
    val port = new CachingAdjudicationPort(store(ctx), offline)
    val adj = adjudicateAll(ctx, ds, reqs, port).map(a => a.pairId -> a).toMap
    say(
      s"$split: ${gold.size} pairs, ${eligible.size} LLM-eligible; cache hits ${port.cacheHits}, misses ${port.cacheMisses} (no network port)"
    )
    val rows = gold.map { g =>
      val m = ctx.mapping(g.pairId)
      val before = MatchOutcome.valueOf(m("decision"))
      adj.get(g.pairId) match
        case Some(a) =>
          EvalRow(
            g.pairId,
            m("entity_kind"),
            m("match_path"),
            before,
            a.after.path.toString,
            a.after.outcome,
            Some(a.result),
            g.label
          )
        case None =>
          EvalRow(
            g.pairId,
            m("entity_kind"),
            m("match_path"),
            before,
            m("match_path"),
            before,
            None,
            g.label
          )
    }
    SplitRows(gold, rows, port.cacheHits, port.cacheMisses)

  def evaluateMode(ctx: Context, split: String, singleTestUse: Boolean): Unit =
    if !Set("dev", "test").contains(split) then fail("--split must be dev or test")
    if split == "test" then
      if !singleTestUse then fail("the test split needs --single-test-use confirmed")
      if !Files.exists(ctx.root.resolve(OutDir).resolve("metrics-dev.json")) then
        fail("evaluate the dev split first")
    val SplitRows(gold, rows, hits, misses) = splitRows(ctx, split)
    final class Hits(val cacheHits: Int, val cacheMisses: Int)
    val port = new Hits(hits, misses)
    val notes = gold.map(g => g.pairId -> g.notes).toMap

    def groupJson(after: Boolean) =
      ujson.Obj.from(Metrics.groups(rows, after).map((k, c) => k -> c.json))

    // LLM
    val table = Metrics.llmTable(rows)
    val (agreeAll, comparedAll) = Metrics.llmAgreement(rows, appliedOnly = false)
    val (agreeApplied, comparedApplied) = Metrics.llmAgreement(rows, appliedOnly = true)
    val statuses = Vector("ACCEPT", "REJECT", "ABSTAIN", "INVALID", "UNAVAILABLE", "NOT_BUILT")

    // Q1: work pairs whose only corroborator is a shared venue.
    val q1 = rows.filter(_.entityKind == "WORK").flatMap { r =>
      val m = ctx.mapping(r.pairId)
      val f = ujson.read(m("features_json")).obj.map((k, v) => k -> v.num).toMap
      val c =
        Corroboration.of(MatchEntityKind.WORK, f, ExactIdRules.verdict(MatchEntityKind.WORK, f))
      Option.when(c == Vector(Corroboration.SharedVenue))(
        ujson.Obj(
          "candidatePairId" -> r.pairId,
          "pathBefore" -> r.pathBefore,
          "outcomeBefore" -> r.outcomeBefore.toString,
          "outcomeAfter" -> r.outcomeAfter.toString,
          "score" -> m("decision_score"),
          "label" -> r.label.toString,
          "acceptedOnVenueOnly" -> (r.outcomeAfter == MatchOutcome.ACCEPTED)
        )
      )
    }

    // Representative errors (dev only), after LLM adjudication.
    val errors =
      if split != "dev" then Vector.empty
      else
        def cat(r: EvalRow): Option[String] =
          if r.label == GoldLabel.NON_MATCH && r.outcomeAfter == MatchOutcome.ACCEPTED then
            Some("FALSE_ACCEPT")
          else if r.label == GoldLabel.MATCH && Set(MatchOutcome.REJECTED, MatchOutcome.CONFLICT)(
              r.outcomeAfter
            )
          then Some(s"FALSE_${r.outcomeAfter}")
          else if r.llm.exists(l =>
              (l.status == "ACCEPT" && r.label == GoldLabel.NON_MATCH) ||
                (l.status == "REJECT" && r.label == GoldLabel.MATCH)
            )
          then Some("LLM_DISAGREES")
          else None
        val byCat = rows
          .flatMap(r => cat(r).map(_ -> r))
          .groupBy(_._1)
          .toVector
          .sortBy(_._1)
          .map((c, v) => c -> v.map(_._2).sortBy(_.pairId))
        val picked = Iterator
          .from(0)
          .takeWhile(i => byCat.exists(_._2.size > i))
          .flatMap(i => byCat.flatMap((c, v) => v.lift(i).map(c -> _)))
          .take(10)
          .toVector
        picked.map { (c, r) =>
          val m = ctx.mapping(r.pairId)
          val q = ctx.queue(r.pairId)
          ujson.Obj(
            "category" -> c,
            "candidatePairId" -> r.pairId,
            "entityKind" -> r.entityKind,
            "label" -> r.label.toString,
            "labelNotes" -> notes(r.pairId),
            "pathBefore" -> r.pathBefore,
            "outcomeBefore" -> r.outcomeBefore.toString,
            "score" -> m("decision_score"),
            "reasonCodes" -> m("reason_codes"),
            "pathAfter" -> r.pathAfter,
            "outcomeAfter" -> r.outcomeAfter.toString,
            "llm" -> r.llm.fold[ujson.Value](ujson.Null)(l =>
              s"${l.status} ${l.confidence.fold("")(x => f"$x%.2f")} ${l.detail}".trim
            ),
            "left" -> side(q, "left_"),
            "right" -> side(q, "right_")
          )
        }

    val before = Metrics.confusion(rows, after = false)
    val afterC = Metrics.confusion(rows, after = true)
    say(
      s"before LLM: P ${fmt(before.precision)} R ${fmt(before.recall)} F1 ${fmt(before.f1)} coverage ${fmt(before.coverage)}"
    )
    say(
      s"after LLM:  P ${fmt(afterC.precision)} R ${fmt(afterC.recall)} F1 ${fmt(afterC.f1)} coverage ${fmt(afterC.coverage)}"
    )
    Metrics
      .groups(rows, after = true)
      .foreach((k, c) =>
        say(
          s"  after  $k: n=${c.total} tp=${c.tp} fp=${c.fp} fn=${c.fn} tn=${c.tn} P ${fmt(c.precision)} R ${fmt(c.recall)} F1 ${fmt(c.f1)} cov ${fmt(c.coverage)}"
        )
      )
    Metrics
      .groups(rows, after = false)
      .foreach((k, c) =>
        say(
          s"  before $k: n=${c.total} tp=${c.tp} fp=${c.fp} fn=${c.fn} tn=${c.tn} P ${fmt(c.precision)} R ${fmt(c.recall)} F1 ${fmt(c.f1)} cov ${fmt(c.coverage)}"
        )
      )
    say(
      s"LLM: " + statuses
        .map(s => s"$s ${GoldLabel.values.map(l => table.getOrElse((s, l), 0)).sum}")
        .mkString(", ")
    )
    say(
      s"LLM agreement (valid ACCEPT/REJECT vs MATCH/NON_MATCH): $agreeAll/$comparedAll; applied only: $agreeApplied/$comparedApplied"
    )
    say(
      s"Q1 venue-only work pairs: ${q1.size}; accepted: ${q1.count(_("acceptedOnVenueOnly").bool)}"
    )

    val json = ujson.Obj(
      "format" -> "er-gold-metrics-v1",
      "split" -> split,
      "erRunId" -> ctx.erRunId,
      "configFile" -> ConfigFile,
      "configHash" -> ctx.configHash,
      "policyVersion" -> ctx.policy.policyVersion,
      "scoringRulesVersion" -> ScoringRules.Version,
      "thresholds" -> ujson.Obj(
        "accept" -> ctx.policy.acceptThreshold,
        "reject" -> ctx.policy.rejectThreshold,
        "llmBandMin" -> ctx.policy.llmBandMin,
        "llmBandMax" -> ctx.policy.llmBandMax,
        "llmMinConfidence" -> ctx.policy.definition.llmMinConfidence,
        "status" -> "PROVISIONAL (not tuned)"
      ),
      "model" -> s"${ctx.config.entityResolution.llm.model}@${ctx.config.entityResolution.llm.modelDigest}",
      "promptVersion" -> AdjudicationPrompt.PromptVersion,
      "splitSeed" -> Split.Seed,
      "conventions" -> ("Positive class MATCH. Predicted positive: ACCEPTED. Predicted negative: " +
        "REJECTED or CONFLICT. UNRESOLVED is its own column, left out of precision and recall. " +
        "UNSURE labels are counted, left out of precision, recall, and F1. coverage = decided " +
        "MATCH/NON_MATCH pairs over all MATCH/NON_MATCH pairs. endToEndRecall counts UNRESOLVED " +
        "MATCH pairs as missed."),
      "beforeLlm" -> groupJson(after = false),
      "afterLlm" -> groupJson(after = true),
      "llm" -> ujson.Obj(
        "adjudicated" -> rows.count(_.llm.nonEmpty),
        "cacheHits" -> port.cacheHits,
        "cacheMisses" -> port.cacheMisses,
        "byStatusAndLabel" -> ujson.Obj.from(statuses.map { s =>
          s -> ujson.Obj.from(
            GoldLabel.values.toVector.map(l => l.toString -> ujson.Num(table.getOrElse((s, l), 0)))
          )
        }),
        "applied" -> rows.count(_.llm.exists(_.applied)),
        "agreementValidAcceptReject" -> ujson.Obj("agree" -> agreeAll, "compared" -> comparedAll),
        "agreementApplied" -> ujson.Obj("agree" -> agreeApplied, "compared" -> comparedApplied)
      ),
      "q1VenueOnlyWorkPairs" -> ujson.Arr.from(q1),
      "representativeErrors" -> ujson.Arr.from(errors)
    )
    out(ctx, s"metrics-$split.json", json.render(indent = 2) + "\n")
    val exHeader = Vector(
      "candidate_pair_id",
      "entity_kind",
      "split",
      "path_before",
      "outcome_before",
      "decision_score",
      "llm_status",
      "llm_confidence",
      "llm_applied",
      "path_after",
      "outcome_after",
      "label"
    )
    out(
      ctx,
      s"examples-$split.csv",
      (Csv.row(exHeader) +: rows.sortBy(_.pairId).map { r =>
        Csv.row(
          Vector(
            r.pairId,
            r.entityKind,
            split,
            r.pathBefore,
            r.outcomeBefore.toString,
            ctx.mapping(r.pairId)("decision_score"),
            r.llm.fold("")(_.status),
            r.llm.flatMap(_.confidence).fold("")(_.toString),
            r.llm.fold("")(_.applied.toString),
            r.pathAfter,
            r.outcomeAfter.toString,
            r.label.toString
          )
        )
      }).mkString("", "\n", "\n")
    )

  // ---- Phase 16 error analysis ----------------------------------------------------------------

  val Phase16OutDir = "target/phase-16-eval"
  val TestUseRecord = "evaluation/entity-resolution/results/test-split-use.md"
  val ResultsDir = "evaluation/entity-resolution/results"

  private def runCounts(ctx: Context): ujson.Obj =
    val c = ujson.read(Files.readString(ctx.erRunDir.resolve("counts.json")))
    def rate(a: Double, b: Double): ujson.Value = if b > 0 then ujson.Num(a / b) else ujson.Null
    val kinds = c("byEntityKind").obj.toVector.sortBy(_._1).map { (k, v) =>
      val total = v("total").num
      val by = v("byOutcome").obj
      val unresolved = by.get("UNRESOLVED").fold(0.0)(_.num)
      val paths = v("byMatchPathAndOutcome").obj.toVector
        .map((po, n) => (po.takeWhile(_ != '/'), po.dropWhile(_ != '/').drop(1), n.num))
        .groupBy(_._1)
        .toVector
        .sortBy(_._1)
        .map { (p, xs) =>
          val t = xs.map(_._3).sum
          val u = xs.filter(_._2 == "UNRESOLVED").map(_._3).sum
          p -> ujson.Obj("total" -> t, "unresolved" -> u, "unresolvedRate" -> rate(u, t))
        }
      k -> ujson.Obj(
        "total" -> total,
        "byOutcome" -> v("byOutcome"),
        "unresolvedRate" -> rate(unresolved, total),
        "decidedRate" -> rate(total - unresolved, total),
        "llmEligible" -> v("llmEligible"),
        "byMatchPath" -> ujson.Obj.from(paths)
      )
    }
    val total = c("total").num
    val unresolved = kinds.map(_._2("byOutcome").obj.get("UNRESOLVED").fold(0.0)(_.num)).sum
    ujson.Obj(
      "source" -> s"target/er-decisions/${ctx.erRunDir.getFileName}/counts.json",
      "note" -> ("Population counts of every candidate pair in the ER run, before LLM " +
        "adjudication (the run made no LLM calls). No label is used."),
      "total" -> total,
      "unresolved" -> unresolved,
      "unresolvedRate" -> rate(unresolved, total),
      "decidedRate" -> rate(total - unresolved, total),
      "byEntityKind" -> ujson.Obj.from(kinds)
    )

  /** Phase 16 group 1: error classes over both splits, after the test split's single reported use.
    * Recomputes the rows from the committed labels, split, cache, and ER run (no network port),
    * checks that the recomputed before/after metrics equal the committed Phase 5 results, and
    * writes the classified rows and the error analysis. It chooses and changes no parameter.
    */
  def errorsMode(ctx: Context, examples: Int): Unit =
    if !Files.exists(ctx.root.resolve(TestUseRecord)) then
      fail(s"$TestUseRecord missing: error analysis runs only after the single test use")
    val splits = Vector("dev", "test").map(s => s -> splitRows(ctx, s))
    for (s, sr) <- splits do
      val committed = ujson.read(read(ctx.root, s"$ResultsDir/phase-05-metrics-$s.json"))
      for (view, after) <- Vector("beforeLlm" -> false, "afterLlm" -> true) do
        val now = ujson.Obj.from(Metrics.groups(sr.rows, after).map((k, c) => k -> c.json))
        if now != committed(view) then
          fail(s"$s $view recomputed metrics differ from $ResultsDir/phase-05-metrics-$s.json")
      say(s"$s: recomputed before/after metrics equal $ResultsDir/phase-05-metrics-$s.json")
    val tagged =
      splits.flatMap((s, sr) => sr.rows.map(r => (s, r, ctx.mapping(r.pairId)("reason_codes"))))
    val classes = tagged.map((s, r, rc) => (s, r, rc, ErrorAnalysis.classify(r, rc)))
    val all = ErrorAnalysis.classifyAll(tagged.map((_, r, rc) => r -> rc))
    val splitOf = tagged.map((s, r, _) => r.pairId -> s).toMap

    def topJson(kind: ErrorAnalysis.Kind) =
      ujson.Arr.from(ErrorAnalysis.top(all, kind, examples).map { (c, n, ids) =>
        val bySplit =
          all.filter(x => x.kind == kind && x.errorClass == c).groupBy(x => splitOf(x.row.pairId))
        ujson.Obj(
          "class" -> c,
          "count" -> n,
          "dev" -> bySplit.get("dev").fold(0)(_.size),
          "test" -> bySplit.get("test").fold(0)(_.size),
          "examples" -> ujson.Arr.from(ids)
        )
      })

    def confusion(rows: Seq[EvalRow], after: Boolean) = Metrics.confusion(rows, after).json
    val pooled = splits.flatMap(_._2.rows)
    val json = ujson.Obj(
      "format" -> "er-error-analysis-v1",
      "phase" -> "16 (group 1)",
      "erRunId" -> ctx.erRunId,
      "configHash" -> ctx.configHash,
      "policyVersion" -> ctx.policy.policyVersion,
      "scoringRulesVersion" -> ScoringRules.Version,
      "model" -> s"${ctx.config.entityResolution.llm.model}@${ctx.config.entityResolution.llm.modelDigest}",
      "promptVersion" -> AdjudicationPrompt.PromptVersion,
      "splitSeed" -> Split.Seed,
      "statement" -> ("No parameter was chosen or changed. The test split was used once for " +
        s"reported metrics in Phase 5 ($TestUseRecord); this analysis recomputes those numbers " +
        "and classifies errors on both splits after that use. The gold set stays closed to tuning."),
      "reportedMetrics" -> ujson.Obj(
        "dev" -> s"$ResultsDir/phase-05-metrics-dev.json",
        "test" -> s"$ResultsDir/phase-05-metrics-test.json",
        "recomputedEqual" -> true
      ),
      "pooledDevAndTest" -> ujson.Obj(
        "note" -> "Descriptive only. The reported metrics are the test-split ones.",
        "beforeLlm" -> confusion(pooled, after = false),
        "afterLlm" -> confusion(pooled, after = true)
      ),
      "classRules" -> ("See ErrorAnalysis.scala. Errors: decisive label decided wrongly after LLM " +
        "adjudication. Coverage gaps: decisive label left UNRESOLVED. UNSURE labels and correct " +
        "decisions get no class."),
      "errorClasses" -> topJson(ErrorAnalysis.Kind.ERROR),
      "coverageGapClasses" -> topJson(ErrorAnalysis.Kind.COVERAGE_GAP),
      "runLevel" -> runCounts(ctx)
    )
    val p16 = ctx.root.resolve(Phase16OutDir)
    def write(name: String, text: String): Unit =
      val p = p16.resolve(name)
      Files.createDirectories(p.getParent)
      Files.writeString(p, text, StandardCharsets.UTF_8)
      say(s"wrote $p")
    write("er-error-analysis.json", json.render(indent = 2) + "\n")
    val header = Vector(
      "candidate_pair_id",
      "entity_kind",
      "split",
      "path_before",
      "outcome_before",
      "llm_status",
      "path_after",
      "outcome_after",
      "label",
      "reason_codes",
      "error_kind",
      "error_class"
    )
    write(
      "er-classified-examples.csv",
      (Csv.row(header) +: classes.sortBy(x => (x._1, x._2.pairId)).map { (s, r, rc, c) =>
        Csv.row(
          Vector(
            r.pairId,
            r.entityKind,
            s,
            r.pathBefore,
            r.outcomeBefore.toString,
            r.llm.fold("")(_.status),
            r.pathAfter,
            r.outcomeAfter.toString,
            r.label.toString,
            rc,
            c.fold("")(_._1.toString),
            c.fold("")(_._2)
          )
        )
      }).mkString("", "\n", "\n")
    )
    for k <- ErrorAnalysis.Kind.values do
      ErrorAnalysis
        .top(all, k, examples)
        .foreach((c, n, ids) => say(s"  $k $c: $n; e.g. ${ids.mkString(", ")}"))

  // ---- command line ---------------------------------------------------------------------------

  def main(args: Array[String]): Unit =
    val m =
      args.toSeq.grouped(2).collect { case Seq(k, v) if k.startsWith("--") => k.drop(2) -> v }.toMap
    if args.length % 2 != 0 || m.size * 2 != args.length then
      fail("usage: --repo-root <dir> --mode validate|split|adjudicate|evaluate [...]")
    val root =
      Paths.get(m.getOrElse("repo-root", fail("missing --repo-root"))).toAbsolutePath.normalize
    val ctx = load(root)
    header(ctx)
    m.getOrElse("mode", fail("missing --mode")) match
      case "validate"   => ()
      case "split"      => splitMode(ctx)
      case "adjudicate" =>
        adjudicateMode(
          ctx,
          m.get("max-live-calls").flatMap(_.toIntOption).getOrElse(fail("missing --max-live-calls"))
        )
      case "evaluate" =>
        evaluateMode(
          ctx,
          m.getOrElse("split", fail("missing --split")),
          m.get("single-test-use").contains("confirmed")
        )
      case "errors" =>
        errorsMode(ctx, m.get("examples").flatMap(_.toIntOption).getOrElse(3))
      case other => fail(s"unknown mode $other")
