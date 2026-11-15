package scholarchain.entityresolution.blocking

import scholarchain.core.ids.CanonicalPair
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*

/** A block of at most `maxBlockSize` members, sorted by member ID. */
final case class Block[A](key: BlockingKey, members: Vector[A])

/** Why a block was not emitted. */
enum OversizeReason:
  /** Still larger than `maxBlockSize` after every fallback key in the policy order was applied. */
  case FALLBACKS_EXHAUSTED

  /** Larger than `maxSplitInputSize`; not split at all. */
  case TOO_LARGE_TO_SPLIT

/** An oversize marker emitted instead of a giant group. Its members get no candidate pairs from
  * this block; the caller records the marker and increments its counters.
  *
  * @param appliedFallbacks
  *   refinement types already applied to reach this key, in order.
  */
final case class OversizeBlock(
    key: BlockingKey,
    memberCount: Int,
    reason: OversizeReason,
    appliedFallbacks: Vector[BlockingKeyType]
)

/** Counters for one planned primary block. Member slots count a member once per block it appears in
  * (a member can appear in several coauthor sub-blocks).
  */
final case class BlockCounters(
    inputMembers: Int,
    blocksEmitted: Int,
    memberSlotsEmitted: Int,
    oversizeBlocks: Int,
    oversizeMemberSlots: Int,
    splits: Int
)

/** One unordered candidate pair, `idA < idB` (core `CanonicalPair` order), with the smallest
  * rendered key of the blocks in which the two members met.
  */
final case class CandidatePair(idA: String, idB: String, blockingKey: BlockingKey)

/** The deterministic result of planning one primary or exact-ID block. */
final case class BlockPlan[A](
    blocks: Vector[Block[A]],
    oversize: Vector[OversizeBlock],
    counters: BlockCounters
)

/** Bounded-block policy (entity-resolution policy formula version 1).
  *
  * For one block (all records that share one key):
  *   1. Members are sorted by member ID; duplicate member IDs are an error. The output therefore
  *      does not depend on input order (Hadoop reducer value order is arbitrary).
  *   1. If the block has more than `maxSplitInputSize` members, it becomes one oversize marker with
  *      reason `TOO_LARGE_TO_SPLIT`.
  *   1. If it has at most `maxBlockSize` members, it is emitted as one block.
  *   1. Otherwise it is split by the next refinement type in the policy fallback order for the
  *      key's type: each member goes to one child block per segment it has of that type, or to the
  *      residual child `<code>=-` when it has none. Each child is handled again from step 3 with
  *      the remaining fallback types.
  *   1. A block still oversize when no fallback type remains becomes an oversize marker with reason
  *      `FALLBACKS_EXHAUSTED`. Exact-ID keys have no fallbacks, so an oversize exact-ID block
  *      always becomes a marker.
  *
  * Blocks and markers are returned sorted by rendered key.
  */
object BlockSplitter:

  /** True when a block of `count` members must not be buffered for splitting. A caller streaming a
    * reducer's values can stop buffering once this becomes true and call [[tooLargeMarker]].
    */
  def tooLargeToSplit(count: Int, policy: BlockingPolicy): Boolean =
    count > policy.maxSplitInputSize

  /** Marker for a block that was not buffered because it exceeded `maxSplitInputSize`. */
  def tooLargeMarker(key: BlockingKey, count: Int): OversizeBlock =
    OversizeBlock(key, count, OversizeReason.TOO_LARGE_TO_SPLIT, Vector.empty)

  def plan[A](
      key: BlockingKey,
      members: Seq[A],
      policy: BlockingPolicy
  )(
      memberId: A => String,
      refinements: A => Map[BlockingKeyType, Vector[String]]
  ): Either[ValidationError, BlockPlan[A]] =
    val sorted = members.toVector.sortBy(memberId)
    val duplicate = sorted.map(memberId).sliding(2).collectFirst {
      case Vector(a, b) if a == b => a
    }
    duplicate match
      case Some(id) => Left(InvalidField("members", s"duplicate member id '$id' in block"))
      case None     =>
        if key.policyVersion != policy.policyVersion then
          Left(
            InvalidField(
              "key.policyVersion",
              s"'${key.policyVersion}' differs from policy '${policy.policyVersion}'"
            )
          )
        else Right(planSorted(key, sorted, policy, memberId, refinements))

  private def planSorted[A](
      key: BlockingKey,
      sorted: Vector[A],
      policy: BlockingPolicy,
      memberId: A => String,
      refinements: A => Map[BlockingKeyType, Vector[String]]
  ): BlockPlan[A] =
    val blocks = Vector.newBuilder[Block[A]]
    val oversize = Vector.newBuilder[OversizeBlock]
    var splits = 0

    def resolve(
        k: BlockingKey,
        ms: Vector[A],
        remaining: Vector[BlockingKeyType],
        applied: Vector[BlockingKeyType]
    ): Unit =
      if ms.size <= policy.maxBlockSize then blocks += Block(k, ms)
      else if remaining.isEmpty then
        oversize += OversizeBlock(k, ms.size, OversizeReason.FALLBACKS_EXHAUSTED, applied)
      else
        val t = remaining.head
        splits += 1
        val residual = s"${t.code}=-"
        val assigned: Vector[(String, A)] = ms.flatMap { m =>
          val segs = refinements(m).getOrElse(t, Vector.empty).distinct
          if segs.isEmpty then Vector(residual -> m) else segs.map(_ -> m)
        }
        // groupBy loses order; rebuild each group in member-ID order (ms is already sorted).
        val groups = assigned.groupBy(_._1).view.mapValues(_.map(_._2)).toVector.sortBy(_._1)
        groups.foreach { (segment, group) =>
          val child = BlockingKey(k.policyVersion, t, s"${k.value}|$segment")
          resolve(child, group.sortBy(memberId), remaining.tail, applied :+ t)
        }

    if tooLargeToSplit(sorted.size, policy) then oversize += tooLargeMarker(key, sorted.size)
    else resolve(key, sorted, policy.fallbacksFor(key.keyType), Vector.empty)

    val bs = blocks.result().sortBy(_.key.render)
    val os = oversize.result().sortBy(_.key.render)
    BlockPlan(
      bs,
      os,
      BlockCounters(
        inputMembers = sorted.size,
        blocksEmitted = bs.size,
        memberSlotsEmitted = bs.map(_.members.size).sum,
        oversizeBlocks = os.size,
        oversizeMemberSlots = os.map(_.memberCount).sum,
        splits = splits
      )
    )

  /** Distinct candidate pairs over every block of a plan, in `(idA, idB)` order. A pair that meets
    * in several blocks is emitted once, with the smallest rendered key. Pairs of two members with
    * the same ID are never formed.
    */
  def candidatePairs[A](plan: BlockPlan[A])(memberId: A => String): Vector[CandidatePair] =
    val best = scala.collection.mutable.HashMap.empty[(String, String), BlockingKey]
    plan.blocks.foreach { b =>
      val ids = b.members.map(memberId)
      for
        i <- ids.indices
        j <- (i + 1) until ids.size
      do
        CanonicalPair.of(ids(i), ids(j)).foreach { pair =>
          best.get(pair) match
            case Some(k) if k.render <= b.key.render => ()
            case _                                   => best.update(pair, b.key)
        }
    }
    best.toVector
      .map { case ((a, c), k) => CandidatePair(a, c, k) }
      .sortBy(p => (p.idA, p.idB))
