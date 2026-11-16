package scholarchain.hadoop.common

/** Nesting-depth limit of one source record (Phase 4 review Q1). A record nested deeper than
  * [[MaxDepth]] (XML elements in a DBLP record or an ORCID file, JSON arrays and objects in a
  * source line) is rejected as malformed before any recursive code sees it, so a pathological
  * record becomes a reject, never a `StackOverflowError` that stops the task.
  *
  * The limit is a structural safety bound, not a matching or policy threshold: real records nest
  * far less (a DBLP record is at most about 5 levels deep, with inline title markup; OpenAlex,
  * Crossref, and ORCID records stay below 20).
  */
object NestingLimits:
  /** Deepest accepted nesting (the record element, or the outermost JSON value, is level 1). */
  val MaxDepth: Int = 256

  /** The detail text of a reject for a record nested deeper than [[MaxDepth]]. */
  val TooDeep: String = s"nesting depth exceeds the limit of $MaxDepth levels"

  /** The JSON array and object nesting depth of `text`, counted outside string literals (with
    * backslash escapes), up to `limit + 1`: scanning stops as soon as the depth passes `limit`.
    * Malformed JSON is measured as far as it goes; the parser reports its other errors.
    */
  def jsonDepth(text: String, limit: Int = MaxDepth): Int =
    var depth = 0
    var max = 0
    var inString = false
    var escaped = false
    var i = 0
    while i < text.length && max <= limit do
      val c = text.charAt(i)
      if inString then
        if escaped then escaped = false
        else if c == '\\' then escaped = true
        else if c == '"' then inString = false
      else if c == '"' then inString = true
      else if c == '[' || c == '{' then
        depth += 1
        if depth > max then max = depth
      else if (c == ']' || c == '}') && depth > 0 then depth -= 1
      i += 1
    max

  /** True when `text` nests JSON arrays and objects deeper than [[MaxDepth]]. */
  def jsonTooDeep(text: String): Boolean = jsonDepth(text) > MaxDepth
