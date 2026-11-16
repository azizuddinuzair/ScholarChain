package scholarchain.entityresolution.scoring

import scholarchain.core.model.{
  MatchCandidate,
  MatchDecision,
  MatchEntityKind,
  MatchOutcome,
  MatchPath,
  MatchRefKind,
  Provenance,
  SourceRef
}
import scholarchain.core.validation.{ValidationError, Validators}
import scholarchain.core.wire.SchemaVersions
import scholarchain.entityresolution.features.{ExtendedFeatures, MatchFeatures}
import scholarchain.entityresolution.ids.{ExactIdRules, ExactIdVerdict, IdScheme}

/** The evidence of one candidate pair: typed endpoints, feature set, features, and source records.
  *
  * @param sourceKind
  *   typed reference kind of `sourceId` (the candidate's `sourceKind`).
  * @param sourceId
  *   source record or mention ID being resolved (the candidate's `sourceId`).
  * @param targetKind
  *   typed reference kind of `targetId` (the candidate's `targetKind`).
  * @param targetId
  *   candidate target ID.
  * @param featureSetVersion
  *   `mf-v2` (a `MatchCandidate` from `modules/hadoop`) or `mf-v3` ([[ExtendedFeatures]]).
  * @param sources
  *   source records of both endpoints (copied into the decision's provenance).
  */
final case class PairEvidence(
    entityKind: MatchEntityKind,
    sourceKind: MatchRefKind,
    sourceId: String,
    targetKind: MatchRefKind,
    targetId: String,
    featureSetVersion: String,
    features: Map[String, Double],
    sources: Vector[SourceRef]
)

object PairEvidence:
  /** The evidence of a `MatchCandidate` as written by `modules/hadoop`. */
  def fromCandidate(c: MatchCandidate): PairEvidence =
    PairEvidence(
      c.entityKind,
      c.sourceKind,
      c.sourceId,
      c.targetKind,
      c.targetId,
      c.featureSetVersion,
      c.features,
      c.provenance.sources
    )

/** One entity-resolution decision, before it is written as a `core` `MatchDecision`.
  *
  * @param score
  *   the policy score in [0, 1], when the weighted score was computed (PROBABILISTIC and
  *   LLM_ADJUDICATED paths); after the name-only or title-only cap.
  * @param confidence
  *   confidence in the recorded outcome: ACCEPTED by score, `score`; REJECTED by score, `1 -
  *   score`; UNRESOLVED, `1 - |2 * score - 1|` (1 when the score sits exactly between the two
  *   sides); EXACT_ID ACCEPTED and every CONFLICT, 1 (the identifier agreement or disagreement is
  *   observed, not estimated); deterministic rules, the policy's fixed rule confidence;
  *   LLM_ADJUDICATED ACCEPTED or REJECTED, the confidence the validated response reported.
  * @param path
  *   the match path (`core` `MatchPath`), written as the record's `matchPath` field.
  * @param rulesFired
  *   every rule that fired, in evaluation order. No entry starts with `MATCH_PATH:` (the path is
  *   `path`; match-decision-v4).
  * @param reasonCodes
  *   reason codes ([[ReasonCodes]]), never empty.
  * @param llmEligible
  *   true only for an UNRESOLVED PROBABILISTIC decision in the LLM band with no identifier
  *   disagreement.
  * @param modelVersion
  *   `<model>@<digest>` when an LLM response was applied.
  * @param promptVersion
  *   the prompt version when an LLM response was applied.
  * @param scoringRulesVersion
  *   the version of the decision procedure ([[ScoringRules.Version]]) that made this decision,
  *   recorded alongside `policyVersion` (which names the weights and constants).
  */
final case class PairDecision(
    entityKind: MatchEntityKind,
    sourceKind: MatchRefKind,
    sourceId: String,
    targetKind: MatchRefKind,
    targetId: String,
    featureSetVersion: String,
    features: Map[String, Double],
    sources: Vector[SourceRef],
    policyVersion: String,
    scoringRulesVersion: String,
    score: Option[Double],
    path: MatchPath,
    outcome: MatchOutcome,
    confidence: Double,
    rulesFired: Vector[String],
    reasonCodes: Vector[String],
    llmEligible: Boolean,
    modelVersion: Option[String] = None,
    promptVersion: Option[String] = None
)

