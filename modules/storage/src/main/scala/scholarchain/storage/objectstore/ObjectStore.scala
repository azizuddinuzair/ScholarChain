package scholarchain.storage.objectstore

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.config.RetryPolicy
import scholarchain.core.ids.IdFormats
import scholarchain.core.storage.{BucketRole, S3Layout, S3Location}
import scholarchain.storage.{Digests, Retrier, TransientStorageException}

/** Provenance carried by every stored object (as S3 user metadata).
  *
  * @param runId
  *   the run that produced the object (`sc:run:<hex>`).
  * @param schemaVersion
  *   the record schema or storage contract version the bytes follow.
  * @param source
  *   what the bytes were derived from: a dataset name, a manifest, or a table path (a token, at
  *   most 256 characters, no whitespace).
  */
final case class ObjectProvenance(runId: String, schemaVersion: String, source: String)

object ObjectProvenance:
  private val VersionForm = "[a-z0-9][a-z0-9.\\-]*".r
  private val SourceForm = "[A-Za-z0-9][A-Za-z0-9._:/=\\-]{0,255}".r

  def validate(p: ObjectProvenance): Vector[String] =
    if p == null then Vector("provenance is required")
    else
      Vector(
        Option.when(p.runId == null || !IdFormats.RunIdForm.matches(p.runId))(
          "provenance.runId must be a run ID (sc:run:<64 hex>)"
        ),
        Option.when(p.schemaVersion == null || !VersionForm.matches(p.schemaVersion))(
          "provenance.schemaVersion must be a schema or contract version"
        ),
        Option.when(p.source == null || !SourceForm.matches(p.source))(
          "provenance.source must be a token of at most 256 safe characters"
        )
      ).flatten

/** User-metadata names of a stored object (S3 stores them as `x-amz-meta-<name>`). */
object ObjectMetadata:
  val Sha256: String = "sc-sha256"
  val RunId: String = "sc-run-id"
  val SchemaVersion: String = "sc-schema-version"
  val Source: String = "sc-source"

  def of(sha256Hex: String, p: ObjectProvenance): Map[String, String] = Map(
    Sha256 -> sha256Hex,
    RunId -> p.runId,
    SchemaVersion -> p.schemaVersion,
    Source -> p.source
  )

  def provenance(m: Map[String, String]): Option[ObjectProvenance] =
    for
      r <- m.get(RunId)
      v <- m.get(SchemaVersion)
      s <- m.get(Source)
    yield ObjectProvenance(r, v, s)

/** A listed object. */
final case class ObjectInfo(location: S3Location, size: Long)

/** Head of an object: size, recorded SHA-256 (hex), and provenance, when present. */
final case class ObjectSummary(
    size: Long,
    sha256: Option[String],
    provenance: Option[ObjectProvenance]
)

/** A read object whose bytes were checked against its recorded SHA-256. */
final case class StoredObject(
    location: S3Location,
    bytes: IArray[Byte],
    sha256: String,
    provenance: ObjectProvenance
):
  /** A mutable copy of the bytes. */
  def byteArray: Array[Byte] = IArray.genericWrapArray(bytes).toArray

/** Result of [[ObjectStore.put]]. */
enum PutResult:
  case Written(sha256: String)

  /** An object with the same SHA-256 was already stored: nothing was written. */
  case Unchanged(sha256: String)

  /** A different object is stored at the key. Keys are immutable (they carry run IDs), so it is
    * never overwritten.
    */
  case Conflict(existingSha256: Option[String])
  case Rejected(reasons: Vector[String])
  case Failed(reason: String)

/** Port: ordinary S3 objects (s3-layout-v1 keys).
  *
  * Semantics shared by every implementation:
  *   - `put` records the content SHA-256 and the provenance with the object; when an object with
  *     the same SHA-256 already exists it writes nothing (Unchanged); when a different object
  *     exists it writes nothing (Conflict). A key never silently changes content.
  *   - `get` verifies the bytes against the recorded SHA-256 and fails on a mismatch.
  *   - `list` returns at most `maxKeys` objects under a prefix, in key order.
  */
