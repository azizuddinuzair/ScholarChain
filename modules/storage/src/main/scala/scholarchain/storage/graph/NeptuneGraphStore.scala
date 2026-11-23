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
    loadTarget: Option[NeptuneGraphStore.LoadTarget]
) extends GraphStore
    with AutoCloseable:

  def close(): Unit = client.close()

  private def attempt[A](what: String)(op: => A): Either[String, A] =
    try Right(retrier.run(op))
    catch
      case e: TransientStorageException => Left(s"$what failed after retries: ${e.getMessage}")
      case NonFatal(e) => Left(s"$what failed: ${e.getClass.getSimpleName}: ${e.getMessage}")

  private def rows(q: CypherQuery): Either[String, Vector[ujson.Value]] =
    attempt(q.template.toString)(client.openCypher(q.text, q.parametersJson, q.timeoutMs)).flatMap {
      case ujson.Arr(xs) => Right(xs.toVector)
      case ujson.Null    => Right(Vector.empty)
      case other         =>
        Left(s"${q.template}: expected a JSON array of rows, found ${other.getClass.getSimpleName}")
    }

  private def field(row: ujson.Value, name: String): Either[String, ujson.Value] =
    row match
      case ujson.Obj(m) => m.get(name).toRight(s"row has no column $name")
      case _            => Left("row is not a JSON object")

  private def str(row: ujson.Value, name: String): Either[String, String] =
    field(row, name).flatMap {
      case ujson.Str(s) => Right(s)
      case other        => Left(s"column $name is not a string: $other")
    }

  private def nodeFrom(
      row: ujson.Value,
      idCol: String,
      propsCol: String,
      label: NeptuneLabel
  ): Either[String, GraphNode] =
    for
      id <- str(row, idCol)
      p <- field(row, propsCol)
      props <- GraphValues.nodeProperties(label.toString, p)
    yield GraphNode(id, label.toString, props)

  private def relFrom(row: ujson.Value, relType: NeptuneRelType): Either[String, GraphRel] =
    for
      id <- str(row, "edgeId")
      s <- str(row, "startId")
      e <- str(row, "endId")
      p <- field(row, "edgeProps")
      props <- GraphValues.relProperties(relType.toString, p)
    yield GraphRel(id, relType.toString, s, e, props)

  private def all[X, A](xs: Vector[X])(f: X => Either[String, A]): Either[String, Vector[A]] =
    xs.foldLeft[Either[String, Vector[A]]](Right(Vector.empty))((acc, x) =>
      for a <- acc; v <- f(x) yield a :+ v
    )

  private def single(
      q: Either[String, CypherQuery],
      label: NeptuneLabel
  ): Either[String, Option[GraphNode]] =
    for
      query <- q
      rs <- rows(query)
      nodes <- all(rs)(nodeFrom(_, "nodeId", "props", label))
      _ <- if nodes.size <= 1 then Right(()) else Left(s"${query.template}: more than one row")
    yield nodes.headOption

  def researcherGraphRunIds(limit: Int): Either[String, Set[String]] =
    for
      q <- templates.researcherGraphRunIds(limit)
      rs <- rows(q)
      ids <- all(rs)(r => str(r, "graphRunId"))
    yield ids.toSet

  def researcherById(researcherId: String): Either[String, Option[GraphNode]] =
    single(templates.researcherById(researcherId), NeptuneLabel.Researcher)

  def researchersByNameKey(nameKey: String, limit: Int): Either[String, Vector[GraphNode]] =
    for
      q <- templates.researchersByNameKey(nameKey, limit)
      rs <- rows(q)
      nodes <- all(rs)(nodeFrom(_, "nodeId", "props", NeptuneLabel.Researcher))
    yield nodes.take(limit)

  def metrics(researcherId: String, windowId: String): Either[String, Option[GraphNode]] =
    single(
      templates.metricsByResearcherAndWindow(researcherId, windowId),
      NeptuneLabel.ResearcherMetrics
    )

  def coauthors(
      researcherId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[CoauthorHit]] =
    for
      q <- templates.coauthorsInWindow(researcherId, windowId, limit)
      rs <- rows(q)
      hits <- all(rs)(r =>
        for
          c <- nodeFrom(r, "coauthorId", "coauthorProps", NeptuneLabel.Researcher)
          e <- relFrom(r, NeptuneRelType.COAUTHORED_WITH)
        yield CoauthorHit(c, e)
      )
    yield hits.take(limit)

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
  ): Either[String, Vector[(Vector[String], Vector[String])]] =
    val data = detype(result) match
      case ujson.Obj(m) => m.getOrElse("data", ujson.Arr())
      case other        => other
    val items = data match
      case ujson.Arr(xs) => Right(xs.toVector)
      case ujson.Null    => Right(Vector.empty)
      case other         => Left(s"T5: unexpected Gremlin data $other")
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
            if ids.size != 2 * depth + 1 then Left(s"T5: path of ${ids.size} items at depth $depth")
            else if vertices.head != req.sourceId || vertices.last != req.targetId then
              Left("T5: path does not run from source to target")
            else if !vertices.forall(IdFormats.isResearcherId) then
              Left("T5: a path vertex is not a researcher ID")
            else if !edges.forall(IdFormats.CoauthorEdgeIdForm.matches) then
              Left("T5: a path edge is not a coauthor edge ID")
            else Right((vertices, edges))
          case _ => Left(s"T5: a path result has no ID list: $p")
      }
    )

  def shortestPath(
      sourceId: String,
      targetId: String,
      windowId: String,
      maxDepth: Int
  ): Either[String, CoauthorPath] =
    templates.pathRequest(sourceId, targetId, windowId, maxDepth).flatMap { req =>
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
      def level(depth: Int): Either[String, CoauthorPath] =
        if depth > req.maxDepth then Right(notConnected)
        else
          val found = for
            q <- templates.pathAtDepth(req, depth)
            result <- attempt("T5")(client.gremlin(q.text, q.timeoutMs))
            paths <- decodePaths(result, req, depth)
          yield paths
          found.flatMap { paths =>
            if paths.isEmpty then level(depth + 1)
            else
              val byVertices = paths.toMap
              val chosen = GraphStore.tieBreak(paths.map(_._1).distinct)
              val edgeIds = byVertices(chosen)
              for
                q <- templates.pathEdges(edgeIds)
                rs <- rows(q)
                rels <- all(rs)(relFrom(_, NeptuneRelType.COAUTHORED_WITH))
                byId = rels.map(r => r.id -> r).toMap
                ordered <- all(edgeIds)(id => byId.get(id).toRight(s"T5: edge $id not found"))
                _ <- ordered.zip(chosen.zip(chosen.tail)).find { (r, ab) =>
                  Set(r.startId, r.endId) != Set(ab._1, ab._2) ||
                  !r.str("windowId").contains(req.windowId)
                } match
                  case Some((r, _)) => Left(s"T5: edge ${r.id} does not join its path neighbours")
                  case None         => Right(())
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

  private def withMetrics(r: ujson.Value): Either[String, ResearcherWithMetrics] =
    for
      researcher <- nodeFrom(r, "nodeId", "props", NeptuneLabel.Researcher)
      m <- nodeFrom(r, "metricsId", "metricsProps", NeptuneLabel.ResearcherMetrics)
    yield ResearcherWithMetrics(researcher, m)

  def communityMembers(
      communityId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[ResearcherWithMetrics]] =
    for
      q <- templates.communityMembers(communityId, windowId, limit)
      rs <- rows(q)
      out <- all(rs)(withMetrics)
    yield out.take(limit)

  def topResearchers(
      metric: RankMetric,
      windowId: String,
      limit: Int
  ): Either[String, Vector[RankedResearcher]] =
    for
      q <- templates.topResearchers(metric, windowId, limit)
      rs <- rows(q)
      out <- all(rs)(withMetrics)
      ranked <- out.zipWithIndex.foldLeft[Either[String, Vector[RankedResearcher]]](
        Right(Vector.empty)
      ) { case (acc, (rm, i)) =>
        for
          a <- acc
          v <- rm.metrics.properties
            .get(metric.property)
            .toRight(s"T7: row ${i + 1} has no ${metric.property}")
        yield a :+ RankedResearcher(i + 1, v, rm.researcher, rm.metrics)
      }
    yield ranked.take(limit)

  def workById(workId: String): Either[String, Option[GraphNode]] =
    single(templates.workById(workId), NeptuneLabel.Work)

  def institutions(researcherId: String, limit: Int): Either[String, Vector[InstitutionHit]] =
    for
      q <- templates.institutionsOfResearcher(researcherId, limit)
      rs <- rows(q)
      hits <- all(rs)(r =>
        for
          i <- nodeFrom(r, "institutionId", "institutionProps", NeptuneLabel.Institution)
          e <- relFrom(r, NeptuneRelType.AFFILIATED_WITH)
        yield InstitutionHit(i, e)
      )
    yield hits.take(limit)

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
          catch case NonFatal(e) => Left(s"start loader job failed: ${e.getMessage}")

  def bulkLoadStatus(loadId: String): Either[String, BulkLoadStatus] =
    if loadId == null || !GraphTemplates.GremlinSafe.matches(loadId) then Left("invalid load ID")
    else
      attempt("GetLoaderJobStatus")(client.loaderJobStatus(loadId)).flatMap(
        NeptuneGraphStore.decodeStatus(loadId, _)
      )

object NeptuneGraphStore:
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

  private def classify[A](what: String)(op: => A): A =
    try op
    catch
      case e: SdkServiceException
          if e.statusCode == 429 || e.statusCode == 503 || e.isThrottlingException =>
        throw TransientStorageException(s"Neptune $what: transient ${e.statusCode}", e)
      case e: SdkClientException
          if e.retryable() && !e.isInstanceOf[ApiCallTimeoutException] &&
            !e.isInstanceOf[ApiCallAttemptTimeoutException] =>
        throw TransientStorageException(s"Neptune $what: client failure", e)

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
