package scholarchain.core.api

import java.nio.charset.StandardCharsets
import java.util.Base64

import upickle.default.ReadWriter

import scholarchain.core.config.GraphExplorationConfig
import scholarchain.core.ids.{IdFormats, StableHash}
import scholarchain.core.runtime.QueryEvidence
import scholarchain.core.storage.{NeptuneLabel, NeptuneRelType}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** Hard bounds of graph exploration from the course spec (`depth=1..3`, `limit=1..200`). The
  * configured bounds (`graphExploration`) lie within them.
  */
object GraphApiBounds:
  val MaxDepth: Int = 3
  val MaxLimit: Int = 200

  /** Hard ceiling of a cursor's page offset. The effective bound is the configured
    * `graphExploration.maxCursorOffset`, which lies in [1, this].
    */
  val MaxOffset: Int = 1000000

/** Direction of a neighbors request: `in`, `out`, or `both` (default). */
enum NeighborDirection(val wireName: String):
  case IN extends NeighborDirection("in")
  case OUT extends NeighborDirection("out")
  case BOTH extends NeighborDirection("both")

object NeighborDirection:
  def fromWireName(s: String): Option[NeighborDirection] = values.find(_.wireName == s)

  given ReadWriter[NeighborDirection] = upickle.default
    .readwriter[String]
    .bimap[NeighborDirection](
      _.wireName,
      s =>
        fromWireName(s)
          .getOrElse(throw IllegalArgumentException("direction must be in, out, or both"))
    )

/** A validated, bounded neighbors request (`GET /v1/graph/nodes/{nodeId}/neighbors`). Built only by
  * [[NeighborsQuery.parse]], so every instance a route holds is within the configured bounds and
  * the edge-type allowlist.
  *
  * @param offset
  *   the page start, decoded from the cursor (0 without one).
  */
final case class NeighborsQuery(
    nodeId: String,
    direction: NeighborDirection,
    depth: Int,
    limit: Int,
    edgeTypes: Vector[NeptuneRelType],
    windowId: Option[String],
    offset: Int
)

