package scholarchain.rag.runtime.workflow

import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.time.{Instant, ZoneOffset}
import java.time.format.DateTimeFormatter

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.config.{ConfigLoader, ScholarChainConfig}
import scholarchain.core.ids.StableHash
import scholarchain.core.runtime.{LlmCallStatus, LlmFailureDetail, ResolutionResult}
import scholarchain.core.wire.Wire
import scholarchain.rag.runtime.answer.*
import scholarchain.rag.runtime.evidence.EvidenceBuilderAgent
import scholarchain.rag.runtime.llm.{GuardedLlm, LlmGuardSettings, LlmProviders, LlmSpendLedger}
import scholarchain.rag.runtime.plan.{PlannerSettings, QueryPlannerAgent, StructuredRequest}
import scholarchain.rag.runtime.resolve.ResearcherResolverAgent
import scholarchain.rag.runtime.retrieval.*
import scholarchain.storage.embedding.SpendLedger
import scholarchain.storage.graph.{
  GraphStore,
  HeapBound,
  LocalGraphMain,
  LocalGraphStore,
  NameIndex
}
import scholarchain.storage.keyvalue.{LocalAuditStore, QueryAuditStore}
import scholarchain.storage.objectstore.TextStore
import scholarchain.storage.vector.InProcessVectorStore

/** Builds a [[QueryWorkflow]] from configuration and its ports. Every limit comes from config:
  * graph limit, path depth, secondary-ordering bound, context token budget, vector limit, LLM
  * output tokens, temperature, and malformed-output retries.
  */
object QueryWorkflowBuilder:
  /** @param semantic
    *   the semantic context stage over the evidence factory, or None (no semantic retrieval).
    * @param llm
    *   the guarded LLM for planning and synthesis; None is the dry run: structured plans only and
    *   the deterministic draft instead of synthesis.
    * @param stageFailures
    *   how stage failures are classified and logged (Phase 14 retrieval repair): by default
    *   rendered graph errors are typed by `GraphError.classify` and each failed stage is one JSON
    *   line on standard error; a caller that wraps the graph store in its own guard passes a
    *   classifier that also knows the wrapper's messages.
    */
  def build(
      config: ScholarChainConfig,
      graph: GraphStore,
      graphRunId: String,
      semantic: Option[EvidenceFactory => SemanticContextAgent],
      llm: Option[GuardedLlm],
      auditStore: QueryAuditStore,
      embeddingModelVersion: Option[String],
      now: () => Instant = () => Instant.now(),
      clockMs: () => Long = () => System.nanoTime() / 1000000L,
      stageFailures: StageFailurePolicy = StageFailurePolicy.default
  ): Either[String, QueryWorkflow] =
    val r = config.retrieval
    val allYears = config.spark.allYearsWindowId
    val factory = EvidenceFactory(graphRunId, config.spark.graphPolicyVersion)
    val metrics = CollaborationMetricsAgent(graph, factory, r.graphLimit)
    val paths = PathFinderAgent(graph, factory, r.graphLimit, r.maxPathDepth)
    val communities = CommunityAnalystAgent(graph, factory, metrics, r.graphLimit)
    val candidateLimit =
      math.min(config.storage.neptune.maxResultLimit, ResolutionResult.MaxCandidates)
    val index = NameIndex(graph, allYears, candidateLimit, ResolutionResult.MaxTopCoauthors)
    val resolver = ResearcherResolverAgent(
      graph,
      index,
      factory,
      allYears,
      candidateLimit,
      ResolutionResult.MaxTopCoauthors,
      clockMs
    )
    val coordinator = RetrievalCoordinator(
      metrics,
      paths,
      communities,
      semantic.map(_(factory)),
      allYears,
      ResolutionResult.MaxTopCoauthors,
      clockMs,
      stageFailures.classifyGraph,
      stageFailures.classifySemantic
    )
    val builder = EvidenceBuilderAgent(
      r.contextTokenBudget,
      config.embedding.estimate.conservativeCharsPerToken,
      clockMs
    )
    val plannerSettings = PlannerSettings.from(config)
    val verifier = ClaimVerificationAgent(
      VerifierSettings(
        plannerSettings.windows.windowIds.toSet,
        allYears,
        plannerSettings.windows.yearRanges
      )
    )
    for
      planner <- QueryPlannerAgent.create(plannerSettings, llm)
      synth <- llm match
        case None    => Right(DeterministicDraft)
        case Some(g) => AnswerSynthesisAgent.create(SynthesisSettings.from(config), g)
    yield QueryWorkflow(
      planner,
      resolver,
      coordinator,
      builder,
      synth,
      verifier,
      auditStore,
      factory,
      plannerSettings.windows,
      llm.map(_.ledger),
      embeddingModelVersion,
      now,
      clockMs,
      stageFailures
    )

