package scholarchain.storage.service

import java.time.Duration

import scala.jdk.CollectionConverters.*
import scala.util.Try

import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException,
  SdkServiceException
}
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.{
  DeleteMessageRequest,
  GetQueueAttributesRequest,
  GetQueueUrlRequest,
  Message,
  MessageSystemAttributeName,
  QueueAttributeName,
  ReceiveMessageRequest,
  SendMessageRequest
}

import scholarchain.core.api.JobMessage
import scholarchain.core.config.{AwsService, ConfigError, ConfigKeys, ScholarChainConfig}
import scholarchain.storage.{Retrier, TransientStorageException}
import scholarchain.storage.aws.AwsClients

/** SQS adapter of [[JobQueue]]. Queue names and the Region come only from configuration
  * (environment-only); the adapter never creates, deletes, purges, or reconfigures a queue.
  *
  *   - send: SendMessage with the job-message-v1 body; never retried (a retry could duplicate).
  *   - receive: ReceiveMessage with the configured visibility timeout and long-poll wait, asking
  *     for `ApproximateReceiveCount`; never retried.
  *   - delete: DeleteMessage by receipt handle; retried (idempotent).
  *   - dead letters: SQS moves a message to the dead-letter queue itself after `maxReceiveCount`
  *     receives (the redrive policy Terraform sets). [[SqsJobQueue.connect]] reads both queue URLs
  *     and the main queue's `RedrivePolicy` and refuses to start unless it names the configured
  *     dead-letter queue with `maxReceiveCount` = `jobs.maxReceives`. The worker reads the
  *     dead-letter queue with [[receiveDeadLetters]].
  *
  * SDK retries are off; each call has the API call timeout (a receive gets the long-poll wait on
  * top of it).
  */
final class SqsJobQueue private (
    client: SqsClient,
    val queueUrl: String,
    val deadLetterQueueUrl: String,
    settings: JobQueueSettings,
    retrier: Retrier,
    apiCallTimeoutMs: Long
) extends JobQueue:
  private val counters = QueueCounters()

  def send(message: JobMessage): Either[StoreError, String] =
    counters.count(counters.sent, counters.sendFailures)(
      JobQueue
        .encode(message)
        .flatMap(body =>
          StoreError.guard("SQS send")(SqsJobQueue.classify("SendMessage") {
            client
              .sendMessage(
                SendMessageRequest.builder().queueUrl(queueUrl).messageBody(body).build()
              )
              .messageId()
          })
        )
    )

  private def receiveFrom(url: String, max: Int, waitSeconds: Int): Vector[ReceivedJob] =
    SqsJobQueue.classify("ReceiveMessage") {
      val r = client.receiveMessage(
        ReceiveMessageRequest
          .builder()
          .queueUrl(url)
          .maxNumberOfMessages(max)
          .waitTimeSeconds(waitSeconds)
          .visibilityTimeout(settings.visibilityTimeoutSeconds)
          .messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT)
          .overrideConfiguration(b =>
            b.apiCallTimeout(Duration.ofMillis(apiCallTimeoutMs + waitSeconds.toLong * 1000L))
          )
          .build()
      )
      r.messages().asScala.toVector.map(SqsJobQueue.received)
    }

  def receive(maxMessages: Int): Either[StoreError, Vector[ReceivedJob]] =
    JobQueue.checkBatch(maxMessages).flatMap { _ =>
      val r = StoreError.guard("SQS receive")(
        receiveFrom(queueUrl, maxMessages, settings.receiveWaitSeconds)
      )
      r.foreach(v => counters.received.addAndGet(v.size))
      r
    }

  private def deleteFrom(url: String, receipt: String): Either[StoreError, Unit] =
    counters.count(counters.deleted, counters.deleteFailures)(
      JobQueue
        .checkReceipt(receipt)
        .flatMap(_ =>
          StoreError.guard("SQS delete")(retrier.run(SqsJobQueue.classify("DeleteMessage") {
            client.deleteMessage(
              DeleteMessageRequest.builder().queueUrl(url).receiptHandle(receipt).build()
            )
            ()
          }))
        )
    )

  def delete(receipt: String): Either[StoreError, Unit] = deleteFrom(queueUrl, receipt)

  def receiveDeadLetters(maxMessages: Int): Either[StoreError, Vector[ReceivedJob]] =
    JobQueue.checkBatch(maxMessages).flatMap { _ =>
      val r = StoreError.guard("SQS dead-letter receive")(
        receiveFrom(deadLetterQueueUrl, maxMessages, 0)
      )
      r.foreach(v => counters.deadLetterReceived.addAndGet(v.size))
      r
    }

  def deleteDeadLetter(receipt: String): Either[StoreError, Unit] =
    deleteFrom(deadLetterQueueUrl, receipt)

  def ping(): Either[StoreError, Unit] =
    StoreError.guard("SQS ping")(retrier.run(SqsJobQueue.classify("GetQueueAttributes") {
      client.getQueueAttributes(
        GetQueueAttributesRequest
          .builder()
          .queueUrl(queueUrl)
          .attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES)
          .build()
      )
      ()
    }))

  def stats: QueueStats = counters.snapshot

  def close(): Unit = client.close()

