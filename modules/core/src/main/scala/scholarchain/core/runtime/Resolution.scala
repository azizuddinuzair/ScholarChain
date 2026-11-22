package scholarchain.core.runtime

import upickle.default.ReadWriter

import scholarchain.core.ids.{IdFormats, NameKey}
import scholarchain.core.model.{MatchOutcome, MergeStatus}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** Outcome of resolving one researcher name through the graph name index. RESOLVED: exactly one
  * candidate. AMBIGUOUS: two or more (all returned; metrics abstain for the name). NOT_FOUND: none
  * (abstain). No vector search ever resolves a name.
  */
enum ResolutionStatus derives ReadWriter:
  case RESOLVED, AMBIGUOUS, NOT_FOUND

/** Why a candidate matched. EXACT_NAME_KEY: the normalized name key (T2 semantics, `nameKeys`)
  * matched. HOMONYM_SUFFIX: the query named a DBLP homonym number (for example `0001`) and the
  * candidate's DBLP person name carries it. RESEARCHER_ID: a structured request gave the ID.
  */
enum MatchBasis derives ReadWriter:
  case EXACT_NAME_KEY, HOMONYM_SUFFIX, RESEARCHER_ID

/** Reason codes attached to a resolution. */
enum ResolutionReason derives ReadWriter:
  /** Exactly one candidate matched. */
  case UNIQUE_MATCH

  /** Two or more candidates matched; disambiguation fields are attached. */
  case MULTIPLE_CANDIDATES

  /** No researcher node carries the name key. */
  case NO_CANDIDATE

  /** The name normalized to an empty key, or failed the name form. */
  case INVALID_NAME

  /** At least one candidate's identity is not ACCEPTED (identityStatus) or not MERGED/UNMERGED
    * (mergeStatus): identity uncertainty must surface in the answer.
    */
  case IDENTITY_UNCERTAIN

  /** The candidate list reached the template result limit; more candidates may exist. */
  case CANDIDATE_LIMIT_REACHED

/** One coauthor shown to disambiguate a candidate (from the T4 template). */
@upickle.implicits.allowUnknownKeys(false)
final case class CoauthorSummary(
    researcherId: String,
    displayName: String,
    jointPublicationCount: Long
) derives ReadWriter

/** One researcher a name may refer to, with the fields a user needs to choose.
  *
  * @param orcid
  *   bare ORCID iD (`0000-0000-0000-0000` form) when the researcher has one.
  * @param institution
  *   institution display name, when the graph holds one (coverage is one researcher in Phase 6).
  * @param publicationCount
  *   P_r in the all-years window, when the metrics node exists.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ResolutionCandidate(
    researcherId: String,
    displayName: String,
    mergeStatus: MergeStatus,
    identityStatus: MatchOutcome,
    orcid: Option[String],
    institution: Option[String],
    topCoauthors: Vector[CoauthorSummary],
    publicationCount: Option[Long],
    matchBasis: MatchBasis
) derives ReadWriter:
  /** True when the candidate's identity is settled: ACCEPTED, and UNMERGED or MERGED. */
  def identityCertain: Boolean =
    identityStatus == MatchOutcome.ACCEPTED &&
      (mergeStatus == MergeStatus.UNMERGED || mergeStatus == MergeStatus.MERGED)

/** The resolution of one name (resolution-result-v1). A runtime record without provenance: the
  * graph run ID and the evidence built from it carry the source link.
  *
  * @param queryName
  *   the name as given (the plan's `researcherNames` entry).
  * @param nameKey
  *   `NameKey.normalize(queryName)`; must equal it.
  * @param candidates
  *   ordered by researcher ID; exactly one when RESOLVED, two or more when AMBIGUOUS, none when
  *   NOT_FOUND.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class ResolutionResult(
    schemaVersion: String,
    queryName: String,
    nameKey: String,
    status: ResolutionStatus,
    candidates: Vector[ResolutionCandidate],
    reasonCodes: Vector[ResolutionReason],
    graphRunId: String
) derives ReadWriter:
  /** The single researcher ID when RESOLVED. */
  def resolvedId: Option[String] =
    Option.when(status == ResolutionStatus.RESOLVED)(candidates.head.researcherId)

