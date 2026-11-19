package scholarchain.core.semantic

import upickle.default.ReadWriter

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.*
import scholarchain.core.storage.VectorDocumentType
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

// fact-file-v1 (Phase 8 step 1, repair 01 rulings H1 and H2).
//
// A fact file is one JSONL file per semantic document type, one row per line, sorted by entityId.
// Each row embeds one fact record of the accepted graph run unchanged (researcher-fact-v1,
// community-fact-v1, work-fact-v1, path-fact-v1, institution-v2, topic-v2), plus only the fields
// ruling H2 allows to be copied from other tables of the SAME graph run, joined by Spark stable IDs
// in the Spark fact-files stage. Rendering templates read fact files only and never join tables.
// Every copied field is listed, with its source table and schema version, in the fact-files
// manifest ([[FactFileContract.RequiredFieldSources]]).

/** Identity fields of one researcher, copied from the researcher node table
  * (`nodes/type=researcher`, canonical-researcher-v3) for the Phase 6 identity-uncertainty rule.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ResearcherIdentityFacts(
    mergeStatus: MergeStatus,
    identityStatus: MatchOutcome,
    mergeClusterSize: Int,
    identityConfidence: Double
) derives ReadWriter:
  /** True exactly when the identity is fully resolved: MERGED or UNMERGED, with ACCEPTED identity
    * status. Otherwise the profile must state the uncertainty in plain words (Phase 6 ruling).
    */
  def fullyResolved: Boolean =
    (mergeStatus == MergeStatus.MERGED || mergeStatus == MergeStatus.UNMERGED) &&
      identityStatus == MatchOutcome.ACCEPTED

/** A venue ID and its display name, copied from the venue node table (venue-v2 `name`). */
@upickle.implicits.allowUnknownKeys(false)
final case class VenueName(venueId: String, name: String) derives ReadWriter

/** One author of a work: the researcher ID and its display name, copied from the researcher node
  * table (canonical-researcher-v3 `displayName`).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class AuthorName(researcherId: String, displayName: String) derives ReadWriter

/** Subject of a topic-institution-summary row. */
enum SummarySubject derives ReadWriter:
  case INSTITUTION, TOPIC

