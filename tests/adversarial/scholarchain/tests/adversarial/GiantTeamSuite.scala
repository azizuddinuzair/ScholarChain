package scholarchain.tests.adversarial

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.hadoop.common.{Counters, OutputNames}

/** Giant author teams (Phase 4 step 4): J07 counts and lists teams above `giantTeamThreshold`; J08
  * expands every team into exactly n*(n-1)/2 coauthor pairs, never truncates, and lists a team
  * whose pair count exceeds `maxPairExpansionPerWork` instead of expanding it (`hadoop-engineer`).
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

  test("a giant team above maxPairExpansionPerWork is listed, never truncated") {
    val root = workDir("giant-unexpanded")
    val s = settings(giant = threshold, maxPairs = 7139L) // one below the 120-author pair count
    runJ01(root, s, giantFile(root))
    val r07 = runJ07(root, s)
    assertEquals(
      overs(r07, OutputNames.OversizeTeams).map(o => (o("workId").str, o("expanded").bool)),
      Vector((workId(120), false))
    )
    val r08 = runJ08(root, s)
    assertEquals(r08.result.counter(Counters.OversizeTeam), 1L)
    assertEquals(r08.result.counter("UNEXPANDED_TEAMS", Counters.DetailGroup), 1L)
    assertEquals(r08.result.counter(Counters.EmittedPair), 3L + 4950L)
    val pairs = records[MentionPairCandidate](r08.c, new HPath(r08.dir, OutputNames.Pairs))
    assert(!pairs.exists(_.workId == workId(120)), "the unexpanded team must have no pairs at all")
    assertEquals(
      overs(r08, OutputNames.UnexpandedTeams).map(o =>
        (o("workId").str, o("pairCount").num.toLong)
      ),
      Vector((workId(120), 7140L))
    )
  }
