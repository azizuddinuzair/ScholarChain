package scholarchain.entityresolution.scoring

import scholarchain.core.config.EntityResolutionConfig
import scholarchain.core.model.MatchEntityKind

// The match path of a decision is core's `scholarchain.core.model.MatchPath` (match-decision-v4):
// EXACT_ID (an identifier rule decided), DETERMINISTIC_BIBLIOGRAPHIC (exact normalized title with
// matching year and authors, or different DBLP homonym numbers), PROBABILISTIC (the weighted score
// and the thresholds decided, or left the pair unresolved), and LLM_ADJUDICATED (the pair was in
// the LLM band and a validated, invalid, or abstaining LLM response was applied). Metrics are
// reported separately per path.

/** One additive term of the score's log-odds. A term whose feature is absent contributes nothing
  * (absent is unknown, never zero).
  */
sealed trait Term:
  def feature: String
  def contribution(x: Double): Double

/** `weight * (x - center)`. */
final case class Linear(feature: String, weight: Double, center: Double) extends Term:
  def contribution(x: Double): Double = weight * (x - center)

/** `ifSet` when the 0/1 feature is set (`x >= 0.5`), else `ifUnset`. */
final case class Flag(feature: String, ifSet: Double, ifUnset: Double) extends Term:
  def contribution(x: Double): Double = if x >= 0.5 then ifSet else ifUnset

/** `weight * min(x, cap)`, for counts. */
final case class Capped(feature: String, weight: Double, cap: Double) extends Term:
  def contribution(x: Double): Double = weight * math.min(x, cap)

/** For distances: `bonus` when `x <= free`, else `-min(maxPenalty, perUnit * (x - free))`. */
final case class Gap(
    feature: String,
    free: Double,
    bonus: Double,
    perUnit: Double,
    maxPenalty: Double
) extends Term:
  def contribution(x: Double): Double =
    if x <= free then bonus else -math.min(maxPenalty, perUnit * (x - free))

/** Score weights of one entity kind.
  *
  * Score: `logit = bias + r * sum(term contributions over present features)` and `score = 1 / (1 +
  * exp(-logit))` (`StrictMath.exp`, so the value is bit-for-bit reproducible on every JVM). `r` is
  * the `source_reliability` feature clamped to [0, 1], or 1 when absent: less reliable sources
  * shrink the evidence toward the prior `sigmoid(bias)` instead of pushing it toward either side.
  *
  * Which evidence counts as corroboration (and so lifts the name-only or title-only cap) is not
  * part of a weight set: it is a rule of the decision procedure, [[Corroboration]], versioned by
  * [[ScoringRules.Version]].
  */
final case class WeightSet(
    bias: Double,
    terms: Vector[Term]
):
  def featureNames: Set[String] = terms.map(_.feature).toSet

/** Every fixed value of one scoring-policy version except the thresholds (which come from the
  * file-only configuration).
  *
  * @param idTitleContradictionJaccard
  *   works: an identifier agreement with a title token Jaccard below this is a CONFLICT.
  * @param bibliographicMaxYearDifference
  *   works, deterministic bibliographic rule: largest year difference.
  * @param bibliographicMinAuthorJaccard
  *   works, deterministic bibliographic rule: smallest author name-key Jaccard.
  * @param bibliographicConfidence
  *   confidence recorded by the deterministic bibliographic accept rule.
  * @param homonymRejectConfidence
  *   confidence recorded by the DBLP homonym-number reject rule.
  * @param llmMinConfidence
  *   an LLM ACCEPT or REJECT whose confidence is below this is treated as an abstention.
  */
final case class PolicyDefinition(
    policyVersion: String,
    researcher: WeightSet,
    work: WeightSet,
    idTitleContradictionJaccard: Double,
    bibliographicMaxYearDifference: Double,
    bibliographicMinAuthorJaccard: Double,
    bibliographicConfidence: Double,
    homonymRejectConfidence: Double,
    llmMinConfidence: Double
):
  def weights(kind: MatchEntityKind): Option[WeightSet] = kind match
    case MatchEntityKind.RESEARCHER => Some(researcher)
    case MatchEntityKind.WORK       => Some(work)
    case _                          => None

/** Registered scoring-policy versions.
  *
  * A policy version names exactly one set of weights and rule constants. The thresholds of the same
  * version are in `config/scholarchain.conf` (file-only). Changing any weight or constant here
  * needs a new version entry, and `domain-engineer` then sets that version in the configuration
  * (with a tuning record under `evaluation/entity-resolution/` when the change was chosen on the
  * dev split, gold-label rule in `CLAUDE.md`). A configuration naming an unregistered version is
  * refused, so a version string can never point at two different policies.
  */
