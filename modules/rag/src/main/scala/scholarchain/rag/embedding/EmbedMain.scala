package scholarchain.rag.embedding

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.time.Instant
import java.util.concurrent.ThreadLocalRandom

import scala.util.control.NonFatal

import scholarchain.core.config.{
  ConfigLoader,
  EmbeddingConfig,
  EmbeddingProvider,
  ScholarChainConfig
}
import scholarchain.core.embedding.*
import scholarchain.core.ids.EmbeddingRunId
import scholarchain.core.semantic.FactFilesLayout
import scholarchain.core.storage.VectorDocumentType
import scholarchain.rag.semantic.*
import scholarchain.storage.Retrier
import scholarchain.storage.embedding.*
import scholarchain.storage.objectstore.LocalObjectBackend
import scholarchain.storage.vector.LocalVectorBackend

/** Phase 8 embedding entry point: renders the fact files of one graph run with
  * semantic-templates-v1 and drives the storage [[EmbeddingBatchRunner]] with the local stores
  * under `<embeddingOutput.outputRoot>/run=<graph run hex>/`.
  *
  * {{{
  * --dry-run       --graph-run-id <id> [--cap-tokens <N>] [--rag-bucket <name>]
  * --run           --graph-run-id <id>  --cap-tokens <N>  [--rag-bucket <name>]
  * --smoke-queries <file> --graph-run-id <id> --cap-tokens <N> [--rag-bucket <name>]
  * }}}
  *
  *   - `--dry-run` never builds an embedder (so it cannot call any provider and needs no key),
  *     writes nothing, and also audits every rendered number against its fact row.
  *   - `--run` refuses without an explicit `--cap-tokens` in [1, embedding.tokenCap]. A stopped run
  *     resumes on the next `--run` (stored vector keys are skipped).
  *   - `--smoke-queries` embeds the known-answer queries (input type `query`) in one request, with
  *     its own spend ledger under `smoke-queries/` (so the embedding run's manifest and ledger stay
  *     equal), and reports each query's top K. It also refuses without `--cap-tokens`.
  *   - The RAG bucket written into each vector's textS3Uri is `--rag-bucket`, else
  *     `storage.ragBucket` (SCHOLARCHAIN_RAG_BUCKET); with neither, every mode refuses.
  */