/** Version of the deterministic decision procedure of [[Decider]] (evaluation order, identifier
  * rules, and [[Corroboration]]), separate from the scoring-policy version, which names the weights
  * and constants ([[PolicyDefinitions]]) and the configured thresholds.
  *
  * History:
  *   - `er-rules-1` (Session B step 5; no constant then): a pair escaped the name-only or
  *     title-only cap when any of a fixed set of context features was present, whatever its value,
  *     and year proximity (`year_gap`, `year_difference`) was in that set.
  *   - `er-rules-2` (repair 05, ruling 1): year proximity is a compatibility feature only (it may
  *     lower a score through its weight), never corroboration; a feature that is present but shows
  *     no overlap is not corroboration; the cap is lifted only by a real corroborator
  *     ([[Corroboration]]).
  *
  * Every written `MatchDecision` records it as the first `rulesFired` entry,
  * `SCORING_RULES:<version>` ([[ScoringRules.entry]]), next to `provenance.policyVersion`.
  */
object ScoringRules:
  val Version = "er-rules-2"
  val EntryPrefix = "SCORING_RULES:"
  def entry(version: String): String = EntryPrefix + version

/** Real corroborators: evidence beyond the name (researchers) or title (works) that lifts the
  * name-only or title-only cap ([[ScoringRules.Version]] `er-rules-2`).
  *
  * A corroborator needs an observed overlap, not just a present feature: a count of 0, a Jaccard of
  * 0, or a 0 flag is known disjoint context and corroborates nothing. Year proximity (`year_gap`,
  * `year_difference`), author-count difference, and author-position class are compatibility
  * features and never corroborate.
  *
  * Researchers (repair 05, ruling 1), any of:
  *   - a shared coauthor: `shared_coauthor_count >= 1` or `coauthor_jaccard > 0`;
  *   - a shared venue together with a shared affiliation: (`venue_jaccard > 0` or
  *     `venue_compatible` set) and (`affiliation_jaccard > 0` or `affiliation_best_jaccard > 0` or
  *     `affiliation_compatible` set); a shared venue alone or a shared affiliation alone is not
  *     enough;
  *   - a matching identifier: any identifier scheme agrees.
  *
  * Works, any of: a shared author (`author_jaccard > 0` or `first_author_equal` set), a shared
  * venue (`shared_venue` or `venue_compatible` set, or `venue_token_jaccard > 0`), or a matching
  * identifier (any scheme agrees, including the repository URL).
  *
  * Pure and deterministic.
  */
object Corroboration:
  val SharedCoauthor = "SHARED_COAUTHOR"
  val SharedVenueAndAffiliation = "SHARED_VENUE_AND_AFFILIATION"
  val SharedAuthor = "SHARED_AUTHOR"
  val SharedVenue = "SHARED_VENUE"
  val MatchingIdentifier = "MATCHING_IDENTIFIER"

  private def positive(f: Map[String, Double], k: String): Boolean = f.get(k).exists(_ > 0.0)
  private def set(f: Map[String, Double], k: String): Boolean = f.get(k).exists(_ >= 0.5)

  /** The real corroborators present in a pair's evidence, in a fixed order; empty means the pair
    * has name-only (researchers) or title-only (works) evidence.
    */
  def of(kind: MatchEntityKind, f: Map[String, Double], v: ExactIdVerdict): Vector[String] =
    val id = Option.when(v.agreeing.nonEmpty)(MatchingIdentifier)
    kind match
      case MatchEntityKind.RESEARCHER =>
        val coauthor = f.get("shared_coauthor_count").exists(_ >= 1.0) ||
          positive(f, "coauthor_jaccard")
        val venue = positive(f, "venue_jaccard") || set(f, "venue_compatible")
        val affiliation = positive(f, "affiliation_jaccard") ||
          positive(f, "affiliation_best_jaccard") || set(f, "affiliation_compatible")
        Option.when(coauthor)(SharedCoauthor).toVector ++
          Option.when(venue && affiliation)(SharedVenueAndAffiliation) ++ id
      case _ =>
        val author = positive(f, "author_jaccard") || set(f, "first_author_equal")
        val venue = set(f, "shared_venue") || set(f, "venue_compatible") ||
          positive(f, "venue_token_jaccard")
        Option.when(author)(SharedAuthor).toVector ++ Option.when(venue)(SharedVenue) ++ id

