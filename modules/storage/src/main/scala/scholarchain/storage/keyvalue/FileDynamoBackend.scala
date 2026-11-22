package scholarchain.storage.keyvalue

import java.io.{BufferedWriter, IOException}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import scholarchain.core.config.{DynamoDbSettings, RetryPolicy, RuntimeOutputConfig}
import scholarchain.core.storage.{
  DynamoContract,
  DynamoTable,
  EvidenceBundleItem,
  PutCondition,
  QuerySessionItem
}
import scholarchain.storage.Retrier

/** A [[DynamoBackend]] over append-only JSONL files, one per table, in one run folder. Local runs
  * use it for the QuerySession and EvidenceBundle tables through the same [[KeyValueTable]] code as
  * the DynamoDB adapter, so write semantics are identical: validation, Unchanged on identical
  * content, IF_NOT_EXISTS conditional creates (Conflict on different content, never overwritten),
  * and UNCONDITIONAL updates.
  *
  * Storage: every stored item (dynamodb-items-v1 or dynamodb-query-audit-v1) is appended as one
  * item line (`DynamoContract.itemLine`) to `<folder>/<logical table name>.jsonl`; nothing is ever
  * rewritten, truncated, or deleted. An UNCONDITIONAL update appends the new item; on open, the
  * last line of a key is its current item (an update history stays in the file). Each append is
  * flushed before the call returns. One process owns a folder at a time (writes are serialized in
  * this instance).
  *
  * @param tables
  *   the only tables this backend serves; any other table is refused.
  */
final class FileDynamoBackend private (val folder: Path, tables: Set[DynamoTable])
    extends DynamoBackend
    with AutoCloseable:
  private val items = mutable.Map.empty[DynamoTable, mutable.TreeMap[(String, String), Item]]
  private val writers = mutable.Map.empty[DynamoTable, BufferedWriter]

  def file(t: DynamoTable): Path = folder.resolve(s"${t.logicalName}.jsonl")

  /** Lines appended to the table's file (its write history, not its item count). */
  def lineCount(t: DynamoTable): Long = synchronized {
    writers.get(t).foreach(_.flush())
    if Files.exists(file(t)) then Files.lines(file(t)).count() else 0L
  }

  private def check(t: DynamoTable): mutable.TreeMap[(String, String), Item] =
    require(tables.contains(t), s"${t.logicalName} is not served by this local store")
    items.getOrElseUpdate(t, mutable.TreeMap.empty)

  private[keyvalue] def replay(): Unit =
    tables.foreach { t =>
      val f = file(t)
      if Files.exists(f) then
        Files.readAllLines(f, StandardCharsets.UTF_8).asScala.zipWithIndex.foreach { (line, i) =>
          DynamoContract.parseItemLine(line) match
            case Left(es) =>
              throw IOException(s"$f line ${i + 1}: ${es.map(_.message).mkString("; ")}")
            case Right(item) =>
              val k =
                ItemKey.of(t, item).fold(e => throw IOException(s"$f line ${i + 1}: $e"), identity)
              check(t)((k.partition, k.sort)) = item
        }
    }

  private def append(t: DynamoTable, item: Item): Unit =
    val w = writers.getOrElseUpdate(
      t,
      Files.newBufferedWriter(
        file(t),
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND,
        StandardOpenOption.WRITE
      )
    )
    w.write(DynamoContract.itemLine(item))
    w.write("\n")
    w.flush()

  private def keyOf(t: DynamoTable, item: Item): ItemKey =
    ItemKey
      .of(t, item)
      .fold(e => throw IllegalArgumentException(s"ValidationException: $e"), identity)

  private def store(t: DynamoTable, item: Item): Unit =
    val k = keyOf(t, item)
    append(t, item)
    check(t)((k.partition, k.sort)) = item

  def getItem(t: DynamoTable, key: ItemKey): Option[Item] = synchronized {
    check(t).get((key.partition, key.sort))
  }

  def batchGetItems(t: DynamoTable, keys: Vector[ItemKey]): BatchGetResult = synchronized {
    DynamoBackend.checkBatch("BatchGetItem", keys, DynamoBackend.MaxBatchGetKeys)
    val m = check(t)
    BatchGetResult(keys.flatMap(k => m.get((k.partition, k.sort))), Vector.empty)
  }

  def putItem(t: DynamoTable, item: Item, condition: PutCondition): Boolean = synchronized {
    val k = keyOf(t, item)
    condition match
      case PutCondition.IF_NOT_EXISTS if check(t).contains((k.partition, k.sort)) => false
      case _                                                                      =>
        store(t, item)
        true
  }

  def batchPutItems(t: DynamoTable, batch: Vector[Item]): Vector[Item] = synchronized {
    DynamoBackend.checkBatch(
      "BatchWriteItem",
      batch.map(keyOf(t, _)),
      DynamoContract.MaxBatchWriteItems
    )
    batch.foreach(store(t, _))
    Vector.empty
  }

  def query(
      t: DynamoTable,
      partition: String,
      sortKeyPrefix: Option[String],
      limit: Int
  ): Vector[Item] = synchronized {
    require(
      limit >= 1 && limit <= DynamoBackend.MaxQueryLimit,
      s"limit must be in [1, ${DynamoBackend.MaxQueryLimit}]"
    )
    check(t).iterator
      .collect {
        case ((p, s), item) if p == partition && sortKeyPrefix.forall(s.startsWith) => item
      }
      .take(limit)
      .toVector
  }

  def close(): Unit = synchronized {
    writers.values.foreach(_.close())
    writers.clear()
  }

