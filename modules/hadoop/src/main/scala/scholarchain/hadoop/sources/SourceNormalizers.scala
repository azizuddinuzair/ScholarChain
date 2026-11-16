package scholarchain.hadoop.sources

import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

import scala.util.control.NonFatal

import org.w3c.dom.Element

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, WireContract, Wire}
import scholarchain.entityresolution.ids.Identifiers
import scholarchain.entityresolution.names.Names
import scholarchain.entityresolution.titles.Titles
import scholarchain.hadoop.common.NestingLimits

/** Fixed values for normalizing one input. */
final case class NormContext(
    stageId: String,
    runId: String,
    dataset: SourceType,
    snapshot: String,
    policyVersion: String
):
  def provenance(sourceRecordId: String, schemaVersion: String): Provenance =
    Provenance(
      Vector(SourceRef(dataset, sourceRecordId, snapshot)),
      runId,
      Some(policyVersion),
      None,
      None,
      schemaVersion
    )

/** A record rejected by a normalizer, before it is turned into a RejectRecord. */
final case class SourceReject(
    reason: RejectReason,
    detail: String,
    sourceRecordKey: Option[String],
    schemaFailure: Boolean = false,
    missingKey: Boolean = false
)

/** Records produced from one source record, each already wire-encoded (validated). */
final case class Normalized(
    works: Vector[(WorkRecord, String)] = Vector.empty,
    profiles: Vector[(SourceAuthorProfile, String)] = Vector.empty,
    topics: Vector[(Topic, String)] = Vector.empty,
    institutions: Vector[(Institution, String)] = Vector.empty,
    workTexts: Vector[(WorkText, String)] = Vector.empty,
    notes: Vector[String] = Vector.empty
)

/** Reuse decisions for source abstracts (WorkText.reuseAllowed and reuseBasis). Both are recorded
  * as not reusable until a human rules otherwise; the basis cites `datasets/dataset-manifest.yaml`.
  */
object ReuseBasis:
  val OpenAlex: String =
    "Not confirmed: datasets/dataset-manifest.yaml (openalex.license) records CC0 for the " +
      "snapshot but UNVERIFIED terms for API data, and abstracts originate from publishers; " +
      "treated as not reusable until a human ruling."
  val Crossref: String =
    "Not reusable: datasets/dataset-manifest.yaml (crossref.license) quotes Crossref: " +
      "abstracts are subject to publisher or author copyright."

