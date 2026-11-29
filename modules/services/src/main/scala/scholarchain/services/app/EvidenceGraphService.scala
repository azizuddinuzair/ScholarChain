package scholarchain.services.app

import scala.collection.mutable

import scholarchain.core.api.*
import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.ids.IdFormats
import scholarchain.core.runtime.QueryEvidence
import scholarchain.core.storage.NeptuneRelType
import scholarchain.core.wire.SchemaVersions
import scholarchain.rag.runtime.retrieval.ValueText
import scholarchain.services.http.Response
import scholarchain.services.resilience.GuardedGraphStore
import scholarchain.storage.graph.{GraphNode, GraphRel, GraphStore}

/** The graph a service reads (the guarded port) and the graph run it holds.
  *
  * @param probe
  *   the graph port of the graph-query probe (same timeout, its own breaker); None uses `graph`.
  */
final case class GraphView(graph: GraphStore, graphRunId: String, probe: Option[GraphStore] = None)

/** Bounded neighbourhood exploration over the graph port's read templates only: T1/T8 to find the
  * node, T4 (`coauthors`) for COAUTHORED_WITH, and T9 (`institutions`) for AFFILIATED_WITH, each
  * call with the template result limit (`storage.neptune.maxResultLimit`) and the template timeout
  * of the guarded port.
  *
  * Breadth first from the node, one level per hop up to the request's depth (at most 3): each level
  * expands the previous level's researchers in discovery order, the edge types in request order,
  * and the template's own order (T4: joint publications descending, then ID; T9: ID). A node is
  * listed once, at its first (shortest) hop. Directions: COAUTHORED_WITH edges are stored once per
  * pair with the smaller ID as start; `out` keeps edges that start at the expanded node, `in` those
  * that end there, `both` all. AFFILIATED_WITH runs from a researcher to an institution, so it is
  * `out` only. Exploration stops as soon as `offset + limit + 1` neighbours are known, so the page
  * and whether another page exists are exact; the whole request must also finish within
  * `api.synchronousDeadlineMs` (504 otherwise). Pages continue through the opaque cursor, up to the
  * page offset `graphExploration.maxCursorOffset` (ruling R3): no cursor is issued, and no query
  * explored, beyond it.
  */
final class GraphExplorer(
    config: ScholarChainConfig,
    nowMs: () => Long = () => System.currentTimeMillis()
):
  private val templateLimit = config.storage.neptune.maxResultLimit
  private val maxCursorOffset = config.graphExploration.maxCursorOffset

  private def fields(n: GraphNode, edge: Option[GraphRel]): Map[String, String] =
    val edgeFields =
      edge.toVector.flatMap(e => e.properties.toVector.map((k, v) => s"edge.$k" -> ValueText.of(v)))
    (ValueText.fields(n).toVector ++ edgeFields)
      .filter((k, v) =>
        QueryEvidence.FieldNameForm.matches(k) && v.length <= QueryEvidence.MaxFieldValueChars
      )
      .sortBy(_._1)
      .take(NeighborsPage.MaxFields)
      .toMap

  /** The node by ID through T1 (researchers) or T8 (works); None when the graph has no such node.
    */
  def node(g: GraphStore, nodeId: String): Either[String, Option[GraphNode]] =
    if IdFormats.isResearcherId(nodeId) then g.researcherById(nodeId)
    else if IdFormats.isWorkId(nodeId) then g.workById(nodeId)
    else Right(None)

  def nodeView(n: GraphNode, graphRunId: String): GraphNodeView =
    GraphNodeView(SchemaVersions.GraphNodeView, n.id, n.label, fields(n, None), Some(graphRunId))

  private final case class Hit(node: GraphNode, edgeType: NeptuneRelType, edge: GraphRel)

  private def expand(
      g: GraphStore,
      u: String,
      q: NeighborsQuery,
      windowId: String
  ): Either[String, Vector[Hit]] =
    q.edgeTypes.foldLeft[Either[String, Vector[Hit]]](Right(Vector.empty)) { (acc, t) =>
      acc.flatMap { hits =>
        t match
          case NeptuneRelType.COAUTHORED_WITH if IdFormats.isResearcherId(u) =>
            g.coauthors(u, windowId, templateLimit).map { cs =>
              hits ++ cs
                .filter(h =>
                  q.direction match
                    case NeighborDirection.OUT  => h.edge.startId == u
                    case NeighborDirection.IN   => h.edge.endId == u
                    case NeighborDirection.BOTH => true
                )
                .map(h => Hit(h.coauthor, t, h.edge))
            }
          case NeptuneRelType.AFFILIATED_WITH
              if IdFormats.isResearcherId(u) && q.direction != NeighborDirection.IN =>
            g.institutions(u, templateLimit)
              .map(is => hits ++ is.map(h => Hit(h.institution, t, h.edge)))
          case _ => Right(hits)
      }
    }

  /** One page of the bounded neighbourhood of an existing node (see the class comment). A query
    * whose offset is above `graphExploration.maxCursorOffset` (or not a multiple of its limit) is
    * refused with 400 before any graph call, so no request keeps more than `maxCursorOffset + limit
    * + 1` neighbours in memory (ruling R3; `NeighborsQuery.parse` already refuses such a cursor,
    * this is the explorer's own bound). No cursor beyond that offset is ever issued.
    */
  def explore(g: GraphView, q: NeighborsQuery): Either[ApiProblem, NeighborsPage] =
    if q.offset < 0 || q.offset > maxCursorOffset || (q.offset > 0 && q.offset % q.limit != 0)
    then
      Left(
        ApiProblem(
          ApiErrorCode.INVALID_FIELD,
          s"cursor position is beyond the largest page offset ($maxCursorOffset)"
        )
      )
    else exploreBounded(g, q)

  private def exploreBounded(g: GraphView, q: NeighborsQuery): Either[ApiProblem, NeighborsPage] =
    val deadline = nowMs() + config.api.synchronousDeadlineMs
    val windowId = q.windowId.getOrElse(config.spark.allYearsWindowId)
    val need = q.offset.toLong + q.limit.toLong + 1L
    val visited = mutable.HashSet(q.nodeId)
    val found = mutable.ArrayBuffer.empty[NeighborView]
    var frontier = Vector(q.nodeId)
    var level = 0
    var failure: Option[ApiProblem] = None
    while failure.isEmpty && level < q.depth && found.size < need && frontier.nonEmpty do
      level += 1
      val next = mutable.ArrayBuffer.empty[String]
      val it = frontier.iterator
      while failure.isEmpty && found.size < need && it.hasNext do
        val u = it.next()
        if nowMs() > deadline then
          failure = Some(
            ApiProblem(ApiErrorCode.DOWNSTREAM_TIMEOUT, "graph exploration exceeded its deadline")
          )
        else
          expand(g.graph, u, q, windowId) match
            case Left(e)     => failure = Some(GuardedGraphStore.problem(e))
            case Right(hits) =>
              hits.iterator.takeWhile(_ => found.size < need).foreach { h =>
                if visited.add(h.node.id) then
                  found += NeighborView(
                    h.node.id,
                    h.node.label,
                    h.edgeType.toString,
                    level,
                    Option.when(level > 1)(u),
                    Option(h.edge.id).filter(id => id.trim.nonEmpty && id.length <= 256),
                    fields(h.node, Some(h.edge))
                  )
                  next += h.node.id
              }
      frontier = next.toVector
    failure.toLeft {
      val page = found.slice(q.offset, q.offset + q.limit).toVector
      val more = found.size > q.offset + q.limit
      NeighborsPage.of(
        q,
        Some(g.graphRunId),
        page,
        if more then NeighborsCursor.next(q, maxCursorOffset) else None
      )
    }