/** Summary of one QueryMain run. */
final case class RunSummary(
    queries: Int,
    answered: Int,
    abstained: Int,
    audited: Int,
    stoppedReason: Option[String],
    failures: Vector[String]
)

/** Runs requests through a workflow in order and writes `answers.jsonl` (one answer-response-v2 per
  * line) and `run-summary.json` into a fresh run folder. Stops at the first infrastructure failure,
  * and before the next query once `stop` reports a reason (an LLM cap or a permanent provider
  * error); there is no resume.
  */
object QueryRunner:
  def run(
      workflow: QueryWorkflow,
      requests: Vector[StructuredRequest],
      outDir: Path,
      stop: () => Option[String],
      log: String => Unit,
      after: WorkflowResult => Unit = _ => ()
  ): Either[String, RunSummary] =
    val answers = outDir.resolve("answers.jsonl")
    if Files.exists(answers) then Left(s"$answers exists; use a fresh run label")
    else
      Files.createDirectories(outDir)
      var answered, abstained, audited = 0
      var failures = Vector.empty[String]
      var stopped: Option[String] = None
      val it = requests.iterator
      while it.hasNext && stopped.isEmpty && failures.isEmpty do
        val req = it.next()
        workflow.answer(req) match
          case Left(e) =>
            failures :+= s"${req.queryId}: $e"
            log(s"${req.queryId}: FAILED ($e)")
          case Right(r) =>
            Wire.encode(r.response) match
              case Left(es) =>
                failures :+= s"${req.queryId}: response encoding: ${es.map(_.message).mkString("; ")}"
              case Right(json) =>
                Files.writeString(
                  answers,
                  json + "\n",
                  StandardCharsets.UTF_8,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.APPEND
                )
                if r.response.abstained then abstained += 1 else answered += 1
                if r.auditWrite.complete then audited += 1
                val c = r.response
                log(
                  s"${req.queryId}: abstained=${c.abstained} reasons=" +
                    c.abstentionReasons.mkString(",") + s" verified=${c.verifiedClaims.size} " +
                    s"labelled=${c.labelledClaims.size} removed=${c.removedClaims.size} audit=" +
                    (if r.audit.isPlanned then "written" else "written-unplanned") +
                    r.audit.llmFailures
                      .map(f =>
                        s" llmFailure=[${describeFailure(f.stage, f.status, Some(f.detail))}]"
                      )
                      .mkString
                )
                after(r)
        stopped = stop()
      val summary =
        RunSummary(requests.size, answered, abstained, audited, stopped, failures)
      val json = ujson.Obj(
        "queries" -> summary.queries,
        "answered" -> summary.answered,
        "abstained" -> summary.abstained,
        "audited" -> summary.audited,
        "stoppedReason" -> summary.stoppedReason.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "failures" -> ujson.Arr.from(summary.failures.map(ujson.Str(_)))
      )
      Files.writeString(outDir.resolve("run-summary.json"), ujson.write(json, indent = 2) + "\n")
      if failures.nonEmpty then Left(failures.mkString("; ")) else Right(summary)

  /** One failed provider request for the run log: stage, status, and the stored redacted detail
    * (kind, HTTP status, provider error type, message).
    */
  def describeFailure(stage: String, status: LlmCallStatus, d: Option[LlmFailureDetail]): String =
    val parts = Vector(Some(s"stage $stage"), Some(status.toString)) ++ d.toVector.flatMap(x =>
      Vector(
        Some(x.kind.toString),
        x.httpStatus.map(s => s"HTTP $s"),
        x.providerErrorType.map(t => s"type $t"),
        x.message.filterNot(LlmFailureDetail.looksSecret).map(m => s"message: $m")
      )
    )
    parts.flatten.mkString(", ")

  /** The stop rule of a live run: a stopped guard (cap), or a permanent provider failure (the stop
    * reason names the first PERMANENT_FAILURE line's stage, query, and stored detail).
    */
  def llmStop(g: GuardedLlm): () => Option[String] = () =>
    g.stoppedReason
      .map(r => s"LLM run cap: $r")
      .orElse(
        g.ledger.lines
          .find(_.status == LlmCallStatus.PERMANENT_FAILURE)
          .map(l =>
            s"a permanent LLM provider error occurred (query ${l.queryId.getOrElse("none")}, " +
              describeFailure(l.stage, l.status, l.failure) + ")"
          )
      )

