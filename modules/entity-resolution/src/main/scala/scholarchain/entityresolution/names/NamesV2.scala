package scholarchain.entityresolution.names

import scholarchain.entityresolution.text.TextNormalizationV2

/** Person-name normalization, formula version 2, for the decision features (feature set `mf-v3`)
  * and the adjudication prompt. [[Names]] (version 1) stays byte-for-byte unchanged because
  * `modules/hadoop` calls it.
  *
  * Version 2 rewrites the raw name, then parses the result with [[Names.parse]]:
  *   1. Format characters (Cf, such as the soft hyphen and zero-width space) are removed, and every
  *      non-ASCII joiner of [[TextNormalizationV2]] (Unicode hyphens and apostrophe-like characters
  *      such as U+2018, U+2032, U+02BB) becomes an ASCII apostrophe, so `O‘Brien` gives the family
  *      name `obrien`.
  *   1. The DBLP homonym number is split off first and re-attached after the rewrite.
  *   1. Name order, upper-case family first: without a comma, when the first whitespace token is
  *      written entirely in upper-case letters, has at least [[MinUpperFamilyLetters]] letters, and
  *      the name is not written entirely in upper case, the name is read as `FAMILY Given` (`WANG
  *      Wei` is `Wei Wang`; `SARTRE Jean-Paul` is `Jean-Paul Sartre`).
  *   1. Initials: a given-name token of two or three upper-case letters with no vowel (`a e i o u
  *      y`), in a name not written entirely in upper case, is a run of initials (`JP Sartre` gives
  *      the given tokens `j`, `p`). A token with a vowel (`LI`, `AJ`) is kept as a word, because it
  *      may be a name.
  *   1. [[Names.parse]] then applies the version 1 comma rule, particles, generational suffixes,
  *      and token normalization to the rewritten text.
  *
  * Known limit: a short upper-case family name written first (`LI Wei`) is not recognized as
  * family-first, because it cannot be told apart from initials or a given name.
  */
object NamesV2:

  /** Formula version of this normalization. */
  val Version = "name-v2"

  /** Shortest upper-case first token read as a family name written first. */
  val MinUpperFamilyLetters = 4

  private val Vowels = Set('a', 'e', 'i', 'o', 'u', 'y')

  private def letters(token: String): String =
    val sb = new java.lang.StringBuilder
    token.codePoints().forEach(cp => if Character.isLetter(cp) then sb.appendCodePoint(cp))
    sb.toString

  private def isUpperWord(token: String): Boolean =
    val l = letters(token)
    l.nonEmpty && l.codePoints().allMatch(cp => Character.isUpperCase(cp))

  private def hasLowerLetter(s: String): Boolean =
    s.codePoints().anyMatch(cp => Character.isLowerCase(cp))

  /** Format characters removed, and every non-ASCII version 2 joiner (hyphens and apostrophe-like
    * characters, including U+2018, U+2032, U+02BB, and U+02BC, which version 1 keeps as letters or
    * turns into spaces) written as an ASCII apostrophe, which version 1 joins.
    */
  private def joinersToApostrophe(raw: String): String =
    val sb = new java.lang.StringBuilder(raw.length)
    TextNormalizationV2
      .stripFormat(raw)
      .codePoints()
      .forEach(cp =>
        if TextNormalizationV2.isJoinerV2(cp) && cp > 0x7f then sb.append('\'')
        else sb.appendCodePoint(cp)
      )
    sb.toString

  /** True for a token of two or three upper-case ASCII letters with no vowel, such as `JP`. */
  def isInitialRun(token: String): Boolean =
    token.length >= 2 && token.length <= 3 && token.forall(c => c >= 'A' && c <= 'Z') &&
      !token.exists(c => Vowels.contains(c.toLower))

  private def splitInitials(tokens: Vector[String], mixedCase: Boolean): Vector[String] =
    if !mixedCase then tokens
    else tokens.flatMap(t => if isInitialRun(t) then t.map(c => s"$c.").toVector else Vector(t))

  /** The raw name rewritten into a form [[Names.parse]] reads with version 2 meaning. */
  def rewrite(raw: String): String =
    val (base, suffix) = Names.stripDblpSuffix(joinersToApostrophe(raw))
    val mixedCase = hasLowerLetter(base)
    val rewritten =
      if base.contains(',') then
        val i = base.indexOf(',')
        val family = base.substring(0, i)
        val givenPart = base.substring(i + 1).trim.split("\\s+").toVector.filter(_.nonEmpty)
        s"$family, ${splitInitials(givenPart, mixedCase).mkString(" ")}"
      else
        val tokens = base.trim.split("\\s+").toVector.filter(_.nonEmpty)
        val familyFirst = tokens.size >= 2 && mixedCase && isUpperWord(tokens.head) &&
          letters(tokens.head).codePointCount(0, letters(tokens.head).length) >=
          MinUpperFamilyLetters
        if familyFirst then
          s"${tokens.head}, ${splitInitials(tokens.tail, mixedCase).mkString(" ")}"
        else if tokens.size >= 2 then
          (splitInitials(tokens.init, mixedCase) :+ tokens.last).mkString(" ")
        else tokens.mkString(" ")
    suffix.fold(rewritten)(n => s"$rewritten $n")

  /** Parses a raw name with the version 2 rules. Never fails. */
  def parse(raw: String): ParsedName = Names.parse(rewrite(raw))

  /** Researcher name key `family|initial` under the version 2 rules (see [[Names.nameKey]]). */
  def nameKey(raw: String): Option[String] = Names.nameKey(parse(raw))
