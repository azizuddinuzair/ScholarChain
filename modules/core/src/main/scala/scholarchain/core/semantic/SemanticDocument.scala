package scholarchain.core.semantic

import upickle.default.ReadWriter

import scholarchain.core.config.VectorIndexNames
import scholarchain.core.ids.{IdFormats, TextHash, VectorKey}
import scholarchain.core.model.*
import scholarchain.core.storage.{
  S3Layout,
  S3Location,
  VectorDocumentType,
  VectorMetadata,
  VectorMetadataContract
}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** One rendered semantic document, the unit that is embedded (semantic-document-v1). One chunk per
  * document: the whole rendered text is embedded as one vector.
  *
  * @param index
  *   the S3 Vectors index of `documentType` (configuration,
  *   `scholarchain.storage.s3Vectors.indexes`).
  * @param entityId
  *   the Spark stable ID the document describes: researcher, community, work, path-evidence,
  *   institution, or topic ID.
  * @param windowId
  *   the graph window of the facts the text copies.
  * @param sourceDataset
  *   dataset of the underlying records, stored as vector metadata; one of the datasets in
  *   `provenance.sources`.
  * @param sourceRecordIds
  *   stable IDs of the records the text copies values from: `entityId` first, then the others,
  *   distinct.
  * @param templateVersion
  *   rendering template version (for example `semantic-templates-v1`).
  * @param renderedText
  *   the text that is embedded. It copies values from fact rows only, never computes them.
  * @param textHash
  *   `TextHash.of(renderedText)`.
  * @param graphRunId
  *   the graph run whose fact files the text was rendered from.
  * @param embeddingModelVersion
  *   the embedding model version (for example `voyage-4/1024/float`).
  * @param vectorKey
  *   `VectorKey.of(documentType.wireName, entityId, windowId, embeddingModelVersion, textHash)`.
  * @param provenance
  *   runId = `graphRunId`; promptVersion = `templateVersion`; modelVersion =
  *   `embeddingModelVersion`; policyVersion required (the graph policy).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class SemanticDocument(
    schemaVersion: String,
    index: String,
    documentType: VectorDocumentType,
    entityId: String,
    windowId: String,
    sourceDataset: SourceType,
    sourceRecordIds: Vector[String],
    templateVersion: String,
    renderedText: String,
    textHash: String,
    graphRunId: String,
    embeddingModelVersion: String,
    vectorKey: String,
    provenance: Provenance
) derives ReadWriter

object SemanticDocument:
  given WireContract[SemanticDocument] = WireContract(
    "SemanticDocument",
    SchemaVersions.SemanticDocument,
    true,
    SemanticDocumentContract.validate
  )

/** The semantic-document-v1 contract: construction, validation, the configured-limit checks, and
  * the mapping to the s3-layout-v1 text key and s3-vectors-metadata-v1 metadata.
  */
