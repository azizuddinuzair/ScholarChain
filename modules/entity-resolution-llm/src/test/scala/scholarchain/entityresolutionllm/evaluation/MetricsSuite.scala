package scholarchain.entityresolutionllm.evaluation

import scholarchain.core.model.MatchOutcome
import scholarchain.core.model.MatchOutcome.*

/** Metric conventions of the gold-set evaluation, on synthetic rows. */
class MetricsSuite extends munit.FunSuite:

  private var n = 0
  private def row(
      label: GoldLabel,
      before: MatchOutcome,
      after: MatchOutcome = null,
      kind: String = "RESEARCHER",
      path: String = "PROBABILISTIC",
      llm: Option[LlmResult] = None
  ): EvalRow =
    n += 1
    val a = Option(after).getOrElse(before)
    EvalRow(
      s"p$n",
      kind,
      path,
      before,
      if llm.isDefined then "LLM_ADJUDICATED" else path,
      a,
      llm,
      label
    )

  import GoldLabel.*

  private val rows = Vector(
    row(MATCH, ACCEPTED),
    row(MATCH, ACCEPTED),
    row(MATCH, REJECTED),
    row(MATCH, CONFLICT, kind = "WORK", path = "EXACT_ID"),
    row(NON_MATCH, ACCEPTED),
    row(NON_MATCH, REJECTED),
    row(MATCH, UNRESOLVED, ACCEPTED, llm = Some(LlmResult("ACCEPT", Some(0.9), true, ""))),
    row(NON_MATCH, UNRESOLVED, UNRESOLVED, llm = Some(LlmResult("ACCEPT", Some(0.6), false, ""))),
    row(NON_MATCH, UNRESOLVED, UNRESOLVED, llm = Some(LlmResult("ABSTAIN", Some(0.5), false, ""))),
    row(UNSURE, ACCEPTED),
    row(UNSURE, UNRESOLVED)
  )

  test(
    "before LLM: UNRESOLVED and UNSURE are left out of precision and recall; CONFLICT is negative"
  ) {
    val c = Metrics.confusion(rows, after = false)
    assertEquals((c.tp, c.fp, c.fn, c.tn), (2, 1, 2, 1))
    assertEquals(c.precision, Some(2.0 / 3))
    assertEquals(c.recall, Some(0.5))
    assertEqualsDouble(c.f1.get, 2 * (2.0 / 3) * 0.5 / (2.0 / 3 + 0.5), 1e-12)
    assertEquals(c.endToEndRecall, Some(2.0 / 5))
    assertEquals(c.coverage, Some(6.0 / 9))
    assertEquals(c.coverageAll, Some(7.0 / 11))
    assertEquals(c.unsure, 2)
    assertEquals(c.count(NON_MATCH, UNRESOLVED), 2)
  }

  test("after LLM: an applied ACCEPT becomes a decision; a low-confidence one stays UNRESOLVED") {
    val c = Metrics.confusion(rows, after = true)
    assertEquals((c.tp, c.fp, c.fn, c.tn), (3, 1, 2, 1))
    assertEquals(c.coverage, Some(7.0 / 9))
  }

  test("groups: all, per kind, per path (after view uses the path after LLM)") {
    val names = Metrics.groups(rows, after = true).map(_._1)
    assert(names.contains("all"))
    assert(names.contains("kind=WORK"))
    assert(names.contains("path=LLM_ADJUDICATED"))
    assert(names.contains("kind=WORK,path=EXACT_ID"))
    assert(!Metrics.groups(rows, after = false).map(_._1).contains("path=LLM_ADJUDICATED"))
  }

  test("LLM agreement counts valid ACCEPT/REJECT against MATCH/NON_MATCH") {
    assertEquals(Metrics.llmAgreement(rows, appliedOnly = false), (1, 2))
    assertEquals(Metrics.llmAgreement(rows, appliedOnly = true), (1, 1))
    assertEquals(Metrics.llmTable(rows).get(("ABSTAIN", NON_MATCH)), Some(1))
  }

  test("empty denominators give no value, not zero") {
    val c = Metrics.confusion(Vector(row(UNSURE, ACCEPTED)), after = false)
    assertEquals(c.precision, None)
    assertEquals(c.recall, None)
    assertEquals(c.f1, None)
    assertEquals(c.coverage, None)
  }