/** Rule names recorded in `rulesFired`. */
object Rules:
  val AuthoritativeIdConflict = "AUTHORITATIVE_ID_CONFLICT"
  val ExactIdAgreement = "EXACT_ID_AGREEMENT"
  val IdAgreementContradicted = "ID_AGREEMENT_CONTRADICTED"
  val AggregatorIdConflict = "AGGREGATOR_ID_CONFLICT"
  val DblpHomonymDistinct = "DBLP_HOMONYM_DISTINCT"
  val BibliographicExactMatch = "BIBLIOGRAPHIC_EXACT_MATCH"
  val WeightedScore = "WEIGHTED_SCORE"
  val NameOnlyEvidenceCap = "NAME_ONLY_EVIDENCE_CAP"
  val TitleOnlyEvidenceCap = "TITLE_ONLY_EVIDENCE_CAP"
  val ScoreThresholds = "SCORE_THRESHOLDS"
  val LlmAdjudication = "LLM_ADJUDICATION"

/** Reason codes recorded in `reasonCodes`. */
object ReasonCodes:
  def idAgree(s: IdScheme): String = s"ID_AGREE:$s"
  def idConflict(s: IdScheme): String = s"ID_CONFLICT:$s"
  def idInvalid(s: IdScheme): String = s"ID_INVALID:$s"
  val NameContradictsId = "NAME_CONTRADICTS_ID"
  val TitleContradictsId = "TITLE_CONTRADICTS_ID"
  val DblpHomonymNumbersDiffer = "DBLP_HOMONYM_NUMBERS_DIFFER"
  val TitleYearAuthorsMatch = "TITLE_YEAR_AUTHORS_MATCH"
  val ScoreAtOrAboveAccept = "SCORE_AT_OR_ABOVE_ACCEPT"
  val ScoreBelowReject = "SCORE_BELOW_REJECT"
  val ScoreInLlmBand = "SCORE_IN_LLM_BAND"
  val ScoreOutsideLlmBand = "SCORE_OUTSIDE_LLM_BAND"
  val IdDisagreementBlocksMerge = "ID_DISAGREEMENT_BLOCKS_MERGE"
  val IdDisagreementWithStrongEvidence = "ID_DISAGREEMENT_WITH_STRONG_EVIDENCE"
  val NameOnlyEvidence = "NAME_ONLY_EVIDENCE"
  val TitleOnlyEvidence = "TITLE_ONLY_EVIDENCE"
  val LlmAccept = "LLM_ACCEPT"
  val LlmReject = "LLM_REJECT"
  val LlmAbstain = "LLM_ABSTAIN"
  val LlmLowConfidence = "LLM_LOW_CONFIDENCE"
  val LlmResponseInvalid = "LLM_RESPONSE_INVALID"
  def llmUnavailable(reason: String): String = s"LLM_UNAVAILABLE:$reason"
  def llmReason(code: String): String = s"LLM_REASON:$code"
  def llmCitedField(name: String): String = s"LLM_CITED_FIELD:$name"
  def llmViolation(code: String): String = s"LLM_INVALID:$code"

