package scholarchain.core.storage

import java.nio.charset.StandardCharsets

import scholarchain.core.ids.{IdFormats, VectorKey}
import scholarchain.core.model.SourceType
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** Semantic document types, one per vector index (index names come from configuration,
  * `scholarchain.storage.s3Vectors.indexes.*`).
  */
enum VectorDocumentType(val wireName: String):
  case RESEARCHER_PROFILE extends VectorDocumentType("researcher-profile")
  case COLLABORATION_COMMUNITY extends VectorDocumentType("collaboration-community")
  case PAPER_ABSTRACT extends VectorDocumentType("paper-abstract")
  case COLLABORATION_PATH extends VectorDocumentType("collaboration-path")
  case TOPIC_INSTITUTION_SUMMARY extends VectorDocumentType("topic-institution-summary")

object VectorDocumentType:
  def fromWireName(name: String): Option[VectorDocumentType] = values.find(_.wireName == name)

  /** JSON form (fact-file-v1, semantic-document-v1, embedding records): the wire name, the same
    * string vector metadata and vector keys use (for example `researcher-profile`).
    */
  given upickle.default.ReadWriter[VectorDocumentType] =
    upickle.default
      .readwriter[String]
      .bimap[VectorDocumentType](
        _.wireName,
        s =>
          fromWireName(s).getOrElse(
            throw new IllegalArgumentException("unknown document type")
          )
      )

/** Metadata stored with one vector (s3-vectors-metadata-v1). Compact references only: the text
  * itself lives in ordinary S3 at `textS3Uri` (RAG bucket, [[S3Layout.semanticTextKey]]).
  *
  * @param entityId
  *   the researcher, community, work, path-evidence, topic, or institution ID the vector describes.
  * @param windowId
  *   the graph window of the facts the text was built from.
  * @param sourceDataset
  *   source dataset of the underlying records.
  * @param embeddingModelVersion
  *   embedding model ID and version.
  * @param textHash
  *   `sha256:<hex>` of the embedded text.
  * @param textS3Uri
  *   where the text is stored.
  * @param runId
  *   the run that produced the vector.
  */
final case class VectorMetadata(
    entityId: String,
    windowId: String,
    documentType: VectorDocumentType,
    sourceDataset: SourceType,
    embeddingModelVersion: String,
    textHash: String,
    textS3Uri: String,
    runId: String
):
  /** Filterable metadata keys and values. */
  def filterable: Vector[(String, String)] = Vector(
    "entityId" -> entityId,
    "windowId" -> windowId,
    "documentType" -> Option(documentType).map(_.wireName).orNull,
    "sourceDataset" -> Option(sourceDataset).map(_.toString).orNull,
    "embeddingModelVersion" -> embeddingModelVersion
  )

  /** Non-filterable metadata keys and values (declared at index creation). */
  def nonFilterable: Vector[(String, String)] = Vector(
    "textHash" -> textHash,
    "textS3Uri" -> textS3Uri,
    "runId" -> runId
  )

  def all: Vector[(String, String)] = filterable ++ nonFilterable

/** The S3 Vectors key and metadata contract (s3-vectors-metadata-v1), for Phase 8.
  *
  * Vector key: `VectorKey.of(documentType, entityId, windowId, embeddingModelVersion, textHash)`,
  * so one key always names one text embedded by one model.
  *
  * Metadata keys: filterable `entityId`, `windowId`, `documentType`, `sourceDataset`,
  * `embeddingModelVersion`; non-filterable `textHash`, `textS3Uri`, `runId` (these three are the
  * index's declared non-filterable keys). Every value is a string of at most
  * [[MaxMetadataStringChars]] characters: long text never goes into metadata. Exact counts, paths,
  * components, communities, and bridge metrics never come from vectors.
  *
  * Service limits (AWS documentation, checked 2026-11-17; re-verify in the AWS window): PutVectors
  * takes at most 500 vectors and a request payload of at most 20 MiB; filterable metadata is at
  * most 2 KB and total metadata at most 40 KB per vector; an index declares at most 10
  * non-filterable metadata keys; dimension is 1 to 4,096; QueryVectors top-K is at most 30 (the
  * documented limit when checked; it may have been raised). Metadata size is measured here as the
  * UTF-8 bytes of the canonical JSON object of the keys and values, an over-estimate of the
  * service's own count.
  */