/** researcher-profile fact row: one all-years researcher fact plus the researcher's identity facts.
  *
  * @param entityId
  *   equals `fact.researcherId`.
  * @param windowId
  *   equals `fact.windowId`.
  * @param provenance
  *   runId equals `fact.provenance.runId` (the same graph run); sources include every source of the
  *   fact (and may add the sources of the joined records).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ResearcherFactRow(
    schemaVersion: String,
    documentType: VectorDocumentType,
    entityId: String,
    windowId: String,
    fact: ResearcherFact,
    identity: ResearcherIdentityFacts,
    provenance: Provenance
) derives ReadWriter

/** collaboration-community fact row: one all-years community fact plus the display names of its top
  * venues.
  *
  * @param venueNames
  *   names of venues listed in `fact.topVenues`, in that order, each venue at most once; a venue
  *   with no venue node is omitted.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class CommunityFactRow(
    schemaVersion: String,
    documentType: VectorDocumentType,
    entityId: String,
    windowId: String,
    fact: CommunityFact,
    venueNames: Vector[VenueName],
    provenance: Provenance
) derives ReadWriter

/** paper-abstract fact row: one all-years work fact (ruling H1: works without an author team have
  * no work fact and no row) plus author names and the venue name.
  *
  * @param authors
  *   the first [[FactFileContract.MaxAuthorNames]] researchers of `fact.authorResearcherIds`
  *   (first-author-position order), with display names.
  * @param authorCount
  *   total number of distinct authors; equals `fact.teamSize`.
  * @param venueName
  *   display name of `fact.venueId`; None when the work has no venue or the venue has no node.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class WorkFactRow(
    schemaVersion: String,
    documentType: VectorDocumentType,
    entityId: String,
    windowId: String,
    fact: WorkFact,
    authors: Vector[AuthorName],
    authorCount: Int,
    venueName: Option[String],
    provenance: Provenance
) derives ReadWriter

/** collaboration-path fact row: one path fact plus its hops, copied from the path-evidence table
  * (path-evidence-v1 `hops`).
  *
  * @param hops
  *   one hop per consecutive pair of `fact.researcherIds` when CONNECTED; empty otherwise. Their
  *   joint publication counts sum to `fact.totalJointPublicationCount`, and their years span
  *   exactly `fact.firstCollaborationYear` to `fact.lastCollaborationYear`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class PathFactRow(
    schemaVersion: String,
    documentType: VectorDocumentType,
    entityId: String,
    windowId: String,
    fact: PathFact,
    hops: Vector[PathHop],
    provenance: Provenance
) derives ReadWriter

/** topic-institution-summary fact row: one institution node or one topic node.
  *
  * @param windowId
  *   institutions and topics have no window; the row carries the selected (all-years) window ID of
  *   the fact files, which every vector key needs.
  * @param institution
  *   defined exactly when `subject` is INSTITUTION; `entityId` is its institution ID.
  * @param topic
  *   defined exactly when `subject` is TOPIC; `entityId` is its topic ID.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class TopicInstitutionFactRow(
    schemaVersion: String,
    documentType: VectorDocumentType,
    entityId: String,
    windowId: String,
    subject: SummarySubject,
    institution: Option[Institution],
    topic: Option[Topic],
    provenance: Provenance
) derives ReadWriter

/** One field of a fact-file row and the source table it is copied from.
  *
  * @param field
  *   field path in the row (`fact` is the whole embedded record).
  * @param tableName
  *   source table name as written in the graph run's `load-manifests/s3.json`.
  * @param sourceSchemaVersion
  *   schema version of that table.
  * @param sourceField
  *   column copied (`*` for the whole record).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class FieldSource(
    documentType: VectorDocumentType,
    field: String,
    tableName: String,
    sourceSchemaVersion: String,
    sourceField: String
) derives ReadWriter

/** One source table read by the fact-files stage, with the files it verified against the graph
  * run's `load-manifests/s3.json` (path, SHA-256, bytes) before reading.
  *
  * @param path
  *   table path as in `s3.json` (starts with `run=<graph run hex>/`).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class FactSourceTable(
    tableName: String,
    path: String,
    schemaVersion: String,
    rowCount: Long,
    files: Vector[LoadFile]
) derives ReadWriter

/** One written fact file. `path` is relative to the fact-file root ([[FactFilesLayout]]). */
@upickle.implicits.allowUnknownKeys(false)
final case class FactFileEntry(
    path: String,
    documentType: VectorDocumentType,
    rowCount: Long,
    bytes: Long,
    sha256: String
) derives ReadWriter

/** Manifest of the fact files exported from one graph run (fact-files-manifest-v1). An operational
  * record without provenance, like [[scholarchain.core.storage.LoadFilesManifest]]: it names the
  * source graph run, the selected window, every source table it verified, and the source of every
  * copied field.
  *
  * @param selectedWindowId
  *   the window of every row (the all-years window).
  * @param files
  *   exactly one file per document type, in [[VectorDocumentType]] order.
  * @param sourceTables
  *   exactly the tables named in `fieldSources`, each once, in first-use order.
  * @param fieldSources
  *   exactly [[FactFileContract.RequiredFieldSources]].
  */
@upickle.implicits.allowUnknownKeys(false)
final case class FactFilesManifest(
    schemaVersion: String,
    graphRunId: String,
    selectedWindowId: String,
    files: Vector[FactFileEntry],
    sourceTables: Vector[FactSourceTable],
    fieldSources: Vector[FieldSource]
) derives ReadWriter

