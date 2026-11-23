package scholarchain.storage.service

import java.io.IOException
import java.nio.file.Path

import scala.collection.mutable
import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.storage.{Digests, Retrier, TransientStorageException}

/** Kind of a service-store failure (Phase 10). Messages never contain record contents, request
  * bodies, or secrets.
  *   - UNAVAILABLE: the store or queue could not be reached or failed (retryable when transient).
  *   - CONTENDED: concurrent writers kept winning the conditional write (retryable).
  *   - INVALID: the caller passed a record that fails its wire contract (a programming error).
  *   - CORRUPT: a stored item fails its content hash or wire contract.
  *   - FULL: the bounded local queue is full (retryable).
  *   - NOT_FOUND: the job or idempotency key does not exist.
  */
enum StoreErrorKind:
  case UNAVAILABLE, CONTENDED, INVALID, CORRUPT, FULL, NOT_FOUND

final case class StoreError(kind: StoreErrorKind, message: String, retryable: Boolean)

object StoreError:
  def invalid(m: String): StoreError = StoreError(StoreErrorKind.INVALID, m, false)
  def corrupt(m: String): StoreError = StoreError(StoreErrorKind.CORRUPT, m, false)
  def notFound(m: String): StoreError = StoreError(StoreErrorKind.NOT_FOUND, m, false)
  def contended(m: String): StoreError = StoreError(StoreErrorKind.CONTENDED, m, true)
  def full(m: String): StoreError = StoreError(StoreErrorKind.FULL, m, true)

  /** Runs `op`; a transient failure (after any retries inside `op`) is UNAVAILABLE and retryable,
    * an I/O failure of a local file is UNAVAILABLE, and any other failure is UNAVAILABLE and not
    * retryable. Only the exception class and the adapter's own message are kept.
    */
  def guard[A](what: String)(op: => A): Either[StoreError, A] =
    try Right(op)
    catch
      case e: TransientStorageException =>
        Left(StoreError(StoreErrorKind.UNAVAILABLE, s"$what: ${e.getMessage}", true))
      case e: IOException =>
        Left(StoreError(StoreErrorKind.UNAVAILABLE, s"$what: local store I/O failure", false))
      case NonFatal(e) =>
        Left(
          StoreError(StoreErrorKind.UNAVAILABLE, s"$what: ${e.getClass.getSimpleName}", false)
        )

/** One stored record: the record's wire JSON (`body`), its optimistic-concurrency version (1 on
  * create, +1 per replace), its expiry (epoch seconds; DynamoDB's TTL attribute), and the SHA-256
  * of `body` (checked on every read).
  */
final case class VersionedItem(
    key: String,
    body: String,
    version: Long,
    expiresAtEpochSeconds: Long,
    bodySha256: String
)

/** Port: a table of versioned records with conditional writes. The only write primitives are
  * create-if-absent and replace-if-version-matches, so concurrent writers can never silently
  * overwrite each other. Nothing is ever deleted (expired items are overwritten by a conditional
  * replace, or removed by DynamoDB TTL, which Terraform configures).
  *
  * Calls throw [[TransientStorageException]] on transient failures; both writes are conditional and
  * therefore safe to retry ([[VersionedOps]] detects a write whose response was lost).
  */
trait VersionedTable extends AutoCloseable:
  def get(key: String): Option[VersionedItem]

  /** Writes version 1 if no item has `key`; false (nothing written) when one exists. */
  def create(key: String, body: String, expiresAtEpochSeconds: Long): Boolean

  /** Writes version `expectedVersion + 1` if the stored version is `expectedVersion`; false
    * (nothing written) otherwise, including when no item has `key`.
    */
  def replace(
      key: String,
      body: String,
      expiresAtEpochSeconds: Long,
      expectedVersion: Long
  ): Boolean

object VersionedTable:
  /** Largest record body (bytes, UTF-8): below DynamoDB's 400 KB item limit with room for the other
    * attributes.
    */
  val MaxBodyBytes: Int = 350000

  def item(key: String, body: String, version: Long, expiresAt: Long): VersionedItem =
    VersionedItem(key, body, version, expiresAt, Digests.sha256Hex(body))

/** Retrying, hash-checking operations over a [[VersionedTable]]. When a conditional write reports
  * "condition failed" on a retry (an earlier attempt failed transiently and may have been applied
  * with its response lost), the item is re-read once: when it is exactly the one this call meant to
  * write, it counts as written. A first-attempt "condition failed" is always false, so two writers
  * that produce identical items can never both succeed.
  */