object EmbedMain:

  enum Mode:
    case DryRun
    case Run
    case SmokeQueries(file: Path)

  /** @param samples
    *   `--samples N` (dry run only, 0 to [[MaxSamples]]): rendered texts printed per document type
    *   for human review.
    */
  final case class Args(
      mode: Mode,
      graphRunId: String,
      capTokens: Option[Long],
      ragBucket: Option[String],
      samples: Int = 0
  )

  val MaxSamples: Int = 5

  /** Builds the embedder of `--run` and `--smoke-queries`; `--dry-run` never calls it. */
  type EmbedderFactory = (EmbeddingConfig, String => Option[String]) => Either[String, Embedder]

  val defaultFactory: EmbedderFactory = (c, env) =>
    c.requireAdapter.left.map(_.message).flatMap {
      case EmbeddingProvider.VOYAGE => VoyageEmbedder.create(c, env)
      case EmbeddingProvider.FAKE   =>
        Right(
          HashingEmbedder(c.embeddingModelVersion, c.dimension, c.estimate.typicalCharsPerToken)
        )
      case EmbeddingProvider.BEDROCK => Left("the Bedrock embedding adapter arrives in Phase 9")
    }

  val Usage: String =
    "usage: EmbedMain (--dry-run | --run | --smoke-queries <file>) --graph-run-id <sc:run:...> " +
      "[--cap-tokens <N>] [--rag-bucket <name>] [--samples <0-5>, dry run only]; --run and " +
      "--smoke-queries need --cap-tokens"

  def parseArgs(args: Seq[String]): Either[String, Args] =
    val i = args.indexOf("--samples")
    if i < 0 then parseCore(args)
    else
      args.lift(i + 1).flatMap(_.toIntOption).filter(n => n >= 0 && n <= MaxSamples) match
        case None    => Left(s"--samples must be 0 to $MaxSamples")
        case Some(n) =>
          parseCore(args.patch(i, Nil, 2)).flatMap(a =>
            if n > 0 && a.mode != Mode.DryRun then Left("--samples is for --dry-run only")
            else Right(a.copy(samples = n))
          )

  private def parseCore(args: Seq[String]): Either[String, Args] =
    def loop(
        rest: List[String],
        modes: List[Mode],
        run: Option[String],
        cap: Option[String],
        bucket: Option[String]
    ): Either[String, Args] =
      rest match
        case "--dry-run" :: t            => loop(t, Mode.DryRun :: modes, run, cap, bucket)
        case "--run" :: t                => loop(t, Mode.Run :: modes, run, cap, bucket)
        case "--smoke-queries" :: f :: t =>
          loop(t, Mode.SmokeQueries(Paths.get(f)) :: modes, run, cap, bucket)
        case "--graph-run-id" :: v :: t if run.isEmpty  => loop(t, modes, Some(v), cap, bucket)
        case "--cap-tokens" :: v :: t if cap.isEmpty    => loop(t, modes, run, Some(v), bucket)
        case "--rag-bucket" :: v :: t if bucket.isEmpty => loop(t, modes, run, cap, Some(v))
        case Nil                                        =>
          for
            mode <- modes match
              case m :: Nil => Right(m)
              case _        => Left("give exactly one of --dry-run, --run, --smoke-queries <file>")
            g <- run.toRight("--graph-run-id is required")
            c <- cap match
              case None    => Right(None)
              case Some(v) =>
                v.toLongOption
                  .filter(_ >= 1)
                  .map(Some(_))
                  .toRight("--cap-tokens must be a positive integer")
            _ <- mode match
              case Mode.DryRun => Right(())
              case _           =>
                c.toRight("--run and --smoke-queries refuse without an explicit --cap-tokens")
          yield Args(mode, g, c, bucket)
        case other :: _ => Left(s"unexpected or repeated argument: $other")
    loop(args.toList, Nil, None, None, None)

  /** Runs one command; returns the exit code (0 success, 1 failure, 2 refused, 3 stopped at the
    * cap). `env` looks up environment variables by name; `out` receives the report lines.
    */
  def execute(
      args: Seq[String],
      config: ScholarChainConfig,
      env: String => Option[String],
      out: String => Unit,
      factory: EmbedderFactory = defaultFactory,
      clock: RunnerClock = RunnerClock.system,
      random: () => Double = () => ThreadLocalRandom.current().nextDouble()
  ): Int =
    parseArgs(args) match
      case Left(e) =>
        out(s"refused: $e")
        out(Usage)
        2
      case Right(a) =>
        val ec = config.embedding
        val cap = a.capTokens.getOrElse(ec.tokenCap)
        val bucket = a.ragBucket.orElse(config.storage.targets.ragBucket)
        if cap > ec.tokenCap then
          out(
            s"refused: --cap-tokens $cap exceeds the configured embedding.tokenCap ${ec.tokenCap}"
          )
          2
        else if bucket.isEmpty then
          out("refused: no RAG bucket name; pass --rag-bucket or set SCHOLARCHAIN_RAG_BUCKET")
          2
        else
          try prepared(a, config, cap, bucket.get, env, out, factory, clock, random)
          catch
            case e: FactRowException =>
              out(s"failed: a fact row could not be rendered: ${e.getMessage}")
              1
            case NonFatal(e) =>
              out(s"failed: ${e.getClass.getSimpleName}: ${e.getMessage}")
              1

  private def prepared(
      a: Args,
      config: ScholarChainConfig,
      cap: Long,
      bucket: String,
      env: String => Option[String],
      out: String => Unit,
      factory: EmbedderFactory,
      clock: RunnerClock,
      random: () => Double
  ): Int =
    val ec = config.embedding
    val names = config.storage.s3Vectors.indexes
    FactFileSet.open(Paths.get(config.embeddingOutput.factFileRoot), a.graphRunId) match
      case Left(es) =>
        es.foreach(e => out(s"refused: $e"))
        2
      case Right(set) =>
        val layout = EmbeddingRunLayout(
          Paths.get(config.embeddingOutput.outputRoot).resolve(FactFilesLayout.runDir(a.graphRunId))
        )
        val (objects, _) = LocalObjectBackend.store(layout.objectStoreRoot, config.storage.retry)
        val (vectors, _) = LocalVectorBackend.store(
          layout.vectorStoreRoot,
          config.storage.s3Vectors,
          ec.dimension,
          config.storage.retry
        )
        val runner = EmbeddingBatchRunner(
          ec,
          names,
          objects,
          vectors,
          config.storage.s3Vectors.batchSize,
          clock,
          random
        )
        val source = FactFileDocumentSource(
          set,
          names,
          ec.embeddingModelVersion,
          ec.maxRenderedTextChars,
          audit = a.mode == Mode.DryRun,
          samplesPerType = a.samples
        )
        val spec = EmbeddingRunSpec(
          a.graphRunId,
          set.manifestSha256,
          SemanticTemplates.Version,
          bucket,
          cap,
          layout
        )
        out(s"graph run ${a.graphRunId}; fact-files manifest SHA-256 ${set.manifestSha256}")
        out(s"output root ${layout.root}; embedding model version ${ec.embeddingModelVersion}")
        a.mode match
          case Mode.DryRun =>
            runner.dryRun(spec, source) match
              case Left(e) =>
                out(s"refused: ${e.message}")
                2
              case Right(report) =>
                val stats = source.stats
                out(
                  ujson.write(
                    ujson.Obj("dryRun" -> report.toJson, "rendering" -> stats.toJson),
                    indent = 2
                  )
                )
                dryRunTable(report).foreach(out)
                stats.textSamples.foreach { (t, id, text) =>
                  out(s"--- sample $t $id (${text.length} characters)")
                  out(text)
                }
                if stats.auditViolations > 0 then
                  out(
                    s"failed: ${stats.auditViolations} rendered texts carry a number not in their fact row"
                  )
                  1
                else 0
          case Mode.Run =>
            factory(ec, env) match
              case Left(e) =>
                out(s"refused: $e")
                2
              case Right(embedder) =>
                runner.run(spec, source, embedder) match
                  case Left(e) =>
                    out(s"refused: ${e.message}")
                    2
                  case Right(r) =>
                    out(ujson.write(runJson(r), indent = 2))
                    r.status match
                      case EmbeddingRunStatus.COMPLETED      => 0
                      case EmbeddingRunStatus.STOPPED_AT_CAP => 3
                      case _                                 => 1
          case Mode.SmokeQueries(file) =>
            SmokeQueryRun(
              config,
              a.graphRunId,
              file,
              cap,
              bucket,
              layout,
              objects,
              vectors,
              clock,
              random
            )
              .execute(env, out, factory)

  private def f2(d: Double): String = String.format(java.util.Locale.ROOT, "%.2f", d)
  private def f6(d: Double): String = String.format(java.util.Locale.ROOT, "%.6f", d)

  private def dryRunTable(r: DryRunReport): Vector[String] =
    val header =
      "index | documents | already embedded | pending | characters | tokens (chars/3) | " +
        "tokens (chars/4) | requests | minutes at throttle (chars/3, chars/4) | USD (chars/3, chars/4)"
    (header +: (r.perIndex :+ r.total).map { e =>
      Vector(
        e.index,
        e.documents.toString,
        e.alreadyEmbedded.toString,
        e.pendingDocuments.toString,
        e.pendingCharacters.toString,
        e.conservativeTokens.toString,
        e.typicalTokens.toString,
        e.requests.toString,
        s"${f2(e.conservativeSeconds / 60.0)}, ${f2(e.typicalSeconds / 60.0)}",
        s"${f6(e.conservativeDollars)}, ${f6(e.typicalDollars)}"
      ).mkString(" | ")
    }) :+ s"cap ${r.capTokens} tokens; tokens already spent ${r.tokensAlreadySpent}; conservative estimate fits the cap: ${r.conservativeFitsCap}"

  private def runJson(r: EmbeddingRunResult): ujson.Obj = ujson.Obj(
    "mode" -> "run",
    "embeddingRunId" -> r.embeddingRunId,
    "attempt" -> r.attempt,
    "status" -> r.status.toString,
    "manifestPath" -> r.manifestPath.fold[ujson.Value](ujson.Null)(p => ujson.Str(p.toString)),
    "manifestSha256" -> r.manifestSha256.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "requests" -> r.requests.toDouble,
    "tokens" -> r.tokens.toDouble,
    "retries" -> r.retries.toDouble,
    "failures" -> r.failures.toDouble,
    "embedded" -> r.embedded.toDouble,
    "failedDocuments" -> r.failedDocuments.toDouble,
    "throttleWaitMs" -> r.throttleWaitMs.toDouble,
    "problems" -> ujson.Arr.from(r.problems.map(ujson.Str(_)))
  )

  /** Entry point. Configuration comes from the versioned files and the process environment; a
    * failed or refused command ends with an exception (so `sbt runMain` reports it) instead of
    * `System.exit`.
    */
  def main(args: Array[String]): Unit =
    val config = ConfigLoader.loadFromProcessEnvironment() match
      case Right(c) => c
      case Left(es) =>
        es.foreach(e => System.out.println(s"refused: ${e.message}"))
        throw IllegalStateException("EmbedMain: configuration is invalid")
    val code = execute(args.toSeq, config, name => sys.env.get(name), s => System.out.println(s))
    if code != 0 then throw IllegalStateException(s"EmbedMain ended with exit code $code")

