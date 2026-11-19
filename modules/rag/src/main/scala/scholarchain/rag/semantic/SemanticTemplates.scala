package scholarchain.rag.semantic

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.*
import scholarchain.core.semantic.*
import scholarchain.core.storage.VectorDocumentType

import TextSafety.{capped, clean, num}

/** One fact-file row of any document type (fact-file-v1). Templates read these rows only; they
  * never join other tables (Phase 8 repair 01, ruling H2).
  */
enum FactRow:
  case Researcher(row: ResearcherFactRow)
  case Community(row: CommunityFactRow)
  case Paper(row: WorkFactRow)
  case Path(row: PathFactRow)
  case TopicInstitution(row: TopicInstitutionFactRow)

  def documentType: VectorDocumentType = this match
    case Researcher(_)       => VectorDocumentType.RESEARCHER_PROFILE
    case Community(_)        => VectorDocumentType.COLLABORATION_COMMUNITY
    case Paper(_)            => VectorDocumentType.PAPER_ABSTRACT
    case Path(_)             => VectorDocumentType.COLLABORATION_PATH
    case TopicInstitution(_) => VectorDocumentType.TOPIC_INSTITUTION_SUMMARY

  def entityId: String = this match
    case Researcher(r)       => r.entityId
    case Community(r)        => r.entityId
    case Paper(r)            => r.entityId
    case Path(r)             => r.entityId
    case TopicInstitution(r) => r.entityId

  def windowId: String = this match
    case Researcher(r)       => r.windowId
    case Community(r)        => r.windowId
    case Paper(r)            => r.windowId
    case Path(r)             => r.windowId
    case TopicInstitution(r) => r.windowId

  def provenance: Provenance = this match
    case Researcher(r)       => r.provenance
    case Community(r)        => r.provenance
    case Paper(r)            => r.provenance
    case Path(r)             => r.provenance
    case TopicInstitution(r) => r.provenance

/** A rendered text and what the semantic document needs besides it.
  *
  * @param sourceRecordIds
  *   the entity ID first, then the stable IDs of the other records whose values the text copies
  *   (venue nodes for venue names, researcher nodes for author names), distinct.
  * @param listsShortened
  *   true when at least one list was cut to fit the text limit.
  * @param fieldCap
  *   the free-text field cap the text was rendered with ([[TextSafety.FieldCaps]]).
  * @param identityUncertain
  *   true for a researcher profile whose identity is not fully resolved (the text says so).
  */
final case class Rendered(
    text: String,
    sourceRecordIds: Vector[String],
    sourceDataset: SourceType,
    listsShortened: Boolean,
    fieldCap: Int,
    identityUncertain: Boolean
)

/** The semantic-templates-v1 rendering templates: one deterministic template per document type,
  * built only from fact-file fields.
  *
  * Rules every template keeps:
  *   - Every number in a text is the exact value of a fact-row field ([[TextSafety.num]]); no
  *     template computes, rounds, counts, or numbers anything, and template wording has no digits.
  *   - Fact strings are data: they are cleaned ([[TextSafety.clean]]) and copied, never
  *     interpreted.
  *   - A text longer than the limit loses list items first (lowest-priority list first, from the
  *     end), never a fixed line with numbers; only when every list is empty are free-text fields
  *     capped harder. A text that still does not fit is refused (fail closed).
  *   - A researcher profile states its identity status in plain words in a fixed line.
  */
