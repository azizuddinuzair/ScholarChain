package scholarchain.entityresolution.features

import scholarchain.core.validation.ValidationError
import scholarchain.entityresolution.ids.Identifiers
import scholarchain.entityresolution.names.Names
import scholarchain.entityresolution.text.TextNormalization
import scholarchain.entityresolution.titles.Titles

/** Agreement of one identifier scheme between the two records of a pair.
  *
  *   - `AGREE`: both present, valid, and equal after `core` normalization.
  *   - `CONFLICT`: both present, valid, and different. A conflict is evidence against identity and
  *     must surface as a conflict outcome; it is never merged silently.
  *   - `INVALID`: at least one side is present but malformed (for example an ORCID iD with a wrong
  *     check character). Not used as agreement; reported so that it is never silent.
  *   - `ABSENT`: at least one side has no identifier of this scheme.
  */
enum IdAgreement:
  case AGREE, CONFLICT, INVALID, ABSENT

object IdAgreement:
  def compare(
      a: Option[String],
      b: Option[String],
      normalize: String => Either[ValidationError, String]
  ): IdAgreement =
    val na = a.map(_.trim).filter(_.nonEmpty).map(normalize)
    val nb = b.map(_.trim).filter(_.nonEmpty).map(normalize)
    if na.exists(_.isLeft) || nb.exists(_.isLeft) then INVALID
    else
      (na.flatMap(_.toOption), nb.flatMap(_.toOption)) match
        case (Some(x), Some(y)) => if x == y then AGREE else CONFLICT
        case _                  => ABSENT

  /** Comparison of already-normalized identifiers (no further normalization). */
  def compareNormalized(a: Option[String], b: Option[String]): IdAgreement =
    (a, b) match
      case (Some(x), Some(y)) => if x == y then AGREE else CONFLICT
      case _                  => ABSENT

/** Researcher-side input to feature computation. Raw source spellings; normalization happens here.
  *
  * @param id
  *   the record's ID in the pair (mention ID or researcher ID); not compared.
  * @param dblpPersonKey
  *   DBLP person key when known, compared verbatim after trimming.
  * @param coauthorRawNames
  *   raw names of coauthors (the record's own name may be included; it is ignored).
  * @param venues
  *   raw venue names of the record's works.
  * @param years
  *   publication years of the record's works.
  */
final case class ResearcherFeatureInput(
    id: String,
    rawName: String,
    orcid: Option[String],
    openAlexAuthorId: Option[String],
    dblpPersonKey: Option[String],
    affiliations: Seq[String],
    coauthorRawNames: Seq[String],
    venues: Seq[String],
    years: Seq[Int]
)

/** Work-side input to feature computation. Raw source spellings. */
final case class WorkFeatureInput(
    id: String,
    title: String,
    year: Option[Int],
    venue: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    openAlexId: Option[String],
    dblpKey: Option[String],
    authorRawNames: Seq[String]
)

/** Researcher pair features (feature set `mf-v2`). Every scalar feature is an Option: None means
  * that its input is missing on at least one side (unknown), and the feature is then omitted from
  * the feature map. `Some(0)` or `Some(false)` means that both inputs are present and the measured
  * value is zero. Absence is never encoded as zero.
  */
final case class ResearcherFeatures(
    nameJaroWinkler: Option[Double],
    nameTokenJaccard: Option[Double],
    familyNameEqual: Option[Boolean],
    givenNamesCompatible: Option[Boolean],
    dblpSuffixConflict: Option[Boolean],
    yearGap: Option[Int],
    venueJaccard: Option[Double],
    coauthorJaccard: Option[Double],
    sharedCoauthorCount: Option[Int],
    affiliationJaccard: Option[Double],
    orcid: IdAgreement,
    openAlex: IdAgreement,
    dblpPerson: IdAgreement
):
  def identifiers: Vector[IdAgreement] = Vector(orcid, openAlex, dblpPerson)
  def anyIdConflict: Boolean = identifiers.contains(IdAgreement.CONFLICT)
  def anyIdAgree: Boolean = identifiers.contains(IdAgreement.AGREE)

  /** Similarity in [0, 1] for `MatchCandidate.score`: the name Jaro-Winkler similarity, or 0.0 when
    * a normalized name is empty (the score field cannot be absent). A blocking similarity only,
    * never a decision confidence and never evidence; the feature map omits `name_jaro_winkler` in
    * that case, so the absence stays visible to decision code.
    */
  def primarySimilarity: Double = nameJaroWinkler.getOrElse(0.0)

  def toFeatureMap: Map[String, Double] =
    MatchFeatures.encode(
      Vector(
        "name_jaro_winkler" -> nameJaroWinkler,
        "name_token_jaccard" -> nameTokenJaccard,
        "family_name_equal" -> familyNameEqual.map(MatchFeatures.flag),
        "given_names_compatible" -> givenNamesCompatible.map(MatchFeatures.flag),
        "dblp_suffix_conflict" -> dblpSuffixConflict.map(MatchFeatures.flag),
        "year_gap" -> yearGap.map(_.toDouble),
        "venue_jaccard" -> venueJaccard,
        "coauthor_jaccard" -> coauthorJaccard,
        "shared_coauthor_count" -> sharedCoauthorCount.map(_.toDouble),
        "affiliation_jaccard" -> affiliationJaccard
      ),
      Vector("orcid" -> orcid, "openalex" -> openAlex, "dblp" -> dblpPerson)
    )

