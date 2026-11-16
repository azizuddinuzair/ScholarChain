package scholarchain.entityresolution.ids

import java.nio.ByteBuffer
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import java.util.Locale

import scholarchain.core.ids.{IdFormats, WorkId}
import scholarchain.core.model.WorkNamespace
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.{BlankField, MalformedStableId}
import scholarchain.entityresolution.text.TextNormalizationV2

/** Identifier normalization, formula version 2 ([[Version]]), for the exact identifier rules
  * ([[ExactIdRules]]) and the decision features (feature set `mf-v3`). [[Identifiers]] (version 1)
  * stays byte-for-byte unchanged because `modules/hadoop` calls it.
  *
  * The final format check of DOI, arXiv, ORCID, and OpenAlex identifiers is always the `core`
  * parser ([[scholarchain.core.ids.WorkId]] and [[scholarchain.core.ids.ResearcherId]], reached
  * through [[Identifiers]]). This object only removes source spellings that `core` does not accept,
  * and adds the identifier kinds that `core` has no parser for (Semantic Scholar IDs and repository
  * URLs). A malformed value is a `Left`, never dropped silently. Every input first loses its format
  * characters (Cf, such as a zero-width space pasted into a DOI) and its surrounding whitespace.
  *
  * Semantic Scholar IDs and repository URLs do not occur in the ScholarChain datasets today (DBLP,
  * OpenAlex, ORCID, Crossref); their rules exist so that the exact identifier rules cover every
  * identifier kind the course specification names.
  */
