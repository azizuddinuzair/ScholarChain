package scholarchain.entityresolutionllm.evaluation

import scholarchain.core.model.MatchOutcome
import scholarchain.core.model.MatchOutcome.*

import ErrorAnalysis.Kind

/** Phase 16 error classes, on synthetic rows. */
class ErrorAnalysisSuite extends munit.FunSuite:

  import GoldLabel.*

  private def row(
      id: String,
      label: GoldLabel,
      after: MatchOutcome,
      path: String = "PROBABILISTIC",
      llm: Option[LlmResult] = None
  ): EvalRow =
    EvalRow(id, "RESEARCHER", path, UNRESOLVED, path, after, llm, label)

  private def cls(r: EvalRow, rc: String) = ErrorAnalysis.classify(r, rc)

  test("a NON_MATCH that is accepted is a FALSE_ACCEPT") {
    assertEquals(
      cls(row("a", NON_MATCH, ACCEPTED), "SCORE_AT_OR_ABOVE_ACCEPT"),
      Some(Kind.ERROR -> "FALSE_ACCEPT")
    )
  }

  test("a MATCH rejected on the LLM path is MATCH_REJECTED_BY_LLM") {
    val r = row(
      "a",
      MATCH,
      REJECTED,
      path = "LLM_ADJUDICATED",
      llm = Some(LlmResult("REJECT", Some(0.9), true, ""))
    )
    assertEquals(
      cls(r, "NAME_ONLY_EVIDENCE|SCORE_IN_LLM_BAND"),
      Some(Kind.ERROR -> "MATCH_REJECTED_BY_LLM")
    )
  }

  test("a MATCH in CONFLICT is classed by the conflicting identifier") {
    assertEquals(
      cls(row("a", MATCH, CONFLICT, path = "EXACT_ID"), "ID_CONFLICT:ORCID"),
      Some(Kind.ERROR -> "MATCH_CONFLICT_ID:ORCID")
    )
    assertEquals(
      cls(
        row("b", MATCH, CONFLICT),
        "ID_CONFLICT:DBLP_RECORD|ID_DISAGREEMENT_WITH_STRONG_EVIDENCE"
      ),
      Some(Kind.ERROR -> "MATCH_CONFLICT_ID:DBLP_RECORD")
    )
    assertEquals(
      cls(row("c", MATCH, CONFLICT), ""),
      Some(Kind.ERROR -> "MATCH_CONFLICT_ID:UNKNOWN")
    )
  }

  test("a MATCH rejected off the LLM path is classed by path and evidence") {
    assertEquals(
      cls(row("a", MATCH, REJECTED), "NAME_ONLY_EVIDENCE|SCORE_BELOW_REJECT"),
      Some(Kind.ERROR -> "MATCH_REJECTED_PROBABILISTIC:NAME_ONLY")
    )
    assertEquals(
      cls(row("b", MATCH, REJECTED), "ID_CONFLICT:DBLP_RECORD|SCORE_BELOW_REJECT"),
      Some(Kind.ERROR -> "MATCH_REJECTED_PROBABILISTIC:ID_CONFLICT_DBLP_RECORD")
    )
    assertEquals(
      cls(row("c", MATCH, REJECTED), "SCORE_BELOW_REJECT"),
      Some(Kind.ERROR -> "MATCH_REJECTED_PROBABILISTIC")
    )
    assertEquals(
      cls(
        row("d", MATCH, REJECTED, path = "DETERMINISTIC_BIBLIOGRAPHIC"),
        "DBLP_HOMONYM_NUMBERS_DIFFER"
      ),
      Some(Kind.ERROR -> "MATCH_REJECTED_DETERMINISTIC_BIBLIOGRAPHIC")
    )
  }

  test("UNRESOLVED decisive labels are coverage gaps, classed by why") {
    val abst = row(
      "a",
      MATCH,
      UNRESOLVED,
      path = "LLM_ADJUDICATED",
      llm = Some(LlmResult("ABSTAIN", Some(0.5), false, ""))
    )
    assertEquals(
      cls(abst, "SCORE_IN_LLM_BAND"),
      Some(Kind.COVERAGE_GAP -> "MATCH_UNRESOLVED:LLM_ABSTAIN")
    )
    assertEquals(
      cls(
        row("b", NON_MATCH, UNRESOLVED),
        "TITLE_ONLY_EVIDENCE|ID_CONFLICT:DBLP_RECORD|ID_DISAGREEMENT_BLOCKS_MERGE"
      ),
      Some(Kind.COVERAGE_GAP -> "NON_MATCH_UNRESOLVED:ID_DISAGREEMENT_BLOCKS_MERGE")
    )
    assertEquals(
      cls(row("c", MATCH, UNRESOLVED), "NAME_ONLY_EVIDENCE|SCORE_OUTSIDE_LLM_BAND"),
      Some(Kind.COVERAGE_GAP -> "MATCH_UNRESOLVED:OUTSIDE_LLM_BAND")
    )
  }

  test("correct decisions and UNSURE labels get no class") {
    assertEquals(cls(row("a", MATCH, ACCEPTED), ""), None)
    assertEquals(cls(row("b", NON_MATCH, REJECTED), ""), None)
    assertEquals(cls(row("c", NON_MATCH, CONFLICT), "ID_CONFLICT:ORCID"), None)
    assertEquals(cls(row("d", UNSURE, REJECTED), ""), None)
    assertEquals(cls(row("e", UNSURE, UNRESOLVED), ""), None)
  }

  test("top: largest class first, ties by name, examples in ID order and bounded") {
    val cs = ErrorAnalysis.classifyAll(
      Vector(
        row("z4", MATCH, CONFLICT) -> "ID_CONFLICT:DOI",
        row("z2", MATCH, CONFLICT) -> "ID_CONFLICT:DOI",
        row("z3", MATCH, CONFLICT) -> "ID_CONFLICT:DOI",
        row("z1", MATCH, CONFLICT) -> "ID_CONFLICT:DOI",
        row("y2", MATCH, CONFLICT) -> "ID_CONFLICT:ORCID",
        row("y1", NON_MATCH, ACCEPTED) -> "",
        row("x1", MATCH, UNRESOLVED) -> "SCORE_OUTSIDE_LLM_BAND"
      )
    )
    assertEquals(
      ErrorAnalysis.top(cs, Kind.ERROR, 3),
      Vector(
        ("MATCH_CONFLICT_ID:DOI", 4, Vector("z1", "z2", "z3")),
        ("FALSE_ACCEPT", 1, Vector("y1")),
        ("MATCH_CONFLICT_ID:ORCID", 1, Vector("y2"))
      )
    )
    assertEquals(
      ErrorAnalysis.top(cs, Kind.COVERAGE_GAP, 3),
      Vector(("MATCH_UNRESOLVED:OUTSIDE_LLM_BAND", 1, Vector("x1")))
    )
  }
