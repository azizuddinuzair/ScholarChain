package scholarchain.rag.runtime.retrieval

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{QueryEvidence, QueryEvidenceBundle, QueryEvidenceType}
import scholarchain.storage.graph.{RankMetric, TemplateId}

/** One position of a secondary ordering.
  *
  * @param position
  *   1-based position in the secondary ordering.
  * @param value
  *   the stored value of the ordering's property, copied verbatim from the cited evidence field
  *   (`fields(property)`); None when the record holds no value for it.
  * @param primaryRank
  *   the researcher's position in the primary ranking (the cited record's `rank` field).
  * @param evidenceId
  *   the METRIC_RECORD evidence (the primary ranking row) the value is read from.
  */
final case class OrderedPosition(
    position: Int,
    researcherId: String,
    value: Option[String],
    primaryRank: Int,
    evidenceId: String
)

/** A secondary ordering of the primary result set (the RANK_RESEARCHERS top `k`) by one allowlisted
  * metric. It never changes who is in the set; it only re-orders it. Every position cites the
  * METRIC_RECORD evidence it was read from.
  */
final case class SecondaryOrdering(
    version: String,
    metric: CollaborationMetric,
    property: String,
    windowId: String,
    tieBreakRule: String,
    positions: Vector[OrderedPosition]
):
  def evidenceIds: Vector[String] = positions.map(_.evidenceId)

/** Deterministic secondary orderings (secondary-ordering-v1), computed in code over retrieved
  * values; no model is involved, and no value is computed (each value is the stored string).
  *
  * Order: researchers with a stored value first, by value descending (exact decimal comparison of
  * the stored canonical string); ties by primary rank ascending, then researcher ID ascending.
  * Researchers without a stored value come last, by primary rank ascending, then researcher ID.
  */
object SecondaryOrdering:
  val Version: String = "secondary-ordering-v1"

  val TieBreakRule: String =
    "value descending (exact decimal); ties by primary rank ascending, then researcher ID " +
      "ascending; researchers without a stored value last, by primary rank, then researcher ID"

  /** The primary ranking rows of `metric` in `windowId`: T7 METRIC_RECORD items, in rank order. */
  def primaryRows(
      evidence: Vector[QueryEvidence],
      metric: CollaborationMetric,
      windowId: String
  ): Vector[QueryEvidence] =
    evidence
      .filter(e =>
        e.evidenceType == QueryEvidenceType.METRIC_RECORD &&
          e.graph.exists(g =>
            g.templateId == TemplateId.T7_TOP_RESEARCHERS.toString && g.windowId.contains(windowId)
          ) &&
          e.fields.get("rankMetric").contains(metric.toString)
      )
      .distinctBy(_.evidenceId)
      .sortBy(e =>
        (e.fields.get("rank").flatMap(_.toIntOption).getOrElse(Int.MaxValue), e.evidenceId)
      )

  /** Orders the primary rows by `metric`. Fails closed (Left) when the metric has no stored
    * property, a row lacks its rank or researcher ID, or a stored value is not a decimal.
    */
  def order(
      metric: CollaborationMetric,
      windowId: String,
      rows: Vector[QueryEvidence]
  ): Either[String, SecondaryOrdering] =
    RankMetric.of(metric) match
      case None     => Left(s"$metric has no stored per-researcher value to order by")
      case Some(rm) =>
        val parsed = rows.map { e =>
          for
            rank <- e.fields.get("rank").flatMap(_.toIntOption).toRight(s"${e.evidenceId}: no rank")
            rid <- e.fields.get("researcherId").toRight(s"${e.evidenceId}: no researcherId")
            value <- e.fields.get(rm.property) match
              case None    => Right(None)
              case Some(s) =>
                scala.util
                  .Try(BigDecimal(s))
                  .toOption
                  .map(d => Some(s -> d))
                  .toRight(s"${e.evidenceId}: ${rm.property} '$s' is not a decimal")
          yield (rid, rank, value, e.evidenceId)
        }
        parsed.collectFirst { case Left(err) => err } match
          case Some(err) => Left(err)
          case None      =>
            val ok = parsed.collect { case Right(x) => x }
            val (withValue, without) = ok.partition(_._3.isDefined)
            val sortedWith = withValue.sortWith { (a, b) =>
              val (va, vb) = (a._3.get._2, b._3.get._2)
              if va != vb then va > vb
              else if a._2 != b._2 then a._2 < b._2
              else a._1 < b._1
            }
            val sortedWithout = without.sortBy(x => (x._2, x._1))
            val positions = (sortedWith ++ sortedWithout).zipWithIndex.map {
              case ((rid, rank, value, eid), i) =>
                OrderedPosition(i + 1, rid, value.map(_._1), rank, eid)
            }
            Right(
              SecondaryOrdering(Version, metric, rm.property, windowId, TieBreakRule, positions)
            )

  /** Keeps the orderings whose every cited METRIC_RECORD survived into the bundle's graph section.
    * An ordering with a cited record missing (dropped by truncation) is withdrawn as a whole, with
    * a note, because a partial order would misstate the positions.
    */
  def restrictToBundle(
      orderings: Vector[SecondaryOrdering],
      bundle: QueryEvidenceBundle
  ): (Vector[SecondaryOrdering], Vector[RetrievalNote]) =
    val metricIds = bundle.graphEvidence
      .filter(_.evidenceType == QueryEvidenceType.METRIC_RECORD)
      .map(_.evidenceId)
      .toSet
    val (kept, withdrawn) = orderings.partition(_.evidenceIds.forall(metricIds.contains))
    val notes = withdrawn.map(o =>
      RetrievalNote(
        NoteCode.ORDERING_WITHDRAWN_EVIDENCE_TRUNCATED,
        s"the secondary ordering by ${o.metric} was withdrawn: some of its cited metric records " +
          "did not fit the evidence bundle",
        o.positions.map(_.researcherId)
      )
    )
    (kept, notes)
