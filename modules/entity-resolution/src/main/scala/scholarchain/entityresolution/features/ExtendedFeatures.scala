package scholarchain.entityresolution.features

import scholarchain.core.model.{MatchEntityKind, SourceType}
import scholarchain.entityresolution.blocking.BlockingKeys
import scholarchain.entityresolution.ids.{ExactIdRules, IdScheme, IdentifierSet}
import scholarchain.entityresolution.names.{NamesV2, ParsedName}
import scholarchain.entityresolution.text.TextNormalizationV2
import scholarchain.entityresolution.titles.TitlesV2

/** Researcher-side decision input: the `mf-v2` input plus the context the new features need.
  *
  * @param source
  *   dataset the record was read from (source reliability).
  * @param authorPosition
  *   0-based author position of the mention on its work, when the record is a mention.
  * @param authorCount
  *   number of authors of that work.
  * @param semanticScholarAuthorId
  *   Semantic Scholar author ID, when the source has one (none of the current datasets does).
  */
final case class ResearcherContext(
    input: ResearcherFeatureInput,
    source: SourceType,
    authorPosition: Option[Int] = None,
    authorCount: Option[Int] = None,
    semanticScholarAuthorId: Option[String] = None
):
  def identifiers: IdentifierSet = IdentifierSet.of(
    IdScheme.ORCID -> input.orcid,
    IdScheme.OPENALEX_AUTHOR -> input.openAlexAuthorId,
    IdScheme.S2_AUTHOR -> semanticScholarAuthorId,
    IdScheme.DBLP_PERSON -> input.dblpPersonKey
  )

/** Work-side decision input: the `mf-v2` input plus the context the new features need.
  *
  * @param semanticScholarPaperId
  *   Semantic Scholar paper ID, when the source has one (none of the current datasets does).
  * @param repositoryUrls
  *   code or data repository URLs the record names (none of the current datasets carries them).
  */
final case class WorkContext(
    input: WorkFeatureInput,
    source: SourceType,
    semanticScholarPaperId: Option[String] = None,
    repositoryUrls: Vector[String] = Vector.empty
):
  def identifiers: IdentifierSet =
    val base = IdentifierSet.of(
      IdScheme.DOI -> input.doi,
      IdScheme.ARXIV -> input.arxivId,
      IdScheme.OPENALEX_WORK -> input.openAlexId,
      IdScheme.S2_PAPER -> semanticScholarPaperId,
      IdScheme.DBLP_RECORD -> input.dblpKey
    )
    IdentifierSet(base.values.updated(IdScheme.REPOSITORY_URL, repositoryUrls))

/** Source reliability prior (feature `source_reliability`, feature set `mf-v3`).
  *
  * A fixed, documented prior on how far a source's metadata is curated, not a value learned from
  * labels: DBLP 0.95 (curated bibliography with manual author disambiguation), Crossref 0.90
  * (publisher-deposited metadata), ORCID 0.90 (researcher-asserted records), OpenAlex 0.80
  * (automatically aggregated and disambiguated). PROVISIONAL: changing a value is a feature set
  * version change.
  */
object SourceReliability:
  val Values: Map[SourceType, Double] = Map(
    SourceType.DBLP -> 0.95,
    SourceType.CROSSREF -> 0.90,
    SourceType.ORCID -> 0.90,
    SourceType.OPENALEX -> 0.80
  )

  /** The pair's reliability: the smaller of the two sources' values. */
  def pair(a: SourceType, b: SourceType): Double = math.min(Values(a), Values(b))

