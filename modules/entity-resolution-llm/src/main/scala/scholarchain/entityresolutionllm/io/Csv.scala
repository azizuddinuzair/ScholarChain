package scholarchain.entityresolutionllm.io

/** RFC 4180 CSV rendering for the review queue files (UTF-8, `\n` line ends).
  *
  * Every cell is quoted when it contains a comma, a quote, a line break, or leading or trailing
  * space. A cell that a spreadsheet would read as a formula (it starts with `=`, `+`, `-`, `@`, a
  * tab, or a carriage return) is prefixed with a single quote, so source data cannot run as a
  * formula when the human opens the file; the labelling guide says so. Line breaks inside a value
  * become spaces, so one record is always one physical line.
  */
object Csv:

  private val FormulaStart = Set('=', '+', '-', '@', '\t', '\r')

  def cell(raw: String): String =
    val flat = Option(raw).getOrElse("").replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
    val safe = if flat.nonEmpty && FormulaStart.contains(flat.head) then "'" + flat else flat
    val quote = safe.exists(c => c == ',' || c == '"') ||
      (safe.nonEmpty && (safe.head == ' ' || safe.last == ' '))
    if quote then "\"" + safe.replace("\"", "\"\"") + "\"" else safe

  def row(cells: Seq[String]): String = cells.map(cell).mkString(",")

  /** Parses one rendered row back into cells (for tests and for reading back a queue). */
  def parseRow(line: String): Vector[String] =
    val out = Vector.newBuilder[String]
    val sb = new StringBuilder
    var i = 0
    var inQuotes = false
    while i < line.length do
      val c = line.charAt(i)
      if inQuotes then
        if c == '"' then
          if i + 1 < line.length && line.charAt(i + 1) == '"' then
            sb.append('"')
            i += 1
          else inQuotes = false
        else sb.append(c)
      else if c == '"' then inQuotes = true
      else if c == ',' then
        out += sb.toString
        sb.clear()
      else sb.append(c)
      i += 1
    out += sb.toString
    out.result()
