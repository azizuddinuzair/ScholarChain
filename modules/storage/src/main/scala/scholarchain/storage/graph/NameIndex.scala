package scholarchain.storage.graph

import scala.util.Try

import scholarchain.core.ids.NameKey
import scholarchain.core.model.{MatchOutcome, MergeStatus}
import scholarchain.core.runtime.{
  CoauthorSummary,
  MatchBasis,
  ResolutionCandidate,
  ResolutionResult
}

/** What the name index found for one query name. Candidates are ordered by researcher ID and carry
  * the resolution-result-v1 candidate fields. Resolution status and reason codes are decided by the
  * caller (the runtime resolver) from this lookup; the index never picks a candidate.
  *
  * @param nameKey
  *   `NameKey.normalize(queryName)` (empty when the name has no letter or digit: no candidate).
  * @param homonymSuffix
  *   the DBLP homonym number the query ended with (for example `0001`), when it did.
  * @param candidateLimitReached
  *   true when T2 returned its full limit: more candidates may exist.
  */
final case class NameLookup(
    queryName: String,
    nameKey: String,
    homonymSuffix: Option[String],
    candidates: Vector[ResolutionCandidate],
    candidateLimitReached: Boolean
)

/** Researcher name index with T2 semantics over every Researcher node, through any [[GraphStore]]
  * (the local backend answers T2 from its in-memory name-key index; Neptune from `nameKeys`).
  *
  * Rules:
  *   - The query name is normalized with the core `NameKey.normalize` (name-key-v1), which also
  *     drops a trailing DBLP homonym number, and matched exactly against one element of the
  *     `;`-joined `nameKeys` String (T2, exact delimited match). No fuzzy match and no vector
  *     search.
  *   - DBLP homonym numbers are honoured: when the query ends with a four-digit number (`Wei Wang
  *     0003`), only researchers whose DBLP person names include a name with that same number and
  *     the same name key are candidates (match basis HOMONYM_SUFFIX); when none does, there is no
  *     candidate (never a silent fall-back to the other homonyms).
  *   - Every candidate is returned with its merge and identity status, ORCID (from `externalIds` or
  *     an `orcid:` ID), first institution by ID (T9), top coauthors in the all-years window (T4),
  *     and all-years publication count (T3).
  *
  * @param candidateLimit
  *   T2 limit, at most [[ResolutionResult.MaxCandidates]] and the template limit.
  * @param topCoauthorLimit
  *   T4 limit per candidate, at most [[ResolutionResult.MaxTopCoauthors]].
  */
final class NameIndex(
    graph: GraphStore,
    allYearsWindowId: String,
    candidateLimit: Int,
    topCoauthorLimit: Int
):
  require(candidateLimit >= 1 && candidateLimit <= ResolutionResult.MaxCandidates)
  require(topCoauthorLimit >= 1 && topCoauthorLimit <= ResolutionResult.MaxTopCoauthors)

  import NameIndex.*

  def lookup(queryName: String): Either[String, NameLookup] =
    val key = NameKey.normalize(queryName)
    val suffix = homonymSuffix(queryName).filter(_ => key.nonEmpty)
    if key.isEmpty then Right(NameLookup(String.valueOf(queryName), key, None, Vector.empty, false))
    else
      for
        nodes <- graph.researchersByNameKey(key, candidateLimit)
        kept = suffix.fold(nodes)(s => nodes.filter(n => carriesSuffix(n, key, s)))
        basis = if suffix.isDefined then MatchBasis.HOMONYM_SUFFIX else MatchBasis.EXACT_NAME_KEY
        candidates <- kept.foldLeft[Either[String, Vector[ResolutionCandidate]]](
          Right(Vector.empty)
        )((acc, n) => acc.flatMap(cs => candidate(n, basis).map(cs :+ _)))
      yield NameLookup(queryName, key, suffix, candidates, nodes.size >= candidateLimit)

  private def candidate(n: GraphNode, basis: MatchBasis): Either[String, ResolutionCandidate] =
    for
      merge <- n
        .str("mergeStatus")
        .flatMap(s => Try(MergeStatus.valueOf(s)).toOption)
        .toRight(s"${n.id}: mergeStatus missing or unknown")
      identity <- n
        .str("identityStatus")
        .flatMap(s => Try(MatchOutcome.valueOf(s)).toOption)
        .toRight(s"${n.id}: identityStatus missing or unknown")
      coauthors <- graph.coauthors(n.id, allYearsWindowId, topCoauthorLimit)
      metrics <- graph.metrics(n.id, allYearsWindowId)
      institutions <- graph.institutions(n.id, 1)
    yield ResolutionCandidate(
      n.id,
      n.str("displayName").filter(_.trim.nonEmpty).getOrElse(n.id),
      merge,
      identity,
      orcidOf(n),
      institutions.headOption.flatMap(_.institution.str("name")).filter(_.trim.nonEmpty),
      coauthors.flatMap(h =>
        h.edge
          .long("jointPublicationCount")
          .filter(_ >= 1)
          .map(c =>
            CoauthorSummary(
              h.coauthor.id,
              h.coauthor.str("displayName").filter(_.trim.nonEmpty).getOrElse(h.coauthor.id),
              c
            )
          )
      ),
      metrics.flatMap(_.long("publicationCount")),
      basis
    )

object NameIndex:
  private val HomonymForm = "^(.*\\S)\\s+([0-9]{4})$".r
  private val BareOrcid = "\\d{4}-\\d{4}-\\d{4}-\\d{3}[\\dX]".r

  /** The DBLP homonym number a name ends with (`Wei Wang 0003` -> `0003`). */
  def homonymSuffix(name: String): Option[String] =
    Option(name).map(_.trim) match
      case Some(HomonymForm(base, n)) if NameKey.normalize(base).nonEmpty => Some(n)
      case _                                                              => None

  /** True when one of the node's DBLP person names ends with the same homonym number and has the
    * same name key.
    */
  def carriesSuffix(n: GraphNode, key: String, suffix: String): Boolean =
    dblpNames(n).exists(name =>
      homonymSuffix(name).contains(suffix) && NameKey.normalize(name) == key
    )

  /** `dblpPersonNames` (a JSON array of strings); empty when absent or malformed. */
  def dblpNames(n: GraphNode): Vector[String] =
    n.str("dblpPersonNames")
      .flatMap(s => Try(ujson.read(s).arr.toVector.map(_.str)).toOption)
      .getOrElse(Vector.empty)

  /** Bare ORCID iD from `externalIds` (`{"idType":"ORCID","value":...}`) or an `orcid:` ID. */
  def orcidOf(n: GraphNode): Option[String] =
    val fromIds = n
      .str("externalIds")
      .flatMap(s => Try(ujson.read(s).arr.toVector).toOption)
      .getOrElse(Vector.empty)
      .flatMap(v =>
        Try((v("idType").str, v("value").str)).toOption.collect { case ("ORCID", x) => x }
      )
    (fromIds :+ n.id.stripPrefix("orcid:")).find(BareOrcid.matches)
