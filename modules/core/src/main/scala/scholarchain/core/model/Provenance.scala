package scholarchain.core.model

import upickle.default.ReadWriter

/** One source record a data record was read from or derived from.
  *
  * @param dataset
  *   source dataset.
  * @param sourceRecordId
  *   identifier of the source record in that dataset (for example a DBLP key, an ORCID iD, or an
  *   OpenAlex ID). For aggregates (edges, metrics), the stable ID of the aggregate key (for example
  *   the researcher ID or the coauthor edge ID), so the record can be located in its run output.
  * @param snapshot
  *   dataset snapshot or release label (for example "2026-11-01").
  */
@upickle.implicits.allowUnknownKeys(false)
final case class SourceRef(
    dataset: SourceType,
    sourceRecordId: String,
    snapshot: String
) derives ReadWriter

object SourceRef:
  /** Canonical order of source references: by dataset name, then source record ID, then snapshot.
    */
  given Ordering[SourceRef] =
    Ordering.by((r: SourceRef) => (r.dataset.toString, r.sourceRecordId, r.snapshot))

  /** Distinct references in canonical order. Validation requires `Provenance.sources` in this form,
    * so the same set of sources always has the same wire form.
    */
  def canonical(refs: Seq[SourceRef]): Vector[SourceRef] = refs.distinct.sorted.toVector

/** Provenance carried by every data record.
  *
  * @param sources
  *   every source record the record was read from or derived from: non-empty, distinct, and in
  *   canonical order ([[SourceRef.canonical]]). A record read from one source lists one reference;
  *   a record merged from several sources (for example a researcher resolved from a DBLP person and
  *   an ORCID record) lists every one, each with its own dataset snapshot.
  * @param runId
  *   stable run ID (`sc:run:<64 hex>`) of the pipeline run that produced the record.
  * @param policyVersion
  *   entity-resolution, graph, or fusion policy version, when a policy shaped the record.
  * @param modelVersion
  *   model identifier/version, when a model produced or influenced the record.
  * @param promptVersion
  *   prompt version, when an LLM prompt produced or influenced the record.
  * @param schemaVersion
  *   schema version of the record this provenance describes. Validation requires it to equal the
  *   enclosing record's `schemaVersion`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class Provenance(
    sources: Vector[SourceRef],
    runId: String,
    policyVersion: Option[String],
    modelVersion: Option[String],
    promptVersion: Option[String],
    schemaVersion: String
) derives ReadWriter

/** Inclusive year window used by every time-aware metric and graph. Validation rejects
  * `startYear > endYear`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class TimeWindow(startYear: Int, endYear: Int) derives ReadWriter:
  def contains(year: Int): Boolean = year >= startYear && year <= endYear

  /** Label used in hash inputs and file partitions, for example "2016-2020". */
  def label: String = s"$startYear-$endYear"
