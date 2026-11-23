package scholarchain.core.config

import scholarchain.core.storage.NeptuneRelType

// Phase 10 service configuration (config-v8): the REST services (api), the job queue and worker
// (jobs), bounded graph exploration (graphExploration), the emulator profile (emulator), and the
// adapter switches graphBackend, stores, and queue (in SwitchesConfig). Values come only from the
// versioned HOCON files and the environment variables in ConfigKeys.

/** Graph backend of the runtime services. LOCAL: the Phase 9 local graph backend. NEPTUNE: Amazon
  * Neptune through the Phase 7 read templates.
  */
enum GraphBackend(val configName: String):
  case LOCAL extends GraphBackend("local")
  case NEPTUNE extends GraphBackend("neptune")

object GraphBackend:
  def fromConfigName(name: String): Option[GraphBackend] = values.find(_.configName == name)

/** Key-value and object stores of the runtime services (idempotency, jobs, audit, answers). LOCAL:
  * the local file-backed adapters. AWS: DynamoDB and S3.
  */
enum StoreBackend(val configName: String):
  case LOCAL extends StoreBackend("local")
  case AWS extends StoreBackend("aws")

object StoreBackend:
  def fromConfigName(name: String): Option[StoreBackend] = values.find(_.configName == name)

/** Job queue of the asynchronous path. LOCAL: the bounded in-process queue. SQS: Amazon SQS. */
enum QueueBackend(val configName: String):
  case LOCAL extends QueueBackend("local")
  case SQS extends QueueBackend("sqs")

object QueueBackend:
  def fromConfigName(name: String): Option[QueueBackend] = values.find(_.configName == name)

/** The three independently deployable services (separate main entry points and health endpoints).
  */
enum ServiceName(val id: String):
  case QUERY_API extends ServiceName("query-api")
  case EVIDENCE_GRAPH_API extends ServiceName("evidence-graph-api")
  case JOB_WORKER extends ServiceName("job-worker")

object ServiceName:
  def fromId(id: String): Option[ServiceName] = values.find(_.id == id)

/** Listen port of each service, in [[ConfigRanges.ApiPort]], pairwise different. */
final case class ApiPorts(queryApi: Int, evidenceGraphApi: Int, jobWorker: Int):
  def of(service: ServiceName): Int = service match
    case ServiceName.QUERY_API          => queryApi
    case ServiceName.EVIDENCE_GRAPH_API => evidenceGraphApi
    case ServiceName.JOB_WORKER         => jobWorker

/** Timeouts of the downstream calls a request makes that no other section bounds, in ms. The graph
  * template timeout is `retrieval.graphTimeoutMs` and the LLM request timeout
  * `llm.requestTimeoutMs` (one key each). Each value is at most `api.synchronousDeadlineMs`.
  *
  * @param storeMs
  *   one idempotency, job, audit, or answer store call.
  * @param queueMs
  *   one job queue send, receive, or delete call.
  * @param vectorMs
  *   one vector query (in-process or S3 Vectors).
  */
final case class ApiTimeouts(storeMs: Long, queueMs: Long, vectorMs: Long)

/** Circuit breaker around the LLM and graph ports (one breaker per downstream).
  *
  * @param failureThreshold
  *   consecutive failures that open the breaker.
  * @param openMs
  *   how long an open breaker refuses calls before it lets trial calls through.
  * @param halfOpenMaxCalls
  *   trial calls allowed while half open; a success closes the breaker, a failure reopens it.
  */
final case class CircuitBreakerConfig(failureThreshold: Int, openMs: Long, halfOpenMaxCalls: Int)

/** Per-token request rate limit (token bucket): `requestsPerMinutePerToken` refill rate and `burst`
  * bucket size. Exceeding it is HTTP 429 (RATE_LIMITED).
  */
final case class RateLimitConfig(requestsPerMinutePerToken: Int, burst: Int)

/** Hourly LLM budget of one service process. A request that would exceed it is HTTP 429
  * (LLM_BUDGET_EXCEEDED). `maxCallsPerHour` 0 makes no LLM call.
  */
final case class LlmBudgetConfig(maxCallsPerHour: Int, maxDollarsPerHour: Double)

/** Bounded request handling: at most `maxThreads` worker threads and `maxQueuedRequests` waiting
  * requests per service; a request beyond that is refused with HTTP 503 (NOT_READY).
  */
final case class ThreadPoolConfig(maxThreads: Int, maxQueuedRequests: Int)

