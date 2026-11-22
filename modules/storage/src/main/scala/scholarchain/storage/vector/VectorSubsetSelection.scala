package scholarchain.storage.vector

import scala.collection.mutable

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.storage.VectorDocumentType

/** One researcher's metrics in one window, as the selection reads them (from the Phase 7
  * ResearcherMetrics load rows). `maxTeamWorkIds` are the M_r work IDs of that window.
  */
final case class MetricRow(
    researcherId: String,
    windowId: String,
    values: Map[CollaborationMetric, Double],
    maxTeamWorkIds: Vector[String]
)

/** Size of one community in one window. */
final case class CommunitySize(communityId: String, windowId: String, size: Long)

/** One selected entity and why it was selected (the first rule that selected it). */
final case class SelectedEntity(documentType: VectorDocumentType, entityId: String, reason: String)

/** Counts of one ranked list: candidates with a vector, entries taken into the list, and entries of
  * the list that were new to the selection (not already selected by an earlier rule or list).
  */
final case class ListStat(list: String, eligible: Int, listed: Int, added: Int)

/** The deterministic vector-subset selection (vector-subset-selection-v1). Pure functions; every
  * size comes from the caller (configuration).
  *
  * Rules (ties always break by ascending entity ID):
  *   - All of an index ([[allOf]]): every entity, in ascending ID order (collaboration-path-v1 and
  *     topic-institution-summary-v1).
  *   - Researchers ([[researchers]]): first the forced (known-answer) researchers in file order.
  *     Then, for each configured window (in order) and each rank metric (in order), the top-N list
  *     of researchers that have a profile vector, by metric value descending; researchers without a
  *     value for the metric are not ranked. The lists are united round-robin by rank position: rank
  *     1 of every list (lists in window-then-metric order), then rank 2, and so on, adding only
  *     researchers not yet selected, until `maxResearchers` researchers are selected.
  *   - Communities ([[communities]]): forced first, then per window the communities with a vector
  *     by size descending, united round-robin by rank position across windows, until
  *     `maxCommunities`.
  *   - Works ([[works]]): forced first; then, in the researcher selection order, each researcher's
  *     M_r works (the union over windows, ascending ID); then, in the same order, each researcher's
  *     representative works (in their stored order); only works with a vector, each once, until
  *     `budget` works are selected.
  */
