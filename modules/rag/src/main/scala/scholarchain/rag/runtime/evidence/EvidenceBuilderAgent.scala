package scholarchain.rag.runtime.evidence

import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.ids.EvidenceBundleId
import scholarchain.core.model.{Provenance, SourceRef, SourceType}
import scholarchain.core.runtime.{QueryEvidence, QueryEvidenceBundle, QueryEvidenceType}
import scholarchain.core.wire.SchemaVersions
import scholarchain.rag.runtime.prompt.DataBlock
import scholarchain.rag.semantic.TextSafety

/** Renders a bundle as delimited DATA for a model prompt (evidence-render-v1). Two blocks, graph
  * evidence first, then semantic context; one JSON object per line. Every string, including
  * retrieved text, titles, and names, is JSON-escaped with `<`, `>`, and `&` escaped
  * ([[DataBlock.json]]), so nothing inside the data can close a block or start an instruction line.
  * Retrieved text is also cleaned of control and format characters. Rendering never adds any
  * instruction text; the calling stage's prompt explains the blocks.
  */
object EvidenceRenderer:
  val Version: String = "evidence-render-v1"
  val GraphTag: String = "graph_evidence"
  val SemanticTag: String = "semantic_context"

  def line(e: QueryEvidence): String =
    val fields = ujson.Obj.from(e.fields.toVector.sortBy(_._1).map((k, v) => k -> ujson.Str(v)))
    val base = ujson.Obj(
      "evidenceId" -> e.evidenceId,
      "evidenceType" -> e.evidenceType.toString,
      "subjectIds" -> ujson.Arr.from(e.subjectIds.map(ujson.Str(_)))
    )
    e.graph.foreach { g =>
      base("windowId") = g.windowId.fold[ujson.Value](ujson.Null)(ujson.Str(_))
      base("templateId") = g.templateId
      base("graphRunId") = g.graphRunId
      base("metricVersion") = g.graphPolicyVersion
    }
    e.semantic.foreach { s =>
      base("index") = s.index
      base("score") = s.score
      base("describesWindowId") = s.windowId
    }
    base("fields") = fields
    e.text.foreach(t => base("text") = TextSafety.clean(t))
    DataBlock.json(base)

  /** The rendered text of the two sections. */
  def render(graph: Vector[QueryEvidence], semantic: Vector[QueryEvidence]): String =
    def block(tag: String, xs: Vector[QueryEvidence]) =
      (s"<$tag>" +: xs.map(line) :+ s"</$tag>").mkString("\n")
    block(GraphTag, graph) + "\n" + block(SemanticTag, semantic)

/** The built bundle and what the builder decided. */
final case class BuiltBundle(bundle: QueryEvidenceBundle, renderedChars: Int, latencyMs: Long)

/** EvidenceBuilderAgent: assembles one bounded query-evidence-bundle-v1.
  *
  *   - Deterministic graph evidence and semantic context are separate sections; graph items keep
  *     their retrieval order, semantic items are ordered by score descending, then vector key.
  *     Duplicate evidence IDs are kept once (first occurrence).
  *   - Size: the rendered bundle ([[EvidenceRenderer]]) is estimated at `ceil(chars /
  *     charsPerToken)` tokens and must fit `contextTokenBudget`.
  *   - Truncation order truncation-v1 (deterministic, recorded in `droppedEvidenceIds` in the order
  *     applied): first semantic items, lowest score first; then graph items by type, in the order
  *     WORK, COAUTHOR_EDGE, COMMUNITY_RECORD, METRIC_RECORD, PATH, IDENTITY_RESOLUTION, within a
  *     type the last-retrieved first.
  */
