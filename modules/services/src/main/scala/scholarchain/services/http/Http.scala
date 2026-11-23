package scholarchain.services.http

import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.util.UUID

import scala.util.control.NonFatal

import scholarchain.core.api.{ApiError, ApiErrorCode, ApiPaths, ApiProblem, TraceIds}
import scholarchain.core.wire.{Wire, WireContract}

/** One HTTP response a route produced: status, JSON body, and extra headers. The server adds the
  * trace headers, the content type, and `Cache-Control: no-store` to every response.
  */
final case class Response(
    status: Int,
    body: String,
    headers: Vector[(String, String)] = Vector.empty
)

object Response:
  /** A response whose body is `value` encoded and validated against its wire contract; an invalid
    * value is an INTERNAL problem (never a malformed body on the wire).
    */
  def of[T](status: Int, value: T)(using c: WireContract[T]): Either[ApiProblem, Response] =
    Wire
      .encode(value)
      .left
      .map(_ => ApiProblem(ApiErrorCode.INTERNAL, "a response failed its wire contract"))
      .map(Response(status, _))

  /** A plain JSON document (health, readiness, metrics); these have no wire contract. */
  def json(status: Int, value: ujson.Value): Response = Response(status, ujson.write(value))

  /** The api-error-v1 body of `problem` with the request's trace ID. */
  def error(problem: ApiProblem, traceId: String): Response =
    val e = problem.toError(traceId)
    val body = Wire
      .encode(e)
      .getOrElse(
        // The message failed the contract (for example key-shaped text): replace it, keep the code.
        Wire
          .encode(ApiError.of(problem.code, "error", traceId))
          .getOrElse(ujson.write(ujson.Obj("error" -> problem.code.toString)))
      )
    val extra =
      if problem.code == ApiErrorCode.UNAUTHENTICATED then Vector("WWW-Authenticate" -> "Bearer")
      else Vector.empty
    Response(problem.code.httpStatus, body, extra)

/** Request headers with case-insensitive names (only the first value of a header is used). */
final case class Headers(values: Map[String, Vector[String]]):
  private lazy val lower: Map[String, Vector[String]] =
    values.toVector
      .groupMapReduce(_._1.toLowerCase(java.util.Locale.ROOT))(_._2)(_ ++ _)

  def get(name: String): Option[String] =
    lower.get(name.toLowerCase(java.util.Locale.ROOT)).flatMap(_.headOption)

/** Everything a route sees of one request. The body is read on demand, bounded by
  * `api.maxRequestBytes` ([[Http.readBody]]).
  *
  * @param params
  *   the decoded path parameters of the matched route template.
  * @param query
  *   every value of each query parameter.
  */
final case class RequestContext(
    method: String,
    routeTemplate: String,
    params: Map[String, String],
    query: Map[String, Vector[String]],
    headers: Headers,
    traceId: String,
    body: () => Either[ApiProblem, String]
):
  def param(name: String): String = params(name)