/** How QueryMain runs. */
enum QueryMode:
  case DRY_RUN, RUN

/** Parsed QueryMain arguments. */
final case class QueryMainArgs(
    mode: QueryMode,
    capDollars: Option[Double],
    capCalls: Option[Int],
    questionFile: Path,
    runLabel: Option[String],
    semantic: Boolean,
    graphRunId: Option[String],
    countTokens: Boolean = false
)

object QueryMainArgs:
  val Usage: String =
    "QueryMain (--dry-run [--count-tokens] | --run --cap-dollars <usd> --cap-calls <n>) " +
      "--question-file <path> [--run-label <label>] [--no-semantic] [--graph-run-id <id>]"

  private val Valued =
    Set("--cap-dollars", "--cap-calls", "--question-file", "--run-label", "--graph-run-id")
  private val Flags = Set("--dry-run", "--run", "--no-semantic", "--count-tokens")

  def parse(args: Seq[String]): Either[String, QueryMainArgs] =
    def loop(
        rest: List[String],
        acc: Map[String, String]
    ): Either[String, Map[String, String]] =
      rest match
        case Nil                            => Right(acc)
        case a :: _ if acc.contains(a)      => Left(s"$a is given twice")
        case a :: tail if Flags.contains(a) => loop(tail, acc + (a -> ""))
        case a :: v :: tail if Valued.contains(a) && !v.startsWith("--") =>
          loop(tail, acc + (a -> v))
        case a :: _ if Valued.contains(a) => Left(s"$a needs a value")
        case a :: _                       => Left(s"unknown argument '$a'")
    loop(args.toList, Map.empty).flatMap { m =>
      val dry = m.contains("--dry-run")
      val run = m.contains("--run")
      val dollars = m.get("--cap-dollars").map(s => s.toDoubleOption.toRight(s"--cap-dollars '$s'"))
      val calls = m.get("--cap-calls").map(s => s.toIntOption.toRight(s"--cap-calls '$s'"))
      for
        mode <-
          if dry && !run then Right(QueryMode.DRY_RUN)
          else if run && !dry then Right(QueryMode.RUN)
          else Left("give exactly one of --dry-run and --run")
        d <- dollars match
          case None    => Right(None)
          case Some(e) => e.map(Some(_))
        c <- calls match
          case None    => Right(None)
          case Some(e) => e.map(Some(_))
        _ <- mode match
          case QueryMode.RUN if d.isEmpty || c.isEmpty =>
            Left("--run requires --cap-dollars and --cap-calls")
          case QueryMode.DRY_RUN if d.isDefined || c.isDefined =>
            Left("--dry-run makes no LLM call and takes no caps")
          case QueryMode.RUN if m.contains("--count-tokens") =>
            Left("--count-tokens is a --dry-run option (free token counts only)")
          case _ => Right(())
        file <- m.get("--question-file").toRight("--question-file is required")
        label = m.get("--run-label")
        _ <- label match
          case Some(l) if !LocalAuditStore.RunLabelForm.matches(l) =>
            Left(s"--run-label must match ${LocalAuditStore.RunLabelForm.regex}")
          case _ => Right(())
      yield QueryMainArgs(
        mode,
        d,
        c,
        Paths.get(file),
        label,
        !m.contains("--no-semantic"),
        m.get("--graph-run-id"),
        m.contains("--count-tokens")
      )
    }

