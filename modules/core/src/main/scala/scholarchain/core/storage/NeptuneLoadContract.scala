package scholarchain.core.storage

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** Neptune openCypher bulk-load property types (the `name:Type` header suffix). Scalar types only:
  * the openCypher loader rejects array types (`Type[]`), so neptune-load-v2 has none (typing rule,
  * [[NeptuneLoadContract]]).
  */
enum NeptuneType(val csvName: String):
  case STRING extends NeptuneType("String")
  case INT extends NeptuneType("Int")
  case LONG extends NeptuneType("Long")
  case DOUBLE extends NeptuneType("Double")
  case BOOL extends NeptuneType("Bool")

/** One property column of a node or relationship file. `required` columns are never empty. */
final case class NeptuneColumn(name: String, tpe: NeptuneType, required: Boolean):
  def header: String = s"$name:${tpe.csvName}"

/** A typed property value. */
enum NeptuneValue:
  case Str(value: String)
  case IntV(value: Int)
  case LongV(value: Long)
  case DoubleV(value: Double)
  case BoolV(value: Boolean)

/** Node labels of neptune-load-v2 (the `:LABEL` value and the node directory name). */
enum NeptuneLabel:
  case Researcher, Work, Venue, Topic, Institution, ResearcherMetrics

/** Relationship types of neptune-load-v2 (the `:TYPE` value and the edge directory name), with the
  * labels of their start and end nodes.
  */
enum NeptuneRelType(val start: NeptuneLabel, val end: NeptuneLabel):
  case AUTHORED extends NeptuneRelType(NeptuneLabel.Researcher, NeptuneLabel.Work)
  case COAUTHORED_WITH extends NeptuneRelType(NeptuneLabel.Researcher, NeptuneLabel.Researcher)
  case HAS_METRICS extends NeptuneRelType(NeptuneLabel.Researcher, NeptuneLabel.ResearcherMetrics)
  case PUBLISHED_IN extends NeptuneRelType(NeptuneLabel.Work, NeptuneLabel.Venue)
  case HAS_TOPIC extends NeptuneRelType(NeptuneLabel.Work, NeptuneLabel.Topic)
  case AFFILIATED_WITH extends NeptuneRelType(NeptuneLabel.Researcher, NeptuneLabel.Institution)

/** One node line: `values(i)` is the value of `NeptuneLoadContract.nodeColumns(label)(i)`. */
final case class NeptuneNodeRow(
    label: NeptuneLabel,
    id: String,
    values: Vector[Option[NeptuneValue]]
)

/** One relationship line: `values(i)` is the value of `NeptuneLoadContract.relColumns(t)(i)`. */
final case class NeptuneRelRow(
    relType: NeptuneRelType,
    id: String,
    startId: String,
    endId: String,
    values: Vector[Option[NeptuneValue]]
)

