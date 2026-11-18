package scholarchain.storage

import java.io.InputStream
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.{Base64, HexFormat}
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong

import scholarchain.core.config.{JitterMode, RetryPolicy}

/** A failure that is safe to retry: throttling, a 5xx response, a timeout, or a lost connection.
  * Adapters raise it only for calls that are idempotent (unconditional puts of identical items,
  * conditional puts, reads). Every other exception is permanent and is never retried.
  */
final class TransientStorageException(message: String, cause: Throwable = null)
    extends RuntimeException(message, cause)

/** SHA-256 helpers. Hex digests are 64 lower-case characters (the form in load manifests). */
object Digests:
  private val hex = HexFormat.of()

  def sha256(bytes: Array[Byte]): Array[Byte] = MessageDigest.getInstance("SHA-256").digest(bytes)

  def sha256Hex(bytes: Array[Byte]): String = hex.formatHex(sha256(bytes))

  def sha256Hex(s: String): String = sha256Hex(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))

  /** Base64 of the digest bytes (the form of S3's `x-amz-checksum-sha256`). */
  def hexToBase64(sha256Hex: String): String =
    Base64.getEncoder.encodeToString(hex.parseHex(sha256Hex))

  /** Streaming SHA-256 and byte count of a file. */
  def fileSha256Hex(path: Path): (String, Long) =
    val md = MessageDigest.getInstance("SHA-256")
    val in: InputStream = Files.newInputStream(path)
    try
      val buf = new Array[Byte](64 * 1024)
      var total = 0L
      var n = in.read(buf)
      while n >= 0 do
        md.update(buf, 0, n)
        total += n
        n = in.read(buf)
      (hex.formatHex(md.digest()), total)
    finally in.close()

/** Bounded retry of transient failures with exponential backoff (configured [[RetryPolicy]]).
  *
  * The delay before retry `n` (1 = first retry) has ceiling
  * `min(maxBackoffMs, baseBackoffMs * 2^(n-1))`; with FULL jitter it is uniform in `[0, ceiling]`,
  * with NONE it is the ceiling. At most `maxAttempts` attempts are made in total. Only
  * [[TransientStorageException]] is retried. Callers use it only for idempotent operations.
  *
  * @param sleep
  *   pauses for the given milliseconds (tests record instead of sleeping).
  * @param random
  *   uniform in [0, 1).
  */
final class Retrier(val policy: RetryPolicy, sleep: Long => Unit, random: () => Double):
  require(policy.maxAttempts >= 1, "maxAttempts must be >= 1")
  private val retryCounter = new AtomicLong(0L)

  /** Retries performed so far by this retrier (exceptions and unprocessed-item rounds). */
  def retries: Long = retryCounter.get()

  def maxAttempts: Int = policy.maxAttempts

  def delayMs(retry: Int): Long =
    val ceiling = policy.backoffCeilingMs(retry)
    policy.jitter match
      case JitterMode.NONE => ceiling
      case JitterMode.FULL => math.min(ceiling, (random() * (ceiling.toDouble + 1.0)).toLong)

  /** Counts one retry and waits the backoff delay of retry number `retry`. */
  def pause(retry: Int): Unit =
    retryCounter.incrementAndGet()
    sleep(delayMs(retry))

  /** Runs `op`, retrying [[TransientStorageException]] up to `maxAttempts` attempts in total. The
    * last transient exception is rethrown when every attempt failed.
    */
  def run[A](op: => A): A =
    var attempt = 1
    var result: Option[A] = None
    while result.isEmpty do
      try result = Some(op)
      catch
        case e: TransientStorageException =>
          if attempt >= policy.maxAttempts then throw e
          pause(attempt)
          attempt += 1
    result.get

object Retrier:
  /** A retrier that really sleeps, with thread-local randomness for jitter. */
  def system(policy: RetryPolicy): Retrier =
    Retrier(
      policy,
      ms => if ms > 0 then Thread.sleep(ms),
      () => ThreadLocalRandom.current().nextDouble()
    )

/** One rejected, conflicting, or failed write, kept as a bounded sample in a [[WriteReport]].
  *
  * @param kind
  *   `rejected`, `conflict`, or `failed`.
  * @param ref
  *   what was written (an item key, a line number, or a vector key); never a secret.
  */
final case class Problem(kind: String, ref: String, reasons: Vector[String])

/** The result of writing one item or object. */
enum WriteOutcome:
  /** Absent before; now written. */
  case Written

  /** Present with different content and the table allows overwrite (UNCONDITIONAL); replaced. */
  case Updated

  /** Already present with the same content; nothing was written. */
  case Unchanged

  /** Present with different content and the contract forbids overwrite; nothing was written. */
  case Conflict(reason: String)

  /** Invalid input; nothing was written. */
  case Rejected(reasons: Vector[String])

  /** A storage call failed after the configured retries; the item may not be written. */
  case Failed(reason: String)

/** Counts of one load or batch write. Counts are exact; `problems` keeps at most
  * [[WriteReport.MaxProblems]] samples.
  */
final case class WriteReport(
    written: Long,
    updated: Long,
    unchanged: Long,
    conflicts: Long,
    rejected: Long,
    failed: Long,
    retries: Long,
    problems: Vector[Problem]
):
  /** Items whose stored state changed. 0 on an identical reload. */
  def newWrites: Long = written + updated

  /** Items not stored as given: conflicts, rejections, and failures. */
  def failureCount: Long = conflicts + rejected + failed

  def total: Long = written + updated + unchanged + conflicts + rejected + failed

  def record(outcome: WriteOutcome, ref: => String): WriteReport =
    def sample(p: Problem) =
      if problems.size < WriteReport.MaxProblems then problems :+ p else problems
    outcome match
      case WriteOutcome.Written     => copy(written = written + 1)
      case WriteOutcome.Updated     => copy(updated = updated + 1)
      case WriteOutcome.Unchanged   => copy(unchanged = unchanged + 1)
      case WriteOutcome.Conflict(r) =>
        copy(conflicts = conflicts + 1, problems = sample(Problem("conflict", ref, Vector(r))))
      case WriteOutcome.Rejected(rs) =>
        copy(rejected = rejected + 1, problems = sample(Problem("rejected", ref, rs)))
      case WriteOutcome.Failed(r) =>
        copy(failed = failed + 1, problems = sample(Problem("failed", ref, Vector(r))))

  def ++(o: WriteReport): WriteReport =
    WriteReport(
      written + o.written,
      updated + o.updated,
      unchanged + o.unchanged,
      conflicts + o.conflicts,
      rejected + o.rejected,
      failed + o.failed,
      retries + o.retries,
      (problems ++ o.problems).take(WriteReport.MaxProblems)
    )

  /** A JSON object with the counts (for RunLedger `detailJson`). */
  def toJson: ujson.Obj = ujson.Obj(
    "written" -> written.toDouble,
    "updated" -> updated.toDouble,
    "unchanged" -> unchanged.toDouble,
    "conflicts" -> conflicts.toDouble,
    "rejected" -> rejected.toDouble,
    "failed" -> failed.toDouble,
    "retries" -> retries.toDouble
  )

object WriteReport:
  val MaxProblems: Int = 100
  val empty: WriteReport = WriteReport(0, 0, 0, 0, 0, 0, 0, Vector.empty)
