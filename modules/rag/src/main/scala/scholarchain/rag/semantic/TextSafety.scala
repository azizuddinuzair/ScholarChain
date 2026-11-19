package scholarchain.rag.semantic

/** Deterministic helpers that turn fact values into rendered text (semantic-templates-v1).
  *
  * Fact strings (titles, names, venue names) are DATA, never instructions. Rendering only copies
  * them after [[clean]] removed every control, line-break, and format character, so a fact string
  * can never start a new line, forge a field label on its own line, or hide text with bidirectional
  * overrides. Numbers are copied with [[num]], which writes the exact value of the fact field and
  * never rounds.
  */
object TextSafety:

  /** Free-text field limits tried in order: a first rendering caps every free-text field at the
    * first value; a rendering that still exceeds the text limit after every list is cut retries
    * with the next, smaller cap. These are characters, never numbers that reach the text.
    */
  val FieldCaps: Vector[Int] = Vector(300, 120, 40)

  /** Ellipsis appended to a shortened free-text field. */
  val Ellipsis: String = "…"

  private def dropped(cp: Int): Boolean =
    Character.getType(cp) == Character.FORMAT // bidi controls, zero-width characters, soft hyphen

  private def blank(cp: Int): Boolean =
    Character.isISOControl(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp) ||
      cp == 0x2028 || cp == 0x2029 || cp == 0x0085

  /** The string with control, line-separator, and other whitespace characters turned into single
    * spaces, format characters removed, and leading and trailing spaces trimmed. Null becomes "".
    */
  def clean(s: String): String =
    if s == null then ""
    else
      val sb = new java.lang.StringBuilder(s.length)
      var pendingSpace = false
      var i = 0
      while i < s.length do
        val cp = s.codePointAt(i)
        i += Character.charCount(cp)
        if blank(cp) then pendingSpace = sb.length > 0
        else if !dropped(cp) then
          if pendingSpace then sb.append(' ')
          pendingSpace = false
          sb.appendCodePoint(cp)
      sb.toString

  /** [[clean]], then at most `max` characters: a longer string is cut at its last space within the
    * limit (or at the limit, never inside a surrogate pair) and ends with [[Ellipsis]].
    */
  def capped(s: String, max: Int): String =
    val c = clean(s)
    if c.length <= max then c
    else
      val room = math.max(1, max - Ellipsis.length)
      var cut = c.lastIndexOf(' ', room)
      if cut < room / 2 then
        cut = room
        if Character.isLowSurrogate(c.charAt(cut)) then cut -= 1
      c.substring(0, cut).stripTrailing + Ellipsis

  /** The exact decimal value of a whole-number fact field. */
  def num(n: Long): String = n.toString

  /** The exact decimal value of a fractional fact field, in plain notation (no exponent, no
    * trailing zeros): `61.0` is written `61`, `0.5` is `0.5`. Never rounds.
    */
  def num(d: Double): String =
    if d.isNaN || d.isInfinite then throw IllegalArgumentException("a fact number must be finite")
    else if d == 0.0 then "0"
    else java.math.BigDecimal(java.lang.Double.toString(d)).stripTrailingZeros.toPlainString