object NeighborsQuery:
  /** The accepted query parameters. */
  val Parameters: Set[String] =
    Set("direction", "depth", "limit", "edgeTypes", "windowId", "cursor")

  private def invalid(msg: String) = Left(ApiProblem(ApiErrorCode.INVALID_FIELD, msg))
  private def unsupported(msg: String) = Left(ApiProblem(ApiErrorCode.UNSUPPORTED_CONSTRAINT, msg))

  /** A whole number parameter: absent gives `default`; outside the hard bound [1, `hard`] is 400;
    * above the configured bound `max` is 422.
    */
  private def bounded(
      name: String,
      value: Option[String],
      default: Int,
      hard: Int,
      max: Int
  ): Either[ApiProblem, Int] =
    value match
      case None    => Right(default)
      case Some(s) =>
        s.trim.toIntOption match
          case None                         => invalid(s"$name must be a whole number")
          case Some(n) if n < 1 || n > hard => invalid(s"$name must be in [1, $hard]")
          case Some(n) if n > max           => unsupported(s"$name: at most $max is supported")
          case Some(n)                      => Right(n)

  /** Parses and bounds a neighbors request. `params` holds every value given for each query
    * parameter name. An unknown or repeated parameter, a malformed node ID or value, a depth or
    * limit outside the hard bounds, an unknown edge type, or a cursor that does not belong to this
    * request is INVALID_FIELD (400); a depth or limit above the configured bound, or a known edge
    * type outside the allowlist, is UNSUPPORTED_CONSTRAINT (422). Messages never echo values.
    *
    * Cursor rule (Phase 10 Session B repair 02, ruling R3): a cursor is accepted only when its
    * binding matches this request (node, direction, depth, limit, edge types, window) and its
    * offset is a position the service could have issued for it: a positive multiple of the
    * request's limit, at most `limits.maxCursorOffset`. Anything else is INVALID_FIELD (400). The
    * binding is public, so a client can compute a cursor for any offset; the offset checks, not the
    * binding, bound the work.
    */
  def parse(
      nodeId: String,
      params: Map[String, Vector[String]],
      limits: GraphExplorationConfig
  ): Either[ApiProblem, NeighborsQuery] =
    val unknown = params.keySet.diff(Parameters)
    val repeated = params.collect { case (k, vs) if vs.size > 1 => k }
    def one(name: String): Option[String] = params.get(name).flatMap(_.headOption)
    if nodeId == null || !IdFormats.isEntityId(nodeId) then invalid("nodeId must be an entity ID")
    else if unknown.nonEmpty then invalid("unknown query parameter")
    else if repeated.nonEmpty then invalid("a query parameter is repeated")
    else
      for
        direction <- one("direction") match
          case None    => Right(NeighborDirection.BOTH)
          case Some(s) =>
            NeighborDirection
              .fromWireName(s.trim)
              .toRight(
                ApiProblem(ApiErrorCode.INVALID_FIELD, "direction must be in, out, or both")
              )
        depth <- bounded(
          "depth",
          one("depth"),
          limits.defaultDepth,
          GraphApiBounds.MaxDepth,
          limits.maxDepth
        )
        limit <- bounded(
          "limit",
          one("limit"),
          limits.defaultLimit,
          GraphApiBounds.MaxLimit,
          limits.maxLimit
        )
        edgeTypes <- one("edgeTypes") match
          case None    => Right(limits.edgeTypes)
          case Some(s) =>
            val names = s.split(",", -1).toVector.map(_.trim)
            val parsed = names.map(n => NeptuneRelType.values.find(_.toString == n))
            if names.exists(_.isEmpty) || parsed.contains(None) then
              invalid("edgeTypes must be a comma-separated list of known edge types")
            else if names.distinct.size != names.size then invalid("edgeTypes must be distinct")
            else if parsed.flatten.exists(t => !limits.edgeTypes.contains(t)) then
              unsupported(
                "edgeTypes: only " + limits.edgeTypes.map(_.toString).mkString(", ") +
                  " are supported"
              )
            else Right(parsed.flatten)
        windowId <- one("windowId") match
          case None                                         => Right(None)
          case Some(w) if IdFormats.WindowIdForm.matches(w) => Right(Some(w))
          case Some(_) => invalid("windowId must be a window ID (lower-case letters, digits, '-')")
        query = NeighborsQuery(nodeId, direction, depth, limit, edgeTypes, windowId, 0)
        offset <- one("cursor") match
          case None    => Right(0)
          case Some(c) =>
            NeighborsCursor.decode(c, query) match
              case None => invalid("cursor does not belong to this request")
              case Some(o) if o < 1 || o % limit != 0 =>
                invalid("cursor position does not belong to this request's pages")
              case Some(o) if o > limits.maxCursorOffset =>
                invalid(
                  s"cursor position is beyond the largest page offset (${limits.maxCursorOffset})"
                )
              case Some(o) => Right(o)
      yield query.copy(offset = offset)

/** Opaque page cursors of a neighbors request: `n1.` + base64url (no padding) of
  * `<offset>.<binding>`, where the binding is the first 32 hex digits of
  * `StableHash.hash("scholarchain:neighbors-cursor", Seq(nodeId, direction, depth, limit, edge
  * types, windowId, offset))`. A cursor decodes only for the request it was issued for (same node,
  * direction, depth, limit, edge types, and window), so it cannot widen a request. It is a binding,
  * not a secret: it carries nothing but the offset.
  */
