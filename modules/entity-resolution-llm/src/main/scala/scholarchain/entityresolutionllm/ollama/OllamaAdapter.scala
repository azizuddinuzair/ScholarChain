package scholarchain.entityresolutionllm.ollama

import java.io.{IOException, InputStream}
import java.net.http.{HttpClient, HttpRequest, HttpResponse, HttpTimeoutException}
import java.net.{InetAddress, Proxy, ProxySelector, SocketAddress, URI}
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

import scala.util.control.NonFatal

import scholarchain.core.config.LlmAdjudicationConfig
import scholarchain.entityresolution.adjudication.{
  AdjudicationPort,
  AdjudicationReply,
  AdjudicationRequest,
  UnavailableReason
}

/** What one adjudication attempt observed (no model text; for the run report and the token estimate
  * check).
  *
  * @param promptEvalCount
  *   prompt tokens Ollama reported (`prompt_eval_count`), when it reported them.
  * @param evalCount
  *   generated tokens Ollama reported (`eval_count`).
  */
final case class OllamaCall(
    cacheKeyId: String,
    outcome: String,
    servedDigest: Option[String],
    httpStatus: Option[Int],
    estimatedPromptTokens: Int,
    promptEvalCount: Option[Long],
    evalCount: Option[Long],
    doneReason: Option[String]
)

/** A proxy selector that never selects a proxy. The client is built with it, so neither the
  * `http.proxyHost`/`https.proxyHost` system properties nor any environment proxy variable is used
  * (the JDK HTTP client reads no environment variable for proxies; the default selector is never
  * installed).
  */
object NoProxySelector extends ProxySelector:
  def select(uri: URI): java.util.List[Proxy] = java.util.List.of(Proxy.NO_PROXY)
  def connectFailed(uri: URI, sa: SocketAddress, e: IOException): Unit = ()

/** The Ollama adjudication adapter: the LLM network client plus the implementation of the
  * adjudication port defined in `entityResolution`.
  *
  * For every request, in this order, and refusing at the first failure:
  *   1. The request must name the configured model and pinned digest (else DIGEST_MISMATCH).
  *   1. The run budget (`maxAdjudicationsPerRun`) must not be used up (else BUDGET_EXHAUSTED; no
  *      network use). Every chat attempt counts, whatever its result.
  *   1. The configured endpoint is checked again ([[LoopbackEndpoint.check]]): the host must be
  *      literally loopback and every address it resolves to must be loopback (else
  *      ENDPOINT_REFUSED; no network use). Requests then go to the resolved literal address.
  *   1. `GET /api/tags`: the served model's digest must equal the pin (else DIGEST_MISMATCH; no
  *      chat call).
  *   1. `POST /api/chat`, non-streaming, with the rendered system and user messages, `format` set
  *      to the strict response JSON Schema, and options `num_ctx`, `num_predict`, `temperature`
  *      (0), and `seed` from the configuration.
  *
  * The client follows no redirects (a 3xx is HTTP_STATUS), uses no proxy ([[NoProxySelector]]),
  * applies `requestTimeoutMs` to every request (TIMEOUT), and reads at most [[MaxBodyBytes]] of a
  * response. Calls run one at a time (the method is synchronized). The reply is the model's raw
  * text, uninterpreted; the adapter never changes a record.
  */
