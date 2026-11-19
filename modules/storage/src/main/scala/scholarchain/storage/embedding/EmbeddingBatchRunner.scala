package scholarchain.storage.embedding

import java.nio.channels.{FileChannel, FileLock}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.Instant
import java.util.concurrent.ThreadLocalRandom

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import scholarchain.core.config.{EmbeddingConfig, VectorIndexNames}
import scholarchain.core.embedding.*
import scholarchain.core.ids.EmbeddingRunId
import scholarchain.core.model.LoadTarget
import scholarchain.core.semantic.{SemanticDocument, SemanticDocumentContract}
import scholarchain.core.storage.{LedgerEntryKey, LedgerStatus, RunLedgerItem, VectorDocumentType}
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.{Digests, Retrier, WriteOutcome, WriteReport}
import scholarchain.storage.objectstore.{ObjectStore, PutResult}
import scholarchain.storage.vector.{VectorRecord, VectorStore}

/** Where an embedding run keeps its local state, all under one root (for example
  * `target/embeddings/run=<graph run hex>/`):
  *   - `objects/`: the local object store (a
  *     [[scholarchain.storage.objectstore.LocalObjectBackend]] root; texts at
  *     `objects/rag/texts/<index>/run_id=<hex>/<sha>.json`).
  *   - `vectors/`: the local vector store (a [[scholarchain.storage.vector.LocalVectorBackend]]
  *     root).
  *   - `spend-ledger.jsonl`: the spend ledger (append-only, across resumed invocations).
  *   - `manifests/attempt=NNN/`: per invocation, `embedding-run-manifest.json` and
  *     `run-ledger.jsonl` (RunLedger rows), created new; never overwritten.
  *   - `.lock`: held while a run writes, so two runs never write one root.
  */
final case class EmbeddingRunLayout(root: Path):
  def objectStoreRoot: Path = root.resolve("objects")
  def vectorStoreRoot: Path = root.resolve("vectors")
  def spendLedgerPath: Path = root.resolve("spend-ledger.jsonl")
  def manifestsDir: Path = root.resolve("manifests")
  def lockFile: Path = root.resolve(".lock")
  def attemptDir(n: Int): Path = manifestsDir.resolve(f"attempt=$n%03d")

  def outputRoots: EmbeddingOutputRoots =
    EmbeddingOutputRoots(
      objectStoreRoot.toString,
      vectorStoreRoot.toString,
      spendLedgerPath.toString
    )

/** What one invocation embeds.
  *
  * @param graphRunId
  *   the graph run whose fact files the documents were rendered from; every document must carry it.
  * @param factFilesManifestSha256
  *   SHA-256 of the fact-files manifest (an input of the embedding run ID).
  * @param templateVersion
  *   the rendering template version; every document must carry it.
  * @param ragBucket
  *   the RAG bucket name written into each vector's `textS3Uri` (the future S3 location).
  * @param capTokens
  *   the token cap of this invocation: at least 1 and at most the configured `tokenCap`. It bounds
  *   the usage-reported tokens of the whole run (every invocation's ledger lines).
  */
final case class EmbeddingRunSpec(
    graphRunId: String,
    factFilesManifestSha256: String,
    templateVersion: String,
    ragBucket: String,
    capTokens: Long,
    layout: EmbeddingRunLayout
)

/** A re-openable stream of semantic documents. The runner traverses it twice (a check pass and a
  * write pass); both traversals must yield the same documents in the same order.
  */
trait DocumentSource:
  def withDocuments[A](f: Iterator[SemanticDocument] => A): A

object DocumentSource:
  def of(documents: Vector[SemanticDocument]): DocumentSource = new DocumentSource:
    def withDocuments[A](f: Iterator[SemanticDocument] => A): A = f(documents.iterator)

/** Time source and sleeper of the runner (tests use a virtual clock). */
trait RunnerClock:
  def nowMs(): Long
  def sleep(ms: Long): Unit

object RunnerClock:
  val system: RunnerClock = new RunnerClock:
    def nowMs(): Long = System.currentTimeMillis()
    def sleep(ms: Long): Unit = if ms > 0 then Thread.sleep(ms)

/** Refusal before any embedding request (invalid input, inconsistent state). */
final case class EmbeddingRunError(reasons: Vector[String]):
  def message: String = reasons.mkString("; ")

/** Dry-run figures of one index (or the total). Tokens, requests, duration, and dollars cover the
  * pending documents (those whose vector key is not stored yet).
  *
  * @param conservativeTokens
  *   `sum ceil(characters / conservativeCharsPerToken)` per document (the cap-enforcing figure).
  * @param typicalTokens
  *   `sum ceil(characters / typicalCharsPerToken)` per document.
  * @param requests
  *   requests the run would make, packed exactly as the run packs them.
  * @param conservativeSeconds
  *   `60 * max(requests / requestsPerMinute, conservativeTokens / tokensPerMinute)`: the throttle
  *   bound (provider latency not included).
  * @param conservativeDollars
  *   dollars beyond the free allowance, counting the ledger's tokens and earlier indexes first.
  */
