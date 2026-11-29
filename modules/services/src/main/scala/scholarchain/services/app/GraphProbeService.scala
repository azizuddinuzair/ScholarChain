package scholarchain.services.app

import scholarchain.core.api.{ApiErrorCode, ApiPaths, ApiProblem}
import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.ids.IdFormats
import scholarchain.services.http.{JsonLog, Response, ServiceMetrics}
import scholarchain.services.resilience.GuardedGraphStore
import scholarchain.storage.graph.GraphQueryProbe

/** `GET /v1/query/graph-probe?researcherId=<id>[&windowId=<window>]` (Phase 14 retrieval repair):
  * runs the storage graph-query probe ([[GraphQueryProbe]]) once for one researcher and returns its
  * per-read report (`name`, `ok`, `rows`, `latencyMs`, `errorClass`, plus `allOk`). It holds no
  * graph logic: it validates the two query parameters and calls the probe on the probe's graph port
  * ([[GraphView.probe]]: the same template timeout and bounded pool as the workflow, its own
  * breaker). The route needs the bearer token and is rate-limited like every authenticated route.
  *
  *   - `researcherId` (required, exactly once): a researcher ID (`sc:researcher:...`); else 400.
  *   - `windowId` (optional, at most once): a window ID; default `spark.allYearsWindowId`.
  *   - Any other parameter is 400.
  *
  * A failed read is reported by its error class only ([[GuardedGraphStore.errorClass]]: the guard's
  * timeout, open breaker, and full pool, or the storage class); never a store message. A report
  * with failed reads is still 200: the probe ran, and `allOk` is false.
  */
final class GraphProbeService(
    config: ScholarChainConfig,
    view: () => Either[ApiProblem, GraphView],
    metrics: ServiceMetrics,
    log: JsonLog,
    nanoTime: () => Long = () => System.nanoTime()
):
  import GraphProbeService.*

  private def single(
      query: Map[String, Vector[String]],
      name: String
  ): Either[ApiProblem, Option[String]] =
    query.get(name) match
      case None                          => Right(None)
      case Some(Vector(v)) if v.nonEmpty => Right(Some(v))
      case Some(_)                       =>
        Left(ApiProblem(ApiErrorCode.INVALID_FIELD, s"$name must be given once and not be empty"))

  def probe(query: Map[String, Vector[String]], traceId: String): Either[ApiProblem, Response] =
    for
      _ <- Either.cond(
        query.keySet.subsetOf(Parameters),
        (),
        ApiProblem(ApiErrorCode.INVALID_FIELD, "unknown query parameter")
      )
      rid <- single(query, ResearcherIdParam).flatMap(
        _.toRight(ApiProblem(ApiErrorCode.INVALID_FIELD, "researcherId is required"))
      )
      _ <- Either.cond(
        IdFormats.isResearcherId(rid),
        (),
        ApiProblem(ApiErrorCode.INVALID_FIELD, "researcherId must be a researcher ID")
      )
      window <- single(query, WindowIdParam).map(_.getOrElse(config.spark.allYearsWindowId))
      _ <- Either.cond(
        window.length <= MaxWindowIdChars && IdFormats.WindowIdForm.matches(window),
        (),
        ApiProblem(ApiErrorCode.INVALID_FIELD, "windowId must be a window ID")
      )
      v <- view()
      report <- GraphQueryProbe
        .run(
          v.probe.getOrElse(v.graph),
          rid,
          window,
          classify = GuardedGraphStore.errorClass,
          nanoTime = nanoTime
        )
        .left
        .map(_ => ApiProblem(ApiErrorCode.INVALID_FIELD, "the probe input is invalid"))
    yield
      val failed = report.results.count(!_.ok)
      metrics.increment("graphProbe.runs")
      if failed > 0 then metrics.increment("graphProbe.failedRuns")
      log.info(
        traceId,
        "graph-probe",
        "allOk" -> report.allOk,
        "reads" -> report.results.size.toDouble,
        "failedReads" -> failed.toDouble,
        "errorClasses" -> ujson.Arr.from(
          report.results.flatMap(_.errorClass).distinct.sorted.map(ujson.Str(_))
        )
      )
      val body = report.toJson
      body("graphRunId") = v.graphRunId
      Response.json(200, body)

object GraphProbeService:
  /** The route template (query-api). It lies under `/v1/query*`, a prefix the ALB forwards to
    * query-api (infra/terraform/modules/ingress/main.tf, route "query-api"); `/v1/graph*` goes to
    * evidence-graph-api, which does not host the probe. Exact template match, so it does not
    * collide with `POST /v1/query`. Phase 14 retrieval repair 01 (R1) moved it from
    * `/v1/admin/graph-probe`, which the ALB never routed; there is no alias.
    */
  val Path: String = s"${ApiPaths.Query}/graph-probe"

  val ResearcherIdParam: String = "researcherId"
  val WindowIdParam: String = "windowId"
  val Parameters: Set[String] = Set(ResearcherIdParam, WindowIdParam)

  /** Longest window ID the probe accepts (the storage probe's own bound). */
  val MaxWindowIdChars: Int = 64