/** REST service settings (config-v8).
  *
  * @param bindHost
  *   listen address: an IPv4 literal or `localhost` (default 127.0.0.1; containers set 0.0.0.0).
  * @param tokenEnvVar
  *   NAME of the environment variable that holds the bearer token (`SCHOLARCHAIN_API_TOKEN`), never
  *   the token. It has the secret-name shape, so the loader never offers it to `${?VAR}`
  *   substitution, and it starts with `SCHOLARCHAIN_`.
  * @param maxRequestBytes
  *   largest accepted request body.
  * @param synchronousDeadlineMs
  *   a synchronous `POST /v1/query` that has not finished by then is enqueued and answered with
  *   202. Moved here from `operations.synchronousDeadlineMs` in config-v8.
  * @param readRetry
  *   retry policy of idempotent downstream reads only (never of a write or an LLM call).
  * @param idempotencyTtlSeconds
  *   lifetime of an idempotency record (`expiresAt = createdAt + this`).
  * @param evidenceExcerptChars
  *   longest text excerpt an evidence view returns (`EvidenceView.of`).
  */
final case class ApiConfig(
    bindHost: String,
    ports: ApiPorts,
    tokenEnvVar: String,
    maxRequestBytes: Int,
    synchronousDeadlineMs: Long,
    timeouts: ApiTimeouts,
    readRetry: RetryPolicy,
    circuitBreaker: CircuitBreakerConfig,
    rateLimit: RateLimitConfig,
    llmBudget: LlmBudgetConfig,
    idempotencyTtlSeconds: Long,
    threadPool: ThreadPoolConfig,
    evidenceExcerptChars: Int
)

/** Job queue and worker settings (config-v8).
  *
  * @param queueName
  *   SQS queue name. ENVIRONMENT-ONLY (no file may set it, no default); the SQS adapter refuses to
  *   start without it ([[JobsConfig.liveCheck]]). The local queue needs no name.
  * @param deadLetterQueueName
  *   SQS dead-letter queue name (redrive target). ENVIRONMENT-ONLY, like `queueName`.
  * @param visibilityTimeoutSeconds
  *   a received message stays invisible this long; at least the longest job (checked at load
  *   against `llm.requestTimeoutMs * llm.maxCallsPerQuery`).
  * @param maxReceives
  *   receives after which a message goes to the dead-letter path (SQS `maxReceiveCount`).
  * @param receiveWaitSeconds
  *   long-poll wait of one receive (SQS `WaitTimeSeconds`).
  * @param localQueueCapacity
  *   bound of the local in-process queue; a send beyond it is refused.
  * @param workerConcurrency
  *   jobs one worker process runs at once.
  * @param recordTtlSeconds
  *   lifetime of a job record in the job store.
  * @param receiveBackoffMinMs
  *   (Phase 10 Session B repair 02, ruling R4) delay ceiling after the first failed receive of a
  *   worker loop, in ms; see [[JobsConfig.receiveBackoffCeilingMs]].
  * @param receiveBackoffMaxMs
  *   (ruling R4) cap of the delay ceiling after consecutive failed receives, in ms; at least
  *   `receiveBackoffMinMs`.
  */
final case class JobsConfig(
    queueName: Option[String],
    deadLetterQueueName: Option[String],
    visibilityTimeoutSeconds: Int,
    maxReceives: Int,
    receiveWaitSeconds: Int,
    localQueueCapacity: Int,
    workerConcurrency: Int,
    recordTtlSeconds: Long,
    receiveBackoffMinMs: Long,
    receiveBackoffMaxMs: Long
):
  /** Ceiling of the pause a worker loop takes after `consecutiveFailures` failed receives in a row
    * (ruling R4): 0 for 0 failures, else `min(receiveBackoffMaxMs, receiveBackoffMinMs * 2^(n -
    * 1))`. The worker draws the actual pause with jitter at or below this ceiling and at least
    * `receiveBackoffMinMs` (never 0 after a failure, so a loop never spins), and resets `n` to 0
    * after a successful receive. Overflow-safe for any `n`.
    */
  def receiveBackoffCeilingMs(consecutiveFailures: Int): Long =
    if consecutiveFailures < 1 then 0L
    else
      val shift = math.min(consecutiveFailures - 1, 62)
      val raw =
        if receiveBackoffMinMs > (Long.MaxValue >> shift) then Long.MaxValue
        else receiveBackoffMinMs << shift
      math.min(receiveBackoffMaxMs, raw)

  /** Right when the SQS adapter has every setting it needs (the Region and both queue names);
    * otherwise one error per missing setting, naming its environment variable (never a value).
    */
  def liveCheck(region: Option[String]): Either[Vector[ConfigError], Unit] =
    import ConfigKeys.*
    val needed = Vector(
      StorageRegion -> region,
      JobsQueueName -> queueName,
      JobsDeadLetterQueueName -> deadLetterQueueName
    )
    val missing = needed.collect { case (k, None) =>
      ConfigError(
        k.path,
        k.envVar,
        s"The live SQS adapter refuses to start: '${k.path}' is not set. Set environment " +
          s"variable ${k.envVar.getOrElse("(none)")}, or use the local queue."
      )
    }
    if missing.isEmpty then Right(()) else Left(missing)