trait ObjectStore:
  def put(location: S3Location, bytes: Array[Byte], provenance: ObjectProvenance): PutResult
  def get(location: S3Location): Either[String, Option[StoredObject]]
  def head(location: S3Location): Either[String, Option[ObjectSummary]]
  def list(prefix: S3Location, maxKeys: Int): Either[String, Vector[ObjectInfo]]

  /** Retries performed so far (transient failures). */
  def retries: Long

object ObjectStore:
  /** Largest `maxKeys` of one list call (bounded pagination). */
  val MaxListKeys: Int = 10000

  /** An object store over the in-memory fake backend. */
  def inMemory(retry: RetryPolicy): (ObjectStore, InMemoryObjectBackend) =
    val backend = InMemoryObjectBackend()
    (HashCheckedObjectStore(backend, Retrier.system(retry)), backend)

/** Raw object operations of one store (S3 or the in-memory fake). Calls that can be retried throw
  * [[TransientStorageException]] on transient failures.
  */
trait ObjectBackend:
  def head(location: S3Location): Option[(Long, Map[String, String])]

  /** Writes only if no object exists at the key; false when one exists (precondition failed). The
    * backend verifies the bytes against `sha256Base64`.
    */
  def putIfAbsent(
      location: S3Location,
      bytes: Array[Byte],
      metadata: Map[String, String],
      sha256Base64: String
  ): Boolean

  def get(location: S3Location): Option[(Array[Byte], Map[String, String])]

  /** Up to `maxKeys` objects whose key starts with `prefix.key`, in key order. */
  def list(prefix: S3Location, maxKeys: Int): Vector[ObjectInfo]

/** The [[ObjectStore]] semantics over any [[ObjectBackend]]. Every backend call goes through the
  * retrier; all of them are idempotent (reads and a create-only conditional put).
  */