object IdentifierNormalization:

  /** Formula version of this normalization. */
  val Version = "id-v2"

  private val DoiResolver = "(?i)^(?:https?://)?(?:www\\.|dx\\.)?doi\\.org/".r
  private val DoiLabels = "(?i)^(?:info:doi/|urn:doi:|doi\\s*:\\s*|doi\\s+)".r
  private val SpacedOrcid = raw"(\d{4})\s(\d{4})\s(\d{4})\s(\d{3}[\dXx])".r

  private val S2Paper =
    ("(?i)^(?:https?://(?:www\\.)?semanticscholar\\.org/paper/(?:[^/?#]+/)?" +
      "|https?://api\\.semanticscholar\\.org/graph/v1/paper/|s2-paper:)?([0-9a-f]{40})/?$").r
  private val S2Author =
    ("(?i)^(?:https?://(?:www\\.)?semanticscholar\\.org/author/(?:[^/?#]+/)?" +
      "|https?://api\\.semanticscholar\\.org/graph/v1/author/|s2-author:)?([0-9]{1,15})/?$").r

  private val GitScp = "(?i)^git@([^:/\\s]+):(.+)$".r
  private val UrlScheme = "(?i)^(?:git\\+)?(?:https?|git|ssh)://".r
  private val HostForm =
    "[a-z0-9](?:[a-z0-9\\-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9\\-]*[a-z0-9])?)+".r

  /** Code-hosting services whose `owner/repository` path is case-insensitive. */
  val CaseInsensitiveHosts: Set[String] =
    Set("github.com", "gitlab.com", "bitbucket.org", "codeberg.org")

  private def clean(raw: String): String = TextNormalizationV2.stripFormat(raw).trim

  /** Decodes `%XX` escapes as UTF-8. None when an escape is malformed or the bytes are not valid
    * UTF-8.
    */
  def percentDecode(s: String): Option[String] =
    if !s.contains('%') then Some(s)
    else
      val out = scala.collection.mutable.ArrayBuilder.make[Byte]
      var i = 0
      var ok = true
      while ok && i < s.length do
        val c = s.charAt(i)
        if c == '%' then
          if i + 2 < s.length && Character.digit(s.charAt(i + 1), 16) >= 0 &&
            Character.digit(s.charAt(i + 2), 16) >= 0
          then
            out += Integer.parseInt(s.substring(i + 1, i + 3), 16).toByte
            i += 3
          else ok = false
        else
          val cp = s.codePointAt(i)
          val n = Character.charCount(cp)
          out ++= s.substring(i, i + n).getBytes(StandardCharsets.UTF_8)
          i += n
      if !ok then None
      else
        val decoder = StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
        scala.util.Try(decoder.decode(ByteBuffer.wrap(out.result())).toString).toOption

  /** DOI work ID `doi:<lower-case DOI>`. Also accepts `info:doi/`, `urn:doi:`, `DOI 10...`, `doi :
    * 10...`, and resolver URLs with any of `http`, `https`, `www.`, `dx.`, or no scheme; a resolver
    * URL is percent-decoded (`10.1000%2Fabc` is `10.1000/abc`). The `core` DOI parser makes the
    * final check.
    */
  def doi(raw: String): Either[ValidationError, String] =
    val s = clean(raw)
    val viaResolver = DoiResolver.findPrefixOf(s).isDefined
    val bare = DoiLabels.replaceFirstIn(DoiResolver.replaceFirstIn(s, ""), "")
    val decoded = if viaResolver then percentDecode(bare) else Some(bare)
    decoded match
      case None    => Left(MalformedStableId("doi", raw, "DOI with valid percent-escapes"))
      case Some(d) => WorkId.of(WorkNamespace.DOI, d)

  /** arXiv work ID, through [[Identifiers.arxiv]] after cleaning. */
  def arxiv(raw: String): Either[ValidationError, String] = Identifiers.arxiv(clean(raw))

  /** ORCID researcher ID, through [[Identifiers.orcid]]. Also accepts the four groups separated by
    * single spaces (`0000 0002 1694 233X`) and a lower-case check character.
    */
  def orcid(raw: String): Either[ValidationError, String] =
    val s = clean(raw) match
      case SpacedOrcid(a, b, c, d) => s"$a-$b-$c-$d"
      case other                   => other
    Identifiers.orcid(s)

  /** OpenAlex work ID, through [[Identifiers.openAlexWork]] after cleaning. */
  def openAlexWork(raw: String): Either[ValidationError, String] =
    Identifiers.openAlexWork(clean(raw))

  /** OpenAlex author ID, through [[Identifiers.openAlexAuthor]] after cleaning. */
  def openAlexAuthor(raw: String): Either[ValidationError, String] =
    Identifiers.openAlexAuthor(clean(raw))

  /** Semantic Scholar paper ID `s2-paper:<40 lower-case hex>`, from the bare paper ID, an
    * `s2-paper:` label, or a `semanticscholar.org/paper/` or Graph API URL.
    */
  def semanticScholarPaper(raw: String): Either[ValidationError, String] =
    clean(raw) match
      case S2Paper(hex) => Right(s"s2-paper:${hex.toLowerCase(Locale.ROOT)}")
      case _            => Left(MalformedStableId("s2PaperId", raw, "Semantic Scholar paper ID"))

  /** Semantic Scholar author ID `s2-author:<digits>` (leading zeros removed), from the bare ID, an
    * `s2-author:` label, or a `semanticscholar.org/author/` or Graph API URL.
    */
  def semanticScholarAuthor(raw: String): Either[ValidationError, String] =
    clean(raw) match
      case S2Author(digits) if digits.exists(_ != '0') =>
        Right(s"s2-author:${digits.dropWhile(_ == '0')}")
      case _ => Left(MalformedStableId("s2AuthorId", raw, "Semantic Scholar author ID"))

  /** Repository URL ID `repo:<host>/<path>`.
    *
    * Accepted forms: `http`, `https`, `git`, `ssh`, or `git+https` URLs, a URL without a scheme
    * (`github.com/owner/repo`), and the scp form `git@host:owner/repo.git`. Rules: the host is
    * lower-cased and loses `www.`; user information and ports are refused; the query and fragment
    * are removed; a trailing `.git` and empty path segments are removed. For the hosts in
    * [[CaseInsensitiveHosts]], the path is `owner/repository` lower-cased (GitHub, Bitbucket, and
    * Codeberg: the first two segments; GitLab: every segment before a `-` segment, at least two),
    * so `.../tree/main/src` is the same repository. Other hosts keep their path as written.
    */
  def repositoryUrl(raw: String): Either[ValidationError, String] =
    val s = clean(raw)
    val bad = (why: String) => Left(MalformedStableId("repositoryUrl", raw, why))
    val (hostPart, pathPart) = s match
      case GitScp(h, p) => (h, p)
      case _            =>
        val rest = UrlScheme.replaceFirstIn(s, "")
        val slash = rest.indexOf('/')
        if slash < 0 then (rest, "") else (rest.substring(0, slash), rest.substring(slash + 1))
    val path = pathPart.takeWhile(c => c != '?' && c != '#')
    val host = hostPart.toLowerCase(Locale.ROOT).stripPrefix("www.")
    if s.isEmpty then Left(BlankField("repositoryUrl"))
    else if hostPart.contains('@') then bad("repository URL without user information")
    else if host.contains(':') then bad("repository URL without a port")
    else if !HostForm.matches(host) then bad("repository URL with a DNS host name")
    else
      val rawSegments = path.split('/').toVector.filter(_.nonEmpty)
      val segments = rawSegments.lastOption match
        case Some(last) if last.toLowerCase(Locale.ROOT).endsWith(".git") =>
          rawSegments.init :+ last.dropRight(4)
        case _ => rawSegments
      val chosen =
        if !CaseInsensitiveHosts.contains(host) then segments
        else if host == "gitlab.com" then
          segments.takeWhile(_ != "-").map(_.toLowerCase(Locale.ROOT))
        else segments.take(2).map(_.toLowerCase(Locale.ROOT))
      val minSegments = if CaseInsensitiveHosts.contains(host) then 2 else 1
      val id = s"repo:$host/${chosen.mkString("/")}"
      if chosen.size < minSegments || chosen.exists(_.isEmpty) then
        bad("repository URL with an owner and repository path")
      else if !IdFormats.NamespacedId.matches(id) then bad("repository URL")
      else Right(id)

  /** DBLP record key, verbatim after cleaning (a dataset key, not a cross-source identifier). */
  def dblpRecordKey(raw: String): Either[ValidationError, String] =
    val s = clean(raw)
    if s.isEmpty then Left(BlankField("dblpKey")) else Right(s"dblp:$s")

  /** DBLP person key, verbatim after cleaning. */
  def dblpPersonKey(raw: String): Either[ValidationError, String] =
    val s = clean(raw)
    if s.isEmpty then Left(BlankField("dblpPersonKey")) else Right(s"dblp-person:$s")