object NeighborsCursor:
  val Prefix: String = "n1."

  /** Cursor text: the prefix and base64url characters, at most 64 characters. */
  val Form: scala.util.matching.Regex = "n1\\.[A-Za-z0-9_\\-]{1,61}".r

  private def binding(q: NeighborsQuery, offset: Int): String =
    StableHash
      .hash(
        "scholarchain:neighbors-cursor",
        Seq(
          q.nodeId,
          q.direction.wireName,
          q.depth.toString,
          q.limit.toString,
          q.edgeTypes.map(_.toString).mkString(","),
          q.windowId.getOrElse(""),
          offset.toString
        )
      )
      .take(32)

  def encode(q: NeighborsQuery, offset: Int): String =
    val payload = s"$offset.${binding(q, offset)}"
    Prefix + Base64.getUrlEncoder.withoutPadding.encodeToString(
      payload.getBytes(StandardCharsets.UTF_8)
    )

  /** The cursor of the page after `q`'s (offset `q.offset + q.limit`), or None when that offset is
    * above `maxCursorOffset` (`graphExploration.maxCursorOffset`), so the service never issues a
    * cursor that [[NeighborsQuery.parse]] would refuse. Call it only when more neighbors exist.
    */
  def next(q: NeighborsQuery, maxCursorOffset: Int): Option[String] =
    val offset = q.offset.toLong + q.limit
    Option.when(offset <= maxCursorOffset)(encode(q, offset.toInt))

  /** The offset of `cursor` when it was issued for `q` (offset fields ignored); None otherwise. */
  def decode(cursor: String, q: NeighborsQuery): Option[Int] =
    if cursor == null || !Form.matches(cursor) then None
    else
      val text =
        try
          Some(
            String(Base64.getUrlDecoder.decode(cursor.drop(Prefix.length)), StandardCharsets.UTF_8)
          )
        catch case _: IllegalArgumentException => None
      text.flatMap { t =>
        t.split('.') match
          case Array(o, b) =>
            o.toIntOption
              .filter(n => n >= 0 && n <= GraphApiBounds.MaxOffset && o == n.toString)
              .filter(n => b == binding(q, n))
          case _ => None
      }

