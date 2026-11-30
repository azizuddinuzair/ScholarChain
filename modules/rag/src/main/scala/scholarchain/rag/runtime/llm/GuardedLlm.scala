package scholarchain.rag.runtime.llm

import java.time.Instant

import scholarchain.core.config.{LlmConfig, LlmPrices, LlmProvider, LlmRunCaps, ScholarChainConfig}
import scholarchain.core.runtime.{LlmCallStatus, LlmFailureDetail, LlmFailureKind, LlmOperation}

/** Limits every LLM call obeys (from `llm` in config-v7; a run may only lower the caps).
  *
  * @param charsPerToken
  *   conservative characters-per-token divisor used to bound a prompt before it is sent
  *   (`embedding.estimate.conservativeCharsPerToken`, the repository's conservative estimator);
  *   provider usage tokens replace the estimate after the response.
  */
final case class LlmGuardSettings(
    prices: LlmPrices,
    caps: LlmRunCaps,
    maxInputTokensPerCall: Int,
    maxCallsPerQuery: Int,
    requestsPerMinute: Int,
    maxOutputTokensLimit: Int,
    charsPerToken: Int
):
  require(requestsPerMinute >= 1, "requestsPerMinute must be >= 1")
  require(charsPerToken >= 1, "charsPerToken must be >= 1")

  /** Minimum spacing of two requests, in milliseconds (`ceil(60000 / requestsPerMinute)`). */
  def minIntervalMs: Long = (60000L + requestsPerMinute - 1) / requestsPerMinute

  /** Conservative input-token estimate of a request. */
  def estimateInputTokens(request: LlmRequest): Long =
    val c = request.promptChars
    if c <= 0 then 0L else (c - 1L) / charsPerToken + 1L

object LlmGuardSettings:
  /** Settings from configuration. `capDollars` and `capCalls` may only lower the configured caps; a
    * higher value is refused.
    */
  def from(
      config: ScholarChainConfig,
      capDollars: Option[Double] = None,
      capCalls: Option[Int] = None
  ): Either[String, LlmGuardSettings] =
    val l: LlmConfig = config.llm
    val dollars = capDollars.getOrElse(l.runCaps.maxDollars)
    val calls = capCalls.getOrElse(l.runCaps.maxCalls)
    if dollars.isNaN || dollars <= 0.0 || dollars > l.runCaps.maxDollars then
      Left(s"the dollar cap must be in (0, ${l.runCaps.maxDollars}] (llm.runCaps.maxDollars)")
    else if calls < 1 || calls > l.runCaps.maxCalls then
      Left(s"the call cap must be in [1, ${l.runCaps.maxCalls}] (llm.runCaps.maxCalls)")
    else
      Right(
        LlmGuardSettings(
          l.prices,
          LlmRunCaps(dollars, calls),
          l.maxInputTokensPerCall,
          l.maxCallsPerQuery,
          l.requestsPerMinute,
          math.max(l.maxOutputTokens.planner, l.maxOutputTokens.synthesis),
          config.embedding.estimate.conservativeCharsPerToken
        )
      )

