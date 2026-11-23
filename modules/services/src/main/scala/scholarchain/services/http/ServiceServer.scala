package scholarchain.services.http

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.{
  ArrayBlockingQueue,
  BlockingQueue,
  Semaphore,
  SynchronousQueue,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeUnit
}
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}

import scholarchain.core.api.{ApiErrorCode, ApiPaths, ApiProblem}
import scholarchain.core.config.{ApiConfig, ServiceName, ThreadPoolConfig}

/** Bounded daemon thread pools. */
object Pools:
  def daemonFactory(prefix: String): ThreadFactory =
    val n = AtomicInteger(0)
    r =>
      val t = Thread(r, s"$prefix-${n.incrementAndGet()}")
      t.setDaemon(true)
      t

  private def queue(capacity: Int): BlockingQueue[Runnable] =
    if capacity <= 0 then SynchronousQueue[Runnable]() else ArrayBlockingQueue[Runnable](capacity)

  /** A fixed pool of `threads` threads with a bounded queue of `queued` tasks; a task beyond that
    * is rejected (RejectedExecutionException).
    */
  def bounded(prefix: String, threads: Int, queued: Int): ThreadPoolExecutor =
    ThreadPoolExecutor(
      threads,
      threads,
      60L,
      TimeUnit.SECONDS,
      queue(queued),
      daemonFactory(prefix),
      ThreadPoolExecutor.AbortPolicy()
    )

  /** The request pool of the HTTP server (`api.threadPool`). Exchanges beyond the queue run on the
    * accepting thread, where [[ServiceServer]] answers them with 503 at once because no request
    * permit is free.
    */
  def requests(prefix: String, cfg: ThreadPoolConfig): ThreadPoolExecutor =
    ThreadPoolExecutor(
      cfg.maxThreads,
      cfg.maxThreads,
      60L,
      TimeUnit.SECONDS,
      queue(cfg.maxQueuedRequests),
      daemonFactory(prefix),
      ThreadPoolExecutor.CallerRunsPolicy()
    )

/** What `/readyz` reports: ready or not, and one short status word per dependency check (no paths,
  * endpoints, or secrets).
  */
final case class Readiness(ready: Boolean, checks: Vector[(String, String)])

/** The HTTP front of one service over the JDK HTTP server. For every request it: resolves the trace
  * ID (`traceparent`, `X-Request-Id`, or generated), matches the route table, checks the bearer
  * token and the rate limit on authenticated routes, runs the route's handler inside a bounded
  * request permit, maps every failure to an api-error-v1 body carrying the trace ID, returns the
  * trace ID in the `X-Trace-Id` and `X-Request-Id` headers, records metrics, and writes one JSON
  * log line. `/healthz` (liveness, no dependency call) and `/readyz` are unauthenticated;
  * `/metrics` needs the token.
  */