/** The deterministic decision procedure of a [[ScoringPolicy]].
  *
  * Evaluation order (the first step that decides wins):
  *   1. Authoritative identifier conflict (DOI, arXiv, ORCID disagree): CONFLICT, EXACT_ID.
  *   1. Identifier agreement (an AUTHORITATIVE or AGGREGATOR scheme agrees):
  *      - any other identifier disagrees: CONFLICT;
  *      - researchers: family names differ and given names are incompatible (and the names are not
  *        a name-order swap), or the DBLP homonym numbers differ: CONFLICT;
  *      - works: the title token Jaccard is below the policy's contradiction limit: CONFLICT;
  *      - otherwise ACCEPTED, EXACT_ID, confidence 1.
  *   1. Researchers: different DBLP homonym numbers: REJECTED, DETERMINISTIC_BIBLIOGRAPHIC.
  *   1. Works, no identifier disagreement: exact normalized title, year difference and author
  *      Jaccard within the policy limits: ACCEPTED, DETERMINISTIC_BIBLIOGRAPHIC.
  *   1. Weighted score ([[WeightSet]]), capped just below the accept threshold when the pair has no
  *      real corroborator ([[Corroboration]]): name-only (researchers) or title-only (works)
  *      evidence. Then [[ScoringPolicy]] score to outcome, except that an aggregator identifier
  *      disagreement never gives ACCEPTED (it gives CONFLICT instead) and is never LLM-eligible.
  *
  * Feature sets: `mf-v2` and `mf-v3` are read by feature name; a feature a set does not have is
  * absent and contributes nothing. Pure and deterministic.
  */
