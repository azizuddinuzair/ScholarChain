package scholarchain.spark

import scholarchain.core.ids.{CommunityId, ComponentId}
import scholarchain.core.model.*

import GraphFixture.*
import FixtureRun.{counter, lbl, table}

/** Jobs 6 to 8 on the fixture: label-propagation communities, community records and links, the
  * participation coefficient and cross-community degree, and coreness, per window. Hand-computed
  * from [[GraphFixture]] (edge weights and ID order are listed in [[PathsSuite]]).
  *
  * Label propagation, all-years, iteration 1 (self-vote weight = largest incident weight):
  *   - A1, A2, A3 each see {A1, A2, A3} at 2 (and B at 1) -> A1 (smallest);
  *   - B sees {B, A1, A2, A3, C1, C2} at 1 each -> C2 (smallest);
  *   - C1 sees {C1: 2, C2: 2, C3: 1, B: 1} -> C2; C2 -> C2; C3 sees {C3, C1, C2} at 1 -> C2;
  *   - pairs settle on their smaller ID (D, U, O, O3, L); the X triangle on X2.
  * Iteration 2: B sees A1 at 3 (A1, A2, A3) against C2 at 3 (self, C1, C2) -> C2 (smaller); no
  * label changes. Changes: 12, then 0.
  */
