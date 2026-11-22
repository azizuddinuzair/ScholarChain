package scholarchain.rag.runtime.llm

import java.io.{IOException, InputStream}
import java.net.{InetAddress, Proxy, ProxySelector, SocketAddress, URI}
import java.nio.charset.StandardCharsets

import scala.util.Try

import scholarchain.core.runtime.{LlmFailureDetail, LlmFailureKind, QueryAuditRecord}

/** A proxy selector that never selects a proxy: neither proxy system properties nor environment
  * proxy variables can route a key anywhere but the configured endpoint.
  */
private[llm] object NoProxySelector extends ProxySelector:
  def select(uri: URI): java.util.List[Proxy] = java.util.List.of(Proxy.NO_PROXY)
  def connectFailed(uri: URI, sa: SocketAddress, ioe: IOException): Unit = ()

/** Endpoint, key, and redaction rules shared by the HTTP LLM adapters. */
object HttpSafety:
  /** Largest response body read (bytes); a larger body is a Permanent failure. */
  val MaxResponseBytes: Int = 8 * 1024 * 1024

  /** Longest provider error detail copied into a failure reason. */
  val MaxDetailChars: Int = 200

  /** Longest accepted API key. */
  val MaxKeyChars: Int = 512

  /** The only prefix a key variable may have: a plain `ANTHROPIC_API_KEY` is never read. */
  val KeyVarPrefix: String = "SCHOLARCHAIN_"

  def readBounded(in: InputStream): Option[String] =
    val bytes = in.readNBytes(MaxResponseBytes + 1)
    Option.when(bytes.length <= MaxResponseBytes)(new String(bytes, StandardCharsets.UTF_8))

  private def loopback(host: String): Boolean =
    val h = Option(host).getOrElse("").stripPrefix("[").stripSuffix("]")
    h == "localhost" || Try(InetAddress.getByName(h)).toOption.exists(a =>
      a.isLoopbackAddress && (h.headOption.exists(_.isDigit) || h.contains(":"))
    )

  /** https, or http only for a loopback literal or `localhost` (local stub servers); no user info,
    * query, or fragment.
    */
  def endpointOf(what: String, url: String): Either[String, URI] =
    Try(URI(url)).toOption match
      case None    => Left(s"the $what endpoint is not a URI")
      case Some(u) =>
        val scheme = Option(u.getScheme).getOrElse("")
        if u.getHost == null then Left(s"the $what endpoint has no host")
        else if u.getRawUserInfo != null || u.getRawQuery != null || u.getRawFragment != null then
          Left(s"the $what endpoint must have no user info, query, or fragment")
        else if scheme == "https" then Right(u)
        else if scheme == "http" && loopback(u.getHost) then Right(u)
        else Left(s"the $what endpoint must be https (http only for a loopback host)")

  def keyOk(k: String): Boolean =
    k != null && k.nonEmpty && k.length <= MaxKeyChars && k.forall(ch => ch > ' ' && ch < '\u007f')

  /** The text with the key removed (when given), control characters turned into spaces, and at most
    * [[MaxDetailChars]] characters.
    */
  def redact(s: String, key: Option[String]): String =
    val noKey = key
      .filter(_.nonEmpty)
      .fold(Option(s).getOrElse(""))(k => Option(s).getOrElse("").replace(k, "[redacted]"))
    noKey.map(ch => if ch.isControl then ' ' else ch).take(MaxDetailChars)

  /** Characters of a provider message examined before redaction (the stored message is shorter). */
  val MaxRawMessageChars: Int = 4096

  /** Length of a stretch of request text that is masked when a provider message repeats it. */
  val CopiedTextWindow: Int = 16

  /** Key-shaped and credential-shaped text, matched whole so the mask covers the value too. */
  private val MaskShapes: Vector[scala.util.matching.Regex] = Vector(
    "(?i)sk-ant-[A-Za-z0-9_\\-]*".r,
    "(?i)(?<![A-Za-z0-9])sk-[A-Za-z0-9_\\-]{16,}".r,
    "(?<![A-Za-z0-9])pa-[A-Za-z0-9_\\-]{20,}".r,
    "(?<![A-Z0-9])(?:AKIA|ASIA)[A-Z0-9]{16}(?![A-Z0-9])".r,
    "(?i)bearer\\s+[A-Za-z0-9._~+/=\\-]+".r,
    "(?i)(?:x-api-key|authorization|api[_-]?key|secret[_-]?access[_-]?key)\\s*[:=]\\s*\\S*".r,
    "(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----".r,
    "[A-Za-z0-9+/=_\\-]{40,}".r
  )

  private def windowHash(s: String, from: Int): Long =
    var h = 1125899906842597L
    var i = from
    while i < from + CopiedTextWindow do
      h = 31L * h + s.charAt(i)
      i += 1
    h

  /** Masks every stretch of `m` that repeats [[CopiedTextWindow]] or more characters of any of
    * `sources` (the request body and the raw request texts). Overlapping windows merge; a hash
    * collision only masks more.
    */
  private[llm] def maskCopied(m: String, sources: Seq[String]): String =
    if m.length < CopiedTextWindow then m
    else
      val grams = scala.collection.mutable.HashSet.empty[Long]
      sources.filter(_ != null).foreach { s =>
        var i = 0
        while i + CopiedTextWindow <= s.length do
          grams += windowHash(s, i)
          i += 1
      }
      val covered = Array.fill(m.length)(false)
      var i = 0
      while i + CopiedTextWindow <= m.length do
        if grams.contains(windowHash(m, i)) then
          var j = i
          while j < i + CopiedTextWindow do
            covered(j) = true
            j += 1
        i += 1
      val sb = StringBuilder()
      var k = 0
      while k < m.length do
        if covered(k) then
          sb.append("[request text]")
          while k < m.length && covered(k) do k += 1
        else
          sb.append(m.charAt(k))
          k += 1
      sb.toString

  /** The provider message as it may be stored (ledger `failure.message`, audit `llmFailures`, run
    * log), or None when nothing safe remains. In order: at most [[MaxRawMessageChars]] characters
    * are examined; the exact key and every header value are removed; any stretch of
    * [[CopiedTextWindow]] or more characters copied from `requestTexts` is masked; key-shaped and
    * credential-shaped text is masked; control and format characters become spaces and whitespace
    * runs collapse; the result is cut to `LlmFailureDetail.MaxMessageChars`. A result that is blank
    * or still matches `LlmFailureDetail.looksSecret` is dropped.
    */
  def failureMessage(
      raw: String,
      key: Option[String],
      headerValues: Seq[String],
      requestTexts: Seq[String]
  ): Option[String] =
    val bounded = Option(raw).getOrElse("").take(MaxRawMessageChars)
    val secrets = (key.toVector ++ headerValues).filter(v => v != null && v.nonEmpty)
    val noSecrets =
      secrets.sortBy(-_.length).foldLeft(bounded)((s, v) => s.replace(v, "[redacted]"))
    val noCopies = maskCopied(noSecrets, requestTexts)
    val masked = MaskShapes.foldLeft(noCopies)((s, r) => r.replaceAllIn(s, "[masked]"))
    val clean = masked
      .map(ch => if ch.isControl || Character.getType(ch) == Character.FORMAT then ' ' else ch)
      .replaceAll("\\s+", " ")
      .trim
    val cut0 = clean.take(LlmFailureDetail.MaxMessageChars)
    val cut = (if cut0.nonEmpty && cut0.last.isHighSurrogate then cut0.dropRight(1) else cut0).trim
    Option.when(cut.nonEmpty && !LlmFailureDetail.looksSecret(cut))(cut)

  /** Stored when a parser rejection reason has nothing safe left after redaction. */
  val WithheldRejectionReason: String = "the reply failed its schema (reason withheld by redaction)"

  /** Identifier-shaped text in a parser message (`sc:evidence:<hash>`, `sha256:<hex>`, `orcid:...`,
    * `doi:...`): a lower-case namespace, a colon, and a value glued to it.
    */
  private val IdShape = """(?<![A-Za-z0-9_\-])[a-z][a-z0-9\-]*:[^\s'",;()<>\[\]{}|]+""".r

  /** Quoted values in a parser message (`'...'` or `"..."`, at most 400 characters): model-written
    * text that a validation message repeats (for example a malformed ID or a JSON fragment).
    */
  private val QuotedValue = """'[^'\n]{0,400}'|"[^"\n]{0,400}"""".r

  /** The parser rejection reason as it may be stored (ledger `rejectionReason`, audit `llmCalls`,
    * repair 05). In order: at most [[MaxRawMessageChars]] characters are examined; any stretch of
    * [[CopiedTextWindow]] or more characters copied from `sources` (the request texts and the reply
    * text) is masked; quoted values become `'[value]'`; identifiers and hashes become `[id]`;
    * key-shaped text and any run of 40 or more token characters become `[masked]`; control and
    * format characters become spaces and whitespace runs collapse (one line); the result is cut to
    * `LlmCallOutcome.MaxRejectionReasonChars`. A result that is blank or still matches
    * `LlmFailureDetail.looksSecret` becomes [[WithheldRejectionReason]], so a rejected reply always
    * has a valid reason.
    */
  def rejectionReason(raw: String, sources: Seq[String]): String =
    val bounded = Option(raw).getOrElse("").take(MaxRawMessageChars)
    val noCopies = maskCopied(bounded, sources)
    val noQuotes = QuotedValue.replaceAllIn(
      noCopies,
      m => if m.matched.startsWith("'") then "'[value]'" else "\"[value]\""
    )
    val noIds = IdShape.replaceAllIn(noQuotes, "[id]")
    val masked = MaskShapes.foldLeft(noIds)((s, r) => r.replaceAllIn(s, "[masked]"))
    val clean = masked
      .map(ch => if ch.isControl || Character.getType(ch) == Character.FORMAT then ' ' else ch)
      .replaceAll("\\s+", " ")
      .trim
    val cut0 = clean.take(scholarchain.core.runtime.LlmCallOutcome.MaxRejectionReasonChars)
    val cut = (if cut0.nonEmpty && cut0.last.isHighSurrogate then cut0.dropRight(1) else cut0).trim
    if cut.nonEmpty && !LlmFailureDetail.looksSecret(cut) then cut else WithheldRejectionReason

  /** The provider's stop reason as it may be stored: `LlmCallOutcome.StopReasonForm` (for example
    * `end_turn`, `max_tokens`), else None.
    */
  def stopReason(raw: Option[String]): Option[String] =
    raw.filter(s => s != null && scholarchain.core.runtime.LlmCallOutcome.StopReasonForm.matches(s))

  /** The provider's error type as it may be stored: a name in `QueryAuditRecord.NameForm` that is
    * not key-shaped, else None.
    */
  def errorType(raw: String): Option[String] =
    Option(raw).filter(t =>
      QueryAuditRecord.NameForm.matches(t) && !LlmFailureDetail.looksSecret(t)
    )

  /** A stored failure detail, made safe: the message and error type are checked again with
    * `LlmFailureDetail.looksSecret`, and a detail that still fails validation is replaced by a
    * CLIENT_EXCEPTION detail without status, type, or message (so the ledger line is always written
    * and never carries an unchecked field).
    */
  def storable(d: LlmFailureDetail): LlmFailureDetail =
    val checked = d.copy(
      providerErrorType = d.providerErrorType.flatMap(errorType),
      message = d.message.filter(m => !LlmFailureDetail.looksSecret(m))
    )
    if LlmFailureDetail.validate(checked).isEmpty then checked
    else LlmFailureDetail(LlmFailureKind.CLIENT_EXCEPTION, None, None, None)

  /** Reads the key from the variable whose NAME the configuration holds. Refuses a name without the
    * ScholarChain prefix, a missing value, or a malformed value; messages never show a value.
    */
  def readKey(varName: String, env: String => Option[String]): Either[String, String] =
    if varName == null || !varName.startsWith(KeyVarPrefix) then
      Left(s"the key variable name must start with $KeyVarPrefix; the adapter refuses to start")
    else
      Option(env).flatMap(e => e(varName)) match
        case None | Some("") =>
          Left(s"the environment variable $varName is not set; the adapter refuses to start")
        case Some(k) if !keyOk(k) =>
          Left(
            s"the environment variable $varName does not hold a valid API key (value not shown); " +
              "the adapter refuses to start"
          )
        case Some(k) => Right(k)