/** Helpers shared by the normalizers. */
object NormSupport:
  def encode[T](value: T)(using c: WireContract[T]): Either[SourceReject, (T, String)] =
    Wire
      .encode(value)
      .map(json => value -> json)
      .left
      .map(errs =>
        SourceReject(
          RejectReason.CONTRACT_VALIDATION_FAILED,
          s"${c.recordType}: " + errs.map(_.message).mkString("; "),
          None,
          schemaFailure = true
        )
      )

  def sequence[A](xs: Vector[Either[SourceReject, A]]): Either[SourceReject, Vector[A]] =
    xs.collectFirst { case Left(e) => e } match
      case Some(e) => Left(e)
      case None    => Right(xs.collect { case Right(a) => a })

  def collapse(s: String): String = s.replaceAll("\\s+", " ").trim

  def nonBlank(s: Option[String]): Option[String] = s.map(collapse).filter(_.nonEmpty)

  /** `openalex:<rest>` for an OpenAlex URL or bare ID of a topic, subfield, field, domain, source
    * (venue), or institution (`https://openalex.org/T123` -> `openalex:T123`,
    * `https://openalex.org/fields/22` -> `openalex:fields/22`). These are entity IDs, not work or
    * author identifiers, and neither `core` nor `entityResolution` defines a parser for them.
    * OpenAlex work and author IDs are parsed only by `Identifiers.openAlexWork` and `core`
    * `SourceAuthorProfileId`; ORCID iDs only by `Identifiers.orcid`.
    */
  def openAlexEntity(raw: String): Option[String] =
    val rest = raw.trim.stripPrefix("https://openalex.org/").stripPrefix("http://openalex.org/")
    Option(s"openalex:$rest").filter(v => rest.nonEmpty && IdFormats.NamespacedId.matches(v))

  def withText(
      ctx: NormContext,
      workId: String,
      sourceRecordId: String,
      text: String,
      basis: String
  ): Either[SourceReject, (WorkText, String)] =
    val hash = TextHash.of(text)
    encode(
      WorkText(
        SchemaVersions.WorkText,
        WorkTextId.of(workId, WorkTextType.ABSTRACT, ctx.dataset, sourceRecordId, hash),
        workId,
        WorkTextType.ABSTRACT,
        text,
        hash,
        ctx.dataset,
        sourceRecordId,
        false,
        basis,
        ctx.provenance(sourceRecordId, SchemaVersions.WorkText)
      )
    )

  /** Validated bare ORCID iD on a mention, or None (a bad check character is noted, never kept).
    * Parsed by `Identifiers.orcid` (URL forms, then the `core` checksum check); the mention field
    * holds the bare iD, so the `orcid:` prefix of the researcher ID it returns is removed.
    */
  def mentionOrcid(raw: Option[String], notes: scala.collection.mutable.Builder[String, ?]) =
    nonBlank(raw).flatMap { o =>
      Identifiers.orcid(o) match
        case Right(v) => Some(v.stripPrefix("orcid:"))
        case Left(_)  =>
          notes += "INVALID_MENTION_ORCID_DROPPED"
          None
    }

/** JSON field access on uJson values. */
object J:
  def field(v: ujson.Value, name: String): Option[ujson.Value] =
    v match
      case o: ujson.Obj => o.value.get(name).filter(_ != ujson.Null)
      case _            => None

  def path(v: ujson.Value, names: String*): Option[ujson.Value] =
    names.foldLeft(Option(v))((acc, n) => acc.flatMap(field(_, n)))

  def str(v: ujson.Value, names: String*): Option[String] =
    path(v, names*).collect { case ujson.Str(s) => s }.map(NormSupport.collapse).filter(_.nonEmpty)

  def int(v: ujson.Value, names: String*): Option[Int] =
    path(v, names*).collect { case ujson.Num(n) if n.isWhole => n.toInt }

  def arr(v: ujson.Value, names: String*): Vector[ujson.Value] =
    path(v, names*).collect { case a: ujson.Arr => a.value.toVector }.getOrElse(Vector.empty)

  /** Parses one JSON line. A line nested deeper than `NestingLimits.MaxDepth` is rejected before
    * parsing (review Q1), and a stack overflow while parsing is a reject too, never a task failure.
    */
  def parse(line: String): Either[SourceReject, ujson.Obj] =
    if NestingLimits.jsonTooDeep(line) then
      Left(SourceReject(RejectReason.MALFORMED_JSON, NestingLimits.TooDeep, None))
    else
      try
        ujson.read(line) match
          case o: ujson.Obj => Right(o)
          case _ => Left(SourceReject(RejectReason.MALFORMED_JSON, "not a JSON object", None))
      catch
        case _: StackOverflowError =>
          Left(SourceReject(RejectReason.MALFORMED_JSON, NestingLimits.TooDeep, None))
        case NonFatal(e) =>
          Left(SourceReject(RejectReason.MALFORMED_JSON, String.valueOf(e.getMessage), None))

/** OpenAlex work JSON (snapshot line or API record) -> WorkRecord, WorkText (abstract), Topics
  * (topic, subfield, field, domain), and Institutions.
  */
