package scholarchain.entityresolutionllm.evaluation

import scholarchain.core.model.MatchOutcome

/** Phase 16 error classes of the gold-set evaluation (test code only; gold-label rule in
  * `CLAUDE.md`). Pure and deterministic. A class is assigned from the label, the system outcome
  * after LLM adjudication, the path after it, the LLM status, and the ER run's recorded reason
  * codes.
  *
  * Errors are decisive labels that the system decided wrongly:
  *   - `FALSE_ACCEPT`: NON_MATCH, ACCEPTED.
  *   - `MATCH_REJECTED_BY_LLM`: MATCH, REJECTED on the LLM_ADJUDICATED path.
  *   - `MATCH_CONFLICT_ID:<type>`: MATCH, CONFLICT, where `<type>` is the identifier named by the
  *     first `ID_CONFLICT:` reason code (`UNKNOWN` when none).
  *   - `MATCH_REJECTED_<path>[:<evidence>]`: MATCH, REJECTED on another path. `<evidence>` is
  *     `NAME_ONLY` or `TITLE_ONLY` when that evidence code was recorded, otherwise
  *     `ID_CONFLICT_<type>` when an identifier conflict was recorded, otherwise absent.
  *
  * Coverage gaps are decisive labels left UNRESOLVED (not counted in precision or recall):
  *   - `<LABEL>_UNRESOLVED:LLM_<status>` when LLM adjudication ran (ABSTAIN, INVALID,
  *     low-confidence ACCEPT or REJECT, UNAVAILABLE, NOT_BUILT).
  *   - `<LABEL>_UNRESOLVED:ID_DISAGREEMENT_BLOCKS_MERGE`, `:OUTSIDE_LLM_BAND`, or `:OTHER`
  *     otherwise.
  *
  * Correct decisions and UNSURE labels get no class.
  */
object ErrorAnalysis:

  enum Kind:
    case ERROR, COVERAGE_GAP

  final case class Classified(row: EvalRow, kind: Kind, errorClass: String)

  private def codes(reasonCodes: String): Vector[String] =
    reasonCodes.split('|').toVector.map(_.trim).filter(_.nonEmpty)

  private def idConflict(cs: Vector[String]): Option[String] =
    cs.collectFirst { case c if c.startsWith("ID_CONFLICT:") => c.stripPrefix("ID_CONFLICT:") }

  def classify(r: EvalRow, reasonCodes: String): Option[(Kind, String)] =
    val cs = codes(reasonCodes)
    import GoldLabel.*
    import MatchOutcome.*
    (r.label, r.outcomeAfter) match
      case (NON_MATCH, ACCEPTED) => Some(Kind.ERROR -> "FALSE_ACCEPT")
      case (MATCH, REJECTED) if r.pathAfter == "LLM_ADJUDICATED" =>
        Some(Kind.ERROR -> "MATCH_REJECTED_BY_LLM")
      case (MATCH, CONFLICT) =>
        Some(Kind.ERROR -> s"MATCH_CONFLICT_ID:${idConflict(cs).getOrElse("UNKNOWN")}")
      case (MATCH, REJECTED) =>
        val evidence =
          if cs.contains("NAME_ONLY_EVIDENCE") then Some("NAME_ONLY")
          else if cs.contains("TITLE_ONLY_EVIDENCE") then Some("TITLE_ONLY")
          else idConflict(cs).map("ID_CONFLICT_" + _)
        Some(Kind.ERROR -> (s"MATCH_REJECTED_${r.pathAfter}" + evidence.fold("")(":" + _)))
      case (l @ (MATCH | NON_MATCH), UNRESOLVED) =>
        val why = r.llm match
          case Some(x) => s"LLM_${x.status}"
          case None    =>
            if cs.contains("ID_DISAGREEMENT_BLOCKS_MERGE") then "ID_DISAGREEMENT_BLOCKS_MERGE"
            else if cs.contains("SCORE_OUTSIDE_LLM_BAND") then "OUTSIDE_LLM_BAND"
            else "OTHER"
        Some(Kind.COVERAGE_GAP -> s"${l}_UNRESOLVED:$why")
      case _ => None

  def classifyAll(rows: Seq[(EvalRow, String)]): Vector[Classified] =
    rows.toVector.flatMap((r, rc) => classify(r, rc).map((k, c) => Classified(r, k, c)))

  /** Classes of one kind, largest first (ties by class name), each with its count and the first
    * `examples` candidate-pair IDs in ID order.
    */
  def top(cs: Seq[Classified], kind: Kind, examples: Int): Vector[(String, Int, Vector[String])] =
    cs.filter(_.kind == kind)
      .groupBy(_.errorClass)
      .toVector
      .map((c, v) => (c, v.size, v.map(_.row.pairId).sorted.take(examples).toVector))
      .sortBy((c, n, _) => (-n, c))