/** Decision features, feature set [[FeatureSetVersion]] (`mf-v3`).
  *
  * `mf-v3` is every scalar feature of `mf-v2` ([[MatchFeatures]], unchanged, still computed by the
  * functions `modules/hadoop` calls), plus the features below, plus identifier flags recomputed by
  * [[ExactIdRules]] over every identifier scheme (so `id_*` flags use [[IdentifierNormalization]]
  * version 2 and include Semantic Scholar and repository URL schemes). The absent-versus-zero
  * contract of [[MatchFeatures]] holds: a key is missing when its input is missing on at least one
  * side, and a present 0.0 is a measured zero. Every feature is symmetric in the two records and
  * finite.
  *
  * New researcher features (names parsed by [[NamesV2]]):
  *   - `initials_equal`: 1 when the sequences of given-name initials are equal. Absent when either
  *     name has no given name.
  *   - `initials_prefix_compatible`: 1 when one initials sequence is a prefix of the other (`J` and
  *     `J K`), 0 otherwise. Absent when either name has no given name.
  *   - `name_order_swapped`: 1 when the family names differ but the two names have the same tokens
  *     (`Wang Wei` and `Wei Wang`, written in different name orders), else 0. Absent when either
  *     name lacks a given or a family name.
  *   - `author_position_class_equal` (author order): 1 when both mentions are in the same author
  *     position class (sole, first, last, middle) on their works, else 0. Absent when either
  *     position or author count is unknown or inconsistent.
  *   - `affiliation_best_jaccard`: the largest token Jaccard between one affiliation of each side
  *     (version 2 tokens, generic words such as `university` removed). Absent when either side has
  *     no affiliation tokens.
  *   - `affiliation_compatible`: 1 when `affiliation_best_jaccard` is at least
  *     [[CompatibleJaccard]], or one affiliation's token set contains the other's; else 0. Absent
  *     as above.
  *   - `venue_compatible`: 1 when some venue of each side is compatible (see work
  *     `venue_compatible`); else 0. Absent when either side has no venue tokens.
  *
  * New work features:
  *   - `first_author_equal` (author order): 1 when the first authors have the same name key
  *     ([[NamesV2.nameKey]]). Absent when either work has no author with a name key first.
  *   - `author_order_concordance` (author order): over pairs of authors present on both works (by
  *     name key, keys unique on each work), the fraction of pairs in the same relative order.
  *     Absent when fewer than two authors are shared.
  *   - `venue_token_jaccard`: Jaccard of the venue token sets ([[TitlesV2.venueTokens]]: stop words
  *     and numbers removed). Absent when either venue has no tokens.
  *   - `venue_compatible`: 1 when `venue_token_jaccard` is at least [[CompatibleJaccard]] or one
  *     token set contains the other (`ICDE` is compatible with `IEEE ICDE 2023`); else 0. Absent as
  *     above.
  *
  * Both kinds:
  *   - `source_reliability`: [[SourceReliability.pair]]. Always present.
  *   - `external_id_agree_count`, `external_id_conflict_count`, and the `id_*` flags:
  *     [[ExactIdRules.flags]]. Always present.
  *
  * Citation-neighbourhood evidence (shared references or citing works) is not computed: none of the
  * ScholarChain datasets in this phase provides reference lists for the candidate records, so no
  * such feature exists in `mf-v3` and none is approximated.
  */
