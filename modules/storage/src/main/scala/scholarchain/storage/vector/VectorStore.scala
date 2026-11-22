package scholarchain.storage.vector

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.config.RetryPolicy
import scholarchain.core.model.SourceType
import scholarchain.core.storage.{
  VectorDocumentType,
  VectorMetadata,
  VectorMetadataContract,
  VectorMetadataV2,
  VectorMetadataV2Contract
}
import scholarchain.storage.{Retrier, TransientStorageException, WriteOutcome, WriteReport}

/** One vector with its key and compact metadata (s3-vectors-metadata-v1). */
final case class VectorRecord(key: String, data: Vector[Float], metadata: VectorMetadata)

/** One query match: distance as the index reports it (cosine: 0 = same direction), smaller is
  * closer.
  */
final case class VectorMatch(key: String, distance: Double, metadata: VectorMetadata)

/** One vector with its key and s3-vectors-metadata-v2 metadata (the text is referenced by its
  * object key `textKey`; the bucket comes from configuration when the text is read).
  */
final case class VectorRecordV2(key: String, data: Vector[Float], metadata: VectorMetadataV2)

/** One query match over s3-vectors-metadata-v2 vectors. `distance` is the cosine distance (`1 -
  * cos`), smaller is closer; `score` is the cosine similarity `1 - distance`.
  */
final case class VectorMatchV2(key: String, distance: Double, metadata: VectorMetadataV2):
  def score: Double = 1.0 - distance
  def textKey: String = metadata.textKey

/** Port: S3 Vectors indexes.
  *
  * Semantics shared by every implementation ([[CheckedVectorStore]] holds them; the fake and the
  * live adapter differ only in their [[VectorBackend]]):
  *   - `putVectors` takes at most `batchSize` records (at most 500, the PutVectors limit); keys
  *     must be distinct within a batch; every record must pass
  *     [[VectorMetadataContract.validateRecord]] (key derived from the metadata, every metadata
  *     value at most 256 characters so long text never enters metadata, filterable metadata at most
  *     2 KB, total metadata at most 40 KB, dimension 1 to 4,096), match the index dimension, and
  *     hold finite values. Rejected records are reported with reasons.
  *   - A key never silently changes meaning: a record whose key already holds identical data and
  *     metadata is Unchanged; one whose key holds anything else is a Conflict and is not written.
  *   - Transient failures are retried with the configured policy (puts of the same keys and content
  *     are idempotent); a batch still failing is reported Failed.
  *   - `queryVectors` takes top-K in [1, maxTopK] (at most 30) and an equality filter on filterable
  *     keys only. Vector similarity never answers exact counts, paths, or metrics.
  *   - Metadata versions (Phase 9): the `...V2` methods read and write s3-vectors-metadata-v2
  *     (`textKey`, no bucket), with the same rules; a v2 record's `textKey` must name its own
  *     index. A v1 method that meets a v2 vector, or a v2 method that meets a v1 vector, fails with
  *     a message naming the version; nothing is converted silently.
  */
