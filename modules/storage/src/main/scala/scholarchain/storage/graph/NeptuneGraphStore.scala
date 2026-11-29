package scholarchain.storage.graph

import java.net.URI
import java.time.Duration

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException,
  SdkServiceException
}
import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.neptunedata.model.{
  ExecuteGremlinQueryRequest,
  ExecuteOpenCypherQueryRequest,
  Format,
  GetLoaderJobStatusRequest,
  Mode,
  Parallelism,
  StartLoaderJobRequest
}

import scholarchain.core.config.{
  AwsService,
  ConfigError,
  ConfigKeys,
  EmulatorConfig,
  LiveStore,
  StorageConfig
}
import scholarchain.core.ids.IdFormats
import scholarchain.core.model.PathStatus
import scholarchain.core.storage.{BucketRole, NeptuneLabel, NeptuneRelType}
import scholarchain.storage.{Retrier, TransientStorageException}
import scholarchain.storage.aws.AwsClients

/** One Neptune bulk-load job as the loader endpoint receives it. Fixed options (not environment
  * specific): openCypher format, mode NEW, fail on error, MEDIUM parallelism, queued, user-provided
  * relationship IDs.
  */
final case class LoaderJobSpec(
    sourceUri: String,
    iamRoleArn: String,
    s3BucketRegion: String,
    dependencies: Vector[String]
)

/** The thin client port over the `neptunedata` data API. The live implementation is
  * [[SdkNeptuneDataClient]]; tests use a recording stub, so the adapter's query building and result
  * decoding are tested without AWS. Calls throw [[TransientStorageException]] for failures that are
  * safe to retry and any other exception for permanent failures.
  */
trait NeptuneDataClient extends AutoCloseable:
  /** openCypher rows (a JSON array of row objects). */
  def openCypher(query: String, parametersJson: String, timeoutMs: Long): ujson.Value

  /** The Gremlin `result` object (`data` holds the results). */
  def gremlin(query: String, timeoutMs: Long): ujson.Value

  /** Starts a loader job; returns its load ID. Not idempotent: never retried. */
  def startLoaderJob(job: LoaderJobSpec): String

  /** The loader job status payload (`overallStatus`, `errors`). */
  def loaderJobStatus(loadId: String): ujson.Value

/** Access a live graph adapter is created for. Runtime services use READ (read-only credentials);
  * only the batch loader uses LOAD.
  */
enum GraphAccess:
  case READ, LOAD

/** Live Neptune adapter. Every read goes through the [[GraphTemplates]] allowlist; openCypher
  * values travel as parameters, and the T5 Gremlin text is built only from validated IDs and
  * bounded integers. Reads are idempotent and retried on transient failures with the configured
  * policy; starting a load job is not retried. The adapter never creates, deletes, or reconfigures
  * the cluster and runs no mutating query (the loader endpoint is the only write path).
  *
  * @param loadTarget
  *   graph bucket, loader role ARN, and Region; None for a READ adapter (loads are refused).
  */