object SemanticDocumentContract:
  val Version: String = SchemaVersions.SemanticDocument

  /** Embedding model version: ASCII letters, digits, `. _ : / -`, at most the metadata limit. */
  val ModelVersionForm: scala.util.matching.Regex = "[A-Za-z0-9][A-Za-z0-9._:/\\-]*".r

  /** The configured index name of a document type. */
  def indexFor(documentType: VectorDocumentType, names: VectorIndexNames): String =
    documentType match
      case VectorDocumentType.RESEARCHER_PROFILE        => names.researcherProfile
      case VectorDocumentType.COLLABORATION_COMMUNITY   => names.collaborationCommunity
      case VectorDocumentType.PAPER_ABSTRACT            => names.paperAbstract
      case VectorDocumentType.COLLABORATION_PATH        => names.collaborationPath
      case VectorDocumentType.TOPIC_INSTITUTION_SUMMARY => names.topicInstitutionSummary

  /** Builds a validated document; computes `textHash` and `vectorKey` (callers never pass them). */
  def create(
      index: String,
      documentType: VectorDocumentType,
      entityId: String,
      windowId: String,
      sourceDataset: SourceType,
      sourceRecordIds: Vector[String],
      templateVersion: String,
      renderedText: String,
      graphRunId: String,
      embeddingModelVersion: String,
      provenance: Provenance
  ): Either[Vector[ValidationError], SemanticDocument] =
    val textHash = TextHash.of(Option(renderedText).getOrElse(""))
    VectorKey
      .of(
        Option(documentType).map(_.wireName).orNull,
        entityId,
        windowId,
        embeddingModelVersion,
        textHash
      )
      .left
      .map(Vector(_))
      .flatMap { key =>
        val doc = SemanticDocument(
          Version,
          index,
          documentType,
          entityId,
          windowId,
          sourceDataset,
          sourceRecordIds,
          templateVersion,
          renderedText,
          textHash,
          graphRunId,
          embeddingModelVersion,
          key,
          provenance
        )
        val errors = validate(doc)
        if errors.isEmpty then Right(doc) else Left(errors)
      }

  def validate(d: SemanticDocument): Vector[ValidationError] =
    val c = Checks("SemanticDocument")
    c.schema(d.schemaVersion, Version)
    c.matches("index", d.index, "S3 Vectors index name", VectorMetadataContract.IndexNameForm)
    if d.documentType == null then c.add(BlankField("documentType"))
    c.entityId("entityId", d.entityId)
    c.windowId("windowId", d.windowId)
    if d.sourceDataset == null then c.add(BlankField("sourceDataset"))
    if d.sourceRecordIds == null then c.add(BlankField("sourceRecordIds"))
    else
      d.sourceRecordIds.foreach(c.entityId("sourceRecordIds", _))
      c.require(
        d.sourceRecordIds.headOption.contains(d.entityId),
        "sourceRecordIds",
        "must start with entityId"
      )
      c.require(
        d.sourceRecordIds.distinct.size == d.sourceRecordIds.size,
        "sourceRecordIds",
        "must be distinct"
      )
    c.matches("templateVersion", d.templateVersion, "version", IdFormats.IdentityVersion.r)
    c.nonBlank("renderedText", d.renderedText)
    c.matches("textHash", d.textHash, "text hash", IdFormats.TextHashForm)
    if d.renderedText != null && d.textHash != null then
      c.require(
        d.textHash == TextHash.of(d.renderedText),
        "textHash",
        "must be the SHA-256 of renderedText"
      )
    c.matches("graphRunId", d.graphRunId, "run ID", IdFormats.RunIdForm)
    c.matches("embeddingModelVersion", d.embeddingModelVersion, "model version", ModelVersionForm)
    if d.embeddingModelVersion != null then
      c.require(
        d.embeddingModelVersion.length <= VectorMetadataContract.MaxMetadataStringChars,
        "embeddingModelVersion",
        s"must be at most ${VectorMetadataContract.MaxMetadataStringChars} characters"
      )
    if d.documentType != null then
      VectorKey.of(
        d.documentType.wireName,
        d.entityId,
        d.windowId,
        d.embeddingModelVersion,
        d.textHash
      ) match
        case Right(k) if k != d.vectorKey =>
          c.add(StableIdMismatch("vectorKey", String.valueOf(d.vectorKey), k))
        case _ => ()
    c.matches("vectorKey", d.vectorKey, "vector key", IdFormats.VectorKeyForm)
    c.provenance(Version, d.provenance)
    c.policyVersionRequired(d.provenance)
    Option(d.provenance).foreach { p =>
      c.require(p.runId == d.graphRunId, "provenance.runId", "must equal graphRunId")
      c.require(
        p.promptVersion.contains(d.templateVersion),
        "provenance.promptVersion",
        "must equal templateVersion"
      )
      c.require(
        p.modelVersion.contains(d.embeddingModelVersion),
        "provenance.modelVersion",
        "must equal embeddingModelVersion"
      )
      if p.sources != null && d.sourceDataset != null then
        c.require(
          p.sources.exists(s => s != null && s.dataset == d.sourceDataset),
          "sourceDataset",
          "must be one of the datasets in provenance.sources"
        )
    }
    c.result

  /** The configured-limit checks: the text fits `maxRenderedTextChars` (characters are UTF-16 code
    * units, `String.length`) and `index` is the configured index of `documentType`.
    */
  def checkConfigured(
      d: SemanticDocument,
      maxRenderedTextChars: Int,
      names: VectorIndexNames
  ): Vector[ValidationError] =
    Vector(
      Option.when(d.renderedText != null && d.renderedText.length > maxRenderedTextChars)(
        InvalidField("renderedText", s"must be at most $maxRenderedTextChars characters")
      ),
      Option.when(d.documentType != null && d.index != indexFor(d.documentType, names))(
        InvalidField("index", "must be the configured index of documentType")
      )
    ).flatten

  /** Where the text is stored (s3-layout-v1, RAG bucket): `texts/<index>/run_id=<graph run
    * hex>/<sha256 hex>.json`. Keyed by the graph run, so a resumed or repeated embedding run writes
    * the same text to the same key.
    */
  def textLocation(d: SemanticDocument): Either[Vector[ValidationError], S3Location] =
    S3Layout.semanticTextKey(d.index, d.graphRunId, d.textHash)

  /** The s3-vectors-metadata-v1 metadata of this document's vector, validated; `textS3Uri` points
    * at [[textLocation]] in `ragBucket`, and `runId` is the embedding run that wrote the vector.
    */
  def vectorMetadata(
      d: SemanticDocument,
      ragBucket: String,
      embeddingRunId: String
  ): Either[Vector[ValidationError], VectorMetadata] =
    textLocation(d).flatMap { loc =>
      val m = VectorMetadata(
        d.entityId,
        d.windowId,
        d.documentType,
        d.sourceDataset,
        d.embeddingModelVersion,
        d.textHash,
        loc.uri(ragBucket),
        embeddingRunId
      )
      val errors =
        VectorMetadataContract.validateRecord(d.vectorKey, m, VectorMetadataContract.MinDimension)
      if errors.isEmpty then Right(m) else Left(errors)
    }
