package scholarchain.core.storage

import scholarchain.core.config.ConfigRanges
import scholarchain.core.ids.{IdFormats, VectorKey}
import scholarchain.core.model.SourceType
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** Metadata stored with one vector (s3-vectors-metadata-v2). Identical to [[VectorMetadata]]
  * (s3-vectors-metadata-v1) except that the non-filterable `textS3Uri` is replaced by the
  * non-filterable `textKey`: the object key only, never a bucket. The bucket comes from
  * configuration (`scholarchain.storage.ragBucket`) when the text is read, so no bucket name is
  * stored in vector metadata.
  *
  * @param textKey
  *   the RAG-bucket object key of the text, `texts/<index>/run_id=<graph run hex>/<text hash
  *   hex>.json` ([[S3Layout.semanticTextKey]]).
  */
final case class VectorMetadataV2(
    entityId: String,
    windowId: String,
    documentType: VectorDocumentType,
    sourceDataset: SourceType,
    embeddingModelVersion: String,
    textHash: String,
    textKey: String,
    runId: String
):
  def filterable: Vector[(String, String)] = Vector(
    "entityId" -> entityId,
    "windowId" -> windowId,
    "documentType" -> Option(documentType).map(_.wireName).orNull,
    "sourceDataset" -> Option(sourceDataset).map(_.toString).orNull,
    "embeddingModelVersion" -> embeddingModelVersion
  )

  def nonFilterable: Vector[(String, String)] = Vector(
    "textHash" -> textHash,
    "textKey" -> textKey,
    "runId" -> runId
  )

  def all: Vector[(String, String)] = filterable ++ nonFilterable

/** The s3-vectors-metadata-v2 contract and the v1-to-v2 conversion rule.
  *
  * Keys: filterable `entityId`, `windowId`, `documentType`, `sourceDataset`,
  * `embeddingModelVersion` (as in v1); non-filterable `textHash`, `textKey`, `runId`. Every value
  * is a string of at most 256 characters. The vector key is computed exactly as in v1
  * (`VectorKey.of(documentType, entityId, windowId, embeddingModelVersion, textHash)`), so a
  * converted vector keeps its key.
  *
  * `textKey` rules: not an URI (no `s3://` prefix, no `://`), exactly the semantic text layout
  * `texts/<index>/run_id=<64 hex>/<64 hex>.json`, its file name is the text hash, and it contains
  * no known bucket name.
  *
  * Conversion rule ([[fromV1]], [[convertAll]]): parse `textS3Uri` as `s3://<bucket>/<key>`; the
  * bucket must equal the configured RAG bucket; a batch must name exactly one bucket (a mix is
  * refused); `textKey` is `<key>`; the converted record must validate as v2. Every other field is
  * copied unchanged, and no vector is re-embedded.
  */