object OpenAlexWorks:
  import NormSupport.*

  /** Rebuilds abstract text from OpenAlex's `abstract_inverted_index` (word -> positions). */
  def abstractText(index: ujson.Value): Option[String] =
    index match
      case o: ujson.Obj =>
        val placed = o.value.toVector.flatMap { (word, positions) =>
          positions match
            case a: ujson.Arr => a.value.collect { case ujson.Num(p) => p.toInt -> word }
            case _            => Vector.empty
        }
        nonBlank(Some(placed.sortBy(_._1).map(_._2).mkString(" ")))
      case _ => None

  def normalize(line: String, ctx: NormContext): Either[SourceReject, Normalized] =
    J.parse(line).flatMap { o =>
      val rawId = J.str(o, "id")
      rawId.map(Identifiers.openAlexWork) match
        case None =>
          Left(
            SourceReject(
              RejectReason.MISSING_REQUIRED_FIELD,
              "OpenAlex work has no id",
              rawId,
              missingKey = true
            )
          )
        case Some(Left(e)) =>
          Left(SourceReject(RejectReason.INVALID_IDENTIFIER, e.message, rawId))
        case Some(Right(workId)) => build(o, workId.stripPrefix("openalex:"), ctx)
    }

  private def build(
      o: ujson.Obj,
      srid: String,
      ctx: NormContext
  ): Either[SourceReject, Normalized] =
    val key = Some(srid)
    val title = J.str(o, "title").orElse(J.str(o, "display_name"))
    val doiRaw = J.str(o, "doi").orElse(J.str(o, "ids", "doi"))
    val doi = doiRaw.map(d => WorkId.of(WorkNamespace.DOI, d))
    if title.isEmpty then
      Left(SourceReject(RejectReason.MISSING_REQUIRED_FIELD, "OpenAlex work has no title", key))
    else if doi.exists(_.isLeft) then
      Left(SourceReject(RejectReason.INVALID_IDENTIFIER, s"malformed DOI '${doiRaw.get}'", key))
    else
      WorkId.authoritative(doi.flatMap(_.toOption), None, None, Some(srid)) match
        case Left(e) =>
          Left(
            SourceReject(RejectReason.NO_AUTHORITATIVE_WORK_ID, e.message, key, missingKey = true)
          )
        case Right(workId) =>
          val notes = Vector.newBuilder[String]
          val authorships = J.arr(o, "authorships")
          val institutions = Vector.newBuilder[Either[SourceReject, (Institution, String)]]
          val authors = authorships.zipWithIndex.flatMap { (a, i) =>
            val raw = J.str(a, "raw_author_name").orElse(J.str(a, "author", "display_name"))
            raw.map { name =>
              J.arr(a, "institutions")
                .foreach(inst => institution(inst, srid, ctx).foreach(institutions += _))
              AuthorMention(
                MentionId.of(ctx.dataset, srid, i),
                i,
                name,
                Names.normalizedName(name),
                mentionOrcid(J.str(a, "author", "orcid").orElse(J.str(a, "raw_orcid")), notes),
                J.str(a, "author", "id"),
                nonBlank(
                  Some(
                    J.arr(a, "raw_affiliation_strings")
                      .collect { case ujson.Str(s) =>
                        collapse(s)
                      }
                      .filter(_.nonEmpty)
                      .mkString("; ")
                  )
                )
              )
            }
          }
          if authors.size != authorships.size then
            Left(
              SourceReject(
                RejectReason.MISSING_REQUIRED_FIELD,
                s"an authorship has no author name (${authorships.size - authors.size} of " +
                  s"${authorships.size})",
                key
              )
            )
          else
            val text = J.field(o, "abstract_inverted_index").flatMap(abstractText)
            val textRecord = text.map(t => withText(ctx, workId, srid, t, ReuseBasis.OpenAlex))
            val topics = J.arr(o, "topics").flatMap(t => topicChain(t, srid, ctx))
            val venueId = J.str(o, "primary_location", "source", "id").flatMap(openAlexEntity)
            val work = WorkRecord(
              SchemaVersions.Work,
              workId,
              ctx.dataset,
              srid,
              title.get,
              Titles.normalize(title.get),
              J.int(o, "publication_year"),
              venueId,
              doi.flatMap(_.toOption).map(_.stripPrefix("doi:")),
              None,
              J.str(o, "type"),
              authors,
              J.arr(o, "topics").flatMap(t => J.str(t, "id").flatMap(openAlexEntity)).distinct,
              textRecord.flatMap(_.toOption).map(_._1.workTextId),
              ctx.provenance(srid, SchemaVersions.Work)
            )
            for
              w <- encode(work)
              t <- sequence(textRecord.toVector)
              tp <- sequence(topics)
              in <- sequence(institutions.result())
            yield Normalized(Vector(w), Vector.empty, tp, in, t, notes.result())

  /** Topic, subfield, field, and domain of one OpenAlex topic entry, each with its parent. */
  private def topicChain(t: ujson.Value, srid: String, ctx: NormContext) =
    val levels = Vector(Vector.empty[String], Vector("subfield"), Vector("field"), Vector("domain"))
    val nodes = levels.flatMap { path =>
      val node = if path.isEmpty then Some(t) else J.path(t, path*)
      node.flatMap(n =>
        for
          id <- J.str(n, "id").flatMap(openAlexEntity)
          name <- J.str(n, "display_name")
        yield id -> name
      )
    }
    nodes.zipWithIndex.map { case ((id, name), i) =>
      encode(
        Topic(
          SchemaVersions.Topic,
          id,
          name,
          nodes.lift(i + 1).map(_._1),
          ctx.provenance(srid, SchemaVersions.Topic)
        )
      )
    }

  /** An OpenAlex institution object -> Institution (None when it has no ID or name). */
  def institution(
      inst: ujson.Value,
      srid: String,
      ctx: NormContext
  ): Option[Either[SourceReject, (Institution, String)]] =
    for
      id <- J.str(inst, "id").flatMap(openAlexEntity)
      name <- J.str(inst, "display_name")
    yield encode(
      Institution(
        SchemaVersions.Institution,
        id,
        name,
        J.str(inst, "ror"),
        J.str(inst, "country_code").filter(_.matches("[A-Z]{2}")),
        ctx.provenance(srid, SchemaVersions.Institution)
      )
    )