class CommunitySuite extends SparkSuite:
  private lazy val metrics = table("metrics/type=researcher").map(RecordRows.researcherMetrics)
  private lazy val communities = table("metrics/type=community").map(RecordRows.community)

  private def groups(windowId: String): Map[String, Set[String]] =
    metrics
      .filter(_.windowId == windowId)
      .groupBy(_.communityId.get)
      .map((id, ms) =>
        lbl(
          communities.find(c => c.communityId == id && c.windowId == windowId).get.labelResearcherId
        ) ->
          ms.map(m => lbl(m.researcherId)).toSet
      )

  test("all-years communities: the A triangle, B with the C triangle, and the small components") {
    assertEquals(
      groups("all-years"),
      Map(
        "A1" -> Set("A1", "A2", "A3"),
        "C2" -> Set("B", "C1", "C2", "C3"),
        "D" -> Set("D", "D1"),
        "S" -> Set("S"),
        "U" -> Set("U", "U2"),
        "X2" -> Set("X", "X1", "X2"),
        "O" -> Set("O", "O1"),
        "O3" -> Set("O2", "O3"),
        "L" -> Set("L", "L1")
      )
    )
    assertEquals(counter("communityChanges.all-years.iteration001"), 12L)
    assertEquals(counter("communityChanges.all-years.iteration002"), 0L)
    assertEquals(counter("communityIterations.all-years"), 2L)
    assert(FixtureRun.result.ledger.invariantResult("communitiesConverged.all-years").passed)
  }

  test("dated-window communities: B joins the A triangle in w2000 and the C triangle in w2010") {
    assertEquals(
      groups("w2000"),
      Map("A1" -> Set("A1", "A2", "A3", "B"), "D" -> Set("D", "D1"), "S" -> Set("S"))
    )
    assertEquals(
      groups("w2010"),
      Map(
        "C2" -> Set("B", "C1", "C2", "C3"),
        "D" -> Set("D", "D1"),
        "U" -> Set("U", "U2"),
        "X2" -> Set("X", "X1", "X2"),
        "O" -> Set("O", "O1"),
        "O3" -> Set("O2", "O3"),
        "L" -> Set("L", "L1")
      )
    )
    // w2000 iteration 1: A2, A3, B -> A1 and D1 -> D. w2010: C1, C3, B -> C2, and the pairs.
    assertEquals(counter("communityChanges.w2000.iteration001"), 4L)
    assertEquals(counter("communityChanges.w2010.iteration001"), 10L)
    assertEquals(counter("communities.w2000"), 3L)
    assertEquals(counter("communities.w2010"), 7L)
  }

  test("community records: IDs, components, sizes, internal and cross-community edges") {
    def rec(windowId: String, label: String) =
      communities.find(c => c.windowId == windowId && lbl(c.labelResearcherId) == label).get
    val a = rec("all-years", "A1")
    val c = rec("all-years", "C2")
    assertEquals(
      a.communityId,
      CommunityId.of(AllYears.window, "graph-v1", idOfLabel("A1")).toOption.get
    )
    val bigComponent = ComponentId.of(AllYears.window, "graph-v1", idOfLabel("C2")).toOption.get
    assertEquals((a.componentId, c.componentId), (bigComponent, bigComponent))
    // A: 3 members, edges A1-A2, A1-A3, A2-A3 (weight 2 each), 3 cross edges to B.
    assertEquals(
      (
        a.memberCount,
        a.internalEdgeCount,
        a.internalJointPublicationCount,
        a.crossCommunityEdgeCount
      ),
      (3L, 3L, 6L, 3L)
    )
    // C2: B, C1, C2, C3; edges C1-C2 2, C1-C3, C2-C3, B-C1, B-C2 (1 each); the same 3 cross edges.
    assertEquals(
      (
        c.memberCount,
        c.internalEdgeCount,
        c.internalJointPublicationCount,
        c.crossCommunityEdgeCount
      ),
      (4L, 5L, 6L, 3L)
    )
    val d = rec("all-years", "D")
    assertEquals(
      (
        d.memberCount,
        d.internalEdgeCount,
        d.internalJointPublicationCount,
        d.crossCommunityEdgeCount
      ),
      (2L, 1L, 3L, 0L)
    )
    val s = rec("all-years", "S")
    assertEquals((s.memberCount, s.internalEdgeCount, s.crossCommunityEdgeCount), (1L, 0L, 0L))
    assertEquals(communities.size, 9 + 3 + 7)
    // Members carry their community size.
    assert(
      metrics
        .filter(_.windowId == "all-years")
        .forall(m =>
          m.communitySize
            .contains(communities.find(_.communityId == m.communityId.get).get.memberCount)
        )
    )
  }

  test("cross-community edges: one community link, A1 to C2, in all-years only") {
    val links = table("edges/type=community-link").map(RecordRows.communityLink)
    val a = CommunityId.of(AllYears.window, "graph-v1", idOfLabel("A1")).toOption.get
    val c = CommunityId.of(AllYears.window, "graph-v1", idOfLabel("C2")).toOption.get
    assertEquals(links.size, 1)
    val l = links.head
    assertEquals(
      (l.windowId, Set(l.communityA, l.communityB), l.edgeCount, l.jointPublicationCount),
      ("all-years", Set(a, c), 3L, 3L)
    )
    assert(l.communityA < l.communityB)
  }

  private def bridge(windowId: String, label: String) =
    val m = metrics.find(m => m.windowId == windowId && lbl(m.researcherId) == label).get
    (
      m.participationCoefficient.get,
      m.crossCommunityDegree.get,
      m.distinctOtherCommunityCount.get,
      m.bridgeScore.get
    )

  test("participation coefficient and cross-community degree, all-years") {
    // B: 5 coauthors, 3 in community A1 and 2 in its own C2: PC = 1 - (9 + 4) / 25 = 12/25.
    val (pcB, crossB, otherB, scoreB) = bridge("all-years", "B")
    assertEqualsDouble(pcB, 12.0 / 25.0, 1e-12)
    assertEquals((crossB, otherB), (3L, 1L))
    assertEqualsDouble(scoreB, pcB, 0.0)
    // A1, A2, A3: coauthors {other two A's (own), B (C2)}: PC = 1 - (4 + 1) / 9 = 4/9.
    for l <- Seq("A1", "A2", "A3") do
      val (pc, cross, other, _) = bridge("all-years", l)
      assertEqualsDouble(pc, 4.0 / 9.0, 1e-12, l)
      assertEquals((cross, other), (1L, 1L), l)
    // C1, C2, C3 and everyone else: all coauthors in the own community.
    for l <- Seq("C1", "C2", "C3", "D", "D1", "S", "X", "U", "L1") do
      assertEquals(bridge("all-years", l), (0.0, 0L, 0L, 0.0), l)
    // B has the highest PC.
    assertEquals(
      lbl(
        metrics.filter(_.windowId == "all-years").maxBy(_.participationCoefficient.get).researcherId
      ),
      "B"
    )
  }

  test("participation coefficient is 0 everywhere in the dated windows (no cross edges)") {
    assert(
      metrics
        .filter(_.windowId != "all-years")
        .forall(m => bridge(m.windowId, lbl(m.researcherId)) == (0.0, 0L, 0L, 0.0))
    )
    assertEquals(counter("researchersWithPositivePC.all-years"), 4L)
    assertEquals(counter("researchersWithPositivePC.w2010"), 0L)
  }

  private def cores(windowId: String): Map[String, Int] =
    metrics.filter(_.windowId == windowId).map(m => lbl(m.researcherId) -> m.coreness.get).toMap

  test("coreness: A triangle + B is a 4-clique (3), the C triangle 2, pairs 1, the solo author 0") {
    assertEquals(
      cores("all-years"),
      Map(
        "A1" -> 3,
        "A2" -> 3,
        "A3" -> 3,
        "B" -> 3,
        "C1" -> 2,
        "C2" -> 2,
        "C3" -> 2,
        "D" -> 1,
        "D1" -> 1,
        "S" -> 0,
        "U" -> 1,
        "U2" -> 1,
        "X" -> 2,
        "X1" -> 2,
        "X2" -> 2,
        "O" -> 1,
        "O1" -> 1,
        "O2" -> 1,
        "O3" -> 1,
        "L" -> 1,
        "L1" -> 1
      )
    )
    // Iteration 1: B 5 -> h([3,3,3,3,3]) = 3; C1 and C2 3 -> h([5,3,2]) = 2. Iteration 2: none.
    assertEquals(counter("corenessChanges.all-years.iteration001"), 3L)
    assertEquals(counter("corenessChanges.all-years.iteration002"), 0L)
    assertEquals(
      cores("w2000"),
      Map("A1" -> 3, "A2" -> 3, "A3" -> 3, "B" -> 3, "D" -> 1, "D1" -> 1, "S" -> 0)
    )
    // w2010: B has only C1, C2 (degree 2): triangles B-C1-C2 and C1-C2-C3 give 2 everywhere.
    assertEquals(
      cores("w2010"),
      Map(
        "B" -> 2,
        "C1" -> 2,
        "C2" -> 2,
        "C3" -> 2,
        "D" -> 1,
        "D1" -> 1,
        "U" -> 1,
        "U2" -> 1,
        "X" -> 2,
        "X1" -> 2,
        "X2" -> 2,
        "O" -> 1,
        "O1" -> 1,
        "O2" -> 1,
        "O3" -> 1,
        "L" -> 1,
        "L1" -> 1
      )
    )
    assertEquals(counter("maxCoreness.all-years"), 3L)
    Seq("all-years", "w2000", "w2010").foreach(w =>
      assert(FixtureRun.result.ledger.invariantResult(s"corenessConverged.$w").passed, w)
    )
  }