final class ServiceServer(
    service: ServiceName,
    api: ApiConfig,
    routes: Vector[Route],
    auth: BearerAuth,
    rateLimiter: RateLimiter,
    metrics: ServiceMetrics,
    log: JsonLog,
    readiness: () => Readiness,
    metricsExtra: () => Vector[(String, ujson.Value)]
):
  private val permits = Semaphore(api.threadPool.maxThreads)
  @volatile private var server: Option[HttpServer] = None
  @volatile private var pool: Option[ThreadPoolExecutor] = None

  private val opsRoutes: Vector[Route] = Vector(
    Route.get(ApiPaths.Healthz, auth = false)(_ =>
      Right(Response.json(200, ujson.Obj("status" -> "ok", "service" -> service.id)))
    ),
    Route.get(ApiPaths.Readyz, auth = false) { _ =>
      val r = readiness()
      Right(
        Response.json(
          if r.ready then 200 else 503,
          ujson.Obj(
            "status" -> (if r.ready then "ready" else "not-ready"),
            "service" -> service.id,
            "checks" -> ujson.Obj.from(r.checks.map((k, v) => k -> ujson.Str(v)))
          )
        )
      )
    },
    Route.get(ApiPaths.Metrics)(_ => Right(Response.json(200, metrics.snapshot(metricsExtra()))))
  )

  private val table: Vector[Route] = opsRoutes ++ routes

  /** Handles one exchange (also called directly by tests through [[handle]]). */
  private val handler: HttpHandler = (ex: HttpExchange) =>
    try handle(ex)
    finally ex.close()

  private def headersOf(ex: HttpExchange): Headers =
    Headers(ex.getRequestHeaders.asScala.toMap.map((k, v) => k -> v.asScala.toVector))

  private def handle(ex: HttpExchange): Unit =
    val t0 = System.nanoTime()
    val headers = headersOf(ex)
    val traceId = Http.traceIdOf(headers)
    val method = ex.getRequestMethod
    val rawPath = Option(ex.getRequestURI.getRawPath).getOrElse("/")
    val matched = table.iterator
      .map(r => r -> r.template.matchPath(rawPath))
      .collect { case (r, Some(m)) => (r, m) }
      .toVector
    val (label, response) = matched.find(_._1.method == method) match
      case None =>
        val label = matched.headOption.map(_._1.template.text).getOrElse("unmatched")
        label -> Response.error(
          ApiProblem(ApiErrorCode.NOT_FOUND, s"no route for this method and path"),
          traceId
        )
      case Some((route, params)) =>
        route.template.text -> run(ex, route, params, headers, traceId)
    val latencyMs = (System.nanoTime() - t0) / 1000000L
    write(ex, response, traceId)
    metrics.recordRequest(label, response.status, latencyMs)
    log.info(
      traceId,
      "request",
      "method" -> method,
      "route" -> label,
      "status" -> response.status,
      "latencyMs" -> latencyMs.toDouble
    )

  private def run(
      ex: HttpExchange,
      route: Route,
      params: Either[ApiProblem, Map[String, String]],
      headers: Headers,
      traceId: String
  ): Response =
    val isLiveness = route.template.text == ApiPaths.Healthz
    if !isLiveness && !permits.tryAcquire() then
      Response.error(ApiProblem(ApiErrorCode.NOT_READY, "the service is at capacity"), traceId)
    else
      try
        val result = for
          caller <-
            if route.authenticated then auth.check(headers.get("Authorization"))
            else Right("anonymous")
          _ <- if route.authenticated then rateLimiter.acquire(caller) else Right(())
          p <- params
          query <- Http.parseQuery(ex.getRequestURI.getRawQuery)
          ctx = RequestContext(
            method = route.method,
            routeTemplate = route.template.text,
            params = p,
            query = query,
            headers = headers,
            traceId = traceId,
            body = () =>
              Http.readBody(
                ex.getRequestBody,
                headers.get("Content-Length"),
                api.maxRequestBytes
              )
          )
          r <- route.handle(ctx)
        yield r
        result.fold(Response.error(_, traceId), identity)
      catch
        case NonFatal(e) =>
          log.error(
            traceId,
            "unhandled",
            "route" -> route.template.text,
            "exception" -> e.getClass.getSimpleName
          )
          Response.error(
            ApiProblem(ApiErrorCode.INTERNAL, "an unexpected failure occurred"),
            traceId
          )
      finally if !isLiveness then permits.release()

  private def write(ex: HttpExchange, r: Response, traceId: String): Unit =
    try
      val h = ex.getResponseHeaders
      h.set("Content-Type", "application/json; charset=utf-8")
      h.set("Cache-Control", "no-store")
      h.set(Http.TraceHeader, traceId)
      h.set(Http.RequestIdHeader, traceId)
      r.headers.foreach((k, v) => h.set(k, v))
      val bytes = r.body.getBytes(StandardCharsets.UTF_8)
      ex.sendResponseHeaders(r.status, if bytes.isEmpty then -1L else bytes.length.toLong)
      if bytes.nonEmpty then
        val os = ex.getResponseBody
        os.write(bytes)
        os.flush()
    catch case NonFatal(_) => () // the client went away; nothing else to do

  /** Starts listening on `api.bindHost:port` (port 0 picks a free port); returns the bound port. */
  def start(port: Int): Int = synchronized {
    val s = HttpServer.create(InetSocketAddress(api.bindHost, port), 0)
    val p = Pools.requests(s"${service.id}-http", api.threadPool)
    s.createContext("/", handler)
    s.setExecutor(p)
    s.start()
    server = Some(s)
    pool = Some(p)
    s.getAddress.getPort
  }

  def stop(): Unit = synchronized {
    server.foreach(_.stop(0))
    pool.foreach(_.shutdownNow())
    server = None
    pool = None
  }
