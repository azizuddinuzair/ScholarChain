package scholarchain.entityresolutionllm.runner

import scholarchain.core.model.{MatchEntityKind, MatchPath}
import scholarchain.entityresolutionllm.LlmTestSupport.Policy
import scholarchain.entityresolutionllm.io.Csv

class ReviewSamplingSuite extends munit.FunSuite:

  private def st(cell: String, w: Int = 1, path: MatchPath = MatchPath.PROBABILISTIC) =
    Stratum(MatchEntityKind.RESEARCHER, path, cell, w)

  test("bands follow the configured thresholds, with the boundaries in the upper band") {
    import ScoreBand.*
    val cases = Vector(
      0.0 -> B1_FAR_BELOW_REJECT,
      0.2999 -> B1_FAR_BELOW_REJECT,
      0.30 -> B2_JUST_BELOW_REJECT,
      0.3499 -> B2_JUST_BELOW_REJECT,
      0.35 -> B3_JUST_ABOVE_REJECT,
      0.40 -> B4_UNRESOLVED_BELOW_LLM_BAND,
      0.65 -> B5_LLM_BAND,
      0.8799 -> B5_LLM_BAND,
      // 0.93 - 0.05 is 0.8800000000000001 in binary floating point: test either side of it.
      0.8801 -> B6_JUST_BELOW_ACCEPT,
      Math.nextDown(0.93) -> B6_JUST_BELOW_ACCEPT,
      0.93 -> B7_JUST_ABOVE_ACCEPT,
      0.9799 -> B7_JUST_ABOVE_ACCEPT,
      0.9801 -> B8_FAR_ABOVE_ACCEPT,
      1.0 -> B8_FAR_ABOVE_ACCEPT
    )
    cases.foreach((s, b) => assertEquals(ReviewSampling.band(Policy, s), b, s"score $s"))
    assertEquals(
      ScoreBand.values.filter(_.weight == 3).toSet,
      Set(B2_JUST_BELOW_REJECT, B3_JUST_ABOVE_REJECT, B6_JUST_BELOW_ACCEPT, B7_JUST_ABOVE_ACCEPT)
    )
  }

  test("allocation: total budget, every stratum covered, never above its size, weights respected") {
    val strata = Map(
      st("A", 1) -> 10000L,
      st("B", 3) -> 10000L,
      st("C", 2) -> 10000L,
      st("D", 1) -> 2L,
      st("E", 3) -> 0L
    )
    val q = ReviewSampling.allocate(strata, 100)
    assertEquals(q.values.sum, 100)
    assertEquals(q(st("D", 1)), 2)
    assert(!q.contains(st("E", 3)))
    assert(q(st("B", 3)) > q(st("C", 2)) && q(st("C", 2)) > q(st("A", 1)), q.toString)
    assertEquals(ReviewSampling.allocate(Map(st("A") -> 5L, st("B") -> 7L), 100).values.sum, 12)
    val tiny = ReviewSampling.allocate((1 to 10).map(i => st(s"S$i") -> 100L).toMap, 4)
    assertEquals(tiny.values.sum, 4)
  }

  test("kind budgets: researcher share first, spare rows move to the other kind") {
    assertEquals(ReviewFiles.kindBudgets(300, 1000000, 100000), (180, 120))
    assertEquals(ReviewFiles.kindBudgets(300, 1000000, 50), (250, 50))
    assertEquals(ReviewFiles.kindBudgets(300, 100, 1000000), (100, 200))
    assertEquals(ReviewFiles.kindBudgets(300, 10, 20), (10, 20))
  }

  test("reservoir: uniform bottom-k by seeded priority, independent of input order") {
    val ids = (1 to 500).map(i => s"er-pair:$i")
    def sample(order: Seq[String], seed: Long) =
      val r = new StratifiedReservoir[String](seed, 20)
      order.foreach(id => r.offer(st("A"), id, id))
      (r.populations, r.take(st("A"), 10).map(_.pairId))
    val (pop, a) = sample(ids, 5L)
    assertEquals(pop(st("A")), 500L)
    assertEquals(sample(ids.reverse, 5L)._2, a)
    assertNotEquals(sample(ids, 6L)._2, a)
    val expected = ids.sortBy(id => ReviewSampling.priority(5L, id)).take(10)
    assertEquals(a, expected.toVector)
    assert(ids.forall(id => ReviewSampling.priority(5L, id) >= 0))
  }

  test("csv: quoting, formula guard, one physical line per record, round trip") {
    val cells =
      Vector("plain", "a,b", "say \"hi\"", "=SUM(A1)", "-1", "@x", "line\nbreak", " pad ", "")
    val line = Csv.row(cells)
    assert(!line.contains('\n'))
    assertEquals(
      Csv.parseRow(line),
      Vector("plain", "a,b", "say \"hi\"", "'=SUM(A1)", "'-1", "'@x", "line break", " pad ", "")
    )
  }
