package scholarchain.tests.adversarial

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.entityresolution.blocking.*
import scholarchain.entityresolution.names.Names
import scholarchain.hadoop.common.{Counters, OutputNames}

/** Common-name blocks above `maxBlockSize` (Phase 4 step 4): the bounded-block oversize policy
  * (`BlockSplitter`, `entity-resolution-engineer`) as applied by J05 and J06 (`hadoop-engineer`). A
  * common name whose fallbacks cannot split it becomes a FALLBACKS_EXHAUSTED marker; a group above
  * `maxSplitInputSize` becomes a TOO_LARGE_TO_SPLIT marker; neither yields any pair.
  */
class CommonNameOversizeSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  /** Six spellings of one common name: homonym number, comma order, case, diacritics, initial. */
  private val zhang = Vector(
    "Wei Zhang",
    "Wei Zhang 0001",
    "Zhang, Wei",
    "WEI ZHANG",
    s"W${cps(0xe9)}i Zh${cps(0x101)}ng",
    "W. Zhang"
  )

  private def policy(maxBlock: Int, maxSplit: Int): BlockingPolicy =
    settings(maxBlockSize = maxBlock, maxSplitInputSize = maxSplit).blockingPolicy.toOption.get

  test("every spelling of the common name has the same researcher name key") {
    assertEquals(zhang.map(Names.nameKey).distinct, Vector(Some("zhang|w")))
  }

  test("BlockSplitter: an unsplittable common-name block becomes one FALLBACKS_EXHAUSTED marker") {
    val p = policy(4, 20)
    val key = BlockingKey("er-v1", BlockingKeyType.RESEARCHER_NAME, "zhang|w")
    val members = (1 to 7).map(i => s"m$i").toVector
    val plan = BlockSplitter.plan(key, members, p)(identity, _ => Map.empty).toOption.get
    assertEquals(plan.blocks, Vector.empty)
    assertEquals(plan.oversize.size, 1)
    val o = plan.oversize.head
    assertEquals(o.memberCount, 7)
    assertEquals(o.reason, OversizeReason.FALLBACKS_EXHAUSTED)
    assertEquals(
      o.appliedFallbacks,
      Vector(BlockingKeyType.RESEARCHER_COAUTHOR, BlockingKeyType.RESEARCHER_AFFILIATION)
    )
    assertEquals(BlockSplitter.candidatePairs(plan)(identity), Vector.empty)
    // Above maxSplitInputSize the block is not split at all.
    val big = BlockSplitter.plan(key, (1 to 21).map(i => f"m$i%02d"), p)(identity, _ => Map.empty)
    assertEquals(
      big.toOption.get.oversize.map(x => (x.reason, x.memberCount, x.appliedFallbacks)),
      Vector((OversizeReason.TOO_LARGE_TO_SPLIT, 21, Vector.empty))
    )
  }

  test("BlockSplitter: a splittable common-name block never emits a block above maxBlockSize") {
    val p = policy(4, 1000)
    val key = BlockingKey("er-v1", BlockingKeyType.RESEARCHER_NAME, "zhang|w")
    // 40 members over 10 coauthor segments: every child holds at most 4 members.
    val members = (0 until 40).map(i => f"m$i%02d").toVector
    def refs(m: String) =
      Map(BlockingKeyType.RESEARCHER_COAUTHOR -> Vector(s"RC=co${m.drop(1).toInt % 10}_x"))
    val plan = BlockSplitter.plan(key, members, p)(identity, refs).toOption.get
    assert(plan.blocks.nonEmpty)
    assert(plan.blocks.forall(_.members.size <= 4), plan.blocks.map(_.members.size).toString)
    assertEquals(plan.oversize, Vector.empty)
    assertEquals(plan.blocks.map(_.members.size).sum, 40)
  }

  private def zhangFile(root: java.nio.file.Path) =
    write(
      root.resolve("common.xml"),
      dblpDoc(
        "UTF-8",
        zhang.zipWithIndex.map { (name, i) =>
          article(s"journals/cn/Z$i", s"Distinct topic number $i", Seq(name), Some(s"${2010 + i}"))
        } ++ Seq(
          article("journals/cn/LiNa1", "Graph mining one", Seq("Li Na"), Some("2001")),
          article("journals/cn/LiNa2", "Stream processing two", Seq("Li Na 0002"), Some("2002"))
        )
      )
    )

  private def oversizeMarkers(r: Ran) =
    lines(r.c, new HPath(r.dir, OutputNames.Oversize)).map(ujson.read(_))

  private val zhangMentions =
    zhang.indices.map(i => MentionId.of(SourceType.DBLP, s"journals/cn/Z$i", 0)).toSet

  test(
    "J05 and J06: a common name above maxBlockSize hits the oversize policy and yields no pairs"
  ) {
    val root = workDir("common-exhausted")
    val s = settings(maxBlockSize = 4, maxSplitInputSize = 20)
    runJ01(root, s, zhangFile(root))
    val r05 = runJ05(root, s)
    val markers = oversizeMarkers(r05)
    val z = markers.filter(_("primaryKey").str == "er-v1/RN/zhang|w")
    assertEquals(z.size, 1, markers.toString)
    assertEquals(z.head("memberCount").num.toInt, 6)
    assertEquals(z.head("reason").str, "FALLBACKS_EXHAUSTED")
    assertEquals(
      z.head("appliedFallbacks").arr.map(_.str).toVector,
      Vector("RESEARCHER_COAUTHOR", "RESEARCHER_AFFILIATION")
    )
    assertEquals(r05.result.counter(Counters.OversizeBlock), markers.size.toLong)
    // The block-group record shows the full group size, and no bounded block holds a Zhang mention.
    val groups = lines(r05.c, new HPath(r05.dir, OutputNames.Groups)).map(ujson.read(_))
    val zg = groups.filter(_("primaryKey").str == "er-v1/RN/zhang|w")
    assertEquals(zg.map(g => (g("members").num.toInt, g("blocks").num.toInt)), Vector((6, 0)))
    val blocks = lines(r05.c, new HPath(r05.dir, OutputNames.Blocks)).map(ujson.read(_))
    assert(blocks.forall(_("members").arr.size <= 4))
    assert(!blocks.exists(_("members").arr.exists(m => zhangMentions.contains(m("id").str))))

    val r06 = runJ06(root, s)
    val cands = records[MatchCandidate](r06.c, new HPath(r06.dir, OutputNames.Candidates))
    assert(
      !cands.exists(c => zhangMentions.contains(c.sourceId) || zhangMentions.contains(c.targetId)),
      "an oversize block produced candidate pairs"
    )
    // The bounded two-member block of the control name still yields its pair.
    val liNa = Set(
      MentionId.of(SourceType.DBLP, "journals/cn/LiNa1", 0),
      MentionId.of(SourceType.DBLP, "journals/cn/LiNa2", 0)
    )
    assertEquals(
      cands.filter(c => liNa.contains(c.sourceId)).map(c => Set(c.sourceId, c.targetId)),
      Vector(liNa)
    )
  }

  test("J05: a common-name group above maxSplitInputSize is a TOO_LARGE_TO_SPLIT marker") {
    val root = workDir("common-toolarge")
    val s = settings(maxBlockSize = 4, maxSplitInputSize = 5)
    runJ01(root, s, zhangFile(root))
    val r05 = runJ05(root, s)
    val z = oversizeMarkers(r05).filter(_("primaryKey").str == "er-v1/RN/zhang|w")
    assertEquals(
      z.map(m => (m("reason").str, m("memberCount").num.toInt, m("appliedFallbacks").arr.size)),
      Vector(("TOO_LARGE_TO_SPLIT", 6, 0))
    )
    assert(r05.result.counter(Counters.OversizeBlock) >= 1L)
  }
