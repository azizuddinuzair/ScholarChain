package scholarchain.entityresolutionllm.runner

import scholarchain.core.model.{
  AuthorMention,
  MatchEntityKind,
  MatchRefKind,
  SourceAuthorProfile,
  SourceRef,
  SourceType,
  WorkRecord
}
import scholarchain.entityresolution.scoring.{CandidatePairId, PairDecision}
import scholarchain.entityresolutionllm.io.Csv

/** The source records the review queue shows, indexed by the keys candidate endpoints use. */
final case class RecordIndex(
    mentions: Map[String, (WorkRecord, AuthorMention)],
    profiles: Map[String, SourceAuthorProfile],
    worksByRef: Map[(SourceType, String), WorkRecord],
    worksById: Map[String, Vector[WorkRecord]],
    venueNames: Map[String, String]
)

/** The fields of one side of a pair, as shown to the human labeller. */
final case class SideView(
    kind: String,
    id: String,
    dataset: String,
    sourceRecordId: String,
    name: String,
    nameVariants: String,
    title: String,
    year: String,
    venue: String,
    coauthorsOrAuthors: String,
    affiliations: String,
    identifiers: String,
    authorPosition: String,
    found: Boolean
):
  def cells: Vector[String] = Vector(
    kind,
    id,
    dataset,
    sourceRecordId,
    name,
    nameVariants,
    title,
    year,
    venue,
    coauthorsOrAuthors,
    affiliations,
    identifiers,
    authorPosition,
    if found then "yes" else "no"
  )

/** Review-queue rendering. The labeller file shows only source fields; the system decision, score,
  * features, rules, reason codes, stratum, and policy are written only to the separate mapping
  * file.
  */
