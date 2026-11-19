package scholarchain.core.embedding

import java.time.Instant

import scala.util.Try

import upickle.default.ReadWriter

import scholarchain.core.config.{EmbeddingConfig, EmbeddingDtype, EmbeddingProvider}
import scholarchain.core.ids.IdFormats
import scholarchain.core.storage.{VectorDocumentType, VectorMetadataContract}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** How an embedding run ended. */
enum EmbeddingRunStatus derives ReadWriter:
  /** Every document is embedded (in this or an earlier invocation of the same run). */
  case COMPLETED

  /** The next request could have passed the token cap: the run stopped cleanly and can resume. */
  case STOPPED_AT_CAP

  /** A permanent failure, or a transient failure after the last retry, stopped the run. */
  case STOPPED_ON_FAILURE

/** Outcome of one API request (one ledger line). */
enum EmbeddingRequestOutcome derives ReadWriter:
  case SUCCEEDED, TRANSIENT_FAILURE, PERMANENT_FAILURE

/** Documents of one index in an embedding run.
  *
  * @param documents
  *   semantic documents of the index given to the run.
  * @param alreadyEmbedded
  *   skipped because their vector key already existed (resume).
  * @param embedded
  *   embedded and written by this run (all invocations).
  * @param failed
  *   given up on after a permanent failure or the last retry.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class IndexInputCount(
    index: String,
    documentType: VectorDocumentType,
    documents: Long,
    alreadyEmbedded: Long,
    embedded: Long,
    failed: Long
) derives ReadWriter

/** Local output locations of an embedding run (paths as written, relative to the working directory
  * or absolute).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class EmbeddingOutputRoots(
    objectStoreRoot: String,
    vectorStoreRoot: String,
    spendLedgerPath: String
) derives ReadWriter

/** Manifest of one embedding run (embedding-run-manifest-v1). An operational record without
  * provenance, like the graph run manifest: it is the provenance root of the vectors it wrote
  * (their metadata `runId` is `embeddingRunId`). Totals cover the whole spend ledger of the run,
  * across resumed invocations; `startedAt` is the start of the first invocation.
  *
  * @param embeddingRunId
  *   `EmbeddingRunId.of(graphRunId, factFilesManifestSha256, templateVersion,
  *   embeddingModelVersion)`.
  * @param embeddingModelVersion
  *   `EmbeddingConfig.modelVersion(provider, model, dimension, dtype)`.
  * @param requests
  *   API requests made (every attempt, successful or not) = spend-ledger lines.
  * @param totalTokens
  *   sum of the provider-reported `usage.total_tokens`; at most `tokenCap`.
  * @param retries
  *   requests that retried an earlier failed request.
  * @param failures
  *   requests that failed (transient or permanent).
  * @param estimatedTokens
  *   the conservative pre-run estimate (characters / conservative characters per token) of the
  *   documents not already embedded.
  * @param estimatedDollars
  *   `EmbeddingCost.dollars(estimatedTokens, ...)`.
  * @param actualDollars
  *   `EmbeddingCost.dollars(totalTokens, ...)`, from usage-reported tokens.
  * @param startedAt
  *   ISO-8601 instant (UTC); a measurement, never an input of any ID.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class EmbeddingRunManifest(
    schemaVersion: String,
    embeddingRunId: String,
    graphRunId: String,
    factFilesManifestSha256: String,
    templateVersion: String,
    provider: EmbeddingProvider,
    model: String,
    dimension: Int,
    dtype: EmbeddingDtype,
    embeddingModelVersion: String,
    inputCounts: Vector[IndexInputCount],
    requests: Long,
    totalTokens: Long,
    retries: Long,
    failures: Long,
    tokenCap: Long,
    freeAllowanceTokens: Long,
    pricePerMillionTokensUsd: Double,
    estimatedTokens: Long,
    estimatedDollars: Double,
    actualDollars: Double,
    startedAt: String,
    endedAt: String,
    status: EmbeddingRunStatus,
    outputRoots: EmbeddingOutputRoots
) derives ReadWriter

object EmbeddingRunManifest:
  given WireContract[EmbeddingRunManifest] = WireContract(
    "EmbeddingRunManifest",
    SchemaVersions.EmbeddingRunManifest,
    false,
    EmbeddingRecords.validateManifest
  )

/** One API request in the spend ledger (spend-ledger-v1, one JSON object per line). It holds
  * counts, tokens, and money only: never a text, a key, or a header.
  *
  * @param sequence
  *   1-based, consecutive within the run's ledger (across resumed invocations).
  * @param time
  *   ISO-8601 instant (UTC) of the response or failure.
  * @param index
  *   the index of the documents; None for query embeddings.
  * @param documents
  *   texts in the request.
  * @param attempt
  *   1 for a first attempt, n for the (n-1)th retry of the same texts.
  * @param tokens
  *   provider-reported `usage.total_tokens`; 0 for a failed request.
  * @param cumulativeTokens
  *   sum of `tokens` over lines 1..sequence.
  * @param cumulativeEstimatedDollars
  *   `EmbeddingCost.dollars(cumulativeTokens, freeAllowance, price)`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class SpendLedgerLine(
    schemaVersion: String,
    embeddingRunId: String,
    sequence: Long,
    time: String,
    inputType: EmbeddingInputType,
    index: Option[String],
    documents: Int,
    attempt: Int,
    outcome: EmbeddingRequestOutcome,
    tokens: Long,
    cumulativeTokens: Long,
    cumulativeEstimatedDollars: Double
) derives ReadWriter

object SpendLedgerLine:
  given WireContract[SpendLedgerLine] =
    WireContract(
      "SpendLedgerLine",
      SchemaVersions.SpendLedger,
      false,
      EmbeddingRecords.validateLine
    )

/** Totals of a spend ledger. */
final case class LedgerTotals(requests: Long, tokens: Long, retries: Long, failures: Long)

