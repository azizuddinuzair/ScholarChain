package scholarchain.services.app

import scholarchain.core.api.{ApiErrorCode, ApiPaths, ApiProblem}
import scholarchain.services.http.{Http, RequestContext, Route}

/** Route tables. Every handler is thin: it extracts path parameters, query parameters, headers, or
  * the bounded body, and calls one application-service method; retrieval, graph traversal,
  * synthesis, and verification live in rag and storage behind the ports.
  */
object Routes:
  private def noQuery(ctx: RequestContext): Either[ApiProblem, Unit] =
    Either.cond(
      ctx.query.isEmpty,
      (),
      ApiProblem(ApiErrorCode.INVALID_FIELD, "unknown query parameter")
    )

  /** query-api: queries, jobs, explain, and a query's evidence. */
  def queryApi(s: QueryService): Vector[Route] = Vector(
    Route.post(ApiPaths.Query)(ctx =>
      for
        _ <- noQuery(ctx)
        body <- ctx.body()
        r <- s.postQuery(body, ctx.headers.get(Http.IdempotencyKeyHeader), ctx.traceId)
      yield r
    ),
    Route.get(s"${ApiPaths.Version}/jobs/{jobId}")(ctx =>
      noQuery(ctx).flatMap(_ => s.job(ctx.param("jobId")))
    ),
    Route.get(s"${ApiPaths.Version}/jobs/{jobId}/result")(ctx =>
      noQuery(ctx).flatMap(_ => s.jobResult(ctx.param("jobId")))
    ),
    Route.get(s"${ApiPaths.Version}/explain/{queryId}")(ctx =>
      noQuery(ctx).flatMap(_ => s.explain(ctx.param("queryId"), ctx.traceId))
    ),
    Route.get(s"${ApiPaths.Version}/queries/{queryId}/evidence")(ctx =>
      noQuery(ctx).flatMap(_ => s.queryEvidence(ctx.param("queryId"), ctx.traceId))
    )
  )

  /** query-api operator routes (Phase 14 retrieval repair): the graph-query probe. Authenticated
    * and rate-limited like every route except `/healthz` and `/readyz`.
    */
  def admin(p: GraphProbeService): Vector[Route] = Vector(
    Route.get(GraphProbeService.Path)(ctx => p.probe(ctx.query, ctx.traceId))
  )

  /** evidence-graph-api: evidence items, graph nodes, bounded neighbourhoods. */
  def evidenceGraphApi(s: EvidenceGraphService): Vector[Route] = Vector(
    Route.get(s"${ApiPaths.Version}/evidence/{evidenceId}")(ctx =>
      s.evidence(ctx.param("evidenceId"), ctx.query, ctx.traceId)
    ),
    Route.get(s"${ApiPaths.Version}/graph/nodes/{nodeId}")(ctx =>
      s.node(ctx.param("nodeId"), ctx.query)
    ),
    Route.get(s"${ApiPaths.Version}/graph/nodes/{nodeId}/neighbors")(ctx =>
      s.neighbors(ctx.param("nodeId"), ctx.query)
    )
  )
