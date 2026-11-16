package scholarchain.entityresolutionllm.runner

import scala.collection.mutable

import scholarchain.core.ids.StableHash
import scholarchain.core.model.{MatchEntityKind, MatchPath}
import scholarchain.entityresolution.scoring.{PairDecision, ScoringPolicy}

/** Score bands of the review-queue stratification, relative to the configured thresholds.
  *
  * With `m` = [[ReviewSampling.Margin]], `r` the reject threshold, `b` the LLM band minimum, and
  * `a` the accept threshold, a score `s` falls in the first band whose condition holds:
  *   - B1_FAR_BELOW_REJECT: `s < r - m`
  *   - B2_JUST_BELOW_REJECT: `s < r`
  *   - B3_JUST_ABOVE_REJECT: `s < r + m`
  *   - B4_UNRESOLVED_BELOW_LLM_BAND: `s < b`
  *   - B5_LLM_BAND: `s < a - m`
  *   - B6_JUST_BELOW_ACCEPT: `s < a` (the name-only and title-only cap lands here)
  *   - B7_JUST_ABOVE_ACCEPT: `s < a + m`
  *   - B8_FAR_ABOVE_ACCEPT: otherwise.
  *
  * Bands next to a threshold have weight 3, the LLM band weight 2, the rest weight 1.
  */
enum ScoreBand(val weight: Int):
  case B1_FAR_BELOW_REJECT extends ScoreBand(1)
  case B2_JUST_BELOW_REJECT extends ScoreBand(3)
  case B3_JUST_ABOVE_REJECT extends ScoreBand(3)
  case B4_UNRESOLVED_BELOW_LLM_BAND extends ScoreBand(1)
  case B5_LLM_BAND extends ScoreBand(2)
  case B6_JUST_BELOW_ACCEPT extends ScoreBand(3)
  case B7_JUST_ABOVE_ACCEPT extends ScoreBand(3)
  case B8_FAR_ABOVE_ACCEPT extends ScoreBand(1)

/** One review-queue stratum: entity kind, match path, and (PROBABILISTIC and LLM_ADJUDICATED) the
  * score band or (other paths, which compute no score) the outcome.
  */
final case class Stratum(kind: MatchEntityKind, path: MatchPath, cell: String, weight: Int):
  def name: String = s"$kind|$path|$cell"

/** A sampled pair with its stratum and seeded priority. */
final case class Sampled[A](priority: Long, pairId: String, stratum: Stratum, item: A)

/** Stratified sampling for the human review queue. Deterministic: a pair's priority is a seeded
  * hash of its candidate-pair ID, so the sample does not depend on input order.
  *
  * Within each stratum the pairs with the smallest priorities form a uniform random sample without
  * replacement (bottom-k sampling); the first `n` of them are a uniform sample of size `n`.
  */