trait VectorStore:
  def putVectors(index: String, records: Vector[VectorRecord]): WriteReport

  def queryVectors(
      index: String,
      query: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Either[String, Vector[VectorMatch]]

  def getVectors(index: String, keys: Vector[String]): Either[String, Vector[VectorRecord]]

  /** Metadata of the stored vectors among `keys` (at most [[VectorStore.MaxGetKeys]]), without
    * their data; absent keys are omitted. Used to skip documents that are already embedded.
    */
  def getMetadata(index: String, keys: Vector[String]): Either[String, Map[String, VectorMetadata]]

  /** [[putVectors]] for s3-vectors-metadata-v2 records. */
  def putVectorsV2(index: String, records: Vector[VectorRecordV2]): WriteReport

  /** [[queryVectors]] over s3-vectors-metadata-v2 vectors: scores, keys, textKeys, metadata. */
  def queryVectorsV2(
      index: String,
      query: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Either[String, Vector[VectorMatchV2]]

  /** [[getVectors]] for s3-vectors-metadata-v2 vectors. */
  def getVectorsV2(index: String, keys: Vector[String]): Either[String, Vector[VectorRecordV2]]

  /** [[getMetadata]] for s3-vectors-metadata-v2 vectors. */
  def getMetadataV2(
      index: String,
      keys: Vector[String]
  ): Either[String, Map[String, VectorMetadataV2]]

object VectorStore:
  /** Largest number of keys of one get (a bound of this adapter). */
  val MaxGetKeys: Int = 100

/** A stored vector as the backend holds it: metadata as plain string pairs. */
final case class RawVector(key: String, data: Vector[Float], metadata: Map[String, String])

/** Raw S3 Vectors operations. Implementations throw [[TransientStorageException]] for failures that
  * are safe to retry; any other exception is permanent.
  */
trait VectorBackend:
  /** Dimension of the index, or None when the index does not exist. */
  def dimension(index: String): Option[Int]

  /** Stored vectors among `keys` (absent keys are omitted). */
  def get(index: String, keys: Vector[String]): Vector[RawVector]

  /** Metadata of the stored vectors among `keys` (absent keys are omitted). Backends that can skip
    * reading vector data override this.
    */
  def getMetadata(index: String, keys: Vector[String]): Vector[(String, Map[String, String])] =
    get(index, keys).map(v => v.key -> v.metadata)

  /** Writes (overwrites) the vectors. */
  def put(index: String, vectors: Vector[RawVector]): Unit

  /** Nearest vectors with their distances; `filter` is an equality filter. */
  def query(
      index: String,
      vector: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Vector[(RawVector, Double)]

/** Metadata codec of s3-vectors-metadata-v1 and v2 (string values only). */
object VectorMetadataCodec:
  def toMap(m: VectorMetadata): Map[String, String] = m.all.toMap

  def toMapV2(m: VectorMetadataV2): Map[String, String] = m.all.toMap

  /** v2 metadata from stored pairs; a v1 map (with `textS3Uri`) is refused, never converted. */
  def fromMapV2(m: Map[String, String]): Either[String, VectorMetadataV2] =
    if m.contains("textS3Uri") then
      Left(
        s"holds ${VectorMetadataContract.Version} metadata (textS3Uri); a " +
          s"${VectorMetadataV2Contract.Version} read refuses it"
      )
    else VectorMetadataV2Contract.fromPairs(m).left.map(_.map(_.message).mkString("; "))

  def fromMap(m: Map[String, String]): Either[String, VectorMetadata] =
    val expected =
      (VectorMetadataContract.FilterableKeys ++ VectorMetadataContract.NonFilterableKeys).toSet
    val missing = expected -- m.keySet
    val extra = m.keySet -- expected
    if m.contains("textKey") && !m.contains("textS3Uri") then
      Left(
        s"holds ${VectorMetadataV2Contract.Version} metadata (textKey); read it with the v2 " +
          "methods"
      )
    else if missing.nonEmpty then Left(s"metadata lacks ${missing.toVector.sorted.mkString(",")}")
    else if extra.nonEmpty then
      Left(s"metadata has unknown keys ${extra.toVector.sorted.mkString(",")}")
    else
      for
        dt <- VectorDocumentType.values
          .find(_.wireName == m("documentType"))
          .toRight(s"unknown documentType ${m("documentType")}")
        ds <- SourceType.values
          .find(_.toString == m("sourceDataset"))
          .toRight(s"unknown sourceDataset ${m("sourceDataset")}")
        md = VectorMetadata(
          m("entityId"),
          m("windowId"),
          dt,
          ds,
          m("embeddingModelVersion"),
          m("textHash"),
          m("textS3Uri"),
          m("runId")
        )
        _ <- VectorMetadataContract.validate(md) match
          case es if es.isEmpty => Right(())
          case es               => Left(es.map(_.message).mkString("; "))
      yield md

/** One record prepared for a put, whatever its metadata version: key, data, stored metadata pairs,
  * and the version-specific validation errors (empty when valid).
  */
private final case class PutCandidate(
    key: String,
    data: Vector[Float],
    raw: Map[String, String],
    errors: Vector[String]
)

/** The [[VectorStore]] semantics over a [[VectorBackend]].
  *
  * @param indexes
  *   the configured index names; any other index is refused.
  * @param knownBuckets
  *   bucket names a v2 `textKey` must not contain (for example the configured RAG bucket).
  */
class CheckedVectorStore(
    backend: VectorBackend,
    retrier: Retrier,
    indexes: Set[String],
    batchSize: Int,
    maxTopK: Int,
    knownBuckets: Set[String] = Set.empty
) extends VectorStore:
  require(batchSize >= 1 && batchSize <= VectorMetadataContract.MaxPutVectorsBatch)
  require(maxTopK >= 1 && maxTopK <= VectorMetadataContract.MaxTopK)

  /** Largest top-K a query accepts. */
  def topKLimit: Int = maxTopK

  def retries: Long = retrier.retries

  private def candidateV1(r: VectorRecord): PutCandidate =
    if r == null then PutCandidate(null, null, Map.empty, Vector("record is null"))
    else
      PutCandidate(
        r.key,
        r.data,
        Option(r.metadata).map(VectorMetadataCodec.toMap).getOrElse(Map.empty),
        VectorMetadataContract
          .validateRecord(r.key, r.metadata, Option(r.data).map(_.size).getOrElse(0))
          .map(_.message)
      )

  private def candidateV2(index: String, r: VectorRecordV2): PutCandidate =
    if r == null then PutCandidate(null, null, Map.empty, Vector("record is null"))
    else
      val m = r.metadata
      val ownIndex = Option(m).flatMap(x => Option(x.textKey)).toVector.flatMap {
        case VectorMetadataV2Contract.TextKeyForm(ix, _, _) if ix != index =>
          Vector(s"textKey must name index $index")
        case _ => Vector.empty
      }
      PutCandidate(
        r.key,
        r.data,
        Option(m).map(VectorMetadataCodec.toMapV2).getOrElse(Map.empty),
        (if m == null then Vector("metadata is null")
         else
           VectorMetadataV2Contract
             .validateRecord(r.key, m, Option(r.data).map(_.size).getOrElse(0), knownBuckets)
             .map(_.message)
        ) ++ ownIndex
      )

  private def decodeHits[M, R](
      hits: Vector[(RawVector, Double)],
      decode: Map[String, String] => Either[String, M],
      build: (RawVector, Double, M) => R
  ): Either[String, Vector[R]] =
    hits.foldLeft[Either[String, Vector[R]]](Right(Vector.empty)) { case (acc, (raw, d)) =>
      for
        xs <- acc
        m <- decode(raw.metadata).left.map(e => s"vector ${raw.key}: $e")
      yield xs :+ build(raw, d, m)
    }

  private def finite(v: Vector[Float]) = v.forall(x => !x.isNaN && !x.isInfinite)

  private def attempt[A](what: String)(op: => A): Either[String, A] =
    try Right(retrier.run(op))
    catch
      case e: TransientStorageException => Left(s"$what failed after retries: ${e.getMessage}")
      case NonFatal(e) => Left(s"$what failed: ${e.getClass.getSimpleName}: ${e.getMessage}")

  private def indexDimension(index: String): Either[String, Int] =
    if index == null || !indexes.contains(index) then Left(s"unknown index $index")
    else
      attempt("GetIndex")(backend.dimension(index)).flatMap(
        _.toRight(s"index $index does not exist")
      )

  /** Estimated PutVectors request bytes: data as 4-byte floats plus key and metadata JSON. */
  private def payloadBytes(rs: Vector[PutCandidate]): Long =
    rs.map(r =>
      r.data.size.toLong * 4 + r.key.length + VectorMetadataContract.jsonBytes(r.raw.toVector) + 64
    ).sum

  private def toRaw(r: PutCandidate) = RawVector(r.key, r.data, r.raw)

  def putVectors(index: String, records: Vector[VectorRecord]): WriteReport =
    val before = retrier.retries
    val report = putBatch(index, Option(records).getOrElse(Vector.empty).map(candidateV1))
    report.copy(retries = report.retries + (retrier.retries - before))

  def putVectorsV2(index: String, records: Vector[VectorRecordV2]): WriteReport =
    val before = retrier.retries
    val report =
      putBatch(index, Option(records).getOrElse(Vector.empty).map(candidateV2(index, _)))
    report.copy(retries = report.retries + (retrier.retries - before))

  private def putBatch(index: String, all: Vector[PutCandidate]): WriteReport =
    def refuseAll(reason: String, failed: Boolean = false) =
      all.foldLeft(WriteReport.empty)((r, v) =>
        r.record(
          if failed then WriteOutcome.Failed(reason) else WriteOutcome.Rejected(Vector(reason)),
          Option(v.key).getOrElse("null")
        )
      )
    if all.size > batchSize then refuseAll(s"a batch holds at most $batchSize vectors")
    else
      indexDimension(index) match
        case Left(e) if e.startsWith("unknown index") || e.contains("does not exist") =>
          refuseAll(e)
        case Left(e)    => refuseAll(e, failed = true)
        case Right(dim) =>
          val counts = all.groupBy(_.key).view.mapValues(_.size).toMap
          val checked: Vector[Either[(String, Vector[String]), PutCandidate]] = all.map { r =>
            if r.key == null && r.data == null && r.raw.isEmpty then
              Left("null" -> (if r.errors.nonEmpty then r.errors else Vector("record is null")))
            else if counts(r.key) > 1 then
              Left(String.valueOf(r.key) -> Vector("duplicate key within one batch"))
            else
              val errors =
                r.errors ++
                  Option.when(r.data != null && r.data.size != dim)(
                    s"dimension must be $dim for index $index"
                  ) ++
                  Option.when(r.data != null && !finite(r.data))("vector values must be finite")
              if errors.nonEmpty then Left(String.valueOf(r.key) -> errors) else Right(r)
          }
          val rejected = checked.collect { case Left((k, rs)) => (k, rs) }
          val valid = checked.collect { case Right(r) => r }
          val base = rejected.foldLeft(WriteReport.empty)((rep, kr) =>
            rep.record(WriteOutcome.Rejected(kr._2), kr._1)
          )
          val result =
            if valid.isEmpty then base
            else if payloadBytes(valid) > VectorMetadataContract.MaxPutVectorsPayloadBytes then
              valid.foldLeft(base)((rep, r) =>
                rep.record(
                  WriteOutcome.Rejected(Vector("batch exceeds the 20 MiB PutVectors payload")),
                  r.key
                )
              )
            else
              val existing = valid
                .map(_.key)
                .grouped(VectorStore.MaxGetKeys)
                .toVector
                .foldLeft[Either[String, Map[String, RawVector]]](Right(Map.empty)) { (acc, ks) =>
                  for
                    m <- acc
                    got <- attempt("GetVectors")(backend.get(index, ks))
                  yield m ++ got.map(v => v.key -> v)
                }
              existing match
                case Left(e) =>
                  valid.foldLeft(base)((rep, r) => rep.record(WriteOutcome.Failed(e), r.key))
                case Right(stored) =>
                  val (present, absent) = valid.partition(r => stored.contains(r.key))
                  val afterPresent = present.foldLeft(base) { (rep, r) =>
                    if stored(r.key) == toRaw(r) then rep.record(WriteOutcome.Unchanged, r.key)
                    else
                      rep.record(
                        WriteOutcome.Conflict("key already holds a different vector or metadata"),
                        r.key
                      )
                  }
                  if absent.isEmpty then afterPresent
                  else
                    attempt("PutVectors")(backend.put(index, absent.map(toRaw))) match
                      case Right(_) =>
                        absent.foldLeft(afterPresent)((rep, r) =>
                          rep.record(WriteOutcome.Written, r.key)
                        )
                      case Left(e) =>
                        absent.foldLeft(afterPresent)((rep, r) =>
                          rep.record(WriteOutcome.Failed(e), r.key)
                        )
          result

  /** Writes any number of records in batches of at most `batchSize`. A key repeated anywhere in the
    * input is rejected (every occurrence).
    */
  def putAll(index: String, records: Vector[VectorRecord]): WriteReport =
    val all = Option(records).getOrElse(Vector.empty)
    val counts = all.groupBy(r => Option(r).map(_.key).orNull).view.mapValues(_.size).toMap
    val (dups, unique) = all.partition(r => r != null && counts(r.key) > 1)
    val dupReport = dups.foldLeft(WriteReport.empty)((rep, r) =>
      rep.record(WriteOutcome.Rejected(Vector("duplicate key within one load")), r.key)
    )
    unique.grouped(batchSize).foldLeft(dupReport)((rep, batch) => rep ++ putVectors(index, batch))

  /** [[putAll]] for s3-vectors-metadata-v2 records. */
  def putAllV2(index: String, records: Vector[VectorRecordV2]): WriteReport =
    val all = Option(records).getOrElse(Vector.empty)
    val counts = all.groupBy(r => Option(r).map(_.key).orNull).view.mapValues(_.size).toMap
    val (dups, unique) = all.partition(r => r != null && counts(r.key) > 1)
    val dupReport = dups.foldLeft(WriteReport.empty)((rep, r) =>
      rep.record(WriteOutcome.Rejected(Vector("duplicate key within one load")), r.key)
    )
    unique.grouped(batchSize).foldLeft(dupReport)((rep, b) => rep ++ putVectorsV2(index, b))

  /** Raw hits of a checked query (top-K, filter, and query vector validated). */
  private def rawQuery(
      index: String,
      query: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Either[String, Vector[(RawVector, Double)]] =
    val f = Option(filter).getOrElse(Map.empty)
    val unknownKeys = f.keySet -- VectorMetadataContract.FilterableKeys.toSet
    if topK < 1 || topK > maxTopK then Left(s"topK must be in [1, $maxTopK]")
    else if unknownKeys.nonEmpty then
      Left(s"filter keys must be filterable: ${unknownKeys.toVector.sorted.mkString(",")}")
    else if f.values.exists(v =>
        v == null || v.isEmpty || v.length > VectorMetadataContract.MaxMetadataStringChars
      )
    then Left("filter values must be 1 to 256 characters")
    else
      indexDimension(index).flatMap { dim =>
        if query == null || query.size != dim then Left(s"query dimension must be $dim")
        else if !finite(query) then Left("query values must be finite")
        else attempt("QueryVectors")(backend.query(index, query, topK, f))
      }

  def queryVectors(
      index: String,
      query: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Either[String, Vector[VectorMatch]] =
    rawQuery(index, query, topK, filter).flatMap(hits =>
      decodeHits(hits, VectorMetadataCodec.fromMap, (r, d, m) => VectorMatch(r.key, d, m))
        .map(_.sortBy(m => (m.distance, m.key)).take(topK))
    )

  def queryVectorsV2(
      index: String,
      query: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Either[String, Vector[VectorMatchV2]] =
    rawQuery(index, query, topK, filter).flatMap(hits =>
      decodeHits(hits, VectorMetadataCodec.fromMapV2, (r, d, m) => VectorMatchV2(r.key, d, m))
        .map(_.sortBy(m => (m.distance, m.key)).take(topK))
    )

  private def rawGet(index: String, keys: Vector[String]): Either[String, Vector[RawVector]] =
    if keys == null || keys.size > VectorStore.MaxGetKeys then
      Left(s"at most ${VectorStore.MaxGetKeys} keys per get")
    else indexDimension(index).flatMap(_ => attempt("GetVectors")(backend.get(index, keys)))

  def getVectors(index: String, keys: Vector[String]): Either[String, Vector[VectorRecord]] =
    rawGet(index, keys).flatMap(raws =>
      decodeHits(
        raws.map(_ -> 0.0),
        VectorMetadataCodec.fromMap,
        (r, _, m) => VectorRecord(r.key, r.data, m)
      )
    )

  def getVectorsV2(index: String, keys: Vector[String]): Either[String, Vector[VectorRecordV2]] =
    rawGet(index, keys).flatMap(raws =>
      decodeHits(
        raws.map(_ -> 0.0),
        VectorMetadataCodec.fromMapV2,
        (r, _, m) => VectorRecordV2(r.key, r.data, m)
      )
    )

  private def rawMetadata[M](
      index: String,
      keys: Vector[String],
      decode: Map[String, String] => Either[String, M]
  ): Either[String, Map[String, M]] =
    if keys == null || keys.size > VectorStore.MaxGetKeys then
      Left(s"at most ${VectorStore.MaxGetKeys} keys per get")
    else
      indexDimension(index).flatMap(_ =>
        if keys.isEmpty then Right(Map.empty)
        else
          attempt("GetVectors")(backend.getMetadata(index, keys)).flatMap(found =>
            found.foldLeft[Either[String, Map[String, M]]](Right(Map.empty)) {
              case (acc, (key, meta)) =>
                for
                  m <- acc
                  md <- decode(meta).left.map(e => s"vector $key: $e")
                yield m + (key -> md)
            }
          )
      )

  def getMetadata(
      index: String,
      keys: Vector[String]
  ): Either[String, Map[String, VectorMetadata]] =
    rawMetadata(index, keys, VectorMetadataCodec.fromMap)

  def getMetadataV2(
      index: String,
      keys: Vector[String]
  ): Either[String, Map[String, VectorMetadataV2]] =
    rawMetadata(index, keys, VectorMetadataCodec.fromMapV2)

/** In-memory S3 Vectors backend: brute-force cosine distance, ties broken by key. `failNext(n)`
  * makes the next `n` calls throw a transient failure (retry tests).
  *
  * @param dimensions
  *   index name -> dimension (indexes are created by Terraform; the fake is given them).
  */
final class InMemoryVectorBackend(dimensions: Map[String, Int]) extends VectorBackend:
  private val indexes = mutable.Map.empty[String, mutable.TreeMap[String, RawVector]]
  private var failures = 0
  private var putCount = 0

  def failNext(n: Int): Unit = synchronized { failures = n }
  def putCalls: Int = synchronized(putCount)
  def size(index: String): Int = synchronized(indexes.get(index).map(_.size).getOrElse(0))

  private def maybeFail(): Unit =
    if failures > 0 then
      failures -= 1
      throw TransientStorageException("simulated transient failure")

  /** Writes directly, bypassing the port (to simulate another writer). */
  def plant(index: String, v: RawVector): Unit = synchronized {
    indexes.getOrElseUpdate(index, mutable.TreeMap.empty[String, RawVector])(v.key) = v
  }

  def dimension(index: String): Option[Int] = synchronized {
    maybeFail()
    dimensions.get(index)
  }

  def get(index: String, keys: Vector[String]): Vector[RawVector] = synchronized {
    maybeFail()
    val store = indexes.getOrElse(index, mutable.TreeMap.empty[String, RawVector])
    keys.flatMap(store.get)
  }

  def put(index: String, vectors: Vector[RawVector]): Unit = synchronized {
    maybeFail()
    putCount += 1
    val store = indexes.getOrElseUpdate(index, mutable.TreeMap.empty[String, RawVector])
    vectors.foreach(v => store(v.key) = v)
  }

  private def cosineDistance(a: Vector[Float], b: Vector[Float]): Double =
    var dot = 0.0
    var na = 0.0
    var nb = 0.0
    a.indices.foreach { i =>
      dot += a(i).toDouble * b(i)
      na += a(i).toDouble * a(i)
      nb += b(i).toDouble * b(i)
    }
    if na == 0.0 || nb == 0.0 then 1.0 else 1.0 - dot / math.sqrt(na * nb)

  def query(
      index: String,
      vector: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Vector[(RawVector, Double)] = synchronized {
    maybeFail()
    indexes
      .getOrElse(index, mutable.TreeMap.empty[String, RawVector])
      .values
      .iterator
      .filter(r => filter.forall((k, v) => r.metadata.get(k).contains(v)))
      .map(r => (r, cosineDistance(vector, r.data)))
      .toVector
      .sortBy((r, d) => (d, r.key))
      .take(topK)
  }

/** The in-memory fake of S3 Vectors: [[CheckedVectorStore]] over [[InMemoryVectorBackend]], with
  * retries that do not sleep.
  */
final class InMemoryVectorStore(
    dimensions: Map[String, Int],
    batchSize: Int,
    maxTopK: Int,
    val backend: InMemoryVectorBackend,
    retryPolicy: RetryPolicy
) extends CheckedVectorStore(
      backend,
      Retrier(retryPolicy, _ => (), () => 0.0),
      dimensions.keySet,
      batchSize,
      maxTopK
    ):
  def this(dimensions: Map[String, Int], batchSize: Int, maxTopK: Int) =
    this(
      dimensions,
      batchSize,
      maxTopK,
      InMemoryVectorBackend(dimensions),
      RetryPolicy(5, 0L, 0L, scholarchain.core.config.JitterMode.NONE)
    )

  def size(index: String): Int = backend.size(index)