final class HashCheckedObjectStore(backend: ObjectBackend, retrier: Retrier) extends ObjectStore:

  def retries: Long = retrier.retries

  private def attempt[A](op: => A): Either[String, A] =
    try Right(retrier.run(op))
    catch case NonFatal(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")

  private def keyErrors(location: S3Location): Vector[String] =
    if location == null || location.role == null then Vector("location is required")
    else S3Layout.validateKey(location.key).map(_.message)

  def put(location: S3Location, bytes: Array[Byte], provenance: ObjectProvenance): PutResult =
    val errors = keyErrors(location) ++
      Option.when(location != null && location.key != null && location.key.endsWith("/"))(
        "an object key must not end with '/'"
      ) ++ Option.when(bytes == null)("bytes are required") ++
      ObjectProvenance.validate(provenance)
    if errors.nonEmpty then PutResult.Rejected(errors)
    else
      val sha = Digests.sha256Hex(bytes)
      def compareExisting(): PutResult =
        attempt(backend.head(location)) match
          case Left(e)     => PutResult.Failed(e)
          case Right(None) => PutResult.Failed("object vanished after a failed precondition")
          case Right(Some((_, meta))) =>
            meta.get(ObjectMetadata.Sha256) match
              case Some(`sha`) => PutResult.Unchanged(sha)
              case other       => PutResult.Conflict(other)
      attempt(backend.head(location)) match
        case Left(e)        => PutResult.Failed(e)
        case Right(Some(_)) => compareExisting()
        case Right(None)    =>
          val meta = ObjectMetadata.of(sha, provenance)
          attempt(backend.putIfAbsent(location, bytes, meta, Digests.hexToBase64(sha))) match
            case Left(e)      => PutResult.Failed(e)
            case Right(true)  => PutResult.Written(sha)
            case Right(false) => compareExisting()

  def get(location: S3Location): Either[String, Option[StoredObject]] =
    val errors = keyErrors(location)
    if errors.nonEmpty then Left(errors.mkString("; "))
    else
      attempt(backend.get(location)).flatMap {
        case None                => Right(None)
        case Some((bytes, meta)) =>
          val actual = Digests.sha256Hex(bytes)
          (meta.get(ObjectMetadata.Sha256), ObjectMetadata.provenance(meta)) match
            case (None, _) => Left(s"${location.key} has no ${ObjectMetadata.Sha256} metadata")
            case (_, None) => Left(s"${location.key} has no provenance metadata")
            case (Some(recorded), _) if recorded != actual =>
              Left(s"${location.key}: content SHA-256 differs from the recorded SHA-256")
            case (Some(recorded), Some(p)) =>
              Right(Some(StoredObject(location, IArray.unsafeFromArray(bytes.clone), recorded, p)))
      }

  def head(location: S3Location): Either[String, Option[ObjectSummary]] =
    val errors = keyErrors(location)
    if errors.nonEmpty then Left(errors.mkString("; "))
    else
      attempt(backend.head(location)).map(_.map { (size, meta) =>
        ObjectSummary(size, meta.get(ObjectMetadata.Sha256), ObjectMetadata.provenance(meta))
      })

  def list(prefix: S3Location, maxKeys: Int): Either[String, Vector[ObjectInfo]] =
    val errors = keyErrors(prefix) ++
      Option.when(prefix != null && prefix.key != null && !prefix.key.endsWith("/"))(
        "a prefix must end with '/'"
      ) ++
      Option.when(maxKeys < 1 || maxKeys > ObjectStore.MaxListKeys)(
        s"maxKeys must be in [1, ${ObjectStore.MaxListKeys}]"
      )
    if errors.nonEmpty then Left(errors.mkString("; "))
    else attempt(backend.list(prefix, maxKeys))

/** In-memory fake of S3 with the semantics the store relies on: create-only conditional puts,
  * checksum verification, user metadata, and key-ordered listing. Test hooks inject transient
  * failures and plant objects that bypass the store (for example without metadata).
  */
final class InMemoryObjectBackend extends ObjectBackend:
  private given Ordering[BucketRole] = Ordering.by(_.ordinal)
  private val objects =
    mutable.TreeMap.empty[(BucketRole, String), (Array[Byte], Map[String, String])]
  private var failures = 0
  private var putCalls = 0

  /** The next `n` backend calls throw [[TransientStorageException]]. */
  def failNext(n: Int): Unit = synchronized { failures = n }

  /** Calls of `putIfAbsent` that reached the store (including failed preconditions). */
  def putIfAbsentCalls: Int = synchronized(putCalls)

  def objectCount: Int = synchronized(objects.size)

  /** Stores an object directly, bypassing every check (test setup only). */
  def plant(location: S3Location, bytes: Array[Byte], metadata: Map[String, String]): Unit =
    synchronized { objects((location.role, location.key)) = (bytes.clone, metadata) }

  private def maybeFail(): Unit =
    if failures > 0 then
      failures -= 1
      throw TransientStorageException("injected transient failure")

  def head(location: S3Location): Option[(Long, Map[String, String])] = synchronized {
    maybeFail()
    objects.get((location.role, location.key)).map((b, m) => (b.length.toLong, m))
  }

  def putIfAbsent(
      location: S3Location,
      bytes: Array[Byte],
      metadata: Map[String, String],
      sha256Base64: String
  ): Boolean = synchronized {
    maybeFail()
    putCalls += 1
    if Digests.hexToBase64(Digests.sha256Hex(bytes)) != sha256Base64 then
      throw IllegalArgumentException("checksum mismatch (BadDigest)")
    val k = (location.role, location.key)
    if objects.contains(k) then false
    else
      objects(k) = (bytes.clone, metadata)
      true
  }

  def get(location: S3Location): Option[(Array[Byte], Map[String, String])] = synchronized {
    maybeFail()
    objects.get((location.role, location.key)).map((b, m) => (b.clone, m))
  }

  def list(prefix: S3Location, maxKeys: Int): Vector[ObjectInfo] = synchronized {
    maybeFail()
    objects.iterator
      .collect {
        case ((role, key), (b, _)) if role == prefix.role && key.startsWith(prefix.key) =>
          ObjectInfo(S3Location(role, key), b.length.toLong)
      }
      .take(maxKeys)
      .toVector
  }