final case class IndexEstimate(
    index: String,
    documentType: String,
    documents: Long,
    alreadyEmbedded: Long,
    pendingDocuments: Long,
    pendingCharacters: Long,
    conservativeTokens: Long,
    typicalTokens: Long,
    requests: Long,
    conservativeSeconds: Double,
    typicalSeconds: Double,
    conservativeDollars: Double,
    typicalDollars: Double
):
  def toJson: ujson.Obj = ujson.Obj(
    "index" -> index,
    "documentType" -> documentType,
    "documents" -> documents.toDouble,
    "alreadyEmbedded" -> alreadyEmbedded.toDouble,
    "pendingDocuments" -> pendingDocuments.toDouble,
    "pendingCharacters" -> pendingCharacters.toDouble,
    "conservativeTokens" -> conservativeTokens.toDouble,
    "typicalTokens" -> typicalTokens.toDouble,
    "requests" -> requests.toDouble,
    "conservativeSeconds" -> conservativeSeconds,
    "typicalSeconds" -> typicalSeconds,
    "conservativeDollars" -> conservativeDollars,
    "typicalDollars" -> typicalDollars
  )

/** Result of a dry run: no embedding request was made and nothing was written. */
final case class DryRunReport(
    embeddingRunId: String,
    embeddingModelVersion: String,
    graphRunId: String,
    templateVersion: String,
    perIndex: Vector[IndexEstimate],
    total: IndexEstimate,
    tokensAlreadySpent: Long,
    capTokens: Long,
    conservativeFitsCap: Boolean,
    maxInputsPerRequest: Int,
    maxTokensPerRequest: Long,
    requestsPerMinute: Int,
    tokensPerMinute: Long,
    freeAllowanceTokens: Long,
    pricePerMillionTokensUsd: Double
):
  def toJson: ujson.Obj = ujson.Obj(
    "mode" -> "dry-run",
    "embeddingRunId" -> embeddingRunId,
    "embeddingModelVersion" -> embeddingModelVersion,
    "graphRunId" -> graphRunId,
    "templateVersion" -> templateVersion,
    "perIndex" -> ujson.Arr.from(perIndex.map(_.toJson)),
    "total" -> total.toJson,
    "tokensAlreadySpent" -> tokensAlreadySpent.toDouble,
    "capTokens" -> capTokens.toDouble,
    "conservativeFitsCap" -> conservativeFitsCap,
    "maxInputsPerRequest" -> maxInputsPerRequest,
    "maxTokensPerRequest" -> maxTokensPerRequest.toDouble,
    "requestsPerMinute" -> requestsPerMinute,
    "tokensPerMinute" -> tokensPerMinute.toDouble,
    "freeAllowanceTokens" -> freeAllowanceTokens.toDouble,
    "pricePerMillionTokensUsd" -> pricePerMillionTokensUsd
  )

/** Result of one run invocation.
  *
  * @param manifest
  *   the validated embedding-run manifest written for this invocation; None only when it could not
  *   be valid (see `problems`), in which case the ledger still records every request.
  * @param requests
  *   requests (attempts) made by this invocation; `tokens`, `retries`, and `failures` likewise.
  */
final case class EmbeddingRunResult(
    embeddingRunId: String,
    attempt: Int,
    status: EmbeddingRunStatus,
    manifest: Option[EmbeddingRunManifest],
    manifestPath: Option[Path],
    manifestSha256: Option[String],
    runLedgerPath: Option[Path],
    runLedger: Vector[RunLedgerItem],
    requests: Long,
    tokens: Long,
    retries: Long,
    failures: Long,
    embedded: Long,
    failedDocuments: Long,
    textReport: WriteReport,
    vectorReport: WriteReport,
    throttleWaitMs: Long,
    problems: Vector[String]
)

/** Sliding one-minute request and token throttle. Before a request it waits until fewer than
  * `requestsPerMinute` requests were sent in the last 60 s and the tokens sent in that window plus
  * the request's estimate fit `tokensPerMinute`. A request's window entry holds its estimate until
  * the response reports the actual usage.
  */
final class RequestThrottle(requestsPerMinute: Int, tokensPerMinute: Long, clock: RunnerClock):
  require(requestsPerMinute >= 1 && tokensPerMinute >= 1)
  private final class Entry(val at: Long, var tokens: Long)
  private val window = mutable.ArrayDeque.empty[Entry]
  private var waited = 0L

  def waitedMs: Long = waited

  private def expire(now: Long): Unit =
    while window.nonEmpty && window.head.at <= now - RequestThrottle.WindowMs do window.removeHead()

  /** Waits as needed, then records a request with `estimatedTokens`. */
  def acquire(estimatedTokens: Long): Unit =
    var done = false
    while !done do
      val now = clock.nowMs()
      expire(now)
      val tokens = window.iterator.map(_.tokens).sum
      if window.isEmpty || (window.size < requestsPerMinute && tokens + estimatedTokens <= tokensPerMinute)
      then
        window.append(Entry(now, estimatedTokens))
        done = true
      else
        val pause = math.max(1L, window.head.at + RequestThrottle.WindowMs - now)
        waited += pause
        clock.sleep(pause)

  /** Replaces the last request's estimate with its usage-reported tokens (0 for a failure). */
  def settle(actualTokens: Long): Unit = window.lastOption.foreach(_.tokens = actualTokens)

object RequestThrottle:
  val WindowMs: Long = 60000L

