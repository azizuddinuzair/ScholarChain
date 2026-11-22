package scholarchain.core.runtime

import upickle.default.ReadWriter

import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.ids.{EvidenceBundleId, IdFormats, StableHash, TextHash}
import scholarchain.core.model.Provenance
import scholarchain.core.storage.{VectorMetadataContract, VectorMetadataV2Contract}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** Kinds of query evidence (Phase 9). Every type but SEMANTIC_CONTEXT is deterministic graph
  * evidence read through a graph template; SEMANTIC_CONTEXT is vector-retrieved context, which
  * never supplies a count, path, identity, or metric.
  */
enum QueryEvidenceType derives ReadWriter:
  case METRIC_RECORD, COAUTHOR_EDGE, PATH, COMMUNITY_RECORD, WORK, IDENTITY_RESOLUTION,
    SEMANTIC_CONTEXT

  def isGraph: Boolean = this != QueryEvidenceType.SEMANTIC_CONTEXT

  /** Graph evidence that belongs to one graph window (its `windowId` is required). */
  def windowed: Boolean = this match
    case QueryEvidenceType.METRIC_RECORD | QueryEvidenceType.COAUTHOR_EDGE |
        QueryEvidenceType.PATH | QueryEvidenceType.COMMUNITY_RECORD =>
      true
    case _ => false

/** Where a graph evidence item came from: the graph run, its policy version (the metric version),
  * the window, and the template call (template ID plus the hash of its typed parameters,
  * [[TemplateParameterHash]]).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class GraphEvidenceRef(
    graphRunId: String,
    graphPolicyVersion: String,
    windowId: Option[String],
    templateId: String,
    parameterHash: String
) derives ReadWriter

/** Where a semantic evidence item came from: the vector score, the index, the vector key, the text
  * object key (never a bucket), the embedding model version, and the text hash.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class SemanticEvidenceRef(
    score: Double,
    index: String,
    vectorKey: String,
    textKey: String,
    embeddingModelVersion: String,
    textHash: String,
    windowId: String
) derives ReadWriter

/** One evidence item of a query (query-evidence-v1).
  *
  * @param evidenceId
  *   `QueryEvidenceId.of(evidenceType, subjectIds, sourceVersion, QueryEvidence.contentHash(e))`,
  *   where `sourceVersion` is the graph run ID (graph items) or the embedding model version
  *   (semantic items). Validation recomputes it.
  * @param subjectIds
  *   the entities the item is about, order kept: one researcher for METRIC_RECORD, the two
  *   endpoints for COAUTHOR_EDGE, every researcher in path order for PATH (source first), the
  *   community for COMMUNITY_RECORD, the work for WORK, the candidates for IDENTITY_RESOLUTION, the
  *   described entity for SEMANTIC_CONTEXT.
  * @param fields
  *   the exact stored values, as canonical strings, by field name. Claim assertions cite these
  *   names; the verifier compares assertion values with them. PATH items carry `hopCount`.
  * @param text
  *   retrieved text (SEMANTIC_CONTEXT only): data, never instructions. When present its `TextHash`
  *   equals `semantic.textHash`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryEvidence(
    schemaVersion: String,
    evidenceId: String,
    evidenceType: QueryEvidenceType,
    subjectIds: Vector[String],
    fields: Map[String, String],
    graph: Option[GraphEvidenceRef],
    semantic: Option[SemanticEvidenceRef],
    text: Option[String],
    provenance: Provenance
) derives ReadWriter

/** `sha256:<hex>` of a template call: `StableHash.hash("scholarchain:template-parameters",
  * Seq(templateId, n, k1, v1, ..., kn, vn))` over the parameters sorted by name. Equal calls give
  * equal hashes, so evidence from the same template call is recognisable across runs.
  */
object TemplateParameterHash:
  def of(templateId: String, parameters: Map[String, String]): String =
    val kv = parameters.toVector.sortBy(_._1).flatMap((k, v) => Vector(k, v))
    "sha256:" + StableHash.hash(
      "scholarchain:template-parameters",
      Seq(templateId, parameters.size.toString) ++ kv
    )

/** Query evidence IDs: `sc:evidence:<hash>`, `hash = StableHash.hash("scholarchain:query-evidence",
  * Seq(evidenceType, sourceVersion, contentHash, n, subject1, ..., subjectn))`. Same form as
  * evidence-v2 IDs (so they fit the EvidenceBundle table's sort key), different tag (so the two
  * kinds never collide). Subject order is kept, because a path's order is part of its meaning.
  */
