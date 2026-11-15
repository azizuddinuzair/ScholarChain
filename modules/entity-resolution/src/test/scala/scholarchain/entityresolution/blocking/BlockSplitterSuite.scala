package scholarchain.entityresolution.blocking

import scholarchain.entityresolution.Fixtures.*

/** The bounded-block policy on synthetic common-name blocks (`Wei Wang`). */
class BlockSplitterSuite extends munit.FunSuite:
  import BlockingKeyType.*

  /** A synthetic DBLP-like mention: one `Wei Wang` author position. */
  final case class Mention(id: String, input: ResearcherBlockingInput)

  private def mention(i: Int, coauthors: Seq[String], aff: Option[String] = None) =
    Mention(f"m$i%03d", ResearcherBlockingInput("Wei Wang", coauthors, aff, None, None))

  private def plan(members: Seq[Mention], p: BlockingPolicy) =
    val keys = members.map(m => m.id -> BlockingKeys.researcher(m.input, p)).toMap
    val primary = keys(members.head.id).primary.get
    BlockSplitter
      .plan(primary, members, p)(_.id, m => keys(m.id).refinements)
      .fold(e => fail(e.message), identity)

  private val p12 = policy(maxBlockSize = 12)

  test("a block within maxBlockSize is emitted unchanged") {
    val ms = (0 until 12).map(i => mention(i, Seq("Li Zhang")))
    val result = plan(ms, p12)
    assertEquals(result.blocks.map(_.key.render), Vector("er-v1/RN/wang|w"))
    assertEquals(result.blocks.head.members.map(_.id), ms.map(_.id).toVector)
    assertEquals(result.oversize, Vector.empty)
    assertEquals(result.counters.splits, 0)
  }

  test("an oversize common-name block is split by the first fallback key") {
    val ms = (0 until 10).map(i => mention(i, Seq("Li Zhang"))) ++
      (10 until 20).map(i => mention(i, Seq("Jun Chen"))) ++
      (20 until 30).map(i => mention(i, Nil))
    val result = plan(ms, p12)
    assertEquals(
      result.blocks.map(_.key.render),
      Vector("er-v1/RC/wang|w|RC=-", "er-v1/RC/wang|w|RC=chen_j", "er-v1/RC/wang|w|RC=zhang_l")
    )
    assertEquals(result.blocks.map(_.members.size), Vector(10, 10, 10))
    assertEquals(result.blocks.map(_.key.keyType).distinct, Vector(RESEARCHER_COAUTHOR))
    assertEquals(result.oversize, Vector.empty)
    assertEquals(result.counters, BlockCounters(30, 3, 30, 0, 0, 1))
  }

  test("still oversize after every fallback: oversize marker and counter, never a giant group") {
    val ms = (0 until 10).map(i => mention(i, Seq("Li Zhang"), Some("Tsinghua University"))) ++
      (10 until 20).map(i => mention(i, Seq("Li Zhang"), Some("Peking University"))) ++
      (20 until 40).map(i => mention(i, Seq("Li Zhang")))
    val result = plan(ms, p12)
    assertEquals(
      result.blocks.map(_.key.value),
      Vector("wang|w|RC=zhang_l|RA=peking", "wang|w|RC=zhang_l|RA=tsinghua")
    )
    assertEquals(
      result.oversize,
      Vector(
        OversizeBlock(
          BlockingKey("er-v1", RESEARCHER_AFFILIATION, "wang|w|RC=zhang_l|RA=-"),
          20,
          OversizeReason.FALLBACKS_EXHAUSTED,
          Vector(RESEARCHER_COAUTHOR, RESEARCHER_AFFILIATION)
        )
      )
    )
    assertEquals(result.counters, BlockCounters(40, 2, 20, 1, 20, 2))
    assert(result.blocks.forall(_.members.size <= p12.maxBlockSize))
  }

  test("a block larger than maxSplitInputSize is not split") {
    val p = policy(maxBlockSize = 12, maxSplitInputSize = 50)
    val ms = (0 until 60).map(i => mention(i, Seq(s"Coauthor Number$i")))
    val result = plan(ms, p)
    assertEquals(result.blocks, Vector.empty)
    assertEquals(
      result.oversize,
      Vector(
        OversizeBlock(
          BlockingKey("er-v1", RESEARCHER_NAME, "wang|w"),
          60,
          OversizeReason.TOO_LARGE_TO_SPLIT,
          Vector.empty
        )
      )
    )
    assert(BlockSplitter.tooLargeToSplit(51, p))
    assert(!BlockSplitter.tooLargeToSplit(50, p))
  }

  test("an empty fallback order turns an oversize block into a marker") {
    val p = policy(maxBlockSize = 3, researcherOrder = Nil)
    val ms = (0 until 4).map(i => mention(i, Seq("Li Zhang")))
    val result = plan(ms, p)
    assertEquals(result.blocks, Vector.empty)
    assertEquals(result.oversize.map(_.reason), Vector(OversizeReason.FALLBACKS_EXHAUSTED))
  }

  test("an oversize exact-ID block is never split") {
    val key = BlockingKey("er-v1", RESEARCHER_ORCID, s"orcid:$ValidOrcid")
    val ms = (0 until 13).map(i => mention(i, Seq("Li Zhang")))
    val result = BlockSplitter
      .plan(key, ms, p12)(_.id, m => BlockingKeys.researcher(m.input, p12).refinements)
      .toOption
      .get
    assertEquals(result.blocks, Vector.empty)
    assertEquals(result.oversize.map(o => (o.key, o.memberCount)), Vector((key, 13)))
  }

  test("members with several coauthors appear in several sub-blocks; pairs are deduplicated") {
    val p = policy(maxBlockSize = 3)
    val ms = Vector(
      mention(0, Seq("Li Zhang", "Jun Chen")),
      mention(1, Seq("Li Zhang", "Jun Chen")),
      mention(2, Seq("Li Zhang")),
      mention(3, Seq("Jun Chen"))
    )
    val result = plan(ms, p)
    assertEquals(
      result.blocks.map(b => b.key.value -> b.members.map(_.id)),
      Vector(
        "wang|w|RC=chen_j" -> Vector("m000", "m001", "m003"),
        "wang|w|RC=zhang_l" -> Vector("m000", "m001", "m002")
      )
    )
    assertEquals(result.counters.memberSlotsEmitted, 6)
    val pairs = BlockSplitter.candidatePairs(result)(_.id)
    assertEquals(
      pairs.map(cp => (cp.idA, cp.idB, cp.blockingKey.value)),
      Vector(
        ("m000", "m001", "wang|w|RC=chen_j"), // met in both blocks: smallest rendered key wins
        ("m000", "m002", "wang|w|RC=zhang_l"),
        ("m000", "m003", "wang|w|RC=chen_j"),
        ("m001", "m002", "wang|w|RC=zhang_l"),
        ("m001", "m003", "wang|w|RC=chen_j")
      )
    )
  }

  test("the plan does not depend on input order") {
    val ms = (0 until 40).map(i =>
      mention(
        i,
        Seq(if i % 3 == 0 then "Li Zhang" else "Jun Chen"),
        if i % 2 == 0 then Some("Tsinghua") else None
      )
    )
    val p = policy(maxBlockSize = 7)
    val forward = plan(ms, p)
    val reversed = plan(ms.reverse, p)
    val interleaved = plan(ms.zipWithIndex.sortBy((_, i) => (i % 5, -i)).map(_._1), p)
    assertEquals(reversed, forward)
    assertEquals(interleaved, forward)
    assertEquals(
      BlockSplitter.candidatePairs(reversed)(_.id),
      BlockSplitter.candidatePairs(forward)(_.id)
    )
  }

  test("duplicate member IDs and a policy-version mismatch are errors") {
    val m = mention(0, Nil)
    val key = BlockingKey("er-v1", RESEARCHER_NAME, "wang|w")
    assert(BlockSplitter.plan(key, Seq(m, m), p12)(_.id, _ => Map.empty).isLeft)
    val other = BlockingKey("er-v2", RESEARCHER_NAME, "wang|w")
    assert(BlockSplitter.plan(other, Seq(m), p12)(_.id, _ => Map.empty).isLeft)
  }