/** The Neptune bulk-load contract (neptune-load-v2): openCypher CSV node and relationship files.
  *
  * Version history: neptune-load-v1 typed `Researcher.nameKeys` as `String[]`, which the Neptune
  * openCypher loader rejects ("Array is not supported in opencypher"; Phase 14 window repair 05).
  * neptune-load-v2 types it as `String` holding the name-key list string
  * ([[scholarchain.core.ids.NameKey.encodeList]]); nothing else changed.
  *
  * File format: RFC 4180 ([[Rfc4180]]), UTF-8, LF record terminators, a header line in every part
  * file. Node files hold one label each, relationship files one type each; node and relationship
  * files are separate (a relationship load job runs after the node job). Header order: node files
  * `:ID`, `:LABEL`, then the property columns; relationship files `:ID`, `:START_ID`, `:END_ID`,
  * `:TYPE`, then the property columns ([[nodeHeader]], [[relHeader]]).
  *
  * Field encoding: an absent optional value is an empty, unquoted field (the property is not set).
  * Strings are written as they are (RFC 4180 quoting only); a present string is never blank. Int
  * and Long in decimal; Double finite, as `java.math.BigDecimal.valueOf(d).toPlainString` (no
  * exponent); Bool as `true` or `false`.
  *
  * Typing rule: every column type is a scalar openCypher type (`String`, `Int`, `Long`, `Double`,
  * `Bool`); no header carries an array type (`[]`). `Researcher.nameKeys` is a `String` holding the
  * keys joined by `;` ([[NameKey.encodeList]], decoded by [[NameKey.decodeList]]); name-key
  * normalization guarantees no `;` inside a key, and a present value must decode to a non-empty
  * list with no empty element. Every other list or map is a JSON-encoded `String` property
  * (canonical uPickle JSON, UTF-8, no whitespace).
  *
  * Identifiers (every `:ID`, `:START_ID`, and `:END_ID` is a stable core ID):
  *   - Researcher: `researcherId`; Work: `workId`; Venue: `venueId`; Topic: `topicId`; Institution:
  *     `institutionId` (exactly the IDs Spark wrote).
  *   - ResearcherMetrics: `ResearcherMetricsNodeId.of(researcherId, windowId)`.
  *   - COAUTHORED_WITH: the coauthor `edgeId` Spark wrote; start `researcherA`, end `researcherB`
  *     (canonical order), one relationship per window.
  *   - Every other relationship: `NeptuneRelationshipId.of(type, startId, endId, discriminator)`;
  *     the discriminator is the mention ID for AUTHORED (one relationship per author mention) and
  *     none otherwise.
  *
  * Lightweight cuts (Phase 7 human decision): no AuthorMention nodes and no RESOLVES_TO,
  * DERIVED_FROM, or SUPPORTED_BY relationships; mention resolution and edge support stay in S3
  * tables and the EntityLinkCache table. Provenance: `graphRunId` on Researcher and
  * ResearcherMetrics nodes; every other element traces through its stable ID to the graph run's S3
  * tables.
  */
