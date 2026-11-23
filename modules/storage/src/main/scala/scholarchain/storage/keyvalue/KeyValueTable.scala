package scholarchain.storage.keyvalue

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.config.{ConfigError, DynamoDbSettings, RetryPolicy, StorageConfig}
import scholarchain.core.storage.*
import scholarchain.core.validation.ValidationError
import scholarchain.storage.{Retrier, WriteOutcome, WriteReport}

/** Port: one DynamoDB table of dynamodb-items-v1, typed by its item contract.
  *
  * Write semantics (the same over the fake and the live backend, because both run this code):
  *   - Every item is validated by its core contract before any call; an invalid item is Rejected
  *     with its reasons.
  *   - An item whose stored content equals the new content (ignoring the codec's volatile
  *     attributes) is Unchanged and is not written, so an identical reload reports 0 new writes.
  *   - IF_NOT_EXISTS items (RunLedger manifest row, EvidenceBundle, ArtifactRegistry) are written
  *     one at a time with `attribute_not_exists`; an existing item with different content is a
  *     Conflict and is never overwritten.
  *   - UNCONDITIONAL items go through BatchWriteItem in batches of at most `batchSize` (at most
  *     25); unprocessed items are retried with the configured backoff for at most `maxAttempts`
  *     rounds, and items still unprocessed are reported as Failed.
  *   - Transient exceptions are retried with the same policy. Every retried call is idempotent: a
  *     batch put of the same items, a conditional create, or a read.
  */
