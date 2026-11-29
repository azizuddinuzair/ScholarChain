package scholarchain.storage.graph

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.exception.{
  AbortedException,
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException,
  SdkServiceException
}

import scholarchain.storage.TransientStorageException

/** Error classes of a graph read (Phase 14 retrieval repair). Each class is distinct, so a caller
  * can tell a timeout from a bad query from a decoding problem; an empty result is never an error
  * (it is `Right(None)` or `Right(Vector.empty)`), except [[EMPTY_RESULT]], which marks a row the
  * template REQUIRES (for example a path edge that the path search just returned) being absent.
  *
  * @param retryable
  *   true when repeating the same read later may succeed (the store was slow, throttled, or
  *   unreachable); false when the same read fails again (bad query, invalid request, access,
  *   undecodable or inconsistent response).
  */
enum GraphErrorClass(val retryable: Boolean):
  /** The query exceeded the client API call timeout or Neptune's own query time limit. */
  case TIMEOUT extends GraphErrorClass(true)

  /** Neptune throttled the request (HTTP 429, throttling or too-many-requests error codes), also
    * after the configured retries.
    */
  case THROTTLED extends GraphErrorClass(true)

  /** The store could not be reached or failed transiently (connection failure, HTTP 503, a
    * transient failure that persisted through the configured retries).
    */
  case UNAVAILABLE extends GraphErrorClass(true)

  /** Neptune refused the query text or its parameters (HTTP 400, malformed query, invalid
    * parameter).
    */
  case BAD_QUERY extends GraphErrorClass(false)

  /** The request was refused by template validation before any query was sent. */
  case INVALID_REQUEST extends GraphErrorClass(false)

  /** The caller's credentials may not run the query (HTTP 401 or 403). */
  case ACCESS_DENIED extends GraphErrorClass(false)

  /** A response could not be decoded under the neptune-load-v2 contract (missing column, wrong
    * type, more rows than the template allows, a malformed path).
    */
  case BAD_RESPONSE extends GraphErrorClass(false)

  /** A row the template requires is absent (for example a T5 path edge). */
  case EMPTY_RESULT extends GraphErrorClass(false)

  /** Any other store failure (Neptune internal failure, memory limit, an unexpected exception). */
  case STORE_FAILURE extends GraphErrorClass(false)

/** One typed graph read failure.
  *
  * @param template
  *   the template ID (for example `T7_TOP_RESEARCHERS`) or operation name.
  * @param detail
  *   the adapter's own words: template, column, and error-code names only. Never a raw store
  *   message, a row value, a host name, or exception text from the store or the SDK.
  */
final case class GraphError(template: String, errorClass: GraphErrorClass, detail: String):
  /** The stable text form carried in the `Left` of the [[GraphStore]] port, which keeps
    * `Either[String, A]` so that every existing implementation and caller keeps compiling. Parse it
    * back with [[GraphError.parse]] or [[GraphError.classify]].
    */
  def render: String = s"${GraphError.Prefix}class=$errorClass template=$template: $detail"

  def retryable: Boolean = errorClass.retryable

object GraphError:
  val Prefix: String = "graph-error "

  private val Form = "(?s)graph-error class=([A-Z_]+) template=([A-Za-z0-9_:\\-]+): (.*)".r

  /** The typed error of a rendered port message; None for a message not produced by [[render]]. */
  def parse(message: String): Option[GraphError] =
    Option(message).flatMap {
      case Form(c, t, d) => GraphErrorClass.values.find(_.toString == c).map(GraphError(t, _, d))
      case _             => None
    }

  /** The error class of a port message: the rendered class, or [[GraphErrorClass.STORE_FAILURE]]
    * for any other text (a message from a wrapper this module does not know).
    */
  def classify(message: String): GraphErrorClass =
    parse(message).fold(GraphErrorClass.STORE_FAILURE)(_.errorClass)

  def invalid(template: String, why: String): GraphError =
    GraphError(template, GraphErrorClass.INVALID_REQUEST, why)

  def badResponse(template: String, why: String): GraphError =
    GraphError(template, GraphErrorClass.BAD_RESPONSE, why)

/** A classified failure of one Neptune data API call, thrown by [[SdkNeptuneDataClient]]. Its
  * message holds only the operation, the class, and the AWS error code (a code name such as
  * `MalformedQueryException`, never the store's message text). A failure that is safe to retry is
  * thrown as a [[TransientStorageException]] whose cause is a `GraphQueryException`.
  */
