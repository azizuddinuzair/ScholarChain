package scholarchain.rag.embedding

import java.io.{IOException, InputStream}
import java.net.{InetAddress, Proxy, ProxySelector, SocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse, HttpTimeoutException}
import java.nio.charset.StandardCharsets
import java.time.Duration

import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.config.{EmbeddingConfig, EmbeddingProvider}
import scholarchain.core.embedding.*

/** A proxy selector that never selects a proxy, so neither proxy system properties nor environment
  * proxy variables route the key anywhere but the configured endpoint.
  */
private object NoProxySelector extends ProxySelector:
  def select(uri: URI): java.util.List[Proxy] = java.util.List.of(Proxy.NO_PROXY)
  def connectFailed(uri: URI, sa: SocketAddress, ioe: IOException): Unit = ()

/** The Voyage AI embedding adapter (core [[Embedder]] port) over the JDK HttpClient and uPickle.
  *
  *   - The API key is read once, from the environment variable whose NAME the configuration holds
  *     (`embedding.apiKeyEnvVar`); the adapter refuses to start when it is absent or malformed. The
  *     key is sent only in the Authorization header of requests to the configured endpoint, and
  *     never appears in a failure reason, exception message, log line, or `toString`.
  *   - Every request names model, input_type, output_dimension, and output_dtype explicitly.
  *   - The response must carry exactly one vector per input (by `index`), each of the configured
  *     dimension and finite, plus `usage.total_tokens`; anything else is a Permanent failure.
  *   - HTTP 429, 5xx, timeouts, and connection failures are Transient (429 and 503 carry the
  *     Retry-After hint when sent); every other status, including redirects (never followed), is
  *     Permanent.
  *   - One request per call; no retries here (the batch runner retries).
  */
final class VoyageEmbedder private (
    config: EmbeddingConfig,
    endpoint: URI,
    apiKey: String,
    client: HttpClient
) extends Embedder:
  import VoyageEmbedder.*

  val embeddingModelVersion: String = config.embeddingModelVersion
  val dimension: Int = config.dimension

  override def toString: String =
    s"VoyageEmbedder(model=${config.model}, version=$embeddingModelVersion, host=${endpoint.getHost})"

  private def redact(s: String): String =
    val noKey = if apiKey.nonEmpty then s.replace(apiKey, "[redacted]") else s
    noKey.map(ch => if ch.isControl then ' ' else ch).take(MaxDetailChars)

  private[embedding] def requestBody(texts: Vector[String], inputType: EmbeddingInputType): String =
    ujson.write(
      ujson.Obj(
        "input" -> ujson.Arr.from(texts.map(ujson.Str(_))),
        "model" -> config.model,
        "input_type" -> inputType.apiName,
        "output_dimension" -> config.dimension,
        "output_dtype" -> config.dtype.configName
      )
    )

  def embed(
      texts: Vector[String],
      inputType: EmbeddingInputType
  ): Either[EmbeddingFailure, EmbeddingBatch] =
    if texts == null || texts.isEmpty then Left(EmbeddingFailure.Permanent("no input texts"))
    else if texts.size > config.maxInputsPerRequest then
      Left(
        EmbeddingFailure.Permanent(
          s"${texts.size} inputs exceed maxInputsPerRequest ${config.maxInputsPerRequest}"
        )
      )
    else if texts.exists(t => t == null || t.isEmpty) then
      Left(EmbeddingFailure.Permanent("an input text is empty"))
    else if inputType == null then Left(EmbeddingFailure.Permanent("input type is required"))
    else
      val request = HttpRequest
        .newBuilder(endpoint)
        .timeout(Duration.ofMillis(config.requestTimeoutMs))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("Authorization", "Bearer " + apiKey)
        .POST(
          HttpRequest.BodyPublishers.ofString(requestBody(texts, inputType), StandardCharsets.UTF_8)
        )
        .build()
      send(request).flatMap { (status, retryAfter, body) =>
        if status == 200 then
          parse(body, texts.size).flatMap(Embedder.checkBatch(texts.size, dimension, _))
        else if status == 429 || (status >= 500 && status <= 599) then
          Left(EmbeddingFailure.Transient(s"HTTP $status${detail(body)}", retryAfter))
        else Left(EmbeddingFailure.Permanent(s"HTTP $status${detail(body)}"))
      }

  private def detail(body: String): String =
    val d = Try(ujson.read(body)).toOption.flatMap {
      case o: ujson.Obj => o.value.get("detail").collect { case ujson.Str(s) => s }
      case _            => None
    }
    d.map(s => s": ${redact(s)}").getOrElse("")

  private def send(
      request: HttpRequest
  ): Either[EmbeddingFailure, (Int, Option[Long], String)] =
    try
      val resp = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
      val body =
        try readBounded(resp.body())
        finally resp.body().close()
      body match
        case None    => Left(EmbeddingFailure.Permanent("the response body exceeds the size limit"))
        case Some(b) =>
          val retryAfter = resp
            .headers()
            .firstValue("Retry-After")
            .map[Option[Long]](v => v.trim.toLongOption.filter(_ >= 0).map(_ * 1000L))
            .orElse(None)
          Right((resp.statusCode(), retryAfter, b))
    catch
      case _: HttpTimeoutException =>
        Left(EmbeddingFailure.Transient("the request timed out", None))
      case e: IOException =>
        Left(EmbeddingFailure.Transient(s"connection failed (${e.getClass.getSimpleName})", None))
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        Left(EmbeddingFailure.Permanent("interrupted"))
      case NonFatal(e) =>
        Left(EmbeddingFailure.Permanent(s"request failed (${e.getClass.getSimpleName})"))

  private def parse(body: String, inputs: Int): Either[EmbeddingFailure, EmbeddingBatch] =
    def bad(why: String) = Left(EmbeddingFailure.Permanent(s"malformed response: $why"))
    Try(ujson.read(body)).toOption match
      case Some(o: ujson.Obj) =>
        val modelOk = o.value.get("model") match
          case None | Some(ujson.Null) => true
          case Some(ujson.Str(m))      => m == config.model
          case _                       => false
        val tokens = o.value
          .get("usage")
          .collect { case u: ujson.Obj => u }
          .flatMap(
            _.value.get("total_tokens").collect {
              case ujson.Num(n) if n >= 0 && n == math.floor(n) && n < 9.0e15 => n.toLong
            }
          )
        val data = o.value.get("data").collect { case ujson.Arr(xs) => xs.toVector }
        if !modelOk then bad("the response names another model")
        else
          (data, tokens) match
            case (None, _)              => bad("no data array")
            case (_, None)              => bad("no usage.total_tokens")
            case (Some(items), Some(t)) =>
              val parsed = items.map {
                case e: ujson.Obj =>
                  (e.value.get("index"), e.value.get("embedding")) match
                    case (Some(ujson.Num(i)), Some(ujson.Arr(vs)))
                        if i == math.floor(i) && vs.forall(_.isInstanceOf[ujson.Num]) =>
                      Some(i.toInt -> IArray.from(vs.iterator.map(v => v.num.toFloat)))
                    case _ => None
                case _ => None
              }
              if parsed.exists(_.isEmpty) then bad("a data item has no index or embedding")
              else
                val byIndex = parsed.flatten
                if byIndex.map(_._1).sorted != (0 until inputs).toVector then
                  bad(
                    s"data indexes are not exactly 0 to inputs - 1 (${byIndex.size} items for $inputs inputs)"
                  )
                else Right(EmbeddingBatch(byIndex.sortBy(_._1).map(_._2), t))
      case _ => bad("not a JSON object")