/** The `--smoke-queries` command: one query-embedding request (with its own spend ledger and the
  * token cap checked before and after it), then each query's top K from the local vector store.
  */
private final class SmokeQueryRun(
    config: ScholarChainConfig,
    graphRunId: String,
    file: Path,
    cap: Long,
    bucket: String,
    layout: EmbeddingRunLayout,
    objects: scholarchain.storage.objectstore.ObjectStore,
    vectors: scholarchain.storage.vector.VectorStore,
    clock: RunnerClock,
    random: () => Double
):
  private val ec = config.embedding
  private val maxTopK = config.storage.s3Vectors.maxTopK

  def dir: Path = layout.root.resolve("smoke-queries")

  def execute(
      env: String => Option[String],
      out: String => Unit,
      factory: EmbedMain.EmbedderFactory
  ): Int =
    KnownAnswerQueries.load(file, maxTopK) match
      case Left(es) =>
        es.foreach(e => out(s"refused: $e"))
        2
      case Right(q) if q.graphRunId != graphRunId =>
        out(s"refused: $file is for graph run ${q.graphRunId}, not $graphRunId")
        2
      case Right(q) if q.queries.size > ec.maxInputsPerRequest =>
        out(s"refused: more queries than embedding.maxInputsPerRequest ${ec.maxInputsPerRequest}")
        2
      case Right(q) =>
        factory(ec, env) match
          case Left(e) =>
            out(s"refused: $e")
            2
          case Right(embedder) if embedder.embeddingModelVersion != ec.embeddingModelVersion =>
            out("refused: the embedder's model version is not the configured one")
            2
          case Right(embedder) => withEmbedder(q, embedder, out)

  private def withEmbedder(q: KnownAnswerQueries, embedder: Embedder, out: String => Unit): Int =
    val fileSha = FactFileSet.sha256Hex(file)
    val opened = for
      runId <- EmbeddingRunId
        .of(graphRunId, fileSha, KnownAnswerQueries.Version, ec.embeddingModelVersion)
        .left
        .map(_.message)
      ledger <- SpendLedger.open(
        dir.resolve("spend-ledger.jsonl"),
        runId,
        ec.freeAllowanceTokens,
        ec.pricePerMillionTokensUsd
      )
    yield ledger
    opened match
      case Left(e) =>
        out(s"refused: $e")
        2
      case Right(ledger) =>
        val texts = q.queries.map(_.text)
        val estimate = texts.map(t => ec.estimate.conservativeTokens(t.length.toLong)).sum
        val retrier = Retrier(ec.retry, clock.sleep, random)
        var attempt = 1
        var result: Option[Either[String, EmbeddingBatch]] = None
        while result.isEmpty do
          if ledger.cumulativeTokens + estimate > cap then
            result = Some(
              Left(
                s"stopped at the cap: ${ledger.cumulativeTokens} used, about $estimate needed, cap $cap"
              )
            )
          else
            val response =
              try
                embedder
                  .embed(texts, EmbeddingInputType.QUERY)
                  .flatMap(Embedder.checkBatch(texts.size, ec.dimension, _))
              catch
                case NonFatal(e) =>
                  Left(EmbeddingFailure.Permanent(s"embedder threw ${e.getClass.getSimpleName}"))
            val (outcome, tokens) = response match
              case Right(b) => (EmbeddingRequestOutcome.SUCCEEDED, b.totalTokens)
              case Left(_: EmbeddingFailure.Transient) =>
                (EmbeddingRequestOutcome.TRANSIENT_FAILURE, 0L)
              case Left(_) => (EmbeddingRequestOutcome.PERMANENT_FAILURE, 0L)
            ledger.append(
              Instant.ofEpochMilli(clock.nowMs()),
              EmbeddingInputType.QUERY,
              None,
              texts.size,
              attempt,
              outcome,
              tokens
            ) match
              case Left(e)  => result = Some(Left(e))
              case Right(_) =>
                response match
                  case Right(b) => result = Some(Right(b))
                  case Left(EmbeddingFailure.Transient(why, hint))
                      if attempt < ec.retry.maxAttempts =>
                    val wait = math.min(
                      ec.retry.maxBackoffMs,
                      math.max(hint.getOrElse(0L), retrier.delayMs(attempt))
                    )
                    out(s"transient failure ($why); retrying in $wait ms")
                    clock.sleep(wait)
                    attempt += 1
                  case Left(f) => result = Some(Left(s"query embedding failed: ${f.message}"))
        result.get match
          case Left(e) =>
            out(s"failed: $e")
            if e.startsWith("stopped at the cap") then 3 else 1
          case Right(batch) => report(q, embedder, batch, ledger, out)

  private def report(
      q: KnownAnswerQueries,
      embedder: Embedder,
      batch: EmbeddingBatch,
      ledger: SpendLedger,
      out: String => Unit
  ): Int =
    val retriever = SemanticRetriever(
      embedder,
      vectors,
      objects,
      config.storage.s3Vectors.indexes,
      bucket,
      maxTopK,
      KnownAnswerQueries.MaxQueryChars
    )
    val results = q.queries.zip(batch.vectors).map { (k, v) =>
      val t = VectorDocumentType.fromWireName(k.documentType).get
      retriever.retrieveByVector(v.toVector, t, q.topK, Map.empty) match
        case Left(e) =>
          ujson.Obj(
            "id" -> k.id,
            "text" -> k.text,
            "expectedEntityId" -> k.expectedEntityId,
            "error" -> e,
            "found" -> false
          )
        case Right(hits) =>
          val rank = hits.indexWhere(_.entityId == k.expectedEntityId)
          ujson.Obj(
            "id" -> k.id,
            "text" -> k.text,
            "documentType" -> k.documentType,
            "expectedEntityId" -> k.expectedEntityId,
            "found" -> (rank >= 0),
            "rank" -> (if rank >= 0 then ujson.Num(rank + 1) else ujson.Null),
            "top" -> ujson.Arr.from(
              hits.map(h =>
                ujson.Obj(
                  "entityId" -> h.entityId,
                  "score" -> h.score,
                  "snippet" -> h.snippet.take(120)
                )
              )
            )
          )
    }
    val found = results.count(_("found").bool)
    val json = ujson.Obj(
      "mode" -> "smoke-queries",
      "graphRunId" -> graphRunId,
      "embeddingModelVersion" -> embedder.embeddingModelVersion,
      "topK" -> q.topK,
      "queries" -> q.queries.size,
      "found" -> found,
      "queryTokens" -> batch.totalTokens.toDouble,
      "ledgerCumulativeTokens" -> ledger.cumulativeTokens.toDouble,
      "results" -> ujson.Arr.from(results)
    )
    val attemptDir =
      Iterator.from(1).map(n => dir.resolve(f"attempt=$n%03d")).find(p => !Files.exists(p)).get
    Files.createDirectories(attemptDir)
    Files.write(
      attemptDir.resolve("results.json"),
      ujson.write(json, indent = 2).getBytes(StandardCharsets.UTF_8),
      StandardOpenOption.CREATE_NEW,
      StandardOpenOption.WRITE
    )
    out(ujson.write(json, indent = 2))
    out(
      s"known-answer queries: $found of ${q.queries.size} found in the top ${q.topK}; results at ${attemptDir.resolve("results.json")}"
    )
    0
