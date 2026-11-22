package scholarchain.rag.runtime.llm

import scholarchain.core.config.LlmProvider
import scholarchain.core.runtime.LlmFailureDetail

/** Role of one message sent to a runtime LLM. */
enum LlmRole:
  case USER, ASSISTANT

/** One message of an LLM request. Retrieved text and user questions only ever appear inside a USER
  * message, wrapped as delimited data by the stage that builds the request; the system text holds
  * instructions only.
  */
final case class LlmMessage(role: LlmRole, content: String)

/** One LLM request (provider-neutral).
  *
  * @param stage
  *   stage name recorded in the spend ledger (for example `planner`).
  * @param queryId
  *   the query the call serves (per-query call limit, ledger).
  * @param system
  *   instructions only (versioned prompt text plus deterministic configuration such as window IDs).
  * @param temperature
  *   `llm.temperatureOption`: None sends no temperature parameter at all (some models, such as
  *   `claude-haiku-5-5`, reject it); Some(t) sends t.
  */
final case class LlmRequest(
    stage: String,
    queryId: Option[String],
    system: String,
    messages: Vector[LlmMessage],
    maxOutputTokens: Int,
    temperature: Option[Double]
):
  /** Characters of the whole prompt (system plus messages), for the input-size bound. */
  def promptChars: Long = system.length.toLong + messages.map(_.content.length.toLong).sum

/** A provider response: the concatenated text output and the provider-reported usage tokens. */
final case class LlmResponse(
    text: String,
    inputTokens: Long,
    outputTokens: Long,
    model: String,
    stopReason: Option[String]
)

/** Why an LLM call produced no usable result. Reasons never contain a key, a header, a prompt, or a
  * response text; provider details are redacted and truncated by the adapters.
  *
  * A Transient or Permanent failure may carry its [[LlmFailureDetail]] (HTTP status, provider error
  * type, redacted provider message), which [[GuardedLlm]] writes to the spend ledger line; when an
  * adapter supplies none, the guard records a CLIENT_EXCEPTION detail built from the reason.
  */
enum LlmFailure:
  /** Rate limit, overload, server error, timeout, or connection failure. */
  case Transient(reason: String, detail: Option[LlmFailureDetail] = None)

  /** Any other provider or request failure (including redirects, which are never followed). */
  case Permanent(reason: String, detail: Option[LlmFailureDetail] = None)

  /** No request was sent: the next call could pass a run cap or the per-query call limit. */
  case RefusedByCap(reason: String)

  /** No request was sent: the request is outside its bounds (prompt too large, bad settings). */
  case RefusedByBounds(reason: String)

  /** The provider answered (usage was charged) but the output failed its schema. `stopReason` is
    * the provider's stop reason of that reply as recorded on its ledger line (repair 05: a reply
    * cut off at its output limit has `max_tokens`), so a stage can tell truncation from other
    * invalid output.
    */
  case Malformed(reason: String, stopReason: Option[String] = None)

  /** True when this is a malformed reply that stopped at its output token limit (`max_tokens`). */
  def truncated: Boolean = this match
    case Malformed(_, s) => s.contains(scholarchain.core.runtime.LlmCallOutcome.MaxTokens)
    case _               => false

  def message: String = this match
    case Transient(r, _)    => s"transient LLM failure: $r"
    case Permanent(r, _)    => s"permanent LLM failure: $r"
    case RefusedByCap(r)    => s"LLM call refused by a cap: $r"
    case RefusedByBounds(r) => s"LLM call refused by its bounds: $r"
    case Malformed(r, _)    => s"malformed LLM output: $r"

/** Port: one provider transport. One request per call and no retries here; caps, throttle, and the
  * spend ledger are applied by [[GuardedLlm]], which every runtime stage calls instead.
  */
trait LlmClient:
  def provider: LlmProvider

  /** The model identifier sent with every request (recorded in the ledger and in answers). */
  def model: String

  def send(request: LlmRequest): Either[LlmFailure, LlmResponse]

  /** Input tokens the request would use (the provider's free token-counting endpoint). */
  def countTokens(request: LlmRequest): Either[LlmFailure, Long]
