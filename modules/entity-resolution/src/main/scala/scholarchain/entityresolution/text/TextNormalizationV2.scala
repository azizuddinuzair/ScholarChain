package scholarchain.entityresolution.text

/** Text normalization, formula version 2 ([[Version]]), for the decision features (feature set
  * `mf-v3`) and the adjudication prompt. It is a new function next to [[TextNormalization]]:
  * version 1 stays byte-for-byte unchanged because `modules/hadoop` calls it (blocking keys and the
  * `mf-v2` candidate features).
  *
  * Differences from version 1:
  *   1. Unicode format characters (general category Cf: soft hyphen U+00AD, zero-width space
  *      U+200B, zero-width non-joiner and joiner U+200C and U+200D, word joiner U+2060, byte-order
  *      mark U+FEFF, and the others) are removed without a space before any other step. Version 1
  *      turns them into spaces, so `Gar<U+00AD>cia` became `gar cia`; version 2 gives `garcia`.
  *   1. More apostrophe-like characters join the parts they connect ([[isJoinerV2]]): the left
  *      single quotation mark U+2018, the prime U+2032, and the modifier letter turned comma U+02BB
  *      (okina), in addition to the version 1 joiners. Joiners are checked before letters, so the
  *      modifier letters U+02BB and U+02BC join (version 1 keeps U+02BC as a letter).
  *   1. Every other step is the version 1 step: `Locale.ROOT` lowercasing, NFKD, removal of
  *      combining marks, the special letter folds, punctuation and every Unicode whitespace or
  *      control character as a single space, trimmed.
  */
object TextNormalizationV2:

  /** Formula version of this normalization. */
  val Version = "norm-v2"

  /** True for Unicode general category Cf (format characters). */
  def isFormat(cp: Int): Boolean = Character.getType(cp) == Character.FORMAT.toInt

  /** Version 1 joiners plus U+2018, U+2032, and U+02BB. */
  def isJoinerV2(cp: Int): Boolean =
    TextNormalization.isJoiner(cp) || cp == 0x2018 || cp == 0x2032 || cp == 0x02bb

  /** `s` without its format characters (Cf). Nothing else changes. */
  def stripFormat(s: String): String =
    val sb = new java.lang.StringBuilder(s.length)
    s.codePoints().forEach(cp => if !isFormat(cp) then sb.appendCodePoint(cp))
    sb.toString

  /** Full version 2 normalization: only letters, digits, and single spaces remain. */
  def normalize(s: String): String =
    val folded = TextNormalization.foldDiacritics(stripFormat(s))
    val sb = new java.lang.StringBuilder(folded.length)
    var pendingSpace = false
    folded.codePoints().forEach { cp =>
      // Joiners are checked first: U+02BB and U+02BC are modifier letters (Lm), which version 1
      // keeps as letters.
      if isJoinerV2(cp) then ()
      else if Character.isLetterOrDigit(cp) then
        if pendingSpace && sb.length > 0 then sb.append(' ')
        pendingSpace = false
        sb.appendCodePoint(cp)
      else pendingSpace = true
    }
    sb.toString

  /** Tokens of [[normalize]]. Empty input gives no tokens. */
  def tokens(s: String): Vector[String] =
    val n = normalize(s)
    if n.isEmpty then Vector.empty else n.split(' ').toVector
