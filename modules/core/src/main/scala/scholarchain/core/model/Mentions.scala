package scholarchain.core.model

import upickle.default.ReadWriter

// Mention-level records (Phase 4, before entity resolution). None of them carries a researcher ID
// or an identity outcome: they describe author mentions and source author profiles as read from
// the sources. The researcher-level records (AuthorshipRecord, PublicationTeam,
// CoauthorPairCandidate, CanonicalResearcher) remain for Phase 5 onwards.
//
// Records read from one work source record (AuthorPaperRecord, MentionTeam,
// MentionPairCandidate) list exactly one provenance source: the work source record whose
// (dataset, sourceRecordId) generated their mention IDs. Validation recomputes each mention ID as
// `MentionId.of(provenance.sources(0).dataset, provenance.sources(0).sourceRecordId, position)`.

/** One author mention on one work, before resolution (author-paper-v1). No researcher ID.
  *
  * @param mentionId
  *   `MentionId.of(source dataset, source record ID, authorPosition)`, `sc:mention:<64 hex>`.
  * @param workId
  *   stable work ID of the work the mention is on.
  * @param authorPosition
  *   zero-based author position on the work; `< teamSize`.
  * @param rawName
  *   name exactly as written in the source.
  * @param normalizedName
  *   normalized name used for blocking (normalization is entity-resolution policy).
  * @param year
  *   publication year of the work, when the source states one.
  * @param teamSize
  *   number of author positions on the work.
  * @param orcid
  *   ORCID iD stated on the mention by the source (`0000-0000-0000-0000` form, valid check
  *   character). Source-provided only; never inferred.
  * @param sourceAuthorId
  *   author identifier stated on the mention by the source (for example a DBLP person key or an
  *   OpenAlex author ID), verbatim.
  * @param affiliationRaw
  *   raw affiliation string on the mention, when the source gives one.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class AuthorPaperRecord(
    schemaVersion: String,
    mentionId: String,
    workId: String,
    authorPosition: Int,
    rawName: String,
    normalizedName: String,
    year: Option[Int],
    teamSize: Int,
    orcid: Option[String],
    sourceAuthorId: Option[String],
    affiliationRaw: Option[String],
    provenance: Provenance
) derives ReadWriter

/** The author team of one work as read from one source record, before resolution (mention-team-v1).
  *
  * @param mentionIds
  *   author mention IDs in author order: `mentionIds(i)` is the mention at position `i`. Order is
  *   preserved, never sorted. Two authors with the same written name at different positions are
  *   distinct mentions.
  * @param teamSize
  *   number of author positions on the work; equals `mentionIds.size`, at least 1. The work
  *   contributes `teamSize - 1` coauthor occurrences to each of its authors.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class MentionTeam(
    schemaVersion: String,
    workId: String,
    year: Option[Int],
    mentionIds: Vector[String],
    teamSize: Int,
    provenance: Provenance
) derives ReadWriter

/** One undirected coauthor pair of author mentions induced by one work, before resolution
  * (mention-pair-candidate-v1). A work with n author positions induces n * (n - 1) / 2 candidates.
  *
  * Canonical order: `mentionA < mentionB` under `String.compareTo` (see `CanonicalPair`); a
  * self-pair is rejected. `positionA` is the position of `mentionA` and `positionB` that of
  * `mentionB`, so `positionA` may be larger than `positionB`.
  *
  * @param teamSize
  *   number of author positions on the work; at least 2, and both positions are below it.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class MentionPairCandidate(
    schemaVersion: String,
    workId: String,
    year: Option[Int],
    teamSize: Int,
    mentionA: String,
    positionA: Int,
    mentionB: String,
    positionB: Int,
    provenance: Provenance
) derives ReadWriter

/** One affiliation listed on a source author profile.
  *
  * @param organizationName
  *   organization name as written in the source.
  * @param institutionId
  *   namespaced institution ID when the source states one (for example `ror:...` or
  *   `openalex:I...`).
  * @param startYear
  *   first year, when stated; `<= endYear` when both are stated.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ProfileAffiliation(
    kind: AffiliationKind,
    organizationName: String,
    institutionId: Option[String],
    department: Option[String],
    role: Option[String],
    startYear: Option[Int],
    endYear: Option[Int]
) derives ReadWriter

/** One external identifier listed on a source author profile (for example `idType = "Scopus Author
  * ID"`). Both parts verbatim from the source.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ExternalId(idType: String, value: String) derives ReadWriter

object ExternalId:
  /** Canonical order: by `idType`, then `value`. */
  given Ordering[ExternalId] = Ordering.by((e: ExternalId) => (e.idType, e.value))

  /** Distinct identifiers in canonical order; validation requires `externalIds` in this form. */
  def canonical(ids: Seq[ExternalId]): Vector[ExternalId] = ids.distinct.sorted.toVector

