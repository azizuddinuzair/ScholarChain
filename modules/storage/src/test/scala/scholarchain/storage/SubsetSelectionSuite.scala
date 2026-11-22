package scholarchain.storage

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.model.CollaborationMetric.{
  DISTINCT_COAUTHOR_COUNT,
  PARTICIPATION_COEFFICIENT
}
import scholarchain.core.storage.VectorDocumentType
import scholarchain.storage.vector.*

/** The vector-subset selection rules on a hand-checkable fixture. Every expected value below is
  * derived by hand in the comments (ties by ascending ID, round-robin union by rank position).
  */
class SubsetSelectionSuite extends munit.FunSuite:
  private val W1 = "all-years"
  private val W2 = "y2015-2026"
  private def row(id: String, w: String, c: Double, p: Option[Double], mt: String*) =
    MetricRow(
      id,
      w,
      Map[CollaborationMetric, Double](DISTINCT_COAUTHOR_COUNT -> c) ++
        p.map(PARTICIPATION_COEFFICIENT -> _),
      mt.toVector
    )

  // Researchers with a vector: a, b, c, d, f (not e).
  private val withVector = Set("a", "b", "c", "d", "f")
  private val rows = Vector(
    row("a", W1, 5, Some(0.1)),
    row("b", W1, 5, Some(0.9)),
    row("c", W1, 3, Some(0.9)),
    row("d", W1, 9, None),
    row("e", W1, 99, Some(1.0)),
    row("c", W2, 7, Some(0.2)),
    row("f", W2, 1, Some(0.5)),
    row("a", W2, 7, Some(0.5))
  )

  test("topN: value descending, ties by ascending ID, NaN never ranked") {
    assertEquals(
      SubsetSelection.topN(Vector("b" -> 1.0, "a" -> 1.0, "c" -> 2.0, "z" -> Double.NaN), 2),
      Vector("c" -> 2.0, "a" -> 1.0)
    )
  }

  test("researchers: forced first, then the top-N lists united round-robin by rank, capped") {
    // Lists (N = 2): W1/C: d9, a5, b5 (a < b), c3 -> [d, a]; W1/P (d has no P): b.9, c.9, a.1 ->
    // [b, c]; W2/C: a7, c7, f1 -> [a, c]; W2/P: a.5, f.5, c.2 -> [a, f]. Start {f}. Rank 1: d, b,
    // a (W2/P's a already in). Rank 2: W1/C a seen, W1/P c -> 5 = cap.
    val (sel, stats) = SubsetSelection
      .researchers(
        Vector("f"),
        withVector,
        rows,
        Vector(W1, W2),
        Vector(DISTINCT_COAUTHOR_COUNT, PARTICIPATION_COEFFICIENT),
        2,
        5
      )
      .fold(fail(_), identity)
    assertEquals(
      sel.map(s => s.entityId -> s.reason),
      Vector(
        "f" -> "known-answer",
        "d" -> s"top:$W1:DISTINCT_COAUTHOR_COUNT:rank=1",
        "b" -> s"top:$W1:PARTICIPATION_COEFFICIENT:rank=1",
        "a" -> s"top:$W2:DISTINCT_COAUTHOR_COUNT:rank=1",
        "c" -> s"top:$W1:PARTICIPATION_COEFFICIENT:rank=2"
      )
    )
    assert(sel.forall(_.documentType == VectorDocumentType.RESEARCHER_PROFILE))
    assertEquals(
      stats,
      Vector(
        ListStat("known-answer", 1, 1, 1),
        ListStat(s"top:$W1:DISTINCT_COAUTHOR_COUNT", 4, 2, 1),
        ListStat(s"top:$W1:PARTICIPATION_COEFFICIENT", 3, 2, 2),
        ListStat(s"top:$W2:DISTINCT_COAUTHOR_COUNT", 3, 2, 1),
        ListStat(s"top:$W2:PARTICIPATION_COEFFICIENT", 3, 2, 0)
      )
    )
    // e has the largest values but no vector; it is never selected.
    assert(!sel.exists(_.entityId == "e"))
  }

  test("researchers: the selection is deterministic regardless of input row order") {
    val args = (Vector(W1, W2), Vector(DISTINCT_COAUTHOR_COUNT, PARTICIPATION_COEFFICIENT))
    val a = SubsetSelection.researchers(Vector("f"), withVector, rows, args._1, args._2, 2, 5)
    val b =
      SubsetSelection.researchers(Vector("f"), withVector, rows.reverse, args._1, args._2, 2, 5)
    assertEquals(a, b)
  }

  test("researchers: forced entities without a vector, or more than the cap, are refused") {
    val metrics = Vector(DISTINCT_COAUTHOR_COUNT)
    assert(
      SubsetSelection
        .researchers(Vector("e"), withVector, rows, Vector(W1), metrics, 2, 5)
        .left
        .exists(_.contains("without a vector"))
    )
    assert(
      SubsetSelection
        .researchers(Vector("a", "b"), withVector, rows, Vector(W1), metrics, 2, 1)
        .left
        .exists(_.contains("exceed the cap"))
    )
  }

  test("communities: largest with a vector per window, round-robin across windows, capped") {
    // W1: k1 10, k2 10, k3 5, k4 50 (no vector) -> [k1, k2, k3]; W2: k5 99 (no vector), k3 8 ->
    // [k3]. Rank 1: k1, k3; rank 2: k2 -> cap 3.
    val sizes = Vector(
      CommunitySize("k1", W1, 10),
      CommunitySize("k2", W1, 10),
      CommunitySize("k3", W1, 5),
      CommunitySize("k4", W1, 50),
      CommunitySize("k5", W2, 99),
      CommunitySize("k3", W2, 8)
    )
    val (sel, stats) = SubsetSelection
      .communities(Vector(), Set("k1", "k2", "k3"), sizes, Vector(W1, W2), 3)
      .fold(fail(_), identity)
    assertEquals(
      sel.map(s => s.entityId -> s.reason),
      Vector(
        "k1" -> s"largest:$W1:rank=1",
        "k3" -> s"largest:$W2:rank=1",
        "k2" -> s"largest:$W1:rank=2"
      )
    )
    assertEquals(
      stats.drop(1),
      Vector(ListStat(s"largest:$W1", 3, 3, 2), ListStat(s"largest:$W2", 1, 1, 1))
    )
  }

  test("works: forced, then every M_r work, then representative works, until the budget") {
    // seen {w0}; M_r pass: f -> w1, w3 (sorted); d -> w1 seen, w2; b -> w9 has no vector. Then the
    // representative pass: f -> w5, w4 -> 6 = budget; d and b add nothing.
    val (sel, stats) = SubsetSelection
      .works(
        Vector("w0"),
        w => w != "w9",
        Vector("f", "d", "b"),
        Map("f" -> Vector("w3", "w1"), "d" -> Vector("w1", "w2"), "b" -> Vector("w9")),
        Map("f" -> Vector("w5", "w4"), "d" -> Vector("w2", "w6"), "b" -> Vector("w7")),
        6
      )
      .fold(fail(_), identity)
    assertEquals(
      sel.map(s => s.entityId -> s.reason),
      Vector(
        "w0" -> "known-answer",
        "w1" -> "max-team-work:f",
        "w3" -> "max-team-work:f",
        "w2" -> "max-team-work:d",
        "w5" -> "representative-work:f",
        "w4" -> "representative-work:f"
      )
    )
    assertEquals(
      stats,
      Vector(
        ListStat("known-answer", 1, 1, 1),
        ListStat("max-team-work", 4, 3, 3),
        ListStat("representative-work", 5, 2, 2)
      )
    )
  }

  test("works: a negative budget or forced works above the budget are refused") {
    assert(SubsetSelection.works(Vector(), _ => true, Vector(), Map(), Map(), -1).isLeft)
    assert(
      SubsetSelection
        .works(Vector("w1", "w2"), _ => true, Vector(), Map(), Map(), 1)
        .left
        .exists(_.contains("exceed the cap"))
    )
  }

  test("allOf: every entity, ascending, once") {
    assertEquals(
      SubsetSelection
        .allOf(VectorDocumentType.COLLABORATION_PATH, Vector("p2", "p1", "p2"))
        .map(_.entityId),
      Vector("p1", "p2")
    )
  }