/** The embedding batch runner: reads semantic documents, embeds the ones whose vector key is not
  * stored yet through the core [[Embedder]] port, and writes each text to the [[ObjectStore]] (its
  * s3-layout-v1 key) and each vector to the [[VectorStore]] (s3-vectors-metadata-v1 metadata whose
  * `textS3Uri` points at that key).
  *
  * Guarantees:
  *   - Nothing is requested before every document passed its checks (contract, configured length
  *     and index, graph run, template and model version, metadata, distinct vector keys).
  *   - Resume: a document whose vector key is stored is skipped (the key includes the text hash and
  *     the model version, so a changed text gets a new key). A stored key whose metadata names
  *     another text hash is refused as a forged collision before any request.
  *   - Requests hold at most `maxInputsPerRequest` texts and at most `maxTokensPerRequest`
  *     conservatively estimated tokens, and never mix indexes.
  *   - Token cap: before each request (every attempt) the run stops cleanly, resumable, when the
  *     ledger's tokens plus the request's conservative estimate could pass `capTokens`; after each
  *     response the usage-reported tokens are added and the run stops if the cap is reached or
  *     passed.
  *   - Throttle: the configured requests and tokens per minute ([[RequestThrottle]]).
  *   - Transient failures are retried up to the configured attempts with full-jitter backoff (at
  *     least the provider's Retry-After hint, at most the maximum backoff); a permanent failure, or
  *     a transient one after the last attempt, stops the run (STOPPED_ON_FAILURE).
  *   - Every attempt is one spend-ledger line, written before its texts and vectors.
  *   - At the end a new `manifests/attempt=NNN/` holds the validated embedding-run manifest (its
  *     totals equal the ledger's) and the RunLedger rows.
  *
  * The runner never deletes or overwrites stored data, and never logs texts or keys.
  *
  * @param vectorBatchSize
  *   vectors per put (`storage.s3Vectors.batchSize`).
  * @param random
  *   uniform in [0, 1), for backoff jitter.
  */