/** OpenAlex author JSON -> SourceAuthorProfile and the Institutions it lists. */
object OpenAlexAuthors:
  import NormSupport.*

  def normalize(line: String, ctx: NormContext): Either[SourceReject, Normalized] =
    J.parse(line).flatMap { o =>
      val rawId = J.str(o, "id")
      rawId.map(SourceAuthorProfileId.normalize(SourceType.OPENALEX, _)) match
        case None =>
          Left(
            SourceReject(
              RejectReason.MISSING_REQUIRED_FIELD,
              "OpenAlex author has no id",
              None,
              missingKey = true
            )
          )
        case Some(Left(e)) => Left(SourceReject(RejectReason.INVALID_IDENTIFIER, e.message, rawId))
        case Some(Right(id)) => build(o, id, ctx)
    }

  private def build(o: ujson.Obj, id: String, ctx: NormContext): Either[SourceReject, Normalized] =
    val notes = Vector.newBuilder[String]
    val display = J.str(o, "display_name")
    val variants = J
      .arr(o, "display_name_alternatives")
      .collect { case ujson.Str(s) => collapse(s) }
      .filter(v => v.nonEmpty && !display.contains(v))
      .distinct
    val affiliationEntries = J.arr(o, "affiliations")
    val affiliations = affiliationEntries.flatMap { a =>
      val inst = J.field(a, "institution")
      for
        i <- inst
        name <- J.str(i, "display_name")
      yield
        val years = J.arr(a, "years").collect { case ujson.Num(y) if y.isWhole => y.toInt }
        ProfileAffiliation(
          AffiliationKind.UNSPECIFIED,
          name,
          J.str(i, "id").flatMap(openAlexEntity),
          None,
          None,
          years.minOption,
          years.maxOption
        )
    }
    val institutions =
      (affiliationEntries.flatMap(a => J.field(a, "institution")) ++
        J.arr(o, "last_known_institutions")).flatMap(i => OpenAlexWorks.institution(i, id, ctx))
    val external = J.field(o, "ids") match
      case Some(ids: ujson.Obj) =>
        ids.value.toVector.collect {
          case (k, ujson.Str(v)) if k != "openalex" && k != "orcid" && collapse(v).nonEmpty =>
            ExternalId(k, collapse(v))
        }
      case _ => Vector.empty
    val profile = SourceAuthorProfile(
      SchemaVersions.SourceAuthorProfile,
      SourceAuthorProfileId.of(SourceType.OPENALEX, id).toOption.get,
      SourceType.OPENALEX,
      id,
      display,
      None,
      None,
      variants,
      mentionOrcid(J.str(o, "orcid"), notes),
      Some(id),
      affiliations,
      ExternalId.canonical(external),
      ctx.provenance(id, SchemaVersions.SourceAuthorProfile)
    )
    for
      p <- encode(profile)
      in <- sequence(institutions.distinctBy(_.map(_._1.institutionId)))
    yield Normalized(profiles = Vector(p), institutions = in, notes = notes.result())

