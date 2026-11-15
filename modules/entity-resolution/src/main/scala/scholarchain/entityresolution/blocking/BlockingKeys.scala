package scholarchain.entityresolution.blocking

import scholarchain.core.ids.StableHash
import scholarchain.core.validation.ValidationError
import scholarchain.entityresolution.ids.Identifiers
import scholarchain.entityresolution.names.Names
import scholarchain.entityresolution.text.TextNormalization
import scholarchain.entityresolution.titles.Titles

/** Blocking input for one researcher mention (for example one DBLP author position), in the
  * source's raw spelling. Normalization happens here, never in the caller.
  *
  * @param coauthorRawNames
  *   raw names of the other authors on the same work (the mention's own name may be included; it is
  *   ignored).
  */
final case class ResearcherBlockingInput(
    rawName: String,
    coauthorRawNames: Seq[String],
    affiliationRaw: Option[String],
    orcid: Option[String],
    openAlexAuthorId: Option[String]
)

/** Blocking input for one work record, in the source's raw spelling. */
final case class WorkBlockingInput(
    title: String,
    year: Option[Int],
    venue: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    openAlexId: Option[String]
)

/** All blocking keys of one record.
  *
  * @param primary
  *   the primary key, or None when the record cannot be blocked (a name with no family name, a
  *   blank title); the caller counts such records.
  * @param refinements
  *   refinement segments by key type, each sorted and distinct, for [[BlockSplitter]].
  * @param exactIdKeys
  *   exact-identifier keys, sorted by rendered form.
  * @param identifierErrors
  *   identifiers that were present but malformed; reported, never silently dropped.
  */
final case class BlockingKeySet(
    primary: Option[BlockingKey],
    refinements: Map[BlockingKeyType, Vector[String]],
    exactIdKeys: Vector[BlockingKey],
    identifierErrors: Vector[ValidationError]
)

/** Blocking-key formulas, policy formula version 1. Pure and deterministic.
  *
  * Researcher (one mention):
  *   - `RN` primary: `familyKey|initial` from [[Names.nameKey]] (DBLP homonym number removed;
  *     initial `-` when there is no given name), for example `singh|m`.
  *   - `RC` refinement segments: `RC=<family>_<initial>` for each distinct coauthor name key other
  *     than the mention's own, sorted, at most `maxCoauthorSegments` (the smallest ones).
  *   - `RA` refinement segment: `RA=<t1>_<t2>`, the first `AffiliationKeyTokens` affiliation tokens
  *     that are not generic words ([[AffiliationStopWords]]).
  *   - `RO`, `RX` exact keys: the `core` ORCID and OpenAlex author IDs.
  *
  * Work:
  *   - `WT` primary:
  *     `<first titlePrefixTokens non-stop-word title tokens joined by _>|<year or ->`, for example
  *     `transparency_translucency|2014`.
  *   - `WF` refinement segment: `WF=<first FullTitleHashChars hex of SHA-256 of the full normalized
  *     title>`.
  *   - `WV` refinement segment: `WV=<first VenueKeyTokens non-stop-word venue tokens joined by _>`.
  *   - `WD`, `WA`, `WO` exact keys: `core` DOI, arXiv, and OpenAlex work IDs. An arXiv-assigned DOI
  *     (`10.48550/arXiv.*`) also yields the arXiv key.
  *
  * Child keys made by [[BlockSplitter]] have the refinement type and the value `<parent
  * value>|<segment>`, or `<parent value>|<code>=-` for records with no segment of that type.
  */
