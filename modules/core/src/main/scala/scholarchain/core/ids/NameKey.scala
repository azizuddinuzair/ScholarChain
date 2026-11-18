package scholarchain.core.ids

import java.text.Normalizer
import java.util.Locale

/** Name keys (name-key-v1): the normalized lookup key of a person name, used for the Neptune
  * `Researcher.nameKeys` property (neptune-load-v1) and for name lookup (Neptune template T2).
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
  * never contains `;` (the Neptune `String[]` delimiter) or a double quote. A name with no letter
  * or digit gives the empty string. The function is pure and deterministic, and it is not
  * entity-resolution matching policy: it only builds lookup keys, and every candidate it finds is
  * returned with its merge and identity status.
  */
object NameKey:
  val Version: String = "name-key-v1"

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
