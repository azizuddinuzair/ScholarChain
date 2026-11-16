package scholarchain.entityresolutionllm.ollama

import java.net.{Inet6Address, InetAddress, URI}

import scala.util.control.NonFatal

/** A checked LLM endpoint: the configured host is literally a loopback host, and every address it
  * resolves to is a loopback address (CLAUDE.md, `entityResolutionLlm` network rule).
  *
  * @param connectAddress
  *   the resolved loopback address the client connects to. Requests go to this literal address,
  *   never to the host name, so a later resolution of the name cannot redirect a request.
  */
final case class LoopbackEndpoint(
    scheme: String,
    host: String,
    connectAddress: InetAddress,
    port: Int
):

  /** The base URI with the resolved literal address (`http://127.0.0.1:11434`, `http://[::1]:…`).
    */
  def baseUri: URI =
    val literal = connectAddress match
      case a: Inet6Address => "[" + a.getHostAddress.takeWhile(_ != '%') + "]"
      case a               => a.getHostAddress
    URI.create(s"$scheme://$literal:$port")

  def uri(path: String): URI = baseUri.resolve(path)

object LoopbackEndpoint:

  /** The host spellings accepted (the same set as `core` configuration validation; `java.net.URI`
    * reports an IPv6 literal with brackets).
    */
  val LoopbackHosts: Set[String] = Set("127.0.0.1", "[::1]", "localhost")

  /** The system resolver. */
  val systemResolver: String => Seq[InetAddress] = host => InetAddress.getAllByName(host).toSeq

  /** Checks `endpoint` and resolves its host with `resolve`, or explains the refusal. */
  def check(
      endpoint: String,
      resolve: String => Seq[InetAddress] = systemResolver
  ): Either[String, LoopbackEndpoint] =
    val parsed =
      try Right(new URI(endpoint))
      catch case NonFatal(e) => Left(s"endpoint is not a URI: ${e.getMessage}")
    parsed.flatMap { u =>
      val scheme = Option(u.getScheme).map(_.toLowerCase(java.util.Locale.ROOT))
      val host = Option(u.getHost).map(_.toLowerCase(java.util.Locale.ROOT))
      if u.isOpaque || !scheme.exists(Set("http", "https").contains) then
        Left("endpoint scheme must be http or https")
      else if u.getRawUserInfo != null || u.getRawQuery != null || u.getRawFragment != null then
        Left("endpoint must not carry user information, a query, or a fragment")
      else if !(u.getRawPath == null || u.getRawPath.isEmpty || u.getRawPath == "/") then
        Left("endpoint must not carry a path")
      else if !host.exists(LoopbackHosts.contains) then
        Left(
          s"endpoint host '${Option(u.getHost).getOrElse("")}' is not a loopback host " +
            "(127.0.0.1, [::1], or localhost)"
        )
      else
        val h = host.get
        val lookup = if h == "[::1]" then "::1" else h
        val addresses =
          try Right(resolve(lookup))
          catch case NonFatal(e) => Left(s"endpoint host '$h' does not resolve: ${e.getMessage}")
        addresses.flatMap { as =>
          if as.isEmpty then Left(s"endpoint host '$h' resolves to no address")
          else
            val bad = as.filterNot(_.isLoopbackAddress)
            if bad.nonEmpty then
              Left(
                s"endpoint host '$h' resolves to a non-loopback address: " +
                  bad.map(_.getHostAddress).mkString(", ")
              )
            else
              val port =
                if u.getPort >= 0 then u.getPort else if scheme.contains("https") then 443 else 80
              Right(LoopbackEndpoint(scheme.get, h, as.head, port))
        }
    }