final class NeptuneGraphStore(
    client: NeptuneDataClient,
    templates: GraphTemplates,
    retrier: Retrier,
    loadTarget: Option[NeptuneGraphStore.LoadTarget],
    nanoTime: () => Long = () => System.nanoTime()
) extends GraphStore
    with AutoCloseable:
  import NeptuneGraphStore.R

  def close(): Unit = client.close()

  private def attempt[A](template: String)(op: => A): R[A] =
    try Right(retrier.run(op))
    catch case NonFatal(e) => Left(NeptuneErrors.toGraphError(template, e))

  /** A template validation failure (before any query is sent). */
  private def valid[A](template: TemplateId, v: Either[String, A]): R[A] =
    v.left.map(GraphError.invalid(template.toString, _))

  private def rows(q: CypherQuery): R[Vector[ujson.Value]] =
    val t = q.template.toString
    attempt(t)(client.openCypher(q.text, q.parametersJson, q.timeoutMs)).flatMap {
      case ujson.Arr(xs) => Right(xs.toVector)
      case ujson.Null    => Right(Vector.empty)
      case other         =>
        Left(GraphError.badResponse(t, s"expected a JSON array of rows, found ${kind(other)}"))
    }

  /** The JSON kind of a value (never the value itself, which is store data). */
  private def kind(v: ujson.Value): String = v match
    case _: ujson.Obj  => "an object"
    case _: ujson.Arr  => "an array"
    case _: ujson.Str  => "a string"
    case _: ujson.Num  => "a number"
    case _: ujson.Bool => "a boolean"
    case _             => "null"

  /** Decoding of one row of template `t`: every failure is BAD_RESPONSE and names columns only. */
  private final class Rows(t: TemplateId):
    private def bad(why: String) = GraphError.badResponse(t.toString, why)

    def field(row: ujson.Value, name: String): R[ujson.Value] =
      row match
        case ujson.Obj(m) => m.get(name).toRight(bad(s"row has no column $name"))
        case other        => Left(bad(s"row is ${kind(other)}, not an object"))

    def str(row: ujson.Value, name: String): R[String] =
      field(row, name).flatMap {
        case ujson.Str(s) => Right(s)
        case other        => Left(bad(s"column $name is ${kind(other)}, not a string"))
      }

    /** Property decoding errors from [[GraphValues]] quote the offending JSON value (store data):
      * only the property name before the first ':' is kept.
      */
    private def props(where: String, e: String): GraphError =
      val name = e.stripPrefix("property ").takeWhile(_ != ':')
      bad(
        if e.startsWith("property ") then s"$where property $name does not fit its contract type"
        else s"$where is not a property object"
      )

    def node(row: ujson.Value, idCol: String, propsCol: String, label: NeptuneLabel): R[GraphNode] =
      for
        id <- str(row, idCol)
        p <- field(row, propsCol)
        ps <- GraphValues.nodeProperties(label.toString, p).left.map(props(propsCol, _))
      yield GraphNode(id, label.toString, ps)

    def rel(row: ujson.Value, relType: NeptuneRelType): R[GraphRel] =
      for
        id <- str(row, "edgeId")
        s <- str(row, "startId")
        e <- str(row, "endId")
        p <- field(row, "edgeProps")
        ps <- GraphValues.relProperties(relType.toString, p).left.map(props("edgeProps", _))
      yield GraphRel(id, relType.toString, s, e, ps)

  private def all[X, A](xs: Vector[X])(f: X => R[A]): R[Vector[A]] =
    xs.foldLeft[R[Vector[A]]](Right(Vector.empty))((acc, x) => for a <- acc; v <- f(x) yield a :+ v)

  private def single(
      t: TemplateId,
      q: Either[String, CypherQuery],
      label: NeptuneLabel
  ): R[Option[GraphNode]] =
    val d = Rows(t)
    for
      query <- valid(t, q)
      rs <- rows(query)
      nodes <- all(rs)(d.node(_, "nodeId", "props", label))
      _ <-
        if nodes.size <= 1 then Right(())
        else Left(GraphError.badResponse(t.toString, "more than one row for a single-node read"))
    yield nodes.headOption

  private def out[A](r: R[A]): Either[String, A] = r.left.map(_.render)

  def researcherGraphRunIds(limit: Int): Either[String, Set[String]] = out {
    val t = TemplateId.GUARD_RESEARCHER_GRAPH_RUN_IDS
    for
      q <- valid(t, templates.researcherGraphRunIds(limit))
      rs <- rows(q)
      ids <- all(rs)(r => Rows(t).str(r, "graphRunId"))
    yield ids.toSet
  }

  def researcherById(researcherId: String): Either[String, Option[GraphNode]] = out(
    single(
      TemplateId.T1_RESEARCHER_BY_ID,
      templates.researcherById(researcherId),
      NeptuneLabel.Researcher
    )
  )

  def researchersByNameKey(nameKey: String, limit: Int): Either[String, Vector[GraphNode]] = out {
    val t = TemplateId.T2_RESEARCHERS_BY_NAME_KEY
    for
      q <- valid(t, templates.researchersByNameKey(nameKey, limit))
      rs <- rows(q)
      nodes <- all(rs)(Rows(t).node(_, "nodeId", "props", NeptuneLabel.Researcher))
    yield nodes.take(limit)
  }

  def metrics(researcherId: String, windowId: String): Either[String, Option[GraphNode]] = out(
    single(
      TemplateId.T3_METRICS_BY_RESEARCHER_AND_WINDOW,
      templates.metricsByResearcherAndWindow(researcherId, windowId),
      NeptuneLabel.ResearcherMetrics
    )
  )

  def coauthors(
      researcherId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[CoauthorHit]] = out {
    val t = TemplateId.T4_COAUTHORS_IN_WINDOW
    val d = Rows(t)
    for
      q <- valid(t, templates.coauthorsInWindow(researcherId, windowId, limit))
      rs <- rows(q)
      hits <- all(rs)(r =>
        for
          c <- d.node(r, "coauthorId", "coauthorProps", NeptuneLabel.Researcher)
          e <- d.rel(r, NeptuneRelType.COAUTHORED_WITH)
        yield CoauthorHit(c, e)
      )
    yield hits.take(limit)
  }

  /** Strips GraphSON `{"@type", "@value"}` wrappers, so typed and untyped responses decode alike.
    */
  private def detype(v: ujson.Value): ujson.Value = v match
    case ujson.Obj(m) if m.contains("@value") && m.contains("@type") => detype(m("@value"))
    case ujson.Obj(m)  => ujson.Obj.from(m.map((k, x) => k -> detype(x)))
    case ujson.Arr(xs) => ujson.Arr.from(xs.map(detype))
    case other         => other

  /** Alternating vertex and edge IDs of each returned path, validated: source first, target last,
    * researcher IDs at even positions, coauthor edge IDs at odd positions, `2 * depth + 1` items.
    */
  private def decodePaths(
      result: ujson.Value,
      req: PathRequest,
      depth: Int
  ): R[Vector[(Vector[String], Vector[String])]] =
    val T5 = TemplateId.T5_SHORTEST_PATH.toString
    def bad(why: String) = GraphError.badResponse(T5, why)
    val data = detype(result) match
      case ujson.Obj(m) => m.getOrElse("data", ujson.Arr())
      case other        => other
    val items = data match
      case ujson.Arr(xs) => Right(xs.toVector)
      case ujson.Null    => Right(Vector.empty)
      case other         => Left(bad(s"unexpected Gremlin data (${kind(other)})"))
    items.flatMap(xs =>
      all(xs) { p =>
        val objects = p match
          case ujson.Obj(m) => m.get("objects")
          case a: ujson.Arr => Some(a)
          case _            => None
        objects match
          case Some(ujson.Arr(os)) if os.forall(_.isInstanceOf[ujson.Str]) =>
            val ids = os.map(_.str).toVector
            val vertices = ids.indices.filter(_ % 2 == 0).map(ids).toVector
            val edges = ids.indices.filter(_ % 2 == 1).map(ids).toVector
            if ids.size != 2 * depth + 1 then
              Left(bad(s"path of ${ids.size} items at depth $depth"))
            else if vertices.head != req.sourceId || vertices.last != req.targetId then
              Left(bad("path does not run from source to target"))
            else if !vertices.forall(IdFormats.isResearcherId) then
              Left(bad("a path vertex is not a researcher ID"))
            else if !edges.forall(IdFormats.CoauthorEdgeIdForm.matches) then
              Left(bad("a path edge is not a coauthor edge ID"))
            else Right((vertices, edges))
          case _ => Left(bad("a path result has no ID list"))
      }
    )

  /** T5. The whole search (every depth level plus the edge read) shares ONE budget of
    * `storage.neptune.queryTimeoutMs`: each level's Gremlin `evaluationTimeout` and client timeout
    * is the time left, and the search stops with TIMEOUT once the budget is spent instead of
    * starting another level.
    */
  def shortestPath(
      sourceId: String,
      targetId: String,
      windowId: String,
      maxDepth: Int
  ): Either[String, CoauthorPath] = out {
    val T5 = TemplateId.T5_SHORTEST_PATH
    valid(T5, templates.pathRequest(sourceId, targetId, windowId, maxDepth)).flatMap { req =>
      val budgetMs = templates.timeoutMs
      val start = nanoTime()
      def remainingMs: Long = budgetMs - (nanoTime() - start) / 1_000_000L
      def spent(depth: Int) = GraphError(
        T5.toString,
        GraphErrorClass.TIMEOUT,
        s"the search exceeded the query timeout budget of $budgetMs ms before depth $depth"
      )
      def notConnected = CoauthorPath(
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
      def level(depth: Int): R[CoauthorPath] =
        val left = remainingMs
        if depth > req.maxDepth then Right(notConnected)
        else if left <= 0 then Left(spent(depth))
        else
          val found = for
            q <- valid(T5, templates.pathAtDepth(req, depth, left))
            result <- attempt(T5.toString)(client.gremlin(q.text, q.timeoutMs))
            paths <- decodePaths(result, req, depth)
          yield paths
          found.flatMap { paths =>
            if paths.isEmpty then level(depth + 1)
            else
              val byVertices = paths.toMap
              val chosen = GraphStore.tieBreak(paths.map(_._1).distinct)
              val edgeIds = byVertices(chosen)
              val E = TemplateId.T5_PATH_EDGES
              val d = Rows(E)
              for
                q0 <- valid(E, templates.pathEdges(edgeIds))
                edgeBudget = remainingMs
                _ <- if edgeBudget > 0 then Right(()) else Left(spent(depth))
                rs <- rows(q0.copy(timeoutMs = math.min(q0.timeoutMs, edgeBudget)))
                rels <- all(rs)(d.rel(_, NeptuneRelType.COAUTHORED_WITH))
                byId = rels.map(r => r.id -> r).toMap
                ordered <- all(edgeIds)(id =>
                  byId
                    .get(id)
                    .toRight(
                      GraphError(
                        E.toString,
                        GraphErrorClass.EMPTY_RESULT,
                        "an edge of the returned path was not found"
                      )
                    )
                )
                _ <- ordered.zip(chosen.zip(chosen.tail)).find { (r, ab) =>
                  Set(r.startId, r.endId) != Set(ab._1, ab._2) ||
                  !r.str("windowId").contains(req.windowId)
                } match
                  case Some(_) =>
                    Left(
                      GraphError.badResponse(
                        E.toString,
                        "an edge does not join its path neighbours"
                      )
                    )
                  case None => Right(())
              yield CoauthorPath(
                req.sourceId,
                req.targetId,
                req.windowId,
                req.maxDepth,
                PathStatus.CONNECTED,
                chosen,
                ordered,
                paths.size,
                tieBreakExhaustive = paths.size < req.candidateCap
              )
          }
      level(1)
    }
  }

  private def withMetrics(d: Rows)(r: ujson.Value): R[ResearcherWithMetrics] =
    for
      researcher <- d.node(r, "nodeId", "props", NeptuneLabel.Researcher)
      m <- d.node(r, "metricsId", "metricsProps", NeptuneLabel.ResearcherMetrics)
    yield ResearcherWithMetrics(researcher, m)

  def communityMembers(
      communityId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[ResearcherWithMetrics]] = out {
    val t = TemplateId.T6_COMMUNITY_MEMBERS
    for
      q <- valid(t, templates.communityMembers(communityId, windowId, limit))
      rs <- rows(q)
      members <- all(rs)(withMetrics(Rows(t)))
    yield members.take(limit)
  }

  def topResearchers(
      metric: RankMetric,
      windowId: String,
      limit: Int
  ): Either[String, Vector[RankedResearcher]] = out {
    val t = TemplateId.T7_TOP_RESEARCHERS
    for
      q <- valid(t, templates.topResearchers(metric, windowId, limit))
      rs <- rows(q)
      rms <- all(rs)(withMetrics(Rows(t)))
      ranked <- all(rms.zipWithIndex) { (rm, i) =>
        rm.metrics.properties
          .get(metric.property)
          .toRight(GraphError.badResponse(t.toString, s"row ${i + 1} has no ${metric.property}"))
          .map(v => RankedResearcher(i + 1, v, rm.researcher, rm.metrics))
      }
    yield ranked.take(limit)
  }

  def workById(workId: String): Either[String, Option[GraphNode]] = out(
    single(TemplateId.T8_WORK_BY_ID, templates.workById(workId), NeptuneLabel.Work)
  )

  def institutions(researcherId: String, limit: Int): Either[String, Vector[InstitutionHit]] = out {
    val t = TemplateId.T9_INSTITUTIONS_OF_RESEARCHER
    val d = Rows(t)
    for
      q <- valid(t, templates.institutionsOfResearcher(researcherId, limit))
      rs <- rows(q)
      hits <- all(rs)(r =>
        for
          i <- d.node(r, "institutionId", "institutionProps", NeptuneLabel.Institution)
          e <- d.rel(r, NeptuneRelType.AFFILIATED_WITH)
        yield InstitutionHit(i, e)
      )
    yield hits.take(limit)
  }

  // ---- bulk load -------------------------------------------------------------------------------

  def startBulkLoad(request: BulkLoadRequest): Either[String, String] =
    loadTarget match
      case None => Left("this Neptune adapter is read-only (GraphAccess.READ); loads are refused")
      case Some(t) =>
        if request.source == null || request.source.role != BucketRole.GRAPH then
          Left("the load source must be in the graph bucket")
        else if !request.source.key.endsWith("/") then Left("source must be a prefix ending in '/'")
        else
          // Not idempotent (a retry could start a second job): one attempt only.
          try
            Right(
              client.startLoaderJob(
                LoaderJobSpec(
                  request.source.uri(t.graphBucket),
                  t.loaderRoleArn,
                  t.region,
                  request.dependsOn
                )
              )
            )
          catch case NonFatal(e) => Left(NeptuneErrors.toGraphError("StartLoaderJob", e).render)

  def bulkLoadStatus(loadId: String): Either[String, BulkLoadStatus] =
    if loadId == null || !GraphTemplates.GremlinSafe.matches(loadId) then Left("invalid load ID")
    else
      out(attempt("GetLoaderJobStatus")(client.loaderJobStatus(loadId))).flatMap(
        NeptuneGraphStore.decodeStatus(loadId, _)
      )

object NeptuneGraphStore:
  /** Internal result type: typed errors, rendered into the port's `Left` at the boundary. */
  type R[A] = Either[GraphError, A]

  /** Where load jobs read from (graph bucket) and the role and Region they use. */
  final case class LoadTarget(graphBucket: String, loaderRoleArn: String, region: String)

  private val Completed = Set("LOAD_COMPLETED")
  private val Queued = Set("LOAD_NOT_STARTED", "LOAD_IN_QUEUE")
  private val Running = Set("LOAD_IN_PROGRESS")

  /** Decodes a loader status payload: `overallStatus.status` maps to the job state (every status
    * other than not-started, queued, in-progress, and completed is FAILED); the error count sums
    * the parsing, data-type-mismatch, and insert errors; error samples come from
    * `errors.errorLogs`.
    */
  def decodeStatus(loadId: String, payload: ujson.Value): Either[String, BulkLoadStatus] =
    def num(o: ujson.Value, k: String): Long =
      o.objOpt.flatMap(_.get(k)).flatMap(_.numOpt).fold(0L)(_.toLong)
    payload.objOpt.flatMap(_.get("overallStatus")) match
      case None          => Left(s"load $loadId: status payload has no overallStatus")
      case Some(overall) =>
        overall.objOpt.flatMap(_.get("status")).flatMap(_.strOpt) match
          case None         => Left(s"load $loadId: overallStatus has no status")
          case Some(status) =>
            val state =
              if Completed(status) then BulkLoadState.COMPLETED
              else if Queued(status) then BulkLoadState.QUEUED
              else if Running(status) then BulkLoadState.RUNNING
              else BulkLoadState.FAILED
            val errorCount =
              num(overall, "parsingErrors") + num(overall, "datatypeMismatchErrors") +
                num(overall, "insertErrors")
            val logs = payload.objOpt
              .flatMap(_.get("errors"))
              .flatMap(_.objOpt)
              .flatMap(_.get("errorLogs"))
              .flatMap(_.arrOpt)
              .map(_.toVector)
              .getOrElse(Vector.empty)
              .take(GraphStore.MaxErrorSamples)
              .map { e =>
                def s(k: String) =
                  e.objOpt.flatMap(_.get(k)).map(v => v.strOpt.getOrElse(v.toString)).getOrElse("")
                s"${s("errorCode")} ${s("fileName")} record ${s("recordNum")}: ${s("errorMessage")}"
              }
            val withStatus =
              if state == BulkLoadState.FAILED then s"overall status $status" +: logs else logs
            Right(
              BulkLoadStatus(
                loadId,
                state,
                num(overall, "totalRecords"),
                if state == BulkLoadState.FAILED then math.max(1L, errorCount) else errorCount,
                withStatus.take(GraphStore.MaxErrorSamples)
              )
            )

  /** Refuses to start (Left, naming each missing environment variable) unless the Region and the
    * Neptune endpoint are configured, and, for LOAD, the loader role ARN and the graph bucket. No
    * client is built before the check passes. Credentials come from the default provider chain.
    */
  def create(
      config: StorageConfig,
      access: GraphAccess,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], NeptuneGraphStore] =
    val check = access match
      case GraphAccess.READ => config.liveCheck(LiveStore.NEPTUNE_QUERY)
      case GraphAccess.LOAD => config.liveCheck(LiveStore.NEPTUNE_BULK_LOAD)
    // Under the emulator profile the Neptune endpoint override replaces the Neptune endpoint.
    val needed = check.left.toOption.map { errs =>
      if emulator.endpointFor(AwsService.NEPTUNE).isDefined then
        errs.filterNot(_.envVar == ConfigKeys.NeptuneEndpoint.envVar)
      else errs
    }
    val checked: Either[Vector[ConfigError], Unit] =
      needed.filter(_.nonEmpty).fold(Right(()))(Left(_))
    checked
      .flatMap { _ =>
        val t = config.targets
        SdkNeptuneDataClient
          .create(
            t.region.get,
            t.neptuneEndpoint,
            config.neptune.port,
            config.apiCallTimeoutMs,
            emulator
          )
          .map(client => (t, client))
      }
      .map { (t, client) =>
        val target = Option.when(access == GraphAccess.LOAD)(
          LoadTarget(t.graphBucket.get, t.neptuneLoaderRoleArn.get, t.region.get)
        )
        NeptuneGraphStore(
          client,
          GraphTemplates(config.neptune),
          Retrier.system(config.retry),
          target
        )
      }

