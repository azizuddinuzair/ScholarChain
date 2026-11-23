package scholarchain.services.http

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

import scholarchain.core.api.{ApiErrorCode, ApiProblem}
import scholarchain.core.config.RateLimitConfig

/** Bearer-token authentication (one shared token per deployment, read from the environment variable
  * named by `api.auth.tokenEnvVar`). The presented token and the expected one are compared as
  * SHA-256 digests with `MessageDigest.isEqual`, so the comparison time depends on neither the
  * token's content nor its length. Tokens are never logged or returned.
  */
final class BearerAuth private (expectedDigest: Array[Byte]):
  /** Right(caller key) for a valid `Authorization: Bearer <token>` header; Left(UNAUTHENTICATED)
    * otherwise. The caller key is a short digest prefix used only to key the rate limiter.
    */
  def check(authorization: Option[String]): Either[ApiProblem, String] =
    val presented = authorization.map(_.trim).collect {
      case h if h.length > 7 && h.substring(0, 7).equalsIgnoreCase("bearer ") => h.substring(7).trim
    }
    presented match
      case Some(t) if t.nonEmpty =>
        val d = BearerAuth.digest(t)
        if MessageDigest.isEqual(d, expectedDigest) then Right(HexFormat.of().formatHex(d).take(16))
        else Left(BearerAuth.Unauthenticated)
      case _ => Left(BearerAuth.Unauthenticated)

object BearerAuth:
  val Unauthenticated: ApiProblem =
    ApiProblem(ApiErrorCode.UNAUTHENTICATED, "a valid bearer token is required")

  private def digest(s: String): Array[Byte] =
    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))

  /** The authenticator for `token`; Left when the token is blank (the service refuses to start). */
  def of(token: String): Either[String, BearerAuth] =
    if token == null || token.trim.isEmpty then Left("the API token is empty")
    else Right(BearerAuth(digest(token.trim)))

  /** The token from `env` under the configured variable name; Left names the variable only. */
  def fromEnv(env: Map[String, String], tokenEnvVar: String): Either[String, BearerAuth] =
    env.get(tokenEnvVar) match
      case Some(t) if t.trim.nonEmpty => of(t)
      case _                          =>
        Left(
          s"environment variable $tokenEnvVar (api.auth.tokenEnvVar) is not set; the service " +
            "refuses to start without its bearer token"
        )

/** Per-caller token bucket (`api.rateLimit`): `burst` requests at once, refilled at
  * `requestsPerMinutePerToken`. A request that finds the bucket empty is RATE_LIMITED (429).
  */
final class RateLimiter(cfg: RateLimitConfig, nowMs: () => Long = () => System.currentTimeMillis()):
  private final class Bucket(var tokens: Double, var lastMs: Long)
  private val buckets = ConcurrentHashMap[String, Bucket]()
  private val perMs = cfg.requestsPerMinutePerToken.toDouble / 60000.0

  def acquire(caller: String): Either[ApiProblem, Unit] =
    val b = buckets.computeIfAbsent(caller, _ => Bucket(cfg.burst.toDouble, nowMs()))
    b.synchronized {
      val t = nowMs()
      b.tokens = math.min(cfg.burst.toDouble, b.tokens + math.max(0L, t - b.lastMs) * perMs)
      b.lastMs = t
      if b.tokens >= 1.0 then
        b.tokens -= 1.0
        Right(())
      else
        Left(
          ApiProblem(
            ApiErrorCode.RATE_LIMITED,
            s"the rate limit of ${cfg.requestsPerMinutePerToken} requests per minute is exceeded"
          )
        )
    }
