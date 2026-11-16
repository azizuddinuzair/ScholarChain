package scholarchain.entityresolution.scoring

import scholarchain.core.ids.StableHash
import scholarchain.core.model.{MatchEntityKind, MatchRefKind, SourceRef}

/** The stable candidate-pair ID of entity-resolution evaluation: `er-pair:<64 hex>`, with
  * {{{
  * hex = StableHash.hash("scholarchain:er-candidate-pair",
  *   Seq(entityKind, sourceKind, sourceId, targetKind, targetId, n) ++ records)
  * }}}
  * where `records` are the pair's source records as `DATASET:sourceRecordId`, distinct and sorted,
  * and `n` is their number.
  *
  * The source records are part of the ID because typed endpoints alone do not always name one
  * comparison: a WORK target ID such as `doi:10.1109/x` is shared by every record that carries that
  * DOI (a DBLP record and an OpenAlex record, for example), and `modules/hadoop` writes one
  * candidate per compared record pair. For mention pairs the records follow from the mention IDs,
  * so they add nothing there.
  *
  * No snapshot, run, policy, score, or clock is an input, so the same comparison keeps its ID
  * across runs, snapshots, and policy versions. Review queues, the human gold labels, and the
  * dev/test split (a stable hash of this ID, gold-label rule in `CLAUDE.md`) refer to pairs by it.
  * Pure.
  */
object CandidatePairId:

  val Prefix = "er-pair:"

  private val Form = "er-pair:[0-9a-f]{64}".r

  def of(
      entityKind: MatchEntityKind,
      sourceKind: MatchRefKind,
      sourceId: String,
      targetKind: MatchRefKind,
      targetId: String,
      sources: Seq[SourceRef]
  ): String =
    val records = sources.map(s => s"${s.dataset}:${s.sourceRecordId}").distinct.sorted
    Prefix + StableHash.hash(
      "scholarchain:er-candidate-pair",
      Seq(
        entityKind.toString,
        sourceKind.toString,
        sourceId,
        targetKind.toString,
        targetId,
        records.size.toString
      ) ++ records
    )

  def of(d: PairDecision): String =
    of(d.entityKind, d.sourceKind, d.sourceId, d.targetKind, d.targetId, d.sources)

  def of(e: PairEvidence): String =
    of(e.entityKind, e.sourceKind, e.sourceId, e.targetKind, e.targetId, e.sources)

  def isValid(s: String): Boolean = s != null && Form.matches(s)