/** `neptunedata` client. The SDK's own retries are off (the configured policy is the only retry);
  * every call has a timeout (the query timeout for queries, the API call timeout otherwise).
  */
final class SdkNeptuneDataClient private (client: NeptunedataClient, apiCallTimeoutMs: Long)
    extends NeptuneDataClient:

  private def classify[A](what: String)(op: => A): A = SdkNeptuneDataClient.classified(what)(op)

  private def timeout(ms: Long): Duration = Duration.ofMillis(ms)

  def openCypher(query: String, parametersJson: String, timeoutMs: Long): ujson.Value =
    classify("openCypher") {
      val r = client.executeOpenCypherQuery(
        ExecuteOpenCypherQueryRequest
          .builder()
          .openCypherQuery(query)
          .parameters(parametersJson)
          .overrideConfiguration(b => b.apiCallTimeout(timeout(timeoutMs)))
          .build()
      )
      SdkDocuments.toJson(r.results())
    }

  def gremlin(query: String, timeoutMs: Long): ujson.Value = classify("Gremlin") {
    val r = client.executeGremlinQuery(
      ExecuteGremlinQueryRequest
        .builder()
        .gremlinQuery(query)
        .serializer(SdkNeptuneDataClient.GremlinSerializer)
        .overrideConfiguration(b => b.apiCallTimeout(timeout(timeoutMs)))
        .build()
    )
    SdkDocuments.toJson(r.result())
  }

  def startLoaderJob(job: LoaderJobSpec): String = classify("StartLoaderJob") {
    val r = client.startLoaderJob(
      StartLoaderJobRequest
        .builder()
        .source(job.sourceUri)
        .format(Format.OPENCYPHER)
        .s3BucketRegion(job.s3BucketRegion)
        .iamRoleArn(job.iamRoleArn)
        .mode(Mode.NEW)
        .failOnError(true)
        .parallelism(Parallelism.MEDIUM)
        .queueRequest(true)
        .userProvidedEdgeIds(true)
        .dependencies(job.dependencies.asJava)
        .overrideConfiguration(b => b.apiCallTimeout(timeout(apiCallTimeoutMs)))
        .build()
    )
    Option(r.payload())
      .flatMap(p => Option(p.get("loadId")))
      .getOrElse(
        throw IllegalStateException("StartLoaderJob returned no loadId")
      )
  }

  def loaderJobStatus(loadId: String): ujson.Value = classify("GetLoaderJobStatus") {
    val r = client.getLoaderJobStatus(
      GetLoaderJobStatusRequest
        .builder()
        .loadId(loadId)
        .details(true)
        .errors(true)
        .errorsPerPage(GraphStore.MaxErrorSamples)
        .overrideConfiguration(b => b.apiCallTimeout(timeout(apiCallTimeoutMs)))
        .build()
    )
    SdkDocuments.toJson(r.payload())
  }

  def close(): Unit = client.close()