/** Work pair features (feature set `mf-v2`). Scalar features follow the same absent-versus-zero
  * rule as [[ResearcherFeatures]].
  */
final case class WorkFeatures(
    titleJaroWinkler: Option[Double],
    titleTokenJaccard: Option[Double],
    titleExact: Option[Boolean],
    yearDifference: Option[Int],
    sharedVenue: Option[Boolean],
    authorJaccard: Option[Double],
    authorCountDifference: Option[Int],
    doi: IdAgreement,
    arxiv: IdAgreement,
    openAlex: IdAgreement,
    dblp: IdAgreement
):
  def identifiers: Vector[IdAgreement] = Vector(doi, arxiv, openAlex, dblp)
  def anyIdConflict: Boolean = identifiers.contains(IdAgreement.CONFLICT)
  def anyIdAgree: Boolean = identifiers.contains(IdAgreement.AGREE)

  /** Similarity in [0, 1] for `MatchCandidate.score`: the title Jaro-Winkler similarity, or 0.0
    * when a normalized title is empty (see [[ResearcherFeatures.primarySimilarity]]).
    */
  def primarySimilarity: Double = titleJaroWinkler.getOrElse(0.0)

  def toFeatureMap: Map[String, Double] =
    MatchFeatures.encode(
      Vector(
        "title_jaro_winkler" -> titleJaroWinkler,
        "title_token_jaccard" -> titleTokenJaccard,
        "title_exact" -> titleExact.map(MatchFeatures.flag),
        "year_difference" -> yearDifference.map(_.toDouble),
        "shared_venue" -> sharedVenue.map(MatchFeatures.flag),
        "author_jaccard" -> authorJaccard,
        "author_count_difference" -> authorCountDifference.map(_.toDouble)
      ),
      Vector("doi" -> doi, "arxiv" -> arxiv, "openalex" -> openAlex, "dblp" -> dblp)
    )

