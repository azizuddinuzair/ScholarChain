package scholarchain.services.evidencegraph

import java.util.concurrent.atomic.AtomicReference

import scholarchain.core.config.ServiceName
import scholarchain.services.app.*
import scholarchain.services.compose.*
import scholarchain.services.http.Readiness
import scholarchain.services.resilience.GuardedGraphStore

/** evidence-graph-api: `GET /v1/evidence/{evidenceId}?queryId=...`, `GET /v1/graph/nodes/{nodeId}`,
  * `GET /v1/graph/nodes/{nodeId}/neighbors`, and the operations endpoints, on
  * `api.ports.evidenceGraphApi`. It reads the graph through the guarded graph port and stored
  * queries through the audit store; it makes no LLM call and uses no queue.
  *
  * Start from the repository root (the local graph needs more than 1 GiB of heap): `java -Xmx1536m
  * -cp <services jar> scholarchain.services.evidencegraph.EvidenceGraphApiMain`.
  */
object EvidenceGraphApiMain:
  def main(args: Array[String]): Unit =
    val service = ServiceName.EVIDENCE_GRAPH_API
    if args.nonEmpty then ServiceMain.die(service, "takes no arguments")
    val b = ServiceMain.base(service, sys.env)
    val config = b.config
    val audit = ServiceRuntime
      .audit(config, b.label, writes = false)
      .fold(ServiceMain.die(service, _), identity)
    val breakers = ServiceRuntime.breakers(config)
    val loaded = AtomicReference[Loaded[GraphView]](Loaded.Loading)
    val graph = () =>
      loaded.get match
        case Loaded.Ready(g) => Right(g)
        case other           => Left(ServiceRuntime.notReady(other))
    val svc = EvidenceGraphService(config, graph, audit.reader, b.downstream, GraphExplorer(config))
    val readiness = () =>
      val checks = Vector(
        "graph" -> ServiceRuntime.loadedStatus(loaded.get),
        "vectors" -> "not-used",
        "stores" -> "not-used",
        "queue" -> "not-used",
        "audit" -> ServiceRuntime.check(b.storePool, config.api.timeouts.storeMs)(
          audit.reader.ping()
        )
      )
      Readiness(checks.forall((_, v) => v == "ok" || v == "not-used"), checks)
    val extra = () => Vector("breakers" -> ServiceRuntime.breakerMetrics(breakers))
    val server = ServiceMain.server(b, Routes.evidenceGraphApi(svc), readiness, extra)
    val port = server.start(config.api.ports.evidenceGraphApi)
    b.log.info(b.traceId, "started", "port" -> port.toDouble, "runLabel" -> b.label)
    ServiceMain.loadInto(loaded, b, "graph") {
      ServiceRuntime
        .loadGraph(config)
        .map((g, runId) =>
          GraphView(
            GuardedGraphStore(g, breakers.graph, b.graphPool, config.retrieval.graphTimeoutMs),
            runId
          )
        )
    }
    ServiceMain.block(
      b,
      () =>
        server.stop()
        audit.close()
    )
