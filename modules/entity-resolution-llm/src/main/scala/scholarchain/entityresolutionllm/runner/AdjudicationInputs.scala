package scholarchain.entityresolutionllm.runner

import scholarchain.core.model.{
  MatchDecision,
  MatchEntityKind,
  MatchRefKind,
  SourceAuthorProfile,
  SourceType,
  WorkRecord
}
import scholarchain.entityresolution.adjudication.AdjudicationInput
import scholarchain.entityresolution.features.{ResearcherFeatureInput, WorkFeatureInput}
import scholarchain.entityresolution.scoring.{Decider, PairDecision, PairEvidence}

/** Builds the [[AdjudicationInput]] of a decided pair from its source records ([[RecordIndex]]),
  * and the [[PairEvidence]] of a written match-decision record.
  *
  * The researcher and work sides follow the feature inputs that `modules/hadoop` builds for the
  * same records (`EntityRefs.fromWork` and `EntityRefs.fromProfile`), with one difference: a venue
  * is given by its display name from the venue records, and a venue whose name is unknown is left
  * out, so no opaque venue ID reaches a prompt. A mention on a work with more than
  * `giantTeamThreshold` authors carries no coauthor names (as in the feature inputs).
  *
  * Only source fields are read. No score, feature, decision, or evaluation label is used. Pure.
  */
object AdjudicationInputs:

  private def venueName(ix: RecordIndex, w: WorkRecord): Option[String] =
    w.venueId.flatMap(ix.venueNames.get).map(_.trim).filter(_.nonEmpty)

  private def names(w: WorkRecord): Vector[String] = w.authors.sortBy(_.position).map(_.rawName)

  private def mention(
      id: String,
      ix: RecordIndex,
      giantTeamThreshold: Int
  ): Either[String, ResearcherFeatureInput] =
    ix.mentions.get(id).toRight(s"mention $id not found").map { (w, a) =>
      ResearcherFeatureInput(
        id,
        a.rawName,
        a.orcid,
        if w.source == SourceType.OPENALEX then a.sourceAuthorId else None,
        None,
        a.affiliationRaw.toVector,
        if w.authors.size <= giantTeamThreshold then names(w) else Vector.empty,
        venueName(ix, w).toVector,
        w.year.toVector
      )
    }

  private def profileName(p: SourceAuthorProfile): String =
    p.displayName
      .orElse((p.givenNames.toVector ++ p.familyName.toVector).mkString(" ") match
        case "" => None
        case s  => Some(s))
      .orElse(p.nameVariants.headOption)
      .getOrElse(p.sourceAuthorId)

  private def profile(id: String, ix: RecordIndex): Either[String, ResearcherFeatureInput] =
    ix.profiles.get(id).toRight(s"profile $id not found").map { p =>
      ResearcherFeatureInput(
        id,
        profileName(p),
        p.orcid,
        p.openAlexAuthorId,
        None,
        p.affiliations.map(_.organizationName),
        Vector.empty,
        Vector.empty,
        Vector.empty
      )
    }

  private def researcher(
      kind: MatchRefKind,
      id: String,
      ix: RecordIndex,
      giantTeamThreshold: Int
  ): Either[String, ResearcherFeatureInput] =
    kind match
      case MatchRefKind.MENTION               => mention(id, ix, giantTeamThreshold)
      case MatchRefKind.SOURCE_AUTHOR_PROFILE => profile(id, ix)
      case other => Left(s"a researcher endpoint of kind $other is not supported")

  private def workInput(id: String, ix: RecordIndex, w: WorkRecord): WorkFeatureInput =
    WorkFeatureInput(
      id,
      w.title,
      w.year,
      venueName(ix, w),
      w.doi,
      w.arxivId,
      if w.source == SourceType.OPENALEX then Some(w.sourceRecordId) else None,
      if w.source == SourceType.DBLP then Some(w.sourceRecordId) else None,
      names(w)
    )

  /** The work record of a work endpoint: a SOURCE_RECORD endpoint is its own record; a WORK
    * endpoint is the provenance record with that work ID that is not the other side's record.
    */
  private def work(
      kind: MatchRefKind,
      id: String,
      d: PairDecision,
      exclude: Option[(SourceType, String)],
      ix: RecordIndex
  ): Either[String, WorkFeatureInput] =
    val record: Option[WorkRecord] = kind match
      case MatchRefKind.SOURCE_RECORD =>
        ReviewQueue.parseSourceRecord(id).flatMap(ix.worksByRef.get)
      case MatchRefKind.WORK =>
        d.sources
          .map(s => (s.dataset, s.sourceRecordId))
          .filterNot(r => exclude.contains(r))
          .flatMap(ix.worksByRef.get)
          .find(_.workId == id)
      case _ => None
    record.toRight(s"work endpoint $kind $id not found").map(w => workInput(id, ix, w))

  /** The adjudication input of `d`'s pair, or why it cannot be built. */
  def of(
      d: PairDecision,
      ix: RecordIndex,
      giantTeamThreshold: Int
  ): Either[String, AdjudicationInput] =
    d.entityKind match
      case MatchEntityKind.RESEARCHER =>
        for
          l <- researcher(d.sourceKind, d.sourceId, ix, giantTeamThreshold)
          r <- researcher(d.targetKind, d.targetId, ix, giantTeamThreshold)
        yield AdjudicationInput.ResearcherPair(l, r)
      case MatchEntityKind.WORK =>
        val leftRef = d.sourceKind match
          case MatchRefKind.SOURCE_RECORD => ReviewQueue.parseSourceRecord(d.sourceId)
          case _                          => None
        for
          l <- work(d.sourceKind, d.sourceId, d, None, ix)
          r <- work(d.targetKind, d.targetId, d, leftRef, ix)
        yield AdjudicationInput.WorkPair(l, r)
      case other => Left(s"entity kind $other has no adjudication input")

  /** The evidence a written match-decision record was decided from: its typed endpoints, feature
    * set, features without [[Decider.DecisionScoreKey]], and provenance sources.
    */
  def evidenceOf(md: MatchDecision): PairEvidence =
    PairEvidence(
      md.entityKind,
      md.sourceKind,
      md.sourceId,
      md.targetKind,
      md.targetId,
      md.featureSetVersion,
      md.features - Decider.DecisionScoreKey,
      md.provenance.sources
    )
