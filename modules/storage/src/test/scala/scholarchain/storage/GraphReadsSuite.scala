package scholarchain.storage

import scholarchain.core.model.PathStatus
import scholarchain.core.storage.NeptuneValue
import scholarchain.storage.PhaseSixGraph.*
import scholarchain.storage.graph.*

/** T1 to T8 on the fake graph loaded with the Phase 6 fixture; expected values are the fixture's
  * hand-checked values (PathsSuite, CommunitySuite, IdentitySuite in modules/spark).
  */
class GraphReadsSuite extends munit.FunSuite:
  private lazy val g = PhaseSixGraph.loadedFake()

  private def ok[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)

  test("the fixture loads: 21 researchers, 14 works, one COAUTHORED_WITH per pair and window") {
    assertEquals(g.nodeCount(scholarchain.core.storage.NeptuneLabel.Researcher), 21)
    assertEquals(g.nodeCount(scholarchain.core.storage.NeptuneLabel.Work), 14)
    // all-years 19 pairs (PathsSuite listing); w2000: A triangle + B (6) and D1-D; w2010: 13.
    assertEquals(
      g.relationshipCount(scholarchain.core.storage.NeptuneRelType.COAUTHORED_WITH),
      19 + 7 + 13
    )
  }

  test("T1 researcher by ID: the merged Dan Dee researcher with its identity fields") {
    val d = ok(g.researcherById(id("D"))).getOrElse(fail("D missing"))
    assertEquals(d.str("mergeStatus"), Some("MERGED"))
    assertEquals(d.str("identityStatus"), Some("ACCEPTED"))
    assertEquals(d.strings("nameKeys"), Vector("dan dee"))
    assertEquals(d.str("dblpPersonNames"), Some("""["Dan Dee","Dan Dee 0001"]"""))
    assertEquals(d.str("graphRunId"), Some(Fixtures.GraphRunId))
    assertEquals(ok(g.researcherById("openalex:A999")), None)
  }

  test("T2 by name key returns every candidate with its merge and identity status, by ID") {
    def view(k: String) =
      ok(g.researchersByNameKey(k, 10)).map(n =>
        (lbl(n.id), n.str("mergeStatus").get, n.str("identityStatus").get)
      )
    assertEquals(view("dan dee"), Vector(("D", "MERGED", "ACCEPTED")))
    // REJECTED_CONFLICT: the three Xi Xu names stay separate researchers (X2 < X1 < X).
    assertEquals(
      view("xi xu"),
      Vector(
        ("X2", "REJECTED_CONFLICT", "CONFLICT"),
        ("X1", "REJECTED_CONFLICT", "ACCEPTED"),
        ("X", "REJECTED_CONFLICT", "CONFLICT")
      )
    )
    assertEquals(view("oz ode").map(_._1), Vector("O", "O3", "O1", "O2"))
    assert(view("oz ode").forall(_._2 == "REJECTED_OVERSIZE"))
    assertEquals(
      view("uma un"),
      Vector(("U", "UNMERGED", "UNRESOLVED"), ("U2", "UNMERGED", "UNRESOLVED"))
    )
    assertEquals(ok(g.researchersByNameKey("oz ode", 2)).map(n => lbl(n.id)), Vector("O", "O3"))
    assertEquals(ok(g.researchersByNameKey("nobody here", 10)), Vector.empty)
  }

  test("T3 metrics by researcher and window") {
    val b = ok(g.metrics(id("B"), "all-years")).getOrElse(fail("B metrics missing"))
    assertEquals(b.long("distinctCoauthorCount"), Some(5L))
    assertEquals(b.long("publicationCount"), Some(2L))
    assertEquals(b.str("communityId"), Some(communityId("all-years", "C2")))
    assertEquals(ok(g.metrics(id("S"), "w2010")), None) // Sol Solo has no 2010s work
  }

  test("T4 coauthors in a window, by joint publication count then ID") {
    val c1 = ok(g.coauthors(id("C1"), "all-years", 10))
    // C1-C2 2 works (W03, W04); then B and C3 with 1 each, C3 < B by ID.
    assertEquals(c1.map(h => lbl(h.coauthor.id)), Vector("C2", "C3", "B"))
    val c2 = c1.head.edge
    assertEquals(c2.id, edgeId("all-years", "C1", "C2"))
    assertEquals(
      (c2.long("jointPublicationCount"), c2.properties.get("firstCollaborationYear")),
      (Some(2L), Some(NeptuneValue.IntV(2010)))
    )
    assertEquals(c2.str("representativeWorkIds"), Some(s"""["${workId(4)}","${workId(3)}"]"""))
    def d1(w: String) = ok(g.coauthors(id("D1"), w, 10)).map(h =>
      (lbl(h.coauthor.id), h.edge.long("jointPublicationCount").get)
    )
    assertEquals(d1("all-years"), Vector(("D", 3L)))
    assertEquals(d1("w2000"), Vector(("D", 1L)))
    assertEquals(d1("w2010"), Vector(("D", 2L)))
    assertEquals(ok(g.coauthors(id("C1"), "all-years", 1)).size, 1)
    assertEquals(ok(g.coauthors(id("S"), "all-years", 10)), Vector.empty)
    // The coauthor carries its identity status (UNRESOLVED pair Uma Un).
    assertEquals(
      ok(g.coauthors(id("U"), "w2010", 5)).map(_.coauthor.str("identityStatus")),
      Vector(Some("UNRESOLVED"))
    )
  }

  test("T5 explicit pair C3 -> A2: three hops along smallest-ID parents (C3, C2, B, A2)") {
    val p = ok(g.shortestPath(id("C3"), id("A2"), "all-years", 4))
    assertEquals(p.status, PathStatus.CONNECTED)
    assertEquals(p.researcherIds.map(lbl), Vector("C3", "C2", "B", "A2"))
    assertEquals(
      p.edges.map(_.id),
      Vector(
        edgeId("all-years", "C3", "C2"),
        edgeId("all-years", "C2", "B"),
        edgeId("all-years", "B", "A2")
      )
    )
    assertEquals(p.hopCount, Some(3))
    // Two shortest paths exist (via C1 or C2 to B), both examined.
    assertEquals((p.shortestPathsSeen, p.tieBreakExhaustive), (2, true))
  }

  test("T5 S -> D in different components, and a path longer than maxDepth, are not connected") {
    val p = ok(g.shortestPath(id("S"), id("D"), "all-years", 6))
    assertEquals(
      (p.status, p.researcherIds, p.edges),
      (PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH, Vector.empty, Vector.empty)
    )
    assertEquals(
      ok(g.shortestPath(id("C3"), id("A2"), "all-years", 2)).status,
      PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH
    )
    // In w2000 the C triangle does not exist yet: no path from A2 to C3.
    assertEquals(
      ok(g.shortestPath(id("A2"), id("C3"), "w2000", 6)).status,
      PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH
    )
    // The yearless W09 joins A3 and C3 in no window.
    assertEquals(ok(g.shortestPath(id("A3"), id("C3"), "all-years", 6)).hopCount, Some(3))
  }

  test("T5 is the same path the smallest-ID parent rule picks among every shortest path") {
    val paths = Vector(Vector("s", "b", "t"), Vector("s", "a", "t"))
    assertEquals(GraphStore.tieBreak(paths), Vector("s", "a", "t"))
    // Parent of t is its smallest predecessor; the source-side order is compared last.
    assertEquals(
      GraphStore.tieBreak(Vector(Vector("s", "a", "z", "t"), Vector("s", "b", "y", "t"))),
      Vector("s", "b", "y", "t")
    )
  }

  test("T6 community members in a window, by ID") {
    val all = ok(g.communityMembers(communityId("all-years", "C2"), "all-years", 10))
    assertEquals(all.map(m => lbl(m.researcher.id)), Vector("C2", "C1", "C3", "B"))
    assert(all.forall(_.metrics.str("windowId").contains("all-years")))
    val w2000 = ok(g.communityMembers(communityId("w2000", "A1"), "w2000", 10))
    assertEquals(w2000.map(m => lbl(m.researcher.id)).toSet, Set("A1", "A2", "A3", "B"))
    assertEquals(ok(g.communityMembers(communityId("all-years", "C2"), "all-years", 2)).size, 2)
    assertEquals(ok(g.communityMembers(communityId("all-years", "C2"), "w2000", 10)), Vector.empty)
  }

  test("T7 top researchers by an allowlisted metric: B, then C2 < C1 (PathsSuite top-K)") {
    val top = ok(g.topResearchers(RankMetric.DISTINCT_COAUTHORS, "all-years", 3))
    assertEquals(
      top.map(r => (r.rank, lbl(r.researcher.id), r.value)),
      Vector(
        (1, "B", NeptuneValue.LongV(5)),
        (2, "C2", NeptuneValue.LongV(3)),
        (3, "C1", NeptuneValue.LongV(3))
      )
    )
    val pubs = ok(g.topResearchers(RankMetric.PUBLICATIONS, "w2010", 1))
    // D1 and D have 2 works in w2010 (W06, W07), as do C1, C2; C2 is the smallest ID.
    assertEquals(pubs.map(r => lbl(r.researcher.id)), Vector("C2"))
    // No researcher has coreness in the fixture rows: an empty ranking, not an error.
    assertEquals(ok(g.topResearchers(RankMetric.CORENESS, "all-years", 5)), Vector.empty)
  }

  test("T8 work by ID") {
    val w = ok(g.workById(workId(4))).getOrElse(fail("W04 missing"))
    assertEquals(w.str("title"), Some("Fixture work 4"))
    assertEquals(w.properties.get("year"), Some(NeptuneValue.IntV(2012)))
    assertEquals(ok(g.workById(workId(9))).flatMap(_.properties.get("year")), None) // yearless
    assertEquals(ok(g.workById("dblp:conf/fx/W99")), None)
  }

  test(
    "every template rejects invalid input before reading (same validation as the live adapter)"
  ) {
    assert(g.researcherById("Robert'); DROP").isLeft)
    assert(g.researchersByNameKey("Wei Wang 0001", 10).isLeft) // not normalized
    assert(g.researchersByNameKey("wei wang", 0).isLeft)
    assert(g.researchersByNameKey("wei wang", 101).isLeft)
    assert(g.coauthors(id("C1"), "All Years", 10).isLeft)
    assert(g.shortestPath(id("C1"), id("C1"), "all-years", 3).isLeft)
    assert(g.shortestPath(id("C1"), id("C2"), "all-years", 7).isLeft)
    assert(g.communityMembers("sc:community:xyz", "all-years", 10).isLeft)
    assert(g.topResearchers(RankMetric.DISTINCT_COAUTHORS, "all-years", 101).isLeft)
    assert(g.workById("not a work").isLeft)
  }