/** QueryMain: local runs of the query workflow over the local graph backend and the in-process
  * vector subset.
  *
  *   - `--dry-run`: no LLM call at all. Plans come from the structured requests (a request with
  *     only a question abstains, because no planner LLM exists), and synthesis is replaced by the
  *     deterministic draft that restates evidence values. Voyage query embeddings run unless
  *     `--no-semantic` (own ledger, capped by `queryEmbedding.tokenCapPerPhase`).
  *   - `--run --cap-dollars D --cap-calls N`: the configured provider (`switches.llmProvider`) with
  *     run caps that may only lower the configured caps; the run stops at a cap or a permanent
  *     provider error, with no resume.
  *   - `--question-file`: a query-requests-v1 file ([[QueryRequestFile]]).
  *   - `--count-tokens` (with `--dry-run` only): the step 5 estimate. The configured provider's
  *     FREE token-counting endpoint counts the synthesis prompt of every dry-run bundle and the two
  *     fixed prompts ([[PromptTokenCounter]]); no MESSAGES request is ever sent. Counts go to
  *     `token-counts.jsonl` and COUNT_TOKENS lines at $0 to `llm-spend-ledger.jsonl`.
  *
  * The JVM heap must be bounded explicitly within `localGraph.maxHeap` (the local graph is loaded
  * in this JVM). Outputs: `<runtimeOutput.root>/query-runs/run=<label>/` (answers, summary, LLM
  * ledger) and the local audit store `<runtimeOutput.root>/audit/run=<label>/`.
  */