object SubsetSelection:

  /** Descending value, then ascending ID. */
  private val ByValueDescThenId: Ordering[(String, Double)] =
    (a, b) =>
      val c = java.lang.Double.compare(b._2, a._2)
      if c != 0 then c else a._1.compareTo(b._1)

  /** The top `n` of `(id, value)` candidates: value descending, ties by ascending ID. */
  def topN(candidates: Iterable[(String, Double)], n: Int): Vector[(String, Double)] =
    candidates.iterator.filter(c => !c._2.isNaN).toVector.sorted(using ByValueDescThenId).take(n)

  /** Every entity of an index, ascending. */
  def allOf(documentType: VectorDocumentType, ids: Iterable[String]): Vector[SelectedEntity] =
    ids.toVector.distinct.sorted.map(SelectedEntity(documentType, _, "all-of-index"))

  private def checkForced(
      what: String,
      forced: Vector[String],
      eligible: String => Boolean,
      cap: Int
  ): Either[String, Vector[String]] =
    val f = forced.distinct
    val missing = f.filterNot(eligible)
    if missing.nonEmpty then
      Left(s"forced $what without a vector: ${missing.sorted.take(10).mkString(", ")}")
    else if f.size > cap then Left(s"${f.size} forced $what exceed the cap $cap")
    else Right(f)

  /** Round-robin union by rank position of `lists` (each `(name, ids in rank order)`), after
    * `start`, until `cap` entries. Returns the order, the reason of each added entry, and per-list
    * counts.
    */
  private def roundRobin(
      start: Vector[String],
      lists: Vector[(String, Vector[String], Int)],
      cap: Int
  ): (Vector[(String, String)], Vector[ListStat]) =
    val seen = mutable.LinkedHashSet.from(start)
    val out = Vector.newBuilder[(String, String)]
    val added = mutable.Map.from(lists.map(l => l._1 -> 0))
    val longest = if lists.isEmpty then 0 else lists.map(_._2.size).max
    var rank = 0
    while rank < longest && seen.size < cap do
      lists.foreach { (name, ids, _) =>
        if rank < ids.size && seen.size < cap && !seen.contains(ids(rank)) then
          seen += ids(rank)
          added(name) += 1
          out += ids(rank) -> s"$name:rank=${rank + 1}"
      }
      rank += 1
    (
      out.result(),
      lists.map((name, ids, eligible) => ListStat(name, eligible, ids.size, added(name)))
    )

  /** The researcher-profile selection (see the object description). */
  def researchers(
      forced: Vector[String],
      hasVector: String => Boolean,
      rows: Iterable[MetricRow],
      windowIds: Vector[String],
      metrics: Vector[CollaborationMetric],
      perList: Int,
      maxResearchers: Int
  ): Either[String, (Vector[SelectedEntity], Vector[ListStat])] =
    checkForced("researchers", forced, hasVector, maxResearchers).map { f =>
      val byWindow = rows.groupBy(_.windowId)
      val lists = for
        w <- windowIds
        m <- metrics
      yield
        val cands = byWindow
          .getOrElse(w, Nil)
          .iterator
          .filter(r => hasVector(r.researcherId))
          .flatMap(r => r.values.get(m).map(r.researcherId -> _))
          .filter(c => !c._2.isNaN)
          .toVector
        (s"top:$w:$m", topN(cands, perList).map(_._1), cands.size)
      val (added, stats) = roundRobin(f, lists, maxResearchers)
      val dt = VectorDocumentType.RESEARCHER_PROFILE
      (
        f.map(SelectedEntity(dt, _, "known-answer")) ++
          added.map((id, why) => SelectedEntity(dt, id, why)),
        ListStat("known-answer", f.size, f.size, f.size) +: stats
      )
    }

  /** The collaboration-community selection (see the object description). */
  def communities(
      forced: Vector[String],
      hasVector: String => Boolean,
      sizes: Iterable[CommunitySize],
      windowIds: Vector[String],
      maxCommunities: Int
  ): Either[String, (Vector[SelectedEntity], Vector[ListStat])] =
    checkForced("communities", forced, hasVector, maxCommunities).map { f =>
      val byWindow = sizes.groupBy(_.windowId)
      val lists = windowIds.map { w =>
        val cands = byWindow
          .getOrElse(w, Nil)
          .iterator
          .filter(c => hasVector(c.communityId))
          .map(c => c.communityId -> c.size.toDouble)
          .toVector
          .distinctBy(_._1)
        (s"largest:$w", topN(cands, maxCommunities).map(_._1), cands.size)
      }
      val (added, stats) = roundRobin(f, lists, maxCommunities)
      val dt = VectorDocumentType.COLLABORATION_COMMUNITY
      (
        f.map(SelectedEntity(dt, _, "known-answer")) ++
          added.map((id, why) => SelectedEntity(dt, id, why)),
        ListStat("known-answer", f.size, f.size, f.size) +: stats
      )
    }

  /** The paper-abstract selection (see the object description). */
  def works(
      forced: Vector[String],
      hasVector: String => Boolean,
      researcherOrder: Vector[String],
      maxTeamWorks: Map[String, Vector[String]],
      representativeWorks: Map[String, Vector[String]],
      budget: Int
  ): Either[String, (Vector[SelectedEntity], Vector[ListStat])] =
    if budget < 0 then
      Left(s"the work budget is negative ($budget); the other indexes exceed the cap")
    else
      checkForced("works", forced, hasVector, budget).map { f =>
        val seen = mutable.LinkedHashSet.from(f)
        val out = Vector.newBuilder[SelectedEntity]
        val dt = VectorDocumentType.PAPER_ABSTRACT
        f.foreach(id => out += SelectedEntity(dt, id, "known-answer"))
        def pass(name: String, worksOf: String => Vector[String]): ListStat =
          var eligible = 0
          var added = 0
          researcherOrder.foreach { r =>
            worksOf(r).foreach { w =>
              if hasVector(w) then
                eligible += 1
                if seen.size < budget && !seen.contains(w) then
                  seen += w
                  added += 1
                  out += SelectedEntity(dt, w, s"$name:$r")
            }
          }
          ListStat(name, eligible, added, added)
        val mr = pass("max-team-work", r => maxTeamWorks.getOrElse(r, Vector.empty).distinct.sorted)
        val rep = pass("representative-work", r => representativeWorks.getOrElse(r, Vector.empty))
        (out.result(), Vector(ListStat("known-answer", f.size, f.size, f.size), mr, rep))
      }
