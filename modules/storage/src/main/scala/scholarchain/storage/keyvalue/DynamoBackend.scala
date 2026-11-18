package scholarchain.storage.keyvalue

import scala.collection.mutable

import scholarchain.core.storage.{AttributeValue, DynamoContract, DynamoTable, PutCondition}
import scholarchain.storage.TransientStorageException

type Item = Map[String, AttributeValue]

/** Primary key of one item: partition key value and sort key value (every key is a string). */
final case class ItemKey(partition: String, sort: String):
  override def toString: String = s"($partition, $sort)"

object ItemKey:
  /** The key of an encoded item of `table`; Left when a key attribute is missing or not a string.
    */
  def of(table: DynamoTable, item: Item): Either[String, ItemKey] =
    (item.get(table.partitionKey), item.get(table.sortKey)) match
      case (Some(AttributeValue.S(p)), Some(AttributeValue.S(s))) => Right(ItemKey(p, s))
      case _                                                      =>
        Left(
          s"${table.logicalName}: key attributes ${table.partitionKey} and ${table.sortKey} must be strings"
        )

  def attributes(table: DynamoTable, key: ItemKey): Item =
    Map(
      table.partitionKey -> AttributeValue.S(key.partition),
      table.sortKey -> AttributeValue.S(key.sort)
    )

/** Result of a batch get: found items and keys the service left unprocessed (retry them). */
final case class BatchGetResult(items: Vector[Item], unprocessed: Vector[ItemKey])

/** Raw DynamoDB operations on the five logical tables (dynamodb-items-v1). The live backend maps a
  * logical table to its configured AWS table name. Calls throw [[TransientStorageException]] on
  * transient failures (throttling, 5xx, timeouts); callers retry only idempotent calls.
  *
  * Limits every backend enforces: at most [[DynamoContract.MaxBatchWriteItems]] items per batch
  * put, at most [[DynamoBackend.MaxBatchGetKeys]] keys per batch get, distinct keys in one batch,
  * and a query limit in [1, [[DynamoBackend.MaxQueryLimit]]].
  */
trait DynamoBackend:
  def getItem(table: DynamoTable, key: ItemKey): Option[Item]

  /** Strongly consistent batch get of distinct keys. */
  def batchGetItems(table: DynamoTable, keys: Vector[ItemKey]): BatchGetResult

  /** IF_NOT_EXISTS: written only if no item has the key (false when one exists). UNCONDITIONAL:
    * always written (true).
    */
  def putItem(table: DynamoTable, item: Item, condition: PutCondition): Boolean

  /** Unconditional batch put of items with distinct keys; returns the items left unprocessed. */
  def batchPutItems(table: DynamoTable, items: Vector[Item]): Vector[Item]

  /** Items with partition key `partition` (and sort key starting with `sortKeyPrefix`), in
    * ascending sort-key order, at most `limit`. Strongly consistent.
    */
  def query(
      table: DynamoTable,
      partition: String,
      sortKeyPrefix: Option[String],
      limit: Int
  ): Vector[Item]

object DynamoBackend:
  /** BatchGetItem takes at most 100 keys (AWS documentation, checked 2026-11-17). */
  val MaxBatchGetKeys: Int = 100

  /** Largest number of items one query returns (a bound of this adapter, not a service limit). */
  val MaxQueryLimit: Int = 1000

  private[keyvalue] def checkBatch[K](what: String, keys: Vector[K], max: Int): Unit =
    require(keys.nonEmpty, s"$what: empty batch")
    require(keys.size <= max, s"$what: at most $max per call, got ${keys.size}")
    require(keys.distinct.size == keys.size, s"$what: duplicate keys in one batch")

/** In-memory fake of DynamoDB with the semantics adapters rely on: conditional create
  * (`attribute_not_exists`), batch limits and distinct keys (ValidationException), unprocessed
  * items and keys, and sort-key-ordered queries. Test hooks inject transient failures and
  * unprocessed results.
  */
