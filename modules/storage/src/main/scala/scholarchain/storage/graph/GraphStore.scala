package scholarchain.storage.graph

import java.nio.charset.StandardCharsets

import scala.collection.mutable

import scholarchain.core.config.NeptuneSettings
import scholarchain.core.model.PathStatus
import scholarchain.core.storage.{
  NeptuneLabel,
  NeptuneLoadContract,
  NeptuneRelType,
  NeptuneType,
  NeptuneValue,
  Rfc4180,
  S3Layout,
  S3Location
}
import scholarchain.storage.objectstore.ObjectStore

/** A bulk-load job request: load every CSV file under `source` (a prefix ending in '/'), after the
  * jobs in `dependsOn` have completed.
  */
final case class BulkLoadRequest(source: S3Location, dependsOn: Vector[String])

enum BulkLoadState:
  case QUEUED, RUNNING, COMPLETED, FAILED

/** Status of one bulk-load job. `errors` keeps at most [[GraphStore.MaxErrorSamples]] samples;
  * `errorCount` is exact.
  */
final case class BulkLoadStatus(
    loadId: String,
    state: BulkLoadState,
    recordsLoaded: Long,
    errorCount: Long,
    errors: Vector[String]
)

/** Port: the property graph (Neptune).
  *
  * Bulk load: a load job reads neptune-load-v2 CSV files (node files with `:ID,:LABEL`,
  * relationship files with `:ID,:START_ID,:END_ID,:TYPE`); a relationship whose start or end node
  * is absent is an error; a job with any error FAILS (fail on error); a job whose dependency failed
  * fails.
  *
  * Reads: only the allowlisted templates T1 to T8 ([[GraphTemplates]]), each validated there, with
  * a result limit and the configured timeout. Semantics shared by every implementation:
  *   - T1, T3, T8: one node by stable ID, or None.
  *   - T2: Researchers whose `nameKeys` (one `;`-joined String, neptune-load-v2) contain the
  *     normalized key as a whole element (exact delimited match, [[NameKeyList.containsExact]]; a
  *     key that is only a prefix, suffix, or substring of a stored key never matches), every
  *     candidate (with `mergeStatus` and `identityStatus`), ordered by researcher ID.
  *   - T4: coauthors over the window's COAUTHORED_WITH relationships (either direction), ordered by
  *     `jointPublicationCount` descending, then coauthor ID ascending.
  *   - T5: a shortest coauthorship path within the window of at most `maxDepth` hops. Among
  *     shortest paths, the one the smallest-ID parent rule gives (Phase 6 path evidence: a
  *     breadth-first search from the source in which each researcher's parent is its smallest-ID
  *     neighbour one level closer to the source). `tieBreakExhaustive` is false when the candidate
  *     cap (`maxResultLimit`) was reached.
  *   - T6: researchers whose metrics node of the window has the community ID, ordered by ID.
  *   - T7: researchers ranked by one allowlisted metric of the window (value descending, then ID
  *     ascending; researchers without the metric are skipped).
  *   - T9 (Phase 9): the researcher's AFFILIATED_WITH institutions, ordered by institution ID.
  *
  * Implementations: [[NeptuneGraphStore]] (live), [[InMemoryGraphStore]] (the Neptune fake), and
  * [[LocalGraphStore]] (compact, read-only, loaded from the same load files).
  *
  * Errors (Phase 14 retrieval repair): an empty result is `Right(None)` or `Right(Vector.empty)`,
  * never an error. The live adapter's read failures are typed [[GraphError]]s rendered into the
  * `Left` ([[GraphError.render]]; recover the class with [[GraphError.parse]] or
  * [[GraphError.classify]]): TIMEOUT, THROTTLED, UNAVAILABLE, BAD_QUERY, INVALID_REQUEST,
  * ACCESS_DENIED, BAD_RESPONSE, EMPTY_RESULT, STORE_FAILURE. A rendered error never contains a raw
  * store message or row value. [[GraphQueryProbe]] runs every read once for diagnosis.
  *
  * Vector similarity never answers these questions: exact counts, paths, components, communities,
  * and bridge metrics come from here.
  */
