package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Instant

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue,
  ConditionalCheckFailedException,
  DynamoDbException,
  GetItemRequest,
  GetItemResponse,
  PutItemRequest,
  PutItemResponse
}
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.{
  DeleteMessageRequest,
  DeleteMessageResponse,
  GetQueueAttributesRequest,
  GetQueueAttributesResponse,
  GetQueueUrlRequest,
  GetQueueUrlResponse,
  Message,
  MessageSystemAttributeName,
  QueueAttributeName,
  QueueDoesNotExistException,
  ReceiveMessageRequest,
  ReceiveMessageResponse,
  SendMessageRequest,
  SendMessageResponse,
  SqsException
}

import scholarchain.core.api.{JobMessage, JobRecord, QueryAnswer, QueryRequest}
import scholarchain.storage.service.DynamoVersionedTable

/** In-memory fake of the DynamoDB SDK client with the semantics the service tables rely on:
  * strongly consistent GetItem and PutItem with exactly the two condition expressions of
  * [[DynamoVersionedTable]]. Any other expression or API call fails the test (the interface's
  * default methods throw UnsupportedOperationException, so a table, delete, or scan call cannot
  * pass silently).
  */
final class FakeDynamoDbClient extends DynamoDbClient:
  private val items = mutable.Map.empty[(String, String), java.util.Map[String, AttributeValue]]
  private var failures = 0
  private var lostResponses = 0
  val requests: ArrayBuffer[AnyRef] = ArrayBuffer.empty

  /** The next `n` calls fail with HTTP 500 before doing anything. */
  def failNext(n: Int): Unit = synchronized { failures = n }

  /** The next `n` puts are applied, then fail with HTTP 500 (the response was lost). */
  def loseNextResponses(n: Int): Unit = synchronized { lostResponses = n }

  def item(table: String, pk: String): Option[Map[String, AttributeValue]] =
    synchronized(items.get((table, pk)).map(_.asScala.toMap))

  /** Replaces a stored attribute (test setup for corruption). */
  def tamper(table: String, pk: String, attr: String, v: AttributeValue): Unit = synchronized {
    val m = java.util.HashMap[String, AttributeValue](items((table, pk)))
    m.put(attr, v)
    items((table, pk)) = m
  }

  private def serverError(): Nothing =
    throw DynamoDbException.builder().message("fake 500").statusCode(500).build()

  private def maybeFail(): Unit =
    if failures > 0 then
      failures -= 1
      serverError()

  override def serviceName(): String = "dynamodb"
  override def close(): Unit = ()

  override def getItem(r: GetItemRequest): GetItemResponse = synchronized {
    requests += r
    maybeFail()
    require(r.consistentRead() == true, "reads must be strongly consistent")
    val pk = r.key().get(DynamoVersionedTable.PartitionKey).s()
    items.get((r.tableName(), pk)) match
      case Some(i) => GetItemResponse.builder().item(i).build()
      case None    => GetItemResponse.builder().build()
  }

  override def putItem(r: PutItemRequest): PutItemResponse = synchronized {
    requests += r
    maybeFail()
    val pk = r.item().get(DynamoVersionedTable.PartitionKey).s()
    val key = (r.tableName(), pk)
    val names = r.expressionAttributeNames().asScala
    val ok = r.conditionExpression() match
      case DynamoVersionedTable.CreateCondition =>
        require(names.get("#pk").contains(DynamoVersionedTable.PartitionKey))
        !items.contains(key)
      case DynamoVersionedTable.ReplaceCondition =>
        require(names.get("#v").contains(DynamoVersionedTable.VersionAttr))
        val expected = r.expressionAttributeValues().get(":expected").n()
        items.get(key).exists(_.get(DynamoVersionedTable.VersionAttr).n() == expected)
      case other => throw IllegalArgumentException(s"unexpected condition expression: $other")
    if !ok then
      throw ConditionalCheckFailedException.builder().message("condition").statusCode(400).build()
    items(key) = r.item()
    if lostResponses > 0 then
      lostResponses -= 1
      serverError()
    PutItemResponse.builder().build()
  }

/** In-memory fake of the SQS SDK client: standard queues with a manual clock, visibility timeout,
  * receive counts, receipt handles (only the latest deletes), and redrive to a dead-letter queue
  * after `maxReceiveCount` receives (moved on the receive that would exceed it, as SQS does). Queue
  * administration calls are not implemented and fail the test.
  */
