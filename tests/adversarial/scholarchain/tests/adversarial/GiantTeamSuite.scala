package scholarchain.tests.adversarial

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.hadoop.common.{Counters, OutputNames}

/** Giant author teams (Phase 4 step 4, revised for D69 in Phase 10): J07 counts and lists teams
  * above `giantTeamThreshold`, always marked expanded; J08 expands every team into exactly
  * n*(n-1)/2 distinct coauthor pairs with no self-pair and never truncates. A team whose pair count
  * exceeds `maxPairExpansionPerWork` is chunked into row blocks of at most that many pairs
  * (counters `CHUNKED_TEAMS`, `PAIR_BLOCKS`), yields the same records as an unchunked run, and is
  * never listed as unexpanded (`hadoop-engineer`).
  */
class GiantTeamSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private val threshold = 100
  private val sizes = Vector(3, threshold, 120) // small, exactly at the threshold, above it
  private def key(n: Int) = s"journals/giant/Team$n"
  private def workId(n: Int) = s"dblp:${key(n)}"
  private def pairCount(n: Int): Long = n.toLong * (n - 1) / 2

  private def giantFile(root: java.nio.file.Path) =
    write(
      root.resolve("giant.xml"),
      dblpDoc(
        "UTF-8",
        sizes.map { n =>
          article(key(n), s"A team of $n authors", (1 to n).map(i => f"Author$i%03d Family$i%03d"))
        }
      )
    )

  private def overs(r: Ran, output: String) =
    lines(r.c, new HPath(r.dir, output)).map(ujson.read(_))

  test("a giant team is counted and expanded into exactly n*(n-1)/2 distinct pairs") {
    val root = workDir("giant-expanded")
    val s = settings(giant = threshold, maxPairs = 499500L)
    runJ01(root, s, giantFile(root))
    val r07 = runJ07(root, s)
    // Only the 120-author team is above the threshold (100 is not above it).
    assertEquals(r07.result.counter(Counters.OversizeTeam), 1L)
    assertEquals(
      overs(r07, OutputNames.OversizeTeams).map(o =>
        (o("workId").str, o("teamSize").num.toInt, o("pairCount").num.toLong, o("expanded").bool)
      ),
      Vector((workId(120), 120, 7140L, true))
    )
    val teams = records[MentionTeam](r07.c, new HPath(r07.dir, OutputNames.Teams))
    assertEquals(teams.map(t => t.workId -> t.teamSize).toMap, sizes.map(n => workId(n) -> n).toMap)

    val r08 = runJ08(root, s)
    assertEquals(r08.result.counter(Counters.OversizeTeam), 1L)
    val expectedTotal = sizes.map(pairCount).sum
    assertEquals(expectedTotal, 3L + 4950L + 7140L)
    assertEquals(r08.result.counter(Counters.EmittedPair), expectedTotal)
    assertEquals(r08.result.counter("TEAMS_EXPANDED", Counters.DetailGroup), 3L)
    assertEquals(r08.result.counter("UNEXPANDED_TEAMS", Counters.DetailGroup), 0L)
    val pairs = records[MentionPairCandidate](r08.c, new HPath(r08.dir, OutputNames.Pairs))
    assertEquals(pairs.size.toLong, expectedTotal)
    sizes.foreach { n =>
      val mine = pairs.filter(_.workId == workId(n))
      assertEquals(mine.size.toLong, pairCount(n), s"team of $n")
      val positions =
        mine.map(p => (math.min(p.positionA, p.positionB), math.max(p.positionA, p.positionB)))
      val all = for i <- 0 until n; j <- (i + 1) until n yield (i, j)
      assertEquals(positions.toSet, all.toSet, s"every position pair of the team of $n, once")
      mine.foreach { p =>
        assert(p.mentionA < p.mentionB, s"canonical order: $p")
        assertEquals(p.teamSize, n)
        assertEquals(p.mentionA, MentionId.of(SourceType.DBLP, key(n), p.positionA))
        assertEquals(p.mentionB, MentionId.of(SourceType.DBLP, key(n), p.positionB))
      }
    }
  }

  /** Pairs of an unchunked reference run (cap far above every team), the baseline that a chunked
    * run must reproduce record for record, provenance included.
    */
  private lazy val unchunkedPairs: Vector[MentionPairCandidate] =
    val root = workDir("giant-reference")
    val s = settings(giant = threshold, maxPairs = 499500L)
    runJ01(root, s, giantFile(root))
    runJ07(root, s)
    val r08 = runJ08(root, s)
    assertEquals(r08.result.counter("CHUNKED_TEAMS", Counters.DetailGroup), 0L)
    assertEquals(r08.result.counter("PAIR_BLOCKS", Counters.DetailGroup), 0L)
    records[MentionPairCandidate](r08.c, new HPath(r08.dir, OutputNames.Pairs))

  /** Runs J01, J07, and J08 with `maxPairs` and checks D69 chunked expansion: every team is
    * expanded in full into exactly n*(n-1)/2 distinct pairs with no self-pair, the teams whose pair
    * count exceeds the cap are counted as chunked with the expected number of blocks, nothing is
    * listed as unexpanded, and the pair records equal the unchunked reference exactly.
    */
  private def checkChunked(name: String, maxPairs: Long, reducers: Int): Unit =
    val root = workDir(name)
    val s = settings(reducers = reducers, giant = threshold, maxPairs = maxPairs)
    runJ01(root, s, giantFile(root))
    val r07 = runJ07(root, s)
    assertEquals(
      overs(r07, OutputNames.OversizeTeams).map(o =>
        (o("workId").str, o("teamSize").num.toInt, o("pairCount").num.toLong, o("expanded").bool)
      ),
      Vector((workId(120), 120, 7140L, true)),
      "a team above the cap is still marked expanded"
    )

    val chunkedSizes = sizes.filter(n => pairCount(n) > maxPairs)
    assert(chunkedSizes.nonEmpty, s"cap $maxPairs must chunk at least one team")
    val blocks = chunkedSizes.map(n => (pairCount(n) + maxPairs - 1) / maxPairs).sum
    val expectedTotal = sizes.map(pairCount).sum
    assertEquals(expectedTotal, 3L + 4950L + 7140L)

    val r08 = runJ08(root, s)
    assertEquals(r08.result.counter(Counters.OversizeTeam), 1L)
    assertEquals(
      r08.result.counter("CHUNKED_TEAMS", Counters.DetailGroup),
      chunkedSizes.size.toLong
    )
    assertEquals(r08.result.counter("PAIR_BLOCKS", Counters.DetailGroup), blocks)
    assertEquals(r08.result.counter("TEAMS_EXPANDED", Counters.DetailGroup), sizes.size.toLong)
    assertEquals(r08.result.counter("UNEXPANDED_TEAMS", Counters.DetailGroup), 0L)
    assertEquals(r08.result.counter(Counters.EmittedPair), expectedTotal)
    assertEquals(
      lines(r08.c, new HPath(r08.dir, OutputNames.UnexpandedTeams)),
      Vector.empty[String],
      "no team is listed as unexpanded"
    )

    val pairs = records[MentionPairCandidate](r08.c, new HPath(r08.dir, OutputNames.Pairs))
    assertEquals(pairs.size.toLong, expectedTotal)
    assertEquals(pairs.distinct.size, pairs.size, "no duplicate pair record")
    sizes.foreach { n =>
      val mine = pairs.filter(_.workId == workId(n))
      assertEquals(mine.size.toLong, pairCount(n), s"team of $n")
      mine.foreach { p =>
        assert(p.positionA != p.positionB, s"self-pair: $p")
        assert(p.mentionA != p.mentionB, s"self-pair: $p")
        assert(p.mentionA < p.mentionB, s"canonical order: $p")
        assertEquals(p.teamSize, n)
        assertEquals(p.mentionA, MentionId.of(SourceType.DBLP, key(n), p.positionA))
        assertEquals(p.mentionB, MentionId.of(SourceType.DBLP, key(n), p.positionB))
      }
      val positions =
        mine.map(p => (math.min(p.positionA, p.positionB), math.max(p.positionA, p.positionB)))
      assertEquals(positions.distinct.size, positions.size, s"no repeated position pair, team $n")
      val all = for i <- 0 until n; j <- (i + 1) until n yield (i, j)
      assertEquals(positions.toSet, all.toSet, s"every position pair of the team of $n, once")
    }

    // Same records as the unchunked run, provenance and every other field included.
    val reference = unchunkedPairs
    assertEquals(reference.size.toLong, expectedTotal)
    val byIds = (p: MentionPairCandidate) => (p.workId, p.mentionA, p.mentionB)
    assertEquals(
      pairs.sortBy(byIds),
      reference.sortBy(byIds),
      "chunked records equal unchunked ones"
    )

  test("a giant team above maxPairExpansionPerWork is chunked and fully expanded (D69)") {
    // One below the 120-author pair count: that team is cut into blocks of 7139 + 1 pairs.
    checkChunked("giant-chunked", maxPairs = 7139L, reducers = 2)
  }

  test("a small cap chunks every large team into many blocks across reducers, still exact (D69)") {
    // Cap 100: the 100-author team (4950 pairs) gives 50 blocks and the 120-author team (7140
    // pairs) gives 72 blocks; the 3-author team stays unchunked.
    checkChunked("giant-chunked-small-cap", maxPairs = 100L, reducers = 3)
  }