final class VersionedOps(val table: VersionedTable, retrier: Retrier, what: String):
  /** Runs a conditional write with retries; (result, whether more than one attempt was made). */
  private def attempt(op: => Boolean): Either[StoreError, (Boolean, Boolean)] =
    var attempts = 0
    StoreError
      .guard(s"$what write")(retrier.run {
        attempts += 1
        op
      })
      .map(ok => (ok, attempts > 1))

  def read(key: String): Either[StoreError, Option[VersionedItem]] =
    StoreError.guard(s"$what read")(retrier.run(table.get(key))).flatMap {
      case Some(i) if Digests.sha256Hex(i.body) != i.bodySha256 =>
        Left(StoreError.corrupt(s"$what: a stored item fails its content hash"))
      case other => Right(other)
    }

  private def checkSize(body: String): Either[StoreError, Unit] =
    if body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > VersionedTable.MaxBodyBytes
    then Left(StoreError.invalid(s"$what: record larger than ${VersionedTable.MaxBodyBytes} bytes"))
    else Right(())

  def create(key: String, body: String, expiresAt: Long): Either[StoreError, Boolean] =
    checkSize(body).flatMap(_ =>
      attempt(table.create(key, body, expiresAt)).flatMap {
        case (true, _)      => Right(true)
        case (false, false) => Right(false)
        case (false, true)  => read(key).map(_.exists(i => i.version == 1L && i.body == body))
      }
    )

  def replace(
      key: String,
      body: String,
      expiresAt: Long,
      expectedVersion: Long
  ): Either[StoreError, Boolean] =
    checkSize(body).flatMap(_ =>
      attempt(table.replace(key, body, expiresAt, expectedVersion)).flatMap {
        case (true, _)      => Right(true)
        case (false, false) => Right(false)
        case (false, true)  =>
          read(key).map(_.exists(i => i.version == expectedVersion + 1 && i.body == body))
      }
    )

/** In-memory [[VersionedTable]] (tests, and the semantics every adapter must match). */
final class InMemoryVersionedTable extends VersionedTable:
  private val items = mutable.Map.empty[String, VersionedItem]
  private var failures = 0
  private var writeCount = 0

  /** The next `n` calls throw [[TransientStorageException]]. */
  def failNext(n: Int): Unit = synchronized { failures = n }

  def writes: Int = synchronized(writeCount)

  /** Stores an item directly (test setup only). */
  def plant(i: VersionedItem): Unit = synchronized { items(i.key) = i }

  private def maybeFail(): Unit =
    if failures > 0 then
      failures -= 1
      throw TransientStorageException("injected transient failure")

  def get(key: String): Option[VersionedItem] = synchronized {
    maybeFail()
    items.get(key)
  }

  def create(key: String, body: String, expiresAt: Long): Boolean = synchronized {
    maybeFail()
    if items.contains(key) then false
    else
      items(key) = VersionedTable.item(key, body, 1L, expiresAt)
      writeCount += 1
      true
  }

  def replace(key: String, body: String, expiresAt: Long, expectedVersion: Long): Boolean =
    synchronized {
      maybeFail()
      items.get(key) match
        case Some(i) if i.version == expectedVersion =>
          items(key) = VersionedTable.item(key, body, expectedVersion + 1, expiresAt)
          writeCount += 1
          true
        case _ => false
    }

  def close(): Unit = ()

/** Local file adapter of [[VersionedTable]]: one append-only JSON-lines file (`<name>.jsonl`)
  * shared by every local service process through [[LockedLog]]. Each write appends the new item;
  * the last line of a key is its current item. Conditions are checked under the lock after catching
  * up with other processes, so they hold across processes.
  */
final class FileVersionedTable(path: Path) extends VersionedTable:
  private val items = mutable.Map.empty[String, VersionedItem]

  private def applyLine(line: String): Either[String, Unit] =
    Try {
      val o = ujson.read(line).obj
      val i = VersionedItem(
        o("key").str,
        o("body").str,
        o("version").num.toLong,
        o("expiresAt").num.toLong,
        o("bodySha256").str
      )
      items(i.key) = i
    }.toEither.left.map(_ => "not a versioned item line")

  private val log = LockedLog(path, applyLine)

  private def line(i: VersionedItem): String =
    ujson.write(
      ujson.Obj(
        "key" -> i.key,
        "body" -> i.body,
        "version" -> i.version.toDouble,
        "expiresAt" -> i.expiresAtEpochSeconds.toDouble,
        "bodySha256" -> i.bodySha256
      )
    )

  def file: Path = log.path

  def get(key: String): Option[VersionedItem] = log.locked(_ => items.get(key))

  def create(key: String, body: String, expiresAt: Long): Boolean = log.locked { append =>
    if items.contains(key) then false
    else
      append(line(VersionedTable.item(key, body, 1L, expiresAt)))
      true
  }

  def replace(key: String, body: String, expiresAt: Long, expectedVersion: Long): Boolean =
    log.locked { append =>
      items.get(key) match
        case Some(i) if i.version == expectedVersion =>
          append(line(VersionedTable.item(key, body, expectedVersion + 1, expiresAt)))
          true
        case _ => false
    }

  def close(): Unit = log.close()