object SdkNeptuneDataClient:

  /** Runs one SDK call; every SDK failure leaves as a typed [[GraphQueryException]] (message:
    * operation, class, and error code only). Throttling (HTTP 429 or a throttling code), HTTP 503,
    * and retryable client failures other than timeouts (including connection failures, an I/O error
    * under the client exception) are wrapped in a [[TransientStorageException]], so the adapter's
    * configured retry repeats them; timeouts are never retried (the budget is spent). Used by every
    * call of the live client; contract tests apply it to recorded SDK failures.
    */
  def classified[A](what: String)(op: => A): A =
    try op
    catch
      case e: SdkServiceException =>
        val (cls, code) = NeptuneErrors.classify(e)
        val typed = GraphQueryException(cls, what, code, e)
        if e.statusCode == 429 || e.statusCode == 503 || e.isThrottlingException ||
          cls == GraphErrorClass.THROTTLED
        then throw TransientStorageException(typed.getMessage, typed)
        else throw typed
      case e: SdkClientException =>
        val (cls, code) = NeptuneErrors.classify(e)
        val typed = GraphQueryException(cls, what, code, e)
        val io = Iterator
          .iterate[Throwable](e.getCause)(_.getCause)
          .takeWhile(_ != null)
          .take(10)
          .exists(_.isInstanceOf[java.io.IOException])
        if (e.retryable() || io) && !e.isInstanceOf[ApiCallTimeoutException] &&
          !e.isInstanceOf[ApiCallAttemptTimeoutException]
        then throw TransientStorageException(typed.getMessage, typed)
        else throw typed

  /** GraphSON 3 without embedded types (decoded by the adapter; typed wrappers are also stripped).
    */
  val GremlinSerializer: String = "application/vnd.gremlin-v3.0+json;types=false"

  /** The `neptunedata` SDK client (no network call): Region, SDK retries off, the API call timeout,
    * and the endpoint `https://<endpoint>:<port>`, or, under the emulator profile, the Neptune
    * endpoint override and trust store ([[AwsClients]]).
    */
  def sdkClient(
      region: String,
      endpoint: Option[String],
      port: Int,
      apiCallTimeoutMs: Long,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], NeptunedataClient] =
    val own = endpoint.map(e => URI.create(s"https://$e:$port"))
    if !emulator.active && own.isEmpty then
      val k = ConfigKeys.NeptuneEndpoint
      Left(Vector(ConfigError(k.path, k.envVar, s"'${k.path}' is not set (${k.envVar.get}).")))
    else
      AwsClients.build(
        NeptunedataClient.builder(),
        AwsService.NEPTUNE,
        region,
        apiCallTimeoutMs,
        emulator,
        own
      )(_.build())

  def create(
      region: String,
      endpoint: Option[String],
      port: Int,
      apiCallTimeoutMs: Long,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], SdkNeptuneDataClient] =
    sdkClient(region, endpoint, port, apiCallTimeoutMs, emulator)
      .map(SdkNeptuneDataClient(_, apiCallTimeoutMs))

/** Conversion between SDK documents and uJson values. */
object SdkDocuments:
  def toJson(d: Document): ujson.Value =
    if d == null || d.isNull then ujson.Null
    else if d.isString then ujson.Str(d.asString)
    else if d.isBoolean then ujson.Bool(d.asBoolean)
    else if d.isNumber then ujson.Num(BigDecimal(d.asNumber.stringValue).toDouble)
    else if d.isList then ujson.Arr.from(d.asList.asScala.map(toJson))
    else if d.isMap then ujson.Obj.from(d.asMap.asScala.toSeq.map((k, v) => k -> toJson(v)))
    else ujson.Null

  def fromJson(v: ujson.Value): Document = v match
    case ujson.Null    => Document.fromNull()
    case ujson.Str(s)  => Document.fromString(s)
    case ujson.Bool(b) => Document.fromBoolean(b)
    case ujson.Num(n)  => Document.fromNumber(n)
    case ujson.Arr(xs) => Document.fromList(xs.map(fromJson).asJava)
    case ujson.Obj(m)  =>
      val out = new java.util.LinkedHashMap[String, Document]()
      m.foreach((k, x) => out.put(k, fromJson(x)))
      Document.fromMap(out)
