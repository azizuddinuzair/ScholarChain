package scholarchain.storage.service

import java.nio.file.{Path, Paths}

import scholarchain.core.config.{
  ConfigError,
  LiveStore,
  QueueBackend,
  ScholarChainConfig,
  StoreBackend
}
import scholarchain.storage.Retrier
import scholarchain.storage.keyvalue.LiveDynamoBackend

/** The idempotency, job, and answer stores of one service process, selected by `switches.stores`.
  *
  *   - `local` (default): two shared files under `<runtimeOutput.root>/service-stores/`:
  *     `idempotency.jsonl` (idempotency records) and `jobs.jsonl` (job records under `job#<jobId>`
  *     and answers under `answer#<queryId>`). Every local service process opens the same files, so
  *     query-api and job-worker started as separate JVMs see each other's writes; conditions hold
  *     across processes ([[LockedLog]]).
  *   - `aws`: DynamoDB tables `storage.dynamodb.tables.idempotency` and `.jobs` (environment-only
  *     names, [[LiveStore.DYNAMODB_API]]), item schema dynamodb-service-items-v1
  *     ([[DynamoVersionedTable]]), honouring the emulator profile.
  *
  * TTLs: idempotency records `api.idempotencyTtlSeconds`; job records and answers
  * `jobs.recordTtlSeconds`. Retries: `storage.retry` (conditional writes and reads only).
  */
final class ServiceStores private (
    val idempotency: IdempotencyStore,
    val jobs: JobStore,
    val answers: QueryAnswerStore,
    tables: Vector[VersionedTable],
    closeClient: () => Unit,
    readinessProbe: () => Either[StoreError, Unit]
) extends AutoCloseable:
  /** Readiness: Right when the stores can be read (one consistent read of a key that never exists).
    */
  def ping(): Either[StoreError, Unit] = readinessProbe()

  def close(): Unit =
    tables.foreach(_.close())
    closeClient()

object ServiceStores:
  /** The local store folder: `<runtimeOutput.root>/service-stores`. */
  def localFolder(config: ScholarChainConfig): Path =
    Paths.get(config.runtimeOutput.root).resolve("service-stores")

  /** A key no record ever has (keys are ApiIds forms, which cannot contain `~`). */
  private val ProbeKey = "~readiness-probe"

  /** The stores over the given tables (tests and the two adapters below). */
  def over(
      idempotencyTable: VersionedTable,
      jobsTable: VersionedTable,
      retrier: Retrier,
      idempotencyTtlSeconds: Long,
      recordTtlSeconds: Long,
      closeClient: () => Unit = () => ()
  ): ServiceStores =
    val probe = VersionedOps(jobsTable, retrier, "service stores")
    ServiceStores(
      IdempotencyStore.over(idempotencyTable, retrier, idempotencyTtlSeconds),
      JobStore.over(jobsTable, retrier, recordTtlSeconds),
      QueryAnswerStore.over(jobsTable, retrier, recordTtlSeconds),
      Vector(idempotencyTable, jobsTable),
      closeClient,
      () => probe.read(ProbeKey).map(_ => ())
    )

  /** Local file stores under [[localFolder]]. */
  def local(config: ScholarChainConfig): ServiceStores =
    val folder = localFolder(config)
    over(
      FileVersionedTable(folder.resolve("idempotency.jsonl")),
      FileVersionedTable(folder.resolve("jobs.jsonl")),
      Retrier.system(config.storage.retry),
      config.api.idempotencyTtlSeconds,
      config.jobs.recordTtlSeconds
    )

  /** DynamoDB stores; refused (Left, naming each missing environment variable) unless the Region
    * and both table names are set, and, under the emulator profile, the DynamoDB endpoint override.
    */
  def aws(config: ScholarChainConfig): Either[Vector[ConfigError], ServiceStores] =
    val s = config.storage
    for
      _ <- s.liveCheck(LiveStore.DYNAMODB_API)
      client <- LiveDynamoBackend.client(s, config.emulator)
    yield over(
      DynamoVersionedTable(client, s.dynamodb.tables.idempotency.get),
      DynamoVersionedTable(client, s.dynamodb.tables.jobs.get),
      Retrier.system(s.retry),
      config.api.idempotencyTtlSeconds,
      config.jobs.recordTtlSeconds,
      () => client.close()
    )

  /** The stores `switches.stores` selects. */
  def fromConfig(config: ScholarChainConfig): Either[Vector[ConfigError], ServiceStores] =
    config.switches.stores match
      case StoreBackend.LOCAL => Right(local(config))
      case StoreBackend.AWS   => aws(config)

/** Where a `local` job queue lives. IN_PROCESS: [[InProcessJobQueue]] (query-api and job-worker in
  * one JVM). SHARED_FILE: [[FileJobQueue]] at `<runtimeOutput.root>/service-stores/job-queue.jsonl`
  * (separate local JVMs).
  */
enum LocalQueueMode:
  case IN_PROCESS, SHARED_FILE

object JobQueues:
  def localFile(config: ScholarChainConfig): Path =
    ServiceStores.localFolder(config).resolve("job-queue.jsonl")

  /** The queue `switches.queue` selects: `local` -> `localMode`; `sqs` -> [[SqsJobQueue.create]]
    * (refused unless the Region and both queue names are set; read-only calls check the redrive
    * policy).
    */
  def fromConfig(
      config: ScholarChainConfig,
      localMode: LocalQueueMode
  ): Either[Vector[ConfigError], JobQueue] =
    val settings = JobQueueSettings.from(config.jobs)
    config.switches.queue match
      case QueueBackend.LOCAL =>
        localMode match
          case LocalQueueMode.IN_PROCESS  => Right(InProcessJobQueue(settings))
          case LocalQueueMode.SHARED_FILE => Right(FileJobQueue(localFile(config), settings))
      case QueueBackend.SQS => SqsJobQueue.create(config)
