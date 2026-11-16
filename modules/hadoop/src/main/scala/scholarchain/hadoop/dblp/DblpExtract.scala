package scholarchain.hadoop.dblp

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, Charset, CodingErrorAction}

import scala.util.Try

import scholarchain.core.ids.{MentionId, Orcid, WorkId}
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.entityresolution.ids.Identifiers
import scholarchain.entityresolution.names.Names
import scholarchain.entityresolution.titles.Titles
import scholarchain.hadoop.common.{RawText, Rejects}

/** Fixed values of one extraction task. */
final case class ExtractContext(
    stageId: String,
    runId: String,
    snapshot: String,
    retainedTypes: Set[String],
    policyVersion: String
)

/** A venue name seen on one DBLP work. */
final case class VenueSighting(venueId: String, name: String, dblpKey: String)

/** Result of extracting one DBLP record. */
enum ExtractOutcome:
  case Accepted(work: WorkRecord, json: String, venue: Option[VenueSighting], notes: Vector[String])
  case Rejected(reject: RejectRecord, schemaFailure: Boolean, missingKey: Boolean)

/** DBLP record -> WorkRecord. Pure: no Hadoop, no shared state. Names and titles are normalized
  * only by the `entityResolution` functions; identifiers only by `core` and `entityResolution`.
  */
