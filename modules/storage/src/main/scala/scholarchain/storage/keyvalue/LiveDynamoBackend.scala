package scholarchain.storage.keyvalue

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException,
  SdkServiceException
}
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue as SdkValue,
  BatchGetItemRequest,
  BatchWriteItemRequest,
  ConditionalCheckFailedException,
  GetItemRequest,
  KeysAndAttributes,
  PutItemRequest,
  PutRequest,
  QueryRequest,
  WriteRequest
}

import scholarchain.core.config.{AwsService, ConfigError, EmulatorConfig, LiveStore, StorageConfig}
import scholarchain.core.storage.{AttributeValue, DynamoTable, PutCondition}
import scholarchain.storage.TransientStorageException
import scholarchain.storage.aws.AwsClients

/** Live DynamoDB backend (AWS SDK for Java 2.x). Table names and the Region come only from
  * configuration. SDK retries are off (the configured policy is the only retry, and retries are
  * counted); every call has the configured API call timeout; reads are strongly consistent. The
  * backend never creates, deletes, or reconfigures tables, and never deletes items.
  */
final class LiveDynamoBackend private (client: DynamoDbClient, names: Map[DynamoTable, String])
    extends DynamoBackend
    with AutoCloseable:

  private def name(t: DynamoTable): String = names(t)

  private def classify[A](what: String)(op: => A): A =
    try op
    catch
      case e: SdkServiceException
          if e.statusCode == 429 || e.statusCode >= 500 || e.isThrottlingException ||
            Set(
              "ProvisionedThroughputExceededException",
              "RequestLimitExceeded",
              "ThrottlingException"
            ).contains(Option(e.getClass.getSimpleName).getOrElse("")) =>
        throw TransientStorageException(s"DynamoDB $what: transient ${e.statusCode}", e)
      case e @ (_: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException) =>
        throw TransientStorageException(s"DynamoDB $what: timeout", e)
      case e: SdkClientException if e.retryable() =>
        throw TransientStorageException(s"DynamoDB $what: client failure", e)

  private def keyMap(t: DynamoTable, k: ItemKey): java.util.Map[String, SdkValue] =
    LiveDynamoBackend.toSdk(ItemKey.attributes(t, k))

  def getItem(t: DynamoTable, key: ItemKey): Option[Item] = classify("GetItem") {
    val r = client.getItem(
      GetItemRequest.builder().tableName(name(t)).key(keyMap(t, key)).consistentRead(true).build()
    )
    if r.hasItem && !r.item().isEmpty then Some(LiveDynamoBackend.fromSdk(r.item())) else None
  }

  def batchGetItems(t: DynamoTable, keys: Vector[ItemKey]): BatchGetResult =
    DynamoBackend.checkBatch("BatchGetItem", keys, DynamoBackend.MaxBatchGetKeys)
    classify("BatchGetItem") {
      val r = client.batchGetItem(
        BatchGetItemRequest
          .builder()
          .requestItems(
            Map(
              name(t) -> KeysAndAttributes
                .builder()
                .keys(keys.map(keyMap(t, _)).asJava)
                .consistentRead(true)
                .build()
            ).asJava
          )
          .build()
      )
      val items = Option(r.responses().get(name(t))).map(_.asScala.toVector).getOrElse(Vector.empty)
      val left = Option(r.unprocessedKeys().get(name(t)))
        .map(_.keys().asScala.toVector)
        .getOrElse(Vector.empty)
      BatchGetResult(
        items.map(LiveDynamoBackend.fromSdk),
        left.flatMap(m => ItemKey.of(t, LiveDynamoBackend.fromSdk(m)).toOption)
      )
    }

  def putItem(t: DynamoTable, item: Item, condition: PutCondition): Boolean = classify("PutItem") {
    val b = PutItemRequest.builder().tableName(name(t)).item(LiveDynamoBackend.toSdk(item))
    if condition == PutCondition.IF_NOT_EXISTS then
      b.conditionExpression("attribute_not_exists(#pk)")
        .expressionAttributeNames(Map("#pk" -> t.partitionKey).asJava)
    try
      client.putItem(b.build())
      true
    catch case _: ConditionalCheckFailedException => false
  }

  def batchPutItems(t: DynamoTable, items: Vector[Item]): Vector[Item] =
    DynamoBackend.checkBatch(
      "BatchWriteItem",
      items.map(i => ItemKey.of(t, i).fold(e => throw IllegalArgumentException(e), identity)),
      scholarchain.core.storage.DynamoContract.MaxBatchWriteItems
    )
    classify("BatchWriteItem") {
      val requests = items.map(i =>
        WriteRequest
          .builder()
          .putRequest(PutRequest.builder().item(LiveDynamoBackend.toSdk(i)).build())
          .build()
      )
      val r = client.batchWriteItem(
        BatchWriteItemRequest.builder().requestItems(Map(name(t) -> requests.asJava).asJava).build()
      )
      Option(r.unprocessedItems().get(name(t)))
        .map(
          _.asScala.toVector
            .flatMap(w => Option(w.putRequest()).map(p => LiveDynamoBackend.fromSdk(p.item())))
        )
        .getOrElse(Vector.empty)
    }

  def query(
      t: DynamoTable,
      partition: String,
      sortKeyPrefix: Option[String],
      limit: Int
  ): Vector[Item] =
    require(limit >= 1 && limit <= DynamoBackend.MaxQueryLimit, "query limit out of range")
    classify("Query") {
      val names = Map("#pk" -> t.partitionKey) ++ sortKeyPrefix.map(_ => "#sk" -> t.sortKey)
      val values = Map(":pk" -> SdkValue.builder().s(partition).build()) ++
        sortKeyPrefix.map(p => ":prefix" -> SdkValue.builder().s(p).build())
      val condition = "#pk = :pk" + sortKeyPrefix.fold("")(_ => " AND begins_with(#sk, :prefix)")
      val out = Vector.newBuilder[Item]
      var count = 0
      var start: Option[java.util.Map[String, SdkValue]] = None
      var more = true
      while more && count < limit do
        val b = QueryRequest
          .builder()
          .tableName(name(t))
          .keyConditionExpression(condition)
          .expressionAttributeNames(names.asJava)
          .expressionAttributeValues(values.asJava)
          .consistentRead(true)
          .limit(limit - count)
        start.foreach(b.exclusiveStartKey)
        val r = client.query(b.build())
        r.items().asScala.foreach { i =>
          if count < limit then
            out += LiveDynamoBackend.fromSdk(i)
            count += 1
        }
        start = Option(r.lastEvaluatedKey()).filter(m => r.hasLastEvaluatedKey && !m.isEmpty)
        more = start.isDefined
      out.result()
    }

  def close(): Unit = client.close()

