package scholarchain.entityresolution.adjudication

/** A parsed JSON value. Object members keep their order; numbers keep their source text. */
enum JValue:
  case JNull
  case JBool(value: Boolean)
  case JNum(text: String, value: BigDecimal)
  case JStr(value: String)
  case JArr(items: Vector[JValue])
  case JObj(members: Vector[(String, JValue)])

/** A strict RFC 8259 JSON parser for LLM adjudication responses. Pure and deterministic.
  *
  * Stricter than general-purpose parsers, on purpose: the whole input must be exactly one JSON
  * value, with only JSON whitespace (space, tab, line feed, carriage return) around it; duplicate
  * object keys are refused (a general parser silently keeps one of them); raw control characters
  * inside strings, invalid escapes, and unpaired surrogates are refused; numbers follow the JSON
  * grammar exactly (no leading `+`, no leading zeros, no `NaN` or `Infinity`); nesting deeper than
  * [[MaxDepth]] and inputs longer than [[MaxChars]] are refused. A code fence, a prose preamble, or
  * a second value after the first is malformed.
  */
object StrictJson:

  val MaxDepth = 8
  val MaxChars = 8192

  final case class ParseError(offset: Int, message: String)

  def parse(text: String): Either[ParseError, JValue] =
    if text == null then Left(ParseError(0, "no input"))
    else if text.length > MaxChars then
      Left(ParseError(MaxChars, s"input longer than $MaxChars characters"))
    else
      val p = new Parser(text)
      try
        p.skipWs()
        val v = p.value(0)
        p.skipWs()
        if p.pos != text.length then Left(ParseError(p.pos, "unexpected content after the value"))
        else Right(v)
      catch case e: Parser.Fail => Left(ParseError(e.offset, e.msg))

  private object Parser:
    final class Fail(val offset: Int, val msg: String)
        extends RuntimeException(msg, null, false, false)

  private final class Parser(s: String):
    var pos = 0

    private def fail(msg: String): Nothing = throw new Parser.Fail(pos, msg)

    def skipWs(): Unit =
      while pos < s.length && (s.charAt(pos) == ' ' || s.charAt(pos) == '\t' ||
          s.charAt(pos) == '\n' || s.charAt(pos) == '\r')
      do pos += 1

    private def expect(lit: String): Unit =
      if s.startsWith(lit, pos) then pos += lit.length else fail(s"expected '$lit'")

    /** Parses one value; `depth` is the number of enclosing arrays and objects. */
    def value(depth: Int): JValue =
      if pos >= s.length then fail("unexpected end of input")
      s.charAt(pos) match
        case '{'                                     => obj(depth + 1)
        case '['                                     => arr(depth + 1)
        case '"'                                     => JValue.JStr(str())
        case 't'                                     => expect("true"); JValue.JBool(true)
        case 'f'                                     => expect("false"); JValue.JBool(false)
        case 'n'                                     => expect("null"); JValue.JNull
        case c if c == '-' || (c >= '0' && c <= '9') => num()
        case c => fail(s"unexpected character '${printable(c)}'")

    private def printable(c: Char): String =
      if c < 0x20 || c > 0x7e then f"\\u${c.toInt}%04x" else c.toString

    private def tooDeep(depth: Int): Unit =
      if depth > MaxDepth then fail(s"nesting deeper than $MaxDepth")

    private def obj(depth: Int): JValue =
      tooDeep(depth)
      pos += 1
      skipWs()
      val members = Vector.newBuilder[(String, JValue)]
      val seen = scala.collection.mutable.HashSet.empty[String]
      if pos < s.length && s.charAt(pos) == '}' then
        pos += 1
        JValue.JObj(Vector.empty)
      else
        var done = false
        while !done do
          skipWs()
          if pos >= s.length || s.charAt(pos) != '"' then fail("expected an object key")
          val keyAt = pos
          val k = str()
          if !seen.add(k) then throw new Parser.Fail(keyAt, s"duplicate key '$k'")
          skipWs()
          expect(":")
          skipWs()
          members += k -> value(depth)
          skipWs()
          if pos < s.length && s.charAt(pos) == ',' then pos += 1
          else if pos < s.length && s.charAt(pos) == '}' then
            pos += 1
            done = true
          else fail("expected ',' or '}'")
        JValue.JObj(members.result())

    private def arr(depth: Int): JValue =
      tooDeep(depth)
      pos += 1
      skipWs()
      val items = Vector.newBuilder[JValue]
      if pos < s.length && s.charAt(pos) == ']' then
        pos += 1
        JValue.JArr(Vector.empty)
      else
        var done = false
        while !done do
          skipWs()
          items += value(depth)
          skipWs()
          if pos < s.length && s.charAt(pos) == ',' then pos += 1
          else if pos < s.length && s.charAt(pos) == ']' then
            pos += 1
            done = true
          else fail("expected ',' or ']'")
        JValue.JArr(items.result())

    private def hex4(): Int =
      if pos + 4 > s.length then fail("truncated \\u escape")
      var v = 0
      for i <- 0 until 4 do
        val d = Character.digit(s.charAt(pos + i), 16)
        if d < 0 then fail("invalid \\u escape")
        v = v * 16 + d
      pos += 4
      v

    def str(): String =
      pos += 1
      val sb = new java.lang.StringBuilder
      var done = false
      while !done do
        if pos >= s.length then fail("unterminated string")
        val c = s.charAt(pos)
        if c == '"' then
          pos += 1
          done = true
        else if c == '\\' then
          pos += 1
          if pos >= s.length then fail("unterminated escape")
          s.charAt(pos) match
            case '"'  => sb.append('"'); pos += 1
            case '\\' => sb.append('\\'); pos += 1
            case '/'  => sb.append('/'); pos += 1
            case 'b'  => sb.append('\b'); pos += 1
            case 'f'  => sb.append('\f'); pos += 1
            case 'n'  => sb.append('\n'); pos += 1
            case 'r'  => sb.append('\r'); pos += 1
            case 't'  => sb.append('\t'); pos += 1
            case 'u'  =>
              pos += 1
              val u = hex4()
              if Character.isHighSurrogate(u.toChar) then
                if !s.startsWith("\\u", pos) then fail("unpaired surrogate escape")
                pos += 2
                val low = hex4()
                if !Character.isLowSurrogate(low.toChar) then fail("unpaired surrogate escape")
                sb.append(u.toChar).append(low.toChar)
              else if Character.isLowSurrogate(u.toChar) then fail("unpaired surrogate escape")
              else sb.append(u.toChar)
            case other => fail(s"invalid escape '\\${printable(other)}'")
        else if c < 0x20 then fail("raw control character in string")
        else if Character.isHighSurrogate(c) then
          if pos + 1 >= s.length || !Character.isLowSurrogate(s.charAt(pos + 1)) then
            fail("unpaired surrogate")
          sb.append(c).append(s.charAt(pos + 1))
          pos += 2
        else if Character.isLowSurrogate(c) then fail("unpaired surrogate")
        else
          sb.append(c)
          pos += 1
      sb.toString

    private def digits(): Int =
      val start = pos
      while pos < s.length && s.charAt(pos) >= '0' && s.charAt(pos) <= '9' do pos += 1
      pos - start

    private def num(): JValue =
      val start = pos
      if s.charAt(pos) == '-' then pos += 1
      if pos >= s.length then fail("truncated number")
      if s.charAt(pos) == '0' then pos += 1
      else if digits() == 0 then fail("invalid number")
      if pos < s.length && s.charAt(pos) == '.' then
        pos += 1
        if digits() == 0 then fail("invalid number: no digit after '.'")
      if pos < s.length && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E') then
        pos += 1
        if pos < s.length && (s.charAt(pos) == '+' || s.charAt(pos) == '-') then pos += 1
        if digits() == 0 then fail("invalid number: no exponent digit")
      if pos < s.length && s.charAt(pos) >= '0' && s.charAt(pos) <= '9' then
        fail("invalid number: leading zero")
      val text = s.substring(start, pos)
      val big =
        try BigDecimal(text)
        catch case _: NumberFormatException => fail("number out of range")
      JValue.JNum(text, big)