final class EmbeddingBatchRunner(
    config: EmbeddingConfig,
    indexNames: VectorIndexNames,
    objects: ObjectStore,
    vectors: VectorStore,
    vectorBatchSize: Int,
    clock: RunnerClock,
    random: () => Double
):
  import EmbeddingBatchRunner.*

  require(vectorBatchSize >= 1, "vectorBatchSize must be >= 1")

  private val modelVersion = config.embeddingModelVersion
  private val estimate = config.estimate
  private def conservative(d: SemanticDocument): Long =
    estimate.conservativeTokens(d.renderedText.length.toLong)

  // ---- shared check pass -----------------------------------------------------------------------

  private final class Tally(val index: String, val documentType: VectorDocumentType):
    var documents = 0L
    var existingOther = 0L
    var existingSame = 0L
    var pending = 0L
    var pendingChars = 0L
    var conservativeTokens = 0L
    var typicalTokens = 0L
    var requests = 0L
    var packCount = 0
    var packTokens = 0L

    /** Packs one pending document exactly as the run does; counts a request when one closes. */
    def pack(tokens: Long): Unit =
      if packCount > 0 &&
        (packCount + 1 > config.maxInputsPerRequest || packTokens + tokens > config.maxTokensPerRequest)
      then
        requests += 1
        packCount = 0
        packTokens = 0L
      packCount += 1
      packTokens += tokens

    def closePack(): Unit =
      if packCount > 0 then
        requests += 1
        packCount = 0
        packTokens = 0L

  private final case class Checked(
      tallies: Vector[Tally],
      errors: Vector[String],
      errorCount: Long
  )

  private def runIdOf(spec: EmbeddingRunSpec): Either[EmbeddingRunError, String] =
    EmbeddingRunId
      .of(spec.graphRunId, spec.factFilesManifestSha256, spec.templateVersion, modelVersion)
      .left
      .map(e => EmbeddingRunError(Vector(e.message)))

  private def specErrors(spec: EmbeddingRunSpec): Vector[String] =
    Vector(
      Option.when(spec.capTokens < 1 || spec.capTokens > config.tokenCap)(
        s"the token cap must be in [1, ${config.tokenCap}] (the configured tokenCap)"
      ),
      Option.when(spec.ragBucket == null || !BucketForm.matches(spec.ragBucket))(
        "ragBucket must be an S3 bucket name"
      ),
      Option.when(spec.layout == null)("layout is required")
    ).flatten

  /** Traverses the documents: checks each one, looks up stored keys in groups, and hands every
    * pending document to `onPending` (which returns false to stop the traversal).
    */
  private def traverse(
      spec: EmbeddingRunSpec,
      runId: String,
      source: DocumentSource,
      onPending: (Tally, SemanticDocument) => Boolean
  ): Either[EmbeddingRunError, Checked] =
    val tallies = mutable.LinkedHashMap.empty[String, Tally]
    VectorDocumentType.values.foreach { t =>
      val ix = SemanticDocumentContract.indexFor(t, indexNames)
      tallies(ix) = Tally(ix, t)
    }
    val seen = mutable.HashSet.empty[String]
    val errors = ArrayBuffer.empty[String]
    var errorCount = 0L
    var storeError: Option[String] = None
    var stopped = false
    val groups = mutable.LinkedHashMap.empty[String, ArrayBuffer[SemanticDocument]]

    def invalid(ref: String, reasons: Seq[String]): Unit =
      errorCount += 1
      if errors.size < MaxErrorSamples then errors += s"$ref: ${reasons.mkString("; ")}"

    def flush(index: String): Unit =
      val group = groups.remove(index).getOrElse(ArrayBuffer.empty)
      if group.nonEmpty && storeError.isEmpty && !stopped then
        vectors.getMetadata(index, group.map(_.vectorKey).toVector) match
          case Left(e)      => storeError = Some(s"vector store lookup failed: $e")
          case Right(found) =>
            val tally = tallies(index)
            group.foreach { d =>
              if !stopped then
                found.get(d.vectorKey) match
                  case Some(m) if m.textHash != d.textHash =>
                    invalid(d.vectorKey, Seq("stored vector names another text hash (collision)"))
                  case Some(m) if m.runId == runId => tally.existingSame += 1
                  case Some(_)                     => tally.existingOther += 1
                  case None                        =>
                    tally.pending += 1
                    tally.pendingChars += d.renderedText.length
                    val c = conservative(d)
                    tally.conservativeTokens += c
                    tally.typicalTokens += estimate.typicalTokens(d.renderedText.length.toLong)
                    tally.pack(c)
                    if !onPending(tally, d) then stopped = true
            }

    source.withDocuments { it =>
      while it.hasNext && storeError.isEmpty && !stopped do
        val d = it.next()
        if d == null then invalid("document", Seq("is null"))
        else
          val ref = Option(d.vectorKey).getOrElse(String.valueOf(d.entityId))
          val reasons =
            (SemanticDocumentContract.validate(d) ++
              SemanticDocumentContract.checkConfigured(d, config.maxRenderedTextChars, indexNames))
              .map(_.message) ++
              Option.when(d.graphRunId != spec.graphRunId)(
                "graphRunId is not the run's graph run"
              ) ++
              Option.when(d.templateVersion != spec.templateVersion)(
                "templateVersion is not the run's template version"
              ) ++
              Option.when(d.embeddingModelVersion != modelVersion)(
                s"embeddingModelVersion must be $modelVersion"
              )
          val metaErrors =
            if reasons.nonEmpty then Vector.empty
            else
              SemanticDocumentContract
                .vectorMetadata(d, spec.ragBucket, runId)
                .left
                .toOption
                .toVector
                .flatten
                .map(_.message) ++
                Option.when(conservative(d) > config.maxTokensPerRequest)(
                  "the text's token estimate exceeds maxTokensPerRequest"
                )
          val all = reasons ++ metaErrors
          if all.nonEmpty then invalid(ref, all)
          else if !seen.add(d.vectorKey) then invalid(ref, Seq("vector key repeated in the input"))
          else
            val tally = tallies(d.index)
            tally.documents += 1
            val g = groups.getOrElseUpdate(d.index, ArrayBuffer.empty)
            g += d
            if g.size >= VectorStore.MaxGetKeys then flush(d.index)
      groups.keys.toVector.foreach(flush)
    }
    storeError match
      case Some(e) => Left(EmbeddingRunError(Vector(e)))
      case None    =>
        tallies.values.foreach(_.closePack())
        Right(Checked(tallies.values.toVector, errors.toVector, errorCount))

  private def refuseInvalid(c: Checked): Option[EmbeddingRunError] =
    if c.errorCount > 0 then
      Some(
        EmbeddingRunError(
          s"${c.errorCount} documents failed their checks; no request was made" +: c.errors
        )
      )
    else if c.tallies.forall(_.documents == 0) then
      Some(EmbeddingRunError(Vector("no documents to embed")))
    else None

  // ---- dry run ---------------------------------------------------------------------------------

  /** Reports what a run would do. Makes no embedding request and writes nothing; it reads the
    * vector store (to skip stored keys) and the spend ledger (tokens already spent).
    */
  def dryRun(
      spec: EmbeddingRunSpec,
      source: DocumentSource
  ): Either[EmbeddingRunError, DryRunReport] =
    val se = specErrors(spec)
    if se.nonEmpty then Left(EmbeddingRunError(se))
    else
      for
        runId <- runIdOf(spec)
        spent <- SpendLedger
          .read(spec.layout.spendLedgerPath)
          .left
          .map(e => EmbeddingRunError(Vector(e)))
          .flatMap(lines =>
            if lines.exists(_.embeddingRunId != runId) then
              Left(EmbeddingRunError(Vector("the spend ledger belongs to another embedding run")))
            else Right(lines.lastOption.map(_.cumulativeTokens).getOrElse(0L))
          )
        checked <- traverse(spec, runId, source, (_, _) => true)
        _ <- refuseInvalid(checked).toLeft(())
      yield
        val rpm = config.throttle.requestsPerMinute.toDouble
        val tpm = config.throttle.tokensPerMinute.toDouble
        def seconds(requests: Long, tokens: Long) = 60.0 * math.max(requests / rpm, tokens / tpm)
        def dollars(t: Long) =
          EmbeddingCost.dollars(t, config.freeAllowanceTokens, config.pricePerMillionTokensUsd)
        val used = checked.tallies.filter(_.documents > 0)
        var cumC = spent
        var cumT = spent
        val per = used.map { t =>
          val dc = dollars(cumC + t.conservativeTokens) - dollars(cumC)
          val dt = dollars(cumT + t.typicalTokens) - dollars(cumT)
          cumC += t.conservativeTokens
          cumT += t.typicalTokens
          IndexEstimate(
            t.index,
            t.documentType.wireName,
            t.documents,
            t.existingOther + t.existingSame,
            t.pending,
            t.pendingChars,
            t.conservativeTokens,
            t.typicalTokens,
            t.requests,
            seconds(t.requests, t.conservativeTokens),
            seconds(t.requests, t.typicalTokens),
            dc,
            dt
          )
        }
        val totReq = per.map(_.requests).sum
        val totC = per.map(_.conservativeTokens).sum
        val totT = per.map(_.typicalTokens).sum
        val total = IndexEstimate(
          "total",
          "all",
          per.map(_.documents).sum,
          per.map(_.alreadyEmbedded).sum,
          per.map(_.pendingDocuments).sum,
          per.map(_.pendingCharacters).sum,
          totC,
          totT,
          totReq,
          seconds(totReq, totC),
          seconds(totReq, totT),
          dollars(spent + totC) - dollars(spent),
          dollars(spent + totT) - dollars(spent)
        )
        DryRunReport(
          runId,
          modelVersion,
          spec.graphRunId,
          spec.templateVersion,
          per,
          total,
          spent,
          spec.capTokens,
          spent + totC <= spec.capTokens,
          config.maxInputsPerRequest,
          config.maxTokensPerRequest,
          config.throttle.requestsPerMinute,
          config.throttle.tokensPerMinute,
          config.freeAllowanceTokens,
          config.pricePerMillionTokensUsd
        )

  // ---- run -------------------------------------------------------------------------------------

  private def previousManifests(
      layout: EmbeddingRunLayout
  ): Either[String, Vector[EmbeddingRunManifest]] =
    val dir = layout.manifestsDir
    if !Files.isDirectory(dir) then Right(Vector.empty)
    else
      val attempts =
        Using.resource(Files.list(dir))(_.iterator().asScala.toVector).sortBy(_.toString)
      attempts.foldLeft[Either[String, Vector[EmbeddingRunManifest]]](Right(Vector.empty)) {
        (acc, a) =>
          acc.flatMap { ms =>
            val f = a.resolve(ManifestFileName)
            if !Files.isRegularFile(f) then Right(ms)
            else
              Wire
                .decode[EmbeddingRunManifest](Files.readString(f, StandardCharsets.UTF_8))
                .left
                .map(es => s"$f: ${es.map(_.message).mkString("; ")}")
                .map(ms :+ _)
          }
      }

  private def nextAttempt(layout: EmbeddingRunLayout): Int =
    val dir = layout.manifestsDir
    if !Files.isDirectory(dir) then 1
    else
      Using
        .resource(Files.list(dir))(_.iterator().asScala.toVector)
        .flatMap(p => AttemptForm.unapplySeq(p.getFileName.toString).flatMap(_.headOption))
        .map(_.toInt)
        .maxOption
        .getOrElse(0) + 1

  private def withLock[A](layout: EmbeddingRunLayout)(
      body: => Either[EmbeddingRunError, A]
  ): Either[EmbeddingRunError, A] =
    Files.createDirectories(layout.root)
    Using.resource(
      FileChannel.open(layout.lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
    ) { ch =>
      val lock: FileLock =
        try ch.tryLock()
        catch case _: java.nio.channels.OverlappingFileLockException => null
      if lock == null then Left(EmbeddingRunError(Vector(s"another run holds ${layout.lockFile}")))
      else
        try body
        finally lock.release()
    }

  private def asOutcome(r: PutResult): WriteOutcome = r match
    case PutResult.Written(_)   => WriteOutcome.Written
    case PutResult.Unchanged(_) => WriteOutcome.Unchanged
    case PutResult.Conflict(s)  =>
      WriteOutcome.Conflict(s"a different object is stored (sha256 ${s.getOrElse("unknown")})")
    case PutResult.Rejected(rs) => WriteOutcome.Rejected(rs)
    case PutResult.Failed(e)    => WriteOutcome.Failed(e)

  /** Embeds the pending documents and writes texts, vectors, the ledger, and the manifest. Left
    * means nothing was requested (a refusal); every other outcome is a Right whose `status` says
    * how the run ended.
    */
  def run(
      spec: EmbeddingRunSpec,
      source: DocumentSource,
      embedder: Embedder
  ): Either[EmbeddingRunError, EmbeddingRunResult] =
    val se = specErrors(spec) ++
      Option.when(embedder == null)("embedder is required") ++
      Option.when(embedder != null && embedder.embeddingModelVersion != modelVersion)(
        s"the embedder's model version must be the configured $modelVersion"
      ) ++
      Option.when(embedder != null && embedder.dimension != config.dimension)(
        s"the embedder's dimension must be the configured ${config.dimension}"
      )
    if se.nonEmpty then Left(EmbeddingRunError(se))
    else
      runIdOf(spec).flatMap(runId =>
        withLock(spec.layout)(runLocked(spec, source, embedder, runId))
      )

  private def runLocked(
      spec: EmbeddingRunSpec,
      source: DocumentSource,
      embedder: Embedder,
      runId: String
  ): Either[EmbeddingRunError, EmbeddingRunResult] =
    val layout = spec.layout
    val started = Instant.ofEpochMilli(clock.nowMs())
    val prepared = for
      previous <- previousManifests(layout).left.map(e => EmbeddingRunError(Vector(e)))
      _ <-
        if previous.exists(_.embeddingRunId != runId) then
          Left(EmbeddingRunError(Vector(s"${layout.manifestsDir} holds another embedding run")))
        else Right(())
      ledger <- SpendLedger
        .open(
          layout.spendLedgerPath,
          runId,
          config.freeAllowanceTokens,
          config.pricePerMillionTokensUsd
        )
        .left
        .map(e => EmbeddingRunError(Vector(e)))
      _ <-
        if ledger.cumulativeTokens > spec.capTokens then
          Left(
            EmbeddingRunError(
              Vector(
                s"the run already used ${ledger.cumulativeTokens} tokens, more than the cap ${spec.capTokens}"
              )
            )
          )
        else Right(())
      _ <- indexNames.all.distinct.foldLeft[Either[EmbeddingRunError, Unit]](Right(())) {
        (acc, ix) =>
          acc.flatMap(_ =>
            vectors
              .getMetadata(ix, Vector.empty)
              .left
              .map(e => EmbeddingRunError(Vector(e)))
              .map(_ => ())
          )
      }
      checked <- traverse(spec, runId, source, (_, _) => true)
      _ <- refuseInvalid(checked).toLeft(())
    yield (previous, ledger, checked)

    prepared.map { (previous, ledger, checked) =>
      val linesBefore = ledger.lines.size
      val retrier = Retrier(config.retry, _ => (), random)
      val throttle = RequestThrottle(
        config.throttle.requestsPerMinute,
        config.throttle.tokensPerMinute,
        clock
      )
      var status: EmbeddingRunStatus = EmbeddingRunStatus.COMPLETED
      val problems = ArrayBuffer.empty[String]
      var textReport = WriteReport.empty
      var vectorReport = WriteReport.empty
      val embeddedNow = mutable.HashMap.empty[String, Long].withDefaultValue(0L)
      val failedNow = mutable.HashMap.empty[String, Long].withDefaultValue(0L)
      var stop = false
      var capPassed = false

      def stopWith(s: EmbeddingRunStatus, why: String): Unit =
        status = s
        stop = true
        problems += why

      def writeOutputs(
          index: String,
          docs: Vector[SemanticDocument],
          batch: EmbeddingBatch
      ): Boolean =
        val records = ArrayBuffer.empty[VectorRecord]
        var ok = true
        docs.zip(batch.vectors).foreach { (d, v) =>
          if ok then
            val textPut = for
              loc <- SemanticDocumentContract
                .textLocation(d)
                .left
                .map(_.map(_.message).mkString("; "))
              prov <- SemanticTextObject.provenance(d)
            yield objects.put(loc, SemanticTextObject.encode(d), prov)
            val outcome = textPut.fold(e => WriteOutcome.Rejected(Vector(e)), asOutcome)
            textReport = textReport.record(outcome, d.vectorKey)
            outcome match
              case WriteOutcome.Written | WriteOutcome.Unchanged =>
                SemanticDocumentContract.vectorMetadata(d, spec.ragBucket, runId) match
                  case Right(m) =>
                    records += VectorRecord(d.vectorKey, IArray.genericWrapArray(v).toVector, m)
                  case Left(es) =>
                    ok = false
                    vectorReport = vectorReport.record(
                      WriteOutcome.Rejected(es.map(_.message)),
                      d.vectorKey
                    )
              case _ => ok = false
        }
        if ok then
          records.toVector.grouped(vectorBatchSize).foreach { group =>
            if ok then
              val r = vectors.putVectors(index, group)
              vectorReport = vectorReport ++ r
              if r.written + r.unchanged != group.size then ok = false
          }
        ok

      def send(tally: Tally, docs: Vector[SemanticDocument]): Unit =
        val index = tally.index
        val texts = docs.map(_.renderedText)
        val estimateTokens = docs.map(conservative).sum
        var attempt = 1
        var finished = false
        while !finished && !stop do
          if ledger.cumulativeTokens + estimateTokens > spec.capTokens then
            stopWith(
              EmbeddingRunStatus.STOPPED_AT_CAP,
              s"stopped before a request of about $estimateTokens tokens: the run has used " +
                s"${ledger.cumulativeTokens} of its ${spec.capTokens}-token cap (resumable)"
            )
          else
            throttle.acquire(estimateTokens)
            val response =
              try embedder.embed(texts, EmbeddingInputType.DOCUMENT)
              catch
                case NonFatal(e) =>
                  Left(EmbeddingFailure.Permanent(s"embedder threw ${e.getClass.getSimpleName}"))
            val checkedResponse =
              response.flatMap(b => Embedder.checkBatch(texts.size, config.dimension, b))
            val at = Instant.ofEpochMilli(clock.nowMs())
            def ledgerLine(outcome: EmbeddingRequestOutcome, tokens: Long): Boolean =
              ledger.append(
                at,
                EmbeddingInputType.DOCUMENT,
                Some(index),
                docs.size,
                attempt,
                outcome,
                tokens
              ) match
                case Right(_) => true
                case Left(e)  =>
                  failedNow(index) += docs.size
                  stopWith(EmbeddingRunStatus.STOPPED_ON_FAILURE, e)
                  false
            checkedResponse match
              case Right(batch) =>
                throttle.settle(batch.totalTokens)
                finished = true
                if ledgerLine(EmbeddingRequestOutcome.SUCCEEDED, batch.totalTokens) then
                  if writeOutputs(index, docs, batch) then embeddedNow(index) += docs.size
                  else
                    failedNow(index) += docs.size
                    stopWith(
                      EmbeddingRunStatus.STOPPED_ON_FAILURE,
                      s"writing the texts or vectors of a request on $index failed"
                    )
                  if !stop && ledger.cumulativeTokens >= spec.capTokens then
                    capPassed = ledger.cumulativeTokens > spec.capTokens
                    stopWith(
                      EmbeddingRunStatus.STOPPED_AT_CAP,
                      s"the usage-reported tokens reached ${ledger.cumulativeTokens} of the " +
                        s"${spec.capTokens}-token cap"
                    )
              case Left(EmbeddingFailure.Transient(reason, retryAfter)) =>
                throttle.settle(0L)
                if ledgerLine(EmbeddingRequestOutcome.TRANSIENT_FAILURE, 0L) then
                  if attempt >= config.retry.maxAttempts then
                    finished = true
                    failedNow(index) += docs.size
                    stopWith(
                      EmbeddingRunStatus.STOPPED_ON_FAILURE,
                      s"transient failure after $attempt attempts on $index: $reason"
                    )
                  else
                    val hint = retryAfter.map(math.min(_, config.retry.maxBackoffMs)).getOrElse(0L)
                    clock.sleep(math.max(retrier.delayMs(attempt), hint))
                    attempt += 1
                else finished = true
              case Left(EmbeddingFailure.Permanent(reason)) =>
                throttle.settle(0L)
                finished = true
                if ledgerLine(EmbeddingRequestOutcome.PERMANENT_FAILURE, 0L) then
                  failedNow(index) += docs.size
                  stopWith(
                    EmbeddingRunStatus.STOPPED_ON_FAILURE,
                    s"permanent failure on $index: $reason"
                  )

      val pendingBuf = mutable.HashMap.empty[String, (ArrayBuffer[SemanticDocument], Long)]
      def onPending(tally: Tally, d: SemanticDocument): Boolean =
        val c = conservative(d)
        val (buf, tokens) = pendingBuf.getOrElse(tally.index, (ArrayBuffer.empty, 0L))
        val (b2, t2) =
          if buf.nonEmpty &&
            (buf.size + 1 > config.maxInputsPerRequest || tokens + c > config.maxTokensPerRequest)
          then
            send(tally, buf.toVector)
            (ArrayBuffer.empty[SemanticDocument], 0L)
          else (buf, tokens)
        b2 += d
        pendingBuf(tally.index) = (b2, t2 + c)
        !stop

      val second = traverse(spec, runId, source, onPending)
      second match
        case Left(e) =>
          stopWith(EmbeddingRunStatus.STOPPED_ON_FAILURE, e.message)
        case Right(c) if c.errorCount > 0 =>
          stopWith(
            EmbeddingRunStatus.STOPPED_ON_FAILURE,
            "the documents changed between the check pass and the write pass"
          )
        case Right(c) =>
          // Remaining partial requests, in configured index order.
          c.tallies.foreach { t =>
            pendingBuf.get(t.index).foreach { (buf, _) =>
              if buf.nonEmpty && !stop then send(t, buf.toVector)
            }
          }

      // ---- manifest and RunLedger rows ----
      val ended = Instant.ofEpochMilli(math.max(clock.nowMs(), started.toEpochMilli))
      val lines = ledger.lines
      val totals = EmbeddingRecords.totals(lines)
      val nowLines = lines.drop(linesBefore)
      val nowTotals = EmbeddingRecords.totals(nowLines)
      val used = checked.tallies.filter(_.documents > 0)
      val estimatedTokens = used.map(_.conservativeTokens).sum
      val attemptNo = nextAttempt(layout)
      val manifest = EmbeddingRunManifest(
        SchemaVersions.EmbeddingRunManifest,
        runId,
        spec.graphRunId,
        spec.factFilesManifestSha256,
        spec.templateVersion,
        config.provider,
        config.model,
        config.dimension,
        config.dtype,
        modelVersion,
        used.map(t =>
          IndexInputCount(
            t.index,
            t.documentType,
            t.documents,
            t.existingOther,
            t.existingSame + embeddedNow(t.index),
            failedNow(t.index)
          )
        ),
        totals.requests,
        totals.tokens,
        totals.retries,
        totals.failures,
        spec.capTokens,
        config.freeAllowanceTokens,
        config.pricePerMillionTokensUsd,
        estimatedTokens,
        EmbeddingCost.dollars(
          estimatedTokens,
          config.freeAllowanceTokens,
          config.pricePerMillionTokensUsd
        ),
        EmbeddingCost.dollars(
          totals.tokens,
          config.freeAllowanceTokens,
          config.pricePerMillionTokensUsd
        ),
        previous.headOption.map(_.startedAt).getOrElse(started.toString),
        ended.toString,
        status,
        layout.outputRoots
      )
      val agreement = EmbeddingRecords.manifestAgreesWithLedger(manifest, lines)
      val encoded =
        if agreement.nonEmpty then Left(agreement.map(_.message).mkString("; "))
        else Wire.encode(manifest).left.map(_.map(_.message).mkString("; "))
      if capPassed then
        problems += "the usage-reported tokens passed the cap (the estimate was too low)"
      val attemptDir = layout.attemptDir(attemptNo)
      val written: Either[String, (Path, String, Path, Vector[RunLedgerItem])] =
        encoded.flatMap { json =>
          try
            Files.createDirectories(layout.manifestsDir)
            Files.createDirectory(attemptDir)
            val mPath = attemptDir.resolve(ManifestFileName)
            val bytes = (json + "\n").getBytes(StandardCharsets.UTF_8)
            Files.write(mPath, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            val sha = Digests.sha256Hex(bytes)
            val rows = ledgerRows(
              runId,
              attemptNo,
              status,
              mPath,
              sha,
              ended,
              nowTotals,
              embeddedNow.values.sum,
              failedNow.values.sum,
              textReport,
              vectorReport,
              objects.retries
            )
            val rowErrors = rows.flatMap(RunLedgerItem.validate).map(_.message)
            if rowErrors.nonEmpty then Left("RunLedger rows invalid: " + rowErrors.mkString("; "))
            else
              val rlPath = attemptDir.resolve(RunLedgerFileName)
              Files.writeString(
                rlPath,
                rows.map(r => ujson.write(runLedgerJson(r))).mkString("", "\n", "\n"),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
              )
              Right((mPath, sha, rlPath, rows))
          catch
            case NonFatal(e) =>
              Left(s"writing $attemptDir failed: ${e.getClass.getSimpleName}")
        }
      written.left.foreach(e => problems += s"manifest not written: $e")
      EmbeddingRunResult(
        runId,
        attemptNo,
        status,
        written.toOption.map(_ => manifest),
        written.toOption.map(_._1),
        written.toOption.map(_._2),
        written.toOption.map(_._3),
        written.toOption.map(_._4).getOrElse(Vector.empty),
        nowTotals.requests,
        nowTotals.tokens,
        nowTotals.retries,
        nowTotals.failures,
        embeddedNow.values.sum,
        failedNow.values.sum,
        textReport,
        vectorReport,
        throttle.waitedMs,
        problems.toVector
      )
    }

  private def ledgerRows(
      runId: String,
      attempt: Int,
      status: EmbeddingRunStatus,
      manifestPath: Path,
      manifestSha: String,
      at: Instant,
      now: LedgerTotals,
      embedded: Long,
      failed: Long,
      texts: WriteReport,
      vecs: WriteReport,
      objectRetries: Long
  ): Vector[RunLedgerItem] =
    def loadStatus(r: WriteReport) =
      if r.failureCount == 0 then LedgerStatus.SUCCEEDED else LedgerStatus.FAILED
    val stepStatus = status match
      case EmbeddingRunStatus.COMPLETED          => LedgerStatus.SUCCEEDED
      case EmbeddingRunStatus.STOPPED_AT_CAP     => LedgerStatus.STARTED
      case EmbeddingRunStatus.STOPPED_ON_FAILURE => LedgerStatus.FAILED
    val manifestRef = ujson.Obj(
      "embeddingRunManifest" -> manifestPath.toString,
      "sha256" -> manifestSha,
      "attempt" -> attempt,
      "status" -> status.toString
    )
    val step = RunLedgerItem(
      runId,
      LedgerEntryKey.Step(1),
      stepStatus,
      ujson.write(
        ujson.Obj.from(
          manifestRef.value ++ Seq(
            "step" -> ujson.Str("embed"),
            "requests" -> ujson.Num(now.requests.toDouble),
            "tokens" -> ujson.Num(now.tokens.toDouble),
            "failedRequests" -> ujson.Num(now.failures.toDouble)
          )
        )
      ),
      Some(embedded),
      now.retries,
      failed,
      at.toString
    )
    val textRow = RunLedgerItem(
      runId,
      LedgerEntryKey.Load(LoadTarget.S3),
      loadStatus(texts),
      ujson.write(texts.toJson),
      Some(texts.written + texts.unchanged),
      objectRetries,
      texts.failureCount,
      at.toString
    )
    val vectorRow = RunLedgerItem(
      runId,
      LedgerEntryKey.Load(LoadTarget.S3_VECTORS),
      loadStatus(vecs),
      ujson.write(vecs.toJson),
      Some(vecs.written + vecs.unchanged),
      vecs.retries,
      vecs.failureCount,
      at.toString
    )
    val manifestRow = Option.when(status == EmbeddingRunStatus.COMPLETED)(
      RunLedgerItem(
        runId,
        LedgerEntryKey.Manifest,
        LedgerStatus.RECORDED,
        ujson.write(manifestRef),
        None,
        0,
        0,
        at.toString
      )
    )
    manifestRow.toVector ++ Vector(step, textRow, vectorRow)

object EmbeddingBatchRunner:
  val ManifestFileName: String = "embedding-run-manifest.json"
  val RunLedgerFileName: String = "run-ledger.jsonl"
  val MaxErrorSamples: Int = 20
  private val AttemptForm = "attempt=([0-9]{3})".r
  private val BucketForm = "[a-z0-9][a-z0-9.\\-]{1,61}[a-z0-9]".r

  /** A runner with the system clock and thread-local jitter. */
  def system(
      config: EmbeddingConfig,
      indexNames: VectorIndexNames,
      objects: ObjectStore,
      vectors: VectorStore,
      vectorBatchSize: Int
  ): EmbeddingBatchRunner =
    EmbeddingBatchRunner(
      config,
      indexNames,
      objects,
      vectors,
      vectorBatchSize,
      RunnerClock.system,
      () => ThreadLocalRandom.current().nextDouble()
    )

  /** A RunLedger row as one local JSON object (the dynamodb-items-v1 attribute names). */
  def runLedgerJson(r: RunLedgerItem): ujson.Obj = ujson.Obj(
    "runId" -> r.runId,
    "entryKey" -> r.entryKey.render,
    "status" -> r.status.toString,
    "detailJson" -> r.detailJson,
    "itemCount" -> r.itemCount.fold[ujson.Value](ujson.Null)(c => ujson.Num(c.toDouble)),
    "retryCount" -> r.retryCount.toDouble,
    "failureCount" -> r.failureCount.toDouble,
    "recordedAt" -> r.recordedAt
  )
