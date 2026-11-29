package scholarchain.services.compose

import java.lang.management.ManagementFactory
import java.nio.file.{Path, Paths}
import java.time.{Instant, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.concurrent.{CountDownLatch, ExecutorService}
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.api.{ApiErrorCode, ApiProblem}
import scholarchain.core.config.*
import scholarchain.core.embedding.Embedder
import scholarchain.core.ids.StableHash
import scholarchain.rag.runtime.llm.{GuardedLlm, LlmGuardSettings, LlmProviders, LlmSpendLedger}
import scholarchain.rag.runtime.retrieval.{
  EvidenceFactory,
  QueryEmbeddingLedger,
  SemanticContextAgent,
  StageFailureEvent,
  StageFailurePolicy
}
import scholarchain.rag.runtime.workflow.QueryWorkflowBuilder
import scholarchain.services.app.*
import scholarchain.services.http.*
import scholarchain.services.resilience.*
import scholarchain.storage.embedding.SpendLedger
import scholarchain.storage.graph.{
  GraphAccess,
  GraphStore,
  HeapBound,
  LocalGraphMain,
  LocalGraphStore,
  NeptuneGraphStore
}
import scholarchain.storage.keyvalue.{KeyValueTables, LocalAuditStore, QueryAuditStore}
import scholarchain.storage.objectstore.{ObjectStore, S3ObjectBackend, TextStore}
import scholarchain.storage.service.{JobQueue, JobQueues, LocalQueueMode, ServiceStores}
import scholarchain.storage.vector.{InProcessVectorStore, S3VectorsBackend, VectorStore}

/** Command-line options of a service main. `--cap-dollars` and `--cap-calls` may only lower the
  * configured LLM run caps (`llm.runCaps`) of the process; `--no-semantic` turns semantic retrieval
  * (query embeddings and the vector store) off.
  */
final case class MainOptions(capDollars: Option[Double], capCalls: Option[Int], semantic: Boolean)

object MainOptions:
  val Usage: String = "[--cap-dollars <usd>] [--cap-calls <n>] [--no-semantic]"

  def parse(args: Seq[String]): Either[String, MainOptions] =
    def loop(rest: List[String], o: MainOptions): Either[String, MainOptions] = rest match
      case Nil                                               => Right(o)
      case "--no-semantic" :: t                              => loop(t, o.copy(semantic = false))
      case "--cap-dollars" :: v :: t if o.capDollars.isEmpty =>
        v.toDoubleOption
          .toRight(s"--cap-dollars needs a number")
          .flatMap(d => loop(t, o.copy(capDollars = Some(d))))
      case "--cap-calls" :: v :: t if o.capCalls.isEmpty =>
        v.toIntOption
          .toRight(s"--cap-calls needs a whole number")
          .flatMap(n => loop(t, o.copy(capCalls = Some(n))))
      case a :: _ => Left(s"unknown or repeated argument '$a'")
    loop(args.toList, MainOptions(None, None, semantic = true))

/** The circuit breakers of one process: one around the graph port, one around the LLM port. */
final case class Breakers(graph: CircuitBreaker, llm: CircuitBreaker)

/** Where a service reads and writes stored queries: the workflow's audit port (None for a read-only
  * service) and the reader explain and evidence use.
  */
final case class AuditAccess(
    writer: Option[QueryAuditStore],
    reader: AuditReader,
    close: () => Unit
)

/** Readiness of the background-loaded components (graph, vectors, workflow). */
enum Loaded[+A]:
  case Loading
  case Failed(reason: String)
  case Ready(value: A)

/** The live dependencies a service opens at start-up, each built from configuration only: the S3
  * object store (the vector-subset manifest and snapshot, and the semantic texts, all in the RAG
  * bucket, for `vectorSubset.serving.source = s3`), the read-only Neptune graph port, the DynamoDB
  * tables (`switches.stores = aws`), and the query embedder. In AWS mode a service needs no local
  * graph folder and no local vector directory. Tests inject fakes.
  */
final case class StartupPorts(
    s3Objects: () => Either[String, ObjectStore],
    neptune: () => Either[String, GraphStore],
    keyValueTables: () => Either[String, KeyValueTables],
    embedder: Map[String, String] => Either[String, Embedder]
)

object StartupPorts:
  private def errors(es: Vector[ConfigError]): String = es.map(_.message).mkString("; ")

  /** The live ports. The S3 object store is built at most once per process (no network call when
    * built) and shared by the graph-run lookup, the vector store, and the text store.
    */
  def live(config: ScholarChainConfig): StartupPorts =
    lazy val s3 = S3ObjectBackend.store(config.storage, config.emulator).left.map(errors)
    StartupPorts(
      () => s3,
      () =>
        NeptuneGraphStore
          .create(config.storage, GraphAccess.READ, config.emulator)
          .left
          .map(errors),
      () => KeyValueTables.live(config.storage, config.emulator).left.map(errors),
      env => SemanticContextAgent.voyageEmbedder(config, env)
    )

/** The composition root: it builds every port from configuration (`switches.graphBackend`,
  * `switches.vectorBackend`, `switches.llmProvider`, `switches.stores`, `switches.queue`; local
  * backends by default) and wires the application services. No business logic lives here.
  */
object ServiceRuntime:
  /** Run label of one service process: `svc-<service>-<UTC start>-<pid>` (folder-name safe). */
  def label(service: ServiceName, now: Instant): String =
    val ts =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(now)
    s"svc-${service.id}-$ts-${ProcessHandle.current().pid()}"

  def breakers(config: ScholarChainConfig): Breakers =
    Breakers(
      CircuitBreaker("graph", config.api.circuitBreaker),
      CircuitBreaker("llm", config.api.circuitBreaker)
    )

  private def errors(es: Vector[ConfigError]): String = es.map(_.message).mkString("; ")

  /** The graph port `switches.graphBackend` selects, with the graph run of the vector subset. The
    * local backend loads the graph into this JVM (its heap must be bounded within
    * `localGraph.maxHeap`). The graph run comes from the vector-subset manifest
    * (`vectorSubset.serving`: the local directory, or for the s3 source the manifest key in the RAG
    * bucket through `ports.s3Objects`), never from a command-line flag. The Neptune backend reads
    * no local folder.
    */
  def loadGraph(
      config: ScholarChainConfig,
      ports: StartupPorts
  ): Either[String, (GraphStore, String)] =
    for
      runId <- LocalGraphMain.graphRunFromSubset(config, ports.s3Objects)
      g <- config.switches.graphBackend match
        case GraphBackend.LOCAL =>
          HeapBound
            .check(
              config.localGraph,
              ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toSeq
            )
            .flatMap(_ =>
              LocalGraphStore
                .load(Paths.get(config.load.outputRoot), runId, config.storage.neptune, None)
            )
        case GraphBackend.NEPTUNE => ports.neptune()
    yield (g, runId)

  /** The vector port `switches.vectorBackend` selects, with a timeout on every read. The in-process
    * store reads the vector subset from the local directory or, for the s3 source, from the RAG
    * bucket through `ports.s3Objects`.
    */
  def vectors(
      config: ScholarChainConfig,
      pool: ExecutorService,
      ports: StartupPorts
  ): Either[String, VectorStore] =
    val v: Either[String, VectorStore] = config.switches.vectorBackend match
      case VectorBackend.INPROCESS => InProcessVectorStore.open(config, ports.s3Objects)
      case VectorBackend.S3VECTORS =>
        S3VectorsBackend.store(config.storage, config.emulator).left.map(errors)
    v.map(TimedVectorStore(_, pool, config.api.timeouts.vectorMs))

  /** Semantic retrieval as QueryMain builds it, with a per-service query-embedding ledger. */
  def semantic(
      config: ScholarChainConfig,
      env: Map[String, String],
      service: ServiceName,
      vectorPool: ExecutorService,
      ports: StartupPorts
  ): Either[String, (EvidenceFactory => SemanticContextAgent, String)] =
    for
      vs <- vectors(config, vectorPool, ports)
      texts <- TextStore.open(config, ports.s3Objects)
      embedder <- ports.embedder(env)
      ledgerPath = Paths
        .get(config.runtimeOutput.root)
        .resolve("query-embedding")
        .resolve(s"service-${service.id}")
        .resolve("query-embedding-ledger.jsonl")
      ledgerRun =
        "sc:run:" + StableHash.plainSha256(
          "scholarchain:query-embedding-ledger|" + ledgerPath.toAbsolutePath.normalize
        )
      spend <- SpendLedger.open(
        ledgerPath,
        ledgerRun,
        config.embedding.freeAllowanceTokens,
        config.embedding.pricePerMillionTokensUsd
      )
    yield
      val ledger = QueryEmbeddingLedger(
        spend,
        config.queryEmbedding.tokenCapPerPhase,
        config.embedding.estimate,
        () => Instant.now()
      )
      val make = (f: EvidenceFactory) =>
        SemanticContextAgent(
          embedder,
          vs,
          texts,
          config.storage.s3Vectors.indexes,
          f,
          ledger,
          config.queryEmbedding.queryInputType,
          config.spark.allYearsWindowId,
          config.retrieval.vectorLimit
        )
      (make, embedder.embeddingModelVersion)

  /** The guarded LLM of a process (`switches.llmProvider`) behind the LLM breaker, with its own
    * spend ledger under `<runtimeOutput.root>/service-llm/run=<label>/`.
    */
  def llm(
      config: ScholarChainConfig,
      env: Map[String, String],
      label: String,
      opts: MainOptions,
      breaker: CircuitBreaker
  ): Either[String, GuardedLlm] =
    for
      client <- LlmProviders.create(config, env)
      s <- LlmGuardSettings.from(config, opts.capDollars, opts.capCalls)
      ledger <- LlmSpendLedger.open(
        Paths
          .get(config.runtimeOutput.root)
          .resolve("service-llm")
          .resolve(s"run=$label")
          .resolve("llm-spend-ledger.jsonl"),
        label,
        s.prices
      )
    yield GuardedLlm.system(BreakerLlmClient(client, breaker), s, ledger)

  /** Trace ID written on a stage-failure log line of a run without a request trace (never the case
    * for a service request: every service workflow runs under the request's trace ID).
    */
  val UntracedStageFailure: String = "untraced"

  /** How the services type and log a failed retrieval stage (Phase 14 retrieval repair): the graph
    * classifier knows the guard's own messages ([[GuardedGraphStore.errorClass]]: template timeout
    * TIMEOUT, open breaker and full pool UNAVAILABLE) and the vector classifier those of
    * [[TimedVectorStore]], so a guarded timeout abstains with the retryable
    * RETRIEVAL_STAGE_UNAVAILABLE. With `log`, each failure is one service JSON log line
    * (`retrieval-stage-failed`) under the request's trace ID with the stage, error class, retryable
    * flag, template ID, and abstention reason, never a store message; without it, the rag default
    * (one JSON line on standard error).
    */
  def stageFailurePolicy(log: Option[JsonLog]): StageFailurePolicy =
    StageFailurePolicy(
      GuardedGraphStore.errorClass,
      TimedVectorStore.errorClass,
      log.fold(StageFailurePolicy.default.log)(l =>
        (e: StageFailureEvent) =>
          l.warn(
            e.traceId.getOrElse(UntracedStageFailure),
            "retrieval-stage-failed",
            "queryId" -> e.queryId,
            "stage" -> e.failure.stage,
            "errorClass" -> e.failure.errorClass,
            "retryable" -> e.failure.retryable,
            "template" -> e.failure.template.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
            "abstentionReason" -> e.failure.reason.toString
          )
      )
    )

  /** The live (with LLM) and dry (no LLM) workflows over the same ports, with the services'
    * stage-failure policy ([[stageFailurePolicy]]; `log` is the service log, None for the rag
    * default log).
    */
  def workflows(
      config: ScholarChainConfig,
      graph: GraphStore,
      graphRunId: String,
      semantic: Option[(EvidenceFactory => SemanticContextAgent, String)],
      llm: Option[GuardedLlm],
      audit: QueryAuditStore,
      log: Option[JsonLog] = None
  ): Either[String, WorkflowSet] =
    val policy = stageFailurePolicy(log)
    def build(g: Option[GuardedLlm]) =
      QueryWorkflowBuilder.build(
        config,
        graph,
        graphRunId,
        semantic.map(_._1),
        g,
        audit,
        semantic.map(_._2),
        stageFailures = policy
      )
    for
      dry <- build(None)
      live <- llm match
        case None    => Right(None)
        case Some(g) => build(Some(g)).map(Some(_))
    yield WorkflowSet(live, dry, llm)

  /** The audit port of a process (`switches.stores`): local stores under
    * `<runtimeOutput.root>/audit/` (a fresh `run=<label>` store when `writes`) or DynamoDB.
    */
  def audit(
      config: ScholarChainConfig,
      label: String,
      writes: Boolean,
      ports: StartupPorts
  ): Either[String, AuditAccess] =
    config.switches.stores match
      case StoreBackend.AWS =>
        ports
          .keyValueTables()
          .map(t =>
            AuditAccess(Option.when(writes)(t.queryAudit), StoreAuditReader(t.queryAudit), () => ())
          )
      case StoreBackend.LOCAL =>
        val own =
          if writes then
            LocalAuditStore
              .create(config.runtimeOutput, label, config.storage.dynamodb, config.storage.retry)
              .map(Some(_))
          else Right(None)
        own.map(o =>
          AuditAccess(
            o.map(_.queryAudit),
            LocalAuditDirectory(
              Paths.get(config.runtimeOutput.root).resolve("audit"),
              o,
              config.storage.dynamodb,
              config.storage.retry
            ),
            () => o.foreach(_.close())
          )
        )

  /** Graph, semantic retrieval, LLM, and workflows for query-api and job-worker. A missing LLM
    * provider (no key or model ID) leaves the live workflow out (dryRun only) instead of failing.
    */
  def engine(
      config: ScholarChainConfig,
      env: Map[String, String],
      service: ServiceName,
      label: String,
      opts: MainOptions,
      auditWriter: QueryAuditStore,
      b: Breakers,
      graphPool: ExecutorService,
      vectorPool: ExecutorService,
      metrics: ServiceMetrics,
      log: JsonLog,
      traceId: String,
      ports: StartupPorts
  ): Either[String, (WorkflowEngine, GraphView)] =
    for
      loadedGraph <- loadGraph(config, ports)
      (g, runId) = loadedGraph
      guarded = GuardedGraphStore(g, b.graph, graphPool, config.retrieval.graphTimeoutMs)
      sem <-
        if opts.semantic then semantic(config, env, service, vectorPool, ports).map(Some(_))
        else Right(None)
      llmOpt = llm(config, env, label, opts, b.llm) match
        case Left(reason) =>
          log.warn(traceId, "llm-disabled", "reason" -> reason)
          None
        case Right(l) => Some(l)
      wfs <- workflows(config, guarded, runId, sem, llmOpt, auditWriter, Some(log))
    yield
      val budget = llmOpt.map(l =>
        LlmBudget(config.api.llmBudget, () => l.ledger.lines, () => l.stoppedReason)
      )
      (
        WorkflowEngine(wfs, b.graph, b.llm, budget, metrics, log),
        GraphView(guarded, runId, Some(probeGraph(config, g, graphPool)))
      )

  /** The graph port of the graph-query probe (`GET /v1/query/graph-probe`): the same template
    * timeout and bounded pool as the workflow's port, behind its own breaker, so a probe of a
    * failing graph never opens the breaker that guards user queries, and an open user breaker never
    * hides what the probe would find.
    */
  def probeGraph(config: ScholarChainConfig, raw: GraphStore, pool: ExecutorService): GraphStore =
    GuardedGraphStore(
      raw,
      CircuitBreaker("graph-probe", config.api.circuitBreaker),
      pool,
      config.retrieval.graphTimeoutMs
    )

  /** The LLM usage section of `/metrics` (counts and tokens; never prompts or keys). */
  def llmMetrics(llm: Option[GuardedLlm]): ujson.Value =
    llm match
      case None    => ujson.Obj("enabled" -> false)
      case Some(l) =>
        val lines = l.ledger.lines
        ujson.Obj(
          "enabled" -> true,
          "calls" -> l.ledger.cumulativeCalls.toDouble,
          "inputTokens" -> lines.map(_.inputTokens).sum.toDouble,
          "outputTokens" -> lines.map(_.outputTokens).sum.toDouble,
          "costUsd" -> l.ledger.cumulativeCostUsd,
          "stopped" -> l.stoppedReason.isDefined
        )

  def breakerMetrics(b: Breakers): ujson.Value =
    ujson.Obj(
      "graph" -> ujson.Obj("state" -> b.graph.stateName, "opened" -> b.graph.timesOpened.toDouble),
      "llm" -> ujson.Obj("state" -> b.llm.stateName, "opened" -> b.llm.timesOpened.toDouble)
    )

  def queueMetrics(q: JobQueue): ujson.Value =
    val s = q.stats
    ujson.Obj(
      "sent" -> s.sent.toDouble,
      "sendFailures" -> s.sendFailures.toDouble,
      "received" -> s.received.toDouble,
      "deleted" -> s.deleted.toDouble,
      "deleteFailures" -> s.deleteFailures.toDouble,
      "deadLettered" -> s.deadLettered.toDouble,
      "deadLetterReceived" -> s.deadLetterReceived.toDouble
    )

  /** One readiness check run with a timeout on the store pool (a hanging dependency is not ready).
    */
  def check(pool: ExecutorService, timeoutMs: Long)(op: => Either[Any, Unit]): String =
    Timed.call(pool, timeoutMs)(op) match
      case Right(Right(_))            => "ok"
      case Right(Left(_))             => "unavailable"
      case Left(CallFailure.TimedOut) => "timeout"
      case Left(_)                    => "unavailable"

  def loadedStatus(l: Loaded[?]): String = l match
    case Loaded.Loading   => "loading"
    case Loaded.Failed(_) => "failed"
    case Loaded.Ready(_)  => "ok"

  private def readiness(checks: Vector[(String, String)]): Readiness =
    Readiness(checks.forall((_, v) => v == "ok" || v == "not-used"), checks)

  /** Readiness of query-api and job-worker: the background load (graph and workflow; vectors when
    * semantic retrieval is on), and a timed ping of the stores, the queue, and the audit store.
    * Ready only when every check is `ok` or `not-used`.
    */
  def workflowReadiness(
      loaded: Loaded[?],
      semantic: Boolean,
      pool: ExecutorService,
      timeoutMs: Long,
      stores: ServiceStores,
      queue: JobQueue,
      audit: AuditReader
  ): Readiness =
    readiness(
      Vector(
        "graph" -> loadedStatus(loaded),
        "vectors" -> (if semantic then loadedStatus(loaded) else "not-used"),
        "stores" -> check(pool, timeoutMs)(stores.ping()),
        "queue" -> check(pool, timeoutMs)(queue.ping()),
        "audit" -> check(pool, timeoutMs)(audit.ping())
      )
    )

  /** evidence-graph-api readiness: the background graph load and a timed audit-store ping; it uses
    * no vectors, stores, or queue.
    */
  def evidenceGraphApiReadiness(
      loaded: Loaded[?],
      pool: ExecutorService,
      timeoutMs: Long,
      audit: AuditReader
  ): Readiness =
    readiness(
      Vector(
        "graph" -> loadedStatus(loaded),
        "vectors" -> "not-used",
        "stores" -> "not-used",
        "queue" -> "not-used",
        "audit" -> check(pool, timeoutMs)(audit.ping())
      )
    )

  def notReady(l: Loaded[?]): ApiProblem = l match
    case Loaded.Failed(_) =>
      ApiProblem(ApiErrorCode.NOT_READY, "the service failed to load its dependencies")
    case _ => ApiProblem(ApiErrorCode.NOT_READY, "the service is still loading its dependencies")

/** Shared main-method plumbing: configuration, token, logging, and blocking until the JVM stops. */
object ServiceMain:
  final case class Base(
      config: ScholarChainConfig,
      env: Map[String, String],
      service: ServiceName,
      label: String,
      log: JsonLog,
      traceId: String,
      metrics: ServiceMetrics,
      auth: BearerAuth,
      storePool: ExecutorService,
      graphPool: ExecutorService,
      vectorPool: ExecutorService,
      downstream: Downstream
  )

  def die(service: ServiceName, msg: String): Nothing =
    System.err.println(s"${service.id}: $msg")
    sys.exit(2)

  def base(service: ServiceName, env: Map[String, String]): Base =
    val config = ConfigLoader.loadOrThrow(env, Paths.get("").toAbsolutePath)
    val log = JsonLog(service)
    val traceId = Http.newTraceId()
    val auth = BearerAuth.fromEnv(env, config.api.tokenEnvVar).fold(die(service, _), identity)
    val tp = config.api.threadPool
    val storePool = Pools.bounded(s"${service.id}-store", tp.maxThreads, tp.maxQueuedRequests)
    Base(
      config,
      env,
      service,
      ServiceRuntime.label(service, Instant.now()),
      log,
      traceId,
      ServiceMetrics(service),
      auth,
      storePool,
      Pools.bounded(s"${service.id}-graph", tp.maxThreads, tp.maxQueuedRequests),
      Pools.bounded(s"${service.id}-vector", tp.maxThreads, tp.maxQueuedRequests),
      Downstream(config.api, storePool, log)
    )

  def stores(b: Base): ServiceStores =
    ServiceStores
      .fromConfig(b.config)
      .fold(es => die(b.service, es.map(_.message).mkString("; ")), identity)

  def queue(b: Base): JobQueue =
    JobQueues
      .fromConfig(b.config, LocalQueueMode.SHARED_FILE)
      .fold(es => die(b.service, es.map(_.message).mkString("; ")), identity)

  def server(
      b: Base,
      routes: Vector[Route],
      readiness: () => Readiness,
      extra: () => Vector[(String, ujson.Value)]
  ): ServiceServer =
    ServiceServer(
      b.service,
      b.config.api,
      routes,
      b.auth,
      RateLimiter(b.config.api.rateLimit),
      b.metrics,
      b.log,
      readiness,
      extra
    )

  /** Blocks until the JVM stops (SIGTERM from `timeout` or the container runtime); the hook stops
    * the server and closes the stores first.
    */
  def block(b: Base, onStop: () => Unit): Unit =
    val latch = CountDownLatch(1)
    Runtime.getRuntime.addShutdownHook(Thread(() =>
      b.log.info(b.traceId, "stopping")
      onStop()
    ))
    latch.await()

  /** Why a load produced nothing; `fatal` for a JVM error (for example OutOfMemoryError). */
  final case class LoadFailure(reason: String, fatal: Boolean)

  /** Runs a background load and turns every outcome, thrown errors included, into a value, so a
    * failed load is always reported (readiness `failed`) instead of leaving `loading` forever.
    */
  def attemptLoad[A](load: => Either[String, A]): Either[LoadFailure, A] =
    try load.left.map(LoadFailure(_, fatal = false))
    catch
      case e: VirtualMachineError => Left(LoadFailure(e.getClass.getSimpleName, fatal = true))
      case NonFatal(e)            => Left(LoadFailure(e.getClass.getSimpleName, fatal = false))

  /** Loads into `ref`. A failed load marks the component failed (readiness `failed`); a JVM error
    * also exits the process with status 1 so the runtime restarts it.
    */
  def loadInto[A](ref: AtomicReference[Loaded[A]], b: Base, what: String)(
      load: => Either[String, A]
  ): Unit =
    loadInto(ref, b.log, b.traceId, what)(load)

  /** [[loadInto]] with the log and trace ID given directly. */
  def loadInto[A](ref: AtomicReference[Loaded[A]], log: JsonLog, traceId: String, what: String)(
      load: => Either[String, A]
  ): Unit =
    val t0 = System.nanoTime()
    attemptLoad(load) match
      case Right(a) =>
        ref.set(Loaded.Ready(a))
        log.info(
          traceId,
          "loaded",
          "component" -> what,
          "latencyMs" -> ((System.nanoTime() - t0) / 1000000L).toDouble
        )
      case Left(f) =>
        ref.set(Loaded.Failed(f.reason))
        log.error(traceId, "load-failed", "component" -> what, "reason" -> f.reason)
        if f.fatal then sys.exit(1)

  def runtimeRoot(config: ScholarChainConfig): Path = Paths.get(config.runtimeOutput.root)