object ReviewQueue:

  val SideColumns: Vector[String] = Vector(
    "kind",
    "id",
    "dataset",
    "source_record_id",
    "name",
    "name_variants",
    "title",
    "year",
    "venue",
    "coauthors_or_authors",
    "affiliations",
    "identifiers",
    "author_position",
    "record_found"
  )

  /** Header of `review-queue.csv` (what the labeller sees). */
  val QueueHeader: Vector[String] =
    Vector("queue_row", "candidate_pair_id", "entity_kind") ++
      SideColumns.map("left_" + _) ++ SideColumns.map("right_" + _)

  /** Header of the hidden mapping file. */
  val MappingHeader: Vector[String] = Vector(
    "queue_row",
    "candidate_pair_id",
    "entity_kind",
    "source_kind",
    "source_id",
    "target_kind",
    "target_id",
    "input_stage",
    "stratum",
    "stratum_weight",
    "stratum_population",
    "stratum_sample_size",
    "inclusion_probability",
    "match_path",
    "decision",
    "decision_score",
    "confidence",
    "llm_eligible",
    "rules_fired",
    "reason_codes",
    "feature_set_version",
    "features_json",
    "policy_version",
    "scoring_rules_version",
    "er_run_id",
    "input_run_id"
  )

  private def join(xs: Seq[String]): String =
    xs.map(_.trim).filter(_.nonEmpty).distinct.mkString("; ")

  private def ids(pairs: (String, Option[String])*): String =
    join(pairs.collect { case (k, Some(v)) if v.trim.nonEmpty => s"$k=$v" })

  private def venue(ix: RecordIndex, w: WorkRecord): String =
    w.venueId.fold("")(v => ix.venueNames.getOrElse(v, v))

  private def missing(kind: MatchRefKind, id: String): SideView =
    SideView(kind.toString, id, "", "", "", "", "", "", "", "", "", "", "", found = false)

  private def workView(kind: MatchRefKind, id: String, ix: RecordIndex, w: WorkRecord): SideView =
    SideView(
      kind.toString,
      id,
      w.source.toString,
      w.sourceRecordId,
      "",
      "",
      w.title,
      w.year.fold("")(_.toString),
      venue(ix, w),
      join(w.authors.sortBy(_.position).map(_.rawName)),
      join(w.authors.flatMap(_.affiliationRaw)),
      ids(
        "work_id" -> Some(w.workId),
        "doi" -> w.doi,
        "arxiv" -> w.arxivId,
        "type" -> w.publicationType
      ),
      "",
      found = true
    )

  /** The source record of a SOURCE_RECORD endpoint `DATASET:recordId`. */
  def parseSourceRecord(id: String): Option[(SourceType, String)] =
    val i = id.indexOf(':')
    if i <= 0 then None
    else SourceType.values.find(_.toString == id.take(i)).map(_ -> id.drop(i + 1))

  /** The view of one endpoint. `other` is the opposite endpoint's source record, when known, so a
    * WORK target is shown from the provenance record that is not the source side.
    */
  def side(
      kind: MatchRefKind,
      id: String,
      sources: Vector[SourceRef],
      exclude: Option[(SourceType, String)],
      ix: RecordIndex
  ): SideView =
    kind match
      case MatchRefKind.MENTION =>
        ix.mentions.get(id).fold(missing(kind, id)) { (w, a) =>
          val others = w.authors.sortBy(_.position).filterNot(_.mentionId == id).map(_.rawName)
          SideView(
            kind.toString,
            id,
            w.source.toString,
            w.sourceRecordId,
            a.rawName,
            "",
            w.title,
            w.year.fold("")(_.toString),
            venue(ix, w),
            join(others),
            a.affiliationRaw.getOrElse(""),
            ids(
              "orcid" -> a.orcid,
              "source_author_id" -> a.sourceAuthorId,
              "work_id" -> Some(w.workId),
              "doi" -> w.doi
            ),
            s"${a.position + 1} of ${w.authors.size}",
            found = true
          )
        }
      case MatchRefKind.SOURCE_AUTHOR_PROFILE =>
        ix.profiles.get(id).fold(missing(kind, id)) { p =>
          val fullName = Seq(p.givenNames, p.familyName).flatten.mkString(" ")
          SideView(
            kind.toString,
            id,
            p.sourceType.toString,
            p.sourceAuthorId,
            p.displayName.getOrElse(fullName),
            join(p.nameVariants :+ fullName),
            "",
            "",
            "",
            "",
            join(p.affiliations.map { a =>
              val years = (a.startYear, a.endYear) match
                case (Some(s), Some(e)) => s" ($s-$e)"
                case (Some(s), None)    => s" ($s-)"
                case (None, Some(e))    => s" (-$e)"
                case _                  => ""
              a.organizationName + years
            }),
            ids(
              (Seq("orcid" -> p.orcid, "openalex" -> p.openAlexAuthorId) ++
                p.externalIds.map(e => e.idType -> Some(e.value)))*
            ),
            "",
            found = true
          )
        }
      case MatchRefKind.SOURCE_RECORD =>
        parseSourceRecord(id)
          .flatMap(ix.worksByRef.get)
          .fold(missing(kind, id))(w => workView(kind, id, ix, w))
      case MatchRefKind.WORK =>
        val fromProvenance = sources
          .map(s => (s.dataset, s.sourceRecordId))
          .filterNot(r => exclude.contains(r))
          .flatMap(ix.worksByRef.get)
          .find(_.workId == id)
        fromProvenance
          .orElse(
            ix.worksById
              .getOrElse(id, Vector.empty)
              .find(w => !exclude.contains((w.source, w.sourceRecordId)))
          )
          .fold(missing(kind, id))(w => workView(kind, id, ix, w))
      case _ => missing(kind, id)

  /** Both views of a decision's pair. */
  def views(d: PairDecision, ix: RecordIndex): (SideView, SideView) =
    val leftRef = d.sourceKind match
      case MatchRefKind.SOURCE_RECORD => parseSourceRecord(d.sourceId)
      case _                          => None
    (
      side(d.sourceKind, d.sourceId, d.sources, None, ix),
      side(d.targetKind, d.targetId, d.sources, leftRef, ix)
    )

  def queueRow(row: Int, d: PairDecision, ix: RecordIndex): Vector[String] =
    val (l, r) = views(d, ix)
    Vector(row.toString, CandidatePairId.of(d), d.entityKind.toString) ++ l.cells ++ r.cells

  /** Everything the endpoints need from the source records. */
  final case class Needs(
      mentions: Set[String],
      profiles: Set[String],
      workRefs: Set[(SourceType, String)],
      workIds: Set[String]
  )

  def needs(ds: Seq[PairDecision]): Needs =
    val endpoints = ds.flatMap(d => Seq(d.sourceKind -> d.sourceId, d.targetKind -> d.targetId))
    Needs(
      endpoints.collect { case (MatchRefKind.MENTION, id) => id }.toSet,
      endpoints.collect { case (MatchRefKind.SOURCE_AUTHOR_PROFILE, id) => id }.toSet,
      endpoints
        .collect { case (MatchRefKind.SOURCE_RECORD, id) => id }
        .flatMap(parseSourceRecord)
        .toSet ++
        ds.filter(_.entityKind == MatchEntityKind.WORK)
          .flatMap(_.sources.map(s => (s.dataset, s.sourceRecordId))),
      endpoints.collect { case (MatchRefKind.WORK, id) => id }.toSet
    )

  def render(header: Vector[String], rows: Seq[Vector[String]]): String =
    (Csv.row(header) +: rows.map(Csv.row)).mkString("", "\n", "\n")
