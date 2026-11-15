package scholarchain.entityresolution.text

import java.text.Normalizer
import java.util.Locale

/** Locale-independent text folding shared by name, title, venue, and affiliation normalization.
  *
  * Pure and deterministic: no clock, random value, I/O, or JVM default locale is consulted. Every
  * case conversion uses `Locale.ROOT`, so `I` always lowercases to ASCII `i` (never to the Turkish
  * dotless `ı`), and the dotted capital `İ` folds to `i`.
  *
  * Steps of [[normalize]]:
  *   1. lowercase with `Locale.ROOT`;
  *   1. Unicode NFKD decomposition (compatibility forms such as ligatures `ﬁ` and full-width
  *      letters become their plain letters);
  *   1. removal of every combining mark (`\p{M}`), which folds diacritics (`é` -> `e`);
  *   1. replacement of letters that NFKD does not decompose ([[SpecialFolds]], for example `ß` ->
  *      `ss`, `ø` -> `o`, `ł` -> `l`, dotless `ı` -> `i`);
  *   1. joiner characters ([[isJoiner]]: hyphens and apostrophes) are removed, so `O'Brien` ->
  *      `obrien` and `Tien-Tsin` -> `tientsin`;
  *   1. every other character that is not a letter or digit becomes a space;
  *   1. runs of spaces collapse to one space, and the result is trimmed.
  */
object TextNormalization:

  /** Lowercase letters that NFKD leaves undecomposed, and their ASCII folds. Applied after
    * lowercasing, so only lowercase forms are needed.
    */
  val SpecialFolds: Map[Int, String] = Map(
    'ß'.toInt -> "ss",
    'æ'.toInt -> "ae",
    'œ'.toInt -> "oe",
    'ø'.toInt -> "o",
    'đ'.toInt -> "d",
    'ð'.toInt -> "d",
    'ł'.toInt -> "l",
    'þ'.toInt -> "th",
    'ı'.toInt -> "i",
    'ħ'.toInt -> "h",
    'ŧ'.toInt -> "t"
  )

  /** Hyphens and apostrophes: removed without a space, joining the parts they connect. */
  def isJoiner(cp: Int): Boolean =
    cp == '-' || cp == '‐' || cp == '‑' || cp == '\'' || cp == '’' ||
      cp == 'ʼ' || cp == '`'

  /** Lowercase (`Locale.ROOT`), NFKD, combining marks removed, special letters folded. Keeps
    * punctuation and spacing.
    */
  def foldDiacritics(s: String): String =
    val lowered = s.toLowerCase(Locale.ROOT)
    val decomposed = Normalizer.normalize(lowered, Normalizer.Form.NFKD)
    val sb = new java.lang.StringBuilder(decomposed.length)
    decomposed.codePoints().forEach { cp =>
      if !isCombiningMark(cp) then
        SpecialFolds.get(cp) match
          case Some(rep) => sb.append(rep)
          case None      => sb.appendCodePoint(cp)
    }
    sb.toString

  /** True for Unicode general categories Mn, Mc, and Me (`\p{M}`). */
  def isCombiningMark(cp: Int): Boolean =
    val t = Character.getType(cp)
    t == Character.NON_SPACING_MARK.toInt || t == Character.COMBINING_SPACING_MARK.toInt ||
    t == Character.ENCLOSING_MARK.toInt

  /** Full normalization (see the object documentation). The result contains only letters, digits,
    * and single spaces, and has no leading or trailing space.
    */
  def normalize(s: String): String =
    val folded = foldDiacritics(s)
    val sb = new java.lang.StringBuilder(folded.length)
    var pendingSpace = false
    folded.codePoints().forEach { cp =>
      if Character.isLetterOrDigit(cp) then
        if pendingSpace && sb.length > 0 then sb.append(' ')
        pendingSpace = false
        sb.appendCodePoint(cp)
      else if !isJoiner(cp) then pendingSpace = true
    }
    sb.toString

  /** Tokens of [[normalize]], split on single spaces. Empty input gives no tokens. */
  def tokens(s: String): Vector[String] =
    val n = normalize(s)
    if n.isEmpty then Vector.empty else n.split(' ').toVector

  /** The first code point of a non-empty token, as a string. */
  def firstCodePoint(token: String): String =
    new String(Character.toChars(token.codePointAt(0)))
