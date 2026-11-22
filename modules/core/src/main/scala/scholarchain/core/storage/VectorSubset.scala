package scholarchain.core.storage

import java.time.Instant

import scala.util.Try

import upickle.default.ReadWriter

import scholarchain.core.ids.{IdFormats, StableHash}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** One file of a vector subset snapshot: path relative to the snapshot directory, lower-case hex
  * SHA-256 of its bytes, and its size.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class SubsetFile(path: String, sha256: String, bytes: Long) derives ReadWriter

/** The vectors of one index in a snapshot. Row `i` of `vectorsFile` (float32 little-endian,
  * row-major, `dimension` values per row) belongs to line `i` of `metadataFile` (one JSON object
  * per line: `{"key":<vector key>,"metadata":{<s3-vectors-metadata-v2 pairs>}}`).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class SubsetIndex(
    index: String,
    documentType: VectorDocumentType,
    count: Long,
    vectorsFile: SubsetFile,
    metadataFile: SubsetFile
) derives ReadWriter

/** Manifest of a vector subset snapshot (vector-subset-v1): the at most 10,000 vectors the
  * in-process vector backend serves. An operational record without provenance: it pins the source
  * embedding manifest, the selection configuration, and the SHA-256 of every file.
  *
  * Layout of a snapshot directory:
  * {{{
  * vector-subset-manifest.json      this record
  * <index>/vectors.f32              float32-le rows
  * <index>/metadata.jsonl           one {"key","metadata"} object per row, same order
  * }}}
  *
  * @param sourceEmbeddingManifestSha256
  *   lower-case hex SHA-256 of the Phase 8 `embedding-run-manifest.json` the vectors were read
  *   from.
  * @param selectionConfigHash
  *   `VectorSubsetContract.selectionConfigHash` of the selection settings.
  * @param maxVectors
  *   the configured cap (at most [[VectorSubsetContract.MaxVectors]]); `totalVectors` is at most
  *   it.
  * @param createdAt
  *   ISO-8601 instant; a measurement, never an input of any ID or hash.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class VectorSubsetManifest(
    schemaVersion: String,
    sourceEmbeddingRunId: String,
    sourceEmbeddingManifestSha256: String,
    graphRunId: String,
    embeddingModelVersion: String,
    dimension: Int,
    vectorEncoding: String,
    metadataContract: String,
    selectionPolicyVersion: String,
    selectionConfigHash: String,
    maxVectors: Int,
    totalVectors: Long,
    indexes: Vector[SubsetIndex],
    createdAt: String
) derives ReadWriter

object VectorSubsetManifest:
  given WireContract[VectorSubsetManifest] =
    WireContract(
      "VectorSubsetManifest",
      SchemaVersions.VectorSubset,
      false,
      VectorSubsetContract.validate
    )

/** The vector-subset-v1 contract. */
object VectorSubsetContract:
  /** Hard cap of a subset, whatever the configuration says (Phase 9 deployment baseline). */
  val MaxVectors: Int = 10000

  val ManifestFileName: String = "vector-subset-manifest.json"
  val VectorsFileName: String = "vectors.f32"
  val MetadataFileName: String = "metadata.jsonl"
  val VectorEncoding: String = "float32-le"

  /** `sha256:<hex>` of the selection settings: `StableHash.hash("scholarchain:vector-subset-
    * selection", Seq(n, k1, v1, ..., kn, vn))` over the settings sorted by name. Settings are
    * written as canonical strings by the caller (for example `researchersPerList` -> `1000`).
    */
  def selectionConfigHash(settings: Map[String, String]): String =
    "sha256:" + StableHash.hash(
      "scholarchain:vector-subset-selection",
      settings.size.toString +: settings.toVector.sortBy(_._1).flatMap((k, v) => Vector(k, v))
    )

  /** Refuses a planned subset larger than `cap` or than [[MaxVectors]]. */
  def checkCap(total: Long, cap: Int): Either[ValidationError, Long] =
    if cap < 1 || cap > MaxVectors then
      Left(InvalidField("maxVectors", s"must be in [1, $MaxVectors]"))
    else if total > cap then
      Left(InvalidField("totalVectors", s"$total vectors exceed the subset cap $cap"))
    else Right(total)

  def validate(m: VectorSubsetManifest): Vector[ValidationError] =
    val c = Checks("VectorSubsetManifest")
    c.schema(m.schemaVersion, SchemaVersions.VectorSubset)
    c.matches("sourceEmbeddingRunId", m.sourceEmbeddingRunId, "run ID", IdFormats.RunIdForm)
    c.matches(
      "sourceEmbeddingManifestSha256",
      m.sourceEmbeddingManifestSha256,
      "SHA-256 (64 lower-case hex)",
      IdFormats.Sha256Hex
    )
    c.matches("graphRunId", m.graphRunId, "run ID", IdFormats.RunIdForm)
    c.nonBlank("embeddingModelVersion", m.embeddingModelVersion)
    c.addAll(VectorMetadataContract.validateDimension(m.dimension))
    c.require(m.vectorEncoding == VectorEncoding, "vectorEncoding", s"must be $VectorEncoding")
    c.require(
      m.metadataContract == VectorMetadataV2Contract.Version,
      "metadataContract",
      s"must be ${VectorMetadataV2Contract.Version}"
    )
    c.matches(
      "selectionPolicyVersion",
      m.selectionPolicyVersion,
      "version",
      IdFormats.IdentityVersion.r
    )
    c.matches("selectionConfigHash", m.selectionConfigHash, "sha256 hash", IdFormats.TextHashForm)
    c.require(
      m.maxVectors >= 1 && m.maxVectors <= MaxVectors,
      "maxVectors",
      s"must be in [1, $MaxVectors]"
    )
    c.require(
      m.totalVectors >= 0 && m.totalVectors <= math.min(m.maxVectors, MaxVectors).toLong,
      "totalVectors",
      s"must be at most maxVectors and at most $MaxVectors"
    )
    if Option(m.createdAt).flatMap(s => Try(Instant.parse(s)).toOption).isEmpty then
      c.add(InvalidField("createdAt", "must be an ISO-8601 instant"))
    if m.indexes == null then c.add(BlankField("indexes"))
    else
      c.require(m.indexes.nonEmpty, "indexes", "must list at least one index")
      m.indexes.zipWithIndex.foreach { (ix, i) =>
        val f = s"indexes[$i]"
        if ix == null then c.add(BlankField(f))
        else
          c.matches(
            s"$f.index",
            ix.index,
            "S3 Vectors index name",
            VectorMetadataContract.IndexNameForm
          )
          if ix.documentType == null then c.add(BlankField(s"$f.documentType"))
          c.require(ix.count >= 1, s"$f.count", "must be >= 1")
          Vector(
            ("vectorsFile", ix.vectorsFile, VectorsFileName),
            ("metadataFile", ix.metadataFile, MetadataFileName)
          ).foreach { (name, file, fileName) =>
            if file == null then c.add(BlankField(s"$f.$name"))
            else
              c.require(
                ix.index != null && file.path == s"${ix.index}/$fileName",
                s"$f.$name.path",
                s"must be <index>/$fileName"
              )
              c.matches(
                s"$f.$name.sha256",
                file.sha256,
                "SHA-256 (64 lower-case hex)",
                IdFormats.Sha256Hex
              )
              c.require(file.bytes >= 0, s"$f.$name.bytes", "must be >= 0")
          }
          if ix.vectorsFile != null then
            c.require(
              ix.vectorsFile.bytes == ix.count * m.dimension.toLong * 4L,
              s"$f.vectorsFile.bytes",
              "must be count * dimension * 4 (float32 rows)"
            )
      }
      val present = m.indexes.filter(_ != null)
      c.require(
        present.map(_.index).distinct.size == present.size &&
          present.map(_.documentType).distinct.size == present.size,
        "indexes",
        "indexes and document types must be distinct"
      )
      c.require(
        present.map(_.count).sum == m.totalVectors,
        "totalVectors",
        "must equal the sum of the index counts"
      )
    c.result