object SemanticTemplates:
  val Version: String = "semantic-templates-v1"

  /** Marker appended to a list label when the list was cut (no digits, by design). */
  val ShortenedMarker: String = " (list shortened)"

  private enum Block:
    /** A line that is never cut; `render` receives the free-text field cap. Empty means omitted. */
    case Fixed(render: Int => String)

    /** A list line `label: a; b; c.` whose items may be cut from the end. Lists with the lowest
      * `cutOrder` lose items first. Omitted when empty.
      */
    case Listed(label: String, items: Vector[Int => String], cutOrder: Int)

  import Block.*

  private def fixed(s: String): Block = Fixed(_ => s)
  private def listed(label: String, items: Vector[String], cutOrder: Int): Block =
    Listed(label, items.map(s => (_: Int) => s), cutOrder)
  private def listedText(label: String, items: Vector[String], cutOrder: Int): Block =
    Listed(label, items.map(s => (cap: Int) => capped(s, cap)), cutOrder)

  private def ids(xs: Vector[String]): Vector[String] =
    Option(xs).getOrElse(Vector.empty).map(clean).filter(_.nonEmpty)

  private def renderBlocks(blocks: Vector[Block], keep: Array[Int], cap: Int): String =
    val lines = blocks.zipWithIndex.flatMap {
      case (Fixed(r), _) =>
        val s = r(cap)
        Option.when(s.nonEmpty)(s)
      case (Listed(label, items, _), i) =>
        val k = keep(i)
        Option.when(k > 0) {
          val mark = if k < items.size then ShortenedMarker else ""
          s"$label$mark: ${items.take(k).map(_(cap)).mkString("; ")}."
        }
    }
    lines.mkString("\n")

  /** Renders blocks within `maxChars`, cutting lists before anything else. */
  private def fit(blocks: Vector[Block], maxChars: Int): Either[String, (String, Boolean, Int)] =
    val full = blocks.map {
      case Listed(_, items, _) => items.size
      case _                   => 0
    }.toArray
    TextSafety.FieldCaps.iterator
      .map { cap =>
        val keep = full.clone()
        var text = renderBlocks(blocks, keep, cap)
        var cuttable = true
        while text.length > maxChars && cuttable do
          val candidates = blocks.indices.filter(i => keep(i) > 0)
          if candidates.isEmpty then cuttable = false
          else
            val i = candidates.minBy(i =>
              blocks(i) match
                case Listed(_, _, order) => (order, -i)
                case _                   => (Int.MaxValue, -i)
            )
            keep(i) -= 1
            text = renderBlocks(blocks, keep, cap)
        (text, !keep.sameElements(full), cap)
      }
      .find(_._1.length <= maxChars)
      .toRight(s"the text does not fit in $maxChars characters even with every list cut")

  /** The dataset stored as vector metadata: DBLP when it is a source, otherwise the first source.
    */
  private def datasetOf(p: Provenance): Either[String, SourceType] =
    Option(p).flatMap(x => Option(x.sources)).getOrElse(Vector.empty).filter(_ != null) match
      case srcs if srcs.isEmpty => Left("the row has no provenance source")
      case srcs if srcs.exists(_.dataset == SourceType.DBLP) => Right(SourceType.DBLP)
      case srcs                                              => Right(srcs.head.dataset)

  private def sourceIds(entityId: String, others: Vector[String]): Vector[String] =
    (entityId +: others.filter(s => s != null && IdFormats.isEntityId(s))).distinct

  // ---- identity ----------------------------------------------------------------------------------

  /** The identity line of a researcher profile, in plain words. Fully resolved means MERGED or
    * UNMERGED with ACCEPTED identity ([[ResearcherIdentityFacts.fullyResolved]]); anything else
    * says that the name may cover more than one person and gives the statuses.
    */
  def identityLine(i: ResearcherIdentityFacts): String =
    val statuses =
      s"merge status ${i.mergeStatus}, identity status ${i.identityStatus}, merge cluster size " +
        s"${num(i.mergeClusterSize.toLong)}, identity confidence ${num(i.identityConfidence)}"
    if i.fullyResolved then s"Identity: resolved ($statuses)."
    else
      val why = i.mergeStatus match
        case MergeStatus.MERGED =>
          "several DBLP names were combined into this profile, but the link is not confirmed"
        case MergeStatus.UNMERGED =>
          "this name has not been confirmed as a single person"
        case MergeStatus.REJECTED_OVERSIZE =>
          "a proposed merge of similar names was rejected as too large, so the names stay separate"
        case MergeStatus.REJECTED_CONFLICT =>
          "a proposed merge of similar names was rejected because of conflicting evidence"
        case MergeStatus.REJECTED_ID_CONFLICT =>
          "a proposed merge was rejected because the names carry different ORCID iDs"
        case MergeStatus.REJECTED_HOMONYM =>
          "a proposed merge was rejected because the names are different DBLP homonyms"
      s"Identity: not fully resolved; this name may cover more than one person ($why; $statuses)."

  // ---- templates ---------------------------------------------------------------------------------

  private def researcher(r: ResearcherFactRow): Vector[Block] =
    val f = r.fact
    val graphLine = Vector(
      f.communityId.map(c => s"Community: ${clean(c)}."),
      f.coreness.map(k => s"Coreness: ${num(k.toLong)}."),
      f.participationCoefficient.map(p => s"Participation coefficient: ${num(p)}.")
    ).flatten.mkString(" ")
    Vector(
      Fixed(cap => s"Researcher profile: ${capped(f.displayName, cap)}."),
      fixed(s"Researcher ID: ${clean(f.researcherId)}."),
      fixed(identityLine(r.identity)),
      fixed(s"Window: ${clean(f.windowId)}."),
      fixed(
        s"Publications: ${num(f.publicationCount)}. Distinct coauthors: " +
          s"${num(f.distinctCoauthorCount)}. Average coauthors per paper: " +
          s"${num(f.averageCoauthorsPerPaper)}. Most coauthors on one paper: " +
          s"${num(f.maximumCoauthorsOnOnePaper)}. Weighted degree: ${num(f.weightedDegree)}."
      ),
      fixed(
        s"Collaboration component: ${clean(f.componentId)}, with ${num(f.componentSize)} " +
          "researchers."
      ),
      fixed(graphLine),
      listedText("DBLP names", Option(f.dblpPersonNames).getOrElse(Vector.empty), 2),
      listed(
        "External IDs",
        Option(f.externalIds)
          .getOrElse(Vector.empty)
          .map(e => s"${clean(e.idType)} ${clean(e.value)}"),
        6
      ),
      listed(
        "Top coauthors (researcher ID, joint publications)",
        Option(f.topCoauthors)
          .getOrElse(Vector.empty)
          .map(c => s"${clean(c.researcherId)} (${num(c.jointPublicationCount)})"),
        1
      ),
      listed(
        "Top venues (venue ID, publications)",
        Option(f.topVenues).getOrElse(Vector.empty).map(v => s"${clean(v.id)} (${num(v.count)})"),
        3
      ),
      listed("Representative works", ids(f.representativeWorkIds), 4),
      listed("Topics", ids(f.topicIds), 0),
      listed("Institutions", ids(f.institutionIds), 5)
    )

  private def community(r: CommunityFactRow): Vector[Block] =
    val f = r.fact
    val names = Option(r.venueNames).getOrElse(Vector.empty).map(v => v.venueId -> v.name).toMap
    Vector(
      fixed(s"Collaboration community: ${clean(f.communityId)}."),
      fixed(s"Window: ${clean(f.windowId)}."),
      fixed(
        s"Members: ${num(f.memberCount)}. Coauthor edges to other communities: " +
          s"${num(f.crossCommunityEdgeCount)}."
      ),
      Listed(
        "Top venues (venue, publications)",
        Option(f.topVenues).getOrElse(Vector.empty).map { v => (cap: Int) =>
          names.get(v.id) match
            case Some(n) => s"${capped(n, cap)} [${clean(v.id)}] (${num(v.count)})"
            case None    => s"${clean(v.id)} (${num(v.count)})"
        },
        3
      ),
      listed(
        "Top members (researcher ID, distinct coauthors)",
        Option(f.topMembers)
          .getOrElse(Vector.empty)
          .map(m => s"${clean(m.researcherId)} (${num(m.distinctCoauthorCount)})"),
        1
      ),
      listed("Representative works", ids(f.representativeWorkIds), 2),
      listed("Topics", ids(f.topicIds), 0)
    )

  private def paper(r: WorkFactRow): Vector[Block] =
    val f = r.fact
    val authors = Option(r.authors).getOrElse(Vector.empty)
    val authorLabel =
      if authors.size < r.authorCount then
        "Authors in author order (first authors only; the team size above is the full count)"
      else "Authors in author order"
    Vector(
      Fixed(cap => s"Paper: \"${capped(f.title, cap)}\"."),
      fixed(s"Work ID: ${clean(f.workId)}."),
      fixed(s"Year: ${num(f.year.toLong)}."),
      Fixed(cap =>
        (r.venueName, f.venueId) match
          case (Some(n), Some(v)) => s"Venue: ${capped(n, cap)} [${clean(v)}]."
          case (None, Some(v))    => s"Venue: ${clean(v)}."
          case _                  => "Venue: not recorded."
      ),
      fixed(s"Team size (distinct authors): ${num(r.authorCount.toLong)}."),
      listedText(authorLabel, authors.map(_.displayName), 1),
      listed("Topics", ids(f.topicIds), 0),
      fixed(s"Window: ${clean(f.windowId)}.")
    )

  private def path(r: PathFactRow): Vector[Block] =
    val f = r.fact
    val rIds = Option(f.researcherIds).getOrElse(Vector.empty)
    val names = Option(f.displayNames).getOrElse(Vector.empty)
    def nameOf(id: String): Option[String] =
      val i = rIds.indexOf(id)
      Option.when(i >= 0 && i < names.size)(names(i))
    def who(id: String, cap: Int): String =
      nameOf(id).fold(clean(id))(n => s"${capped(n, cap)} (${clean(id)})")
    def short(id: String, cap: Int): String = nameOf(id).fold(clean(id))(n => capped(n, cap))
    val status = f.status match
      case PathStatus.CONNECTED =>
        Vector(
          Some("Status: connected."),
          f.hopCount.map(h => s"Length: ${num(h.toLong)} hops."),
          Some(s"Joint publications along the path: ${num(f.totalJointPublicationCount)}."),
          for a <- f.firstCollaborationYear; b <- f.lastCollaborationYear
          yield s"Collaboration years: ${num(a.toLong)} to ${num(b.toLong)}."
        ).flatten.mkString(" ")
      case _ => "Status: not connected within the maximum search depth."
    val hops = Option(r.hops).getOrElse(Vector.empty)
    // A hop's numbers stay in a fixed line with the researchers' names; the long researcher and
    // edge IDs live in lists (cut first when a long path needs the room).
    val hopLines = hops.map(h =>
      Fixed(cap =>
        s"Hop: ${short(h.fromResearcherId, cap)} to ${short(h.toResearcherId, cap)}: " +
          s"${num(h.jointPublicationCount)} joint publications, years " +
          s"${num(h.firstCollaborationYear.toLong)} to ${num(h.lastCollaborationYear.toLong)}."
      )
    )
    val edges = listed("Coauthor edges in hop order", hops.map(h => clean(h.edgeId)), 0)
    val hopWorks = hops.map(h =>
      Listed(
        s"Representative works of the hop from ${short(h.fromResearcherId, TextSafety.FieldCaps.last)}" +
          s" to ${short(h.toResearcherId, TextSafety.FieldCaps.last)}",
        ids(h.representativeWorkIds).map(w => (_: Int) => w),
        0
      )
    )
    Vector(
      Fixed(cap =>
        s"Collaboration path: ${short(f.sourceResearcherId, cap)} to " +
          s"${short(f.targetResearcherId, cap)}."
      ),
      fixed(s"Path evidence ID: ${clean(f.pathEvidenceId)}."),
      fixed(s"Window: ${clean(f.windowId)}."),
      Fixed(cap =>
        s"Endpoints: ${who(f.sourceResearcherId, cap)} and ${who(f.targetResearcherId, cap)}."
      ),
      fixed(status),
      Listed(
        "Researchers in path order",
        rIds.map(id => (cap: Int) => who(id, cap)),
        2
      )
    ) ++ hopLines ++
      Vector(edges, listed("Representative works", ids(f.representativeWorkIds), 1)) ++ hopWorks

  private def topicInstitution(r: TopicInstitutionFactRow): Vector[Block] =
    (r.subject, r.institution, r.topic) match
      case (SummarySubject.INSTITUTION, Some(i), _) =>
        val extra = Vector(
          i.rorId.map(x => s"ROR ID: ${clean(x)}."),
          i.countryCode.map(x => s"Country code: ${clean(x)}.")
        ).flatten.mkString(" ")
        Vector(
          Fixed(cap => s"Institution: ${capped(i.name, cap)}."),
          fixed(s"Institution ID: ${clean(i.institutionId)}."),
          fixed(extra)
        )
      case (SummarySubject.TOPIC, _, Some(t)) =>
        Vector(
          Fixed(cap => s"Topic: ${capped(t.name, cap)}."),
          fixed(s"Topic ID: ${clean(t.topicId)}."),
          fixed(t.parentTopicId.fold("")(p => s"Parent topic ID: ${clean(p)}."))
        )
      case _ => Vector.empty

  /** Renders one fact row within `maxChars`. Left when the row cannot be rendered (no subject
    * record, no provenance source) or does not fit even with every list cut.
    */
  def render(row: FactRow, maxChars: Int): Either[String, Rendered] =
    val (blocks, others, uncertain) = row match
      case FactRow.Researcher(r) =>
        (researcher(r), Vector.empty[String], !r.identity.fullyResolved)
      case FactRow.Community(r) =>
        (community(r), Option(r.venueNames).getOrElse(Vector.empty).map(_.venueId), false)
      case FactRow.Paper(r) =>
        val authorIds = Option(r.authors).getOrElse(Vector.empty).map(_.researcherId)
        val venue = r.venueName.flatMap(_ => r.fact.venueId).toVector
        (paper(r), authorIds ++ venue, false)
      case FactRow.Path(r)             => (path(r), Vector.empty[String], false)
      case FactRow.TopicInstitution(r) => (topicInstitution(r), Vector.empty[String], false)
    if blocks.isEmpty then Left("the row has no subject record to render")
    else
      for
        dataset <- datasetOf(row.provenance)
        fitted <- fit(blocks, maxChars)
      yield
        val (text, shortened, cap) = fitted
        Rendered(text, sourceIds(row.entityId, others), dataset, shortened, cap, uncertain)