/** Validators and consistency checks of the embedding run manifest and the spend ledger. */
object EmbeddingRecords:
  /** Dollar amounts are compared with this absolute tolerance (floating-point sums). */
  val DollarTolerance: Double = 1e-9

  private def instant(s: String): Option[Instant] =
    Option(s).flatMap(v => Try(Instant.parse(v)).toOption)

  private def money(c: Checks, field: String, v: Double): Unit =
    c.require(!v.isNaN && !v.isInfinite && v >= 0.0, field, "must be a finite amount >= 0")

  private def close(a: Double, b: Double): Boolean = math.abs(a - b) <= DollarTolerance

  def validateManifest(m: EmbeddingRunManifest): Vector[ValidationError] =
    val c = Checks("EmbeddingRunManifest")
    c.schema(m.schemaVersion, SchemaVersions.EmbeddingRunManifest)
    c.matches("embeddingRunId", m.embeddingRunId, "run ID", IdFormats.RunIdForm)
    c.matches("graphRunId", m.graphRunId, "run ID", IdFormats.RunIdForm)
    c.matches(
      "factFilesManifestSha256",
      m.factFilesManifestSha256,
      "SHA-256 (64 lower-case hex)",
      IdFormats.Sha256Hex
    )
    c.matches("templateVersion", m.templateVersion, "version", IdFormats.IdentityVersion.r)
    if m.provider == null then c.add(BlankField("provider"))
    if m.dtype == null then c.add(BlankField("dtype"))
    c.nonBlank("model", m.model)
    c.require(
      m.dimension >= VectorMetadataContract.MinDimension &&
        m.dimension <= VectorMetadataContract.MaxDimension,
      "dimension",
      s"must be in [${VectorMetadataContract.MinDimension}, ${VectorMetadataContract.MaxDimension}]"
    )
    if m.provider != null && m.dtype != null && m.model != null then
      c.require(
        m.embeddingModelVersion ==
          EmbeddingConfig.modelVersion(m.provider, m.model, m.dimension, m.dtype),
        "embeddingModelVersion",
        "must be <provider prefix><model>/<dimension>/<dtype>"
      )
    (m.embeddingRunId, m.graphRunId, m.factFilesManifestSha256, m.templateVersion) match
      case (id, g, f, t) if id != null =>
        scholarchain.core.ids.EmbeddingRunId.of(g, f, t, m.embeddingModelVersion) match
          case Right(expected) if expected != id =>
            c.add(StableIdMismatch("embeddingRunId", id, expected))
          case _ => ()
      case _ => ()
    if m.inputCounts == null then c.add(BlankField("inputCounts"))
    else
      c.require(m.inputCounts.nonEmpty, "inputCounts", "must list at least one index")
      m.inputCounts.zipWithIndex.foreach { (n, i) =>
        val f = s"inputCounts[$i]"
        if n == null then c.add(BlankField(f))
        else
          c.matches(
            s"$f.index",
            n.index,
            "S3 Vectors index name",
            VectorMetadataContract.IndexNameForm
          )
          if n.documentType == null then c.add(BlankField(s"$f.documentType"))
          c.require(
            n.documents >= 0 && n.alreadyEmbedded >= 0 && n.embedded >= 0 && n.failed >= 0,
            f,
            "counts must be >= 0"
          )
          c.require(
            n.alreadyEmbedded + n.embedded + n.failed <= n.documents,
            f,
            "alreadyEmbedded + embedded + failed must be at most documents"
          )
          if m.status == EmbeddingRunStatus.COMPLETED then
            c.require(
              n.failed == 0 && n.alreadyEmbedded + n.embedded == n.documents,
              f,
              "a COMPLETED run has every document embedded and none failed"
            )
      }
      val present = m.inputCounts.filter(_ != null)
      c.require(
        present.map(_.index).distinct.size == present.size &&
          present.map(_.documentType).distinct.size == present.size,
        "inputCounts",
        "indexes and document types must be distinct"
      )
    c.require(
      m.requests >= 0 && m.totalTokens >= 0 && m.retries >= 0 && m.failures >= 0,
      "requests",
      "requests, totalTokens, retries, and failures must be >= 0"
    )
    c.require(m.failures <= m.requests, "failures", "must be at most requests")
    c.require(m.retries <= m.requests, "retries", "must be at most requests")
    c.require(m.tokenCap >= 1, "tokenCap", "must be >= 1")
    c.require(m.totalTokens <= m.tokenCap, "totalTokens", "must not exceed tokenCap")
    c.require(m.freeAllowanceTokens >= 0, "freeAllowanceTokens", "must be >= 0")
    c.require(m.estimatedTokens >= 0, "estimatedTokens", "must be >= 0")
    money(c, "pricePerMillionTokensUsd", m.pricePerMillionTokensUsd)
    money(c, "estimatedDollars", m.estimatedDollars)
    money(c, "actualDollars", m.actualDollars)
    c.require(
      close(
        m.actualDollars,
        EmbeddingCost.dollars(m.totalTokens, m.freeAllowanceTokens, m.pricePerMillionTokensUsd)
      ),
      "actualDollars",
      "must equal the cost of totalTokens beyond the free allowance"
    )
    c.require(
      close(
        m.estimatedDollars,
        EmbeddingCost.dollars(m.estimatedTokens, m.freeAllowanceTokens, m.pricePerMillionTokensUsd)
      ),
      "estimatedDollars",
      "must equal the cost of estimatedTokens beyond the free allowance"
    )
    (instant(m.startedAt), instant(m.endedAt)) match
      case (Some(s), Some(e)) =>
        c.require(!e.isBefore(s), "endedAt", "must not be before startedAt")
      case (s, e) =>
        if s.isEmpty then c.add(InvalidField("startedAt", "must be an ISO-8601 instant"))
        if e.isEmpty then c.add(InvalidField("endedAt", "must be an ISO-8601 instant"))
    if m.status == null then c.add(BlankField("status"))
    if m.outputRoots == null then c.add(BlankField("outputRoots"))
    else
      c.nonBlank("outputRoots.objectStoreRoot", m.outputRoots.objectStoreRoot)
      c.nonBlank("outputRoots.vectorStoreRoot", m.outputRoots.vectorStoreRoot)
      c.nonBlank("outputRoots.spendLedgerPath", m.outputRoots.spendLedgerPath)
    c.result

  def validateLine(l: SpendLedgerLine): Vector[ValidationError] =
    val c = Checks("SpendLedgerLine")
    c.schema(l.schemaVersion, SchemaVersions.SpendLedger)
    c.matches("embeddingRunId", l.embeddingRunId, "run ID", IdFormats.RunIdForm)
    c.require(l.sequence >= 1, "sequence", "must be >= 1")
    if instant(l.time).isEmpty then c.add(InvalidField("time", "must be an ISO-8601 instant"))
    if l.inputType == null then c.add(BlankField("inputType"))
    if l.index == null then c.add(BlankField("index"))
    else
      l.index.foreach(
        c.matches("index", _, "S3 Vectors index name", VectorMetadataContract.IndexNameForm)
      )
      c.require(
        l.inputType != EmbeddingInputType.DOCUMENT || l.index.isDefined,
        "index",
        "required for document embeddings"
      )
    c.require(l.documents >= 1, "documents", "must be >= 1")
    c.require(l.attempt >= 1, "attempt", "must be >= 1")
    if l.outcome == null then c.add(BlankField("outcome"))
    c.require(l.tokens >= 0, "tokens", "must be >= 0")
    c.require(
      l.outcome == EmbeddingRequestOutcome.SUCCEEDED || l.tokens == 0,
      "tokens",
      "must be 0 for a failed request"
    )
    c.require(l.cumulativeTokens >= l.tokens, "cumulativeTokens", "must be at least tokens")
    money(c, "cumulativeEstimatedDollars", l.cumulativeEstimatedDollars)
    c.result

  /** Checks a whole ledger: every line valid, one run ID, sequence 1..n, running token sums,
    * cumulative dollars from the cost rule, and non-decreasing times.
    */
  def validateLedger(
      lines: Vector[SpendLedgerLine],
      freeAllowanceTokens: Long,
      pricePerMillionTokensUsd: Double
  ): Vector[ValidationError] =
    val perLine = lines.zipWithIndex.flatMap((l, i) =>
      validateLine(l).map(e => InvalidField(s"lines[$i]", e.message))
    )
    if perLine.nonEmpty then perLine
    else
      val c = Checks("SpendLedger")
      c.require(
        lines.map(_.embeddingRunId).distinct.size <= 1,
        "embeddingRunId",
        "must be the same on every line"
      )
      var running = 0L
      lines.zipWithIndex.foreach { (l, i) =>
        running += l.tokens
        c.require(l.sequence == i + 1L, s"lines[$i].sequence", s"must be ${i + 1}")
        c.require(
          l.cumulativeTokens == running,
          s"lines[$i].cumulativeTokens",
          "must be the running sum of tokens"
        )
        c.require(
          close(
            l.cumulativeEstimatedDollars,
            EmbeddingCost.dollars(l.cumulativeTokens, freeAllowanceTokens, pricePerMillionTokensUsd)
          ),
          s"lines[$i].cumulativeEstimatedDollars",
          "must equal the cost of cumulativeTokens beyond the free allowance"
        )
      }
      lines.map(l => Instant.parse(l.time)).sliding(2).zipWithIndex.foreach {
        case (Seq(a, b), i) =>
          c.require(!b.isBefore(a), s"lines[${i + 1}].time", "must not be before the previous line")
        case _ => ()
      }
      c.result

  def totals(lines: Vector[SpendLedgerLine]): LedgerTotals =
    LedgerTotals(
      requests = lines.size.toLong,
      tokens = lines.map(_.tokens).sum,
      retries = lines.count(_.attempt > 1).toLong,
      failures = lines.count(_.outcome != EmbeddingRequestOutcome.SUCCEEDED).toLong
    )

  /** The manifest totals equal the ledger totals, and every line belongs to the manifest's run. */
  def manifestAgreesWithLedger(
      m: EmbeddingRunManifest,
      lines: Vector[SpendLedgerLine]
  ): Vector[ValidationError] =
    val t = totals(lines)
    val c = Checks("EmbeddingRunManifest")
    c.require(
      lines.forall(_.embeddingRunId == m.embeddingRunId),
      "embeddingRunId",
      "every ledger line must belong to the manifest's run"
    )
    c.require(m.requests == t.requests, "requests", s"must equal the ledger's ${t.requests} lines")
    c.require(m.totalTokens == t.tokens, "totalTokens", "must equal the ledger's token sum")
    c.require(m.retries == t.retries, "retries", "must equal the ledger's retried requests")
    c.require(m.failures == t.failures, "failures", "must equal the ledger's failed requests")
    c.result