object Decider:

  /** Feature sets whose feature names this procedure knows. */
  val KnownFeatureSets: Set[String] =
    Set(MatchFeatures.FeatureSetVersion, ExtendedFeatures.FeatureSetVersion)

  /** Feature key reserved for the decision score in a written `MatchDecision`. */
  val DecisionScoreKey = "decision_score"

  private def sigmoid(x: Double): Double = 1.0 / (1.0 + StrictMath.exp(-x))

  /** The uncapped policy score of a feature map, in [0, 1]. */
  def score(ws: WeightSet, features: Map[String, Double]): Double =
    val sum =
      ws.terms.foldLeft(0.0)((acc, t) => acc + features.get(t.feature).fold(0.0)(t.contribution))
    val r = features.get("source_reliability").fold(1.0)(v => math.max(0.0, math.min(1.0, v)))
    sigmoid(ws.bias + r * sum)

  private def validate(ev: PairEvidence): Vector[String] =
    val errors = Vector.newBuilder[String]
    if ev.entityKind != MatchEntityKind.WORK && ev.entityKind != MatchEntityKind.RESEARCHER then
      errors += s"entityKind ${ev.entityKind} has no scoring policy"
    if !KnownFeatureSets.contains(ev.featureSetVersion) then
      errors += s"featureSetVersion '${ev.featureSetVersion}' is not one of " +
        KnownFeatureSets.toVector.sorted.mkString(", ")
    if ev.sourceKind == null then errors += "sourceKind is missing"
    if ev.targetKind == null then errors += "targetKind is missing"
    if ev.sourceId == null || ev.sourceId.trim.isEmpty then errors += "sourceId is blank"
    if ev.targetId == null || ev.targetId.trim.isEmpty then errors += "targetId is blank"
    if ev.sourceId == ev.targetId then errors += "sourceId equals targetId"
    if ev.features.contains(DecisionScoreKey) then
      errors += s"feature '$DecisionScoreKey' is reserved for the decision score"
    ev.features.foreach { (k, v) =>
      if v.isNaN || v.isInfinite then errors += s"feature '$k' is not finite"
    }
    if ev.sources.isEmpty then errors += "sources is empty"
    errors.result()

  private def is(f: Map[String, Double], k: String, v: Double): Boolean =
    f.get(k).contains(v)

  /** Decides one pair, or explains why the evidence cannot be decided. */
  def decide(policy: ScoringPolicy, ev: PairEvidence): Either[Vector[String], PairDecision] =
    val problems = validate(ev)
    if problems.nonEmpty then Left(problems)
    else Right(decideValid(policy, ev))

  private def decideValid(policy: ScoringPolicy, ev: PairEvidence): PairDecision =
    val f = ev.features
    val d = policy.definition
    val v = ExactIdRules.verdict(ev.entityKind, f)
    val invalidCodes = v.invalid.map(ReasonCodes.idInvalid)

    def make(
        path: MatchPath,
        outcome: MatchOutcome,
        confidence: Double,
        rules: Vector[String],
        reasons: Vector[String],
        score: Option[Double] = None,
        llmEligible: Boolean = false
    ) = PairDecision(
      ev.entityKind,
      ev.sourceKind,
      ev.sourceId,
      ev.targetKind,
      ev.targetId,
      ev.featureSetVersion,
      f,
      ev.sources,
      policy.policyVersion,
      ScoringRules.Version,
      score,
      path,
      outcome,
      confidence,
      rules,
      reasons ++ invalidCodes,
      llmEligible
    )

    val homonymConflict = ev.entityKind == MatchEntityKind.RESEARCHER &&
      is(f, "dblp_suffix_conflict", 1.0)

    if v.authoritativeConflicts.nonEmpty then
      make(
        MatchPath.EXACT_ID,
        MatchOutcome.CONFLICT,
        1.0,
        Vector(Rules.AuthoritativeIdConflict),
        v.authoritativeConflicts.map(ReasonCodes.idConflict) ++
          v.agreeing.map(ReasonCodes.idAgree)
      )
    else if v.exactAgreement.nonEmpty then
      val agreeCodes = v.exactAgreement.map(ReasonCodes.idAgree)
      val contradiction: Vector[String] = ev.entityKind match
        case MatchEntityKind.RESEARCHER =>
          val names = is(f, "family_name_equal", 0.0) && is(f, "given_names_compatible", 0.0) &&
            !is(f, "name_order_swapped", 1.0)
          (if names then Vector(ReasonCodes.NameContradictsId) else Vector.empty) ++
            (if homonymConflict then Vector(ReasonCodes.DblpHomonymNumbersDiffer)
             else Vector.empty)
        case _ =>
          if f.get("title_token_jaccard").exists(_ < d.idTitleContradictionJaccard) then
            Vector(ReasonCodes.TitleContradictsId)
          else Vector.empty
      if v.aggregatorConflicts.nonEmpty then
        make(
          MatchPath.EXACT_ID,
          MatchOutcome.CONFLICT,
          1.0,
          Vector(Rules.AggregatorIdConflict),
          v.aggregatorConflicts.map(ReasonCodes.idConflict) ++ agreeCodes
        )
      else if contradiction.nonEmpty then
        make(
          MatchPath.EXACT_ID,
          MatchOutcome.CONFLICT,
          1.0,
          Vector(Rules.IdAgreementContradicted),
          agreeCodes ++ contradiction
        )
      else
        make(
          MatchPath.EXACT_ID,
          MatchOutcome.ACCEPTED,
          1.0,
          Vector(Rules.ExactIdAgreement),
          agreeCodes
        )
    else if homonymConflict then
      make(
        MatchPath.DETERMINISTIC_BIBLIOGRAPHIC,
        MatchOutcome.REJECTED,
        d.homonymRejectConfidence,
        Vector(Rules.DblpHomonymDistinct),
        Vector(ReasonCodes.DblpHomonymNumbersDiffer)
      )
    else if ev.entityKind == MatchEntityKind.WORK && !v.blocksMerge &&
      is(f, "title_exact", 1.0) &&
      f.get("year_difference").exists(_ <= d.bibliographicMaxYearDifference) &&
      f.get("author_jaccard").exists(_ >= d.bibliographicMinAuthorJaccard)
    then
      make(
        MatchPath.DETERMINISTIC_BIBLIOGRAPHIC,
        MatchOutcome.ACCEPTED,
        d.bibliographicConfidence,
        Vector(Rules.BibliographicExactMatch),
        Vector(ReasonCodes.TitleYearAuthorsMatch)
      )
    else probabilistic(policy, ev, v, make)

  private def probabilistic(
      policy: ScoringPolicy,
      ev: PairEvidence,
      v: ExactIdVerdict,
      make: (
          MatchPath,
          MatchOutcome,
          Double,
          Vector[String],
          Vector[String],
          Option[Double],
          Boolean
      ) => PairDecision
  ): PairDecision =
    val f = ev.features
    val ws = policy.definition.weights(ev.entityKind).get
    val raw = score(ws, f)
    val thinEvidence = Corroboration.of(ev.entityKind, f, v).isEmpty
    val capAt = Math.nextDown(policy.acceptThreshold)
    val s = if thinEvidence && raw > capAt then capAt else raw
    val capRule =
      if !thinEvidence then Vector.empty
      else if ev.entityKind == MatchEntityKind.RESEARCHER then Vector(Rules.NameOnlyEvidenceCap)
      else Vector(Rules.TitleOnlyEvidenceCap)
    val capCode =
      if !thinEvidence then Vector.empty
      else if ev.entityKind == MatchEntityKind.RESEARCHER then Vector(ReasonCodes.NameOnlyEvidence)
      else Vector(ReasonCodes.TitleOnlyEvidence)
    val rules = Vector(Rules.WeightedScore) ++ capRule :+ Rules.ScoreThresholds
    val conflictCodes = v.aggregatorConflicts.map(ReasonCodes.idConflict)
    val p = MatchPath.PROBABILISTIC
    if s >= policy.acceptThreshold then
      if v.aggregatorConflicts.nonEmpty then
        make(
          p,
          MatchOutcome.CONFLICT,
          1.0,
          rules :+ Rules.AggregatorIdConflict,
          conflictCodes :+ ReasonCodes.IdDisagreementWithStrongEvidence,
          Some(s),
          false
        )
      else
        make(
          p,
          MatchOutcome.ACCEPTED,
          s,
          rules,
          capCode :+ ReasonCodes.ScoreAtOrAboveAccept,
          Some(s),
          false
        )
    else if s < policy.rejectThreshold then
      make(
        p,
        MatchOutcome.REJECTED,
        1.0 - s,
        rules,
        capCode ++ conflictCodes :+ ReasonCodes.ScoreBelowReject,
        Some(s),
        false
      )
    else
      val inBand = s >= policy.llmBandMin && s <= policy.llmBandMax
      val eligible = inBand && v.aggregatorConflicts.isEmpty
      val bandCode =
        if eligible then Vector(ReasonCodes.ScoreInLlmBand)
        else if inBand then conflictCodes :+ ReasonCodes.IdDisagreementBlocksMerge
        else Vector(ReasonCodes.ScoreOutsideLlmBand)
      make(
        p,
        MatchOutcome.UNRESOLVED,
        1.0 - math.abs(2.0 * s - 1.0),
        rules,
        capCode ++ bandCode,
        Some(s),
        eligible
      )