object ReviewSampling:

  val Margin = 0.05

  /** Every nonempty stratum gets at least this many rows (or all of its pairs). */
  val MinPerStratum = 3

  def band(policy: ScoringPolicy, s: Double): ScoreBand =
    val r = policy.rejectThreshold
    val a = policy.acceptThreshold
    if s < r - Margin then ScoreBand.B1_FAR_BELOW_REJECT
    else if s < r then ScoreBand.B2_JUST_BELOW_REJECT
    else if s < r + Margin then ScoreBand.B3_JUST_ABOVE_REJECT
    else if s < policy.llmBandMin then ScoreBand.B4_UNRESOLVED_BELOW_LLM_BAND
    else if s < a - Margin then ScoreBand.B5_LLM_BAND
    else if s < a then ScoreBand.B6_JUST_BELOW_ACCEPT
    else if s < a + Margin then ScoreBand.B7_JUST_ABOVE_ACCEPT
    else ScoreBand.B8_FAR_ABOVE_ACCEPT

  def stratum(policy: ScoringPolicy, d: PairDecision): Stratum =
    d.score match
      case Some(s) =>
        val b = band(policy, s)
        Stratum(d.entityKind, d.path, b.toString, b.weight)
      case None => Stratum(d.entityKind, d.path, s"OUTCOME_${d.outcome}", 1)

  /** The seeded priority of a pair: the first 60 bits (15 hex digits) of a framed SHA-256, so every
    * priority is a non-negative Long.
    */
  def priority(seed: Long, pairId: String): Long =
    java.lang.Long.parseUnsignedLong(
      StableHash.hash("scholarchain:er-review-queue", Seq(seed.toString, pairId)).take(15),
      16
    )

  /** The display order of the queue rows (independent of strata). */
  def displayKey(seed: Long, pairId: String): String =
    StableHash.hash("scholarchain:er-review-queue-order", Seq(seed.toString, pairId))

  /** Allocates `budget` rows over strata of the given sizes and weights: every nonempty stratum
    * first gets `min(size, MinPerStratum)`; the rest is spread in proportion to weight (water
    * filling, never above a stratum's size), with largest remainders rounded up (ties by stratum
    * name). The total is `min(budget, sum of sizes)`.
    */
  def allocate(strata: Map[Stratum, Long], budget: Int): Map[Stratum, Int] =
    val nonEmpty = strata.filter(_._2 > 0).toVector.sortBy(_._1.name)
    val total = nonEmpty.map(_._2).sum
    if total <= budget then nonEmpty.map((s, n) => s -> n.toInt).toMap
    else
      val base =
        mutable.Map.from(nonEmpty.map((s, n) => s -> math.min(n, MinPerStratum.toLong).toInt))
      var left = budget - base.values.sum
      if left < 0 then
        // More strata than budget: one row each, in name order, until the budget is used.
        nonEmpty.map(_._1).zipWithIndex.map((s, i) => s -> (if i < budget then 1 else 0)).toMap
      else
        val cap = nonEmpty.map((s, n) => s -> (n - base(s)).toDouble).toMap
        def filled(u: Double) = nonEmpty.map((s, _) => math.min(cap(s), s.weight * u)).sum
        var lo = 0.0
        var hi = budget.toDouble
        var i = 0
        while i < 100 do
          val mid = (lo + hi) / 2
          if filled(mid) <= left then lo = mid else hi = mid
          i += 1
        val exact = nonEmpty.map((s, _) => s -> math.min(cap(s), s.weight * lo)).toMap
        val floors = exact.map((s, v) => s -> math.floor(v).toInt)
        left -= floors.values.sum
        val byRemainder = exact.toVector
          .filter((s, v) => floors(s) < cap(s))
          .sortBy((s, v) => (-(v - math.floor(v)), s.name))
        val extra = byRemainder.take(math.max(0, left)).map(_._1).toSet
        nonEmpty.map((s, _) => s -> (base(s) + floors(s) + (if extra(s) then 1 else 0))).toMap

/** Keeps, per stratum, the `capacity` pairs with the smallest priorities, and counts every pair
  * offered per stratum. Memory is bounded by `capacity` per stratum.
  */
final class StratifiedReservoir[A](seed: Long, capacity: Int):
  private val heaps = mutable.Map.empty[Stratum, mutable.PriorityQueue[Sampled[A]]]
  private val sizes = mutable.Map.empty[Stratum, Long]
  private given Ordering[Sampled[A]] = Ordering.by((x: Sampled[A]) => (x.priority, x.pairId))

  def offer(stratum: Stratum, pairId: String, item: => A): Unit =
    sizes(stratum) = sizes.getOrElse(stratum, 0L) + 1
    val p = ReviewSampling.priority(seed, pairId)
    val h = heaps.getOrElseUpdate(stratum, mutable.PriorityQueue.empty[Sampled[A]])
    if h.size < capacity then h.enqueue(Sampled(p, pairId, stratum, item))
    else
      val top = h.head
      if p < top.priority || (p == top.priority && pairId < top.pairId) then
        h.dequeue()
        h.enqueue(Sampled(p, pairId, stratum, item))

  def populations: Map[Stratum, Long] = sizes.toMap

  /** The `n` smallest-priority pairs of a stratum, in priority order. */
  def take(stratum: Stratum, n: Int): Vector[Sampled[A]] =
    heaps.get(stratum).fold(Vector.empty)(_.toVector.sorted.take(n))
