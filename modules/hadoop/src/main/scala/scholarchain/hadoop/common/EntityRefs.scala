package scholarchain.hadoop.common

import upickle.default.{read, write, ReadWriter}

import scholarchain.core.ids.CanonicalPair
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.entityresolution.blocking.*
import scholarchain.entityresolution.features.*

/** Researcher-side data of a block member, in raw source spellings (the `entityResolution`
  * functions normalize).
  */
final case class ResearcherSide(
    rawName: String,
    orcid: Option[String],
    openAlexAuthorId: Option[String],
    affiliations: Vector[String],
    coauthorRawNames: Vector[String],
    venues: Vector[String],
    years: Vector[Int]
) derives ReadWriter

/** Work-side data of a block member, in raw source spellings. */
final case class WorkSide(
    title: String,
    year: Option[Int],
    venue: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    openAlexId: Option[String],
    dblpKey: Option[String],
    authorRawNames: Vector[String]
) derives ReadWriter

/** A blockable entity (hadoop-internal intermediate format of J03 to J06).
  *
  * @param id
  *   member ID: the mention ID (MENTION), the profile ID (SOURCE_AUTHOR_PROFILE), or
  *   `<DATASET>:<source record ID>` for a work record (SOURCE_RECORD).
  * @param workId
  *   the work record's work ID (SOURCE_RECORD members; the MatchCandidate target), or the work a
  *   mention is on.
  * @param source
  *   the source record the entity was read from (copied into candidate provenance).
  * @param refinements
  *   refinement segments by blocking key type name, from `BlockingKeys` (J05 only).
  */
final case class EntityRef(
    id: String,
    refKind: MatchRefKind,
    workId: Option[String],
    source: SourceRef,
    researcher: Option[ResearcherSide],
    work: Option[WorkSide],
    refinements: Map[String, Vector[String]]
) derives ReadWriter:
  def entityKind: MatchEntityKind =
    if work.isDefined then MatchEntityKind.WORK else MatchEntityKind.RESEARCHER

  def refinementMap: Map[BlockingKeyType, Vector[String]] =
    refinements.flatMap((k, v) => BlockingKeyType.values.find(_.toString == k).map(_ -> v))

  def researcherBlockingInput: Option[ResearcherBlockingInput] =
    researcher.map(r =>
      ResearcherBlockingInput(
        r.rawName,
        r.coauthorRawNames,
        r.affiliations.headOption,
        r.orcid,
        r.openAlexAuthorId
      )
    )

  def workBlockingInput: Option[WorkBlockingInput] =
    work.map(w => WorkBlockingInput(w.title, w.year, w.venue, w.doi, w.arxivId, w.openAlexId))

  def researcherFeatureInput: Option[ResearcherFeatureInput] =
    researcher.map(r =>
      ResearcherFeatureInput(
        id,
        r.rawName,
        r.orcid,
        r.openAlexAuthorId,
        None,
        r.affiliations,
        r.coauthorRawNames,
        r.venues,
        r.years
      )
    )

  def workFeatureInput: Option[WorkFeatureInput] =
    work.map(w =>
      WorkFeatureInput(
        id,
        w.title,
        w.year,
        w.venue,
        w.doi,
        w.arxivId,
        w.openAlexId,
        w.dblpKey,
        w.authorRawNames
      )
    )

  /** Every blocking key of this entity, computed by `BlockingKeys` only. */
  def keys(policy: BlockingPolicy): BlockingKeySet =
    workBlockingInput
      .map(BlockingKeys.work(_, policy))
      .orElse(researcherBlockingInput.map(BlockingKeys.researcher(_, policy)))
      .getOrElse(BlockingKeySet(None, Map.empty, Vector.empty, Vector.empty))

  def withRefinements(set: BlockingKeySet): EntityRef =
    copy(refinements = set.refinements.map((k, v) => k.toString -> v))

  def json: String = write(this)

object EntityRef:
  def parse(json: String): EntityRef = read[EntityRef](json)

/** Builds the block members of normalized records. */
object EntityRefs:

  /** The work record as a SOURCE_RECORD member and its author mentions as MENTION members. Mentions
    * on works with more than `giantTeamThreshold` authors carry no coauthor names into feature
    * inputs, so `MatchFeatures.researcher` leaves both coauthor features (`coauthor_jaccard` and
    * `shared_coauthor_count`) out of the candidate's feature map: absent, not 0.0 (the
    * `MatchFeatures` absent-versus-zero contract). Their blocking keys still use every coauthor.
    */
  def fromWork(w: WorkRecord, giantTeamThreshold: Int): (EntityRef, Vector[EntityRef]) =
    val source = w.provenance.sources.head
    val names = w.authors.map(_.rawName)
    val workRef = EntityRef(
      s"${w.source}:${w.sourceRecordId}",
      MatchRefKind.SOURCE_RECORD,
      Some(w.workId),
      source,
      None,
      Some(
        WorkSide(
          w.title,
          w.year,
          w.venueId,
          w.doi,
          w.arxivId,
          if w.source == SourceType.OPENALEX then Some(w.sourceRecordId) else None,
          if w.source == SourceType.DBLP then Some(w.sourceRecordId) else None,
          names
        )
      ),
      Map.empty
    )
    val carryCoauthors = w.authors.size <= giantTeamThreshold
    val mentions = w.authors.map { m =>
      EntityRef(
        m.mentionId,
        MatchRefKind.MENTION,
        Some(w.workId),
        source,
        Some(
          ResearcherSide(
            m.rawName,
            m.orcid,
            if w.source == SourceType.OPENALEX then m.sourceAuthorId else None,
            m.affiliationRaw.toVector,
            if carryCoauthors then names else Vector.empty,
            w.venueId.toVector,
            w.year.toVector
          )
        ),
        None,
        Map.empty
      )
    }
    (workRef, mentions)

  /** Coauthor names used for a mention's blocking keys (every author on the work). */
  def blockingCoauthors(w: WorkRecord): Vector[String] = w.authors.map(_.rawName)

  def fromProfile(p: SourceAuthorProfile): EntityRef =
    val name = p.displayName
      .orElse((p.givenNames.toVector ++ p.familyName.toVector).mkString(" ") match
        case "" => None
        case s  => Some(s))
      .orElse(p.nameVariants.headOption)
      .getOrElse(p.sourceAuthorId)
    EntityRef(
      p.profileId,
      MatchRefKind.SOURCE_AUTHOR_PROFILE,
      None,
      p.provenance.sources.head,
      Some(
        ResearcherSide(
          name,
          p.orcid,
          p.openAlexAuthorId,
          p.affiliations.map(_.organizationName),
          Vector.empty,
          Vector.empty,
          Vector.empty
        )
      ),
      None,
      Map.empty
    )