/** Crossref work JSON (`{"message": {...}}` or the bare message) -> WorkRecord and WorkText. */
object CrossrefWorks:
  import NormSupport.*

  def normalize(line: String, ctx: NormContext): Either[SourceReject, Normalized] =
    J.parse(line).flatMap { o =>
      val m: ujson.Value = J.field(o, "message").getOrElse(o)
      J.str(m, "DOI") match
        case None =>
          Left(
            SourceReject(
              RejectReason.MISSING_REQUIRED_FIELD,
              "Crossref work has no DOI",
              None,
              missingKey = true
            )
          )
        case Some(doiRaw) =>
          WorkId.of(WorkNamespace.DOI, doiRaw) match
            case Left(e) =>
              Left(SourceReject(RejectReason.INVALID_IDENTIFIER, e.message, Some(doiRaw)))
            case Right(workId) => build(m, doiRaw, workId, ctx)
    }

  private def dateYear(m: ujson.Value, field: String): Option[Int] =
    J.arr(m, field, "date-parts").headOption.flatMap {
      case a: ujson.Arr => a.value.headOption.collect { case ujson.Num(y) if y.isWhole => y.toInt }
      case _            => None
    }

  private def build(m: ujson.Value, srid: String, workId: String, ctx: NormContext) =
    val key = Some(srid)
    val title =
      J.arr(m, "title").collectFirst { case ujson.Str(s) if collapse(s).nonEmpty => collapse(s) }
    if title.isEmpty then
      Left(SourceReject(RejectReason.MISSING_REQUIRED_FIELD, "Crossref work has no title", key))
    else
      val notes = Vector.newBuilder[String]
      val people = J.arr(m, "author")
      val authors = people.zipWithIndex.flatMap { (a, i) =>
        val name =
          nonBlank(Some((J.str(a, "given").toVector ++ J.str(a, "family").toVector).mkString(" ")))
            .orElse(J.str(a, "name"))
        name.map { n =>
          AuthorMention(
            MentionId.of(ctx.dataset, srid, i),
            i,
            n,
            Names.normalizedName(n),
            mentionOrcid(J.str(a, "ORCID"), notes),
            None,
            nonBlank(Some(J.arr(a, "affiliation").flatMap(x => J.str(x, "name")).mkString("; ")))
          )
        }
      }
      if authors.size != people.size then
        Left(
          SourceReject(
            RejectReason.MISSING_REQUIRED_FIELD,
            s"an author has no name (${people.size - authors.size} of ${people.size})",
            key
          )
        )
      else
        val abstractText =
          J.str(m, "abstract").map(a => collapse(Titles.stripMarkup(a))).filter(_.nonEmpty)
        val textRecord = abstractText.map(t => withText(ctx, workId, srid, t, ReuseBasis.Crossref))
        val year = dateYear(m, "issued").orElse(dateYear(m, "published"))
        val work = WorkRecord(
          SchemaVersions.Work,
          workId,
          ctx.dataset,
          srid,
          title.get,
          Titles.normalize(title.get),
          year,
          None,
          Some(workId.stripPrefix("doi:")),
          None,
          J.str(m, "type"),
          authors,
          Vector.empty,
          textRecord.flatMap(_.toOption).map(_._1.workTextId),
          ctx.provenance(srid, SchemaVersions.Work)
        )
        for
          w <- encode(work)
          t <- sequence(textRecord.toVector)
        yield Normalized(works = Vector(w), workTexts = t, notes = notes.result())