object LiveDynamoBackend:

  /** A DynamoDB client (no network call): the Region (required), SDK retries off, the API call
    * timeout, and, under the emulator profile, the DynamoDB endpoint override and trust store
    * ([[AwsClients]]). Used by this backend and by the Phase 10 service stores.
    */
  def client(
      config: StorageConfig,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], DynamoDbClient] =
    config.targets.region match
      case None =>
        val k = scholarchain.core.config.ConfigKeys.StorageRegion
        Left(Vector(ConfigError(k.path, k.envVar, s"'${k.path}' is not set (${k.envVar.get}).")))
      case Some(region) =>
        AwsClients.build(
          DynamoDbClient.builder(),
          AwsService.DYNAMODB,
          region,
          config.apiCallTimeoutMs,
          emulator
        )(_.build())

  /** Refuses to start (Left, naming each missing environment variable) unless the Region and all
    * five table names are configured. Credentials come from the default provider chain.
    */
  def create(
      config: StorageConfig,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], LiveDynamoBackend] =
    config.liveCheck(LiveStore.DYNAMODB).flatMap(_ => client(config, emulator)).map { client =>
      val tb = config.dynamodb.tables
      LiveDynamoBackend(
        client,
        Map(
          DynamoTable.RUN_LEDGER -> tb.runLedger.get,
          DynamoTable.ENTITY_LINK_CACHE -> tb.entityLinkCache.get,
          DynamoTable.QUERY_SESSION -> tb.querySession.get,
          DynamoTable.EVIDENCE_BUNDLE -> tb.evidenceBundle.get,
          DynamoTable.ARTIFACT_REGISTRY -> tb.artifactRegistry.get
        )
      )
    }

  def toSdk(v: AttributeValue): SdkValue = v match
    case AttributeValue.S(s)    => SdkValue.builder().s(s).build()
    case AttributeValue.N(n)    => SdkValue.builder().n(n).build()
    case AttributeValue.BOOL(b) => SdkValue.builder().bool(b).build()
    case AttributeValue.L(xs)   => SdkValue.builder().l(xs.map(toSdk).asJava).build()

  def toSdk(item: Item): java.util.Map[String, SdkValue] = item.map((k, v) => k -> toSdk(v)).asJava

  /** Converts an SDK value; types outside dynamodb-items-v1 are rejected. */
  def fromSdk(v: SdkValue): AttributeValue =
    if v.s() != null then AttributeValue.S(v.s())
    else if v.n() != null then AttributeValue.N(v.n())
    else if v.bool() != null then AttributeValue.BOOL(v.bool().booleanValue)
    else if v.hasL then AttributeValue.L(v.l().asScala.toVector.map(fromSdk))
    else throw IllegalArgumentException(s"unsupported DynamoDB attribute type: ${v.`type`()}")

  def fromSdk(item: java.util.Map[String, SdkValue]): Item =
    item.asScala.iterator.map((k, v) => k -> fromSdk(v)).toMap