object PolicyDefinitions:

  private val researcherV1 = WeightSet(
    bias = -1.0,
    terms = Vector(
      Linear("name_jaro_winkler", 8.0, 0.9),
      Linear("name_token_jaccard", 1.5, 0.5),
      Flag("family_name_equal", 0.5, -2.5),
      Flag("given_names_compatible", 0.75, -3.0),
      Flag("initials_equal", 0.5, 0.0),
      Flag("initials_prefix_compatible", 0.0, -1.5),
      Flag("name_order_swapped", 2.0, 0.0),
      Flag("dblp_suffix_conflict", -6.0, 3.0),
      Capped("shared_coauthor_count", 1.25, 3.0),
      Linear("coauthor_jaccard", 1.0, 0.1),
      Linear("venue_jaccard", 1.5, 0.2),
      Flag("venue_compatible", 0.25, 0.0),
      Gap("year_gap", 5.0, 0.25, 0.1, 1.5),
      Linear("affiliation_jaccard", 2.0, 0.2),
      Flag("affiliation_compatible", 0.5, -0.25),
      Flag("author_position_class_equal", 0.1, -0.1)
    )
  )

  private val workV1 = WeightSet(
    bias = -1.0,
    terms = Vector(
      Linear("title_jaro_winkler", 10.0, 0.9),
      Linear("title_token_jaccard", 3.0, 0.6),
      Flag("title_exact", 1.5, 0.0),
      Gap("year_difference", 1.0, 0.5, 0.75, 3.0),
      Flag("shared_venue", 0.5, 0.0),
      Linear("venue_token_jaccard", 1.0, 0.3),
      Flag("venue_compatible", 0.25, -0.5),
      Linear("author_jaccard", 3.0, 0.5),
      Gap("author_count_difference", 0.0, 0.25, 0.25, 2.0),
      Linear("author_order_concordance", 1.0, 0.5),
      Flag("first_author_equal", 0.25, -0.25),
      Flag("id_repository_agree", 3.0, 0.0),
      Flag("id_repository_conflict", -0.5, 0.0)
    )
  )

  /** `er-v1`: hand-set PROVISIONAL weights and constants, not tuned on any labels. */
  val ErV1: PolicyDefinition = PolicyDefinition(
    policyVersion = "er-v1",
    researcher = researcherV1,
    work = workV1,
    idTitleContradictionJaccard = 0.2,
    bibliographicMaxYearDifference = 1.0,
    bibliographicMinAuthorJaccard = 0.5,
    bibliographicConfidence = 0.98,
    homonymRejectConfidence = 0.99,
    llmMinConfidence = 0.7
  )

  val all: Map[String, PolicyDefinition] = Map(ErV1.policyVersion -> ErV1)

/** A scoring policy: a registered [[PolicyDefinition]] plus the configured thresholds.
  *
  * Score to outcome (for a pair that no identifier or deterministic rule decided):
  *   - `score >= acceptThreshold`: ACCEPTED;
  *   - `score < rejectThreshold`: REJECTED;
  *   - otherwise UNRESOLVED. An UNRESOLVED pair is eligible for LLM adjudication only when
  *     `llmBandMin <= score <= llmBandMax` and no identifier disagrees.
  *
  * Invariant: `0 <= rejectThreshold <= llmBandMin <= llmBandMax <= acceptThreshold <= 1` and
  * `rejectThreshold < acceptThreshold`, all finite.
  */
final case class ScoringPolicy private (
    definition: PolicyDefinition,
    acceptThreshold: Double,
    rejectThreshold: Double,
    llmBandMin: Double,
    llmBandMax: Double
):
  def policyVersion: String = definition.policyVersion

object ScoringPolicy:

  /** Builds a policy, or explains every problem. */
  def of(
      policyVersion: String,
      acceptThreshold: Double,
      rejectThreshold: Double,
      llmBandMin: Double,
      llmBandMax: Double
  ): Either[Vector[String], ScoringPolicy] =
    val values = Vector(
      "acceptThreshold" -> acceptThreshold,
      "rejectThreshold" -> rejectThreshold,
      "llmBandMin" -> llmBandMin,
      "llmBandMax" -> llmBandMax
    )
    val errors = Vector.newBuilder[String]
    val definition = PolicyDefinitions.all.get(policyVersion)
    if definition.isEmpty then
      errors += s"policyVersion '$policyVersion' has no registered weights " +
        s"(registered: ${PolicyDefinitions.all.keys.toVector.sorted.mkString(", ")})"
    values.foreach { (k, v) =>
      if v.isNaN || v.isInfinite || v < 0.0 || v > 1.0 then errors += s"$k $v is not in [0, 1]"
    }
    if !(rejectThreshold <= llmBandMin && llmBandMin <= llmBandMax &&
        llmBandMax <= acceptThreshold)
    then
      errors += "thresholds must satisfy rejectThreshold <= llmBandMin <= llmBandMax <= " +
        "acceptThreshold"
    if !(rejectThreshold < acceptThreshold) then
      errors += "rejectThreshold must be below acceptThreshold"
    val all = errors.result()
    if all.nonEmpty then Left(all)
    else
      Right(
        ScoringPolicy(definition.get, acceptThreshold, rejectThreshold, llmBandMin, llmBandMax)
      )

  /** The policy of the file-only entity-resolution configuration. */
  def fromConfig(c: EntityResolutionConfig): Either[Vector[String], ScoringPolicy] =
    of(c.policyVersion, c.acceptThreshold, c.rejectThreshold, c.llmBandMin, c.llmBandMax)
