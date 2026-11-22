package scholarchain.rag.runtime.llm

import java.time.Duration

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import scala.util.control.NonFatal

import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient
import software.amazon.awssdk.services.bedrockruntime.model.{
  ContentBlock,
  ConversationRole,
  ConverseRequest,
  InferenceConfiguration,
  InternalServerException,
  Message,
  ModelTimeoutException,
  ServiceUnavailableException,
  SystemContentBlock,
  ThrottlingException
}

import scholarchain.core.config.{LlmProvider, PaidCall, PaidRunCheck, ScholarChainConfig}

/** The Amazon Bedrock adapter over the Bedrock Runtime Converse API (AWS SDK for Java 2.x).
  *
  * Tested only against a fake [[BedrockRuntimeClient]]; it is never called live in Phase 9 (the
  * account's Bedrock quota is 0). Credentials come from the SDK default chain inside the client,
  * never from ScholarChain code. Throttling, service-unavailable, internal-server, and
  * model-timeout errors are Transient; every other error is Permanent. Failure reasons carry the
  * exception class and HTTP status only, never the SDK message (which may echo request details).
  */
final class BedrockClient(client: BedrockRuntimeClient, val model: String) extends LlmClient:
  val provider: LlmProvider = LlmProvider.BEDROCK

  override def toString: String = s"BedrockClient(model=$model)"

  private[llm] def converseRequest(request: LlmRequest): ConverseRequest =
    ConverseRequest
      .builder()
      .modelId(model)
      .system(SystemContentBlock.fromText(request.system))
      .messages(
        request.messages.map { m =>
          Message
            .builder()
            .role(if m.role == LlmRole.USER then ConversationRole.USER
            else ConversationRole.ASSISTANT)
            .content(ContentBlock.fromText(m.content))
            .build()
        }.asJava
      )
      .inferenceConfig {
        val b = InferenceConfiguration.builder().maxTokens(Integer.valueOf(request.maxOutputTokens))
        request.temperature.foreach(t => b.temperature(java.lang.Float.valueOf(t.toFloat)))
        b.build()
      }
      .build()

  private def failure(e: Throwable): LlmFailure =
    val status = e match
      case s: software.amazon.awssdk.awscore.exception.AwsServiceException =>
        s" (HTTP ${s.statusCode()})"
      case _ => ""
    val what = s"${e.getClass.getSimpleName}$status"
    e match
      case _: ThrottlingException | _: ServiceUnavailableException | _: InternalServerException |
          _: ModelTimeoutException =>
        LlmFailure.Transient(what)
      case _ => LlmFailure.Permanent(what)

  def send(request: LlmRequest): Either[LlmFailure, LlmResponse] =
    try
      val resp = client.converse(converseRequest(request))
      val usage = Option(resp.usage())
      val in = usage.flatMap(u => Option(u.inputTokens())).map(_.longValue)
      val out = usage.flatMap(u => Option(u.outputTokens())).map(_.longValue)
      val content = Option(resp.output()).flatMap(o => Option(o.message())).map(_.content().asScala)
      (in, out, content) match
        case (Some(i), Some(o), Some(blocks)) if i >= 0 && o >= 0 =>
          val texts = blocks.toVector.flatMap(b => Option(b.text()))
          if texts.isEmpty then Left(LlmFailure.Permanent("malformed response: no text content"))
          else Right(LlmResponse(texts.mkString, i, o, model, Option(resp.stopReasonAsString())))
        case _ => Left(LlmFailure.Permanent("malformed response: no usage or no message"))
    catch case NonFatal(e) => Left(failure(e))

  def countTokens(request: LlmRequest): Either[LlmFailure, Long] =
    Left(LlmFailure.Permanent("token counting is not offered by the Bedrock adapter in Phase 9"))

object BedrockClient:
  /** Builds the live adapter after the paid-run check (provider bedrock, a real Bedrock model ID,
    * the Region). Never called in Phase 9 tests.
    */
  def create(config: ScholarChainConfig, env: Map[String, String]): Either[String, BedrockClient] =
    for
      _ <- PaidRunCheck
        .check(config, env, PaidCall.BEDROCK_CONVERSE)
        .left
        .map(es => es.map(_.message).mkString("; "))
      model <- config.llm.bedrockModelId.toRight("llm.bedrockModelId is not set")
      region <- config.storage.targets.region.toRight("the AWS Region is not set")
      client <-
        try
          Right(
            BedrockRuntimeClient
              .builder()
              .region(Region.of(region))
              .overrideConfiguration(
                ClientOverrideConfiguration
                  .builder()
                  .apiCallTimeout(Duration.ofMillis(config.llm.requestTimeoutMs))
                  .build()
              )
              .build()
          )
        catch
          case NonFatal(e) => Left(s"Bedrock client creation failed (${e.getClass.getSimpleName})")
    yield BedrockClient(client, model)