/** The evidence-graph-api application service: one evidence item, one graph node, and bounded
  * neighbourhoods. Evidence is stored per query (audit record plus bundle, keyed by query ID), so
  * `GET /v1/evidence/{evidenceId}` takes the query that cited it as the required `queryId` query
  * parameter; the claim's query ID is in every answer.
  */
final class EvidenceGraphService(
    config: ScholarChainConfig,
    graph: () => Either[ApiProblem, GraphView],
    audit: AuditReader,
    downstream: Downstream,
    explorer: GraphExplorer
):
  private val exploration =
    config.graphExploration.boundedBy(config.storage.neptune.maxResultLimit)
  private val windowIds = config.spark.windows.map(_.windowId).toSet

  private def invalid(m: String) = ApiProblem(ApiErrorCode.INVALID_FIELD, m)
  private def notFound(m: String) = ApiProblem(ApiErrorCode.NOT_FOUND, m)

  def evidence(
      evidenceId: String,
      query: Map[String, Vector[String]],
      traceId: String
  ): Either[ApiProblem, Response] =
    for
      _ <- Either.cond(
        evidenceId != null && IdFormats.EvidenceIdForm.matches(evidenceId),
        (),
        invalid("evidenceId must be an evidence ID (sc:evidence:<hex>)")
      )
      _ <- Either.cond(
        query.keySet.subsetOf(Set("queryId")),
        (),
        invalid("unknown query parameter")
      )
      q <- query.get("queryId") match
        case Some(Vector(q)) if ApiIds.isQueryId(q) => Right(q)
        case Some(Vector(_))                        => Left(invalid("queryId is malformed"))
        case Some(_)                                => Left(invalid("queryId is repeated"))
        case None                                   =>
          Left(
            invalid("the queryId query parameter (the query that cited the evidence) is required")
          )
      stored <- downstream
        .audit(audit, q, traceId)
        .flatMap(_.toRight(notFound("no query has this ID")))
      bundle <- stored.bundle.toRight(notFound("the query has no evidence"))
      item <- bundle.allEvidence
        .find(_.evidenceId == evidenceId)
        .toRight(notFound("the query's evidence has no item with this ID"))
      r <- Response.of(
        200,
        EvidenceView.of(item, Some(bundle.bundleId), config.api.evidenceExcerptChars)
      )
    yield r

  private def existing(g: GraphView, nodeId: String): Either[ApiProblem, GraphNode] =
    for
      _ <- Either.cond(
        nodeId != null && IdFormats.isEntityId(nodeId),
        (),
        invalid("nodeId must be an entity ID")
      )
      n <- explorer.node(g.graph, nodeId).left.map(GuardedGraphStore.problem)
      node <- n.toRight(notFound("the graph has no node with this ID"))
    yield node

  def node(nodeId: String, query: Map[String, Vector[String]]): Either[ApiProblem, Response] =
    for
      _ <- Either.cond(query.isEmpty, (), invalid("unknown query parameter"))
      g <- graph()
      n <- existing(g, nodeId)
      r <- Response.of(200, explorer.nodeView(n, g.graphRunId))
    yield r

  def neighbors(nodeId: String, query: Map[String, Vector[String]]): Either[ApiProblem, Response] =
    for
      q <- NeighborsQuery.parse(nodeId, query, exploration)
      _ <- q.windowId match
        case Some(w) if !windowIds.contains(w) =>
          Left(
            ApiProblem(ApiErrorCode.UNSUPPORTED_CONSTRAINT, "windowId is not a configured window")
          )
        case _ => Right(())
      g <- graph()
      _ <- existing(g, q.nodeId)
      page <- explorer.explore(g, q)
      r <- Response.of(200, page)
    yield r