/** An author record from an enrichment source (an ORCID record or an OpenAlex author), kept as
  * source data (source-author-profile-v1). It is not an identity outcome: it carries no researcher
  * ID, confidence, or match status. Entity resolution (Phase 5) decides whether mentions resolve to
  * the person it describes.
  *
  * @param profileId
  *   `SourceAuthorProfileId.of(sourceType, sourceAuthorId)`, `sc:source-author-profile:<64 hex>`.
  * @param sourceType
  *   ORCID or OPENALEX; must equal `provenance.sources(0).dataset`.
  * @param sourceAuthorId
  *   normalized source author ID: for ORCID the bare iD (`0000-0002-1825-0097`, valid check
  *   character); for OpenAlex the author ID `A<digits>`.
  * @param orcid
  *   ORCID iD of the person as stated by the source; for an ORCID profile it equals
  *   `sourceAuthorId`.
  * @param openAlexAuthorId
  *   OpenAlex author ID (`A<digits>`) as stated by the source; for an OpenAlex profile it equals
  *   `sourceAuthorId`.
  * @param nameVariants
  *   other names (ORCID other-names, OpenAlex display-name alternatives), distinct, in source
  *   order.
  * @param affiliations
  *   employments, educations, and unspecified affiliations, in source order.
  * @param externalIds
  *   other external identifiers, distinct and in canonical order ([[ExternalId.canonical]]).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class SourceAuthorProfile(
    schemaVersion: String,
    profileId: String,
    sourceType: SourceType,
    sourceAuthorId: String,
    displayName: Option[String],
    givenNames: Option[String],
    familyName: Option[String],
    nameVariants: Vector[String],
    orcid: Option[String],
    openAlexAuthorId: Option[String],
    affiliations: Vector[ProfileAffiliation],
    externalIds: Vector[ExternalId],
    provenance: Provenance
) derives ReadWriter

/** Text of one work (for example its abstract), written to a separate output so that
  * `WorkRecord.abstractTextRef` can point to it by `workTextId` (work-text-v1). Which text the RAG
  * layer indexes is decided later (Phase 7/8); `reuseAllowed` and `reuseBasis` record whether the
  * source license permits reuse.
  *
  * @param workTextId
  *   `WorkTextId.of(workId, textType, sourceType, sourceRecordId, textHash)`, `sc:work-text:<64
  *   hex>`.
  * @param text
  *   the text, non-blank.
  * @param textHash
  *   `TextHash.of(text)`.
  * @param sourceType
  *   must equal `provenance.sources(0).dataset`.
  * @param sourceRecordId
  *   must equal `provenance.sources(0).sourceRecordId`.
  * @param reuseAllowed
  *   whether the source license permits storing and reusing the text.
  * @param reuseBasis
  *   non-blank basis for `reuseAllowed`, citing the license or reuse terms recorded for the source
  *   in `datasets/dataset-manifest.yaml`. Core does not decide reuse; the writing stage does.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class WorkText(
    schemaVersion: String,
    workTextId: String,
    workId: String,
    textType: WorkTextType,
    text: String,
    textHash: String,
    sourceType: SourceType,
    sourceRecordId: String,
    reuseAllowed: Boolean,
    reuseBasis: String,
    provenance: Provenance
) derives ReadWriter

/** A source record a pipeline stage rejected (reject-v1). A reject is an operational record, not
  * derived data, so it carries no [[Provenance]]: it names the run, the snapshot, and the source
  * record directly. It never carries the record payload beyond a bounded excerpt.
  *
  * @param stageId
  *   job or stage ID (token, for example `J02-orcid`).
  * @param sourceType
  *   dataset the rejected record came from.
  * @param sourceRecordKey
  *   source record key, when the stage could read one.
  * @param inputName
  *   input file or split name; required with `byteOffset`.
  * @param byteOffset
  *   byte offset of the record in `inputName`, `>= 0`. At least one of `sourceRecordKey` and
  *   `byteOffset` is present.
  * @param detail
  *   short human-readable detail, non-blank, at most [[RejectRecord.MaxDetailLength]] characters.
  * @param excerpt
  *   bounded excerpt of the raw record, at most [[RejectRecord.MaxExcerptLength]] characters.
  * @param rawHash
  *   `TextHash.of(raw record text)` of the complete raw record, when available.
  * @param runId
  *   stable run ID, `sc:run:<64 hex>`.
  * @param snapshot
  *   dataset snapshot label.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class RejectRecord(
    schemaVersion: String,
    stageId: String,
    sourceType: SourceType,
    sourceRecordKey: Option[String],
    inputName: Option[String],
    byteOffset: Option[Long],
    reasonCode: RejectReason,
    detail: String,
    excerpt: Option[String],
    rawHash: Option[String],
    runId: String,
    snapshot: String
) derives ReadWriter

object RejectRecord:
  /** Wire bounds of reject-v1 (part of the schema, not tunable parameters). */
  val MaxDetailLength: Int = 512
  val MaxExcerptLength: Int = 256