/** Deterministic pair features (feature set version [[FeatureSetVersion]]).
  *
  * Absent versus zero (feature contract). Every scalar feature is typed as an Option. A key missing
  * from the feature map means that the feature's input is missing on at least one side: the value
  * is unknown and must not be read as dissimilarity. A key present with value 0.0 means that both
  * inputs are present and the measured value is zero (for example two non-empty coauthor sets with
  * no coauthor in common). The absence condition of each feature is listed with it below.
  * Identifier features are never absent: their `ABSENT` state is explicit in [[IdAgreement]] and
  * shows as all three of its flags being 0.
  *
  * Researcher features:
  *   - `name_jaro_winkler`: Jaro-Winkler of the two normalized full names
  *     ([[Names.normalizedName]], DBLP homonym number removed). Absent when either normalized name
  *     is empty.
  *   - `name_token_jaccard`: Jaccard of the normalized name token sets. Absent when either token
  *     set is empty.
  *   - `family_name_equal`: 1 when the family keys are equal. Absent when either name has no family
  *     name.
  *   - `given_names_compatible`: 1 when [[Names.givenNamesCompatible]]. Absent when either name has
  *     no given name (compatibility is then unknown, not established).
  *   - `dblp_suffix_conflict`: 1 when both raw names carry DBLP homonym numbers and they differ
  *     (DBLP has decided these are different people), 0 when both carry the same number. Absent
  *     when either raw name has no homonym number.
  *   - `year_gap`: smallest absolute difference between the two publication-year sets. Absent when
  *     either year set is empty.
  *   - `venue_jaccard`: Jaccard of the normalized venue sets. Absent when either set is empty.
  *   - `coauthor_jaccard`, `shared_coauthor_count`: Jaccard and intersection size of the coauthor
  *     name-key sets ([[Names.nameKey]]), after removing both records' own name keys. Both are
  *     absent when either coauthor set is empty (single-author work, giant-team mention sent with
  *     no coauthors, or a source author profile); `shared_coauthor_count` 0.0 therefore always
  *     means two known, disjoint coauthor sets.
  *   - `affiliation_jaccard`: Jaccard of the affiliation token sets (generic words removed). Absent
  *     when either set is empty.
  *   - `id_<scheme>_{agree,conflict,invalid}` for `orcid`, `openalex`, `dblp`: 0/1 flags from
  *     [[IdAgreement]]; `id_any_conflict` and `id_any_agree` summarize them.
  *
  * Work features:
  *   - `title_jaro_winkler`, `title_token_jaccard`, `title_exact` over [[Titles.normalize]]. Absent
  *     when either normalized title is empty.
  *   - `year_difference`: absolute year difference. Absent when either year is missing.
  *   - `shared_venue`: 1 when the normalized venues are equal. Absent when either venue is missing.
  *   - `author_jaccard`: Jaccard of the author name-key sets; `author_count_difference`: absolute
  *     difference of the author counts. Absent when either author list (respectively name-key set)
  *     is empty.
  *   - `id_<scheme>_{agree,conflict,invalid}` for `doi`, `arxiv`, `openalex`, `dblp`. An
  *     arXiv-assigned DOI (`10.48550/arXiv.*`) is compared as an arXiv ID, not as a DOI, so a
  *     preprint DOI never conflicts with the publisher DOI of the same work.
  *
  * Every value in the map is finite. `primarySimilarity` (the `MatchCandidate.score` value) is a
  * blocking similarity that falls back to 0.0 when its feature is absent; it is never evidence.
  */
