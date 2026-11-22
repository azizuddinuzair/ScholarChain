package scholarchain.rag.runtime.llm

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.Instant

import scala.collection.mutable.ArrayBuffer
import scala.util.Using
import scala.util.control.NonFatal

import scholarchain.core.config.{LlmPrices, LlmProvider}
import scholarchain.core.runtime.{LlmCallStatus, LlmFailureDetail, LlmOperation, LlmSpendLedgerLine}
import scholarchain.core.wire.{SchemaVersions, Wire}

/** The append-only LLM spend ledger of one run (llm-spend-ledger-v3, one JSON object per line).
  * Counts, tokens, money, the redacted failure detail of a TRANSIENT_FAILURE or PERMANENT_FAILURE
  * line, the provider's stop reason of a sent request, and the redacted parser rejection reason of
  * a MALFORMED_OUTPUT line only: never a prompt, a response text, a key, or a header.
  *
  * Every line is validated before it is written and flushed to disk at once. Cost comes from the
  * configured prices and the provider-reported usage tokens. Times never go backwards. Existing
  * lines are checked as a whole ledger when the file is opened, so a resumed ledger keeps its
  * running sums (the run caps are enforced over the whole ledger).
  */
final class LlmSpendLedger private (
    val path: Path,
    val ledgerRunId: String,
    prices: LlmPrices,
    initial: Vector[LlmSpendLedgerLine]
):
  private val buffer = ArrayBuffer.from(initial)

  def lines: Vector[LlmSpendLedgerLine] = synchronized(buffer.toVector)

  /** MESSAGES requests actually sent (what the call cap counts). */
  def cumulativeCalls: Long = synchronized(buffer.lastOption.map(_.cumulativeCalls).getOrElse(0L))

  def cumulativeCostUsd: Double =
    synchronized(buffer.lastOption.map(_.cumulativeCostUsd).getOrElse(0.0))

  /** MESSAGES requests sent for one query. */
  def callsFor(queryId: String): Long = synchronized(
    buffer.count(l => l.queryId.contains(queryId) && LlmSpendLedgerLine.sent(l)).toLong
  )

  def append(
      time: Instant,
      provider: LlmProvider,
      model: String,
      operation: LlmOperation,
      stage: String,
      queryId: Option[String],
      inputTokens: Long,
      outputTokens: Long,
      status: LlmCallStatus,
      failure: Option[LlmFailureDetail],
      stopReason: Option[String],
      rejectionReason: Option[String]
  ): Either[String, LlmSpendLedgerLine] = synchronized {
    val last = buffer.lastOption.map(l => Instant.parse(l.time))
    val at = last.filter(_.isAfter(time)).getOrElse(time)
    val sentNow = operation == LlmOperation.MESSAGES && status != LlmCallStatus.REFUSED_BY_CAP
    val cost =
      if operation == LlmOperation.MESSAGES && status != LlmCallStatus.REFUSED_BY_CAP then
        prices.dollars(inputTokens, outputTokens)
      else 0.0
    // The redacted message is checked once more: a key-shaped message is stored as None.
    val safeFailure =
      failure.map(f => f.copy(message = f.message.filterNot(LlmFailureDetail.looksSecret)))
    // Repair 05: the stop reason only on a sent MESSAGES request, in its form; the rejection
    // reason only on a MALFORMED_OUTPUT line, redacted once more (always a valid reason).
    val safeStop = HttpSafety.stopReason(stopReason).filter(_ => sentNow)
    val safeRejection = rejectionReason
      .filter(_ => status == LlmCallStatus.MALFORMED_OUTPUT)
      .map(r => HttpSafety.rejectionReason(r, Nil))
    val line = new LlmSpendLedgerLine(
      SchemaVersions.LlmSpendLedger,
      ledgerRunId,
      buffer.size.toLong + 1L,
      at.toString,
      provider,
      model,
      operation,
      stage,
      queryId,
      inputTokens,
      outputTokens,
      prices.tierFor(inputTokens),
      cost,
      cumulativeCalls + (if sentNow then 1L else 0L),
      cumulativeCostUsd + cost,
      status,
      safeFailure,
      safeStop,
      safeRejection
    )
    Wire.encode(line) match
      case Left(es)    => Left("LLM ledger line is invalid: " + es.map(_.message).mkString("; "))
      case Right(json) =>
        try
          Option(path.getParent).foreach(Files.createDirectories(_))
          Using.resource(
            FileChannel.open(
              path,
              StandardOpenOption.CREATE,
              StandardOpenOption.WRITE,
              StandardOpenOption.APPEND
            )
          ) { ch =>
            val buf = ByteBuffer.wrap((json + "\n").getBytes(StandardCharsets.UTF_8))
            while buf.hasRemaining do ch.write(buf)
            ch.force(false)
          }
          buffer += line
          Right(line)
        catch case NonFatal(e) => Left(s"LLM ledger write failed: ${e.getClass.getSimpleName}")
  }

object LlmSpendLedger:
  /** Reads a ledger file; an absent file is empty. An incomplete last line is refused. */
  def read(path: Path): Either[String, Vector[LlmSpendLedgerLine]] =
    if !Files.exists(path) then Right(Vector.empty)
    else
      val text = Files.readString(path, StandardCharsets.UTF_8)
      if text.nonEmpty && !text.endsWith("\n") then
        Left(s"$path ends with an incomplete line; inspect it before resuming")
      else
        text
          .split("\n", -1)
          .toVector
          .dropRight(1)
          .zipWithIndex
          .foldLeft[Either[String, Vector[LlmSpendLedgerLine]]](Right(Vector.empty)) {
            case (acc, (l, i)) =>
              acc.flatMap(xs =>
                Wire
                  .decode[LlmSpendLedgerLine](l)
                  .left
                  .map(es => s"$path line ${i + 1}: ${es.map(_.message).mkString("; ")}")
                  .map(xs :+ _)
              )
          }

  /** Opens the ledger of `ledgerRunId` at `path` for appending; existing lines must form one
    * consistent ledger of the same run under the configured prices.
    */
  def open(path: Path, ledgerRunId: String, prices: LlmPrices): Either[String, LlmSpendLedger] =
    read(path).flatMap { lines =>
      val errors = LlmSpendLedgerLine.validateLedger(lines, prices)
      if errors.nonEmpty then Left(s"$path: " + errors.map(_.message).mkString("; "))
      else if lines.exists(_.ledgerRunId != ledgerRunId) then
        Left(s"$path belongs to another ledger run")
      else Right(LlmSpendLedger(path, ledgerRunId, prices, lines))
    }
