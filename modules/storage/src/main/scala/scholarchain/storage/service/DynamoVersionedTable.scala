package scholarchain.storage.service

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException,
  SdkServiceException
}
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue,
  ConditionalCheckFailedException,
  GetItemRequest,
  PutItemRequest
}

import scholarchain.storage.TransientStorageException

/** DynamoDB adapter of [[VersionedTable]] for the Phase 10 service tables (idempotency and jobs).
  * The table name comes only from configuration; the adapter never creates, deletes, or
  * reconfigures a table and never deletes an item.
  *
  * Item schema (dynamodb-service-items-v1; the Terraform table definition must match):
  *   - `pk` (S): partition key, the only key attribute (no sort key);
  *   - `body` (S): the record's wire JSON;
  *   - `version` (N): optimistic-concurrency version, 1 on create;
  *   - `expiresAt` (N): epoch seconds; the table's TTL attribute;
  *   - `bodySha256` (S): SHA-256 of `body`, checked on every read;
  *   - `itemSchema` (S): `dynamodb-service-items-v1`.
  *
  * Writes are PutItem with `attribute_not_exists(#pk)` (create) or `#v = :expected` (replace);
  * reads are strongly consistent GetItem. SDK retries are off; transient failures surface as
  * [[TransientStorageException]] for the configured retry.
  */
final class DynamoVersionedTable(client: DynamoDbClient, tableName: String) extends VersionedTable:
  import DynamoVersionedTable.*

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

  private def s(v: String) = AttributeValue.builder().s(v).build()
  private def n(v: Long) = AttributeValue.builder().n(v.toString).build()

  private def itemOf(i: VersionedItem): java.util.Map[String, AttributeValue] =
    Map(
      PartitionKey -> s(i.key),
      BodyAttr -> s(i.body),
      VersionAttr -> n(i.version),
      ExpiresAttr -> n(i.expiresAtEpochSeconds),
      HashAttr -> s(i.bodySha256),
      SchemaAttr -> s(ItemSchema)
    ).asJava

  def get(key: String): Option[VersionedItem] = classify("GetItem") {
    val r = client.getItem(
      GetItemRequest
        .builder()
        .tableName(tableName)
        .key(Map(PartitionKey -> s(key)).asJava)
        .consistentRead(true)
        .build()
    )
    if !r.hasItem || r.item().isEmpty then None
    else
      val m = r.item().asScala
      def str(a: String) = m.get(a).flatMap(v => Option(v.s()))
      def num(a: String) = m.get(a).flatMap(v => Option(v.n())).flatMap(_.toLongOption)
      (str(PartitionKey), str(BodyAttr), num(VersionAttr), num(ExpiresAttr), str(HashAttr)) match
        case (Some(k), Some(b), Some(v), Some(e), Some(h)) => Some(VersionedItem(k, b, v, e, h))
        case _                                             =>
          // Hash "" never matches: VersionedOps reports the item as corrupt.
          Some(VersionedItem(key, str(BodyAttr).getOrElse(""), -1L, 0L, ""))
  }

  private def put(i: VersionedItem, condition: String, values: Map[String, AttributeValue]) =
    val b = PutItemRequest
      .builder()
      .tableName(tableName)
      .item(itemOf(i))
      .conditionExpression(condition)
      .expressionAttributeNames(
        (if condition == CreateCondition then Map("#pk" -> PartitionKey)
         else Map("#v" -> VersionAttr)).asJava
      )
    if values.nonEmpty then b.expressionAttributeValues(values.asJava)
    try
      client.putItem(b.build())
      true
    catch case _: ConditionalCheckFailedException => false

  def create(key: String, body: String, expiresAt: Long): Boolean = classify("PutItem") {
    put(VersionedTable.item(key, body, 1L, expiresAt), CreateCondition, Map.empty)
  }

  def replace(key: String, body: String, expiresAt: Long, expectedVersion: Long): Boolean =
    classify("PutItem") {
      put(
        VersionedTable.item(key, body, expectedVersion + 1, expiresAt),
        ReplaceCondition,
        Map(":expected" -> n(expectedVersion))
      )
    }

  /** The client is shared by the stores of one process and closed by its owner. */
  def close(): Unit = ()

object DynamoVersionedTable:
  val ItemSchema: String = "dynamodb-service-items-v1"
  val PartitionKey: String = "pk"
  val BodyAttr: String = "body"
  val VersionAttr: String = "version"
  val ExpiresAttr: String = "expiresAt"
  val HashAttr: String = "bodySha256"
  val SchemaAttr: String = "itemSchema"

  /** The only two condition expressions the adapter sends. */
  val CreateCondition: String = "attribute_not_exists(#pk)"
  val ReplaceCondition: String = "#v = :expected"