final class FakeSqsClient(var nowMs: Long = 1000000L) extends SqsClient:
  final case class Msg(
      id: String,
      body: String,
      var receiveCount: Int,
      var invisibleUntil: Long,
      var receipt: String
  )
  private final case class Q(name: String, url: String, attrs: Map[QueueAttributeName, String]):
    val messages: ArrayBuffer[Msg] = ArrayBuffer.empty

  private val queues = mutable.LinkedHashMap.empty[String, Q]
  private var seq = 0
  private var failures = 0
  val receiveRequests: ArrayBuffer[ReceiveMessageRequest] = ArrayBuffer.empty
  val sendCalls: ArrayBuffer[String] = ArrayBuffer.empty

  def failNext(n: Int): Unit = synchronized { failures = n }

  private def next(p: String) = { seq += 1; s"$p-$seq" }

  def addQueue(name: String, attrs: Map[QueueAttributeName, String] = Map.empty): String =
    synchronized {
      val url = s"fake://sqs/$name"
      queues(url) = Q(name, url, attrs)
      url
    }

  /** A redrive policy naming `deadLetterName` with `maxReceiveCount`. */
  def redrive(deadLetterName: String, maxReceiveCount: Int): Map[QueueAttributeName, String] =
    Map(
      QueueAttributeName.REDRIVE_POLICY ->
        s"""{"deadLetterTargetArn":"arn:fake:sqs:local:0:$deadLetterName","maxReceiveCount":"$maxReceiveCount"}"""
    )

  def messages(url: String): Vector[Msg] = synchronized(queues(url).messages.toVector)

  /** Plants a raw body (a poison message) directly in a queue. */
  def plant(url: String, body: String): Unit = synchronized {
    queues(url).messages += Msg(next("m"), body, 0, 0L, "")
  }

  private def maybeFail(): Unit =
    if failures > 0 then
      failures -= 1
      throw SqsException.builder().message("fake 500").statusCode(500).build()

  private def q(url: String): Q =
    queues.getOrElse(
      url,
      throw QueueDoesNotExistException.builder().message("no queue").statusCode(400).build()
    )

  override def serviceName(): String = "sqs"
  override def close(): Unit = ()

  override def getQueueUrl(r: GetQueueUrlRequest): GetQueueUrlResponse = synchronized {
    maybeFail()
    queues.values
      .find(_.name == r.queueName())
      .map(x => GetQueueUrlResponse.builder().queueUrl(x.url).build())
      .getOrElse(
        throw QueueDoesNotExistException.builder().message("no queue").statusCode(400).build()
      )
  }

  override def getQueueAttributes(r: GetQueueAttributesRequest): GetQueueAttributesResponse =
    synchronized {
      maybeFail()
      val x = q(r.queueUrl())
      val wanted = r.attributeNames().asScala.toSet
      val attrs = x.attrs.filter((k, _) => wanted(k)) ++
        Option.when(wanted(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES))(
          QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES -> x.messages.size.toString
        )
      GetQueueAttributesResponse.builder().attributes(attrs.asJava).build()
    }

  override def sendMessage(r: SendMessageRequest): SendMessageResponse = synchronized {
    sendCalls += r.queueUrl()
    maybeFail()
    val id = next("m")
    q(r.queueUrl()).messages += Msg(id, r.messageBody(), 0, 0L, "")
    SendMessageResponse.builder().messageId(id).build()
  }

  override def receiveMessage(r: ReceiveMessageRequest): ReceiveMessageResponse = synchronized {
    receiveRequests += r
    maybeFail()
    require(r.maxNumberOfMessages() >= 1 && r.maxNumberOfMessages() <= 10)
    val x = q(r.queueUrl())
    val redrive = x.attrs
      .get(QueueAttributeName.REDRIVE_POLICY)
      .flatMap(scholarchain.storage.service.SqsJobQueue.parseRedrivePolicy)
    val out = ArrayBuffer.empty[Message]
    for m <- x.messages.toVector if out.size < r.maxNumberOfMessages() && m.invisibleUntil <= nowMs
    do
      redrive match
        case Some((arn, max)) if m.receiveCount >= max =>
          val dlqName = arn.split(":").last
          val dlq = queues.values.find(_.name == dlqName).get
          x.messages -= m
          dlq.messages += Msg(m.id, m.body, 0, 0L, "")
        case _ =>
          m.receiveCount += 1
          m.receipt = next("rh")
          m.invisibleUntil = nowMs + r.visibilityTimeout().toLong * 1000L
          out += Message
            .builder()
            .messageId(m.id)
            .receiptHandle(m.receipt)
            .body(m.body)
            .attributes(
              Map(
                MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT -> m.receiveCount.toString
              ).asJava
            )
            .build()
    ReceiveMessageResponse.builder().messages(out.asJava).build()
  }

  override def deleteMessage(r: DeleteMessageRequest): DeleteMessageResponse = synchronized {
    maybeFail()
    val x = q(r.queueUrl())
    x.messages.find(_.receipt == r.receiptHandle()).foreach(x.messages -= _)
    DeleteMessageResponse.builder().build()
  }

/** Valid Phase 10 records for the service-store tests. */
object ServiceFixtures:
  val T0: Instant = Instant.parse("2026-11-22T18:00:00Z")
  val HashA: String = QueryRequest.requestHash(QueryRequest.question("Who coauthored most?"))
  val HashB: String = QueryRequest.requestHash(QueryRequest.question("Who bridges communities?"))

  def message(jobId: String = "job-1", question: String = "Who coauthored most?"): JobMessage =
    JobMessage.of(jobId, s"qry-$jobId", "trace-1", QueryRequest.question(question), T0)

  def job(jobId: String = "job-1"): JobRecord =
    JobRecord.queued(jobId, s"qry-$jobId", HashA, T0)

  /** The core frozen query-answer-v1 example (query `qry-test-9`). */
  lazy val answer: QueryAnswer =
    upickle.default.read[QueryAnswer](
      String(
        Files.readAllBytes(
          Fixtures.repoRoot.resolve("modules/core/src/test/resources/wire/query-answer-v1.json")
        ),
        StandardCharsets.UTF_8
      )
    )