object QueryMain:
  private def die(msg: String): Nothing =
    System.err.println(s"QueryMain: $msg")
    sys.exit(2)

  private def label(now: Instant): String =
    "query-" + DateTimeFormatter
      .ofPattern("yyyyMMdd'T'HHmmss'Z'")
      .withZone(ZoneOffset.UTC)
      .format(now)

  def main(argv: Array[String]): Unit =
    val args =
      QueryMainArgs.parse(argv.toSeq).fold(e => die(s"$e\n${QueryMainArgs.Usage}"), identity)
    val env = sys.env
    val config = ConfigLoader.loadOrThrow(env, Paths.get("").toAbsolutePath)
    val text =
      try Files.readString(args.questionFile, StandardCharsets.UTF_8)
      catch
        case NonFatal(e) => die(s"cannot read ${args.questionFile}: ${e.getClass.getSimpleName}")
    val requests = QueryRequestFile.parse(text).fold(die, identity)
    val runLabel = args.runLabel.getOrElse(label(Instant.now()))
    val outDir =
      Paths.get(config.runtimeOutput.root).resolve("query-runs").resolve(s"run=$runLabel")
    if Files.exists(outDir) then die(s"$outDir exists; use a fresh run label")
    HeapBound
      .check(config.localGraph, ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toSeq)
      .fold(die, identity)
    val graphRunId = args.graphRunId
      .map(Right(_))
      .getOrElse(LocalGraphMain.graphRunFromSubset(config))
      .fold(die, identity)
    val graph = LocalGraphStore
      .load(Paths.get(config.load.outputRoot), graphRunId, config.storage.neptune, None)
      .fold(die, identity)
    println(
      s"loaded graph run $graphRunId: ${graph.report.nodes} nodes, ${graph.report.relationships} relationships"
    )
    val audit = LocalAuditStore
      .create(config.runtimeOutput, runLabel, config.storage.dynamodb, config.storage.retry)
      .fold(die, identity)
    val semantic: Option[(EvidenceFactory => SemanticContextAgent, String)] =
      if !args.semantic then None
      else
        val built = for
          vectors <- InProcessVectorStore.open(config)
          texts <- TextStore.open(config)
          embedder <- SemanticContextAgent.voyageEmbedder(config, env)
          ledgerPath = Paths
            .get(config.runtimeOutput.root)
            .resolve("query-embedding")
            .resolve("query-embedding-ledger.jsonl")
          ledgerRun =
            "sc:run:" + StableHash.plainSha256(
              "scholarchain:query-embedding-ledger|" + ledgerPath.toAbsolutePath.normalize
            )
          spend <- SpendLedger.open(
            ledgerPath,
            ledgerRun,
            config.embedding.freeAllowanceTokens,
            config.embedding.pricePerMillionTokensUsd
          )
        yield
          val ledger = QueryEmbeddingLedger(
            spend,
            config.queryEmbedding.tokenCapPerPhase,
            config.embedding.estimate,
            () => Instant.now()
          )
          val make = (f: EvidenceFactory) =>
            SemanticContextAgent(
              embedder,
              vectors,
              texts,
              config.storage.s3Vectors.indexes,
              f,
              ledger,
              config.queryEmbedding.queryInputType,
              config.spark.allYearsWindowId,
              config.retrieval.vectorLimit
            )
          (make, embedder.embeddingModelVersion)
        Some(built.fold(die, identity))
    val llm: Option[GuardedLlm] = args.mode match
      case QueryMode.DRY_RUN => None
      case QueryMode.RUN     =>
        val g = for
          client <- LlmProviders.create(config, env)
          s <- LlmGuardSettings.from(config, args.capDollars, args.capCalls)
          ledger <- LlmSpendLedger.open(
            outDir.resolve("llm-spend-ledger.jsonl"),
            runLabel,
            s.prices
          )
        yield GuardedLlm.system(client, s, ledger)
        Some(g.fold(die, identity))
    val workflow = QueryWorkflowBuilder
      .build(
        config,
        graph,
        graphRunId,
        semantic.map(_._1),
        llm,
        audit.queryAudit,
        semantic.map(_._2)
      )
      .fold(die, identity)
    val stop = llm.map(QueryRunner.llmStop).getOrElse(() => None)
    // --count-tokens (dry run only): the configured provider is used for its free token-counting
    // endpoint ONLY; the workflow itself still has no LLM (llm = None above).
    val counter: Option[PromptTokenCounter] =
      if !args.countTokens then None
      else
        val c = for
          client <- LlmProviders.create(config, env)
          s <- LlmGuardSettings.from(config)
          ledger <- LlmSpendLedger.open(
            outDir.resolve("llm-spend-ledger.jsonl"),
            runLabel,
            s.prices
          )
          g = GuardedLlm.system(client, s, ledger)
          synth <- AnswerSynthesisAgent.create(SynthesisSettings.from(config), g)
          planner <- QueryPlannerAgent.create(PlannerSettings.from(config), Some(g))
        yield PromptTokenCounter(g, synth, planner.systemText, outDir.resolve("token-counts.jsonl"))
        val tc = c.fold(die, identity)
        tc.countPrompts().foreach(p => println(s"count-tokens ${p.stage}: ${p.countedInputTokens}"))
        Some(tc)
    val after: WorkflowResult => Unit = r =>
      counter
        .flatMap(_.countResult(r))
        .foreach(p => println(s"count-tokens ${r.response.queryId}: ${p.countedInputTokens}"))
    val result = QueryRunner.run(workflow, requests, outDir, stop, println, after)
    audit.close()
    result match
      case Left(e)  => die(s"run failed: $e (outputs under $outDir)")
      case Right(s) =>
        println(
          s"queries ${s.queries}, answered ${s.answered}, abstained ${s.abstained}, audited " +
            s"${s.audited}, stopped ${s.stoppedReason.getOrElse("no")}; outputs under $outDir and " +
            s"${audit.folder}"
        )