trait GraphStore:
  /** Distinct `graphRunId` values of Researcher nodes (at most `limit`). */
  def researcherGraphRunIds(limit: Int): Either[String, Set[String]]

  def startBulkLoad(request: BulkLoadRequest): Either[String, String]

  def bulkLoadStatus(loadId: String): Either[String, BulkLoadStatus]

  /** T1. */
  def researcherById(researcherId: String): Either[String, Option[GraphNode]]

  /** T2. */
  def researchersByNameKey(nameKey: String, limit: Int): Either[String, Vector[GraphNode]]

  /** T3. */
  def metrics(researcherId: String, windowId: String): Either[String, Option[GraphNode]]

  /** T4. */
  def coauthors(
      researcherId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[CoauthorHit]]

  /** T5. */
  def shortestPath(
      sourceId: String,
      targetId: String,
      windowId: String,
      maxDepth: Int
  ): Either[String, CoauthorPath]

  /** T6. */
  def communityMembers(
      communityId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[ResearcherWithMetrics]]

  /** T7. */
  def topResearchers(
      metric: RankMetric,
      windowId: String,
      limit: Int
  ): Either[String, Vector[RankedResearcher]]

  /** T8. */
  def workById(workId: String): Either[String, Option[GraphNode]]

  /** T9. */
  def institutions(researcherId: String, limit: Int): Either[String, Vector[InstitutionHit]]

object GraphStore:
  val MaxErrorSamples: Int = 100

  /** Lexicographic order of two ID sequences. */
  def compareIds(a: Vector[String], b: Vector[String]): Int =
    val n = math.min(a.size, b.size)
    var i = 0
    var c = 0
    while c == 0 && i < n do
      c = a(i).compareTo(b(i))
      i += 1
    if c != 0 then c else Integer.compare(a.size, b.size)

  /** The T5 tie-break among shortest paths of equal length (each source first, target last): the
    * smallest-ID parent rule, which is the smallest sequence read from the target backwards.
    */
  def tieBreak(paths: Vector[Vector[String]]): Vector[String] =
    paths.minBy(_.reverse)(using (a, b) => compareIds(a, b))

/** In-memory fake of the graph. Load jobs read their CSV files from an [[ObjectStore]] (the fake or
  * live object store) and run to completion synchronously when started. Property values are typed
  * from the `name:Type` column headers (an empty field is an absent property, as in Neptune). Reads
  * validate their requests with the same [[GraphTemplates]] as the live adapter.
  */
