package scholarchain.spark

import scholarchain.core.model.*

import GraphFixture.*
import FixtureRun.{counter, lbl, table}

/** Jobs 2 and 3 on the fixture: coauthor edges per window (self-pairs, pair order, duplicate
  * aggregation, window boundaries, yearless works), support rows, and the breadth measures P, C, T,
  * A, M (with max-team works), and W. Expected values are hand-computed from [[GraphFixture]].
  */
class CoauthorBreadthSuite extends SparkSuite:
  private type Pair = (String, String)
  private def pair(a: String, b: String): Pair = if a < b then (a, b) else (b, a)

  /** (jointPublicationCount, first year, last year, representative work numbers). */
  private type EdgeVal = (Long, Int, Int, Vector[Int])

  private lazy val edges: Map[String, Map[Pair, EdgeVal]] =
    table("edges/type=coauthor")
      .map(RecordRows.coauthorEdge)
      .groupBy(_.windowId)
      .view
      .mapValues(_.map { e =>
        pair(lbl(e.researcherA), lbl(e.researcherB)) -> (
          e.jointPublicationCount,
          e.firstCollaborationYear,
          e.lastCollaborationYear,
          e.representativeWorkIds.map(id => works.find(_.workId == id).get.n)
        )
      }.toMap)
      .toMap

  private def e(
      a: String,
      b: String,
      jpc: Long,
      first: Int,
      last: Int,
      rep: Int*
  ): (Pair, EdgeVal) =
    pair(a, b) -> (jpc, first, last, rep.toVector)

  private val sharedLater = Seq(
    e("U", "U2", 1, 2011, 2011, 10),
    e("X", "X1", 1, 2016, 2016, 11),
    e("X", "X2", 1, 2016, 2016, 11),
    e("X1", "X2", 1, 2016, 2016, 11),
    e("O", "O1", 1, 2017, 2017, 12),
    e("O2", "O3", 1, 2017, 2017, 13),
    e("L", "L1", 1, 2018, 2018, 14)
  )

  private val expectedAllYears: Map[Pair, EdgeVal] = (Seq(
    e("A1", "A2", 2, 2001, 2009, 2, 1),
    e("A1", "A3", 2, 2001, 2009, 2, 1),
    e("A2", "A3", 2, 2001, 2009, 2, 1),
    e("A1", "B", 1, 2009, 2009, 2),
    e("A2", "B", 1, 2009, 2009, 2),
    e("A3", "B", 1, 2009, 2009, 2),
    e("C1", "C2", 2, 2010, 2012, 4, 3),
    e("C1", "C3", 1, 2010, 2010, 3),
    e("C2", "C3", 1, 2010, 2010, 3),
    e("B", "C1", 1, 2012, 2012, 4),
    e("B", "C2", 1, 2012, 2012, 4),
    // W05 (2005), W06 and W07 (2015): most recent first, then by work ID, capped at 2.
    e("D", "D1", 3, 2005, 2015, 6, 7)
  ) ++ sharedLater).toMap

  private val expectedW2000: Map[Pair, EdgeVal] = Seq(
    e("A1", "A2", 2, 2001, 2009, 2, 1),
    e("A1", "A3", 2, 2001, 2009, 2, 1),
    e("A2", "A3", 2, 2001, 2009, 2, 1),
    e("A1", "B", 1, 2009, 2009, 2),
    e("A2", "B", 1, 2009, 2009, 2),
    e("A3", "B", 1, 2009, 2009, 2),
    e("D", "D1", 1, 2005, 2005, 5)
  ).toMap

  private val expectedW2010: Map[Pair, EdgeVal] = (Seq(
    e("C1", "C2", 2, 2010, 2012, 4, 3),
    e("C1", "C3", 1, 2010, 2010, 3),
    e("C2", "C3", 1, 2010, 2010, 3),
    e("B", "C1", 1, 2012, 2012, 4),
    e("B", "C2", 1, 2012, 2012, 4),
    e("D", "D1", 2, 2015, 2015, 6, 7)
  ) ++ sharedLater).toMap

  test("all-years coauthor edges: weights, years, and representative works") {
    assertEquals(edges("all-years"), expectedAllYears)
  }

  test("window boundaries: 2009 is in w2000 only, 2010 in w2010 only") {
    assertEquals(edges("w2000"), expectedW2000)
    assertEquals(edges("w2010"), expectedW2010)
  }

  test("the yearless work W09 adds no edge in any window, and is counted") {
    assert(edges.values.forall(m => !m.contains(pair("A3", "C3"))))
    assertEquals(counter("yearlessWorksExcluded"), 1L)
    assertEquals(counter("works.all-years"), 13L)
    assertEquals(counter("works.w2000"), 4L)
    assertEquals(counter("works.w2010"), 9L)
  }

  test("a self-pair after merge is dropped and counted; duplicate pairs on one work count once") {
    assertEquals(counter("selfPairsDropped.allWorks"), 1L)
    assertEquals(counter("selfPairsDropped.all-years"), 1L)
    assertEquals(counter("selfPairsDropped.w2000"), 0L)
    assertEquals(counter("selfPairsDropped.w2010"), 1L)
    assertEquals(counter("worksWithFewerResearchersThanMentions"), 1L)
    val dSupport = table("edges/type=coauthor-support")
      .map(RecordRows.coauthorEdgeSupport)
      .filter(s =>
        s.windowId == "all-years" && Set(lbl(s.researcherA), lbl(s.researcherB)) == Set("D", "D1")
      )
      .map(s => (s.workId, s.year))
      .sorted
    assertEquals(dSupport, Vector(workId(5) -> 2005, workId(6) -> 2015, workId(7) -> 2015))
  }

  test("edges are stored in canonical order with the core edge ID; support rows match weights") {
    val all = table("edges/type=coauthor").map(RecordRows.coauthorEdge)
    assert(all.forall(x => x.researcherA < x.researcherB))
    assert(all.forall(x => x.supportRowCount == x.jointPublicationCount))
    all.foreach { x =>
      assertEquals(
        Right(x.edgeId),
        scholarchain.core.ids.CoauthorEdgeId.of(x.researcherB, x.researcherA, x.window, "graph-v1")
      )
    }
    val support = table("edges/type=coauthor-support").map(RecordRows.coauthorEdgeSupport)
    assertEquals(
      support.groupBy(_.windowId).view.mapValues(_.size).toMap,
      Map("all-years" -> 25, "w2000" -> 10, "w2010" -> 15)
    )
    val byEdge = support.groupBy(_.edgeId).view.mapValues(_.size.toLong).toMap
    assert(all.forall(x => byEdge(x.edgeId) == x.jointPublicationCount))
    assertEquals(counter("coauthorEdges.all-years"), 19L)
    assertEquals(counter("coauthorEdges.w2000"), 7L)
    assertEquals(counter("coauthorEdges.w2010"), 13L)
  }

  /** (P, C, T, A, M, max-team work numbers, max-team work count, W). */
  private type Breadth = (Long, Long, Long, Double, Long, Vector[Int], Long, Long)

  private lazy val breadth: Map[String, Map[String, Breadth]] =
    table("metrics/type=researcher")
      .map(RecordRows.researcherMetrics)
      .groupBy(_.windowId)
      .view
      .mapValues(_.map { m =>
        lbl(m.researcherId) -> (
          m.publicationCount,
          m.distinctCoauthorCount,
          m.totalCoauthorOccurrences,
          m.averageCoauthorsPerPaper,
          m.maximumCoauthorsOnOnePaper,
          m.maximumTeamWorkIds.map(id => works.find(_.workId == id).get.n),
          m.maximumTeamWorkCount,
          m.weightedDegree
        )
      }.toMap)
      .toMap

  private def b(
      p: Long,
      c: Long,
      t: Long,
      a: Double,
      m: Long,
      maxW: Seq[Int],
      maxN: Long,
      w: Long
  ): Breadth =
    (p, c, t, a, m, maxW.toVector, maxN, w)

  private val laterBreadth: Map[String, Breadth] = Map(
    "U" -> b(1, 1, 1, 1.0, 1, Seq(10), 1, 1),
    "U2" -> b(1, 1, 1, 1.0, 1, Seq(10), 1, 1),
    "X" -> b(1, 2, 2, 2.0, 2, Seq(11), 1, 2),
    "X1" -> b(1, 2, 2, 2.0, 2, Seq(11), 1, 2),
    "X2" -> b(1, 2, 2, 2.0, 2, Seq(11), 1, 2),
    "O" -> b(1, 1, 1, 1.0, 1, Seq(12), 1, 1),
    "O1" -> b(1, 1, 1, 1.0, 1, Seq(12), 1, 1),
    "O2" -> b(1, 1, 1, 1.0, 1, Seq(13), 1, 1),
    "O3" -> b(1, 1, 1, 1.0, 1, Seq(13), 1, 1),
    "L" -> b(1, 1, 1, 1.0, 1, Seq(14), 1, 1),
    "L1" -> b(1, 1, 1, 1.0, 1, Seq(14), 1, 1)
  )

  test("all-years breadth: P, C, T, A, M with max-team works, and W") {
    val expected = laterBreadth ++ Map(
      "A1" -> b(2, 3, 5, 2.5, 3, Seq(2), 1, 5),
      "A2" -> b(2, 3, 5, 2.5, 3, Seq(2), 1, 5),
      "A3" -> b(2, 3, 5, 2.5, 3, Seq(2), 1, 5), // the yearless W09 is not counted
      "B" -> b(2, 5, 5, 2.5, 3, Seq(2), 1, 5),
      "C1" -> b(2, 3, 4, 2.0, 2, Seq(3, 4), 2, 4),
      "C2" -> b(2, 3, 4, 2.0, 2, Seq(3, 4), 2, 4),
      "C3" -> b(1, 2, 2, 2.0, 2, Seq(3), 1, 2),
      // Three works reach M = 1; the list is capped at maxTeamWorkCap = 2, the count is kept.
      "D1" -> b(3, 1, 3, 1.0, 1, Seq(5, 6), 3, 3),
      "D" -> b(3, 1, 3, 1.0, 1, Seq(5, 6), 3, 3),
      "S" -> b(1, 0, 0, 0.0, 0, Seq(8), 1, 0)
    )
    assertEquals(breadth("all-years"), expected)
  }

  test("dated-window breadth") {
    assertEquals(
      breadth("w2000"),
      Map(
        "A1" -> b(2, 3, 5, 2.5, 3, Seq(2), 1, 5),
        "A2" -> b(2, 3, 5, 2.5, 3, Seq(2), 1, 5),
        "A3" -> b(2, 3, 5, 2.5, 3, Seq(2), 1, 5),
        "B" -> b(1, 3, 3, 3.0, 3, Seq(2), 1, 3),
        "D1" -> b(1, 1, 1, 1.0, 1, Seq(5), 1, 1),
        "D" -> b(1, 1, 1, 1.0, 1, Seq(5), 1, 1),
        "S" -> b(1, 0, 0, 0.0, 0, Seq(8), 1, 0)
      )
    )
    assertEquals(
      breadth("w2010"),
      laterBreadth ++ Map(
        "B" -> b(1, 2, 2, 2.0, 2, Seq(4), 1, 2),
        "C1" -> b(2, 3, 4, 2.0, 2, Seq(3, 4), 2, 4),
        "C2" -> b(2, 3, 4, 2.0, 2, Seq(3, 4), 2, 4),
        "C3" -> b(1, 2, 2, 2.0, 2, Seq(3), 1, 2),
        "D1" -> b(2, 1, 2, 1.0, 1, Seq(6, 7), 2, 2),
        "D" -> b(2, 1, 2, 1.0, 1, Seq(6, 7), 2, 2)
      )
    )
  }

  test("W_r equals T_r for every researcher (teams fully expanded), and it is reported") {
    for w <- Seq("all-years", "w2000", "w2010") do
      assertEquals(counter(s"researchersWithWeightedDegreeNotEqualT.$w"), 0L)
      assert(FixtureRun.result.ledger.invariantResult(s"weightedDegreeEqualsT.$w").passed)
    assertEquals(counter("researchers.all-years"), 21L)
    assertEquals(counter("researchers.w2000"), 7L)
    assertEquals(counter("researchers.w2010"), 17L)
  }