/** The only way runtime stages call an LLM. Around one [[LlmClient]] it applies, in order:
  *
  *   1. Bounds: output tokens in [1, the configured stage maximum], temperature in [0, 1], and the
  *      conservative prompt estimate at most `maxInputTokensPerCall` (refused without a call).
  *   1. Run caps, BEFORE the call: a call is refused (ledger line REFUSED_BY_CAP, nothing sent)
  *      when the run is stopped, when the next call would exceed the call cap, when the query has
  *      used `maxCallsPerQuery`, or when the worst-case cost of the call (`maxInputTokensPerCall`
  *      input plus the request's output limit at the configured prices) could pass the dollar cap.
  *   1. The throttle: at most `requestsPerMinute` requests (minimum spacing between sends).
  *   1. The call, then one ledger line from the provider usage tokens and the configured prices:
  *      SUCCEEDED, MALFORMED_OUTPUT (the caller's parser rejected the text), TRANSIENT_FAILURE, or
  *      PERMANENT_FAILURE. A failure line always carries its redacted [[LlmFailureDetail]] (the
  *      adapter's, or a CLIENT_EXCEPTION detail from the reason), and the returned failure carries
  *      the same detail. Repair 05 (llm-spend-ledger-v3): a SUCCEEDED or MALFORMED_OUTPUT line
  *      carries the provider's stop reason ([[HttpSafety.stopReason]]), and a MALFORMED_OUTPUT line
  *      carries the parser's reason redacted by [[HttpSafety.rejectionReason]] (no ID, hash,
  *      request text, or reply text); the returned [[LlmFailure.Malformed]] carries the stop
  *      reason, so a stage can tell a reply cut off at `max_tokens` from other invalid output.
  *   1. Run caps, AFTER the response: if the ledger passes a cap the run stops, every later call is
  *      refused, and this call's result is withheld (RefusedByCap).
  *   1. Ledger write failure (Phase 14 audit fix): when a line cannot be written to disk, the
  *      ledger still accounts it in memory, the run stops the same way (every later call is refused
  *      before it is sent, so no further spend goes unrecorded), and a successful result is
  *      withheld (RefusedByCap naming the exception class). A provider failure keeps its own
  *      failure, so the audit's `llmFailures` names it from the in-memory line. Before this fix the
  *      guard returned a Permanent failure with no recorded request, which made the audit invalid
  *      (AUDIT_RECORD_INVALID, window 2).
  *
  * No retry happens here (malformed-output retries belong to the calling stage). Failure reasons
  * never contain a key or a response text.
  */