/** Local fact-file layout (fact-file-v1), under `scholarchain.embeddingOutput.factFileRoot`:
  *
  * {{{
  * run=<graph run hex>/
  *   researcher-profile.jsonl            ResearcherFactRow per line
  *   collaboration-community.jsonl       CommunityFactRow per line
  *   paper-abstract.jsonl                WorkFactRow per line
  *   collaboration-path.jsonl            PathFactRow per line
  *   topic-institution-summary.jsonl     TopicInstitutionFactRow per line
  *   fact-files-manifest.json            FactFilesManifest
  * }}}
  *
  * Every file is UTF-8, one compact JSON object per line, each line ending in `\n`, rows sorted by
  * `entityId` (ascending UTF-16 code units, the `String` order). An empty file has zero bytes.
  */
object FactFilesLayout:
  val ManifestFileName: String = "fact-files-manifest.json"

  def runDir(graphRunId: String): String = s"run=${graphRunId.stripPrefix("sc:run:")}"

  def fileName(documentType: VectorDocumentType): String = s"${documentType.wireName}.jsonl"

  def filePath(graphRunId: String, documentType: VectorDocumentType): String =
    s"${runDir(graphRunId)}/${fileName(documentType)}"

  def manifestPath(graphRunId: String): String = s"${runDir(graphRunId)}/$ManifestFileName"

/** The fact-file-v1 contract: row validators, required field sources, and the manifest validator.
  */
