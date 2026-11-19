package scholarchain.rag.semantic

/** Checks that every number in a rendered text is copied from its fact row.
  *
  * A token is a whitespace-separated piece of the text with surrounding punctuation removed. Every
  * token that contains a digit must either be a plain decimal number whose value equals a JSON
  * number of the row (or that is a whole word of a row string, such as a number in a title), or a
  * non-plain token that occurs inside a (cleaned) JSON string of the row (identifiers such as
  * `orcid:0000-0002-1825-0097` or `y2021-2025`, and digits inside titles and names). Any other
  * digit-bearing token is reported: it would be a number the template computed or invented.
  */
object RenderAudit:
  private val Plain = "-?[0-9]+(\\.[0-9]+)?".r
  private val Edge = "()[]{},;:.\"'…"

  private def strip(t: String): String =
    var a = 0
    var b = t.length
    while a < b && Edge.indexOf(t.charAt(a)) >= 0 do a += 1
    while b > a && Edge.indexOf(t.charAt(b - 1)) >= 0 do b -= 1
    t.substring(a, b)

  private def collect(
      v: ujson.Value,
      nums: collection.mutable.Set[Double],
      strs: collection.mutable.Buffer[String]
  ): Unit =
    v match
      case ujson.Num(d)  => nums += d
      case ujson.Str(s)  => strs += TextSafety.clean(s)
      case ujson.Arr(xs) => xs.foreach(collect(_, nums, strs))
      case ujson.Obj(kv) => kv.valuesIterator.foreach(collect(_, nums, strs))
      case _             => ()

  /** The digit-bearing tokens of `text` that are not copied from `row` (empty when the text is
    * clean).
    */
  def unsupportedTokens(text: String, row: ujson.Value): Vector[String] =
    val nums = collection.mutable.HashSet.empty[Double]
    val strs = collection.mutable.ArrayBuffer.empty[String]
    collect(row, nums, strs)
    // A plain number must equal a row number, or be a whole word of a row string (a number in a
    // title); a substring match would let a computed "2" hide inside any identifier.
    lazy val words: Set[String] = strs.iterator.flatMap(_.split(" ").iterator.map(strip)).toSet
    text
      .split("\\s+")
      .iterator
      .map(strip)
      .filter(_.exists(_.isDigit))
      .filterNot { t =>
        if Plain.matches(t) then t.toDoubleOption.exists(nums.contains) || words.contains(t)
        else strs.exists(_.contains(t))
      }
      .toVector