object FileDynamoBackend:
  /** Creates a fresh folder (refused when it exists) for `tables`. */
  def create(folder: Path, tables: Set[DynamoTable]): Either[String, FileDynamoBackend] =
    if Files.exists(folder) then Left(s"$folder exists: a local store needs a fresh run folder")
    else
      try
        Option(folder.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
        Files.createDirectory(folder)
        Right(FileDynamoBackend(folder, tables))
      catch case e: IOException => Left(s"cannot create $folder: ${e.getMessage}")

  /** Reopens an existing folder: replays every table file (last line per key wins). */
  def open(folder: Path, tables: Set[DynamoTable]): Either[String, FileDynamoBackend] =
    if !Files.isDirectory(folder) then Left(s"$folder is not a local store folder")
    else
      val b = FileDynamoBackend(folder, tables)
      try
        b.synchronized(b.replay())
        Right(b)
      catch case e: IOException => Left(e.getMessage)

/** The local audit store: the QuerySession and EvidenceBundle tables over [[FileDynamoBackend]]
  * under a fresh run folder `<runtimeOutput.root>/audit/run=<runLabel>/`, written through the same
  * [[KeyValueTable]] ports (and so the same conditional-write semantics) as the DynamoDB adapters.
  */
final class LocalAuditStore private (
    val backend: FileDynamoBackend,
    batchSize: Int,
    retrier: Retrier
) extends AutoCloseable:
  val querySession: KeyValueTable[QuerySessionItem] =
    KeyValueTable(backend, ItemCodecs.querySession, batchSize, retrier)
  val evidenceBundle: KeyValueTable[EvidenceBundleItem] =
    KeyValueTable(backend, ItemCodecs.evidenceBundle, batchSize, retrier)

  /** Query audit records and evidence bundles (dynamodb-query-audit-v1), same semantics as
    * `KeyValueTables.queryAudit` over DynamoDB.
    */
  val queryAudit: QueryAuditStore = QueryAuditStore(backend, batchSize, retrier)

  def folder: Path = backend.folder
  def close(): Unit = backend.close()

object LocalAuditStore:
  val Tables: Set[DynamoTable] = Set(DynamoTable.QUERY_SESSION, DynamoTable.EVIDENCE_BUNDLE)

  /** Run labels are folder-name safe. */
  val RunLabelForm: scala.util.matching.Regex = "[A-Za-z0-9][A-Za-z0-9._\\-]{0,127}".r

  def folderOf(runtimeOutput: RuntimeOutputConfig, runLabel: String): Path =
    Path.of(runtimeOutput.root).resolve("audit").resolve(s"run=$runLabel")

  /** A fresh store for one run; refused when the run label is malformed or its folder exists. */
  def create(
      runtimeOutput: RuntimeOutputConfig,
      runLabel: String,
      dynamodb: DynamoDbSettings,
      retry: RetryPolicy
  ): Either[String, LocalAuditStore] =
    if runLabel == null || !RunLabelForm.matches(runLabel) then
      Left(s"run label '$runLabel' must match ${RunLabelForm.regex}")
    else
      FileDynamoBackend
        .create(folderOf(runtimeOutput, runLabel), Tables)
        .map(b => LocalAuditStore(b, dynamodb.batchSize, Retrier.system(retry)))

  /** Reopens a run folder (for reading back, or continuing the same run). */
  def open(
      folder: Path,
      dynamodb: DynamoDbSettings,
      retry: RetryPolicy
  ): Either[String, LocalAuditStore] =
    FileDynamoBackend
      .open(folder, Tables)
      .map(b => LocalAuditStore(b, dynamodb.batchSize, Retrier.system(retry)))
