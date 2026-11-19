package scholarchain.rag.semantic

import java.io.{BufferedReader, InputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.HexFormat

import scala.collection.mutable
import scala.util.Using
import scala.util.control.NonFatal

import scholarchain.core.config.VectorIndexNames
import scholarchain.core.model.Provenance
import scholarchain.core.semantic.*
import scholarchain.core.storage.VectorDocumentType
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.embedding.DocumentSource

/** A fact-file set (fact-file-v1) whose manifest and files were verified: the manifest is valid,
  * names the requested graph run, and every file has the size and SHA-256 the manifest records.
  *
  * @param runDir
  *   `<fact-file root>/run=<graph run hex>/`.
  * @param manifestSha256
  *   SHA-256 (lower-case hex) of the manifest file bytes (an input of the embedding run ID).
  */
final case class FactFileSet(
    runDir: Path,
    manifest: FactFilesManifest,
    manifestSha256: String
):
  def graphRunId: String = manifest.graphRunId

  def fileOf(t: VectorDocumentType): Path =
    runDir.resolve(FactFilesLayout.fileName(t))

  def rowCount(t: VectorDocumentType): Long =
    manifest.files.find(_.documentType == t).map(_.rowCount).getOrElse(0L)

object FactFileSet:
  private def sha256Hex(in: InputStream): String =
    val d = MessageDigest.getInstance("SHA-256")
    val buf = new Array[Byte](1 << 20)
    var n = in.read(buf)
    while n >= 0 do
      if n > 0 then d.update(buf, 0, n)
      n = in.read(buf)
    HexFormat.of().formatHex(d.digest())

  def sha256Hex(p: Path): String = Using.resource(Files.newInputStream(p))(sha256Hex)

  /** Opens and verifies the fact files of `graphRunId` under `factFileRoot`. Reads every byte once
    * (to check SHA-256); writes nothing.
    */
  def open(factFileRoot: Path, graphRunId: String): Either[Vector[String], FactFileSet] =
    val root = factFileRoot.toAbsolutePath.normalize
    val runDir = root.resolve(FactFilesLayout.runDir(Option(graphRunId).getOrElse(""))).normalize
    val manifestPath = runDir.resolve(FactFilesLayout.ManifestFileName)
    if graphRunId == null || !graphRunId.startsWith("sc:run:") then
      Left(Vector("the graph run ID must be sc:run:<hex>"))
    else if !runDir.startsWith(root) || runDir == root then
      Left(Vector("the graph run directory must lie under the fact-file root"))
    else if !Files.isRegularFile(manifestPath) then Left(Vector(s"$manifestPath does not exist"))
    else
      try
        val bytes = Files.readAllBytes(manifestPath)
        val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        Wire
          .decode[FactFilesManifest](new String(bytes, StandardCharsets.UTF_8))
          .left
          .map(es => es.map(e => s"$manifestPath: ${e.message}"))
          .flatMap { m =>
            val problems = mutable.ArrayBuffer.empty[String]
            if m.graphRunId != graphRunId then
              problems += s"the manifest names graph run ${m.graphRunId}, not $graphRunId"
            m.files.foreach { f =>
              val p = root.resolve(f.path).normalize
              if !p.startsWith(runDir) then problems += s"${f.path} lies outside $runDir"
              else if !Files.isRegularFile(p) then problems += s"$p does not exist"
              else if Files.size(p) != f.bytes then
                problems += s"$p has ${Files.size(p)} bytes, the manifest records ${f.bytes}"
              else if sha256Hex(p) != f.sha256 then
                problems += s"$p does not have the SHA-256 the manifest records"
            }
            if problems.nonEmpty then Left(problems.toVector)
            else Right(FactFileSet(runDir, m, sha))
          }
      catch case NonFatal(e) => Left(Vector(s"reading the fact files failed: ${e.getMessage}"))

/** Rendering statistics of one traversal of a [[FactFileDocumentSource]]. */
final class RenderStats:
  val documents: mutable.LinkedHashMap[String, Long] = mutable.LinkedHashMap.empty
  var characters: Long = 0L
  var maxCharacters: Int = 0
  var listsShortened: Long = 0L
  val fieldCapUsed: mutable.TreeMap[Int, Long] = mutable.TreeMap.empty
  var identityUncertain: Long = 0L
  var auditedDocuments: Long = 0L
  var auditViolations: Long = 0L
  val auditSamples: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty

  /** Sample rendered texts for human review: (document type, entity ID, text). */
  val textSamples: mutable.ArrayBuffer[(String, String, String)] = mutable.ArrayBuffer.empty

  def toJson: ujson.Obj = ujson.Obj(
    "documents" -> ujson.Obj.from(documents.map((k, v) => k -> ujson.Num(v.toDouble))),
    "characters" -> characters.toDouble,
    "maxCharacters" -> maxCharacters,
    "listsShortened" -> listsShortened.toDouble,
    "fieldCapUsed" -> ujson.Obj.from(
      fieldCapUsed.map((k, v) => k.toString -> ujson.Num(v.toDouble))
    ),
    "identityUncertainProfiles" -> identityUncertain.toDouble,
    "numberAudit" -> ujson.Obj(
      "documentsAudited" -> auditedDocuments.toDouble,
      "documentsWithUnsupportedNumbers" -> auditViolations.toDouble,
      "samples" -> ujson.Arr.from(auditSamples.map(ujson.Str(_)))
    )
  )

/** A row that could not be turned into a document. Rendering stops at the first such row, before
  * the batch runner makes any request (its check pass traverses the source first).
  */
final class FactRowException(message: String) extends RuntimeException(message)

/** The semantic documents of a verified fact-file set, rendered with [[SemanticTemplates]] in
  * document-type order and, within a file, in the file's entityId order. Deterministic: every
  * traversal yields the same documents in the same order (the batch runner traverses twice).
  *
  * Each row is decoded and validated with its fact-file-v1 contract (fail closed), and must carry
  * the set's graph run, its selected window, and its file's document type, in strictly ascending
  * entityId order.
  *
  * @param audit
  *   when true, every text is also checked with [[RenderAudit]] (statistics only).
  * @param samplesPerType
  *   rendered texts kept in the statistics for human review: the first `samplesPerType` of each
  *   document type, plus (when positive) the first researcher profile with uncertain identity.
  */
final class FactFileDocumentSource(
    set: FactFileSet,
    indexNames: VectorIndexNames,
    embeddingModelVersion: String,
    maxRenderedTextChars: Int,
    audit: Boolean,
    samplesPerType: Int = 0
) extends DocumentSource:
  @volatile private var last: RenderStats = RenderStats()

  /** Statistics of the most recent complete or partial traversal. */
  def stats: RenderStats = last

  def withDocuments[A](f: Iterator[SemanticDocument] => A): A =
    val s = RenderStats()
    last = s
    Using.Manager { use =>
      val parts = VectorDocumentType.values.toVector.map { t =>
        val reader = use(Files.newBufferedReader(set.fileOf(t), StandardCharsets.UTF_8))
        rows(t, reader, s)
      }
      f(parts.iterator.flatten)
    }.get

  private def rows(t: VectorDocumentType, reader: BufferedReader, s: RenderStats) =
    var previous: String = null
    var lineNo = 0L
    Iterator.continually(reader.readLine()).takeWhile(_ != null).map { line =>
      lineNo += 1
      val where = s"${FactFilesLayout.fileName(t)} line $lineNo"
      val row = FactFileDocumentSource
        .decode(t, line)
        .fold(e => throw FactRowException(s"$where: $e"), identity)
      if previous != null && row.entityId.compareTo(previous) <= 0 then
        throw FactRowException(s"$where: rows are not in strictly ascending entityId order")
      previous = row.entityId
      if row.windowId != set.manifest.selectedWindowId then
        throw FactRowException(s"$where: windowId is not the selected window")
      if Option(row.provenance).map(_.runId).orNull != set.graphRunId then
        throw FactRowException(s"$where: provenance.runId is not the fact files' graph run")
      val rendered = SemanticTemplates
        .render(row, maxRenderedTextChars)
        .fold(e => throw FactRowException(s"$where: $e"), identity)
      val doc = FactFileDocumentSource
        .document(row, rendered, indexNames, embeddingModelVersion, set.graphRunId)
        .fold(e => throw FactRowException(s"$where: ${e.mkString("; ")}"), identity)
      s.documents.updateWith(t.wireName)(c => Some(c.getOrElse(0L) + 1L))
      s.characters += rendered.text.length
      s.maxCharacters = math.max(s.maxCharacters, rendered.text.length)
      if rendered.listsShortened then s.listsShortened += 1
      s.fieldCapUsed.updateWith(rendered.fieldCap)(c => Some(c.getOrElse(0L) + 1L))
      if samplesPerType > 0 then
        val firstUncertain = rendered.identityUncertain && s.identityUncertain == 0
        if s.documents(t.wireName) <= samplesPerType || firstUncertain then
          s.textSamples += ((t.wireName, row.entityId, rendered.text))
      if rendered.identityUncertain then s.identityUncertain += 1
      if audit then
        s.auditedDocuments += 1
        val bad = RenderAudit.unsupportedTokens(rendered.text, ujson.read(line))
        if bad.nonEmpty then
          s.auditViolations += 1
          if s.auditSamples.size < 20 then
            s.auditSamples += s"${row.entityId}: ${bad.take(5).mkString(", ")}"
      doc
    }

object FactFileDocumentSource:
  /** Decodes and validates one fact-file line of document type `t`. */
  def decode(t: VectorDocumentType, line: String): Either[String, FactRow] =
    def msg(es: Vector[scholarchain.core.validation.ValidationError]) =
      es.map(_.message).mkString("; ")
    t match
      case VectorDocumentType.RESEARCHER_PROFILE =>
        Wire.decode[ResearcherFactRow](line).left.map(msg).map(FactRow.Researcher(_))
      case VectorDocumentType.COLLABORATION_COMMUNITY =>
        Wire.decode[CommunityFactRow](line).left.map(msg).map(FactRow.Community(_))
      case VectorDocumentType.PAPER_ABSTRACT =>
        Wire.decode[WorkFactRow](line).left.map(msg).map(FactRow.Paper(_))
      case VectorDocumentType.COLLABORATION_PATH =>
        Wire.decode[PathFactRow](line).left.map(msg).map(FactRow.Path(_))
      case VectorDocumentType.TOPIC_INSTITUTION_SUMMARY =>
        Wire.decode[TopicInstitutionFactRow](line).left.map(msg).map(FactRow.TopicInstitution(_))

  /** The validated semantic document of a rendered row. */
  def document(
      row: FactRow,
      rendered: Rendered,
      indexNames: VectorIndexNames,
      embeddingModelVersion: String,
      graphRunId: String
  ): Either[Vector[String], SemanticDocument] =
    val p = row.provenance
    SemanticDocumentContract
      .create(
        SemanticDocumentContract.indexFor(row.documentType, indexNames),
        row.documentType,
        row.entityId,
        row.windowId,
        rendered.sourceDataset,
        rendered.sourceRecordIds,
        SemanticTemplates.Version,
        rendered.text,
        graphRunId,
        embeddingModelVersion,
        Provenance(
          p.sources,
          graphRunId,
          p.policyVersion,
          Some(embeddingModelVersion),
          Some(SemanticTemplates.Version),
          SchemaVersions.SemanticDocument
        )
      )
      .left
      .map(_.map(_.message))

  /** Renders one row into its document (decode, render, contract). */
  def renderRow(
      t: VectorDocumentType,
      line: String,
      indexNames: VectorIndexNames,
      embeddingModelVersion: String,
      graphRunId: String,
      maxRenderedTextChars: Int
  ): Either[Vector[String], SemanticDocument] =
    for
      row <- decode(t, line).left.map(Vector(_))
      r <- SemanticTemplates.render(row, maxRenderedTextChars).left.map(Vector(_))
      d <- document(row, r, indexNames, embeddingModelVersion, graphRunId)
    yield d
