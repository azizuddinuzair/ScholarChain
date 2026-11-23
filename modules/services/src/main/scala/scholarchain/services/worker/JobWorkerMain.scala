package scholarchain.services.worker

import java.util.concurrent.atomic.AtomicReference

import scholarchain.core.config.ServiceName
import scholarchain.services.app.*
import scholarchain.services.compose.*
import scholarchain.services.http.Readiness

/** job-worker: consumes the job queue (`switches.queue`), runs each job through the Phase 9
  * QueryWorkflow, records job transitions and answers in the job and answer stores, and handles the
  * dead-letter path. Its HTTP server on `api.ports.jobWorker` has only the operations endpoints.
  *
  * Start from the repository root (the local graph needs more than 1 GiB of heap): `java -Xmx1536m
  * -cp <services jar> scholarchain.services.worker.JobWorkerMain [--cap-dollars D] [--cap-calls N]
  * [--no-semantic]`.
  */
object JobWorkerMain:
  def main(args: Array[String]): Unit =
    val service = ServiceName.JOB_WORKER
    val opts = MainOptions
      .parse(args.toSeq)
      .fold(e => ServiceMain.die(service, s"$e\n${MainOptions.Usage}"), identity)
    val b = ServiceMain.base(service, sys.env)
    val config = b.config
    val stores = ServiceMain.stores(b)
    val queue = ServiceMain.queue(b)
    val audit = ServiceRuntime
      .audit(config, b.label, writes = true)
      .fold(ServiceMain.die(service, _), identity)
    val breakers = ServiceRuntime.breakers(config)
    val loaded = AtomicReference[Loaded[(WorkflowEngine, GraphView)]](Loaded.Loading)
    val engine = () =>
      loaded.get match
        case Loaded.Ready((e, _)) => Right(e)
        case other                => Left(ServiceRuntime.notReady(other))
    val worker = JobWorker(config, engine, stores, queue, b.downstream, b.metrics, b.log)
    val timeout = config.api.timeouts.storeMs
    val readiness = () =>
      val l = loaded.get
      val checks = Vector(
        "graph" -> ServiceRuntime.loadedStatus(l),
        "vectors" -> (if opts.semantic then ServiceRuntime.loadedStatus(l) else "not-used"),
        "stores" -> ServiceRuntime.check(b.storePool, timeout)(stores.ping()),
        "queue" -> ServiceRuntime.check(b.storePool, timeout)(queue.ping()),
        "audit" -> ServiceRuntime.check(b.storePool, timeout)(audit.reader.ping())
      )
      Readiness(checks.forall((_, v) => v == "ok" || v == "not-used"), checks)
    val extra = () =>
      val llm = loaded.get match
        case Loaded.Ready((e, _)) => e.llm
        case _                    => None
      Vector(
        "llm" -> ServiceRuntime.llmMetrics(llm),
        "breakers" -> ServiceRuntime.breakerMetrics(breakers),
        "queue" -> ServiceRuntime.queueMetrics(queue)
      )
    val server = ServiceMain.server(b, Vector.empty, readiness, extra)
    val port = server.start(config.api.ports.jobWorker)
    b.log.info(b.traceId, "started", "port" -> port.toDouble, "runLabel" -> b.label)
    worker.start()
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
        b.traceId
      )
    }
    ServiceMain.block(
      b,
      () =>
        worker.stop()
        server.stop()
        queue.close()
        stores.close()
        audit.close()
    )
