package scholarchain.entityresolution.ids

import scholarchain.core.model.MatchEntityKind
import scholarchain.core.validation.ValidationError
import scholarchain.entityresolution.features.IdAgreement

/** How much an identifier scheme proves (exact identifier rules, policy formula `er-v1`).
  *
  *   - AUTHORITATIVE: a persistent identifier assigned by a registration authority (DOI, arXiv,
  *     ORCID). Agreement is identity (match path EXACT_ID). Disagreement is a CONFLICT outcome,
  *     always, whatever any other evidence says.
  *   - AGGREGATOR: an identifier assigned by an aggregator or a dataset (OpenAlex, Semantic
  *     Scholar, DBLP), whose records are known to contain duplicates and split identities.
  *     Agreement is identity (EXACT_ID). Disagreement is never merged: the pair cannot be ACCEPTED
  *     by the probabilistic path, cannot be sent to LLM adjudication, and becomes a CONFLICT
  *     outcome if the other evidence would otherwise accept it.
  *   - CORROBORATING: an identifier that two distinct entities can legitimately share or that one
  *     entity can have several of (repository URLs). Agreement and disagreement are only evidence
  *     for the score; neither is an exact rule.
  */
enum IdAuthority:
  case AUTHORITATIVE, AGGREGATOR, CORROBORATING

/** Identifier schemes of the exact identifier rules. `featureName` is the `<scheme>` part of the
  * `id_<scheme>_{agree,conflict,invalid}` feature flags, shared with feature set `mf-v2` where the
  * scheme exists there.
  */
enum IdScheme(
    val entityKind: MatchEntityKind,
    val featureName: String,
    val authority: IdAuthority
):
  case DOI extends IdScheme(MatchEntityKind.WORK, "doi", IdAuthority.AUTHORITATIVE)
  case ARXIV extends IdScheme(MatchEntityKind.WORK, "arxiv", IdAuthority.AUTHORITATIVE)
  case OPENALEX_WORK extends IdScheme(MatchEntityKind.WORK, "openalex", IdAuthority.AGGREGATOR)
  case S2_PAPER extends IdScheme(MatchEntityKind.WORK, "s2", IdAuthority.AGGREGATOR)
  case DBLP_RECORD extends IdScheme(MatchEntityKind.WORK, "dblp", IdAuthority.AGGREGATOR)
  case REPOSITORY_URL
      extends IdScheme(MatchEntityKind.WORK, "repository", IdAuthority.CORROBORATING)
  case ORCID extends IdScheme(MatchEntityKind.RESEARCHER, "orcid", IdAuthority.AUTHORITATIVE)
  case OPENALEX_AUTHOR
      extends IdScheme(MatchEntityKind.RESEARCHER, "openalex", IdAuthority.AGGREGATOR)
  case S2_AUTHOR extends IdScheme(MatchEntityKind.RESEARCHER, "s2", IdAuthority.AGGREGATOR)
  case DBLP_PERSON extends IdScheme(MatchEntityKind.RESEARCHER, "dblp", IdAuthority.AGGREGATOR)

  def agreeFeature: String = s"id_${featureName}_agree"
  def conflictFeature: String = s"id_${featureName}_conflict"
  def invalidFeature: String = s"id_${featureName}_invalid"

  /** Normalizes one raw value of this scheme ([[IdentifierNormalization]], `core` parsers). */
  def normalize(raw: String): Either[ValidationError, String] = this match
    case DOI             => IdentifierNormalization.doi(raw)
    case ARXIV           => IdentifierNormalization.arxiv(raw)
    case OPENALEX_WORK   => IdentifierNormalization.openAlexWork(raw)
    case S2_PAPER        => IdentifierNormalization.semanticScholarPaper(raw)
    case DBLP_RECORD     => IdentifierNormalization.dblpRecordKey(raw)
    case REPOSITORY_URL  => IdentifierNormalization.repositoryUrl(raw)
    case ORCID           => IdentifierNormalization.orcid(raw)
    case OPENALEX_AUTHOR => IdentifierNormalization.openAlexAuthor(raw)
    case S2_AUTHOR       => IdentifierNormalization.semanticScholarAuthor(raw)
    case DBLP_PERSON     => IdentifierNormalization.dblpPersonKey(raw)

object IdScheme:
  /** The schemes of one entity kind, in declaration order. */
  def forKind(kind: MatchEntityKind): Vector[IdScheme] =
    values.toVector.filter(_.entityKind == kind)

/** The raw identifier values of one record, by scheme. A scheme may hold several values (for
  * example several repository URLs); blank values are ignored.
  */
final case class IdentifierSet(values: Map[IdScheme, Vector[String]]):
  def get(s: IdScheme): Vector[String] =
    values.getOrElse(s, Vector.empty).map(_.trim).filter(_.nonEmpty)

object IdentifierSet:
  val empty: IdentifierSet = IdentifierSet(Map.empty)

  def of(pairs: (IdScheme, Option[String])*): IdentifierSet =
    IdentifierSet(
      pairs
        .groupMap(_._1)(_._2)
        .view
        .mapValues(_.flatten.toVector)
        .toMap
    )