final class EvidenceBuilderAgent(
    contextTokenBudget: Int,
    charsPerToken: Int,
    clockMs: () => Long = () => System.nanoTime() / 1000000L
):
  require(contextTokenBudget >= 1 && charsPerToken >= 1)
  import EvidenceBuilderAgent.*

  def estimateTokens(chars: Long): Int =
    if chars <= 0 then 0 else ((chars - 1) / charsPerToken + 1).toInt

  def build(
      queryId: String,
      graphRunId: String,
      graphPolicyVersion: String,
      graphEvidence: Vector[QueryEvidence],
      semanticEvidence: Vector[QueryEvidence],
      queryEmbeddingInputType: Option[EmbeddingInputType]
  ): Either[String, BuiltBundle] =
    val t0 = clockMs()
    val seen = scala.collection.mutable.HashSet.empty[String]
    val graph = graphEvidence.filter(e => seen.add(e.evidenceId))
    val semantic = semanticEvidence
      .filter(e => seen.add(e.evidenceId))
      .sortBy(e =>
        (-e.semantic.map(_.score).getOrElse(0.0), e.semantic.map(_.vectorKey).getOrElse(""))
      )
    val lengths =
      (graph ++ semantic).map(e => e.evidenceId -> (EvidenceRenderer.line(e).length + 1)).toMap
    val overhead = EvidenceRenderer.render(Vector.empty, Vector.empty).length
    val order = dropOrder(graph, semantic)
    var total = overhead.toLong + lengths.values.map(_.toLong).sum
    val dropped = Vector.newBuilder[String]
    val it = order.iterator
    while estimateTokens(total) > contextTokenBudget && it.hasNext do
      val id = it.next()
      total -= lengths(id)
      dropped += id
    val gone = dropped.result()
    val goneSet = gone.toSet
    val keptGraph = graph.filterNot(e => goneSet.contains(e.evidenceId))
    val keptSemantic = semantic.filterNot(e => goneSet.contains(e.evidenceId))
    val rendered = EvidenceRenderer.render(keptGraph, keptSemantic)
    val tokens = estimateTokens(rendered.length.toLong)
    val kept = keptGraph ++ keptSemantic
    val sources = SourceRef.canonical(kept.flatMap(_.provenance.sources)) match
      case Vector() => Vector(SourceRef(SourceType.DBLP, queryId, graphRunId))
      case xs       => xs
    val bundle = QueryEvidenceBundle(
      SchemaVersions.QueryEvidenceBundle,
      EvidenceBundleId.of(queryId, kept.map(_.evidenceId)),
      queryId,
      graphRunId,
      keptGraph,
      keptSemantic,
      if keptSemantic.nonEmpty then queryEmbeddingInputType else None,
      contextTokenBudget,
      tokens,
      TruncationPolicyVersion,
      gone,
      Provenance(
        sources,
        graphRunId,
        Some(graphPolicyVersion),
        None,
        None,
        SchemaVersions.QueryEvidenceBundle
      )
    )
    if tokens > contextTokenBudget then
      Left(s"the evidence bundle cannot fit contextTokenBudget $contextTokenBudget")
    else
      QueryEvidenceBundle.validate(bundle) match
        case Vector() => Right(BuiltBundle(bundle, rendered.length, clockMs() - t0))
        case es       => Left("evidence bundle is invalid: " + es.map(_.message).mkString("; "))

object EvidenceBuilderAgent:
  val TruncationPolicyVersion: String = "truncation-v1"

  /** Graph types in the order they are dropped (first dropped first). */
  val GraphDropOrder: Vector[QueryEvidenceType] = Vector(
    QueryEvidenceType.WORK,
    QueryEvidenceType.COAUTHOR_EDGE,
    QueryEvidenceType.COMMUNITY_RECORD,
    QueryEvidenceType.METRIC_RECORD,
    QueryEvidenceType.PATH,
    QueryEvidenceType.IDENTITY_RESOLUTION
  )

  /** Evidence IDs in truncation-v1 order. `semantic` is already ordered best first. */
  def dropOrder(graph: Vector[QueryEvidence], semantic: Vector[QueryEvidence]): Vector[String] =
    semantic.reverse.map(_.evidenceId) ++
      GraphDropOrder.flatMap(t => graph.filter(_.evidenceType == t).reverse.map(_.evidenceId))