object ResolutionResult:
  given WireContract[ResolutionResult] =
    WireContract("ResolutionResult", SchemaVersions.ResolutionResult, false, validate)

  /** Bound of the candidate list (the template result limit). */
  val MaxCandidates: Int = 100

  /** Bound of `topCoauthors` per candidate. */
  val MaxTopCoauthors: Int = 10

  private val BareOrcid = raw"\d{4}-\d{4}-\d{4}-\d{3}[\dX]".r

  def validate(r: ResolutionResult): Vector[ValidationError] =
    val c = Checks("ResolutionResult")
    c.schema(r.schemaVersion, SchemaVersions.ResolutionResult)
    c.nonBlank("queryName", r.queryName)
    if r.queryName != null && r.nameKey != null then
      c.require(
        r.nameKey == NameKey.normalize(r.queryName),
        "nameKey",
        "must equal NameKey.normalize(queryName)"
      )
    c.matches("graphRunId", r.graphRunId, "run ID", IdFormats.RunIdForm)
    if r.status == null then c.add(BlankField("status"))
    if r.candidates == null || r.reasonCodes == null then
      c.add(BlankField("candidates/reasonCodes"))
      return c.result
    c.require(r.reasonCodes.nonEmpty, "reasonCodes", "must list at least one reason")
    c.require(r.reasonCodes.distinct.size == r.reasonCodes.size, "reasonCodes", "must be distinct")
    c.require(r.candidates.size <= MaxCandidates, "candidates", s"at most $MaxCandidates")
    r.candidates.zipWithIndex.foreach { (cand, i) =>
      val f = s"candidates[$i]"
      if cand == null then c.add(BlankField(f))
      else
        c.researcherId(s"$f.researcherId", cand.researcherId)
        c.nonBlank(s"$f.displayName", cand.displayName)
        if cand.mergeStatus == null then c.add(BlankField(s"$f.mergeStatus"))
        if cand.identityStatus == null then c.add(BlankField(s"$f.identityStatus"))
        if cand.matchBasis == null then c.add(BlankField(s"$f.matchBasis"))
        if cand.orcid == null || cand.institution == null || cand.publicationCount == null then
          c.add(BlankField(s"$f: optional field written as JVM null"))
        else
          cand.orcid.foreach(o =>
            c.matches(s"$f.orcid", o, "bare ORCID iD (0000-0000-0000-000X)", BareOrcid)
          )
          c.nonBlankOpt(s"$f.institution", cand.institution)
          cand.publicationCount.foreach(n =>
            c.require(n >= 0, s"$f.publicationCount", "must be >= 0")
          )
        if cand.topCoauthors == null then c.add(BlankField(s"$f.topCoauthors"))
        else
          c.require(
            cand.topCoauthors.size <= MaxTopCoauthors,
            s"$f.topCoauthors",
            s"at most $MaxTopCoauthors"
          )
          cand.topCoauthors.zipWithIndex.foreach { (co, j) =>
            c.researcherId(s"$f.topCoauthors[$j].researcherId", co.researcherId)
            c.nonBlank(s"$f.topCoauthors[$j].displayName", co.displayName)
            c.require(co.jointPublicationCount >= 1, s"$f.topCoauthors[$j]", "count must be >= 1")
          }
    }
    val present = r.candidates.filter(_ != null)
    val ids = present.map(_.researcherId)
    c.require(ids.distinct.size == ids.size, "candidates", "researcher IDs must be distinct")
    c.require(ids == ids.sorted, "candidates", "must be ordered by researcher ID")
    if r.status != null then
      r.status match
        case ResolutionStatus.RESOLVED =>
          c.require(r.candidates.size == 1, "candidates", "RESOLVED needs exactly one candidate")
          c.require(
            r.reasonCodes.contains(ResolutionReason.UNIQUE_MATCH),
            "reasonCodes",
            "RESOLVED carries UNIQUE_MATCH"
          )
        case ResolutionStatus.AMBIGUOUS =>
          c.require(r.candidates.size >= 2, "candidates", "AMBIGUOUS needs two or more candidates")
          c.require(
            r.reasonCodes.contains(ResolutionReason.MULTIPLE_CANDIDATES),
            "reasonCodes",
            "AMBIGUOUS carries MULTIPLE_CANDIDATES"
          )
        case ResolutionStatus.NOT_FOUND =>
          c.require(r.candidates.isEmpty, "candidates", "NOT_FOUND has no candidate")
          c.require(
            r.reasonCodes.exists(x =>
              x == ResolutionReason.NO_CANDIDATE || x == ResolutionReason.INVALID_NAME
            ),
            "reasonCodes",
            "NOT_FOUND carries NO_CANDIDATE or INVALID_NAME"
          )
    // Identity uncertainty must surface: a candidate that is not certain forces the reason code.
    if present.forall(x => x.identityStatus != null && x.mergeStatus != null) &&
      present.exists(!_.identityCertain)
    then
      c.require(
        r.reasonCodes.contains(ResolutionReason.IDENTITY_UNCERTAIN),
        "reasonCodes",
        "a candidate with uncertain identity requires IDENTITY_UNCERTAIN"
      )
    c.result
