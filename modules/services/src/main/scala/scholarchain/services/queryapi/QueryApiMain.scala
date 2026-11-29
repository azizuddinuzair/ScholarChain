package scholarchain.services.queryapi

import java.util.concurrent.atomic.AtomicReference

import scholarchain.core.config.ServiceName
import scholarchain.services.app.*
import scholarchain.services.compose.*
import scholarchain.services.http.Pools

/** query-api: `POST /v1/query`, `GET /v1/jobs/{jobId}`, `GET /v1/jobs/{jobId}/result`,
  * `GET /v1/explain/{queryId}`, `GET /v1/queries/{queryId}/evidence`, the graph-query probe
  * `GET /v1/query/graph-probe` (token required), and the operations endpoints, on
  * `api.ports.queryApi`.
  *
  * Start from the repository root (relative `config/` and `target/` paths), with the heap bounded
  * within `localGraph.maxHeap` when the local graph backend is used (the real graph needs more than
  * 1 GiB: -Xmx1g ran out of memory while loading; -Xmx1536m loaded it in the Phase 10 smoke): `java
  * -Xmx1536m -cp <services jar> scholarchain.services.queryapi.QueryApiMain [--cap-dollars D]
  * [--cap-calls N] [--no-semantic]`. The HTTP server answers `/healthz` at once; `/readyz` turns
  * ready when the graph, vectors, and workflow are loaded and the stores, queue, and audit store
  * answer.
  */
object QueryApiMain:
  def main(args: Array[String]): Unit =
    val service = ServiceName.QUERY_API
    val opts = MainOptions
      .parse(args.toSeq)
      .fold(e => ServiceMain.die(service, s"$e\n${MainOptions.Usage}"), identity)
    val b = ServiceMain.base(service, sys.env)
    val config = b.config
    val stores = ServiceMain.stores(b)
    val queue = ServiceMain.queue(b)
    val ports = StartupPorts.live(config)
    val audit = ServiceRuntime
      .audit(config, b.label, writes = true, ports)
      .fold(ServiceMain.die(service, _), identity)
    val breakers = ServiceRuntime.breakers(config)
    val loaded = AtomicReference[Loaded[(WorkflowEngine, GraphView)]](Loaded.Loading)
    val workflowPool = Pools.bounded(
      s"${service.id}-workflow",
      config.api.threadPool.maxThreads,
      config.api.threadPool.maxQueuedRequests
    )
    val engine = () =>
      loaded.get match
        case Loaded.Ready((e, _)) => Right(e)
        case other                => Left(ServiceRuntime.notReady(other))
    val queries = QueryService(
      config,
      engine,
      stores,
      queue,
      audit.reader,
      b.downstream,
      workflowPool,
      b.metrics,
      b.log
    )
    val timeout = config.api.timeouts.storeMs
    val readiness = () =>
      ServiceRuntime.workflowReadiness(
        loaded.get,
        opts.semantic,
        b.storePool,
        timeout,
        stores,
        queue,
        audit.reader
      )
    val extra = () =>
      val llm = loaded.get match
        case Loaded.Ready((e, _)) => e.llm
        case _                    => None
      Vector(
        "llm" -> ServiceRuntime.llmMetrics(llm),
        "breakers" -> ServiceRuntime.breakerMetrics(breakers),
        "queue" -> ServiceRuntime.queueMetrics(queue)
      )
    val probe = GraphProbeService(
      config,
      () =>
        loaded.get match
          case Loaded.Ready((_, view)) => Right(view)
          case other                   => Left(ServiceRuntime.notReady(other)),
      b.metrics,
      b.log
    )
    val server = ServiceMain.server(
      b,
      Routes.queryApi(queries) ++ Routes.admin(probe),
      readiness,
      extra
    )
    val port = server.start(config.api.ports.queryApi)
    b.log.info(b.traceId, "started", "port" -> port.toDouble, "runLabel" -> b.label)
    ServiceMain.loadInto(loaded, b, "workflow") {
      ServiceRuntime.engine(
        config,
        b.env,
        service,
        b.label,
        opts,
        audit.writer.get,
        breakers,
        b.graphPool,
        b.vectorPool,
        b.metrics,
        b.log,
        b.traceId,
        ports
      )
    }
    ServiceMain.block(
      b,
      () =>
        server.stop()
        queue.close()
        stores.close()
        audit.close()
    )