/** Writes [[PairDecision]]s as `core` `MatchDecision` records (schema `match-decision-v4`). */
object MatchDecisions:

  /** The `MatchDecision` of a decision, validated by `core`.
    *
    * Fields: `sourceKind` and `sourceId`, `targetKind` and `targetId` (the candidate's typed
    * endpoints, unchanged), `featureSetVersion`, `features` (the features used, plus
    * [[Decider.DecisionScoreKey]] when a score was computed), `rulesFired` (first the scoring-rules
    * version entry, [[ScoringRules.entry]], then the decision's rules), `matchPath`, `decision`,
    * `confidence`, `reasonCodes`, `decidedAt` (supplied by the caller; these functions read no
    * time), and `provenance` (the pair's source records, `runId`, the policy version, and the LLM
    * model and prompt versions when a response was applied; `core` requires both on the
    * LLM_ADJUDICATED path).
    *
    * Since match-decision-v4 a RESEARCHER decision between two mentions, two source author
    * profiles, or a mention and a profile is valid: no researcher ID is invented for it.
    */
  def toRecord(
      d: PairDecision,
      decidedAt: String,
      runId: String
  ): Either[Vector[ValidationError], MatchDecision] =
    val features = d.score.fold(d.features)(s => d.features + (Decider.DecisionScoreKey -> s))
    val record = MatchDecision(
      SchemaVersions.MatchDecision,
      d.entityKind,
      d.sourceKind,
      d.sourceId,
      d.targetKind,
      d.targetId,
      d.featureSetVersion,
      features,
      ScoringRules.entry(d.scoringRulesVersion) +: d.rulesFired,
      d.path,
      d.outcome,
      d.confidence,
      d.reasonCodes,
      decidedAt,
      Provenance(
        SourceRef.canonical(d.sources),
        runId,
        Some(d.policyVersion),
        d.modelVersion,
        d.promptVersion,
        SchemaVersions.MatchDecision
      )
    )
    val errors = Validators.matchDecision(record)
    if errors.isEmpty then Right(record) else Left(errors)