object VectorMetadataContract:
  val Version: String = StorageContractVersions.S3VectorsMetadata
  val MaxFilterableMetadataBytes: Int = 2048
  val MaxTotalMetadataBytes: Int = 40 * 1024
  val MaxNonFilterableKeys: Int = 10
  val MinDimension: Int = 1
  val MaxDimension: Int = 4096
  val MaxPutVectorsBatch: Int = 500
  val MaxPutVectorsPayloadBytes: Long = 20L * 1024 * 1024
  val MaxTopK: Int = 30

  /** Contract rule (not a service limit): the longest metadata string value. */
  val MaxMetadataStringChars: Int = 256

  val FilterableKeys: Vector[String] =
    Vector("entityId", "windowId", "documentType", "sourceDataset", "embeddingModelVersion")
  val NonFilterableKeys: Vector[String] = Vector("textHash", "textS3Uri", "runId")

  /** S3 Vectors index names: 3 to 63 characters, lower-case letters, digits, '-', and '.'. */
  val IndexNameForm: scala.util.matching.Regex = "[a-z0-9][a-z0-9.\\-]{1,61}[a-z0-9]".r

  private val S3UriForm = "s3://[a-z0-9][a-z0-9.\\-]{1,61}[a-z0-9]/.+".r

  def jsonBytes(pairs: Seq[(String, String)]): Int =
    ujson
      .write(ujson.Obj.from(pairs.map((k, v) => k -> ujson.Str(String.valueOf(v)))))
      .getBytes(StandardCharsets.UTF_8)
      .length

  def validate(m: VectorMetadata): Vector[ValidationError] =
    val nulls = m.all.collect { case (k, v) if v == null || v.trim.isEmpty => BlankField(k) }
    if nulls.nonEmpty then nulls
    else
      val long = m.all.collect {
        case (k, v) if v.length > MaxMetadataStringChars =>
          InvalidField(
            k,
            s"must be at most $MaxMetadataStringChars characters (long text goes to S3)"
          )
      }
      val forms = Vector(
        Option.when(!IdFormats.isEntityId(m.entityId))(
          MalformedStableId("entityId", m.entityId, "entity ID")
        ),
        Option.when(!IdFormats.WindowIdForm.matches(m.windowId))(
          MalformedStableId("windowId", m.windowId, "window ID")
        ),
        Option.when(!IdFormats.TextHashForm.matches(m.textHash))(
          MalformedStableId("textHash", m.textHash, "text hash")
        ),
        Option.when(!S3UriForm.matches(m.textS3Uri))(
          InvalidField("textS3Uri", "must be s3://<bucket>/<key>")
        ),
        Option.when(!IdFormats.RunIdForm.matches(m.runId))(
          MalformedStableId("runId", m.runId, "run ID")
        )
      ).flatten
      val sizes = Vector(
        Option.when(jsonBytes(m.filterable) > MaxFilterableMetadataBytes)(
          InvalidField(
            "metadata",
            s"filterable metadata must be at most $MaxFilterableMetadataBytes bytes"
          )
        ),
        Option.when(jsonBytes(m.all) > MaxTotalMetadataBytes)(
          InvalidField("metadata", s"total metadata must be at most $MaxTotalMetadataBytes bytes")
        )
      ).flatten
      long ++ forms ++ sizes

  def validateDimension(dimension: Int): Vector[ValidationError] =
    if dimension >= MinDimension && dimension <= MaxDimension then Vector.empty
    else Vector(InvalidField("dimension", s"must be in [$MinDimension, $MaxDimension]"))

  /** The vector key of a vector with this metadata. */
  def keyOf(m: VectorMetadata): Either[ValidationError, String] =
    VectorKey.of(
      Option(m.documentType).map(_.wireName).orNull,
      m.entityId,
      m.windowId,
      m.embeddingModelVersion,
      m.textHash
    )

  /** Validates a whole vector record: key equals [[keyOf]], metadata, and dimension. */
  def validateRecord(key: String, m: VectorMetadata, dimension: Int): Vector[ValidationError] =
    val keyErrors = keyOf(m) match
      case Left(e)              => Vector(e)
      case Right(k) if k != key => Vector(StableIdMismatch("key", String.valueOf(key), k))
      case Right(_)             => Vector.empty
    keyErrors ++ validate(m) ++ validateDimension(dimension)