final class KeyValueTable[A](
    backend: DynamoBackend,
    val codec: ItemCodec[A],
    val batchSize: Int,
    retrier: Retrier
):
  require(
    batchSize >= 1 && batchSize <= DynamoContract.MaxBatchWriteItems,
    s"batchSize must be in [1, ${DynamoContract.MaxBatchWriteItems}]"
  )

  def table: DynamoTable = codec.table

  private def attempt[B](op: => B): Either[String, B] =
    try Right(retrier.run(op))
    catch case NonFatal(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")

  private def decodeAll(items: Vector[Item]): Either[Vector[ValidationError], Vector[A]] =
    items.foldLeft[Either[Vector[ValidationError], Vector[A]]](Right(Vector.empty)) { (acc, i) =>
      (acc, codec.decode(i)) match
        case (Right(xs), Right(x)) => Right(xs :+ x)
        case (Left(es), Left(e2))  => Left(es ++ e2)
        case (Left(es), _)         => Left(es)
        case (_, Left(e2))         => Left(e2)
    }

  /** Reads one item; Left when the stored item fails its contract or the call failed. */
  def get(key: ItemKey): Either[Vector[String], Option[A]] =
    attempt(backend.getItem(table, key)) match
      case Left(e)  => Left(Vector(e))
      case Right(o) =>
        o.map(codec.decode) match
          case None           => Right(None)
          case Some(Right(a)) => Right(Some(a))
          case Some(Left(es)) => Left(es.map(_.message))

  /** Items of one partition (sort key optionally by prefix), ascending, at most `limit`. */
  def query(
      partition: String,
      sortKeyPrefix: Option[String],
      limit: Int
  ): Either[Vector[String], Vector[A]] =
    if limit < 1 || limit > DynamoBackend.MaxQueryLimit then
      Left(Vector(s"limit must be in [1, ${DynamoBackend.MaxQueryLimit}]"))
    else if partition == null || partition.isEmpty then Left(Vector("partition is required"))
    else
      attempt(backend.query(table, partition, sortKeyPrefix, limit)) match
        case Left(e)      => Left(Vector(e))
        case Right(items) => decodeAll(items).left.map(_.map(_.message))

  private def compareExisting(key: ItemKey, item: Item): WriteOutcome =
    attempt(backend.getItem(table, key)) match
      case Left(e)     => WriteOutcome.Failed(e)
      case Right(None) => WriteOutcome.Failed("item vanished after a failed condition")
      case Right(Some(existing)) if codec.sameContent(existing, item) => WriteOutcome.Unchanged
      case Right(Some(_))                                             =>
        WriteOutcome.Conflict(
          s"${table.logicalName} $key already holds different content (written only if absent)"
        )

  private def conditionalCreate(key: ItemKey, item: Item): WriteOutcome =
    attempt(backend.putItem(table, item, PutCondition.IF_NOT_EXISTS)) match
      case Left(e)      => WriteOutcome.Failed(e)
      case Right(true)  => WriteOutcome.Written
      case Right(false) => compareExisting(key, item)

  /** Writes one item. */
  def put(value: A): WriteOutcome =
    codec.encode(value) match
      case Left(es)    => WriteOutcome.Rejected(es.map(_.message))
      case Right(item) =>
        ItemKey.of(table, item) match
          case Left(e)    => WriteOutcome.Rejected(Vector(e))
          case Right(key) =>
            codec.condition(value) match
              case PutCondition.IF_NOT_EXISTS => conditionalCreate(key, item)
              case PutCondition.UNCONDITIONAL =>
                attempt(backend.getItem(table, key)) match
                  case Left(e) => WriteOutcome.Failed(e)
                  case Right(Some(existing)) if codec.sameContent(existing, item) =>
                    WriteOutcome.Unchanged
                  case Right(existing) =>
                    attempt(backend.putItem(table, item, PutCondition.UNCONDITIONAL)) match
                      case Left(e)  => WriteOutcome.Failed(e)
                      case Right(_) =>
                        if existing.isEmpty then WriteOutcome.Written else WriteOutcome.Updated

  /** Batch get with retry of unprocessed keys; Left(keys, reason) for keys never served. */
  private def batchGet(keys: Vector[ItemKey]): (Map[ItemKey, Item], Vector[ItemKey], String) =
    val found = mutable.Map.empty[ItemKey, Item]
    var pending = keys
    var round = 1
    var reason = ""
    while pending.nonEmpty && reason.isEmpty do
      attempt(backend.batchGetItems(table, pending)) match
        case Left(e)  => reason = e
        case Right(r) =>
          r.items.foreach(i => ItemKey.of(table, i).foreach(k => found(k) = i))
          pending = r.unprocessed
          if pending.nonEmpty then
            if round >= retrier.maxAttempts then
              reason = s"keys still unprocessed after $round BatchGetItem rounds"
            else
              retrier.pause(round)
              round += 1
    (found.toMap, pending, reason)

  /** Batch put with retry of unprocessed items; returns items never written and the reason. */
  private def batchPut(items: Vector[Item]): (Vector[Item], String) =
    var pending = items
    var round = 1
    var reason = ""
    while pending.nonEmpty && reason.isEmpty do
      attempt(backend.batchPutItems(table, pending)) match
        case Left(e)     => reason = e
        case Right(left) =>
          pending = left
          if pending.nonEmpty then
            if round >= retrier.maxAttempts then
              reason = s"items still unprocessed after $round BatchWriteItem rounds"
            else
              retrier.pause(round)
              round += 1
    (pending, reason)

  /** Writes many items in bounded batches, streaming over `values` (one batch in memory at a time,
    * plus one content digest per key written by this call, used to detect a key repeated with
    * different content in one load). `ref` names an item in problem samples.
    */
  def putAll(values: IterableOnce[A], ref: A => String = (_: A) => ""): WriteReport =
    val retriesBefore = retrier.retries
    val seen = mutable.HashMap.empty[ItemKey, String]
    var report = WriteReport.empty
    values.iterator.grouped(batchSize).foreach { group =>
      // 1. Encode, validate, and drop repeats within this load.
      val batch = Vector.newBuilder[(ItemKey, Item, PutCondition, String)]
      group.foreach { v =>
        codec.encode(v) match
          case Left(es) => report = report.record(WriteOutcome.Rejected(es.map(_.message)), ref(v))
          case Right(item) =>
            ItemKey.of(table, item) match
              case Left(e)    => report = report.record(WriteOutcome.Rejected(Vector(e)), ref(v))
              case Right(key) =>
                val digest = codec.contentDigest(item)
                seen.get(key) match
                  case Some(`digest`) =>
                    report = report.record(WriteOutcome.Unchanged, key.toString)
                  case Some(_) =>
                    report = report.record(
                      WriteOutcome
                        .Rejected(Vector(s"key $key repeats in one load with different content")),
                      key.toString
                    )
                  case None =>
                    seen(key) = digest
                    batch += ((key, item, codec.condition(v), key.toString))
      }
      val entries = batch.result()
      if entries.nonEmpty then
        // 2. Read what is stored (strongly consistent).
        val (existing, unserved, getReason) = batchGet(entries.map(_._1))
        val unservedSet = unserved.toSet
        // 3. Classify.
        val toBatch = Vector.newBuilder[(ItemKey, Item, Boolean)]
        entries.foreach { (key, item, condition, r) =>
          if unservedSet.contains(key) then
            report = report.record(WriteOutcome.Failed(getReason), r)
          else
            existing.get(key) match
              case Some(e) if codec.sameContent(e, item) =>
                report = report.record(WriteOutcome.Unchanged, r)
              case Some(_) if condition == PutCondition.IF_NOT_EXISTS =>
                report = report.record(
                  WriteOutcome.Conflict(
                    s"${table.logicalName} $key already holds different content (written only if absent)"
                  ),
                  r
                )
              case Some(_)                                         => toBatch += ((key, item, true))
              case None if condition == PutCondition.IF_NOT_EXISTS =>
                report = report.record(conditionalCreate(key, item), r)
              case None => toBatch += ((key, item, false))
        }
        // 4. Unconditional writes in one batch (at most batchSize items).
        val writes = toBatch.result()
        if writes.nonEmpty then
          val (left, putReason) = batchPut(writes.map(_._2))
          val leftKeys = left.flatMap(i => ItemKey.of(table, i).toOption).toSet
          writes.foreach { (key, _, wasPresent) =>
            val outcome =
              if leftKeys.contains(key) then WriteOutcome.Failed(putReason)
              else if wasPresent then WriteOutcome.Updated
              else WriteOutcome.Written
            report = report.record(outcome, key.toString)
          }
    }
    report.copy(retries = retrier.retries - retriesBefore)

/** The five tables of dynamodb-items-v1, one typed port each, over one backend. */
final class KeyValueTables(backend: DynamoBackend, batchSize: Int, retrier: Retrier):
  val runLedger: KeyValueTable[RunLedgerItem] =
    KeyValueTable(backend, ItemCodecs.runLedger, batchSize, retrier)
  val entityLinkCache: KeyValueTable[EntityLinkCacheItem] =
    KeyValueTable(backend, ItemCodecs.entityLinkCache, batchSize, retrier)
  val querySession: KeyValueTable[QuerySessionItem] =
    KeyValueTable(backend, ItemCodecs.querySession, batchSize, retrier)
  val evidenceBundle: KeyValueTable[EvidenceBundleItem] =
    KeyValueTable(backend, ItemCodecs.evidenceBundle, batchSize, retrier)
  val artifactRegistry: KeyValueTable[ArtifactRegistryItem] =
    KeyValueTable(backend, ItemCodecs.artifactRegistry, batchSize, retrier)

  /** Query audit records and evidence bundles (dynamodb-query-audit-v1) in the QuerySession and
    * EvidenceBundle tables.
    */
  val queryAudit: QueryAuditStore = QueryAuditStore(backend, batchSize, retrier)

object KeyValueTables:
  /** The tables over the in-memory fake, with the configured batch size and retry policy. */
  def inMemory(
      settings: DynamoDbSettings,
      retry: RetryPolicy
  ): (KeyValueTables, InMemoryDynamoBackend) =
    val backend = InMemoryDynamoBackend()
    (KeyValueTables(backend, settings.batchSize, Retrier.system(retry)), backend)

  /** The live tables; refuses to start (Left) unless the Region and all five table names are set.
    */
  def live(
      config: StorageConfig,
      emulator: scholarchain.core.config.EmulatorConfig
  ): Either[Vector[ConfigError], KeyValueTables] =
    LiveDynamoBackend
      .create(config, emulator)
      .map(b => KeyValueTables(b, config.dynamodb.batchSize, Retrier.system(config.retry)))