object BlockingKeys:

  /** Generic affiliation words skipped by the affiliation segment (normalized form). */
  val AffiliationStopWords: Set[String] = Titles.StopWords ++ Set(
    "university",
    "univ",
    "universitat",
    "universite",
    "universidad",
    "universita",
    "department",
    "dept",
    "institute",
    "inst",
    "institut",
    "school",
    "college",
    "faculty",
    "laboratory",
    "lab",
    "center",
    "centre",
    "research",
    "science",
    "sciences",
    "engineering",
    "computer"
  )

  private def researcherSegment(nameKey: String): String = nameKey.replace('|', '_')

  /** Coauthor refinement segments for a mention whose own name key is `ownKey`. */
  def coauthorSegments(
      ownKey: Option[String],
      coauthorRawNames: Seq[String],
      max: Int
  ): Vector[String] =
    coauthorRawNames
      .flatMap(Names.nameKey)
      .filterNot(k => ownKey.contains(k))
      .distinct
      .sorted
      .take(max)
      .map(k => s"${BlockingKeyType.RESEARCHER_COAUTHOR.code}=${researcherSegment(k)}")
      .toVector

  /** Affiliation refinement segment. */
  def affiliationSegment(affiliationRaw: String): Option[String] =
    val toks = TextNormalization
      .tokens(affiliationRaw)
      .filterNot(AffiliationStopWords.contains)
      .take(BlockingPolicy.AffiliationKeyTokens)
    if toks.isEmpty then None
    else Some(s"${BlockingKeyType.RESEARCHER_AFFILIATION.code}=${toks.mkString("_")}")

  /** Full-title refinement segment. */
  def fullTitleSegment(title: String): Option[String] =
    val n = Titles.normalize(title)
    if n.isEmpty then None
    else
      val h = StableHash.plainSha256(n).take(BlockingPolicy.FullTitleHashChars)
      Some(s"${BlockingKeyType.WORK_FULL_TITLE.code}=$h")

  /** Venue refinement segment. */
  def venueSegment(venue: String): Option[String] =
    Titles
      .venueKey(venue, BlockingPolicy.VenueKeyTokens)
      .map(k => s"${BlockingKeyType.WORK_VENUE.code}=$k")

  /** Work primary key value, or None for a title with no letters or digits. */
  def titleYearValue(title: String, year: Option[Int], prefixTokens: Int): Option[String] =
    Titles
      .prefixTokens(title, prefixTokens)
      .map(t => s"${t.mkString("_")}|${year.fold("-")(_.toString)}")

  private def present(o: Option[String]): Option[String] = o.map(_.trim).filter(_.nonEmpty)

  private def exact(
      policy: BlockingPolicy,
      parts: Seq[(BlockingKeyType, Option[String], String => Either[ValidationError, String])]
  ): (Vector[BlockingKey], Vector[ValidationError]) =
    val results = parts.flatMap { (t, raw, f) => present(raw).map(r => f(r).map(t -> _)) }
    val keys = results.collect { case Right((t, id)) => BlockingKey(policy.policyVersion, t, id) }
    val errors = results.collect { case Left(e) => e }
    (keys.toVector, errors.toVector)

  /** Every blocking key of one researcher mention. */
  def researcher(input: ResearcherBlockingInput, policy: BlockingPolicy): BlockingKeySet =
    val own = Names.nameKey(input.rawName)
    val primary = own.map(BlockingKey(policy.policyVersion, BlockingKeyType.RESEARCHER_NAME, _))
    val refinements = Map(
      BlockingKeyType.RESEARCHER_COAUTHOR ->
        coauthorSegments(own, input.coauthorRawNames, policy.maxCoauthorSegments),
      BlockingKeyType.RESEARCHER_AFFILIATION ->
        present(input.affiliationRaw).flatMap(affiliationSegment).toVector
    )
    val (keys, errors) = exact(
      policy,
      Seq(
        (BlockingKeyType.RESEARCHER_ORCID, input.orcid, Identifiers.orcid),
        (BlockingKeyType.RESEARCHER_OPENALEX, input.openAlexAuthorId, Identifiers.openAlexAuthor)
      )
    )
    BlockingKeySet(primary, refinements, keys.distinct.sortBy(_.render), errors)

  /** Every blocking key of one work record. */
  def work(input: WorkBlockingInput, policy: BlockingPolicy): BlockingKeySet =
    val primary = titleYearValue(input.title, input.year, policy.titlePrefixTokens)
      .map(BlockingKey(policy.policyVersion, BlockingKeyType.WORK_TITLE_YEAR, _))
    val refinements = Map(
      BlockingKeyType.WORK_FULL_TITLE -> fullTitleSegment(input.title).toVector,
      BlockingKeyType.WORK_VENUE -> present(input.venue).flatMap(venueSegment).toVector
    )
    val (keys, errors) = exact(
      policy,
      Seq(
        (BlockingKeyType.WORK_DOI, input.doi, Identifiers.doi),
        (BlockingKeyType.WORK_ARXIV, input.arxivId, Identifiers.arxiv),
        (BlockingKeyType.WORK_OPENALEX, input.openAlexId, Identifiers.openAlexWork)
      )
    )
    val fromArxivDoi = keys
      .filter(_.keyType == BlockingKeyType.WORK_DOI)
      .flatMap(k => Identifiers.arxivFromDoi(k.value))
      .map(BlockingKey(policy.policyVersion, BlockingKeyType.WORK_ARXIV, _))
    BlockingKeySet(primary, refinements, (keys ++ fromArxivDoi).distinct.sortBy(_.render), errors)