object DblpExtract:
  private val KeyAttr = """\bkey\s*=\s*"([^"]*)"""".r
  private val Year = "\\d{4}".r
  private val DoiHost = "(?i)^https?://(dx\\.)?doi\\.org/.+".r
  private val ArxivHost = "(?i)^https?://(www\\.)?arxiv\\.org/abs/.+".r

  /** Decodes record bytes strictly in the declared encoding. */
  def decode(bytes: Array[Byte], encoding: String): Either[String, String] =
    Try(Charset.forName(encoding)).toEither.left
      .map(_ => s"unsupported declared encoding '$encoding'")
      .flatMap { cs =>
        val decoder = cs
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
        try Right(decoder.decode(ByteBuffer.wrap(bytes)).toString)
        catch case e: CharacterCodingException => Left(s"invalid $encoding bytes: $e")
      }

  def extract(
      rec: DblpRecordWritable,
      parser: DblpRecordParser,
      ctx: ExtractContext
  ): ExtractOutcome = extractRaw(rec, parser, ctx)._1

  /** [[extract]], with the raw source record text the outcome was read from: the record decoded in
    * its declared encoding (or leniently, when strict decoding failed or was not reached). This is
    * the text whose `TextHash` is a reject's `rawHash`, also for a duplicate-record reject made
    * later from an accepted record.
    */
  def extractRaw(
      rec: DblpRecordWritable,
      parser: DblpRecordParser,
      ctx: ExtractContext
  ): (ExtractOutcome, String) =
    val lenient = new String(rec.bytes, DblpInput.lenientCharset(rec.encoding))
    val key = KeyAttr.findFirstMatchIn(lenient.take(2048)).map(_.group(1))
    def reject(
        reason: RejectReason,
        detail: String,
        raw: String = lenient,
        schemaFailure: Boolean = false,
        missingKey: Boolean = false
    ): (ExtractOutcome, String) =
      // A too-large record's `bytes` hold only its first bytes: its excerpt comes from them, but
      // its rawHash is the reader's hash of the complete record (review H3), never a prefix hash.
      val rawText = rec.fullHash match
        case Some(h) => RawText.of(raw).copy(hash = Some(h))
        case None    => RawText.of(raw)
      ExtractOutcome.Rejected(
        Rejects.withRaw(
          ctx.stageId,
          SourceType.DBLP,
          key,
          Some(rec.inputName),
          Some(rec.offset),
          reason,
          detail,
          rawText,
          ctx.runId,
          ctx.snapshot
        ),
        schemaFailure,
        missingKey
      ) -> raw
    if rec.truncated && rec.unterminated then
      reject(
        RejectReason.MALFORMED_XML,
        s"unterminated record: the next top-level record started after ${rec.size} bytes of " +
          s"<${rec.recordType}> without </${rec.recordType}>"
      )
    else if rec.truncated then
      reject(
        RejectReason.MALFORMED_XML,
        s"truncated record: input ended after ${rec.size} bytes of <${rec.recordType}> " +
          s"without </${rec.recordType}>"
      )
    else if rec.tooLarge then
      reject(
        RejectReason.RECORD_TOO_LARGE,
        s"<${rec.recordType}> record of ${rec.size} bytes exceeds the reader limit"
      )
    else if !ctx.retainedTypes.contains(rec.recordType) then
      reject(
        RejectReason.UNSUPPORTED_RECORD_TYPE,
        s"record type '${rec.recordType}' is not in pipeline.dblp.recordTypes"
      )
    else
      decode(rec.bytes, rec.encoding) match
        case Left(err)   => reject(RejectReason.ENCODING_ERROR, err)
        case Right(text) =>
          parser.parse(text) match
            case Left(err)     => reject(RejectReason.MALFORMED_XML, err, text)
            case Right(record) =>
              build(record, ctx) match
                case Left((reason, detail)) =>
                  reject(
                    reason,
                    detail,
                    text,
                    missingKey = reason == RejectReason.NO_AUTHORITATIVE_WORK_ID ||
                      (reason == RejectReason.MISSING_REQUIRED_FIELD && record.key.isEmpty)
                  )
                case Right((work, venue, notes)) =>
                  Wire.encode(work) match
                    case Right(json)  => ExtractOutcome.Accepted(work, json, venue, notes) -> text
                    case Left(errors) =>
                      reject(
                        RejectReason.CONTRACT_VALIDATION_FAILED,
                        errors.map(_.message).mkString("; "),
                        text,
                        schemaFailure = true
                      )

  /** `dblp-venue:<key without its last segment>` (for example `dblp-venue:conf/acllaw`) for keys
    * with at least two segments.
    */
  def venueId(key: String): Option[String] =
    val segments = key.split('/').toVector
    if segments.size < 2 || segments.exists(_.isEmpty) then None
    else Some("dblp-venue:" + segments.init.mkString("/")).filter(v => !v.exists(_.isWhitespace))

  /** Builds the WorkRecord, or the reject reason and detail. `notes` name detail counters for
    * values dropped from the record (for example an ORCID attribute with a bad check character).
    */
  def build(
      r: DblpRecord,
      ctx: ExtractContext
  ): Either[(RejectReason, String), (WorkRecord, Option[VenueSighting], Vector[String])] =
    def fail(reason: RejectReason, detail: String) = Left((reason, detail))
    r.key match
      case None      => fail(RejectReason.MISSING_REQUIRED_FIELD, "record has no key attribute")
      case Some(key) =>
        val title = r.first("title")
        val yearText = r.first("year")
        val ees = r.all("ee")
        val doiResults = ees.filter(DoiHost.matches).map(Identifiers.doi)
        val arxivResults = ees.filter(ArxivHost.matches).map(Identifiers.arxiv)
        if title.isEmpty then fail(RejectReason.MISSING_REQUIRED_FIELD, "record has no title")
        else if yearText.exists(y => !Year.matches(y)) then
          fail(RejectReason.INVALID_YEAR, s"year '${yearText.get}' is not a four-digit year")
        else if doiResults.nonEmpty && doiResults.forall(_.isLeft) then
          fail(RejectReason.INVALID_IDENTIFIER, s"no valid DOI in ee links: ${ees.mkString(" ")}")
        else if arxivResults.nonEmpty && arxivResults.forall(_.isLeft) then
          fail(
            RejectReason.INVALID_IDENTIFIER,
            s"no valid arXiv ID in ee links: ${ees.mkString(" ")}"
          )
        else
          val doi = doiResults.collectFirst { case Right(d) => d }
          val arxiv = arxivResults.collectFirst { case Right(a) => a }
          WorkId.authoritative(doi, arxiv, Some(key), None) match
            case Left(e)       => fail(RejectReason.NO_AUTHORITATIVE_WORK_ID, e.message)
            case Right(workId) =>
              val notes = Vector.newBuilder[String]
              val authors = r.authors.zipWithIndex.map { (p, i) =>
                val orcid = p.orcid.flatMap { o =>
                  Orcid.normalize(o) match
                    case Right(v) => Some(v)
                    case Left(_)  =>
                      notes += "INVALID_MENTION_ORCID_DROPPED"
                      None
                }
                AuthorMention(
                  MentionId.of(SourceType.DBLP, key, i),
                  i,
                  p.name,
                  Names.normalizedName(p.name),
                  orcid,
                  None,
                  None
                )
              }
              val venueName = r.first("journal").orElse(r.first("booktitle"))
              val vid = venueName.flatMap(n => Titles.normalizeVenue(n).flatMap(_ => venueId(key)))
              val work = WorkRecord(
                SchemaVersions.Work,
                workId,
                SourceType.DBLP,
                key,
                title.get,
                Titles.normalize(title.get),
                yearText.map(_.toInt),
                vid,
                doi.map(_.stripPrefix("doi:")),
                arxiv.map(_.stripPrefix("arxiv:")),
                Some(r.recordType),
                authors,
                Vector.empty,
                None,
                Provenance(
                  Vector(SourceRef(SourceType.DBLP, key, ctx.snapshot)),
                  ctx.runId,
                  Some(ctx.policyVersion),
                  None,
                  None,
                  SchemaVersions.Work
                )
              )
              val sighting = for v <- vid; n <- venueName yield VenueSighting(v, n, key)
              Right((work, sighting, notes.result()))