/** Small HTTP helpers shared by the services. */
object Http:
  val TraceHeader: String = "X-Trace-Id"
  val RequestIdHeader: String = "X-Request-Id"
  val IdempotencyKeyHeader: String = "Idempotency-Key"
  val ReplayHeader: String = "Idempotent-Replayed"

  /** A fresh trace ID: 32 lower-case hex digits (the W3C trace-id shape, [[TraceIds.Form]]). */
  def newTraceId(): String = UUID.randomUUID().toString.replace("-", "")

  /** The trace ID of a request: a valid `traceparent` trace-id, else a well-formed `X-Request-Id`,
    * else a generated one.
    */
  def traceIdOf(headers: Headers): String =
    TraceIds
      .resolve(headers.get("traceparent"), headers.get(RequestIdHeader))
      .getOrElse(newTraceId())

  /** Most query parameters one request may carry. */
  val MaxQueryParameters: Int = 32

  /** Parses a raw query string; Left for malformed escapes or too many parameters. */
  def parseQuery(raw: String): Either[ApiProblem, Map[String, Vector[String]]] =
    if raw == null || raw.isEmpty then Right(Map.empty)
    else
      val parts = raw.split("&", -1).toVector.filter(_.nonEmpty)
      if parts.size > MaxQueryParameters then
        Left(ApiProblem(ApiErrorCode.INVALID_FIELD, "too many query parameters"))
      else
        try
          Right(
            parts
              .map { p =>
                val i = p.indexOf('=')
                val (k, v) = if i < 0 then (p, "") else (p.substring(0, i), p.substring(i + 1))
                URLDecoder.decode(k, StandardCharsets.UTF_8) ->
                  URLDecoder.decode(v, StandardCharsets.UTF_8)
              }
              .groupMap(_._1)(_._2)
          )
        catch
          case NonFatal(_) =>
            Left(ApiProblem(ApiErrorCode.INVALID_FIELD, "the query string is malformed"))

  /** Reads a request body of at most `maxBytes` bytes as strict UTF-8. A declared or actual size
    * above the bound is REQUEST_TOO_LARGE; bytes that are not UTF-8 are MALFORMED_REQUEST.
    */
  def readBody(
      in: java.io.InputStream,
      declaredLength: Option[String],
      maxBytes: Int
  ): Either[ApiProblem, String] =
    val tooLarge =
      ApiProblem(ApiErrorCode.REQUEST_TOO_LARGE, s"the body is larger than $maxBytes bytes")
    val declared = declaredLength.flatMap(_.trim.toLongOption)
    if declared.exists(_ > maxBytes) then Left(tooLarge)
    else
      val bytes = in.readNBytes(maxBytes + 1)
      if bytes.length > maxBytes then Left(tooLarge)
      else
        val decoder = StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
        try Right(decoder.decode(ByteBuffer.wrap(bytes)).toString)
        catch
          case _: CharacterCodingException =>
            Left(ApiProblem(ApiErrorCode.MALFORMED_REQUEST, "the body is not UTF-8 text"))

/** A route template such as `/v1/jobs/{jobId}/result`: literal segments and named parameters. */
final case class RouteTemplate(text: String):
  private val segments: Vector[Either[String, String]] =
    text
      .stripPrefix("/")
      .split("/", -1)
      .toVector
      .map(s =>
        if s.startsWith("{") && s.endsWith("}") then Right(s.drop(1).dropRight(1)) else Left(s)
      )

  /** The decoded parameters when `rawPath` matches; Some(Left) when it matches but a parameter is
    * not a well-formed percent-encoded segment; None when it does not match.
    */
  def matchPath(rawPath: String): Option[Either[ApiProblem, Map[String, String]]] =
    val parts = rawPath.stripPrefix("/").split("/", -1).toVector
    if parts.size != segments.size then None
    else if !segments.zip(parts).forall {
        case (Left(lit), p) => lit == p
        case (Right(_), p)  => p.nonEmpty
      }
    then None
    else
      val decoded = segments.zip(parts).collect { case (Right(name), p) =>
        name -> ApiPaths.decodeSegment(p)
      }
      if decoded.exists(_._2.isEmpty) then
        Some(Left(ApiProblem(ApiErrorCode.INVALID_FIELD, "a path segment is malformed")))
      else Some(Right(decoded.map((k, v) => k -> v.get).toMap))

/** One route: method, template, whether it needs the bearer token, and its handler. Handlers are
  * thin: they parse and validate the request, call one application service, and shape the response.
  */
final case class Route(
    method: String,
    template: RouteTemplate,
    authenticated: Boolean,
    handle: RequestContext => Either[ApiProblem, Response]
)

object Route:
  def get(path: String, auth: Boolean = true)(
      h: RequestContext => Either[ApiProblem, Response]
  ): Route = Route("GET", RouteTemplate(path), auth, h)

  def post(path: String)(h: RequestContext => Either[ApiProblem, Response]): Route =
    Route("POST", RouteTemplate(path), true, h)
