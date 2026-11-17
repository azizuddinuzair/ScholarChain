package scholarchain.spark

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scholarchain.core.ids.{CoauthorEdgeId, PathEvidenceId}
import scholarchain.core.model.*

import GraphFixture.*
import FixtureRun.{counter, lbl, table}

/** Job 5 on the fixture: benchmark path evidence (hops with weights, years, and representative
  * works; "not connected" recorded explicitly) and the sampled distance estimate. Expected values
  * are hand-computed from the fixture graph (see [[GraphFixture]]):
  * {{{
  * all-years edges: A1-A2 2, A1-A3 2, A2-A3 2, A1-B 1, A2-B 1, A3-B 1,      (A triangle + B)
  *                  C1-C2 2, C1-C3 1, C2-C3 1, B-C1 1, B-C2 1,              (C triangle + B)
  *                  D1-D 3, U-U2 1, X-X1 1, X-X2 1, X1-X2 1, O-O1 1, O2-O3 1, L-L1 1
  * ID order: C2 < C1 < A1 < S < X2 < X1 < O < C3 < B < O3 < X < D < L < U < O1 < A3 < O2 < D1
  *           < U2 < L1 < A2
  * }}}
  */
class PathsSuite extends SparkSuite:
  private lazy val evidence: Vector[PathEvidence] =
    table("path-evidence").map(RecordRows.pathEvidence)

  private def labelled(e: PathEvidence) = (lbl(e.sourceResearcherId), lbl(e.targetResearcherId))

  private def find(a: String, b: String): PathEvidence =
    evidence.find(labelled(_) == (a, b)).getOrElse(fail(s"no path evidence $a -> $b"))

  private def edgeId(a: String, b: String) =
    CoauthorEdgeId.of(idOfLabel(a), idOfLabel(b), AllYears.window, "graph-v1").toOption.get

  /** Hand-written all-years adjacency (labels), for the reference distances of random pairs. */
  private val adjacencyByHand: Map[String, Set[String]] =
    Seq(
      "A1" -> "A2",
      "A1" -> "A3",
      "A2" -> "A3",
      "A1" -> "B",
      "A2" -> "B",
      "A3" -> "B",
      "C1" -> "C2",
      "C1" -> "C3",
      "C2" -> "C3",
      "B" -> "C1",
      "B" -> "C2",
      "D1" -> "D",
      "U" -> "U2",
      "X" -> "X1",
      "X" -> "X2",
      "X1" -> "X2",
      "O" -> "O1",
      "O2" -> "O3",
      "L" -> "L1"
    ).flatMap((a, b) => Seq(a -> b, b -> a)).groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap

  private def distanceByHand(a: String, b: String): Option[Int] =
    Iterator
      .iterate((Set(a), Set(a), 0)) { (seen, frontier, d) =>
        val next = frontier.flatMap(adjacencyByHand.getOrElse(_, Set.empty)) -- seen
        (seen ++ next, next, d + 1)
      }
      .takeWhile(_._2.nonEmpty)
      .collectFirst { case (_, frontier, d) if frontier(b) => d }

  private def sha256Hex(s: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(s.getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString

  /** Seeded order of the specification: SHA-256 of "<seed>:<id>", then ID. */
  private def seeded(ids: Seq[String], seed: Long): Seq[String] =
    ids.sortBy(id => (sha256Hex(s"$seed:$id"), id))

  test("explicit pair C3 -> A2: three hops along smallest-ID parents, with hop evidence") {
    val e = find("C3", "A2")
    assertEquals(e.status, PathStatus.CONNECTED)
    assert(e.selections.contains(PathSelection.EXPLICIT))
    assertEquals(e.hopCount, Some(3))
    // B is reached from C1 and from C2 at depth 1; C2 is the smaller ID, so it is B's parent.
    assertEquals(e.researcherIds.map(lbl), Vector("C3", "C2", "B", "A2"))
    assertEquals(
      e.hops,
      Vector(
        PathHop(
          idOfLabel("C3"),
          idOfLabel("C2"),
          edgeId("C3", "C2"),
          1,
          2010,
          2010,
          Vector(workId(3))
        ),
        PathHop(
          idOfLabel("C2"),
          idOfLabel("B"),
          edgeId("C2", "B"),
          1,
          2012,
          2012,
          Vector(workId(4))
        ),
        PathHop(
          idOfLabel("B"),
          idOfLabel("A2"),
          edgeId("B", "A2"),
          1,
          2009,
          2009,
          Vector(workId(2))
        )
      )
    )
    assertEquals(e.maxDepth, 4)
    assertEquals(e.windowId, "all-years")
    assertEquals(
      e.pathEvidenceId,
      PathEvidenceId
        .of(AllYears.window, "graph-v1", idOfLabel("C3"), idOfLabel("A2"), 4)
        .toOption
        .get
    )
  }

  test("explicit pair S -> D in different components is recorded as not connected") {
    val e = find("S", "D")
    assertEquals(e.status, PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH)
    assertEquals((e.hopCount, e.researcherIds, e.hops), (None, Vector.empty, Vector.empty))
  }

  test("top-K pairs: B, C2, C1 (C_r 5, then the smallest IDs among C_r = 3), one hop each") {
    // C_r all-years: B 5; A1, A2, A3, C1, C2 3. Top 3: B, then C2 < C1 by ID.
    val top = evidence.filter(_.selections.contains(PathSelection.TOP_K)).map(labelled).toSet
    assertEquals(top, Set(("C2", "C1"), ("C2", "B"), ("C1", "B")))
    val c2c1 = find("C2", "C1")
    assertEquals(c2c1.hopCount, Some(1))
    // C1-C2 works W03 (2010) and W04 (2012); representativeWorkCap 2, most recent first.
    assertEquals(
      c2c1.hops.map(h =>
        (
          h.jointPublicationCount,
          h.firstCollaborationYear,
          h.lastCollaborationYear,
          h.representativeWorkIds
        )
      ),
      Vector((2L, 2010, 2012, Vector(workId(4), workId(3))))
    )
  }

  test("random pairs: the first 4 researchers in seeded order, paired consecutively") {
    val ids = labelOfId.keys.toSeq
    val first4 = seeded(ids, 7L).take(4).map(lbl)
    val expected = Set(
      if idOfLabel(first4(0)) < idOfLabel(first4(1)) then (first4(0), first4(1))
      else (first4(1), first4(0)),
      if idOfLabel(first4(2)) < idOfLabel(first4(3)) then (first4(2), first4(3))
      else (first4(3), first4(2))
    )
    val random = evidence.filter(_.selections.contains(PathSelection.RANDOM))
    assertEquals(random.map(labelled).toSet, expected)
    random.foreach { e =>
      val (a, b) = labelled(e)
      assertEquals(e.hopCount, distanceByHand(a, b).filter(_ <= 4), s"$a -> $b")
      assertEquals(e.status == PathStatus.CONNECTED, e.hopCount.isDefined)
    }
    val all = evidence.map(labelled).toSet
    assertEquals(evidence.size, all.size)
    assertEquals(
      all,
      expected ++ Set(("C3", "A2"), ("S", "D"), ("C2", "C1"), ("C2", "B"), ("C1", "B"))
    )
    assertEquals(counter("benchmarkPairs"), all.size.toLong)
    assertEquals(counter("benchmarkPairsDroppedBySourceCap"), 0L)
  }

  test("every connected path is a shortest path whose hops are all-years coauthor edges") {
    evidence.filter(_.status == PathStatus.CONNECTED).foreach { e =>
      val (a, b) = labelled(e)
      assertEquals(e.hopCount, distanceByHand(a, b))
      e.hops.foreach(h =>
        assert(adjacencyByHand(lbl(h.fromResearcherId))(lbl(h.toResearcherId)), h.toString)
      )
    }
  }

  test("distance estimate: 3 seeded sources in the largest component, hand distances") {
    val big = Seq("A1", "A2", "A3", "B", "C1", "C2", "C3")
    // Distances from each researcher of the largest all-years component (by hand).
    val byHand: Map[String, Map[Int, Long]] = Map(
      "A1" -> Map(1 -> 3L, 2 -> 2L, 3 -> 1L),
      "A2" -> Map(1 -> 3L, 2 -> 2L, 3 -> 1L),
      "A3" -> Map(1 -> 3L, 2 -> 2L, 3 -> 1L),
      "B" -> Map(1 -> 5L, 2 -> 1L),
      "C1" -> Map(1 -> 3L, 2 -> 3L),
      "C2" -> Map(1 -> 3L, 2 -> 3L),
      "C3" -> Map(1 -> 2L, 2 -> 1L, 3 -> 3L)
    )
    val sources = seeded(big.map(idOfLabel), 7L).take(3).map(lbl)
    val expected = sources
      .flatMap(byHand)
      .groupMapReduce(_._1)(_._2)(_ + _)
      .toVector
      .sortBy(_._1)
      .map((d, n) => DistanceCount(d, n))
    val rows = table("metrics/type=distance-estimate").map(RecordRows.distanceEstimate)
    assertEquals(rows.size, 1)
    val d = rows.head
    assertEquals(d.distanceHistogram, expected)
    assertEquals(d.distanceHistogram.map(_.pairCount).sum, 18L)
    assertEquals(
      (d.componentSize, d.requestedSources, d.sourcesUsed, d.seed, d.depthCap),
      (7L, 3, 3, 7L, 6)
    )
    assertEquals((d.unreachedWithinCap, d.truncated), (0L, false))
    val mean = expected.map(x => x.distance * x.pairCount).sum.toDouble / 18.0
    assertEqualsDouble(d.estimatedAveragePathLength.get, mean, 1e-12)
    val cumulative = expected.scanLeft(0L)(_ + _.pairCount).tail
    assertEquals(
      d.effectiveDiameter90,
      expected.zip(cumulative).collectFirst { case (x, c) if c * 10 >= 18 * 9 => x.distance }
    )
  }