/** The J03 and J05 mapper guard (review M5, H4): a rendered key that `BlockingKey.parse` cannot
  * read back would stop the reducer, so the mapper emits only readable keys and rejects the others
  * (`InternalRejects.entityKey`, with the entity's own source record).
  *
  * Reachability: the keys come from `BlockingKeys` over `core`-validated records, whose identifiers
  * (DOI, arXiv, OpenAlex, ORCID) reject whitespace and control characters and whose other key
  * values are normalized letters and digits, so no input known today reaches the refused branch. It
  * is kept as a guard and unit-tested directly (`KeysAndPartitionsSuite`).
  */
object ReadableKeys:
  /** `rendered` split into the keys `BlockingKey.parse` reads back (in order) and the refused keys,
    * each with the parse error.
    */
  def partition(rendered: Vector[String]): (Vector[String], Vector[(String, String)]) =
    val checked = rendered.map(k => k -> BlockingKey.parse(k))
    (
      checked.collect { case (k, Right(_)) => k },
      checked.collect { case (k, Left(e)) => k -> e.message }
    )

/** Builds MatchCandidate records from member pairs found by `BlockSplitter.candidatePairs`. */
object Candidates:
  /** A validated candidate, its JSON, and whether its features show an identifier conflict. */
  final case class Built(candidate: MatchCandidate, json: String, conflict: Boolean)

  def build(
      a: EntityRef,
      b: EntityRef,
      key: BlockingKey,
      runId: String,
      policyVersion: String
  ): Either[Vector[ValidationError], Built] =
    val (first, second) = if a.id.compareTo(b.id) <= 0 then (a, b) else (b, a)
    val sources = SourceRef.canonical(Vector(first.source, second.source))
    // The feature map's meaning is fixed by the feature set version, recorded in the candidate's
    // own `featureSetVersion` field (match-candidate-v4). No model shaped a candidate (blocking and
    // features are deterministic), so `modelVersion` and `promptVersion` are None.
    val provenance = Provenance(
      sources,
      runId,
      Some(policyVersion),
      None,
      None,
      SchemaVersions.MatchCandidate
    )
    val built: Either[Vector[ValidationError], (MatchCandidate, Boolean)] =
      (first.workFeatureInput, second.workFeatureInput) match
        case (Some(fa), Some(fb)) =>
          val f = MatchFeatures.work(fa, fb)
          second.workId match
            case None    => Left(Vector(ValidationError.BlankField("targetId (work ID)")))
            case Some(t) =>
              Right(
                MatchCandidate(
                  SchemaVersions.MatchCandidate,
                  MatchEntityKind.WORK,
                  MatchRefKind.SOURCE_RECORD,
                  first.id,
                  MatchRefKind.WORK,
                  t,
                  key.render,
                  MatchFeatures.FeatureSetVersion,
                  f.toFeatureMap,
                  Candidates.score(f.titleJaroWinkler),
                  provenance
                ) -> f.anyIdConflict
              )
        case _ =>
          (first.researcherFeatureInput, second.researcherFeatureInput) match
            case (Some(ra), Some(rb)) =>
              val f = MatchFeatures.researcher(ra, rb)
              CanonicalPair.of(first.id, second.id).left.map(Vector(_)).map { _ =>
                MatchCandidate(
                  SchemaVersions.MatchCandidate,
                  MatchEntityKind.RESEARCHER,
                  first.refKind,
                  first.id,
                  second.refKind,
                  second.id,
                  key.render,
                  MatchFeatures.FeatureSetVersion,
                  f.toFeatureMap,
                  Candidates.score(f.nameJaroWinkler),
                  provenance
                ) -> f.anyIdConflict
              }
            case _ =>
              Left(
                Vector(
                  ValidationError.InvalidField("members", s"cannot pair ${a.id} with ${b.id}")
                )
              )
    built.flatMap((c, conflict) => Wire.encode(c).map(json => Built(c, json, conflict)))

  /** `MatchCandidate.score` (match-candidate-v4) from the primary similarity feature computed by
    * `MatchFeatures` (`title_jaro_winkler` for works, `name_jaro_winkler` for researchers): None
    * when that feature is absent (a title or name that normalizes to empty), so a missing score is
    * never written as a measured 0.0; otherwise the value clamped to [0, 1]. The feature value is
    * read from the `MatchFeatures` result, never recomputed here.
    */
  def score(primary: Option[Double]): Option[Double] =
    primary.filterNot(_.isNaN).map(d => math.max(0.0, math.min(1.0, d)))