object QueryEvidenceId:
  def of(
      evidenceType: QueryEvidenceType,
      subjectIds: Seq[String],
      sourceVersion: String,
      contentHash: String
  ): String =
    "sc:evidence:" + StableHash.hash(
      "scholarchain:query-evidence",
      Seq(evidenceType.toString, sourceVersion, contentHash, subjectIds.size.toString) ++
        subjectIds
    )

object QueryEvidence:
  given WireContract[QueryEvidence] =
    WireContract("QueryEvidence", SchemaVersions.QueryEvidence, true, validate)

  val MaxFields: Int = 64
  val MaxFieldValueChars: Int = 1024
  val MaxSubjects: Int = 101
  val MaxTextChars: Int = 8000

  /** Field names: a letter, then letters, digits, `_`, `.`, `-`; at most 64 characters. */
  val FieldNameForm: scala.util.matching.Regex = "[A-Za-z][A-Za-z0-9_.\\-]{0,63}".r

  /** Template IDs: upper-case letters, digits, and `_` (for example
    * `T3_METRICS_BY_RESEARCHER_AND_WINDOW`).
    */
  val TemplateIdForm: scala.util.matching.Regex = "[A-Z][A-Z0-9_]{0,63}".r

  /** The source version hashed into the evidence ID. */
  def sourceVersion(e: QueryEvidence): String =
    e.graph.map(_.graphRunId).orElse(e.semantic.map(_.embeddingModelVersion)).getOrElse("")

  /** `sha256:<hex>` over everything the item asserts except the score (a query-dependent
    * measurement): window, template call, vector and text keys, text hash, and the sorted fields.
    */
  def contentHash(
      graph: Option[GraphEvidenceRef],
      semantic: Option[SemanticEvidenceRef],
      fields: Map[String, String]
  ): String =
    val g = graph.toVector.flatMap(r =>
      Vector("graph", r.graphPolicyVersion, r.windowId.getOrElse(""), r.templateId, r.parameterHash)
    )
    val s = semantic.toVector.flatMap(r =>
      Vector("semantic", r.index, r.vectorKey, r.textKey, r.textHash, r.windowId)
    )
    val kv = fields.toVector.sortBy(_._1).flatMap((k, v) => Vector(k, v))
    "sha256:" + StableHash.hash(
      "scholarchain:query-evidence-content",
      g ++ s ++ (fields.size.toString +: kv)
    )

  /** The evidence ID the item must carry. */
  def expectedId(e: QueryEvidence): String =
    QueryEvidenceId.of(
      e.evidenceType,
      e.subjectIds,
      sourceVersion(e),
      contentHash(e.graph, e.semantic, e.fields)
    )

  /** Builds an item with its computed evidence ID. */
  def create(
      evidenceType: QueryEvidenceType,
      subjectIds: Vector[String],
      fields: Map[String, String],
      graph: Option[GraphEvidenceRef],
      semantic: Option[SemanticEvidenceRef],
      text: Option[String],
      provenance: Provenance
  ): Either[Vector[ValidationError], QueryEvidence] =
    val draft = QueryEvidence(
      SchemaVersions.QueryEvidence,
      "",
      evidenceType,
      subjectIds,
      fields,
      graph,
      semantic,
      text,
      provenance
    )
    val e = draft.copy(evidenceId = expectedId(draft))
    val errors = validate(e)
    if errors.isEmpty then Right(e) else Left(errors)

  def validate(e: QueryEvidence): Vector[ValidationError] =
    val c = Checks("QueryEvidence")
    c.schema(e.schemaVersion, SchemaVersions.QueryEvidence)
    c.provenance(e.schemaVersion, e.provenance)
    c.matches("evidenceId", e.evidenceId, "evidence ID", IdFormats.EvidenceIdForm)
    if e.evidenceType == null then c.add(BlankField("evidenceType"))
    if e.subjectIds == null || e.fields == null || e.graph == null || e.semantic == null ||
      e.text == null
    then
      c.add(BlankField("subjectIds/fields/graph/semantic/text"))
      return c.result
    c.require(
      e.subjectIds.nonEmpty && e.subjectIds.size <= MaxSubjects,
      "subjectIds",
      s"must list 1 to $MaxSubjects entities"
    )
    e.subjectIds.zipWithIndex.foreach((s, i) => c.entityId(s"subjectIds[$i]", s))
    c.require(e.fields.size <= MaxFields, "fields", s"at most $MaxFields fields")
    e.fields.foreach { (k, v) =>
      c.require(k != null && FieldNameForm.matches(k), "fields", s"field name '$k' is malformed")
      c.require(
        v != null && v.length <= MaxFieldValueChars,
        s"fields.$k",
        s"must be a string of at most $MaxFieldValueChars characters"
      )
    }
    if e.evidenceType != null then
      if e.evidenceType.isGraph then
        c.require(e.graph.isDefined, "graph", s"${e.evidenceType} needs a graph reference")
        c.require(e.semantic.isEmpty, "semantic", "graph evidence has no semantic reference")
        c.require(e.text.isEmpty, "text", "graph evidence carries no retrieved text")
      else
        c.require(e.semantic.isDefined, "semantic", "SEMANTIC_CONTEXT needs a semantic reference")
        c.require(e.graph.isEmpty, "graph", "semantic evidence has no graph reference")
        c.require(e.subjectIds.size == 1, "subjectIds", "SEMANTIC_CONTEXT describes one entity")
      e.graph.foreach { g =>
        c.matches("graph.graphRunId", g.graphRunId, "run ID", IdFormats.RunIdForm)
        c.matches(
          "graph.graphPolicyVersion",
          g.graphPolicyVersion,
          "policy version",
          IdFormats.IdentityVersion.r
        )
        c.matches("graph.templateId", g.templateId, "template ID", TemplateIdForm)
        c.matches("graph.parameterHash", g.parameterHash, "sha256 hash", IdFormats.TextHashForm)
        if g.windowId == null then c.add(BlankField("graph.windowId"))
        else
          g.windowId.foreach(c.windowId("graph.windowId", _))
          if e.evidenceType.windowed then
            c.require(g.windowId.isDefined, "graph.windowId", s"${e.evidenceType} needs a window")
          if e.provenance != null then
            c.require(
              e.provenance.runId == g.graphRunId,
              "provenance.runId",
              "must be the graph run ID"
            )
      }
      e.semantic.foreach { s =>
        c.require(
          !s.score.isNaN && !s.score.isInfinite && s.score >= -1.0 && s.score <= 1.0,
          "semantic.score",
          "must be a cosine score in [-1, 1]"
        )
        c.matches("semantic.index", s.index, "index name", VectorMetadataContract.IndexNameForm)
        c.matches("semantic.vectorKey", s.vectorKey, "vector key", IdFormats.VectorKeyForm)
        c.addAll(
          VectorMetadataV2Contract.validateTextKey(s.textKey, Some(s.index), s.textHash, Set.empty)
        )
        c.nonBlank("semantic.embeddingModelVersion", s.embeddingModelVersion)
        c.matches("semantic.textHash", s.textHash, "text hash", IdFormats.TextHashForm)
        c.windowId("semantic.windowId", s.windowId)
        e.text.foreach { t =>
          c.require(t.length <= MaxTextChars, "text", s"at most $MaxTextChars characters")
          c.require(TextHash.of(t) == s.textHash, "text", "its hash must equal semantic.textHash")
        }
      }
      e.evidenceType match
        case QueryEvidenceType.METRIC_RECORD =>
          c.require(e.subjectIds.size == 1, "subjectIds", "METRIC_RECORD is about one researcher")
          e.subjectIds.headOption.foreach(c.researcherId("subjectIds[0]", _))
        case QueryEvidenceType.COAUTHOR_EDGE =>
          c.require(e.subjectIds.size == 2, "subjectIds", "COAUTHOR_EDGE has two endpoints")
          e.subjectIds.zipWithIndex.foreach((s, i) => c.researcherId(s"subjectIds[$i]", s))
        case QueryEvidenceType.PATH =>
          c.require(e.subjectIds.size >= 2, "subjectIds", "PATH lists at least two researchers")
          e.subjectIds.zipWithIndex.foreach((s, i) => c.researcherId(s"subjectIds[$i]", s))
          c.require(
            e.subjectIds.distinct.size == e.subjectIds.size,
            "subjectIds",
            "a path visits each researcher once"
          )
          c.require(
            e.fields.get("hopCount").contains((e.subjectIds.size - 1).toString),
            "fields.hopCount",
            "must equal the number of hops (subjects - 1)"
          )
        case _ => ()
    val base = c.result
    if base.isEmpty then
      val expected = expectedId(e)
      if expected != e.evidenceId then
        Vector(StableIdMismatch("evidenceId", e.evidenceId, expected))
      else base
    else base