object FactFileContract:
  val Version: String = SchemaVersions.FactFile

  /** Ruling H2: paper summaries carry at most the first 25 author names plus the total author
    * count.
    */
  val MaxAuthorNames: Int = 25

  /** Source table names, as written in the graph run's `load-manifests/s3.json`. */
  object Tables:
    val ResearcherFact = "researcher-fact"
    val CommunityFact = "community-fact"
    val WorkFact = "work-fact"
    val PathFact = "path-fact"
    val Researcher = "researcher"
    val Venue = "venue"
    val PathEvidence = "path-evidence"
    val Institution = "institution"
    val Topic = "topic"

  private def src(
      t: VectorDocumentType,
      field: String,
      table: String,
      version: String,
      column: String
  ) = FieldSource(t, field, table, version, column)

  /** Every field of every row type and its source (ruling H2). A manifest lists exactly these, in
    * this order.
    */
  val RequiredFieldSources: Vector[FieldSource] =
    import VectorDocumentType.*
    import SchemaVersions as V
    Vector(
      src(RESEARCHER_PROFILE, "fact", Tables.ResearcherFact, V.ResearcherFact, "*"),
      src(
        RESEARCHER_PROFILE,
        "identity.mergeStatus",
        Tables.Researcher,
        V.CanonicalResearcher,
        "mergeStatus"
      ),
      src(
        RESEARCHER_PROFILE,
        "identity.identityStatus",
        Tables.Researcher,
        V.CanonicalResearcher,
        "identityStatus"
      ),
      src(
        RESEARCHER_PROFILE,
        "identity.mergeClusterSize",
        Tables.Researcher,
        V.CanonicalResearcher,
        "mergeClusterSize"
      ),
      src(
        RESEARCHER_PROFILE,
        "identity.identityConfidence",
        Tables.Researcher,
        V.CanonicalResearcher,
        "identityConfidence"
      ),
      src(COLLABORATION_COMMUNITY, "fact", Tables.CommunityFact, V.CommunityFact, "*"),
      src(COLLABORATION_COMMUNITY, "venueNames.name", Tables.Venue, V.Venue, "name"),
      src(PAPER_ABSTRACT, "fact", Tables.WorkFact, V.WorkFact, "*"),
      src(
        PAPER_ABSTRACT,
        "authors.researcherId",
        Tables.WorkFact,
        V.WorkFact,
        "authorResearcherIds"
      ),
      src(
        PAPER_ABSTRACT,
        "authors.displayName",
        Tables.Researcher,
        V.CanonicalResearcher,
        "displayName"
      ),
      src(PAPER_ABSTRACT, "authorCount", Tables.WorkFact, V.WorkFact, "teamSize"),
      src(PAPER_ABSTRACT, "venueName", Tables.Venue, V.Venue, "name"),
      src(COLLABORATION_PATH, "fact", Tables.PathFact, V.PathFact, "*"),
      src(COLLABORATION_PATH, "hops", Tables.PathEvidence, V.PathEvidence, "hops"),
      src(TOPIC_INSTITUTION_SUMMARY, "institution", Tables.Institution, V.Institution, "*"),
      src(TOPIC_INSTITUTION_SUMMARY, "topic", Tables.Topic, V.Topic, "*")
    )

  // ---- row validators ---------------------------------------------------------------------------

  /** Checks shared by every row: schema, document type, entity and window IDs, and provenance tied
    * to the embedded record's (same run, sources included).
    */
  private def common(
      c: Checks,
      schemaVersion: String,
      documentType: VectorDocumentType,
      expected: VectorDocumentType,
      entityId: String,
      windowId: String,
      p: Provenance,
      embedded: Option[Provenance]
  ): Unit =
    c.schema(schemaVersion, Version)
    c.require(documentType == expected, "documentType", s"must be ${expected.wireName}")
    c.entityId("entityId", entityId)
    c.windowId("windowId", windowId)
    c.provenance(Version, p)
    c.policyVersionRequired(p)
    for row <- Option(p); e <- embedded.flatMap(Option(_)) do
      c.require(
        row.runId == e.runId,
        "provenance.runId",
        "must equal the embedded record's run ID (the same graph run)"
      )
      if row.sources != null && e.sources != null then
        c.require(
          e.sources.forall(row.sources.contains),
          "provenance.sources",
          "must include every source of the embedded record"
        )

  private def embeddedErrors(c: Checks, field: String, es: Vector[ValidationError]): Unit =
    es.foreach(e => c.add(InvalidField(field, e.message)))

  def researcherRow(r: ResearcherFactRow): Vector[ValidationError] =
    val c = Checks("ResearcherFactRow")
    if r.fact == null then c.add(BlankField("fact"))
    if r.identity == null then c.add(BlankField("identity"))
    common(
      c,
      r.schemaVersion,
      r.documentType,
      VectorDocumentType.RESEARCHER_PROFILE,
      r.entityId,
      r.windowId,
      r.provenance,
      Option(r.fact).map(_.provenance)
    )
    Option(r.fact).foreach { f =>
      embeddedErrors(c, "fact", Validators.researcherFact(f))
      c.require(r.entityId == f.researcherId, "entityId", "must equal fact.researcherId")
      c.require(r.windowId == f.windowId, "windowId", "must equal fact.windowId")
    }
    Option(r.identity).foreach { i =>
      if i.mergeStatus == null then c.add(BlankField("identity.mergeStatus"))
      if i.identityStatus == null then c.add(BlankField("identity.identityStatus"))
      c.confidence("identity.identityConfidence", i.identityConfidence)
      c.require(
        i.identityStatus != MatchOutcome.REJECTED,
        "identity.identityStatus",
        "must not be REJECTED"
      )
      val sizeOk = i.mergeStatus match
        case MergeStatus.UNMERGED => i.mergeClusterSize == 1
        case null                 => true
        case _                    => i.mergeClusterSize >= 2
      c.require(
        sizeOk,
        "identity.mergeClusterSize",
        "must be 1 when UNMERGED and at least 2 otherwise"
      )
    }
    c.result

  def communityRow(r: CommunityFactRow): Vector[ValidationError] =
    val c = Checks("CommunityFactRow")
    if r.fact == null then c.add(BlankField("fact"))
    common(
      c,
      r.schemaVersion,
      r.documentType,
      VectorDocumentType.COLLABORATION_COMMUNITY,
      r.entityId,
      r.windowId,
      r.provenance,
      Option(r.fact).map(_.provenance)
    )
    Option(r.fact).foreach { f =>
      embeddedErrors(c, "fact", Validators.communityFact(f))
      c.require(r.entityId == f.communityId, "entityId", "must equal fact.communityId")
      c.require(r.windowId == f.windowId, "windowId", "must equal fact.windowId")
      if r.venueNames == null then c.add(BlankField("venueNames"))
      else
        val listed = Option(f.topVenues).getOrElse(Vector.empty).map(_.id)
        r.venueNames.foreach { v =>
          c.entityId("venueNames.venueId", v.venueId)
          c.nonBlank("venueNames.name", v.name)
        }
        val ids = r.venueNames.map(_.venueId)
        c.require(
          ids.distinct.size == ids.size && ids == listed.filter(ids.contains),
          "venueNames",
          "must name venues of fact.topVenues, each at most once, in fact.topVenues order"
        )
    }
    c.result

  def workRow(r: WorkFactRow): Vector[ValidationError] =
    val c = Checks("WorkFactRow")
    if r.fact == null then c.add(BlankField("fact"))
    common(
      c,
      r.schemaVersion,
      r.documentType,
      VectorDocumentType.PAPER_ABSTRACT,
      r.entityId,
      r.windowId,
      r.provenance,
      Option(r.fact).map(_.provenance)
    )
    Option(r.fact).foreach { f =>
      embeddedErrors(c, "fact", Validators.workFact(f))
      c.require(r.entityId == f.workId, "entityId", "must equal fact.workId")
      c.require(r.windowId == f.windowId, "windowId", "must equal fact.windowId")
      c.require(r.authorCount == f.teamSize, "authorCount", "must equal fact.teamSize")
      if r.authors == null then c.add(BlankField("authors"))
      else
        r.authors.foreach(a => c.nonBlank("authors.displayName", a.displayName))
        val expected = Option(f.authorResearcherIds).getOrElse(Vector.empty).take(MaxAuthorNames)
        c.require(
          r.authors.map(_.researcherId) == expected,
          "authors",
          s"must be the first $MaxAuthorNames of fact.authorResearcherIds, in that order"
        )
      if r.venueName == null then c.add(BlankField("venueName"))
      else
        r.venueName.foreach(c.nonBlank("venueName", _))
        c.require(
          r.venueName.isEmpty || f.venueId.isDefined,
          "venueName",
          "must be absent when fact.venueId is absent"
        )
    }
    c.result

  def pathRow(r: PathFactRow): Vector[ValidationError] =
    val c = Checks("PathFactRow")
    if r.fact == null then c.add(BlankField("fact"))
    common(
      c,
      r.schemaVersion,
      r.documentType,
      VectorDocumentType.COLLABORATION_PATH,
      r.entityId,
      r.windowId,
      r.provenance,
      Option(r.fact).map(_.provenance)
    )
    Option(r.fact).foreach { f =>
      embeddedErrors(c, "fact", Validators.pathFact(f))
      c.require(r.entityId == f.pathEvidenceId, "entityId", "must equal fact.pathEvidenceId")
      c.require(r.windowId == f.windowId, "windowId", "must equal fact.windowId")
      if r.hops == null then c.add(BlankField("hops"))
      else if f.status == PathStatus.CONNECTED then
        val ids = Option(f.researcherIds).getOrElse(Vector.empty)
        c.require(
          r.hops.size == f.hopCount.getOrElse(-1) && r.hops.size + 1 == ids.size &&
            r.hops.zipWithIndex.forall((h, i) =>
              h != null && h.fromResearcherId == ids(i) && h.toResearcherId == ids(i + 1)
            ),
          "hops",
          "must join consecutive fact.researcherIds, one hop per hopCount"
        )
        r.hops.filter(_ != null).foreach { h =>
          c.matches("hops.edgeId", h.edgeId, "coauthor edge ID", IdFormats.CoauthorEdgeIdForm)
          c.require(h.jointPublicationCount >= 1, "hops.jointPublicationCount", "must be >= 1")
          c.require(
            h.firstCollaborationYear <= h.lastCollaborationYear,
            "hops.firstCollaborationYear",
            "must be <= lastCollaborationYear"
          )
          Option(f.window).foreach(w =>
            c.require(
              w.startYear > w.endYear ||
                (w.contains(h.firstCollaborationYear) && w.contains(h.lastCollaborationYear)),
              "hops",
              s"years must lie inside window ${w.label}"
            )
          )
          Option(h.representativeWorkIds).foreach(
            _.foreach(c.workId("hops.representativeWorkIds", _))
          )
        }
        val hops = r.hops.filter(_ != null)
        c.require(
          hops.map(_.jointPublicationCount).sum == f.totalJointPublicationCount,
          "hops",
          "joint publication counts must sum to fact.totalJointPublicationCount"
        )
        c.require(
          hops.map(_.firstCollaborationYear).minOption == f.firstCollaborationYear &&
            hops.map(_.lastCollaborationYear).maxOption == f.lastCollaborationYear,
          "hops",
          "years must span fact.firstCollaborationYear to fact.lastCollaborationYear"
        )
      else c.require(r.hops.isEmpty, "hops", "must be empty when not connected")
    }
    c.result

  def topicInstitutionRow(r: TopicInstitutionFactRow): Vector[ValidationError] =
    val c = Checks("TopicInstitutionFactRow")
    val embedded: Option[Provenance] = r.subject match
      case SummarySubject.INSTITUTION => Option(r.institution).flatten.map(_.provenance)
      case SummarySubject.TOPIC       => Option(r.topic).flatten.map(_.provenance)
      case null                       => None
    common(
      c,
      r.schemaVersion,
      r.documentType,
      VectorDocumentType.TOPIC_INSTITUTION_SUMMARY,
      r.entityId,
      r.windowId,
      r.provenance,
      embedded
    )
    if r.institution == null then c.add(BlankField("institution"))
    if r.topic == null then c.add(BlankField("topic"))
    if r.institution != null && r.topic != null then
      r.subject match
        case SummarySubject.INSTITUTION =>
          c.require(
            r.institution.isDefined && r.topic.isEmpty,
            "institution",
            "must be the only subject record when subject is INSTITUTION"
          )
          r.institution.foreach { i =>
            embeddedErrors(c, "institution", Validators.institution(i))
            c.require(r.entityId == i.institutionId, "entityId", "must equal the institution ID")
          }
        case SummarySubject.TOPIC =>
          c.require(
            r.topic.isDefined && r.institution.isEmpty,
            "topic",
            "must be the only subject record when subject is TOPIC"
          )
          r.topic.foreach { t =>
            embeddedErrors(c, "topic", Validators.topic(t))
            c.require(r.entityId == t.topicId, "entityId", "must equal the topic ID")
          }
        case null => c.add(BlankField("subject"))
    c.result

  // ---- manifest ---------------------------------------------------------------------------------

  private def relativePathOk(path: String, prefix: String): Boolean =
    path != null && path.startsWith(prefix) &&
      path.split("/", -1).forall(s => s.nonEmpty && s != "." && s != "..") &&
      path.forall(ch => ch > ' ' && ch != '\u007f' && ch != '\\')

  def manifest(m: FactFilesManifest): Vector[ValidationError] =
    val c = Checks("FactFilesManifest")
    c.schema(m.schemaVersion, SchemaVersions.FactFilesManifest)
    c.matches("graphRunId", m.graphRunId, "run ID", IdFormats.RunIdForm)
    c.windowId("selectedWindowId", m.selectedWindowId)
    val runOk = m.graphRunId != null && IdFormats.RunIdForm.matches(m.graphRunId)
    val prefix = if runOk then FactFilesLayout.runDir(m.graphRunId) + "/" else ""
    if m.files == null then c.add(BlankField("files"))
    else
      c.require(
        m.files.map(f =>
          Option(f).map(_.documentType).orNull
        ) == VectorDocumentType.values.toVector,
        "files",
        "must list exactly one file per document type, in document type order"
      )
      m.files.zipWithIndex.foreach { (f, i) =>
        val n = s"files[$i]"
        if f == null then c.add(BlankField(n))
        else
          if runOk && f.documentType != null then
            c.require(
              f.path == FactFilesLayout.filePath(m.graphRunId, f.documentType),
              s"$n.path",
              "must be run=<graph run hex>/<document type>.jsonl"
            )
          c.require(f.rowCount >= 0, s"$n.rowCount", "must be >= 0")
          c.require(f.bytes >= 0, s"$n.bytes", "must be >= 0")
          c.require(f.rowCount == 0 || f.bytes > 0, s"$n.bytes", "must be > 0 when rows exist")
          c.matches(s"$n.sha256", f.sha256, "SHA-256 (64 lower-case hex)", IdFormats.Sha256Hex)
      }
    c.require(
      m.fieldSources == RequiredFieldSources,
      "fieldSources",
      "must list exactly the fact-file-v1 field sources (FactFileContract.RequiredFieldSources)"
    )
    if m.sourceTables == null then c.add(BlankField("sourceTables"))
    else
      val expectedTables =
        RequiredFieldSources.map(s => s.tableName -> s.sourceSchemaVersion).distinct
      c.require(
        m.sourceTables.map(t => Option(t).map(x => x.tableName -> x.schemaVersion).orNull) ==
          expectedTables,
        "sourceTables",
        "must list each source table of the field sources once, in first-use order, with its " +
          "schema version"
      )
      m.sourceTables.zipWithIndex.foreach { (t, i) =>
        val n = s"sourceTables[$i]"
        if t != null then
          c.require(
            relativePathOk(t.path, prefix),
            s"$n.path",
            s"must be a relative table path under $prefix"
          )
          c.require(t.rowCount >= 0, s"$n.rowCount", "must be >= 0")
          if t.files == null then c.add(BlankField(s"$n.files"))
          else
            t.files.zipWithIndex.foreach { (f, j) =>
              val fn = s"$n.files[$j]"
              if f == null then c.add(BlankField(fn))
              else
                c.require(
                  t.path != null && relativePathOk(f.path, t.path + "/"),
                  s"$fn.path",
                  "must lie under the table path"
                )
                c.require(f.bytes >= 0, s"$fn.bytes", "must be >= 0")
                c.matches(
                  s"$fn.sha256",
                  f.sha256,
                  "SHA-256 (64 lower-case hex)",
                  IdFormats.Sha256Hex
                )
            }
      }
    c.result

// Wire contracts in the companions, so `Wire.encode` and `Wire.decode` find them without imports.

object ResearcherFactRow:
  given WireContract[ResearcherFactRow] =
    WireContract(
      "ResearcherFactRow",
      FactFileContract.Version,
      true,
      FactFileContract.researcherRow
    )

object CommunityFactRow:
  given WireContract[CommunityFactRow] =
    WireContract("CommunityFactRow", FactFileContract.Version, true, FactFileContract.communityRow)

object WorkFactRow:
  given WireContract[WorkFactRow] =
    WireContract("WorkFactRow", FactFileContract.Version, true, FactFileContract.workRow)

object PathFactRow:
  given WireContract[PathFactRow] =
    WireContract("PathFactRow", FactFileContract.Version, true, FactFileContract.pathRow)

object TopicInstitutionFactRow:
  given WireContract[TopicInstitutionFactRow] = WireContract(
    "TopicInstitutionFactRow",
    FactFileContract.Version,
    true,
    FactFileContract.topicInstitutionRow
  )

object FactFilesManifest:
  given WireContract[FactFilesManifest] = WireContract(
    "FactFilesManifest",
    SchemaVersions.FactFilesManifest,
    false,
    FactFileContract.manifest
  )