object SqsJobQueue:
  private[service] def classify[A](what: String)(op: => A): A =
    try op
    catch
      case e: SdkServiceException
          if e.statusCode == 429 || e.statusCode >= 500 || e.isThrottlingException =>
        throw TransientStorageException(s"SQS $what: transient ${e.statusCode}", e)
      case e @ (_: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException) =>
        throw TransientStorageException(s"SQS $what: timeout", e)
      case e: SdkClientException if e.retryable() =>
        throw TransientStorageException(s"SQS $what: client failure", e)

  private[service] def received(m: Message): ReceivedJob =
    val count = Option(m.attributes().get(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT))
      .flatMap(_.toIntOption)
      .getOrElse(1)
    ReceivedJob(m.messageId(), m.receiptHandle(), count, JobQueue.decode(m.body()))

  /** Parses a `RedrivePolicy` attribute: (dead-letter target ARN, maxReceiveCount). */
  def parseRedrivePolicy(json: String): Option[(String, Int)] =
    Try {
      val o = ujson.read(json).obj
      val arn = o("deadLetterTargetArn").str
      val max = o("maxReceiveCount") match
        case ujson.Num(n) => n.toInt
        case ujson.Str(s) => s.trim.toInt
        case _            => throw IllegalArgumentException()
      (arn, max)
    }.toOption

  /** Connects to existing queues (read-only calls): resolves both queue URLs and checks the main
    * queue's redrive policy. Left (a message naming the setting, never a value) on any mismatch.
    */
  def connect(
      client: SqsClient,
      queueName: String,
      deadLetterQueueName: String,
      settings: JobQueueSettings,
      retrier: Retrier,
      apiCallTimeoutMs: Long
  ): Either[String, SqsJobQueue] =
    def url(name: String, what: String): Either[String, String] =
      StoreError
        .guard(s"SQS GetQueueUrl ($what)")(retrier.run(classify("GetQueueUrl") {
          client.getQueueUrl(GetQueueUrlRequest.builder().queueName(name).build()).queueUrl()
        }))
        .left
        .map(e => s"cannot resolve the $what: ${e.message}")
    for
      main <- url(queueName, "job queue (jobs.queueName)")
      dlq <- url(deadLetterQueueName, "dead-letter queue (jobs.deadLetterQueueName)")
      attrs <- StoreError
        .guard("SQS GetQueueAttributes")(retrier.run(classify("GetQueueAttributes") {
          client
            .getQueueAttributes(
              GetQueueAttributesRequest
                .builder()
                .queueUrl(main)
                .attributeNames(QueueAttributeName.REDRIVE_POLICY)
                .build()
            )
            .attributes()
        }))
        .left
        .map(e => s"cannot read the job queue's redrive policy: ${e.message}")
      policy <- Option(attrs.get(QueueAttributeName.REDRIVE_POLICY))
        .flatMap(parseRedrivePolicy)
        .toRight("the job queue has no readable RedrivePolicy (dead-letter by redrive is required)")
      _ <- Either.cond(
        policy._1.endsWith(s":$deadLetterQueueName"),
        (),
        "the job queue's RedrivePolicy does not target the configured dead-letter queue"
      )
      _ <- Either.cond(
        policy._2 == settings.maxReceives,
        (),
        s"the job queue's maxReceiveCount (${policy._2}) differs from jobs.maxReceives " +
          s"(${settings.maxReceives})"
      )
    yield SqsJobQueue(client, main, dlq, settings, retrier, apiCallTimeoutMs)

  /** The SQS client (no network call): Region, SDK retries off, the API call timeout, and, under
    * the emulator profile, the SQS endpoint override and trust store ([[AwsClients]]). Refused
    * unless the Region and both queue names are set
    * ([[scholarchain.core.config.JobsConfig.liveCheck]]).
    */
  def client(config: ScholarChainConfig): Either[Vector[ConfigError], SqsClient] =
    config.jobs.liveCheck(config.storage.targets.region).flatMap { _ =>
      AwsClients.build(
        SqsClient.builder(),
        AwsService.SQS,
        config.storage.targets.region.get,
        config.storage.apiCallTimeoutMs,
        config.emulator
      )(_.build())
    }

  /** The live queue: [[client]] then [[connect]] (read-only calls to SQS). */
  def create(config: ScholarChainConfig): Either[Vector[ConfigError], SqsJobQueue] =
    client(config).flatMap { c =>
      connect(
        c,
        config.jobs.queueName.get,
        config.jobs.deadLetterQueueName.get,
        JobQueueSettings.from(config.jobs),
        Retrier.system(config.storage.retry),
        config.storage.apiCallTimeoutMs
      ).left.map { e =>
        c.close()
        val k = ConfigKeys.JobsQueueName
        Vector(ConfigError(k.path, k.envVar, s"The live SQS job queue refuses to start: $e."))
      }
    }