object MatchFeatures:

  /** Version of the feature definitions; recorded by callers with the policy version. */
  val FeatureSetVersion = "mf-v2"

  def flag(b: Boolean): Double = if b then 1.0 else 0.0

  /** Builds the feature map from optional scalar features and identifier agreements. */
  def encode(
      scalars: Vector[(String, Option[Double])],
      ids: Vector[(String, IdAgreement)]
  ): Map[String, Double] =
    val scalarMap = scalars.collect { case (k, Some(v)) => k -> v }
    val idMap = ids.flatMap { (scheme, a) =>
      Vector(
        s"id_${scheme}_agree" -> flag(a == IdAgreement.AGREE),
        s"id_${scheme}_conflict" -> flag(a == IdAgreement.CONFLICT),
        s"id_${scheme}_invalid" -> flag(a == IdAgreement.INVALID)
      )
    }
    val summary = Vector(
      "id_any_conflict" -> flag(ids.exists(_._2 == IdAgreement.CONFLICT)),
      "id_any_agree" -> flag(ids.exists(_._2 == IdAgreement.AGREE))
    )
    (scalarMap ++ idMap ++ summary).toMap

  private def present(o: Option[String]): Option[String] = o.map(_.trim).filter(_.nonEmpty)

  private def nameKeys(names: Seq[String], exclude: Set[String]): Set[String] =
    names.flatMap(Names.nameKey).toSet -- exclude

  private def affiliationTokens(affs: Seq[String]): Set[String] =
    affs
      .flatMap(TextNormalization.tokens)
      .filterNot(scholarchain.entityresolution.blocking.BlockingKeys.AffiliationStopWords.contains)
      .toSet

  /** Features of a researcher pair. Symmetric: `researcher(a, b) == researcher(b, a)`. */
  def researcher(a: ResearcherFeatureInput, b: ResearcherFeatureInput): ResearcherFeatures =
    val pa = Names.parse(a.rawName)
    val pb = Names.parse(b.rawName)
    val own = Set(Names.nameKey(pa), Names.nameKey(pb)).flatten
    val ca = nameKeys(a.coauthorRawNames, own)
    val cb = nameKeys(b.coauthorRawNames, own)
    val tokA = (pa.givenTokens ++ pa.familyTokens).toSet
    val tokB = (pb.givenTokens ++ pb.familyTokens).toSet
    val suffixConflict = for x <- pa.dblpSuffix; y <- pb.dblpSuffix yield x != y
    ResearcherFeatures(
      nameJaroWinkler = knownJw(pa.normalized, pb.normalized),
      nameTokenJaccard = Similarity.jaccard(tokA, tokB),
      familyNameEqual = Option.when(pa.hasFamily && pb.hasFamily)(pa.familyKey == pb.familyKey),
      givenNamesCompatible = Option.when(pa.givenTokens.nonEmpty && pb.givenTokens.nonEmpty)(
        Names.givenNamesCompatible(pa, pb)
      ),
      dblpSuffixConflict = suffixConflict,
      yearGap = Similarity.minAbsDifference(a.years, b.years),
      venueJaccard = Similarity.jaccard(
        a.venues.flatMap(Titles.normalizeVenue).toSet,
        b.venues.flatMap(Titles.normalizeVenue).toSet
      ),
      coauthorJaccard = Similarity.jaccard(ca, cb),
      sharedCoauthorCount = Option.when(ca.nonEmpty && cb.nonEmpty)((ca intersect cb).size),
      affiliationJaccard =
        Similarity.jaccard(affiliationTokens(a.affiliations), affiliationTokens(b.affiliations)),
      orcid = IdAgreement.compare(a.orcid, b.orcid, Identifiers.orcid),
      openAlex =
        IdAgreement.compare(a.openAlexAuthorId, b.openAlexAuthorId, Identifiers.openAlexAuthor),
      dblpPerson = IdAgreement.compareNormalized(present(a.dblpPersonKey), present(b.dblpPersonKey))
    )

  /** Effective (DOI, arXiv) work IDs: an arXiv-assigned DOI becomes the arXiv ID. A malformed value
    * stays a `Left` so that the comparison reports `INVALID`.
    */
  private def effectiveIds(
      w: WorkFeatureInput
  ): (Option[Either[ValidationError, String]], Option[Either[ValidationError, String]]) =
    val doi = present(w.doi).map(Identifiers.doi)
    val arxivFromDoi = doi.flatMap(_.toOption).flatMap(Identifiers.arxivFromDoi)
    val effDoi = if arxivFromDoi.isDefined then None else doi
    val effArxiv = present(w.arxivId).map(Identifiers.arxiv).orElse(arxivFromDoi.map(Right(_)))
    (effDoi, effArxiv)

  private def compareResults(
      a: Option[Either[ValidationError, String]],
      b: Option[Either[ValidationError, String]]
  ): IdAgreement =
    if a.exists(_.isLeft) || b.exists(_.isLeft) then IdAgreement.INVALID
    else IdAgreement.compareNormalized(a.flatMap(_.toOption), b.flatMap(_.toOption))

  /** Features of a work pair. Symmetric: `work(a, b) == work(b, a)`. */
  def work(a: WorkFeatureInput, b: WorkFeatureInput): WorkFeatures =
    val ta = Titles.normalize(a.title)
    val tb = Titles.normalize(b.title)
    val (doiA, arxA) = effectiveIds(a)
    val (doiB, arxB) = effectiveIds(b)
    val authorsA = nameKeys(a.authorRawNames, Set.empty)
    val authorsB = nameKeys(b.authorRawNames, Set.empty)
    WorkFeatures(
      titleJaroWinkler = knownJw(ta, tb),
      titleTokenJaccard =
        Similarity.jaccard(Titles.tokens(a.title).toSet, Titles.tokens(b.title).toSet),
      titleExact = Option.when(ta.nonEmpty && tb.nonEmpty)(ta == tb),
      yearDifference = for x <- a.year; y <- b.year yield math.abs(x - y),
      sharedVenue =
        for
          x <- present(a.venue).flatMap(Titles.normalizeVenue)
          y <- present(b.venue).flatMap(Titles.normalizeVenue)
        yield x == y,
      authorJaccard = Similarity.jaccard(authorsA, authorsB),
      authorCountDifference =
        if a.authorRawNames.isEmpty || b.authorRawNames.isEmpty then None
        else Some(math.abs(a.authorRawNames.size - b.authorRawNames.size)),
      doi = compareResults(doiA, doiB),
      arxiv = compareResults(arxA, arxB),
      openAlex = IdAgreement.compare(a.openAlexId, b.openAlexId, Identifiers.openAlexWork),
      dblp = IdAgreement.compareNormalized(present(a.dblpKey), present(b.dblpKey))
    )

  /** Symmetric Jaro-Winkler, or None when either string is empty (unknown, not zero). */
  private def knownJw(x: String, y: String): Option[Double] =
    Option.when(x.nonEmpty && y.nonEmpty)(symmetricJw(x, y))

  /** Jaro-Winkler made exactly symmetric by evaluating in a fixed argument order. */
  private def symmetricJw(x: String, y: String): Double =
    if x.compareTo(y) <= 0 then Similarity.jaroWinkler(x, y) else Similarity.jaroWinkler(y, x)