object NeptuneLoadContract:
  val Version: String = StorageContractVersions.NeptuneLoad

  /** Delimiter inside the `Researcher.nameKeys` string ([[NameKey.ListDelimiter]]). */
  val NameKeysDelimiter: String = NameKey.ListDelimiter

  /** The only property types a neptune-load-v2 header may use. */
  val OpenCypherScalarTypes: Set[String] = Set("String", "Int", "Long", "Double", "Bool")
  val IdHeader: String = ":ID"
  val LabelHeader: String = ":LABEL"
  val StartIdHeader: String = ":START_ID"
  val EndIdHeader: String = ":END_ID"
  val TypeHeader: String = ":TYPE"

  import NeptuneType.*

  private def req(name: String, t: NeptuneType) = NeptuneColumn(name, t, required = true)
  private def opt(name: String, t: NeptuneType) = NeptuneColumn(name, t, required = false)

  /** Property columns of each node label, in file order. */
  def nodeColumns(label: NeptuneLabel): Vector[NeptuneColumn] = label match
    case NeptuneLabel.Researcher =>
      Vector(
        req("displayName", STRING),
        req("dblpPersonNames", STRING),
        opt("nameKeys", STRING),
        req("externalIds", STRING),
        req("mergeStatus", STRING),
        req("identityStatus", STRING),
        req("identityConfidence", DOUBLE),
        req("graphRunId", STRING)
      )
    case NeptuneLabel.Work =>
      Vector(
        req("title", STRING),
        opt("year", INT),
        opt("venueId", STRING),
        opt("doi", STRING),
        opt("dblpKey", STRING)
      )
    case NeptuneLabel.Venue =>
      Vector(req("name", STRING), opt("venueType", STRING), req("issns", STRING))
    case NeptuneLabel.Topic       => Vector(req("name", STRING), opt("parentTopicId", STRING))
    case NeptuneLabel.Institution =>
      Vector(req("name", STRING), opt("rorId", STRING), opt("countryCode", STRING))
    case NeptuneLabel.ResearcherMetrics =>
      Vector(
        req("researcherId", STRING),
        req("windowId", STRING),
        req("windowStartYear", INT),
        req("windowEndYear", INT),
        req("publicationCount", LONG),
        req("distinctCoauthorCount", LONG),
        req("totalCoauthorOccurrences", LONG),
        req("averageCoauthorsPerPaper", DOUBLE),
        req("maximumCoauthorsOnOnePaper", LONG),
        req("maximumTeamWorkIds", STRING),
        req("maximumTeamWorkCount", LONG),
        req("weightedDegree", LONG),
        req("componentId", STRING),
        req("componentSize", LONG),
        req("inLargestComponent", BOOL),
        opt("communityId", STRING),
        opt("communitySize", LONG),
        opt("approximateBetweenness", DOUBLE),
        opt("crossCommunityDegree", LONG),
        opt("distinctOtherCommunityCount", LONG),
        opt("participationCoefficient", DOUBLE),
        opt("bridgeScore", DOUBLE),
        opt("coreness", INT),
        req("graphRunId", STRING)
      )

  /** Property columns of each relationship type, in file order. */
  def relColumns(t: NeptuneRelType): Vector[NeptuneColumn] = t match
    case NeptuneRelType.AUTHORED =>
      Vector(
        req("authorPosition", INT),
        req("mentionId", STRING),
        req("matchConfidence", DOUBLE),
        req("matchOutcome", STRING)
      )
    case NeptuneRelType.COAUTHORED_WITH =>
      Vector(
        req("windowId", STRING),
        req("jointPublicationCount", LONG),
        req("firstCollaborationYear", INT),
        req("lastCollaborationYear", INT),
        req("representativeWorkIds", STRING),
        req("supportRowCount", LONG)
      )
    case NeptuneRelType.HAS_METRICS => Vector(req("windowId", STRING))
    case NeptuneRelType.PUBLISHED_IN | NeptuneRelType.HAS_TOPIC | NeptuneRelType.AFFILIATED_WITH =>
      Vector.empty

  def nodeHeader(label: NeptuneLabel): Vector[String] =
    Vector(IdHeader, LabelHeader) ++ nodeColumns(label).map(_.header)

  def relHeader(t: NeptuneRelType): Vector[String] =
    Vector(IdHeader, StartIdHeader, EndIdHeader, TypeHeader) ++ relColumns(t).map(_.header)

  def nodeHeaderLine(label: NeptuneLabel): String = Rfc4180.formatRecord(nodeHeader(label))
  def relHeaderLine(t: NeptuneRelType): String = Rfc4180.formatRecord(relHeader(t))

  // ---- value encoding and row validation -------------------------------------------------------

  private def typeOf(v: NeptuneValue): NeptuneType = v match
    case NeptuneValue.Str(_)     => STRING
    case NeptuneValue.IntV(_)    => INT
    case NeptuneValue.LongV(_)   => LONG
    case NeptuneValue.DoubleV(_) => DOUBLE
    case NeptuneValue.BoolV(_)   => BOOL

  /** Field text of one value, before RFC 4180 quoting. */
  def encodeValue(v: NeptuneValue): String = v match
    case NeptuneValue.Str(s)     => s
    case NeptuneValue.IntV(i)    => i.toString
    case NeptuneValue.LongV(l)   => l.toString
    case NeptuneValue.DoubleV(d) => java.math.BigDecimal.valueOf(d).toPlainString
    case NeptuneValue.BoolV(b)   => b.toString

  /** Columns whose present `String` value must be a name-key list string. */
  private def isNameKeyList(what: String, col: NeptuneColumn): Boolean =
    what == NeptuneLabel.Researcher.toString && col.name == "nameKeys"

  private def checkValues(
      what: String,
      columns: Vector[NeptuneColumn],
      values: Vector[Option[NeptuneValue]]
  ): Vector[ValidationError] =
    if values.size != columns.size then
      Vector(InvalidField(what, s"has ${values.size} values for ${columns.size} columns"))
    else
      columns.zip(values).flatMap { (col, value) =>
        val f = s"$what.${col.name}"
        value match
          case None if col.required => Vector(BlankField(f))
          case None                 => Vector.empty
          case Some(v)              =>
            if typeOf(v) != col.tpe then
              Vector(InvalidField(f, s"must be ${col.tpe.csvName}, found ${typeOf(v).csvName}"))
            else
              v match
                case NeptuneValue.Str(s) if s == null || s.trim.isEmpty =>
                  Vector(InvalidField(f, "a present string must not be blank (write None)"))
                case NeptuneValue.DoubleV(d) if d.isNaN || d.isInfinite =>
                  Vector(InvalidField(f, "must be finite"))
                case NeptuneValue.Str(s) if isNameKeyList(what, col) =>
                  NameKey.decodeList(s).left.map(e => InvalidField(f, e)).left.toSeq.toVector
                case _ => Vector.empty
      }

  def validate(row: NeptuneNodeRow): Vector[ValidationError] =
    val idErrors =
      if row.id == null || row.id.trim.isEmpty then Vector(BlankField(s"${row.label}.:ID"))
      else Vector.empty
    idErrors ++ checkValues(row.label.toString, nodeColumns(row.label), row.values)

  def validate(row: NeptuneRelRow): Vector[ValidationError] =
    val t = row.relType.toString
    val ids = Vector(":ID" -> row.id, ":START_ID" -> row.startId, ":END_ID" -> row.endId)
      .collect { case (h, v) if v == null || v.trim.isEmpty => BlankField(s"$t.$h") }
    val self =
      if ids.isEmpty && row.startId == row.endId then Vector(SelfPair(s"$t.endpoints", row.startId))
      else Vector.empty
    ids ++ self ++ checkValues(t, relColumns(row.relType), row.values)

  /** Field texts of a node line, in [[nodeHeader]] order (before quoting). */
  def fields(row: NeptuneNodeRow): Either[Vector[ValidationError], Vector[String]] =
    val errors = validate(row)
    if errors.nonEmpty then Left(errors)
    else Right(Vector(row.id, row.label.toString) ++ row.values.map(_.fold("")(encodeValue)))

  /** Field texts of a relationship line, in [[relHeader]] order (before quoting). */
  def fields(row: NeptuneRelRow): Either[Vector[ValidationError], Vector[String]] =
    val errors = validate(row)
    if errors.nonEmpty then Left(errors)
    else
      Right(
        Vector(row.id, row.startId, row.endId, row.relType.toString) ++
          row.values.map(_.fold("")(encodeValue))
      )

  /** One RFC 4180 node record (no terminator). */
  def line(row: NeptuneNodeRow): Either[Vector[ValidationError], String] =
    fields(row).map(Rfc4180.formatRecord)

  /** One RFC 4180 relationship record (no terminator). */
  def line(row: NeptuneRelRow): Either[Vector[ValidationError], String] =
    fields(row).map(Rfc4180.formatRecord)

  // ---- row builders from core records -----------------------------------------------------------

  private def s(v: String): Option[NeptuneValue] = Some(NeptuneValue.Str(v))
  private def so(v: Option[String]): Option[NeptuneValue] = v.map(NeptuneValue.Str(_))
  private def i(v: Int): Option[NeptuneValue] = Some(NeptuneValue.IntV(v))
  private def l(v: Long): Option[NeptuneValue] = Some(NeptuneValue.LongV(v))
  private def d(v: Double): Option[NeptuneValue] = Some(NeptuneValue.DoubleV(v))

  /** Canonical JSON array of strings (uPickle, no whitespace, UTF-8 kept). */
  def jsonStrings(xs: Seq[String]): String = upickle.default.write(xs.toVector)

  private def built[R](
      row: R,
      errors: Vector[ValidationError]
  ): Either[Vector[ValidationError], R] =
    if errors.isEmpty then Right(row) else Left(errors)

  private def checkId(field: String, value: String, expected: String)(
      ok: String => Boolean
  ): Vector[ValidationError] =
    if value != null && ok(value) then Vector.empty
    else Vector(MalformedStableId(field, String.valueOf(value), expected))

  def researcherNode(r: CanonicalResearcher): Either[Vector[ValidationError], NeptuneNodeRow] =
    val keys = NameKey.keysOf(r.dblpPersonNames)
    val row = NeptuneNodeRow(
      NeptuneLabel.Researcher,
      r.researcherId,
      Vector(
        s(r.displayName),
        s(jsonStrings(r.dblpPersonNames)),
        NameKey.encodeList(keys).toOption.map(NeptuneValue.Str(_)),
        s(upickle.default.write(r.externalIds)),
        s(r.mergeStatus.toString),
        s(r.identityStatus.toString),
        d(r.identityConfidence),
        s(Option(r.provenance).map(_.runId).orNull)
      )
    )
    val runId = Option(r.provenance).map(_.runId).orNull
    built(
      row,
      checkId("researcherId", r.researcherId, "researcher ID")(IdFormats.isResearcherId) ++
        checkId("graphRunId", runId, "run ID")(IdFormats.RunIdForm.matches) ++ validate(row)
    )

  /** `dblpKey` is the source record ID when the work was read from DBLP. */
  def workNode(w: WorkRecord): Either[Vector[ValidationError], NeptuneNodeRow] =
    val row = NeptuneNodeRow(
      NeptuneLabel.Work,
      w.workId,
      Vector(
        s(w.title),
        w.year.map(NeptuneValue.IntV(_)),
        so(w.venueId),
        so(w.doi),
        Option.when(w.source == SourceType.DBLP)(NeptuneValue.Str(w.sourceRecordId))
      )
    )
    built(row, checkId("workId", w.workId, "work ID")(IdFormats.isWorkId) ++ validate(row))

  def venueNode(v: Venue): Either[Vector[ValidationError], NeptuneNodeRow] =
    val row = NeptuneNodeRow(
      NeptuneLabel.Venue,
      v.venueId,
      Vector(s(v.name), so(v.venueType), s(jsonStrings(v.issns)))
    )
    built(row, checkId("venueId", v.venueId, "entity ID")(IdFormats.isEntityId) ++ validate(row))

  def topicNode(t: Topic): Either[Vector[ValidationError], NeptuneNodeRow] =
    val row = NeptuneNodeRow(NeptuneLabel.Topic, t.topicId, Vector(s(t.name), so(t.parentTopicId)))
    built(row, checkId("topicId", t.topicId, "entity ID")(IdFormats.isEntityId) ++ validate(row))

  def institutionNode(x: Institution): Either[Vector[ValidationError], NeptuneNodeRow] =
    val row = NeptuneNodeRow(
      NeptuneLabel.Institution,
      x.institutionId,
      Vector(s(x.name), so(x.rorId), so(x.countryCode))
    )
    built(
      row,
      checkId("institutionId", x.institutionId, "entity ID")(IdFormats.isEntityId) ++ validate(row)
    )

  def researcherMetricsNode(m: ResearcherMetrics): Either[Vector[ValidationError], NeptuneNodeRow] =
    ResearcherMetricsNodeId.of(m.researcherId, m.windowId) match
      case Left(e)   => Left(Vector(e))
      case Right(id) =>
        val w = m.window
        val row = NeptuneNodeRow(
          NeptuneLabel.ResearcherMetrics,
          id,
          Vector(
            s(m.researcherId),
            s(m.windowId),
            Option(w).map(x => NeptuneValue.IntV(x.startYear)),
            Option(w).map(x => NeptuneValue.IntV(x.endYear)),
            l(m.publicationCount),
            l(m.distinctCoauthorCount),
            l(m.totalCoauthorOccurrences),
            d(m.averageCoauthorsPerPaper),
            l(m.maximumCoauthorsOnOnePaper),
            s(jsonStrings(m.maximumTeamWorkIds)),
            l(m.maximumTeamWorkCount),
            l(m.weightedDegree),
            s(m.componentId),
            l(m.componentSize),
            Some(NeptuneValue.BoolV(m.inLargestComponent)),
            so(m.communityId),
            m.communitySize.map(NeptuneValue.LongV(_)),
            m.approximateBetweenness.map(NeptuneValue.DoubleV(_)),
            m.crossCommunityDegree.map(NeptuneValue.LongV(_)),
            m.distinctOtherCommunityCount.map(NeptuneValue.LongV(_)),
            m.participationCoefficient.map(NeptuneValue.DoubleV(_)),
            m.bridgeScore.map(NeptuneValue.DoubleV(_)),
            m.coreness.map(NeptuneValue.IntV(_)),
            s(Option(m.provenance).map(_.runId).orNull)
          )
        )
        val runId = Option(m.provenance).map(_.runId).orNull
        built(
          row,
          checkId("graphRunId", runId, "run ID")(IdFormats.RunIdForm.matches) ++ validate(row)
        )

  private def relId(
      t: NeptuneRelType,
      start: String,
      end: String,
      discriminator: Option[String]
  ): Either[Vector[ValidationError], String] =
    NeptuneRelationshipId.of(t.toString, start, end, discriminator).left.map(Vector(_))

  /** One AUTHORED relationship per authorship record (one per author mention). */
  def authored(a: AuthorshipRecord): Either[Vector[ValidationError], NeptuneRelRow] =
    val idErrors =
      checkId("researcherId", a.researcherId, "researcher ID")(IdFormats.isResearcherId) ++
        checkId("workId", a.workId, "work ID")(IdFormats.isWorkId) ++
        checkId("mentionId", a.mentionId, "mention ID")(IdFormats.MentionIdForm.matches)
    if idErrors.nonEmpty then Left(idErrors)
    else
      relId(NeptuneRelType.AUTHORED, a.researcherId, a.workId, Some(a.mentionId)).flatMap { id =>
        val row = NeptuneRelRow(
          NeptuneRelType.AUTHORED,
          id,
          a.researcherId,
          a.workId,
          Vector(
            i(a.authorPosition),
            s(a.mentionId),
            d(a.matchConfidence),
            s(Option(a.matchOutcome).map(_.toString).orNull)
          )
        )
        built(row, validate(row))
      }

  /** One COAUTHORED_WITH relationship per coauthor edge (per window), ID = the coauthor edge ID. */
  def coauthoredWith(e: CoauthorEdge): Either[Vector[ValidationError], NeptuneRelRow] =
    val row = NeptuneRelRow(
      NeptuneRelType.COAUTHORED_WITH,
      e.edgeId,
      e.researcherA,
      e.researcherB,
      Vector(
        s(e.windowId),
        l(e.jointPublicationCount),
        i(e.firstCollaborationYear),
        i(e.lastCollaborationYear),
        s(jsonStrings(e.representativeWorkIds)),
        l(e.supportRowCount)
      )
    )
    val order =
      if e.researcherA != null && e.researcherB != null && e.researcherA.compareTo(
          e.researcherB
        ) >= 0
      then Vector(NonCanonicalPairOrder("researcherA/researcherB", e.researcherA, e.researcherB))
      else Vector.empty
    built(
      row,
      checkId("edgeId", e.edgeId, "coauthor edge ID")(IdFormats.CoauthorEdgeIdForm.matches) ++
        checkId("researcherA", e.researcherA, "researcher ID")(IdFormats.isResearcherId) ++
        checkId("researcherB", e.researcherB, "researcher ID")(IdFormats.isResearcherId) ++
        order ++ validate(row)
    )

  /** HAS_METRICS from the researcher to its metrics node of one window. */
  def hasMetrics(m: ResearcherMetrics): Either[Vector[ValidationError], NeptuneRelRow] =
    for
      node <- ResearcherMetricsNodeId.of(m.researcherId, m.windowId).left.map(Vector(_))
      id <- relId(NeptuneRelType.HAS_METRICS, m.researcherId, node, None)
      row = NeptuneRelRow(
        NeptuneRelType.HAS_METRICS,
        id,
        m.researcherId,
        node,
        Vector(s(m.windowId))
      )
      ok <- built(row, validate(row))
    yield ok

  /** PUBLISHED_IN from the work to its venue; None when the work has no venue. */
  def publishedIn(w: WorkRecord): Option[Either[Vector[ValidationError], NeptuneRelRow]] =
    w.venueId.map { venue =>
      relId(NeptuneRelType.PUBLISHED_IN, w.workId, venue, None).flatMap { id =>
        val row = NeptuneRelRow(NeptuneRelType.PUBLISHED_IN, id, w.workId, venue, Vector.empty)
        built(row, validate(row))
      }
    }

  /** One HAS_TOPIC per distinct topic of the work (only where topic IDs exist). */
  def hasTopic(w: WorkRecord): Vector[Either[Vector[ValidationError], NeptuneRelRow]] =
    w.topicIds.distinct.map { topic =>
      relId(NeptuneRelType.HAS_TOPIC, w.workId, topic, None).flatMap { id =>
        val row = NeptuneRelRow(NeptuneRelType.HAS_TOPIC, id, w.workId, topic, Vector.empty)
        built(row, validate(row))
      }
    }

  /** One AFFILIATED_WITH per distinct institution of the researcher (only where rows exist). */
  def affiliatedWith(
      r: CanonicalResearcher
  ): Vector[Either[Vector[ValidationError], NeptuneRelRow]] =
    r.institutionIds.distinct.map { inst =>
      relId(NeptuneRelType.AFFILIATED_WITH, r.researcherId, inst, None).flatMap { id =>
        val row =
          NeptuneRelRow(NeptuneRelType.AFFILIATED_WITH, id, r.researcherId, inst, Vector.empty)
        built(row, validate(row))
      }
    }