object ExtendedFeatures:

  /** Version of these definitions. */
  val FeatureSetVersion = "mf-v3"

  /** Jaccard at or above which two affiliation or venue token sets are compatible. */
  val CompatibleJaccard = 0.5

  private def flag(b: Boolean): Double = if b then 1.0 else 0.0

  private def compatible(x: Set[String], y: Set[String]): Boolean =
    x.nonEmpty && y.nonEmpty &&
      (x.subsetOf(y) || y.subsetOf(x) || Similarity.jaccard(x, y).exists(_ >= CompatibleJaccard))

  private def affiliationTokens(aff: String): Set[String] =
    TextNormalizationV2.tokens(aff).filterNot(BlockingKeys.AffiliationStopWords.contains).toSet

  private def bestJaccard(xs: Seq[Set[String]], ys: Seq[Set[String]]): Option[Double] =
    val js = for x <- xs; y <- ys; j <- Similarity.jaccard(x, y) yield j
    js.maxOption

  private def anyCompatible(xs: Seq[Set[String]], ys: Seq[Set[String]]): Boolean =
    xs.exists(x => ys.exists(y => compatible(x, y)))

  private def positionClass(pos: Option[Int], count: Option[Int]): Option[String] =
    for
      p <- pos
      n <- count
      if n >= 1 && p >= 0 && p < n
    yield
      if n == 1 then "sole"
      else if p == 0 then "first"
      else if p == n - 1 then "last"
      else "middle"

  private def isPrefix(x: Vector[String], y: Vector[String]): Boolean =
    if x.size <= y.size then y.startsWith(x) else x.startsWith(y)

  /** The new researcher features only (without `mf-v2` features and identifier flags). */
  def researcherExtras(a: ResearcherContext, b: ResearcherContext): Map[String, Double] =
    val pa = NamesV2.parse(a.input.rawName)
    val pb = NamesV2.parse(b.input.rawName)
    val bothGiven = pa.givenTokens.nonEmpty && pb.givenTokens.nonEmpty
    def full(p: ParsedName) = (p.givenTokens ++ p.familyTokens).sorted
    val swapped = Option.when(bothGiven && pa.hasFamily && pb.hasFamily)(
      pa.familyKey != pb.familyKey && full(pa) == full(pb)
    )
    val affA = a.input.affiliations.map(affiliationTokens).filter(_.nonEmpty)
    val affB = b.input.affiliations.map(affiliationTokens).filter(_.nonEmpty)
    val venA = a.input.venues.map(TitlesV2.venueTokens).filter(_.nonEmpty)
    val venB = b.input.venues.map(TitlesV2.venueTokens).filter(_.nonEmpty)
    val classA = positionClass(a.authorPosition, a.authorCount)
    val classB = positionClass(b.authorPosition, b.authorCount)
    val best = bestJaccard(affA, affB)
    Vector(
      "initials_equal" -> Option.when(bothGiven)(flag(pa.initials == pb.initials)),
      "initials_prefix_compatible" -> Option.when(bothGiven)(
        flag(isPrefix(pa.initials, pb.initials))
      ),
      "name_order_swapped" -> swapped.map(flag),
      "author_position_class_equal" -> (for x <- classA; y <- classB yield flag(x == y)),
      "affiliation_best_jaccard" -> best,
      "affiliation_compatible" -> best.map(_ => flag(anyCompatible(affA, affB))),
      "venue_compatible" -> Option.when(venA.nonEmpty && venB.nonEmpty)(
        flag(anyCompatible(venA, venB))
      )
    ).collect { case (k, Some(v)) => k -> v }.toMap

  private def orderedKeys(names: Seq[String]): Vector[String] =
    val keys = names.flatMap(NamesV2.nameKey).toVector
    val counts = keys.groupBy(identity).view.mapValues(_.size).toMap
    keys.filter(k => counts(k) == 1)

  /** Fraction of shared-author pairs in the same relative order on both works. */
  def authorOrderConcordance(a: Seq[String], b: Seq[String]): Option[Double] =
    val ka = orderedKeys(a)
    val kb = orderedKeys(b)
    val shared = ka.filter(kb.contains)
    if shared.size < 2 then None
    else
      val posB = kb.zipWithIndex.toMap
      val pairs = for
        i <- shared.indices
        j <- (i + 1) until shared.size
      yield posB(shared(i)) < posB(shared(j))
      Some(pairs.count(identity).toDouble / pairs.size.toDouble)

  /** The new work features only (without `mf-v2` features and identifier flags). */
  def workExtras(a: WorkContext, b: WorkContext): Map[String, Double] =
    val firstA = a.input.authorRawNames.headOption.flatMap(NamesV2.nameKey)
    val firstB = b.input.authorRawNames.headOption.flatMap(NamesV2.nameKey)
    val va = a.input.venue.map(TitlesV2.venueTokens).getOrElse(Set.empty)
    val vb = b.input.venue.map(TitlesV2.venueTokens).getOrElse(Set.empty)
    Vector(
      "first_author_equal" -> (for x <- firstA; y <- firstB yield flag(x == y)),
      "author_order_concordance" -> authorOrderConcordance(
        a.input.authorRawNames,
        b.input.authorRawNames
      ),
      "venue_token_jaccard" -> Similarity.jaccard(va, vb),
      "venue_compatible" -> Option.when(va.nonEmpty && vb.nonEmpty)(flag(compatible(va, vb)))
    ).collect { case (k, Some(v)) => k -> v }.toMap

  private def withoutIdFlags(m: Map[String, Double]): Map[String, Double] =
    m.filterNot((k, _) => k.startsWith("id_"))

  /** Every `mf-v3` feature of a researcher pair. Symmetric. */
  def researcher(a: ResearcherContext, b: ResearcherContext): Map[String, Double] =
    withoutIdFlags(MatchFeatures.researcher(a.input, b.input).toFeatureMap) ++
      researcherExtras(a, b) ++
      ExactIdRules.flags(MatchEntityKind.RESEARCHER, a.identifiers, b.identifiers) +
      ("source_reliability" -> SourceReliability.pair(a.source, b.source))

  /** Every `mf-v3` feature of a work pair. Symmetric. */
  def work(a: WorkContext, b: WorkContext): Map[String, Double] =
    withoutIdFlags(MatchFeatures.work(a.input, b.input).toFeatureMap) ++
      workExtras(a, b) ++
      ExactIdRules.flags(MatchEntityKind.WORK, a.identifiers, b.identifiers) +
      ("source_reliability" -> SourceReliability.pair(a.source, b.source))