/** The bounded evidence of one query (query-evidence-bundle-v1). Deterministic graph evidence and
  * semantic context are separate sections.
  *
  * @param bundleId
  *   `EvidenceBundleId.of(queryId, every evidence ID of both sections)`.
  * @param graphRunId
  *   the graph run every graph item comes from.
  * @param queryEmbeddingInputType
  *   the Voyage input type used to embed the question; required when semantic evidence is present.
  * @param contextTokenBudget
  *   the configured budget (`retrieval.contextTokenBudget`); `estimatedTokens` is at most it.
  * @param truncationPolicyVersion
  *   the version of the deterministic truncation order the builder applied.
  * @param droppedEvidenceIds
  *   evidence dropped to fit the budget, in the order it was dropped; never also kept.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryEvidenceBundle(
    schemaVersion: String,
    bundleId: String,
    queryId: String,
    graphRunId: String,
    graphEvidence: Vector[QueryEvidence],
    semanticEvidence: Vector[QueryEvidence],
    queryEmbeddingInputType: Option[EmbeddingInputType],
    contextTokenBudget: Int,
    estimatedTokens: Int,
    truncationPolicyVersion: String,
    droppedEvidenceIds: Vector[String],
    provenance: Provenance
) derives ReadWriter:
  def allEvidence: Vector[QueryEvidence] = graphEvidence ++ semanticEvidence
  def byId: Map[String, QueryEvidence] = allEvidence.map(e => e.evidenceId -> e).toMap

object QueryEvidenceBundle:
  given WireContract[QueryEvidenceBundle] =
    WireContract("QueryEvidenceBundle", SchemaVersions.QueryEvidenceBundle, true, validate)

  def validate(b: QueryEvidenceBundle): Vector[ValidationError] =
    val c = Checks("QueryEvidenceBundle")
    c.schema(b.schemaVersion, SchemaVersions.QueryEvidenceBundle)
    c.provenance(b.schemaVersion, b.provenance)
    c.token("queryId", b.queryId)
    c.matches("graphRunId", b.graphRunId, "run ID", IdFormats.RunIdForm)
    c.matches(
      "truncationPolicyVersion",
      b.truncationPolicyVersion,
      "version",
      IdFormats.IdentityVersion.r
    )
    if b.graphEvidence == null || b.semanticEvidence == null || b.droppedEvidenceIds == null ||
      b.queryEmbeddingInputType == null
    then
      c.add(BlankField("graphEvidence/semanticEvidence/droppedEvidenceIds/queryEmbeddingInputType"))
      return c.result
    b.graphEvidence.zipWithIndex.foreach { (e, i) =>
      if e == null then c.add(BlankField(s"graphEvidence[$i]"))
      else
        validateItem(c, s"graphEvidence[$i]", e)
        c.require(
          e.evidenceType != null && e.evidenceType.isGraph,
          s"graphEvidence[$i]",
          "the graph section holds graph evidence only"
        )
        e.graph.foreach(g =>
          c.require(
            g.graphRunId == b.graphRunId,
            s"graphEvidence[$i].graph.graphRunId",
            "must be the bundle's graph run"
          )
        )
    }
    b.semanticEvidence.zipWithIndex.foreach { (e, i) =>
      if e == null then c.add(BlankField(s"semanticEvidence[$i]"))
      else
        validateItem(c, s"semanticEvidence[$i]", e)
        c.require(
          e.evidenceType == QueryEvidenceType.SEMANTIC_CONTEXT,
          s"semanticEvidence[$i]",
          "the semantic section holds SEMANTIC_CONTEXT only"
        )
    }
    c.require(
      b.semanticEvidence.isEmpty || b.queryEmbeddingInputType.isDefined,
      "queryEmbeddingInputType",
      "required when semantic evidence is present"
    )
    val all = b.allEvidence.filter(_ != null)
    val ids = all.map(_.evidenceId)
    c.require(ids.distinct.size == ids.size, "evidence", "duplicate evidenceId")
    b.droppedEvidenceIds.foreach(
      c.matches("droppedEvidenceIds", _, "evidence ID", IdFormats.EvidenceIdForm)
    )
    c.require(
      b.droppedEvidenceIds.distinct.size == b.droppedEvidenceIds.size &&
        b.droppedEvidenceIds.forall(d => !ids.contains(d)),
      "droppedEvidenceIds",
      "must be distinct and not kept in the bundle"
    )
    c.require(b.contextTokenBudget >= 1, "contextTokenBudget", "must be >= 1")
    c.require(
      b.estimatedTokens >= 0 && b.estimatedTokens <= b.contextTokenBudget,
      "estimatedTokens",
      "must be in [0, contextTokenBudget]"
    )
    c.matches("bundleId", b.bundleId, "evidence bundle ID", IdFormats.EvidenceBundleIdForm)
    if b.queryId != null && IdFormats.EvidenceBundleIdForm.matches(String.valueOf(b.bundleId)) then
      val expected = EvidenceBundleId.of(b.queryId, ids)
      if expected != b.bundleId then c.add(StableIdMismatch("bundleId", b.bundleId, expected))
    c.result

  private def validateItem(c: Checks, field: String, e: QueryEvidence): Unit =
    QueryEvidence.validate(e).foreach(err => c.add(InvalidField(field, err.message)))