object VectorMetadataV2Contract:
  val Version: String = StorageContractVersions.S3VectorsMetadataV2

  val FilterableKeys: Vector[String] = VectorMetadataContract.FilterableKeys
  val NonFilterableKeys: Vector[String] = Vector("textHash", "textKey", "runId")
  val AllKeys: Vector[String] = FilterableKeys ++ NonFilterableKeys

  /** `texts/<index>/run_id=<64 hex>/<64 hex>.json`; groups: index, run hex, text hash hex. */
  val TextKeyForm: scala.util.matching.Regex =
    "texts/([a-z0-9][a-z0-9.\\-]{1,61}[a-z0-9])/run_id=([0-9a-f]{64})/([0-9a-f]{64})\\.json".r

  private val S3Uri = "s3://([^/]+)/(.+)".r

  /** `(bucket, key)` of an `s3://<bucket>/<key>` URI. */
  def parseS3Uri(uri: String): Option[(String, String)] =
    Option(uri).collect { case S3Uri(b, k) => (b, k) }

  /** The textKey rules. `expectedIndex`, when given, must be the key's index segment.
    * `knownBuckets` are bucket names the key must not contain (case-insensitive), for example the
    * configured RAG bucket.
    */
  def validateTextKey(
      key: String,
      expectedIndex: Option[String],
      textHash: String,
      knownBuckets: Set[String]
  ): Vector[ValidationError] =
    if key == null || key.trim.isEmpty then Vector(BlankField("textKey"))
    else if key.toLowerCase(java.util.Locale.ROOT).startsWith("s3://") || key.contains("://") then
      Vector(InvalidField("textKey", "must be an object key, not a URI (no s3:// and no bucket)"))
    else if key.length > VectorMetadataContract.MaxMetadataStringChars then
      Vector(
        InvalidField(
          "textKey",
          s"must be at most ${VectorMetadataContract.MaxMetadataStringChars} characters"
        )
      )
    else
      val lower = key.toLowerCase(java.util.Locale.ROOT)
      val bucketErrors = knownBuckets.toVector.sorted
        .collect {
          case b
              if b != null && b.trim.nonEmpty && lower.contains(
                b.toLowerCase(java.util.Locale.ROOT)
              ) =>
            InvalidField("textKey", "must not contain a bucket name")
        }
        .take(1)
      val formErrors = key match
        case TextKeyForm(index, _, hashHex) =>
          Vector(
            Option.when(expectedIndex.exists(_ != index))(
              InvalidField("textKey", "its index segment must be the vector's index")
            ),
            Option.when(textHash == null || textHash != s"sha256:$hashHex")(
              InvalidField("textKey", "its file name must be the text hash")
            )
          ).flatten
        case _ =>
          Vector(
            InvalidField(
              "textKey",
              "must be texts/<index>/run_id=<64 hex>/<text hash hex>.json"
            )
          )
      bucketErrors ++ formErrors

  /** Validates v2 metadata (value forms, lengths, sizes, and the textKey rules). */
  def validate(
      m: VectorMetadataV2,
      knownBuckets: Set[String] = Set.empty
  ): Vector[ValidationError] =
    val nulls = m.all.collect { case (k, v) if v == null || v.trim.isEmpty => BlankField(k) }
    if nulls.nonEmpty then nulls
    else
      val long = m.all.collect {
        case (k, v) if v.length > VectorMetadataContract.MaxMetadataStringChars =>
          InvalidField(
            k,
            s"must be at most ${VectorMetadataContract.MaxMetadataStringChars} characters"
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
        Option.when(!IdFormats.RunIdForm.matches(m.runId))(
          MalformedStableId("runId", m.runId, "run ID")
        )
      ).flatten
      val sizes = Vector(
        Option.when(
          VectorMetadataContract.jsonBytes(m.filterable) >
            VectorMetadataContract.MaxFilterableMetadataBytes
        )(InvalidField("metadata", "filterable metadata is too large")),
        Option.when(
          VectorMetadataContract.jsonBytes(m.all) > VectorMetadataContract.MaxTotalMetadataBytes
        )(InvalidField("metadata", "total metadata is too large"))
      ).flatten
      long ++ forms ++ sizes ++ validateTextKey(m.textKey, None, m.textHash, knownBuckets)

  /** The vector key (same formula as v1). */
  def keyOf(m: VectorMetadataV2): Either[ValidationError, String] =
    VectorKey.of(
      Option(m.documentType).map(_.wireName).orNull,
      m.entityId,
      m.windowId,
      m.embeddingModelVersion,
      m.textHash
    )

  /** Validates a whole vector record: key equals [[keyOf]], metadata, and dimension. */
  def validateRecord(
      key: String,
      m: VectorMetadataV2,
      dimension: Int,
      knownBuckets: Set[String] = Set.empty
  ): Vector[ValidationError] =
    val keyErrors = keyOf(m) match
      case Left(e)              => Vector(e)
      case Right(k) if k != key => Vector(StableIdMismatch("key", String.valueOf(key), k))
      case Right(_)             => Vector.empty
    keyErrors ++ validate(m, knownBuckets) ++ VectorMetadataContract.validateDimension(dimension)

  private def bucketCheck(expectedBucket: String): Vector[ValidationError] =
    if expectedBucket == null || !expectedBucket.matches(ConfigRanges.BucketNameForm) then
      Vector(
        InvalidField(
          "storage.ragBucket",
          "the configured RAG bucket is required for the v1-to-v2 conversion (set " +
            "SCHOLARCHAIN_RAG_BUCKET)"
        )
      )
    else Vector.empty

  /** Converts one v1 record: strips `s3://<bucket>/` from `textS3Uri`, refusing any bucket other
    * than `expectedBucket` (the configured RAG bucket).
    */
  def fromV1(
      v1: VectorMetadata,
      expectedBucket: String
  ): Either[Vector[ValidationError], VectorMetadataV2] =
    val configErrors = bucketCheck(expectedBucket)
    if configErrors.nonEmpty then Left(configErrors)
    else
      val v1Errors = VectorMetadataContract.validate(v1)
      if v1Errors.nonEmpty then Left(v1Errors)
      else
        parseS3Uri(v1.textS3Uri) match
          case None => Left(Vector(InvalidField("textS3Uri", "must be s3://<bucket>/<key>")))
          case Some((bucket, _)) if bucket != expectedBucket =>
            Left(
              Vector(
                InvalidField(
                  "textS3Uri",
                  "names a bucket other than the configured RAG bucket (storage.ragBucket); " +
                    "conversion refused"
                )
              )
            )
          case Some((_, key)) =>
            val v2 = VectorMetadataV2(
              v1.entityId,
              v1.windowId,
              v1.documentType,
              v1.sourceDataset,
              v1.embeddingModelVersion,
              v1.textHash,
              key,
              v1.runId
            )
            val errors = validate(v2, Set(expectedBucket))
            if errors.nonEmpty then Left(errors) else Right(v2)

  /** Converts a batch. Refuses a batch whose URIs name more than one bucket (a mix), any bucket
    * other than `expectedBucket`, or any record that fails [[fromV1]]. Order is kept.
    */
  def convertAll(
      v1s: Vector[VectorMetadata],
      expectedBucket: String
  ): Either[Vector[ValidationError], Vector[VectorMetadataV2]] =
    val configErrors = bucketCheck(expectedBucket)
    if configErrors.nonEmpty then Left(configErrors)
    else
      val buckets =
        v1s.flatMap(m => parseS3Uri(Option(m).map(_.textS3Uri).orNull).map(_._1)).distinct
      if buckets.size > 1 then
        Left(
          Vector(
            InvalidField(
              "textS3Uri",
              s"the batch names ${buckets.size} different buckets; a mix of buckets is refused"
            )
          )
        )
      else
        v1s.zipWithIndex.foldLeft[Either[Vector[ValidationError], Vector[VectorMetadataV2]]](
          Right(Vector.empty)
        ) { case (acc, (m, i)) =>
          acc.flatMap(done =>
            fromV1(m, expectedBucket) match
              case Right(v2) => Right(done :+ v2)
              case Left(es)  => Left(es.map(e => InvalidField(s"records[$i]", e.message)))
          )
        }

  /** Reads v2 metadata from its key/value pairs (for example one metadata JSON object). Unknown or
    * missing keys are refused; a v1 object (with `textS3Uri`) is refused with a pointer to
    * [[fromV1]].
    */
  def fromPairs(pairs: Map[String, String]): Either[Vector[ValidationError], VectorMetadataV2] =
    if pairs.contains("textS3Uri") then
      Left(Vector(InvalidField("textS3Uri", "is v1 metadata; convert it with fromV1")))
    else
      val missing = AllKeys.filterNot(pairs.contains).map(BlankField(_))
      val unknown = pairs.keySet
        .diff(AllKeys.toSet)
        .toVector
        .sorted
        .map(k => InvalidField(k, "is not an s3-vectors-metadata-v2 key"))
      if missing.nonEmpty || unknown.nonEmpty then Left(missing ++ unknown)
      else
        val docType = VectorDocumentType.fromWireName(pairs("documentType"))
        val source = SourceType.values.find(_.toString == pairs("sourceDataset"))
        val m = VectorMetadataV2(
          pairs("entityId"),
          pairs("windowId"),
          docType.orNull,
          source.orNull,
          pairs("embeddingModelVersion"),
          pairs("textHash"),
          pairs("textKey"),
          pairs("runId")
        )
        val enumErrors =
          docType.fold(Vector(InvalidField("documentType", "unknown document type")))(_ =>
            Vector()
          ) ++
            source.fold(Vector(InvalidField("sourceDataset", "unknown source dataset")))(_ =>
              Vector()
            )
        val errors = if enumErrors.nonEmpty then enumErrors else validate(m)
        if errors.nonEmpty then Left(errors) else Right(m)