final class InMemoryGraphStore(
    objects: ObjectStore,
    settings: NeptuneSettings,
    maxFilesPerJob: Int = 10000
) extends GraphStore:
  private val templates = GraphTemplates(settings)

  private val nodes = mutable.HashMap.empty[String, GraphNode]
  private val rels = mutable.HashMap.empty[String, GraphRel]
  private val jobs = mutable.LinkedHashMap.empty[String, BulkLoadStatus]

  def nodeCount: Int = synchronized(nodes.size)
  def relationshipCount: Int = synchronized(rels.size)
  def nodeCount(label: NeptuneLabel): Int = synchronized(
    nodes.values.count(_.label == label.toString)
  )
  def relationshipCount(t: NeptuneRelType): Int = synchronized(
    rels.values.count(_.relType == t.toString)
  )

  def researcherGraphRunIds(limit: Int): Either[String, Set[String]] = synchronized {
    templates
      .researcherGraphRunIds(limit)
      .map(q =>
        nodes.values.iterator
          .filter(_.label == NeptuneLabel.Researcher.toString)
          .flatMap(_.str("graphRunId"))
          .toVector
          .distinct
          .sorted
          .take(q.param("limit").num.toInt)
          .toSet
      )
  }

  def bulkLoadStatus(loadId: String): Either[String, BulkLoadStatus] = synchronized {
    jobs.get(loadId).toRight(s"unknown load job $loadId")
  }

  def startBulkLoad(request: BulkLoadRequest): Either[String, String] = synchronized {
    val keyErrors = Option(request.source)
      .map(s => S3Layout.validateKey(s.key).map(_.message))
      .getOrElse(Vector("source is required"))
    if keyErrors.nonEmpty then Left(keyErrors.mkString("; "))
    else if !request.source.key.endsWith("/") then Left("source must be a prefix ending in '/'")
    else
      request.dependsOn.find(d => !jobs.contains(d)) match
        case Some(d) => Left(s"unknown dependency $d")
        case None    =>
          val loadId = f"fake-load-${jobs.size + 1}%06d"
          val failedDeps = request.dependsOn.filter(d => jobs(d).state != BulkLoadState.COMPLETED)
          val status =
            if failedDeps.nonEmpty then
              BulkLoadStatus(
                loadId,
                BulkLoadState.FAILED,
                0,
                1,
                Vector(s"dependency failed: ${failedDeps.mkString(",")}")
              )
            else run(loadId, request.source)
          jobs(loadId) = status
          Right(loadId)
  }

  private def run(loadId: String, source: S3Location): BulkLoadStatus =
    var loaded = 0L
    var errorCount = 0L
    val errors = Vector.newBuilder[String]
    var sampled = 0
    def error(msg: String): Unit =
      errorCount += 1
      if sampled < GraphStore.MaxErrorSamples then
        errors += msg
        sampled += 1
    objects.list(source, maxFilesPerJob) match
      case Left(e)      => error(e)
      case Right(files) =>
        files.filter(_.location.key.endsWith(".csv")).foreach { f =>
          objects.get(f.location) match
            case Left(e)          => error(e)
            case Right(None)      => error(s"${f.location.key} vanished")
            case Right(Some(obj)) =>
              Rfc4180.parse(String(obj.byteArray, StandardCharsets.UTF_8)) match
                case Left(e)                           => error(s"${f.location.key}: $e")
                case Right(records) if records.isEmpty => error(s"${f.location.key}: no header")
                case Right(records)                    =>
                  loaded += loadFile(f.location.key, records, error)
        }
    BulkLoadStatus(
      loadId,
      if errorCount == 0 then BulkLoadState.COMPLETED else BulkLoadState.FAILED,
      loaded,
      errorCount,
      errors.result()
    )

  /** Loads one parsed file; returns the records loaded. */
  private def loadFile(
      key: String,
      records: Vector[Vector[String]],
      error: String => Unit
  ): Long =
    val header = records.head
    val relFixed = Vector(
      NeptuneLoadContract.IdHeader,
      NeptuneLoadContract.StartIdHeader,
      NeptuneLoadContract.EndIdHeader,
      NeptuneLoadContract.TypeHeader
    )
    val nodeFixed = Vector(NeptuneLoadContract.IdHeader, NeptuneLoadContract.LabelHeader)
    val isRel = header.take(4) == relFixed
    val isNode = !isRel && header.take(2) == nodeFixed
    val fixed = if isRel then 4 else 2
    val columns = header.drop(fixed).map(GraphValues.parseHeader)
    if !isRel && !isNode then
      error(s"$key: unknown header")
      0L
    else
      columns.collectFirst { case Left(e) => e } match
        case Some(e) =>
          error(s"$key: $e")
          0L
        case None =>
          val typed: Vector[(String, NeptuneType)] = columns.collect { case Right(c) => c }
          var loaded = 0L
          records.tail.zipWithIndex.foreach { (row, i) =>
            val where = s"$key record ${i + 1}"
            if row.size != header.size then
              error(s"$where: ${row.size} fields, header has ${header.size}")
            else
              val parsed = typed.zip(row.drop(fixed)).map { case ((name, tpe), text) =>
                GraphValues.fromCsv(tpe, text).map(v => name -> v)
              }
              parsed.collectFirst { case Left(e) => e } match
                case Some(e) => error(s"$where: $e")
                case None    =>
                  val props = parsed.collect { case Right((n, Some(v))) => n -> v }.toMap
                  if row(0).isEmpty then error(s"$where: empty :ID")
                  else if isNode then
                    nodes(row(0)) = GraphNode(row(0), row(1), props)
                    loaded += 1
                  else if !nodes.contains(row(1)) || !nodes.contains(row(2)) then
                    error(s"$where: start or end node is missing")
                  else
                    rels(row(0)) = GraphRel(row(0), row(3), row(1), row(2), props)
                    loaded += 1
          }
          loaded

  // ---- read templates --------------------------------------------------------------------------

  private def node(id: String, label: NeptuneLabel): Option[GraphNode] =
    nodes.get(id).filter(_.label == label.toString)

  def researcherById(researcherId: String): Either[String, Option[GraphNode]] = synchronized {
    templates
      .researcherById(researcherId)
      .map(q => node(q.param("researcherId").str, NeptuneLabel.Researcher))
  }

  def researchersByNameKey(nameKey: String, limit: Int): Either[String, Vector[GraphNode]] =
    synchronized {
      templates.researchersByNameKey(nameKey, limit).map { q =>
        // The same four clauses as the T2 text, on the same parameters (exact delimited match on
        // the stored ';'-joined String).
        val key = q.param("nameKey").str
        val (prefix, suffix, infix) =
          (q.param("nameKeyPrefix").str, q.param("nameKeySuffix").str, q.param("nameKeyInfix").str)
        nodes.values.iterator
          .filter(n =>
            n.label == NeptuneLabel.Researcher.toString && n
              .str("nameKeys")
              .exists(s =>
                s == key || s.startsWith(prefix) || s.endsWith(suffix) || s.contains(infix)
              )
          )
          .toVector
          .sortBy(_.id)
          .take(q.param("limit").num.toInt)
      }
    }

  def metrics(researcherId: String, windowId: String): Either[String, Option[GraphNode]] =
    synchronized {
      templates
        .metricsByResearcherAndWindow(researcherId, windowId)
        .map(q => node(q.param("metricsNodeId").str, NeptuneLabel.ResearcherMetrics))
    }

  private def windowEdges(windowId: String): Iterator[GraphRel] =
    rels.values.iterator.filter(r =>
      r.relType == NeptuneRelType.COAUTHORED_WITH.toString && r.str("windowId").contains(windowId)
    )

  def coauthors(
      researcherId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[CoauthorHit]] = synchronized {
    templates.coauthorsInWindow(researcherId, windowId, limit).map { q =>
      val r = q.param("researcherId").str
      windowEdges(q.param("windowId").str)
        .filter(e => e.startId == r || e.endId == r)
        .flatMap { e =>
          val other = if e.startId == r then e.endId else e.startId
          node(other, NeptuneLabel.Researcher).map(CoauthorHit(_, e))
        }
        .toVector
        .sortBy(h => (-h.edge.long("jointPublicationCount").getOrElse(0L), h.coauthor.id))
        .take(q.param("limit").num.toInt)
    }
  }

  def shortestPath(
      sourceId: String,
      targetId: String,
      windowId: String,
      maxDepth: Int
  ): Either[String, CoauthorPath] = synchronized {
    templates.pathRequest(sourceId, targetId, windowId, maxDepth).map { req =>
      val adjacency = mutable.HashMap.empty[String, mutable.ArrayBuffer[(String, GraphRel)]]
      windowEdges(req.windowId).foreach { e =>
        adjacency.getOrElseUpdate(e.startId, mutable.ArrayBuffer.empty) += (e.endId -> e)
        adjacency.getOrElseUpdate(e.endId, mutable.ArrayBuffer.empty) += (e.startId -> e)
      }
      val notConnected = CoauthorPath(
        req.sourceId,
        req.targetId,
        req.windowId,
        req.maxDepth,
        PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH,
        Vector.empty,
        Vector.empty,
        0,
        tieBreakExhaustive = true
      )
      if node(req.sourceId, NeptuneLabel.Researcher).isEmpty ||
        node(req.targetId, NeptuneLabel.Researcher).isEmpty
      then notConnected
      else
        val cap = req.candidateCap.toLong
        val dist = mutable.HashMap(req.sourceId -> 0)
        val parent = mutable.HashMap.empty[String, String]
        val sigma = mutable.HashMap(req.sourceId -> 1L)
        var frontier = Vector(req.sourceId)
        var depth = 0
        while frontier.nonEmpty && !dist.contains(req.targetId) && depth < req.maxDepth do
          depth += 1
          val next = mutable.ArrayBuffer.empty[String]
          frontier.foreach { u =>
            adjacency.getOrElse(u, mutable.ArrayBuffer.empty).foreach { (v, _) =>
              dist.get(v) match
                case None =>
                  dist(v) = depth
                  parent(v) = u
                  sigma(v) = math.min(cap, sigma(u))
                  next += v
                case Some(d) if d == depth =>
                  if u < parent(v) then parent(v) = u
                  sigma(v) = math.min(cap, sigma(v) + sigma(u))
                case Some(_) => ()
            }
          }
          frontier = next.toVector.sorted
        if !dist.contains(req.targetId) then notConnected
        else
          val ids = Iterator
            .iterate(req.targetId)(parent)
            .takeWhile(_ != req.sourceId)
            .toVector
            .reverse
            .prepended(req.sourceId)
          val hops = ids.zip(ids.tail).map { (a, b) =>
            adjacency(a).collectFirst { case (`b`, e) => e }.get
          }
          val seen = sigma(req.targetId)
          CoauthorPath(
            req.sourceId,
            req.targetId,
            req.windowId,
            req.maxDepth,
            PathStatus.CONNECTED,
            ids,
            hops,
            seen.toInt,
            tieBreakExhaustive = seen < cap
          )
    }
  }

  private def withMetrics(windowId: String): Iterator[ResearcherWithMetrics] =
    rels.values.iterator
      .filter(_.relType == NeptuneRelType.HAS_METRICS.toString)
      .flatMap { e =>
        for
          r <- node(e.startId, NeptuneLabel.Researcher)
          m <- node(e.endId, NeptuneLabel.ResearcherMetrics)
          if m.str("windowId").contains(windowId)
        yield ResearcherWithMetrics(r, m)
      }

  def communityMembers(
      communityId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[ResearcherWithMetrics]] = synchronized {
    templates.communityMembers(communityId, windowId, limit).map { q =>
      val c = q.param("communityId").str
      withMetrics(q.param("windowId").str)
        .filter(_.metrics.str("communityId").contains(c))
        .toVector
        .sortBy(_.researcher.id)
        .take(q.param("limit").num.toInt)
    }
  }

  def topResearchers(
      metric: RankMetric,
      windowId: String,
      limit: Int
  ): Either[String, Vector[RankedResearcher]] = synchronized {
    templates.topResearchers(metric, windowId, limit).map { q =>
      withMetrics(q.param("windowId").str)
        .flatMap(rm =>
          rm.metrics.properties
            .get(metric.property)
            .flatMap(v => GraphValues.numeric(v).map(x => (x, v, rm)))
        )
        .toVector
        .sortBy((x, _, rm) => (-x, rm.researcher.id))
        .take(q.param("limit").num.toInt)
        .zipWithIndex
        .map { case ((_, v, rm), i) => RankedResearcher(i + 1, v, rm.researcher, rm.metrics) }
    }
  }

  def workById(workId: String): Either[String, Option[GraphNode]] = synchronized {
    templates.workById(workId).map(q => node(q.param("workId").str, NeptuneLabel.Work))
  }

  def institutions(researcherId: String, limit: Int): Either[String, Vector[InstitutionHit]] =
    synchronized {
      templates.institutionsOfResearcher(researcherId, limit).map { q =>
        val r = q.param("researcherId").str
        rels.values.iterator
          .filter(e => e.relType == NeptuneRelType.AFFILIATED_WITH.toString && e.startId == r)
          .filter(e => node(r, NeptuneLabel.Researcher).isDefined)
          .flatMap(e => node(e.endId, NeptuneLabel.Institution).map(InstitutionHit(_, e)))
          .toVector
          .sortBy(h => (h.institution.id, h.edge.id))
          .take(q.param("limit").num.toInt)
      }
    }

  /** Test helper: every value of the node property (for assertions on loaded data). */
  def nodeValue(id: String, property: String): Option[NeptuneValue] = synchronized(
    nodes.get(id).flatMap(_.properties.get(property))
  )
