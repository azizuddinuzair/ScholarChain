package scholarchain.core.ids

import java.text.Normalizer
import java.util.Locale

/** Name keys (name-key-v1): the normalized lookup key of a person name, used for the Neptune
  * `Researcher.nameKeys` property (neptune-load-v2) and for name lookup (Neptune template T2).
  *
  * `normalize(name)` applies these steps, in this order:
  *   1. Unicode NFKD (compatibility decomposition: full-width letters become ASCII, ligatures
  *      split).
  *   2. Every combining mark (general categories Mn, Mc, Me) is removed, so diacritics disappear.
  *   3. Lower case with `Locale.ROOT` (never the JVM default locale), then steps 1 and 2 again, so
  *      a lower-case mapping that yields a decomposable letter is also stripped.
  *   4. Letters that carry a diacritic but have no Unicode decomposition are folded by a fixed
  *      table: `ø`->`o`, `ł`->`l`, `đ`->`d`, `ð`->`d`, `ħ`->`h`, `ŧ`->`t`, `ı`->`i`, `ŀ`->`l`,
  *      `ß`->`ss`, `æ`->`ae`, `œ`->`oe`, `þ`->`th`.
  *   5. Apostrophes (U+0027, U+2018, U+2019, U+02BC, U+0060, U+00B4, U+2032) and format characters
  *      (category Cf, for example zero-width joiners) are deleted, so `O'Brien` gives `obrien`.
  *   6. Every other code point that is not a letter or a decimal digit (punctuation such as `-`,
  *      `,`, `.`, `;`, symbols, whitespace, control characters) becomes one space.
  *   7. Runs of spaces collapse to one space, and leading and trailing spaces are removed.
  *   8. A trailing DBLP homonym number (one space, then exactly four ASCII digits, at the end) is
  *      removed once, so `Wei Wang 0001` and `Wei Wang` share the key `wei wang`.
  *
  * The result contains only letters, decimal digits, and single inner spaces; in particular it
  * never contains `;` ([[ListDelimiter]]) or a double quote. A name with no letter or digit gives
  * the empty string. The function is pure and deterministic, and it is not entity-resolution
  * matching policy: it only builds lookup keys, and every candidate it finds is returned with its
  * merge and identity status.
  *
  * Name-key list (neptune-load-v2, `Researcher.nameKeys`): the openCypher bulk loader rejects
  * array-typed columns, so a researcher's name keys are stored as one `String`: the keys joined by
  * [[ListDelimiter]] (`;`), in the order given (the [[keysOf]] order: distinct, sorted), with no
  * leading, trailing, or doubled delimiter and no whitespace around it. Example: the keys
  * `josiah carberry` and `j carberry` are stored as `j carberry;josiah carberry`. [[encodeList]]
  * and [[decodeList]] are the pure encode/decode pair; `decodeList(encodeList(ks)) == Right(ks)`
  * for every list `encodeList` accepts. A name key can never contain `;` (step 6 above), so the
  * delimiter is unambiguous. An exact key `k` is in a stored list `s` exactly when `s == k`, or `s`
  * starts with `k + ";"`, or ends with `";" + k`, or contains `";" + k + ";"`.
  */
object NameKey:
  val Version: String = "name-key-v1"

  /** Delimiter of the name-key list string (never part of a name key). */
  val ListDelimiter: String = ";"

  /** Joins `keys` into one name-key list string. Left when the list is empty (an empty list is
    * written as an absent property), or an element is null, empty, or contains [[ListDelimiter]].
    */
  def encodeList(keys: Seq[String]): Either[String, String] =
    if keys == null || keys.isEmpty then Left("an empty name-key list is written as absent")
    else if keys.exists(k => k == null || k.isEmpty || k.contains(ListDelimiter)) then
      Left(s"name-key list elements must be non-empty and contain no '$ListDelimiter'")
    else Right(keys.mkString(ListDelimiter))

  /** Splits a name-key list string written by [[encodeList]]. Left when the text is null or empty,
    * or any element is empty (a leading, trailing, or doubled delimiter).
    */
  def decodeList(text: String): Either[String, Vector[String]] =
    if text == null || text.isEmpty then Left("a name-key list string must not be empty")
    else
      val parts = text.split(java.util.regex.Pattern.quote(ListDelimiter), -1).toVector
      if parts.exists(_.isEmpty) then
        Left(
          s"name-key list '$text' has an empty element (leading, trailing, or doubled '$ListDelimiter')"
        )
      else Right(parts)

  private val Folds: Map[Int, String] = Map(
    'ø'.toInt -> "o",
    'ł'.toInt -> "l",
    'đ'.toInt -> "d",
    'ð'.toInt -> "d",
    'ħ'.toInt -> "h",
    'ŧ'.toInt -> "t",
    'ı'.toInt -> "i",
    'ŀ'.toInt -> "l",
    'ß'.toInt -> "ss",
    'æ'.toInt -> "ae",
    'œ'.toInt -> "oe",
    'þ'.toInt -> "th"
  )

  private val Apostrophes: Set[Int] =
    Set('\'', '‘', '’', 'ʼ', '`', '´', '′').map(_.toInt)

  private val TrailingHomonym = "^(.*\\S) [0-9]{4}$".r

  private def isMark(cp: Int): Boolean =
    val t = Character.getType(cp)
    t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK ||
    t == Character.ENCLOSING_MARK

  private def decomposeWithoutMarks(s: String): String =
    val sb = new java.lang.StringBuilder(s.length)
    Normalizer
      .normalize(s, Normalizer.Form.NFKD)
      .codePoints()
      .forEach(cp => if !isMark(cp) then sb.appendCodePoint(cp))
    sb.toString

  /** The name key of `name` (empty for null, blank, or letterless input). */
  def normalize(name: String): String =
    if name == null then ""
    else
      val lowered = decomposeWithoutMarks(decomposeWithoutMarks(name).toLowerCase(Locale.ROOT))
      val sb = new java.lang.StringBuilder(lowered.length)
      lowered.codePoints().forEach { cp =>
        if Apostrophes.contains(cp) || Character.getType(cp) == Character.FORMAT then ()
        else
          Folds.get(cp) match
            case Some(f) => sb.append(f)
            case None    =>
              if Character.isLetter(cp) || Character.isDigit(cp) then sb.appendCodePoint(cp)
              else sb.append(' ')
      }
      val collapsed = sb.toString.split(' ').iterator.filter(_.nonEmpty).mkString(" ")
      collapsed match
        case TrailingHomonym(base) => base
        case other                 => other

  /** Distinct non-empty name keys of `names`, sorted ascending (`String.compareTo`). */
  def keysOf(names: Seq[String]): Vector[String] =
    names.iterator.map(normalize).filter(_.nonEmpty).toVector.distinct.sorted
