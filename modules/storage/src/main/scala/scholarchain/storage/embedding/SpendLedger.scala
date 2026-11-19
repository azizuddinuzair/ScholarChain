package scholarchain.storage.embedding

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.Instant

import scala.collection.mutable.ArrayBuffer
import scala.util.Using
import scala.util.control.NonFatal

import scholarchain.core.embedding.{
  EmbeddingCost,
  EmbeddingInputType,
  EmbeddingRecords,
  EmbeddingRequestOutcome,
  SpendLedgerLine
}
import scholarchain.core.wire.{SchemaVersions, Wire}

/** The append-only spend ledger of one embedding run (spend-ledger-v1, one JSON object per line):
  * one line per API request attempt, successful or not, written as soon as the request returns. It
  * holds counts, tokens, and money only: never a text, a key, or a header.
  *
  * Lines are never rewritten or removed. Times never go backwards (a clock step back records the
  * previous line's time). Every line is validated before it is written.
  */
final class SpendLedger private (
    val path: Path,
    val embeddingRunId: String,
    freeAllowanceTokens: Long,
    pricePerMillionTokensUsd: Double,
    initial: Vector[SpendLedgerLine]
):
  private val buffer = ArrayBuffer.from(initial)

  def lines: Vector[SpendLedgerLine] = synchronized(buffer.toVector)

  /** Sum of usage-reported tokens over every line (all invocations of the run). */
  def cumulativeTokens: Long = synchronized(buffer.lastOption.map(_.cumulativeTokens).getOrElse(0L))

  /** Appends one validated line and flushes it to disk. */
  def append(
      time: Instant,
      inputType: EmbeddingInputType,
      index: Option[String],
      documents: Int,
      attempt: Int,
      outcome: EmbeddingRequestOutcome,
      tokens: Long
  ): Either[String, SpendLedgerLine] = synchronized {
    val last = buffer.lastOption.map(l => Instant.parse(l.time))
    val at = last.filter(_.isAfter(time)).getOrElse(time)
    val cumulative = cumulativeTokens + tokens
    val line = SpendLedgerLine(
      SchemaVersions.SpendLedger,
      embeddingRunId,
      buffer.size.toLong + 1L,
      at.toString,
      inputType,
      index,
      documents,
      attempt,
      outcome,
      tokens,
      cumulative,
      EmbeddingCost.dollars(cumulative, freeAllowanceTokens, pricePerMillionTokensUsd)
    )
    Wire.encode(line) match
      case Left(es)    => Left("spend-ledger line is invalid: " + es.map(_.message).mkString("; "))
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
        catch case NonFatal(e) => Left(s"spend ledger write failed: ${e.getClass.getSimpleName}")
  }

object SpendLedger:
  /** Reads a ledger file; an absent file is an empty ledger. A last line without its newline (an
    * interrupted write) is refused: the ledger is an audit record and a human must look at it.
    */
  def read(path: Path): Either[String, Vector[SpendLedgerLine]] =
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
          .foldLeft[Either[String, Vector[SpendLedgerLine]]](Right(Vector.empty)) {
            case (acc, (l, i)) =>
              acc.flatMap(xs =>
                Wire
                  .decode[SpendLedgerLine](l)
                  .left
                  .map(es => s"$path line ${i + 1}: ${es.map(_.message).mkString("; ")}")
                  .map(xs :+ _)
              )
          }

  /** Opens the ledger of `embeddingRunId` at `path` for appending: every existing line must be
    * valid, belong to this run, and form a consistent ledger (sequence, running sums, cost rule).
    */
  def open(
      path: Path,
      embeddingRunId: String,
      freeAllowanceTokens: Long,
      pricePerMillionTokensUsd: Double
  ): Either[String, SpendLedger] =
    read(path).flatMap { lines =>
      val errors =
        EmbeddingRecords.validateLedger(lines, freeAllowanceTokens, pricePerMillionTokensUsd)
      if errors.nonEmpty then Left(s"$path: " + errors.map(_.message).mkString("; "))
      else if lines.exists(_.embeddingRunId != embeddingRunId) then
        Left(
          s"$path belongs to another embedding run; use a fresh output root for run $embeddingRunId"
        )
      else
        Right(
          SpendLedger(path, embeddingRunId, freeAllowanceTokens, pricePerMillionTokensUsd, lines)
        )
    }