final class InMemoryDynamoBackend extends DynamoBackend:
  private val tables = mutable.Map.empty[DynamoTable, mutable.TreeMap[(String, String), Item]]
  private var failures = 0
  private val unprocessedPlan = mutable.Queue.empty[Int]
  private val unprocessedGetPlan = mutable.Queue.empty[Int]
  private var batchPutCallCount = 0
  private var putItemCallCount = 0
  private var itemsWritten = 0L

  private def table(t: DynamoTable) = tables.getOrElseUpdate(t, mutable.TreeMap.empty)

  /** The next `n` calls throw [[TransientStorageException]]. */
  def failNext(n: Int): Unit = synchronized { failures = n }

  /** For each of the next batch puts, the last `n` items of the request are left unprocessed (not
    * written).
    */
  def leaveUnprocessed(counts: Int*): Unit = synchronized { unprocessedPlan.enqueueAll(counts) }

  /** For each of the next batch gets, the last `n` keys of the request are left unprocessed. */
  def leaveUnprocessedKeys(counts: Int*): Unit = synchronized {
    unprocessedGetPlan.enqueueAll(counts)
  }

  def batchPutCalls: Int = synchronized(batchPutCallCount)
  def putItemCalls: Int = synchronized(putItemCallCount)

  /** Item writes that reached the fake (puts that stored an item). */
  def writes: Long = synchronized(itemsWritten)

  def itemCount(t: DynamoTable): Int = synchronized(table(t).size)

  /** Every item of `t`, in key order (test inspection). */
  def items(t: DynamoTable): Vector[Item] = synchronized(table(t).values.toVector)

  /** Stores an item directly, bypassing every check (test setup only). */
  def plant(t: DynamoTable, item: Item): Unit = synchronized {
    val k = ItemKey.of(t, item).fold(e => throw IllegalArgumentException(e), identity)
    table(t)((k.partition, k.sort)) = item
  }

  private def maybeFail(): Unit =
    if failures > 0 then
      failures -= 1
      throw TransientStorageException("injected transient failure")

  private def keyOf(t: DynamoTable, item: Item): ItemKey =
    ItemKey
      .of(t, item)
      .fold(e => throw IllegalArgumentException(s"ValidationException: $e"), identity)

  private def store(t: DynamoTable, item: Item): Unit =
    val k = keyOf(t, item)
    table(t)((k.partition, k.sort)) = item
    itemsWritten += 1

  def getItem(t: DynamoTable, key: ItemKey): Option[Item] = synchronized {
    maybeFail()
    table(t).get((key.partition, key.sort))
  }

  def batchGetItems(t: DynamoTable, keys: Vector[ItemKey]): BatchGetResult = synchronized {
    maybeFail()
    DynamoBackend.checkBatch("BatchGetItem", keys, DynamoBackend.MaxBatchGetKeys)
    val n =
      if unprocessedGetPlan.nonEmpty then math.min(unprocessedGetPlan.dequeue(), keys.size) else 0
    val (served, left) = keys.splitAt(keys.size - n)
    BatchGetResult(served.flatMap(k => table(t).get((k.partition, k.sort))), left)
  }

  def putItem(t: DynamoTable, item: Item, condition: PutCondition): Boolean = synchronized {
    maybeFail()
    putItemCallCount += 1
    val k = keyOf(t, item)
    condition match
      case PutCondition.IF_NOT_EXISTS if table(t).contains((k.partition, k.sort)) => false
      case _                                                                      =>
        store(t, item)
        true
  }

  def batchPutItems(t: DynamoTable, items: Vector[Item]): Vector[Item] = synchronized {
    maybeFail()
    batchPutCallCount += 1
    DynamoBackend.checkBatch(
      "BatchWriteItem",
      items.map(keyOf(t, _)),
      DynamoContract.MaxBatchWriteItems
    )
    val n = if unprocessedPlan.nonEmpty then math.min(unprocessedPlan.dequeue(), items.size) else 0
    val (done, left) = items.splitAt(items.size - n)
    done.foreach(store(t, _))
    left
  }

  def query(
      t: DynamoTable,
      partition: String,
      sortKeyPrefix: Option[String],
      limit: Int
  ): Vector[Item] = synchronized {
    maybeFail()
    require(
      limit >= 1 && limit <= DynamoBackend.MaxQueryLimit,
      s"limit must be in [1, ${DynamoBackend.MaxQueryLimit}]"
    )
    table(t).iterator
      .collect {
        case ((p, s), item) if p == partition && sortKeyPrefix.forall(s.startsWith) => item
      }
      .take(limit)
      .toVector
  }