final class OllamaAdapter(
    val config: LlmAdjudicationConfig,
    resolve: String => Seq[InetAddress] = LoopbackEndpoint.systemResolver
) extends AdjudicationPort:

  require(config.temperature == 0.0, "adjudication requires temperature 0")

  // Fail at construction when the endpoint is not loopback (it is checked again on every call).
  LoopbackEndpoint.check(config.endpoint, resolve) match
    case Left(why) => throw new IllegalArgumentException(s"LLM endpoint refused: $why")
    case Right(_)  => ()

  private val timeout = Duration.ofMillis(config.requestTimeoutMs.toLong)

  val httpClient: HttpClient = HttpClient
    .newBuilder()
    .followRedirects(HttpClient.Redirect.NEVER)
    .proxy(NoProxySelector)
    .version(HttpClient.Version.HTTP_1_1)
    .connectTimeout(timeout)
    .build()

  private val chatAttempts = new AtomicInteger(0)
  private val tagsRequests = new AtomicInteger(0)
  private var log = Vector.empty[OllamaCall]

  /** Chat (adjudication) requests sent so far. */
  def chatCalls: Int = chatAttempts.get

  /** `/api/tags` requests sent so far (digest checks). */
  def digestChecks: Int = tagsRequests.get

  def calls: Vector[OllamaCall] = synchronized(log)

  private def record(c: OllamaCall): Unit = log :+= c

  def adjudicate(request: AdjudicationRequest): AdjudicationReply = synchronized {
    val est = request.prompt.estimatedTokens
    def refuse(
        reason: UnavailableReason,
        digest: Option[String] = None,
        status: Option[Int] = None
    ) =
      record(
        OllamaCall(request.cacheKey.id, reason.toString, digest, status, est, None, None, None)
      )
      AdjudicationReply.Unavailable(reason)
    if request.model != config.model || request.modelDigest != config.modelDigest then
      refuse(UnavailableReason.DIGEST_MISMATCH)
    else if chatAttempts.get >= config.maxAdjudicationsPerRun then
      refuse(UnavailableReason.BUDGET_EXHAUSTED)
    else
      LoopbackEndpoint.check(config.endpoint, resolve) match
        case Left(_)         => refuse(UnavailableReason.ENDPOINT_REFUSED)
        case Right(endpoint) =>
          servedDigest(endpoint) match
            case Left(reason) => refuse(reason)
            case Right(None)  => refuse(UnavailableReason.DIGEST_MISMATCH)
            case Right(Some(d)) if d != config.modelDigest =>
              refuse(UnavailableReason.DIGEST_MISMATCH, Some(d))
            case Right(Some(d)) => chat(endpoint, request, d)
  }

  /** The digest the server reports for the configured model, or None when it does not serve it. */
  private def servedDigest(
      endpoint: LoopbackEndpoint
  ): Either[UnavailableReason, Option[String]] =
    tagsRequests.incrementAndGet()
    val req = HttpRequest.newBuilder(endpoint.uri("/api/tags")).timeout(timeout).GET().build()
    send(req).flatMap { (status, body) =>
      if status != 200 then Left(UnavailableReason.HTTP_STATUS)
      else
        try
          val models = ujson.read(body)("models").arr
          Right(
            models
              .find(m =>
                m.obj.get("name").exists(_.str == config.model) ||
                  m.obj.get("model").exists(_.str == config.model)
              )
              .flatMap(_.obj.get("digest").map(_.str))
          )
        catch case NonFatal(_) => Left(UnavailableReason.TRANSPORT_ERROR)
    }

  /** The JSON body of the chat request (visible for tests). */
  def chatBody(request: AdjudicationRequest): String =
    ujson
      .Obj(
        "model" -> config.model,
        "messages" -> ujson.Arr(
          ujson.Obj("role" -> "system", "content" -> request.prompt.system),
          ujson.Obj("role" -> "user", "content" -> request.prompt.user)
        ),
        "stream" -> false,
        "format" -> ujson.read(request.responseSchema),
        "options" -> ujson.Obj(
          "num_ctx" -> config.numCtx,
          "num_predict" -> config.numPredict,
          "temperature" -> config.temperature,
          "seed" -> config.seed
        )
      )
      .render()

  private def chat(
      endpoint: LoopbackEndpoint,
      request: AdjudicationRequest,
      digest: String
  ): AdjudicationReply =
    chatAttempts.incrementAndGet()
    val est = request.prompt.estimatedTokens
    val req = HttpRequest
      .newBuilder(endpoint.uri("/api/chat"))
      .timeout(timeout)
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(chatBody(request), StandardCharsets.UTF_8))
      .build()
    def fail(reason: UnavailableReason, status: Option[Int]) =
      record(
        OllamaCall(
          request.cacheKey.id,
          reason.toString,
          Some(digest),
          status,
          est,
          None,
          None,
          None
        )
      )
      AdjudicationReply.Unavailable(reason)
    send(req) match
      case Left(reason)                        => fail(reason, None)
      case Right((status, _)) if status != 200 => fail(UnavailableReason.HTTP_STATUS, Some(status))
      case Right((status, body))               =>
        try
          val js = ujson.read(body)
          val content = js("message")("content").str
          def long(k: String) = js.obj.get(k).flatMap(v => v.numOpt).map(_.toLong)
          record(
            OllamaCall(
              request.cacheKey.id,
              "RESPONDED",
              Some(digest),
              Some(status),
              est,
              long("prompt_eval_count"),
              long("eval_count"),
              js.obj.get("done_reason").flatMap(_.strOpt)
            )
          )
          AdjudicationReply.Responded(content, digest)
        catch case NonFatal(_) => fail(UnavailableReason.TRANSPORT_ERROR, Some(status))

  private def send(req: HttpRequest): Either[UnavailableReason, (Int, String)] =
    try
      val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream())
      val body = readBounded(resp.body())
      body.map(b => (resp.statusCode, b)).toRight(UnavailableReason.TRANSPORT_ERROR)
    catch
      case _: HttpTimeoutException => Left(UnavailableReason.TIMEOUT)
      case _: IOException          => Left(UnavailableReason.TRANSPORT_ERROR)
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        Left(UnavailableReason.TRANSPORT_ERROR)

  private def readBounded(in: InputStream): Option[String] =
    try
      val bytes = in.readNBytes(OllamaAdapter.MaxBodyBytes + 1)
      if bytes.length > OllamaAdapter.MaxBodyBytes then None
      else Some(new String(bytes, StandardCharsets.UTF_8))
    finally in.close()

object OllamaAdapter:
  /** Largest response body read (1 MiB); a longer body is a TRANSPORT_ERROR. */
  val MaxBodyBytes: Int = 1 << 20
