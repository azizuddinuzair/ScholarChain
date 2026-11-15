package scholarchain.entityresolution.titles

import java.util.Locale

import scholarchain.entityresolution.text.TextNormalization

/** Title and venue normalization (entity-resolution policy, formula version 1).
  *
  * [[normalize]]:
  *   1. markup tags (`<i>`, `<sub>`, `</sup>`, JATS and MathML elements; see [[MarkupElements]])
  *      are removed without a space, so `H<sub>2</sub>O` -> `h2o`; any other `<` or `>` (for
  *      example `P < NP`, whether written as `&lt;` or already decoded) is text, and later becomes
  *      a space as punctuation;
  *   1. the XML entities `&amp;`, `&lt;`, `&gt;`, `&quot;`, `&apos;` and numeric references
  *      (`&#233;`, `&#xE9;`) are decoded;
  *   1. [[TextNormalization.normalize]]: NFKD, diacritic folding, `Locale.ROOT` lowercasing,
  *      hyphens and apostrophes joined, all other punctuation (including DBLP's trailing period) as
  *      spaces.
  */
object Titles:

  /** Words skipped by title-prefix and venue keys (normalized form). */
  val StopWords: Set[String] = Set(
    "a",
    "an",
    "the",
    "of",
    "on",
    "in",
    "for",
    "and",
    "to",
    "with",
    "at",
    "by",
    "from",
    "via",
    "is",
    "are"
  )

  /** Element names (local part, lowercase) that [[stripMarkup]] treats as markup: inline HTML
    * formatting used by DBLP and publishers, JATS inline and block elements used by Crossref and
    * OpenAlex, and MathML presentation elements. Any other `<...>` text is kept.
    */
  val MarkupElements: Set[String] = Set(
    // HTML inline formatting
    "i",
    "b",
    "u",
    "s",
    "em",
    "strong",
    "sub",
    "sup",
    "tt",
    "small",
    "big",
    "span",
    "br",
    "p",
    "font",
    "strike",
    "code",
    "var",
    // JATS
    "italic",
    "bold",
    "sc",
    "scp",
    "underline",
    "monospace",
    "inline-formula",
    "disp-formula",
    "tex-math",
    "title",
    "sec",
    "abstract",
    "styled-content",
    "named-content",
    "ext-link",
    "xref",
    // MathML
    "math",
    "mi",
    "mo",
    "mn",
    "ms",
    "mtext",
    "mrow",
    "msub",
    "msup",
    "msubsup",
    "mfrac",
    "msqrt",
    "mroot",
    "mover",
    "munder",
    "munderover",
    "mstyle",
    "mspace",
    "mfenced",
    "menclose",
    "mtable",
    "mtr",
    "mtd",
    "mpadded",
    "mphantom",
    "mmultiscripts",
    "mprescripts",
    "semantics",
    "annotation",
    "annotation-xml"
  )

  /** A well-formed start, end, or empty element tag: `<` directly followed by an optional `/`, an
    * element name (optionally namespace-prefixed, such as `mml:mi` or `jats:italic`), then only
    * well-formed `name="value"` or `name='value'` attributes, optional whitespace, an optional `/`,
    * and `>`. Text such as `< NP or P >` or `P<NP or P>NP` does not have this shape.
    */
  private val Tag =
    ("""<(/?)(?:[A-Za-z_][\w.\-]*:)?([A-Za-z][\w.\-]*)""" +
      """((?:\s+[A-Za-z_:][\w.:\-]*\s*=\s*(?:"[^"<]*"|'[^'<]*'))*)\s*(/?)>""").r

  private val NumericEntity = "&#(x[0-9a-fA-F]{1,6}|[0-9]{1,7});".r

  /** Decodes the five XML named entities and numeric character references. Unknown or out-of-range
    * references are left as written.
    */
  def decodeEntities(s: String): String =
    val numeric = NumericEntity.replaceAllIn(
      s,
      m =>
        val body = m.group(1)
        val cp =
          if body.startsWith("x") || body.startsWith("X") then Integer.parseInt(body.drop(1), 16)
          else Integer.parseInt(body)
        val text =
          if Character.isValidCodePoint(cp) then new String(Character.toChars(cp)) else m.matched
        scala.util.matching.Regex.quoteReplacement(text)
    )
    numeric
      .replace("&lt;", "<")
      .replace("&gt;", ">")
      .replace("&quot;", "\"")
      .replace("&apos;", "'")
      .replace("&amp;", "&")

  /** Removes markup tags: only well-formed tags of the elements in [[MarkupElements]] (see `Tag`).
    * Every other `<` and `>` is text, so a title such as `Is P < NP or P > NP?` keeps every word.
    * Entities are decoded after tag removal, so an escaped `&lt;i&gt;` in undecoded input stays
    * text rather than becoming a tag.
    *
    * Limit: in input whose entities were already decoded by an XML parser, an escaped tag of a
    * listed element (`&lt;i&gt;` written as text) is indistinguishable from real markup and is
    * removed; only its tag, never the surrounding words, is lost.
    */
  def stripMarkup(s: String): String =
    Tag.replaceAllIn(
      s,
      m =>
        val name = m.group(2).toLowerCase(Locale.ROOT)
        val isEnd = m.group(1).nonEmpty
        val malformed = isEnd && (m.group(3).nonEmpty || m.group(4).nonEmpty)
        if MarkupElements.contains(name) && !malformed then ""
        else scala.util.matching.Regex.quoteReplacement(m.matched)
    )

  /** Normalized title (see the object documentation). */
  def normalize(title: String): String =
    TextNormalization.normalize(decodeEntities(stripMarkup(title)))

  /** Tokens of [[normalize]]. */
  def tokens(title: String): Vector[String] =
    val n = normalize(title)
    if n.isEmpty then Vector.empty else n.split(' ').toVector

  /** The first `n` title tokens that are not stop words, or None when there are none. If every
    * token is a stop word, the first `n` tokens are used instead.
    */
  def prefixTokens(title: String, n: Int): Option[Vector[String]] =
    val all = tokens(title)
    val significant = all.filterNot(StopWords.contains)
    val chosen = (if significant.nonEmpty then significant else all).take(n)
    if chosen.isEmpty then None else Some(chosen)

  /** Normalized venue string, or None when the venue has no letters or digits. */
  def normalizeVenue(venue: String): Option[String] =
    val n = normalize(venue)
    if n.isEmpty then None else Some(n)

  /** Venue key: the first `n` non-stop-word tokens of the normalized venue joined by `_`. */
  def venueKey(venue: String, n: Int): Option[String] =
    prefixTokens(venue, n).map(_.mkString("_"))
