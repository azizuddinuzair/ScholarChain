package scholarchain.entityresolutionllm.evaluation

import scholarchain.core.model.MatchOutcome

/** What LLM adjudication did with one pair (no label).
  *
  * @param status
  *   ACCEPT, REJECT, ABSTAIN (valid responses), INVALID, UNAVAILABLE, or NOT_BUILT.
  * @param confidence
  *   the confidence of a valid response.
  * @param applied
  *   true when the response changed the outcome (a valid ACCEPT or REJECT at or above the policy's
  *   `llmMinConfidence`).
  */
final case class LlmResult(
    status: String,
    confidence: Option[Double],
    applied: Boolean,
    detail: String
)

/** One evaluated gold pair: the system decision before and after LLM adjudication and the label. */
final case class EvalRow(
    pairId: String,
    entityKind: String,
    pathBefore: String,
    outcomeBefore: MatchOutcome,
    pathAfter: String,
    outcomeAfter: MatchOutcome,
    llm: Option[LlmResult],
    label: GoldLabel
)

/** Label-by-outcome counts of one group of pairs.
  *
  * Positive class: MATCH. A pair is predicted positive when ACCEPTED, and predicted negative when
  * REJECTED or CONFLICT (a conflict never merges). UNRESOLVED is not a decision: it is its own
  * column and is left out of precision and recall. UNSURE labels are counted and reported but left
  * out of precision, recall, and F1.
  */
final case class Confusion(cells: Map[(GoldLabel, MatchOutcome), Int]):
  def count(l: GoldLabel, o: MatchOutcome): Int = cells.getOrElse((l, o), 0)

  private def neg(l: GoldLabel) = count(l, MatchOutcome.REJECTED) + count(l, MatchOutcome.CONFLICT)

  def tp: Int = count(GoldLabel.MATCH, MatchOutcome.ACCEPTED)
  def fp: Int = count(GoldLabel.NON_MATCH, MatchOutcome.ACCEPTED)
  def fn: Int = neg(GoldLabel.MATCH)
  def tn: Int = neg(GoldLabel.NON_MATCH)

  def labelled(l: GoldLabel): Int = MatchOutcome.values.map(count(l, _)).sum
  def decisive: Int = labelled(GoldLabel.MATCH) + labelled(GoldLabel.NON_MATCH)
  def unsure: Int = labelled(GoldLabel.UNSURE)
  def total: Int = decisive + unsure

  private def ratio(a: Int, b: Int): Option[Double] = Option.when(b > 0)(a.toDouble / b)

  def precision: Option[Double] = ratio(tp, tp + fp)

  /** Recall over the MATCH pairs the system decided (UNRESOLVED left out). */
  def recall: Option[Double] = ratio(tp, tp + fn)

  def f1: Option[Double] =
    for p <- precision; r <- recall if p + r > 0 yield 2 * p * r / (p + r)

  /** Recall over every MATCH pair, an UNRESOLVED MATCH counting as missed. */
  def endToEndRecall: Option[Double] = ratio(tp, labelled(GoldLabel.MATCH))

  /** Share of MATCH and NON_MATCH pairs that the system decides (not UNRESOLVED). */
  def coverage: Option[Double] =
    ratio(
      decisive - count(GoldLabel.MATCH, MatchOutcome.UNRESOLVED) -
        count(GoldLabel.NON_MATCH, MatchOutcome.UNRESOLVED),
      decisive
    )

  /** Share of all labelled pairs, UNSURE included, that the system decides. */
  def coverageAll: Option[Double] =
    ratio(total - GoldLabel.values.map(count(_, MatchOutcome.UNRESOLVED)).sum, total)

  def json: ujson.Obj =
    def num(o: Option[Double]): ujson.Value = o.fold[ujson.Value](ujson.Null)(ujson.Num(_))
    ujson.Obj(
      "pairs" -> total,
      "match" -> labelled(GoldLabel.MATCH),
      "nonMatch" -> labelled(GoldLabel.NON_MATCH),
      "unsure" -> unsure,
      "matrix" -> ujson.Obj.from(GoldLabel.values.toVector.map { l =>
        l.toString -> ujson.Obj.from(Metrics.Columns.map(o => o.toString -> ujson.Num(count(l, o))))
      }),
      "tp" -> tp,
      "fp" -> fp,
      "fn" -> fn,
      "tn" -> tn,
      "precision" -> num(precision),
      "recall" -> num(recall),
      "f1" -> num(f1),
      "endToEndRecall" -> num(endToEndRecall),
      "coverage" -> num(coverage),
      "coverageIncludingUnsure" -> num(coverageAll)
    )

object Metrics:

  val Columns: Vector[MatchOutcome] = Vector(
    MatchOutcome.ACCEPTED,
    MatchOutcome.REJECTED,
    MatchOutcome.CONFLICT,
    MatchOutcome.UNRESOLVED
  )

  def confusion(rows: Seq[EvalRow], after: Boolean): Confusion =
    Confusion(
      rows
        .groupBy(r => (r.label, if after then r.outcomeAfter else r.outcomeBefore))
        .view
        .mapValues(_.size)
        .toMap
    )

  /** Groups: all pairs, each entity kind, each match path, and each kind and path. The path is the
    * path before LLM adjudication for the before view and the path after it for the after view.
    */
  def groups(rows: Seq[EvalRow], after: Boolean): Vector[(String, Confusion)] =
    def path(r: EvalRow) = if after then r.pathAfter else r.pathBefore
    val byKind = rows.groupBy(_.entityKind).toVector.sortBy(_._1)
    val byPath = rows.groupBy(path).toVector.sortBy(_._1)
    val byBoth = rows.groupBy(r => (r.entityKind, path(r))).toVector.sortBy(_._1)
    Vector("all" -> confusion(rows, after)) ++
      byKind.map((k, rs) => s"kind=$k" -> confusion(rs, after)) ++
      byPath.map((p, rs) => s"path=$p" -> confusion(rs, after)) ++
      byBoth.map { case ((k, p), rs) => s"kind=$k,path=$p" -> confusion(rs, after) }

  /** LLM status by label, for the pairs that went to adjudication. */
  def llmTable(rows: Seq[EvalRow]): Map[(String, GoldLabel), Int] =
    rows
      .flatMap(r => r.llm.map(l => (l.status, r.label)))
      .groupBy(identity)
      .view
      .mapValues(_.size)
      .toMap

  /** Agreement of valid ACCEPT and REJECT responses with MATCH and NON_MATCH labels: (agree,
    * compared). With `appliedOnly`, only responses that changed the outcome count.
    */
  def llmAgreement(rows: Seq[EvalRow], appliedOnly: Boolean): (Int, Int) =
    val compared = rows.flatMap { r =>
      r.llm
        .filter(l => Set("ACCEPT", "REJECT").contains(l.status) && (!appliedOnly || l.applied))
        .filter(_ => r.label != GoldLabel.UNSURE)
        .map(l =>
          (l.status == "ACCEPT" && r.label == GoldLabel.MATCH) ||
            (l.status == "REJECT" && r.label == GoldLabel.NON_MATCH)
        )
    }
    (compared.count(identity), compared.size)
