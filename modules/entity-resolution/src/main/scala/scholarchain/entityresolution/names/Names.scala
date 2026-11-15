package scholarchain.entityresolution.names

import scholarchain.entityresolution.text.TextNormalization

/** A person name split into normalized given and family tokens.
  *
  * @param givenTokens
  *   normalized given-name tokens in source order (initials are single-letter tokens).
  * @param familyTokens
  *   normalized family-name tokens, including leading particles such as `van` or `de`.
  * @param dblpSuffix
  *   DBLP homonym number (for example `0001`) when the raw name ended with one.
  */
final case class ParsedName(
    givenTokens: Vector[String],
    familyTokens: Vector[String],
    dblpSuffix: Option[String]
):
  /** Normalized full name in `given family` order, without the DBLP suffix. */
  def normalized: String = (givenTokens ++ familyTokens).mkString(" ")

  /** Family name for blocking: family tokens without particles, concatenated with no separator
    * (`van der Berg` -> `berg`, `Garcia-Molina` -> `garciamolina`). If every family token is a
    * particle (for example the surname `Le`), the tokens are kept.
    */
  def familyKey: String =
    val core = familyTokens.filterNot(Names.Particles.contains)
    (if core.isEmpty then familyTokens else core).mkString

  /** First code point of the first given token, when there is a given name. */
  def firstInitial: Option[String] =
    givenTokens.headOption.map(TextNormalization.firstCodePoint)

  /** First code point of every given token. */
  def initials: Vector[String] = givenTokens.map(TextNormalization.firstCodePoint)

  /** True when a family name was found. */
  def hasFamily: Boolean = familyKey.nonEmpty

/** Person-name normalization (entity-resolution policy, formula version 1).
  *
  * Rules, applied in order:
  *   1. A trailing DBLP homonym number (whitespace then exactly four digits, for example `Manish
  *      Singh 0001`) is removed and kept as [[ParsedName.dblpSuffix]].
  *   1. Name order: if the remaining text has a comma, it is `Family, Given` (comma parts that are
  *      only a generational suffix such as `Jr.` are dropped first; with more than two remaining
  *      parts, the first is the family name and the rest the given names). Otherwise it is `Given
  *      Family`: the last token is the family name, and particles directly before it
  *      ([[Particles]]) join the family name when at least one given token stays before them.
  *   1. Each part is normalized by [[TextNormalization.normalize]] (NFKD, diacritic folding,
  *      `Locale.ROOT` lowercasing, hyphens and apostrophes joined, other punctuation as spaces), so
  *      `J.K.` gives the initials `j` and `k`.
  *   1. Trailing generational suffixes ([[GenerationalSuffixes]]) are removed from the token list.
  */
object Names:

  /** Family-name particles. They stay in [[ParsedName.family]] and are dropped from the blocking
    * family key.
    */
  val Particles: Set[String] = Set(
    "van",
    "von",
    "der",
    "den",
    "de",
    "del",
    "della",
    "di",
    "da",
    "dos",
    "das",
    "du",
    "la",
    "le",
    "ten",
    "ter",
    "zu",
    "vom"
  )

  /** Generational suffixes removed from names (normalized form). */
  val GenerationalSuffixes: Set[String] = Set("jr", "sr", "ii", "iii", "iv")

  private val DblpSuffix = raw"^(.*\S)\s+(\d{4})$$".r

  /** Splits off a DBLP homonym number: `Manish Singh 0001` -> (`Manish Singh`, Some(`0001`)). */
  def stripDblpSuffix(raw: String): (String, Option[String]) =
    raw.trim match
      case DblpSuffix(base, n) => (base, Some(n))
      case other               => (other, None)

  private def dropSuffixes(tokens: Vector[String]): Vector[String] =
    tokens.reverse.dropWhile(GenerationalSuffixes.contains).reverse

  private def isSuffixPart(part: String): Boolean =
    val t = TextNormalization.tokens(part)
    t.nonEmpty && t.forall(GenerationalSuffixes.contains)

  /** Parses a raw name. Never fails: a name with no letters or digits gives empty token lists. */
  def parse(raw: String): ParsedName =
    val (base, suffix) = stripDblpSuffix(raw)
    val commaParts = base.split(',').toVector.filterNot(isSuffixPart)
    val nonBlank = commaParts.filter(p => TextNormalization.tokens(p).nonEmpty)
    if base.contains(',') && nonBlank.size >= 2 then
      val family = dropSuffixes(TextNormalization.tokens(nonBlank.head))
      val givenPart = dropSuffixes(nonBlank.tail.flatMap(TextNormalization.tokens))
      ParsedName(givenPart, family, suffix)
    else
      val tokens = dropSuffixes(nonBlank.flatMap(TextNormalization.tokens))
      if tokens.isEmpty then ParsedName(Vector.empty, Vector.empty, suffix)
      else
        val last = tokens.size - 1
        var start = last
        while start - 1 >= 1 && Particles.contains(tokens(start - 1)) do start -= 1
        ParsedName(tokens.take(start), tokens.drop(start), suffix)

  /** Normalized full name for `AuthorMention.normalizedName`: [[ParsedName.normalized]]. */
  def normalizedName(raw: String): String = parse(raw).normalized

  /** Researcher name key `family|initial` (initial `-` when there is no given name), or None when
    * the name has no family name.
    */
  def nameKey(raw: String): Option[String] = nameKey(parse(raw))

  def nameKey(p: ParsedName): Option[String] =
    if !p.hasFamily then None else Some(s"${p.familyKey}|${p.firstInitial.getOrElse("-")}")

  /** Given-name compatibility: true when either side has no given name, or when every aligned
    * position (up to the shorter list) has equal tokens or a single-letter initial that starts the
    * other token (`m` ~ `manish`; `manish` !~ `mahesh`).
    */
  def givenNamesCompatible(a: ParsedName, b: ParsedName): Boolean =
    a.givenTokens.zip(b.givenTokens).forall { (x, y) =>
      x == y ||
      (x.codePointCount(0, x.length) == 1 && y.startsWith(x)) ||
      (y.codePointCount(0, y.length) == 1 && x.startsWith(y))
    }
