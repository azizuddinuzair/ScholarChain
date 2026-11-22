package scholarchain.rag.runtime.llm

import java.io.IOException
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, HttpTimeoutException}
import java.nio.charset.StandardCharsets
import java.time.Duration

import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.config.{LlmProvider, PaidCall, PaidRunCheck, ScholarChainConfig}
import scholarchain.core.runtime.{LlmFailureDetail, LlmFailureKind}

/** The Anthropic Messages API adapter over the JDK HttpClient and uPickle.
  *
  *   - The key is read once, from the environment variable whose NAME is `llm.apiKeyEnvVar` (it
  *     must start with `SCHOLARCHAIN_`; a plain `ANTHROPIC_API_KEY` is never read, and its presence
  *     makes [[create]] refuse). The key is sent only in the `x-api-key` header to the configured
  *     endpoint and never appears in a failure reason, `toString`, or log line.
  *   - Every request names the model, `max_tokens`, the system text, and the messages explicitly,
  *     with the `anthropic-version` header. `temperature` is sent only when the request carries one
  *     (`llm.temperatureOption` is set); otherwise the body has no `temperature` field.
  *   - HTTP 200 must carry text content and `usage.input_tokens` / `usage.output_tokens`, and name
  *     the configured model; anything else is Permanent. 429, 5xx (including 529), timeouts, and
  *     connection failures are Transient; every other status, including redirects (never followed),
  *     is Permanent. Every Transient or Permanent failure carries an [[LlmFailureDetail]]: the HTTP
  *     status, Anthropic's `error.type`, and the provider message redacted by
  *     [[HttpSafety.failureMessage]] (no key, header value, or copied request text).
  *   - No proxy is ever used. One request per call; no retries here.
  */