object VoyageEmbedder:
  /** Largest response body read (bytes); a larger body is a Permanent failure. */
  val MaxResponseBytes: Int = 64 * 1024 * 1024

  /** Longest provider error detail copied into a failure reason. */
  val MaxDetailChars: Int = 200

  /** Longest accepted API key. */
  val MaxKeyChars: Int = 512

  private def readBounded(in: InputStream): Option[String] =
    val bytes = in.readNBytes(MaxResponseBytes + 1)
    Option.when(bytes.length <= MaxResponseBytes)(new String(bytes, StandardCharsets.UTF_8))

  private def loopback(host: String): Boolean =
    val h = Option(host).getOrElse("").stripPrefix("[").stripSuffix("]")
    h == "localhost" || Try(InetAddress.getByName(h)).toOption.exists(a =>
      a.isLoopbackAddress && (h.headOption.exists(_.isDigit) || h.contains(":"))
    )

  /** The endpoint, checked again here (the configuration loader checks it too): https, or http only
    * for a loopback literal or `localhost` (local stub servers); no user info, query, or fragment.
    */
  def endpointOf(url: String): Either[String, URI] =
    Try(URI(url)).toOption match
      case None    => Left("the embedding endpoint is not a URI")
      case Some(u) =>
        val scheme = Option(u.getScheme).getOrElse("")
        if u.getHost == null then Left("the embedding endpoint has no host")
        else if u.getRawUserInfo != null || u.getRawQuery != null || u.getRawFragment != null then
          Left("the embedding endpoint must have no user info, query, or fragment")
        else if scheme == "https" then Right(u)
        else if scheme == "http" && loopback(u.getHost) then Right(u)
        else Left("the embedding endpoint must be https (http only for a loopback host)")

  private def keyOk(k: String): Boolean =
    k.nonEmpty && k.length <= MaxKeyChars && k.forall(ch => ch > ' ' && ch < '\u007f')

  /** Builds the adapter, or explains (without any key value) why it refuses to start. `env` looks
    * up an environment variable by name.
    */
  def create(
      config: EmbeddingConfig,
      env: String => Option[String]
  ): Either[String, VoyageEmbedder] =
    if config == null then Left("the embedding configuration is required")
    else if config.provider != EmbeddingProvider.VOYAGE then
      Left(s"the Voyage embedder needs provider voyage, not ${config.provider.configName}")
    else
      val name = config.apiKeyEnvVar
      endpointOf(config.endpoint).flatMap { uri =>
        Option(env).flatMap(e => Option(name).flatMap(e)) match
          case None | Some("") =>
            Left(
              s"the environment variable $name is not set; the Voyage embedder refuses to start"
            )
          case Some(k) if !keyOk(k) =>
            Left(
              s"the environment variable $name does not hold a valid API key (value not shown); " +
                "the Voyage embedder refuses to start"
            )
          case Some(k) =>
            val client = HttpClient
              .newBuilder()
              .followRedirects(HttpClient.Redirect.NEVER)
              .proxy(NoProxySelector)
              .connectTimeout(Duration.ofMillis(config.requestTimeoutMs))
              .build()
            Right(VoyageEmbedder(config, uri, k, client))
      }
