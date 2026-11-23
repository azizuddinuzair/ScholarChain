package scholarchain.services.app

import java.nio.file.{Files, Path}
import java.util.concurrent.ExecutorService

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import scholarchain.core.api.{ApiErrorCode, ApiProblem}
import scholarchain.core.config.{ApiConfig, DynamoDbSettings, RetryPolicy}
import scholarchain.core.storage.DynamoTable
import scholarchain.services.http.JsonLog
import scholarchain.services.resilience.{CallFailure, ReadRetry, Timed}
import scholarchain.storage.keyvalue.{LocalAuditStore, QueryAuditStore, StoredQuery}
import scholarchain.storage.service.{StoreError, StoreErrorKind}

/** Read access to stored queries (audit record plus evidence bundle) for explain and evidence. */
trait AuditReader:
  def readQuery(queryId: String): Either[Vector[String], Option[StoredQuery]]

  /** Readiness: Right when the audit store can be read. */
  def ping(): Either[String, Unit]

/** Audit reads over one [[QueryAuditStore]] (DynamoDB, or one local store in tests). */
final class StoreAuditReader(store: QueryAuditStore) extends AuditReader:
  def readQuery(queryId: String): Either[Vector[String], Option[StoredQuery]] =
    store.readQuery(queryId)

  def ping(): Either[String, Unit] =
    store.getAudit(AuditReader.ProbeQueryId).left.map(_.mkString("; ")).map(_ => ())

object AuditReader:
  /** A query ID no query ever has (service query IDs start with `qry-`). */
  val ProbeQueryId: String = "readiness-probe"

/** Audit reads over the local audit stores of every local service process. Each writing process
  * (query-api, job-worker) owns one fresh local audit store under
  * `<runtimeOutput.root>/audit/run=svc-<service>-<start>-<pid>/` (one writer per folder, as the
  * storage adapter requires); a reader looks in its own store first, then in every other `svc-`
  * folder, reopening a folder (read-only replay) only when its table files changed size.
  *
  * Local deployments only: with `switches.stores=aws` every process reads the same DynamoDB tables
  * through [[StoreAuditReader]].
  */
final class LocalAuditDirectory(
    auditRoot: Path,
    own: Option[LocalAuditStore],
    dynamodb: DynamoDbSettings,
    retry: RetryPolicy
) extends AuditReader:
  private val cache = mutable.Map.empty[Path, ((Long, Long), LocalAuditStore)]

  private def size(p: Path): Long = if Files.exists(p) then Files.size(p) else 0L

  private def signature(store: LocalAuditStore): (Long, Long) =
    (
      size(store.backend.file(DynamoTable.QUERY_SESSION)),
      size(store.backend.file(DynamoTable.EVIDENCE_BUNDLE))
    )

  private def folders: Vector[Path] =
    if !Files.isDirectory(auditRoot) then Vector.empty
    else
      Using.resource(Files.list(auditRoot))(
        _.iterator.asScala
          .filter(p =>
            Files.isDirectory(p) && p.getFileName.toString.startsWith(LocalAuditDirectory.Prefix)
          )
          .toVector
          .sortBy(_.getFileName.toString)
      )

  private def opened(folder: Path): Either[String, LocalAuditStore] = synchronized {
    def fresh() = LocalAuditStore.open(folder, dynamodb, retry).map { s =>
      cache(folder) = (signature(s), s)
      s
    }
    cache.get(folder) match
      case Some((sig, s)) if sig == signature(s) => Right(s)
      case _                                     => fresh()
  }

  def readQuery(queryId: String): Either[Vector[String], Option[StoredQuery]] =
    val mine = own.map(_.queryAudit.readQuery(queryId)).getOrElse(Right(None))
    mine match
      case Right(Some(q)) => Right(Some(q))
      case _              =>
        val ownFolder = own.map(_.folder.toAbsolutePath.normalize)
        val others = folders.filterNot(f => ownFolder.contains(f.toAbsolutePath.normalize))
        var errors = mine.left.toOption.toVector.flatten
        val found = others.iterator
          .map { f =>
            try opened(f).left.map(Vector(_)).flatMap(_.queryAudit.readQuery(queryId))
            catch case NonFatal(e) => Left(Vector(e.getClass.getSimpleName))
          }
          .flatMap {
            case Left(es) =>
              errors ++= es
              None
            case Right(r) => r
          }
          .nextOption()
        found match
          case Some(q)                 => Right(Some(q))
          case None if errors.nonEmpty => Left(errors)
          case None                    => Right(None)

  def ping(): Either[String, Unit] =
    if Files.isDirectory(auditRoot) || own.isDefined then Right(())
    else Left("the local audit directory does not exist yet")