/** Bounded graph exploration (`GET /v1/graph/nodes/{nodeId}/neighbors`). Every value lies within
  * the API's hard bounds (`scholarchain.core.api.GraphApiBounds`: depth 1..3, limit 1..200).
  *
  * @param maxDepth
  *   largest accepted depth.
  * @param defaultDepth
  *   depth when the request names none; at most `maxDepth`.
  * @param maxLimit
  *   largest accepted page size as configured. The effective bound also respects the template
  *   result limit: use [[GraphExplorationConfig.boundedBy]] with `storage.neptune.maxResultLimit`.
  * @param defaultLimit
  *   page size when the request names none; at most `maxLimit`.
  * @param edgeTypes
  *   the edge-type allowlist, distinct, non-empty, in configured order; the default when a request
  *   names none.
  * @param maxCursorOffset
  *   (Phase 10 Session B repair 02, ruling R3) largest page offset a cursor may carry, in [1,
  *   `GraphApiBounds.MaxOffset`]. A neighbors request whose cursor decodes to a larger offset is
  *   refused with 400 (`NeighborsQuery.parse`), and the service issues no next cursor beyond it
  *   (`NeighborsCursor.next`), so one request never searches more than `maxCursorOffset` +
  *   `maxLimit` + 1 neighbors.
  */
final case class GraphExplorationConfig(
    maxDepth: Int,
    defaultDepth: Int,
    maxLimit: Int,
    defaultLimit: Int,
    edgeTypes: Vector[NeptuneRelType],
    maxCursorOffset: Int
):
  /** These bounds with the page size also capped at `templateLimit` (the graph template result
    * limit, `storage.neptune.maxResultLimit`): `maxLimit` and `defaultLimit` become at most it. A
    * route passes the bounded config to `NeighborsQuery.parse`, so a request above the template
    * limit is refused (422) instead of reaching the template. A non-positive limit changes nothing.
    */
  def boundedBy(templateLimit: Int): GraphExplorationConfig =
    if templateLimit < 1 then this
    else
      val max = math.min(maxLimit, templateLimit)
      copy(maxLimit = max, defaultLimit = math.min(defaultLimit, max))

/** An AWS service an adapter talks to, for emulator endpoint overrides. */
enum AwsService:
  case S3, DYNAMODB, S3_VECTORS, NEPTUNE, SQS

/** Per-service endpoint overrides of the emulator profile (each optional). */
final case class EmulatorEndpoints(
    s3: Option[String],
    dynamodb: Option[String],
    s3Vectors: Option[String],
    neptune: Option[String],
    sqs: Option[String]
):
  def of(service: AwsService): Option[String] = service match
    case AwsService.S3         => s3
    case AwsService.DYNAMODB   => dynamodb
    case AwsService.S3_VECTORS => s3Vectors
    case AwsService.NEPTUNE    => neptune
    case AwsService.SQS        => sqs

  def all: Vector[Option[String]] = Vector(s3, dynamodb, s3Vectors, neptune, sqs)

/** The emulator profile (config-v8). Endpoint overrides and the trust store are accepted only when
  * `application.environment` is [[EmulatorConfig.EnvironmentName]]; in any other environment a
  * configured value is refused at load. Endpoints are http or https URLs whose host is a loopback
  * literal or a single-label host name (for example a compose service), so an override can never
  * name a real AWS endpoint.
  *
  * @param active
  *   true exactly when `application.environment` is `emulator`.
  * @param trustStorePath
  *   path of the trust store the AWS adapters use for the emulator's TLS certificate.
  */
final case class EmulatorConfig(
    active: Boolean,
    endpoints: EmulatorEndpoints,
    trustStorePath: Option[String]
):
  /** The endpoint override of `service`; None unless the profile is active. */
  def endpointFor(service: AwsService): Option[String] =
    if active then endpoints.of(service) else None

  /** The trust store path; None unless the profile is active. */
  def activeTrustStorePath: Option[String] = if active then trustStorePath else None

object EmulatorConfig:
  /** The `application.environment` value that activates the emulator profile. */
  val EnvironmentName: String = "emulator"