final class GuardedLlm(
    val client: LlmClient,
    val settings: LlmGuardSettings,
    val ledger: LlmSpendLedger,
    now: () => Instant,
    monotonicMs: () => Long,
    sleep: Long => Unit
):
  private var stopped: Option[String] = None
  private var lastSendMs: Option[Long] = None

  def provider: LlmProvider = client.provider
  def model: String = client.model

  /** Why the run is stopped, once a cap was reached. */
  def stoppedReason: Option[String] = synchronized(stopped)

  /** Stops the run because the spend of a call could not be recorded on disk, and returns the
    * refusal that withholds the call's result. The reason names the exception class only.
    */
  private def stopForLedger(why: String): LlmFailure.RefusedByCap =
    val reason = s"the LLM spend ledger could not be written ($why), so LLM calls are stopped"
    if stopped.isEmpty then stopped = Some(reason)
    LlmFailure.RefusedByCap(stopped.getOrElse(reason))

  /** Appends one ledger line. Phase 14 audit fix: a ledger that cannot record a call never turns it
    * into a provider failure with no recorded request.
    *   - Durable: the line is on disk.
    *   - NotPersisted: the line is accounted in memory (the caps and the audit see it), the run is
    *     stopped (every later call is refused before it is sent), and `stop` is the refusal that
    *     withholds a successful result.
    *   - Invalid: the line could not be built; the run is stopped the same way.
    */
  private def record(
      operation: LlmOperation,
      request: LlmRequest,
      in: Long,
      out: Long,
      status: LlmCallStatus,
      failure: Option[LlmFailureDetail] = None,
      stopReason: Option[String] = None,
      rejectionReason: Option[String] = None
  ): Recorded =
    ledger.append(
      now(),
      provider,
      model,
      operation,
      request.stage,
      request.queryId,
      in,
      out,
      status,
      failure,
      stopReason,
      rejectionReason
    ) match
      case Right(_)                                              => Recorded.Durable
      case Left(LlmSpendLedger.AppendError.NotPersisted(_, cls)) =>
        Recorded.NotPersisted(stopForLedger(cls))
      case Left(LlmSpendLedger.AppendError.Invalid(_)) =>
        Recorded.Invalid(stopForLedger("invalid ledger line"))

  /** The ledger status and stored detail of a provider failure, and the failure returned to the
    * stage (carrying the same detail). An adapter failure without a detail gets a CLIENT_EXCEPTION
    * detail whose message is the redacted reason.
    */
  private def failureOf(
      f: LlmFailure,
      request: LlmRequest
  ): (LlmCallStatus, LlmFailureDetail, LlmFailure) =
    def fallback(reason: String): LlmFailureDetail =
      LlmFailureDetail(
        LlmFailureKind.CLIENT_EXCEPTION,
        None,
        None,
        HttpSafety.failureMessage(
          reason,
          None,
          Nil,
          request.system +: request.messages.map(_.content)
        )
      )
    f match
      case LlmFailure.Transient(r, d) =>
        val s = HttpSafety.storable(d.getOrElse(fallback(r)))
        (LlmCallStatus.TRANSIENT_FAILURE, s, LlmFailure.Transient(r, Some(s)))
      case LlmFailure.Permanent(r, d) =>
        val s = HttpSafety.storable(d.getOrElse(fallback(r)))
        (LlmCallStatus.PERMANENT_FAILURE, s, LlmFailure.Permanent(r, Some(s)))
      case other =>
        (LlmCallStatus.PERMANENT_FAILURE, HttpSafety.storable(fallback(other.message)), other)

  private def bounds(request: LlmRequest): Option[String] =
    val est = settings.estimateInputTokens(request)
    if request.maxOutputTokens < 1 || request.maxOutputTokens > settings.maxOutputTokensLimit then
      Some(s"maxOutputTokens must be in [1, ${settings.maxOutputTokensLimit}]")
    else if request.temperature.exists(t => t.isNaN || t < 0.0 || t > 1.0)
    then Some("temperature must be in [0, 1]")
    else if est > settings.maxInputTokensPerCall then
      Some(
        s"the prompt estimate ($est tokens) exceeds llm.maxInputTokensPerCall " +
          s"(${settings.maxInputTokensPerCall})"
      )
    else None

  private def capBefore(request: LlmRequest): Option[String] =
    val worst = settings.prices.dollars(settings.maxInputTokensPerCall, request.maxOutputTokens)
    stopped
      .map(r => s"the run is stopped ($r)")
      .orElse(
        Option.when(ledger.cumulativeCalls + 1 > settings.caps.maxCalls)(
          s"the call cap (${settings.caps.maxCalls}) is reached"
        )
      )
      .orElse(
        request.queryId
          .filter(q => ledger.callsFor(q) + 1 > settings.maxCallsPerQuery)
          .map(_ => s"the query has used llm.maxCallsPerQuery (${settings.maxCallsPerQuery}) calls")
      )
      .orElse(
        Option.when(ledger.cumulativeCostUsd + worst > settings.caps.maxDollars)(
          s"the worst-case cost of the next call could pass the dollar cap " +
            s"(${settings.caps.maxDollars})"
        )
      )

  private def throttle(): Unit =
    val t = monotonicMs()
    lastSendMs.foreach { last =>
      val wait = last + settings.minIntervalMs - t
      if wait > 0 then sleep(wait)
    }
    lastSendMs = Some(math.max(t, lastSendMs.map(_ + settings.minIntervalMs).getOrElse(t)))

  private def capAfter(): Option[String] =
    if ledger.cumulativeCostUsd > settings.caps.maxDollars then
      Some(s"the ledger passed the dollar cap (${settings.caps.maxDollars})")
    else if ledger.cumulativeCalls > settings.caps.maxCalls then
      Some(s"the ledger passed the call cap (${settings.caps.maxCalls})")
    else None

  /** One guarded MESSAGES call. `parse` validates the response text against the stage's schema;
    * Left from it records MALFORMED_OUTPUT and returns [[LlmFailure.Malformed]].
    */
  def call[A](request: LlmRequest)(parse: String => Either[String, A]): Either[LlmFailure, A] =
    synchronized {
      bounds(request) match
        case Some(why) => Left(LlmFailure.RefusedByBounds(why))
        case None      =>
          capBefore(request) match
            case Some(why) =>
              record(LlmOperation.MESSAGES, request, 0L, 0L, LlmCallStatus.REFUSED_BY_CAP) match
                case Recorded.Invalid(stop) => Left(stop)
                case _                      => Left(LlmFailure.RefusedByCap(why))
            case None =>
              throttle()
              val result = client.send(request) match
                case Left(f) =>
                  val (status, detail, returned) = failureOf(f, request)
                  // An accounted (durable or in-memory) failure line keeps the provider failure,
                  // so the audit's llmFailures names it; an invalid line refuses instead.
                  record(LlmOperation.MESSAGES, request, 0L, 0L, status, Some(detail)) match
                    case Recorded.Invalid(stop) => Left(stop)
                    case _                      => Left(returned)
                case Right(resp) =>
                  // Repair 05: the provider's stop reason goes on every line of a sent request
                  // that got a response, and the redacted parser reason on a MALFORMED_OUTPUT line.
                  val stop = HttpSafety.stopReason(resp.stopReason)
                  parse(resp.text) match
                    case Left(why) =>
                      val stored = HttpSafety.rejectionReason(
                        why,
                        (request.system +: request.messages.map(_.content)) :+ resp.text
                      )
                      record(
                        LlmOperation.MESSAGES,
                        request,
                        resp.inputTokens,
                        resp.outputTokens,
                        LlmCallStatus.MALFORMED_OUTPUT,
                        None,
                        stop,
                        Some(stored)
                      ) match
                        case Recorded.Invalid(refusal) => Left(refusal)
                        case _                         => Left(LlmFailure.Malformed(why, stop))
                    case Right(a) =>
                      // A reply whose spend is not on disk is withheld (the run stops).
                      record(
                        LlmOperation.MESSAGES,
                        request,
                        resp.inputTokens,
                        resp.outputTokens,
                        LlmCallStatus.SUCCEEDED,
                        None,
                        stop
                      ) match
                        case Recorded.Durable               => Right(a)
                        case Recorded.NotPersisted(refusal) => Left(refusal)
                        case Recorded.Invalid(refusal)      => Left(refusal)
              capAfter() match
                case Some(why) =>
                  stopped = Some(why)
                  Left(LlmFailure.RefusedByCap(why))
                case None => result
    }

  /** The provider's free token count of a request, recorded as a COUNT_TOKENS line at $0. */
  def countTokens(request: LlmRequest): Either[LlmFailure, Long] = synchronized {
    stopped match
      case Some(why) => Left(LlmFailure.RefusedByCap(s"the run is stopped ($why)"))
      case None      =>
        throttle()
        client.countTokens(request) match
          case Left(f)  => Left(f)
          case Right(n) =>
            record(LlmOperation.COUNT_TOKENS, request, n, 0L, LlmCallStatus.SUCCEEDED) match
              case Recorded.Durable               => Right(n)
              case Recorded.NotPersisted(refusal) => Left(refusal)
              case Recorded.Invalid(refusal)      => Left(refusal)
  }

/** The outcome of one ledger append inside the guard (see `GuardedLlm.record`). */
private enum Recorded:
  case Durable
  case NotPersisted(stop: LlmFailure.RefusedByCap)
  case Invalid(stop: LlmFailure.RefusedByCap)

object GuardedLlm:
  /** A guard over the system clock and `Thread.sleep`. */
  def system(client: LlmClient, settings: LlmGuardSettings, ledger: LlmSpendLedger): GuardedLlm =
    GuardedLlm(
      client,
      settings,
      ledger,
      () => Instant.now(),
      () => System.nanoTime() / 1000000L,
      ms => Thread.sleep(ms)
    )

/** Provider selection by `switches.llmProvider` (anthropic or bedrock). The scripted fake is never
  * selected by configuration.
  */
object LlmProviders:
  def create(config: ScholarChainConfig, env: Map[String, String]): Either[String, LlmClient] =
    config.switches.llmProvider match
      case LlmProvider.ANTHROPIC => AnthropicClient.create(config, env)
      case LlmProvider.BEDROCK   => BedrockClient.create(config, env)
      case LlmProvider.FAKE      =>
        Left("switches.llmProvider cannot select the scripted fake provider")