final class GraphQueryException(
    val errorClass: GraphErrorClass,
    val operation: String,
    val code: Option[String],
    cause: Throwable
) extends RuntimeException(
      s"Neptune $operation: $errorClass${code.fold("")(c => s" ($c)")}",
      cause
    )

/** Classification of Neptune data API failures, shared by the live client and the adapter (the
  * adapter also receives SDK exceptions directly from clients that do not classify).
  */
object NeptuneErrors:
  /** Error codes (`awsErrorDetails.errorCode`, the `code` field of a Neptune error body) by class.
    */
  val TimeoutCodes: Set[String] =
    Set("TimeLimitExceededException", "QueryLimitExceededException", "ClientTimeoutException")
  val ThrottlingCodes: Set[String] =
    Set("ThrottlingException", "TooManyRequestsException")
  val BadQueryCodes: Set[String] = Set(
    "MalformedQueryException",
    "InvalidParameterException",
    "BadRequestException",
    "MissingParameterException",
    "InvalidArgumentException",
    "IllegalArgumentException",
    "QueryTooLargeException",
    "UnsupportedOperationException",
    "ParsingException"
  )
  val AccessCodes: Set[String] =
    Set("AccessDeniedException", "UnauthorizedException", "ReadOnlyViolationException")
  val UnavailableCodes: Set[String] =
    Set("ConcurrentModificationException", "ServiceUnavailableException")

  private def errorCode(e: SdkServiceException): Option[String] = e match
    case a: AwsServiceException =>
      Option(a.awsErrorDetails()).flatMap(d => Option(d.errorCode())).filter(_.nonEmpty)
    case _ => None

  /** A code is reported only when it is a plain identifier (it names an error type). */
  private def safeCode(c: Option[String]): Option[String] =
    c.filter(_.matches("[A-Za-z][A-Za-z0-9_.]{0,80}"))

  /** The class and error code of a failure. */
  def classify(e: Throwable): (GraphErrorClass, Option[String]) = e match
    case g: GraphQueryException       => (g.errorClass, g.code)
    case t: TransientStorageException =>
      t.getCause match
        case g: GraphQueryException => (g.errorClass, g.code)
        case _                      => (GraphErrorClass.UNAVAILABLE, None)
    case _: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException =>
      (GraphErrorClass.TIMEOUT, Some(e.getClass.getSimpleName))
    case _: InterruptedException | _: AbortedException =>
      (GraphErrorClass.TIMEOUT, Some(e.getClass.getSimpleName))
    case s: SdkServiceException =>
      val code = safeCode(errorCode(s))
      val byCode = code.flatMap { c =>
        if TimeoutCodes(c) then Some(GraphErrorClass.TIMEOUT)
        else if ThrottlingCodes(c) then Some(GraphErrorClass.THROTTLED)
        else if BadQueryCodes(c) then Some(GraphErrorClass.BAD_QUERY)
        else if AccessCodes(c) then Some(GraphErrorClass.ACCESS_DENIED)
        else if UnavailableCodes(c) then Some(GraphErrorClass.UNAVAILABLE)
        else None
      }
      val cls = byCode.getOrElse {
        if s.isThrottlingException || s.statusCode == 429 then GraphErrorClass.THROTTLED
        else if s.statusCode == 408 then GraphErrorClass.TIMEOUT
        else if s.statusCode == 401 || s.statusCode == 403 then GraphErrorClass.ACCESS_DENIED
        else if s.statusCode == 503 || s.statusCode == 502 || s.statusCode == 504 then
          GraphErrorClass.UNAVAILABLE
        else if s.statusCode >= 400 && s.statusCode < 500 then GraphErrorClass.BAD_QUERY
        else GraphErrorClass.STORE_FAILURE
      }
      (cls, code.orElse(Some(s"HTTP${s.statusCode}")))
    case c: SdkClientException =>
      (GraphErrorClass.UNAVAILABLE, Some(c.getClass.getSimpleName))
    case other => (GraphErrorClass.STORE_FAILURE, Some(other.getClass.getSimpleName))

  /** The typed graph error of a failure of `template`: class plus the error code (never the
    * exception message).
    */
  def toGraphError(template: String, e: Throwable): GraphError =
    val (cls, code) = classify(e)
    val after = e match
      case _: TransientStorageException => " after retries"
      case _                            => ""
    GraphError(template, cls, s"query failed$after${code.fold("")(c => s" ($c)")}")