/** What the identifier flags of one pair say, by authority class. */
final case class ExactIdVerdict(
    agreeing: Vector[IdScheme],
    authoritativeConflicts: Vector[IdScheme],
    aggregatorConflicts: Vector[IdScheme],
    corroboratingConflicts: Vector[IdScheme],
    invalid: Vector[IdScheme]
):
  /** An identifier that proves identity agrees (AUTHORITATIVE or AGGREGATOR). */
  def exactAgreement: Vector[IdScheme] =
    agreeing.filter(_.authority != IdAuthority.CORROBORATING)

  /** Any authoritative or aggregator disagreement: the pair is never merged. */
  def blocksMerge: Boolean = authoritativeConflicts.nonEmpty || aggregatorConflicts.nonEmpty

/** Exact identifier rules for DOI, arXiv ID, ORCID, OpenAlex ID, Semantic Scholar ID, repository
  * URL, and the DBLP keys (see [[IdAuthority]] for what each class proves).
  *
  * Comparison of one scheme: every value on each side is normalized ([[IdScheme.normalize]]). If
  * any value on either side is malformed, the scheme is INVALID (reported, never used as
  * agreement). Otherwise, when both sides have values, the scheme AGREEs if the two value sets
  * share a value and CONFLICTs if they share none; when either side has no value it is ABSENT.
  *
  * An arXiv-assigned DOI (`10.48550/arXiv.<id>`) is compared as the arXiv ID it names, not as a
  * DOI, so a preprint never conflicts with the publisher DOI of the same work.
  */
object ExactIdRules:

  private type Normalized = Map[IdScheme, Vector[Either[ValidationError, String]]]

  private def normalized(kind: MatchEntityKind, ids: IdentifierSet): Normalized =
    val base = IdScheme.forKind(kind).map(s => s -> ids.get(s).map(s.normalize)).toMap
    if kind != MatchEntityKind.WORK then base
    else
      val dois = base.getOrElse(IdScheme.DOI, Vector.empty)
      val fromDoi = dois.flatMap(_.toOption).flatMap(Identifiers.arxivFromDoi)
      val keptDois = dois.filter(_.forall(d => Identifiers.arxivFromDoi(d).isEmpty))
      base
        .updated(IdScheme.DOI, keptDois)
        .updated(
          IdScheme.ARXIV,
          base.getOrElse(IdScheme.ARXIV, Vector.empty) ++ fromDoi.map(Right(_))
        )

  private def agreement(
      a: Vector[Either[ValidationError, String]],
      b: Vector[Either[ValidationError, String]]
  ): IdAgreement =
    if a.exists(_.isLeft) || b.exists(_.isLeft) then IdAgreement.INVALID
    else
      val sa = a.flatMap(_.toOption).toSet
      val sb = b.flatMap(_.toOption).toSet
      if sa.isEmpty || sb.isEmpty then IdAgreement.ABSENT
      else if (sa intersect sb).nonEmpty then IdAgreement.AGREE
      else IdAgreement.CONFLICT

  /** Agreement of every scheme of `kind`, in declaration order. Symmetric in `a` and `b`. */
  def compare(
      kind: MatchEntityKind,
      a: IdentifierSet,
      b: IdentifierSet
  ): Vector[(IdScheme, IdAgreement)] =
    val na = normalized(kind, a)
    val nb = normalized(kind, b)
    IdScheme
      .forKind(kind)
      .map(s => s -> agreement(na.getOrElse(s, Vector.empty), nb.getOrElse(s, Vector.empty)))

  /** Identifier feature flags (feature set `mf-v3`): `id_<scheme>_{agree,conflict,invalid}` for
    * every scheme of `kind`, `id_any_conflict` and `id_any_agree` over every scheme, and
    * `external_id_agree_count` and `external_id_conflict_count`. Never absent: ABSENT shows as all
    * three flags of the scheme being 0.
    */
  def flags(kind: MatchEntityKind, a: IdentifierSet, b: IdentifierSet): Map[String, Double] =
    val compared = compare(kind, a, b)
    def flag(x: Boolean) = if x then 1.0 else 0.0
    val perScheme = compared.flatMap { (s, ag) =>
      Vector(
        s.agreeFeature -> flag(ag == IdAgreement.AGREE),
        s.conflictFeature -> flag(ag == IdAgreement.CONFLICT),
        s.invalidFeature -> flag(ag == IdAgreement.INVALID)
      )
    }
    val agreeCount = compared.count(_._2 == IdAgreement.AGREE)
    val conflictCount = compared.count(_._2 == IdAgreement.CONFLICT)
    (perScheme ++ Vector(
      "id_any_conflict" -> flag(conflictCount > 0),
      "id_any_agree" -> flag(agreeCount > 0),
      "external_id_agree_count" -> agreeCount.toDouble,
      "external_id_conflict_count" -> conflictCount.toDouble
    )).toMap

  /** Reads the identifier flags of a feature map (feature set `mf-v2` or `mf-v3`). A flag that is
    * missing (for example a scheme `mf-v2` does not have) counts as not set.
    */
  def verdict(kind: MatchEntityKind, features: Map[String, Double]): ExactIdVerdict =
    val schemes = IdScheme.forKind(kind)
    def set(name: String) = features.get(name).exists(_ >= 0.5)
    val conflicts = schemes.filter(s => set(s.conflictFeature))
    ExactIdVerdict(
      agreeing = schemes.filter(s => set(s.agreeFeature)),
      authoritativeConflicts = conflicts.filter(_.authority == IdAuthority.AUTHORITATIVE),
      aggregatorConflicts = conflicts.filter(_.authority == IdAuthority.AGGREGATOR),
      corroboratingConflicts = conflicts.filter(_.authority == IdAuthority.CORROBORATING),
      invalid = schemes.filter(s => set(s.invalidFeature))
    )
