package scholarchain.rag.runtime.llm

import scala.collection.mutable

import scholarchain.core.config.LlmProvider

/** The scripted fake provider (provider FAKE; never selected by configuration). Each call to
  * [[send]] consumes the next scripted reply, in order; a missing reply is a Permanent failure. It
  * records every request it received so tests can inspect prompts. No network.
  *
  * @param replies
  *   either a failure or the response text, with the usage tokens the fake reports.
  */
final class ScriptedLlmClient(
    replies: Vector[Either[LlmFailure, String]],
    val model: String = "scripted-fake-v1",
    inputTokens: Long = 1000L,
    outputTokens: Long = 200L
) extends LlmClient:
  val provider: LlmProvider = LlmProvider.FAKE

  private val queue = mutable.Queue.from(replies)
  private val seen = mutable.ArrayBuffer.empty[LlmRequest]

  def requests: Vector[LlmRequest] = synchronized(seen.toVector)
  def remaining: Int = synchronized(queue.size)

  def send(request: LlmRequest): Either[LlmFailure, LlmResponse] = synchronized {
    seen += request
    if queue.isEmpty then Left(LlmFailure.Permanent("the script has no reply left"))
    else
      queue.dequeue().map(t => LlmResponse(t, inputTokens, outputTokens, model, Some("end_turn")))
  }

  def countTokens(request: LlmRequest): Either[LlmFailure, Long] =
    Right(math.max(1L, request.promptChars / 4L))
