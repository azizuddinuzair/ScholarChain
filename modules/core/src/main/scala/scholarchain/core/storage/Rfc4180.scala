package scholarchain.core.storage

/** RFC 4180 CSV records, as used by the Neptune bulk-load files (neptune-load-v1 and v2).
  *
  * Writing ([[formatRecord]]): fields are joined by `,`. A field is enclosed in double quotes when
  * it contains `,`, `"`, CR, or LF, or begins or ends with a space or tab; inside a quoted field
  * every `"` is doubled. Backslash is an ordinary character (never an escape). The writer adds no
  * record terminator; files use [[RecordTerminator]] after every record, the header included, and
  * are UTF-8 without a byte-order mark.
  *
  * Reading ([[parse]]): strict RFC 4180. Records end at LF or CRLF outside quotes (a final
  * terminator is optional); a quoted field may contain `,`, CR, LF, and doubled quotes. A quote in
  * an unquoted field, any character after a closing quote other than `,` or a record end, and an
  * unterminated quoted field are errors.
  */
object Rfc4180:
  /** Record terminator of every file written under neptune-load-v1 and v2. */
  val RecordTerminator: String = "\n"

  def needsQuotes(field: String): Boolean =
    field.nonEmpty && (
      field.exists(ch => ch == ',' || ch == '"' || ch == '\r' || ch == '\n') ||
        field.head == ' ' || field.head == '\t' || field.last == ' ' || field.last == '\t'
    )

  def formatField(field: String): String =
    if needsQuotes(field) then "\"" + field.replace("\"", "\"\"") + "\"" else field

  def formatRecord(fields: Seq[String]): String = fields.map(formatField).mkString(",")

  /** Parses a whole document into records of raw field values. An empty document has no record. */
  def parse(text: String): Either[String, Vector[Vector[String]]] =
    val records = Vector.newBuilder[Vector[String]]
    var fields = Vector.newBuilder[String]
    val field = new StringBuilder
    var i = 0
    val n = text.length
    var error: Option[String] = None
    // State: at field start (no character of the field read yet), in an unquoted field, in a
    // quoted field, or right after the closing quote of a quoted field.
    var atFieldStart = true
    var inQuoted = false
    var afterQuote = false
    var recordHasContent = false

    def endField(): Unit =
      fields += field.toString
      field.clear()
      atFieldStart = true
      afterQuote = false

    def endRecord(): Unit =
      endField()
      records += fields.result()
      fields = Vector.newBuilder[String]
      recordHasContent = false

    while error.isEmpty && i < n do
      val ch = text.charAt(i)
      if inQuoted then
        if ch == '"' then
          if i + 1 < n && text.charAt(i + 1) == '"' then
            field.append('"')
            i += 1
          else
            inQuoted = false
            afterQuote = true
        else field.append(ch)
      else if ch == ',' then
        endField()
        recordHasContent = true
      else if ch == '\n' then endRecord()
      else if ch == '\r' then
        if i + 1 < n && text.charAt(i + 1) == '\n' then
          endRecord()
          i += 1
        else error = Some(s"bare CR outside quotes at offset $i")
      else if afterQuote then error = Some(s"character after a closing quote at offset $i")
      else if ch == '"' then
        if atFieldStart then
          inQuoted = true
          atFieldStart = false
          recordHasContent = true
        else error = Some(s"quote inside an unquoted field at offset $i")
      else
        field.append(ch)
        atFieldStart = false
        recordHasContent = true
      i += 1
    if error.isEmpty && inQuoted then error = Some("unterminated quoted field")
    error match
      case Some(e) => Left(e)
      case None    =>
        if recordHasContent || field.nonEmpty || afterQuote then endRecord()
        Right(records.result())