/** ORCID record summary XML (one file) -> SourceAuthorProfile. An ORCID error document (for example
  * a locked record) is rejected as UNSUPPORTED_RECORD_TYPE.
  */
object OrcidRecords:
  import NormSupport.*

  /** JAXP API property of the JDK parser's element nesting limit (`jdk.xml.maxElementDepth`). */
  val MaxElementDepthProperty = "http://www.oracle.com/xml/jaxp/properties/maxElementDepth"

  private val Common = "http://www.orcid.org/ns/common"
  private val Person = "http://www.orcid.org/ns/person"
  private val Personal = "http://www.orcid.org/ns/personal-details"
  private val OtherName = "http://www.orcid.org/ns/other-name"
  private val ExternalNs = "http://www.orcid.org/ns/external-identifier"
  private val RecordNs = "http://www.orcid.org/ns/record"
  private val ErrorNs = "http://www.orcid.org/ns/error"
  private val EmploymentNs = "http://www.orcid.org/ns/employment"
  private val EducationNs = "http://www.orcid.org/ns/education"

  private def children(e: Element, ns: String, local: String): Vector[Element] =
    val nl = e.getElementsByTagNameNS(ns, local)
    (0 until nl.getLength).toVector.map(nl.item).collect { case x: Element => x }

  private def text(e: Element, ns: String, local: String): Option[String] =
    children(e, ns, local).headOption.map(_.getTextContent).map(collapse).filter(_.nonEmpty)

  private def year(e: Element, dateLocal: String): Option[Int] =
    children(e, Common, dateLocal).headOption
      .flatMap(d => text(d, Common, "year"))
      .filter(_.matches("\\d{4}"))
      .map(_.toInt)

  def normalize(
      bytes: Array[Byte],
      fileKey: String,
      ctx: NormContext
  ): Either[SourceReject, Normalized] =
    val doc =
      try
        // The JDK's own parser (not whatever a classpath service entry names), so the JAXP
        // element-depth limit below is always supported.
        val f = DocumentBuilderFactory.newDefaultInstance()
        f.setNamespaceAware(true)
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        f.setXIncludeAware(false)
        f.setExpandEntityReferences(false)
        // Review Q1: a file nested deeper than the limit fails parsing (a reject) before the DOM
        // code below, whose text extraction recurses over subtrees, can overflow the stack.
        f.setAttribute(OrcidRecords.MaxElementDepthProperty, NestingLimits.MaxDepth.toString)
        Right(f.newDocumentBuilder().parse(new ByteArrayInputStream(bytes)))
      catch
        case _: StackOverflowError =>
          Left(SourceReject(RejectReason.MALFORMED_XML, NestingLimits.TooDeep, Some(fileKey)))
        case NonFatal(e) =>
          Left(
            SourceReject(RejectReason.MALFORMED_XML, String.valueOf(e.getMessage), Some(fileKey))
          )
    doc.flatMap { d =>
      val root = d.getDocumentElement
      if root.getNamespaceURI == ErrorNs then
        val code = text(root, ErrorNs, "response-code").getOrElse("?")
        val msg = text(root, ErrorNs, "user-message").getOrElse("")
        Left(
          SourceReject(
            RejectReason.UNSUPPORTED_RECORD_TYPE,
            s"ORCID error document (response code $code): $msg",
            Some(fileKey)
          )
        )
      else if root.getNamespaceURI != RecordNs || root.getLocalName != "record" then
        Left(
          SourceReject(
            RejectReason.UNSUPPORTED_RECORD_TYPE,
            s"root element {${root.getNamespaceURI}}${root.getLocalName} is not an ORCID record",
            Some(fileKey)
          )
        )
      else build(root, fileKey, ctx)
    }

  private def affiliations(root: Element, ns: String, local: String, kind: AffiliationKind) =
    children(root, ns, local).flatMap { s =>
      val org = children(s, Common, "organization").headOption
      org.flatMap(o => text(o, Common, "name")).map { name =>
        val disambiguated =
          org.flatMap(o => children(o, Common, "disambiguated-organization").headOption)
        val rorId = disambiguated.flatMap { dz =>
          val src = text(dz, Common, "disambiguation-source")
          val id = text(dz, Common, "disambiguated-organization-identifier")
          if src.contains("ROR") then
            id.map(v => "ror:" + v.stripPrefix("https://ror.org/"))
              .filter(IdFormats.NamespacedId.matches)
          else None
        }
        ProfileAffiliation(
          kind,
          name,
          rorId,
          text(s, Common, "department-name"),
          text(s, Common, "role-title"),
          year(s, "start-date"),
          year(s, "end-date")
        )
      }
    }

  private def build(
      root: Element,
      fileKey: String,
      ctx: NormContext
  ): Either[SourceReject, Normalized] =
    val idElem = children(root, Common, "orcid-identifier").headOption
    val rawId = idElem.flatMap(e => text(e, Common, "path"))
    rawId.map(SourceAuthorProfileId.normalize(SourceType.ORCID, _)) match
      case None =>
        Left(
          SourceReject(
            RejectReason.MISSING_REQUIRED_FIELD,
            "ORCID record has no orcid-identifier path",
            Some(fileKey),
            missingKey = true
          )
        )
      case Some(Left(e)) => Left(SourceReject(RejectReason.INVALID_IDENTIFIER, e.message, rawId))
      case Some(Right(orcid)) =>
        val person = children(root, Person, "person").headOption
        val nameElem = person.flatMap(p => children(p, Person, "name").headOption)
        val givenNames = nameElem.flatMap(n => text(n, Personal, "given-names"))
        val family = nameElem.flatMap(n => text(n, Personal, "family-name"))
        val credit = nameElem.flatMap(n => text(n, Personal, "credit-name"))
        val display =
          credit.orElse(nonBlank(Some((givenNames.toVector ++ family.toVector).mkString(" "))))
        val variants = person.toVector
          .flatMap(p => children(p, OtherName, "other-name"))
          .flatMap(o => text(o, OtherName, "content"))
          .filter(v => !display.contains(v))
          .distinct
        val externals = person.toVector
          .flatMap(p => children(p, ExternalNs, "external-identifier"))
          .flatMap(x =>
            for
              t <- text(x, Common, "external-id-type")
              v <- text(x, Common, "external-id-value")
            yield ExternalId(t, v)
          )
        val affs =
          affiliations(root, EmploymentNs, "employment-summary", AffiliationKind.EMPLOYMENT) ++
            affiliations(root, EducationNs, "education-summary", AffiliationKind.EDUCATION)
        val profile = SourceAuthorProfile(
          SchemaVersions.SourceAuthorProfile,
          SourceAuthorProfileId.of(SourceType.ORCID, orcid).toOption.get,
          SourceType.ORCID,
          orcid,
          display,
          givenNames,
          family,
          variants,
          Some(orcid),
          None,
          affs,
          ExternalId.canonical(externals),
          ctx.provenance(orcid, SchemaVersions.SourceAuthorProfile)
        )
        encode(profile).map(p => Normalized(profiles = Vector(p)))
