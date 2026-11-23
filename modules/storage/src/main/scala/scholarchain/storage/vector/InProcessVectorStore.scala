package scholarchain.storage.vector

import java.nio.file.Paths

import scholarchain.core.config.{JitterMode, RetryPolicy, ScholarChainConfig, SubsetSource}
import scholarchain.core.storage.VectorMetadataContract
import scholarchain.storage.{Retrier, WriteOutcome, WriteReport}
import scholarchain.storage.objectstore.{ObjectStore, S3ObjectBackend}

/** A read-only [[VectorBackend]] over a loaded vector-subset-v1 snapshot: exact (brute-force)
  * cosine search in memory. Distance is `1 - cos` computed in double precision from the stored
  * float32 values (1 when either vector is zero); ties are broken by ascending key; equality
  * filters apply to the filterable metadata keys. Writes are refused.
  *
  * @param configured
  *   the configured index names; a configured index absent from the snapshot answers with no
  *   matches.
  */
final class InProcessVectorBackend(val snapshot: VectorSubsetSnapshot, configured: Set[String])
    extends VectorBackend:
  private val dim = snapshot.manifest.dimension

  def dimension(index: String): Option[Int] = Option.when(configured.contains(index))(dim)

  def get(index: String, keys: Vector[String]): Vector[RawVector] =
    snapshot.indexes.get(index).toVector.flatMap { ix =>
      keys.flatMap(ix.ordinals.get).map(o => RawVector(ix.keys(o), ix.row(o), ix.raw(o)))
    }

  override def getMetadata(
      index: String,
      keys: Vector[String]
  ): Vector[(String, Map[String, String])] =
    snapshot.indexes.get(index).toVector.flatMap { ix =>
      keys.flatMap(ix.ordinals.get).map(o => ix.keys(o) -> ix.raw(o))
    }

  def put(index: String, vectors: Vector[RawVector]): Unit =
    throw UnsupportedOperationException(InProcessVectorStore.ReadOnly)

  def query(
      index: String,
      vector: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Vector[(RawVector, Double)] =
    snapshot.indexes.get(index) match
      case None                => Vector.empty
      case Some(_) if topK < 1 => Vector.empty
      case Some(ix)            =>
        if vector.size != dim then throw IllegalArgumentException(s"query dimension must be $dim")
        val unknown = filter.keySet -- VectorMetadataContract.FilterableKeys.toSet
        if unknown.nonEmpty then throw IllegalArgumentException("filter keys must be filterable")
        val q = vector.toArray
        var qq = 0.0
        q.foreach(x => qq += x.toDouble * x)
        val qNorm = math.sqrt(qq)
        val hits = (0 until ix.count).iterator
          .filter(i => filter.forall((k, v) => ix.raw(i).get(k).contains(v)))
          .map { i =>
            var dot = 0.0
            var j = 0
            val base = i * dim
            while j < dim do
              dot += q(j).toDouble * ix.vectors(base + j)
              j += 1
            val d =
              if qNorm == 0.0 || ix.norms(i) == 0.0 then 1.0 else 1.0 - dot / (qNorm * ix.norms(i))
            (d, i)
          }
          .toVector
          .sortBy((d, i) => (d, ix.keys(i)))
          .take(topK)
        hits.map((d, i) => (RawVector(ix.keys(i), ix.row(i), ix.raw(i)), d))

/** The in-process vector store of the Phase 9 baseline (`switches.vectorBackend = inprocess`): the
  * [[VectorStore]] port ([[CheckedVectorStore]] semantics: configured indexes, top-K bound, filter
  * keys, query dimension, metadata decoding) over an [[InProcessVectorBackend]]. The snapshot is
  * loaded once, when the store is opened. Queries use the `...V2` methods (the snapshot holds
  * s3-vectors-metadata-v2); every put is rejected (read-only).
  *
  * @param vectorLimit
  *   largest top-K (`retrieval.vectorLimit`).
  */
final class InProcessVectorStore(
    val backend: InProcessVectorBackend,
    configured: Set[String],
    vectorLimit: Int,
    knownBuckets: Set[String]
) extends CheckedVectorStore(
      backend,
      Retrier(RetryPolicy(1, 0L, 0L, JitterMode.NONE), _ => (), () => 0.0),
      configured,
      1,
      vectorLimit,
      knownBuckets
    ):
  def snapshot: VectorSubsetSnapshot = backend.snapshot

  private def rejectAll(keys: Vector[String]): WriteReport =
    keys.foldLeft(WriteReport.empty)((r, k) =>
      r.record(WriteOutcome.Rejected(Vector(InProcessVectorStore.ReadOnly)), k)
    )

  override def putVectors(index: String, records: Vector[VectorRecord]): WriteReport =
    rejectAll(Option(records).getOrElse(Vector.empty).map(r => Option(r).map(_.key).orNull))

  override def putVectorsV2(index: String, records: Vector[VectorRecordV2]): WriteReport =
    rejectAll(Option(records).getOrElse(Vector.empty).map(r => Option(r).map(_.key).orNull))

object InProcessVectorStore:
  val ReadOnly: String = "the in-process vector store serves a read-only snapshot"

  /** The store over a snapshot that was already loaded and checked. */
  def of(
      snapshot: VectorSubsetSnapshot,
      expect: SnapshotExpectations,
      vectorLimit: Int
  ): InProcessVectorStore =
    val configured = expect.indexes.all.toSet
    InProcessVectorStore(
      InProcessVectorBackend(snapshot, configured),
      configured,
      vectorLimit,
      expect.knownBuckets
    )

  /** The expectations from configuration: `embedding` model version and dimension, the configured
    * index names, and the configured RAG bucket (no `textKey` may contain it).
    */
  def expectations(config: ScholarChainConfig): SnapshotExpectations =
    SnapshotExpectations(
      config.embedding.embeddingModelVersion,
      config.embedding.dimension,
      config.storage.s3Vectors.indexes,
      config.storage.targets.ragBucket.toSet
    )

  /** Opens the store from configuration (`vectorSubset.serving`): LOCAL reads `localDir`; S3 reads
    * `s3ManifestKey` from the RAG bucket through `s3Objects` (by default the live S3 object store,
    * whose bucket comes from `storage.ragBucket`). Every check of [[VectorSubsetSnapshot.read]]
    * runs before the store is returned.
    */
  def open(
      config: ScholarChainConfig,
      s3Objects: () => Either[String, ObjectStore] = () => Left("no object store")
  ): Either[String, InProcessVectorStore] =
    val expect = expectations(config)
    val serving = config.vectorSubset.serving
    val snap = serving.source match
      case SubsetSource.LOCAL =>
        serving.localDir
          .toRight(
            "vectorSubset.serving.localDir is not set (SCHOLARCHAIN_VECTOR_SUBSET_DIR); the " +
              "in-process vector store refuses to start"
          )
          .flatMap(d => VectorSubsetSnapshot.readLocal(Paths.get(d), expect))
      case SubsetSource.S3 =>
        for
          key <- serving.s3ManifestKey.toRight(
            "vectorSubset.serving.s3ManifestKey is not set (SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY); " +
              "the in-process vector store refuses to start"
          )
          objects <- s3Objects()
          s <- VectorSubsetSnapshot.readObjects(objects, key, expect)
        yield s
    snap.map(of(_, expect, config.retrieval.vectorLimit))

  /** [[open]] with the live S3 object store for the S3 source (refuses to start without the Region
    * and buckets, `S3ObjectBackend.create`).
    */
  def openLive(config: ScholarChainConfig): Either[String, InProcessVectorStore] =
    open(
      config,
      () =>
        S3ObjectBackend
          .store(config.storage, config.emulator)
          .left
          .map(_.map(_.message).mkString("; "))
    )