object LocalAuditDirectory:
  /** Folder-name prefix of the service audit stores (`run=svc-...`). */
  val Prefix: String = "run=svc-"

/** Every downstream call of a request: store calls with `api.timeouts.storeMs`, queue calls with
  * `api.timeouts.queueMs`, idempotent reads retried with `api.readRetry`, each on the bounded store
  * pool. Store failures map to the typed error model: NOT_FOUND 404; UNAVAILABLE 502
  * DOWNSTREAM_FAILURE; CONTENDED and FULL 503 NOT_READY; INVALID and CORRUPT 500 INTERNAL; a
  * timeout 504 DOWNSTREAM_TIMEOUT. Messages are generic: a store's own message is logged by kind
  * only.
  */
final class Downstream(api: ApiConfig, pool: ExecutorService, log: JsonLog):
  private val retry = ReadRetry(api.readRetry)

  def storeProblem(e: StoreError): ApiProblem = e.kind match
    case StoreErrorKind.NOT_FOUND   => ApiProblem(ApiErrorCode.NOT_FOUND, "not found")
    case StoreErrorKind.UNAVAILABLE =>
      ApiProblem(ApiErrorCode.DOWNSTREAM_FAILURE, "a downstream store failed")
    case StoreErrorKind.CONTENDED =>
      ApiProblem(ApiErrorCode.NOT_READY, "a downstream store is contended; retry")
    case StoreErrorKind.FULL => ApiProblem(ApiErrorCode.NOT_READY, "the job queue is full; retry")
    case StoreErrorKind.INVALID | StoreErrorKind.CORRUPT =>
      ApiProblem(ApiErrorCode.INTERNAL, "a stored record failed its contract")

  private def timed[A](what: String, timeoutMs: Long)(op: => A): Either[ApiProblem, A] =
    Timed.call(pool, timeoutMs)(op) match
      case Right(a)                   => Right(a)
      case Left(CallFailure.TimedOut) =>
        Left(ApiProblem(ApiErrorCode.DOWNSTREAM_TIMEOUT, s"a $what call timed out"))
      case Left(CallFailure.Rejected) =>
        Left(ApiProblem(ApiErrorCode.NOT_READY, s"the $what call pool is full"))
      case Left(CallFailure.Threw(_)) =>
        Left(ApiProblem(ApiErrorCode.DOWNSTREAM_FAILURE, s"a $what call failed"))

  /** One store call (no retry). */
  def store[A](op: => Either[StoreError, A]): Either[ApiProblem, A] =
    timed("store", api.timeouts.storeMs)(op).flatMap(_.left.map(storeProblem))

  /** One idempotent store read, retried while the problem is retryable. */
  def read[A](op: => Either[StoreError, A]): Either[ApiProblem, A] =
    retry.run[ApiProblem, A](_.code.retryable)(store(op))

  /** One queue call with `timeoutMs` (a receive waits up to its long-poll time plus `queueMs`). */
  def queue[A](timeoutMs: Long)(op: => Either[StoreError, A]): Either[ApiProblem, A] =
    timed("queue", timeoutMs)(op).flatMap(_.left.map(storeProblem))

  def queueMs: Long = api.timeouts.queueMs

  /** The stored query (audit record and bundle), retried; Left maps to DOWNSTREAM_FAILURE. */
  def audit(
      reader: AuditReader,
      queryId: String,
      traceId: String
  ): Either[ApiProblem, Option[StoredQuery]] =
    retry.run[ApiProblem, Option[StoredQuery]](_.code.retryable)(
      timed("audit store", api.timeouts.storeMs)(reader.readQuery(queryId)).flatMap(
        _.left.map { es =>
          log.warn(traceId, "audit-read-failed", "problems" -> es.size.toDouble)
          ApiProblem(ApiErrorCode.DOWNSTREAM_FAILURE, "the audit store could not be read")
        }
      )
    )