/** One neighbor in a page.
  *
  * @param nodeLabel
  *   the node's graph label (a [[NeptuneLabel]] name).
  * @param edgeType
  *   the edge type that reached it (a [[NeptuneRelType]] name).
  * @param hops
  *   distance from the requested node, in [1, the request's depth].
  * @param viaNodeId
  *   the predecessor on the way (None for a direct neighbor).
  * @param edgeId
  *   the stored edge ID, when the edge has one.
  * @param fields
  *   the stored values shown for the node or edge, as canonical strings.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class NeighborView(
    nodeId: String,
    nodeLabel: String,
    edgeType: String,
    hops: Int,
    viaNodeId: Option[String],
    edgeId: Option[String],
    fields: Map[String, String]
) derives ReadWriter

/** One page of a neighbors request (neighbors-page-v1): the bounded request as applied and at most
  * `limit` neighbors; `nextCursor` continues the same request.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class NeighborsPage(
    schemaVersion: String,
    nodeId: String,
    direction: NeighborDirection,
    depth: Int,
    limit: Int,
    edgeTypes: Vector[String],
    windowId: Option[String],
    graphRunId: Option[String],
    neighbors: Vector[NeighborView],
    nextCursor: Option[String]
) derives ReadWriter

object NeighborsPage:
  given WireContract[NeighborsPage] =
    WireContract("NeighborsPage", SchemaVersions.NeighborsPage, false, validate)

  /** Largest fields map of one neighbor or node. */
  val MaxFields: Int = 32

  private val Labels: Set[String] = NeptuneLabel.values.map(_.toString).toSet
  private val EdgeTypes: Set[String] = NeptuneRelType.values.map(_.toString).toSet

  def of(
      q: NeighborsQuery,
      graphRunId: Option[String],
      neighbors: Vector[NeighborView],
      nextCursor: Option[String]
  ): NeighborsPage =
    NeighborsPage(
      SchemaVersions.NeighborsPage,
      q.nodeId,
      q.direction,
      q.depth,
      q.limit,
      q.edgeTypes.map(_.toString),
      q.windowId,
      graphRunId,
      neighbors,
      nextCursor
    )

  private[api] def checkFields(c: Checks, f: String, fields: Map[String, String]): Unit =
    c.require(fields.size <= MaxFields, f, s"at most $MaxFields fields")
    fields.foreach { (k, v) =>
      c.require(
        k != null && QueryEvidence.FieldNameForm.matches(k),
        f,
        "has a malformed field name"
      )
      c.require(
        v != null && v.length <= QueryEvidence.MaxFieldValueChars,
        f,
        s"values are at most ${QueryEvidence.MaxFieldValueChars} characters"
      )
    }

  def validate(p: NeighborsPage): Vector[ValidationError] =
    val c = Checks("NeighborsPage")
    c.schema(p.schemaVersion, SchemaVersions.NeighborsPage)
    c.entityId("nodeId", p.nodeId)
    if p.direction == null then c.add(BlankField("direction"))
    c.require(
      p.depth >= 1 && p.depth <= GraphApiBounds.MaxDepth,
      "depth",
      s"must be in [1, ${GraphApiBounds.MaxDepth}]"
    )
    c.require(
      p.limit >= 1 && p.limit <= GraphApiBounds.MaxLimit,
      "limit",
      s"must be in [1, ${GraphApiBounds.MaxLimit}]"
    )
    if p.edgeTypes == null || p.windowId == null || p.graphRunId == null || p.neighbors == null ||
      p.nextCursor == null
    then
      c.add(BlankField("a field is JVM null"))
      return c.result
    c.require(
      p.edgeTypes.nonEmpty && p.edgeTypes.forall(EdgeTypes.contains) &&
        p.edgeTypes.distinct.size == p.edgeTypes.size,
      "edgeTypes",
      "must be distinct known edge types"
    )
    p.windowId.foreach(c.windowId("windowId", _))
    p.graphRunId.foreach(c.matches("graphRunId", _, "run ID", IdFormats.RunIdForm))
    p.nextCursor.foreach(c.matches("nextCursor", _, "cursor", NeighborsCursor.Form))
    c.require(p.neighbors.size <= p.limit, "neighbors", "at most limit neighbors")
    p.neighbors.zipWithIndex.foreach { (n, i) =>
      val f = s"neighbors[$i]"
      if n == null || n.viaNodeId == null || n.edgeId == null || n.fields == null then
        c.add(BlankField(f))
      else
        c.entityId(s"$f.nodeId", n.nodeId)
        c.require(Labels.contains(n.nodeLabel), s"$f.nodeLabel", "must be a graph label")
        c.require(p.edgeTypes.contains(n.edgeType), s"$f.edgeType", "must be a requested edge type")
        c.require(n.hops >= 1 && n.hops <= p.depth, s"$f.hops", "must be in [1, depth]")
        n.viaNodeId.foreach(c.entityId(s"$f.viaNodeId", _))
        c.require(n.hops == 1 || n.viaNodeId.isDefined, s"$f.viaNodeId", "required beyond one hop")
        c.require(
          n.hops > 1 || n.viaNodeId.isEmpty,
          s"$f.viaNodeId",
          "absent for a direct neighbor"
        )
        n.edgeId.foreach(e =>
          c.require(e.trim.nonEmpty && e.length <= 256, s"$f.edgeId", "must be 1 to 256 characters")
        )
        checkFields(c, s"$f.fields", n.fields)
    }
    c.result

/** One graph node as `GET /v1/graph/nodes/{nodeId}` returns it (graph-node-view-v1). */
@upickle.implicits.allowUnknownKeys(false)
final case class GraphNodeView(
    schemaVersion: String,
    nodeId: String,
    nodeLabel: String,
    fields: Map[String, String],
    graphRunId: Option[String]
) derives ReadWriter

object GraphNodeView:
  given WireContract[GraphNodeView] =
    WireContract("GraphNodeView", SchemaVersions.GraphNodeView, false, validate)

  def validate(n: GraphNodeView): Vector[ValidationError] =
    val c = Checks("GraphNodeView")
    c.schema(n.schemaVersion, SchemaVersions.GraphNodeView)
    c.entityId("nodeId", n.nodeId)
    c.require(
      n.nodeLabel != null && NeptuneLabel.values.exists(_.toString == n.nodeLabel),
      "nodeLabel",
      "must be a graph label"
    )
    if n.fields == null || n.graphRunId == null then
      c.add(BlankField("fields/graphRunId"))
      return c.result
    NeighborsPage.checkFields(c, "fields", n.fields)
    n.graphRunId.foreach(c.matches("graphRunId", _, "run ID", IdFormats.RunIdForm))
    c.result
