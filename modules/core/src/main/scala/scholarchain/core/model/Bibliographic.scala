package scholarchain.core.model

import upickle.default.ReadWriter

// Bibliographic records. Every record has an explicit `schemaVersion` (see
// scholarchain.core.wire.SchemaVersions) and a Provenance whose schemaVersion matches it.

/** One author position on one work, as written in the source. Embedded in [[WorkRecord]] and
  * covered by that record's provenance and schema version; it is not a standalone wire record.
  * [[AuthorshipRecord]] is the standalone record that links a mention to a canonical researcher.
  *
  * @param mentionId
  *   stable mention ID, `sc:mention:<64 hex>` (see `MentionId`).
  * @param position
  *   zero-based author position on the work.
  * @param rawName
  *   name exactly as in the source.
  * @param normalizedName
  *   normalized name used for blocking (normalization is entity-resolution policy).
  * @param orcid
  *   ORCID iD (`0000-0000-0000-0000` form) when the source states one.
  * @param sourceAuthorId
  *   author identifier in the source (for example a DBLP person key or OpenAlex author ID).
  * @param affiliationRaw
  *   raw affiliation string when the source gives one.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class AuthorMention(
    mentionId: String,
    position: Int,
    rawName: String,
    normalizedName: String,
    orcid: Option[String],
    sourceAuthorId: Option[String],
    affiliationRaw: Option[String]
) derives ReadWriter

/** A publication as read from one source dataset.
  *
  * @param workId
  *   stable work ID, `<namespace>:<authoritative source ID>` (see `WorkId`).
  * @param source
  *   dataset the record came from; must equal `provenance.sourceDataset`.
  * @param sourceRecordId
  *   identifier in that dataset; must equal `provenance.sourceRecordId`.
  * @param publicationType
  *   source publication type (for example DBLP `inproceedings`).
  * @param authors
  *   author mentions in author order; the team size of the work is `authors.size`.
  * @param abstractTextRef
  *   pointer (for example an S3 URI) to abstract text stored outside the record, never the text.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class WorkRecord(
    schemaVersion: String,
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    title: String,
    normalizedTitle: String,
    year: Option[Int],
    venueId: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    publicationType: Option[String],
    authors: Vector[AuthorMention],
    topicIds: Vector[String],
    abstractTextRef: Option[String],
    provenance: Provenance
) derives ReadWriter:
  /** Number of author positions on the work (the work's team size). */
  def teamSize: Int = authors.size

/** A resolved researcher identity.
  *
  * @param researcherId
  *   stable researcher ID (see `ResearcherId`): `orcid:<iD>`, `openalex:A<digits>`, or
  *   `sc:researcher:<identityVersion>:<64 hex>`.
  * @param identityConfidence
  *   confidence in [0, 1] that the merged mentions are one person.
  * @param identityStatus
  *   resolution outcome for the identity as a whole (UNRESOLVED or CONFLICT expose uncertainty).
  * @param mentionIds
  *   author mentions resolved to this researcher.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class CanonicalResearcher(
    schemaVersion: String,
    researcherId: String,
    displayName: String,
    orcid: Option[String],
    openAlexAuthorId: Option[String],
    dblpPersonKey: Option[String],
    mentionIds: Vector[String],
    institutionIds: Vector[String],
    identityConfidence: Double,
    identityStatus: MatchOutcome,
    provenance: Provenance
) derives ReadWriter

/** Links one author mention on one work to one canonical researcher.
  *
  * @param matchConfidence
  *   confidence in [0, 1] of the mention-to-researcher link.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class AuthorshipRecord(
    schemaVersion: String,
    workId: String,
    mentionId: String,
    researcherId: String,
    authorPosition: Int,
    matchConfidence: Double,
    matchOutcome: MatchOutcome,
    provenance: Provenance
) derives ReadWriter

/** The author team of one work after resolution. Input to pair expansion and team-size metrics.
  *
  * @param teamSize
  *   number of author positions on the work, resolved or not (n). The work contributes
  *   `teamSize - 1` coauthor occurrences to each of its researchers' T_r.
  * @param researcherIds
  *   distinct resolved researcher IDs, sorted ascending; at most `teamSize` entries.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class PublicationTeam(
    schemaVersion: String,
    workId: String,
    year: Option[Int],
    teamSize: Int,
    researcherIds: Vector[String],
    provenance: Provenance
) derives ReadWriter:
  /** Coauthors of each team member on this work: n - 1. */
  def coauthorsPerMember: Int = teamSize - 1

/** A publication venue (conference series, journal, or book series). */
@upickle.implicits.allowUnknownKeys(false)
final case class Venue(
    schemaVersion: String,
    venueId: String,
    name: String,
    normalizedName: String,
    venueType: Option[String],
    issns: Vector[String],
    provenance: Provenance
) derives ReadWriter

/** A research institution. `rorId` is the ROR identifier when the source states one. */
@upickle.implicits.allowUnknownKeys(false)
final case class Institution(
    schemaVersion: String,
    institutionId: String,
    name: String,
    rorId: Option[String],
    countryCode: Option[String],
    provenance: Provenance
) derives ReadWriter

/** A research topic from an enrichment taxonomy (for example OpenAlex topics). */
@upickle.implicits.allowUnknownKeys(false)
final case class Topic(
    schemaVersion: String,
    topicId: String,
    name: String,
    parentTopicId: Option[String],
    provenance: Provenance
) derives ReadWriter
