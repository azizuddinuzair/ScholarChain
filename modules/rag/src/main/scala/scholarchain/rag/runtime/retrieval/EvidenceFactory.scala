package scholarchain.rag.runtime.retrieval

import scholarchain.core.model.{Provenance, SourceRef, SourceType}
import scholarchain.core.runtime.{
  GraphEvidenceRef,
  QueryEvidence,
  QueryEvidenceType,
  SemanticEvidenceRef,
  TemplateParameterHash
}
import scholarchain.core.storage.NeptuneValue
import scholarchain.core.wire.SchemaVersions
import scholarchain.rag.semantic.TextSafety
import scholarchain.storage.graph.{GraphNode, TemplateId}

/** Canonical strings of stored graph values: integers in decimal, doubles in plain notation with no
  * rounding ([[TextSafety.num]]), booleans as `true`/`false`, and strings as stored. Since
  * neptune-load-v2 there are no array values: `Researcher.nameKeys` is one string holding the keys
  * joined by `;` (core `NameKey.encodeList`), so it renders exactly as stored, the same text the v1
  * array rendering produced. Free-text strings (names, titles) are additionally passed through
  * [[TextSafety.clean]] by the callers that copy them.
  */
object ValueText:
  def of(v: NeptuneValue): String = v match
    case NeptuneValue.Str(s)     => s
    case NeptuneValue.IntV(i)    => i.toString
    case NeptuneValue.LongV(l)   => l.toString
    case NeptuneValue.DoubleV(d) => TextSafety.num(d)
    case NeptuneValue.BoolV(b)   => b.toString

  /** Every property of a node as canonical strings, without values longer than the evidence field
    * bound (those are named in `<name>Omitted` = `too-long` instead, so their absence is visible).
    */
  def fields(n: GraphNode, keep: String => Boolean = _ => true): Map[String, String] =
    n.properties.toVector
      .filter((k, _) => keep(k))
      .map((k, v) => k -> of(v))
      .flatMap((k, s) =>
        if s.length <= QueryEvidence.MaxFieldValueChars then Vector(k -> s)
        else Vector(s"${k}Omitted" -> "too-long")
      )
      .toMap

  /** A free-text graph string (name, title) cleaned of control and format characters and bounded to
    * the evidence field size.
    */
  def text(s: String): String = TextSafety.capped(s, QueryEvidence.MaxFieldValueChars)

/** Builds query-evidence-v1 items with their stable IDs.
  *
  * Graph items: the graph run, its policy version (the metric version), the window, the template ID
  * and the hash of its typed parameters. Provenance: the DBLP-derived graph run (source record =
  * the first subject; snapshot = the graph run that materialized the record; run = the graph run;
  * policy = the graph policy version).
  *
  * Semantic items: vector score, index, vector key, text key, embedding model version, text hash.
  * Provenance: the vector's source dataset and entity, and the embedding run.
  */
final class EvidenceFactory(val graphRunId: String, val graphPolicyVersion: String):
  def graph(
      evidenceType: QueryEvidenceType,
      subjects: Vector[String],
      fields: Map[String, String],
      windowId: Option[String],
      template: TemplateId,
      parameters: Map[String, String]
  ): Either[String, QueryEvidence] =
    val ref = GraphEvidenceRef(
      graphRunId,
      graphPolicyVersion,
      windowId,
      template.toString,
      TemplateParameterHash.of(template.toString, parameters)
    )
    val prov = Provenance(
      Vector(SourceRef(SourceType.DBLP, subjects.headOption.getOrElse(graphRunId), graphRunId)),
      graphRunId,
      Some(graphPolicyVersion),
      None,
      None,
      SchemaVersions.QueryEvidence
    )
    QueryEvidence
      .create(evidenceType, subjects, fields, Some(ref), None, None, prov)
      .left
      .map(es => s"$evidenceType evidence is invalid: " + es.map(_.message).mkString("; "))

  def semantic(
      subject: String,
      fields: Map[String, String],
      ref: SemanticEvidenceRef,
      text: String,
      sourceDataset: SourceType,
      embeddingRunId: String
  ): Either[String, QueryEvidence] =
    val prov = Provenance(
      Vector(SourceRef(sourceDataset, subject, embeddingRunId)),
      embeddingRunId,
      None,
      Some(ref.embeddingModelVersion),
      None,
      SchemaVersions.QueryEvidence
    )
    QueryEvidence
      .create(
        QueryEvidenceType.SEMANTIC_CONTEXT,
        Vector(subject),
        fields,
        None,
        Some(ref),
        Some(text),
        prov
      )
      .left
      .map(es => "SEMANTIC_CONTEXT evidence is invalid: " + es.map(_.message).mkString("; "))
