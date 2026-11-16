package scholarchain.entityresolution.titles

import scholarchain.entityresolution.text.TextNormalizationV2

/** Title and venue normalization, formula version 2, for the decision features (feature set
  * `mf-v3`) and the adjudication prompt. [[Titles]] (version 1) stays byte-for-byte unchanged
  * because `modules/hadoop` calls it.
  *
  * [[normalize]]:
  *   1. [[Titles.stripMarkup]] and [[Titles.decodeEntities]], as in version 1 (HTML, JATS, and
  *      MathML markup; XML entities).
  *   1. TeX markup ([[stripTex]]): `$` math delimiters and braces are removed; the formatting
  *      commands in [[TexFormattingCommands]] (`\textit`, `\emph`, `\mathrm`, ...) are removed and
  *      keep their argument; any other command keeps its name as a word (`$\alpha$-stable` gives
  *      `alpha stable`); an escaped character (`\&`, `\%`, `\_`) becomes that character.
  *   1. [[TextNormalizationV2.normalize]] (format characters removed, more apostrophe joiners).
  */
object TitlesV2:

  /** Formula version of this normalization. */
  val Version = "title-v2"

  /** TeX commands that only format their argument. */
  val TexFormattingCommands: Set[String] = Set(
    "textit",
    "textbf",
    "textsc",
    "texttt",
    "textrm",
    "textsf",
    "emph",
    "text",
    "mathrm",
    "mathbf",
    "mathit",
    "mathcal",
    "mathbb",
    "mathsf",
    "mathtt",
    "boldsymbol",
    "mbox",
    "it",
    "bf",
    "rm",
    "sc",
    "tt",
    "em"
  )

  private val Command = raw"\\([A-Za-z]+)\*?".r
  private val EscapedChar = raw"\\([^A-Za-z\s])".r

  /** Removes TeX markup (see the object documentation). Text without a backslash, `$`, or brace is
    * returned unchanged.
    */
  def stripTex(s: String): String =
    val commands = Command.replaceAllIn(
      s,
      m =>
        val name = m.group(1)
        if TexFormattingCommands.contains(name) then ""
        else scala.util.matching.Regex.quoteReplacement(s" $name ")
    )
    val escapes = EscapedChar.replaceAllIn(
      commands,
      m => scala.util.matching.Regex.quoteReplacement(m.group(1))
    )
    escapes.replace("$", "").replace("{", "").replace("}", "")

  /** Normalized title (see the object documentation). */
  def normalize(title: String): String =
    TextNormalizationV2.normalize(stripTex(Titles.decodeEntities(Titles.stripMarkup(title))))

  /** Tokens of [[normalize]]. */
  def tokens(title: String): Vector[String] =
    val n = normalize(title)
    if n.isEmpty then Vector.empty else n.split(' ').toVector

  /** Venue tokens for venue compatibility: [[tokens]] without [[Titles.StopWords]] and without
    * tokens made only of digits (years, volume numbers, edition numbers).
    */
  def venueTokens(venue: String): Set[String] =
    tokens(venue).filterNot(t => Titles.StopWords.contains(t) || t.forall(_.isDigit)).toSet