final class AnthropicClient private (
    val model: String,
    messagesEndpoint: URI,
    countTokensEndpoint: URI,
    anthropicVersion: String,
    timeoutMs: Long,
    apiKey: String,
    client: HttpClient
) extends LlmClient:
  val provider: LlmProvider = LlmProvider.ANTHROPIC

  override def toString: String =
    s"AnthropicClient(model=$model, host=${messagesEndpoint.getHost})"

  private def messagesJson(request: LlmRequest): ujson.Arr =
    ujson.Arr.from(
      request.messages.map(m =>
        ujson.Obj(
          "role" -> (if m.role == LlmRole.USER then "user" else "assistant"),
          "content" -> m.content
        )
      )
    )

  private[llm] def messagesBody(request: LlmRequest): String =
    val body = ujson.Obj(
      "model" -> model,
      "max_tokens" -> request.maxOutputTokens
    )
    request.temperature.foreach(t => body("temperature") = t)
    body("system") = request.system
    body("messages") = messagesJson(request)
    ujson.write(body)

  private[llm] def countTokensBody(request: LlmRequest): String =
    ujson.write(
      ujson.Obj(
        "model" -> model,
        "system" -> request.system,
        "messages" -> messagesJson(request)
      )
    )

  /** Values of the non-key headers sent (removed from a stored provider message). */
  private def headerValues: Seq[String] = Seq("application/json", anthropicVersion)

  /** The request texts a stored provider message must not repeat: the body and the raw texts. */
  private def requestTexts(request: LlmRequest, body: String): Seq[String] =
    body +: request.system +: request.messages.map(_.content)

  /** A redacted failure detail ([[HttpSafety.failureMessage]], [[HttpSafety.storable]]). */
  private def detail(
      kind: LlmFailureKind,
      status: Option[Int],
      errorType: Option[String],
      rawMessage: Option[String],
      sources: Seq[String]
  ): LlmFailureDetail =
    HttpSafety.storable(
      LlmFailureDetail(
        kind,
        status,
        errorType.flatMap(HttpSafety.errorType),
        rawMessage.flatMap(HttpSafety.failureMessage(_, Some(apiKey), headerValues, sources))
      )
    )

  /** The failure reason of a detail: status, error type, and the redacted message only. */
  private def reasonOf(d: LlmFailureDetail, fallback: String): String =
    val head = Vector(d.httpStatus.map(s => s"HTTP $s"), d.providerErrorType).flatten.mkString(" ")
    val base = if head.isEmpty then fallback else head
    base + d.message.filterNot(_ == base).map(m => s": $m").getOrElse("")

  private def post(
      uri: URI,
      body: String,
      sources: Seq[String]
  ): Either[LlmFailure, (Int, String)] =
    def noResponse(
        kind: LlmFailureKind,
        why: String,
        transient: Boolean
    ): Left[LlmFailure, Nothing] =
      val d = detail(kind, None, None, Some(why), sources)
      Left(
        if transient then LlmFailure.Transient(why, Some(d)) else LlmFailure.Permanent(why, Some(d))
      )
    val request = HttpRequest
      .newBuilder(uri)
      .timeout(Duration.ofMillis(timeoutMs))
      .header("content-type", "application/json")
      .header("accept", "application/json")
      .header("anthropic-version", anthropicVersion)
      .header("x-api-key", apiKey)
      .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
      .build()
    try
      val resp = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
      val text =
        try HttpSafety.readBounded(resp.body())
        finally resp.body().close()
      text match
        case None =>
          val why = "the response body exceeds the size limit"
          val status = Option(resp.statusCode()).filter(s => s >= 100 && s <= 599)
          val d = detail(LlmFailureKind.OVERSIZED_RESPONSE, status, None, Some(why), sources)
          Left(LlmFailure.Permanent(why, Some(d)))
        case Some(b) => Right((resp.statusCode(), b))
    catch
      case _: HttpTimeoutException =>
        noResponse(LlmFailureKind.TIMEOUT, "the request timed out", transient = true)
      case e: IOException =>
        noResponse(
          LlmFailureKind.CONNECTION_FAILED,
          s"connection failed (${e.getClass.getSimpleName})",
          transient = true
        )
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        noResponse(LlmFailureKind.INTERRUPTED, "interrupted", transient = false)
      case NonFatal(e) =>
        noResponse(
          LlmFailureKind.CLIENT_EXCEPTION,
          s"request failed (${e.getClass.getSimpleName})",
          transient = false
        )

  /** A response that is not HTTP 200. A non-2xx status is HTTP_ERROR_STATUS with Anthropic's
    * `error.type` and redacted `error.message`; any other 2xx is MALFORMED_RESPONSE.
    */
  private def statusFailure(status: Int, body: String, sources: Seq[String]): LlmFailure =
    val json = Try(ujson.read(body)).toOption
    val errType = json.flatMap(j => Try(j("error")("type").str).toOption)
    val errMsg = json.flatMap(j => Try(j("error")("message").str).toOption)
    if status >= 200 && status <= 299 then
      val why = s"unexpected success status $status"
      val d = detail(LlmFailureKind.MALFORMED_RESPONSE, Some(status), errType, Some(why), sources)
      LlmFailure.Permanent(s"malformed response: $why", Some(d))
    else
      val d = detail(LlmFailureKind.HTTP_ERROR_STATUS, Some(status), errType, errMsg, sources)
      val reason = reasonOf(d, s"HTTP $status")
      if status == 429 || (status >= 500 && status <= 599) then
        LlmFailure.Transient(reason, Some(d))
      else LlmFailure.Permanent(reason, Some(d))

  private def wholeNumber(v: ujson.Value): Option[Long] = v match
    case ujson.Num(n) if n >= 0 && n == math.floor(n) && n < 9.0e15 => Some(n.toLong)
    case _                                                          => None

  def send(request: LlmRequest): Either[LlmFailure, LlmResponse] =
    val out = messagesBody(request)
    val sources = requestTexts(request, out)
    post(messagesEndpoint, out, sources).flatMap { (status, body) =>
      if status != 200 then Left(statusFailure(status, body, sources))
      else parseMessage(body)
    }

  /** A 2xx response whose envelope fails the checks is MALFORMED_RESPONSE (HTTP 200). */
  private def malformed(why: String): LlmFailure =
    val d = detail(LlmFailureKind.MALFORMED_RESPONSE, Some(200), None, Some(why), Seq.empty)
    LlmFailure.Permanent(s"malformed response: $why", Some(d))

  private[llm] def parseMessage(body: String): Either[LlmFailure, LlmResponse] =
    def bad(why: String) = Left(malformed(why))
    Try(ujson.read(body)).toOption match
      case Some(o: ujson.Obj) =>
        val usage = o.value.get("usage").collect { case u: ujson.Obj => u }
        val in = usage.flatMap(_.value.get("input_tokens")).flatMap(wholeNumber)
        val out = usage.flatMap(_.value.get("output_tokens")).flatMap(wholeNumber)
        val respModel = o.value.get("model").collect { case ujson.Str(m) => m }
        val blocks = o.value.get("content").collect { case ujson.Arr(xs) => xs.toVector }
        val texts = blocks.map(_.collect {
          case b: ujson.Obj if b.value.get("type").contains(ujson.Str("text")) =>
            b.value.get("text").collect { case ujson.Str(t) => t }
        })
        val stop = o.value.get("stop_reason").collect { case ujson.Str(s) => s }
        (in, out, respModel, texts) match
          case (None, _, _, _) | (_, None, _, _)     => bad("no usage tokens")
          case (_, _, Some(m), _) if m != model      => bad("the response names another model")
          case (_, _, None, _)                       => bad("no model")
          case (_, _, _, None)                       => bad("no content array")
          case (Some(i), Some(u), Some(m), Some(ts)) =>
            if ts.exists(_.isEmpty) then bad("a text block has no text")
            else Right(LlmResponse(ts.flatten.mkString, i, u, m, stop))
      case _ => bad("not a JSON object")

  def countTokens(request: LlmRequest): Either[LlmFailure, Long] =
    val out = countTokensBody(request)
    val sources = requestTexts(request, out)
    post(countTokensEndpoint, out, sources).flatMap { (status, body) =>
      if status != 200 then Left(statusFailure(status, body, sources))
      else
        Try(ujson.read(body)).toOption
          .flatMap(j => Try(j("input_tokens")).toOption)
          .flatMap(wholeNumber)
          .toRight(malformed("no input_tokens"))
    }

object AnthropicClient:
  /** Builds the adapter, or explains (without any key value) why it refuses to start: the paid-run
    * check (no placeholder, real model ID, key variable present, no plain `ANTHROPIC_API_KEY`),
    * both endpoints, and the key form.
    */
  def create(
      config: ScholarChainConfig,
      env: Map[String, String]
  ): Either[String, AnthropicClient] =
    for
      _ <- PaidRunCheck
        .check(config, env, PaidCall.ANTHROPIC_MESSAGES)
        .left
        .map(es => es.map(_.message).mkString("; "))
      model <- config.llm.model.toRight("llm.model is not set")
      messages <- HttpSafety.endpointOf("messages", config.llm.messagesEndpoint)
      count <- HttpSafety.endpointOf("count_tokens", config.llm.countTokensEndpoint)
      key <- HttpSafety.readKey(config.llm.apiKeyEnvVar, env.get)
    yield
      val client = HttpClient
        .newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .proxy(NoProxySelector)
        .connectTimeout(Duration.ofMillis(config.llm.requestTimeoutMs))
        .build()
      AnthropicClient(
        model,
        messages,
        count,
        config.llm.anthropicVersion,
        config.llm.requestTimeoutMs,
        key,
        client
      )
