package scholarchain.hadoop.dblp

import java.io.{BufferedInputStream, DataInput, DataOutput, EOFException}
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FSDataInputStream, FileSystem, Path}
import org.apache.hadoop.io.{LongWritable, Text, Writable}
import org.apache.hadoop.io.compress.CompressionCodecFactory
import org.apache.hadoop.mapreduce.{InputSplit, JobContext, RecordReader, TaskAttemptContext}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}

import java.nio.charset.Charset

import scholarchain.core.config.ConfigRanges
import scholarchain.hadoop.common.{Counters, PipelineSettings, Settings}

/** One complete (or flagged incomplete) top-level DBLP record, as raw bytes in the file's declared
  * encoding.
  *
  * @param offset
  *   byte offset of the record's `<` in the (decompressed) input stream.
  * @param truncated
  *   the record has no closing tag: the input ended first, or (see [[unterminated]]) the next
  *   top-level record started first.
  * @param tooLarge
  *   the record exceeded the reader's byte limit; `bytes` holds only its first bytes.
  * @param size
  *   the record's full size in bytes (as far as it was read).
  */
class DblpRecordWritable(
    var offset: Long,
    var inputName: String,
    var encoding: String,
    var recordType: String,
    var truncated: Boolean,
    var tooLarge: Boolean,
    var size: Long,
    var bytes: Array[Byte]
) extends Writable:
  /** With `truncated`: the record ended because the next top-level record started before its
    * closing tag (rather than because the input ended).
    */
  var unterminated: Boolean = false

  /** With `tooLarge`: the `TextHash` (`sha256:<hex>`) of the complete record text, decoded as
    * `DblpExtract` decodes `bytes` (the declared encoding, malformed bytes replaced), streamed by
    * the reader over every byte of the record, not only the buffered first bytes (review H3). None
    * for a record within the byte limit, whose `bytes` are complete.
    */
  var fullHash: Option[String] = None

  def this() = this(0L, "", "UTF-8", "", false, false, 0L, Array.emptyByteArray)
  override def write(out: DataOutput): Unit =
    out.writeLong(offset)
    Text.writeString(out, inputName)
    Text.writeString(out, encoding)
    Text.writeString(out, recordType)
    out.writeBoolean(truncated)
    out.writeBoolean(tooLarge)
    out.writeBoolean(unterminated)
    out.writeLong(size)
    out.writeInt(bytes.length)
    out.write(bytes)
    out.writeBoolean(fullHash.isDefined)
    fullHash.foreach(Text.writeString(out, _))
  override def readFields(in: DataInput): Unit =
    offset = in.readLong()
    inputName = Text.readString(in)
    encoding = Text.readString(in)
    recordType = Text.readString(in)
    truncated = in.readBoolean()
    tooLarge = in.readBoolean()
    unterminated = in.readBoolean()
    size = in.readLong()
    bytes = new Array[Byte](in.readInt())
    in.readFully(bytes)
    fullHash = if in.readBoolean() then Some(Text.readString(in)) else None

object DblpInput:
  /** True when the file starts with the gzip magic bytes (whatever its name). */
  def isGzip(fs: FileSystem, path: Path): Boolean =
    val in = fs.open(path)
    try
      val b1 = in.read()
      val b2 = in.read()
      b1 == 0x1f && b2 == 0x8b
    finally in.close()

  private val EncodingDecl = """<\?xml[^>]*encoding\s*=\s*["']([A-Za-z0-9._\-]+)["']""".r

  /** Encoding named in the file's XML declaration, or UTF-8 (the XML default). */
  def declaredEncoding(fs: FileSystem, path: Path): String =
    val raw = fs.open(path)
    val in: InputStream = if isGzip(fs, path) then new GZIPInputStream(raw) else raw
    try
      val buf = new Array[Byte](512)
      var n = 0
      var r = 0
      while n < buf.length && { r = safeRead(in, buf, n); r > 0 } do n += r
      val prolog = new String(buf, 0, n, StandardCharsets.ISO_8859_1)
      EncodingDecl.findFirstMatchIn(prolog).map(_.group(1)).getOrElse("UTF-8")
    finally in.close()

  private def safeRead(in: InputStream, buf: Array[Byte], off: Int): Int =
    try in.read(buf, off, buf.length - off)
    catch case _: EOFException => -1

  /** Top-level record element names: the `<dblp>` content model of the DTD. */
  val RecordNames: Set[String] = ConfigRanges.DblpTopLevelElements.toSet

  /** The per-record byte limit of a reader (`pipeline.dblp.maxRecordBytes`, copied into every job
    * configuration by the driver, `Settings.write`). A pipeline job configuration (one that carries
    * `scholarchain.stageId`) without the key fails loudly (review H5), as do its tasks
    * (`TaskSettings.read`). Only a reader used outside any pipeline job (a bare `Configuration`, as
    * in reader tests) uses [[PipelineSettings.DefaultMaxRecordBytes]].
    */
  def maxRecordBytes(conf: Configuration): Int =
    Option(conf.get(Settings.DblpMaxRecordBytes)) match
      case Some(_) => conf.getInt(Settings.DblpMaxRecordBytes, -1)
      case None if conf.get(Settings.StageId) != null =>
        throw new IllegalStateException(
          s"job conf of ${conf.get(Settings.StageId)} lacks ${Settings.DblpMaxRecordBytes}"
        )
      case None => PipelineSettings.DefaultMaxRecordBytes

  /** Detail counter (group `scholarchain.detail`) of top-level elements that are not DBLP records
    * (review H2); see [[DblpScanner.unknownTopLevelElements]].
    */
  val UnknownTopLevelElements = "UNKNOWN_TOP_LEVEL_ELEMENTS"

  /** The charset `DblpExtract` decodes raw record text with: the declared one, or ISO-8859-1 when
    * the JDK does not know it.
    */
  def lenientCharset(encoding: String): Charset =
    scala.util.Try(Charset.forName(encoding)).getOrElse(StandardCharsets.ISO_8859_1)

/** Streams `TextHash` (`sha256:<lowercase hex>` of the UTF-8 encoding of a text) over bytes in
  * `charset`, without holding the text: the bytes are decoded as `new String(bytes, charset)` does
  * (malformed and unmappable input replaced) and the characters re-encoded as UTF-8 as
  * `String.getBytes(UTF_8)` does. After `update` with every byte of a record, `finish` equals
  * `TextHash.of(new String(allBytes, charset))`. One instance per record; not thread-safe.
  */
final class StreamingTextHash(charset: Charset):
  import java.nio.{ByteBuffer, CharBuffer}
  import java.nio.charset.CodingErrorAction

  private val decoder = charset
    .newDecoder()
    .onMalformedInput(CodingErrorAction.REPLACE)
    .onUnmappableCharacter(CodingErrorAction.REPLACE)
  private val encoder = StandardCharsets.UTF_8
    .newEncoder()
    .onMalformedInput(CodingErrorAction.REPLACE)
    .onUnmappableCharacter(CodingErrorAction.REPLACE)
  private val digest = java.security.MessageDigest.getInstance("SHA-256")
  private val in = ByteBuffer.allocate(8192)
  private val chars = CharBuffer.allocate(8192)
  private val out = ByteBuffer.allocate(8192 * 4)

  def update(bytes: Array[Byte], off: Int, len: Int): Unit =
    var o = off
    var remaining = len
    while remaining > 0 do
      val n = math.min(remaining, in.remaining)
      in.put(bytes, o, n)
      o += n
      remaining -= n
      in.flip()
      decode(endOfInput = false)
      in.compact()

  private def decode(endOfInput: Boolean): Unit =
    var more = true
    while more do
      val r = decoder.decode(in, chars, endOfInput)
      encode(endOfInput = false)
      more = r.isOverflow

  private def encode(endOfInput: Boolean): Unit =
    chars.flip()
    var more = true
    while more do
      val r = encoder.encode(chars, out, endOfInput)
      drain()
      more = r.isOverflow
    chars.compact()

  private def drain(): Unit =
    out.flip()
    digest.update(out)
    out.clear()

  /** The hash of every byte given to `update`. Call once. */
  def finish(): String =
    in.flip()
    decode(endOfInput = true)
    var more = true
    while more do
      more = decoder.flush(chars).isOverflow
      encode(endOfInput = false)
    chars.flip()
    var encoding = true
    while encoding do
      encoding = encoder.encode(chars, out, true).isOverflow
      drain()
    var flushing = true
    while flushing do
      flushing = encoder.flush(out).isOverflow
      drain()
    val hex = new java.lang.StringBuilder("sha256:")
    digest.digest().foreach { b =>
      hex.append(Character.forDigit((b >>> 4) & 0x0f, 16))
      hex.append(Character.forDigit(b & 0x0f, 16))
    }
    hex.toString

/** A record found by [[DblpScanner]]. `bytes` is empty when the scanner does not buffer.
  * `fullHash`: see [[DblpRecordWritable.fullHash]] (only for a buffered, too-large record when the
  * scanner hashes).
  */
final case class ScannedRecord(
    offset: Long,
    name: String,
    truncated: Boolean,
    unterminated: Boolean,
    tooLarge: Boolean,
    size: Long,
    bytes: Array[Byte],
    fullHash: Option[String] = None
)

/** XML-aware scanner for top-level DBLP records. Shared by [[DblpRecordReader]] (which buffers the
  * record bytes) and [[DblpSplitPlanner]] (which only needs record offsets), so both tokenize the
  * input identically.
  *
  * Lexical rules (XML 1.0):
  *   - Comments (`<!-- ... -->`), CDATA sections (`<![CDATA[ ... ]]>`), processing instructions
  *     (`<? ... ?>`), and other markup declarations (`<!DOCTYPE ... [ internal subset ]>`, with
  *     quoted literals, comments, and PIs in the subset) are skipped whole, so text inside them
  *     never starts or ends a record.
  *   - A record starts at `<name` where `name` is a top-level element of the `<dblp>` content model
  *     and the next byte is whitespace, `>`, or `/`. Other tags are skipped up to their `>` outside
  *     quoted attribute values (attribute values may contain `>`).
  *   - A `<` ends every tag as broken, also inside a quoted attribute value, where XML 1.0 forbids
  *     it (review H1): an unclosed quote therefore never swallows the markup and records after it.
  *     A record whose start tag is broken this way is read on to its end tag, and fails parsing.
  *   - Outside records, an element that is neither a record nor the `dblp` root, and is not nested
  *     in another such element, is counted in [[unknownTopLevelElements]] (review H2): it is
  *     skipped, but never silently.
  *   - A record's start tag ends at the first `>` outside quoted attribute values; it is
  *     self-closing (a complete record) when the last byte before that `>` is `/`, whatever
  *     attributes come first.
  *   - A record ends at its end tag `</name` followed by optional whitespace and `>`. Comments,
  *     CDATA sections, PIs, and declarations inside the record are skipped while looking for it.
  *   - Top-level element names never nest in DBLP records (DTD), so a top-level record start tag
  *     inside a record means the record was never closed: it is returned `truncated` and
  *     `unterminated`, and the new record is read next. A record whose input ends first is returned
  *     `truncated`.
  *
  * @param start
  *   byte position of the first byte `in` yields. Scanning there must begin outside any markup
  *   (position 0, or a record offset found by this scanner from position 0).
  * @param end
  *   records starting at or after `end` are left for the next split.
  * @param hashCharset
  *   when buffering: the charset in which a too-large record's full text is hashed
  *   ([[ScannedRecord.fullHash]]). The bytes past the limit are streamed into the hash, never held.
  */
final class DblpScanner(
    in: InputStream,
    start: Long,
    end: Long,
    names: Set[String],
    maxRecordBytes: Int,
    buffer: Boolean,
    hashCharset: Option[Charset] = None
):
  private var pos = start
  private var pushback = -1
  private var finished = false
  private var pending: Option[(Long, String, Int)] = None

  // Unknown top-level elements (review H2): the count, and the nesting depth inside the outermost
  // unknown element being skipped (0 when none).
  private var unknownCount = 0L
  private var unknownDepth = 0

  /** Elements read so far outside records that are neither DBLP records nor the `dblp` root and are
    * not nested in another such element (for example a misspelt `<articel>`, or `<article&#32;`).
    * Each top-level start tag is read by exactly one split, so the sum over splits does not depend
    * on the split size.
    */
  def unknownTopLevelElements: Long = unknownCount

  // Capture state of the record being read.
  private var capturing = false
  private var arr = new Array[Byte](0)
  private var count = 0
  private var size = 0L

  // Full-record hash of a too-large record (review H3): bytes past the limit pass through `lag`
  // (the last bytes are held back, so a rewind of an unterminated record's trailing start tag can
  // still remove them) into `hasher`, which received the buffered first bytes when the record
  // first passed the limit.
  private val hashing = buffer && hashCharset.isDefined
  private var hasher: StreamingTextHash = null
  private val lag: Array[Byte] = if hashing then new Array[Byte](DblpScanner.LagBytes) else null
  private var lagLen = 0

  private def append(b: Int): Unit =
    size += 1
    if buffer && size <= maxRecordBytes then
      if count == arr.length then
        arr = java.util.Arrays.copyOf(arr, math.max(2048, math.min(arr.length * 2, maxRecordBytes)))
      arr(count) = b.toByte
      count += 1
    else if hashing then
      if hasher == null then
        hasher = new StreamingTextHash(hashCharset.get)
        hasher.update(arr, 0, count)
      if lagLen == lag.length then
        val flush = lagLen - DblpScanner.LagKeep
        hasher.update(lag, 0, flush)
        System.arraycopy(lag, flush, lag, 0, DblpScanner.LagKeep)
        lagLen = DblpScanner.LagKeep
      lag(lagLen) = b.toByte
      lagLen += 1

  /** Drops the captured bytes after the first `newSize` (they belong to the next record's start
    * tag), from the buffer and from the held-back hash stream.
    */
  private def rewindTo(newSize: Long): Unit =
    val dropped = size - newSize
    size = newSize
    if buffer then count = math.min(size, maxRecordBytes.toLong).toInt
    if hasher != null then
      if size <= maxRecordBytes then
        hasher = null
        lagLen = 0
      else if dropped > lagLen then
        throw new IllegalStateException(s"rewind of $dropped bytes exceeds the held-back $lagLen")
      else lagLen -= dropped.toInt

  private def read(): Int =
    val b =
      if pushback >= 0 then
        val p = pushback
        pushback = -1
        p
      else
        try in.read()
        catch case _: EOFException => -1 // truncated gzip stream: end of input
    if b >= 0 then
      pos += 1
      if capturing then append(b)
    b

  /** Pushes back the byte just read (at most one). */
  private def unread(b: Int): Unit =
    if b >= 0 then
      pushback = b
      pos -= 1
      if capturing then
        if buffer && size <= maxRecordBytes then count -= 1
        else if hasher != null then lagLen -= 1
        size -= 1

  private def isSpace(c: Int): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'
  private def isDelimiter(c: Int): Boolean = isSpace(c) || c == '>' || c == '/'
  private def isNameStart(c: Int): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == ':' || c >= 0x80
  private def isNameChar(c: Int): Boolean =
    isNameStart(c) || (c >= '0' && c <= '9') || c == '-' || c == '.'

  /** Reads an element name starting with the already-read byte `first`. Returns the name (empty
    * when `first` cannot start a name; only the first 64 bytes are kept) and the byte after it.
    */
  private def readName(first: Int): (String, Int) =
    if !isNameStart(first) then ("", first)
    else
      val sb = new java.lang.StringBuilder
      var c = first
      while isNameChar(c) do
        if sb.length < 64 then sb.append(c.toChar)
        c = read()
      (sb.toString, c)

  private def skipComment(): Unit =
    var dashes = 0
    var done = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else if b == '-' then dashes += 1
      else if b == '>' && dashes >= 2 then done = true
      else dashes = 0

  private def skipCData(): Unit =
    var brackets = 0
    var done = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else if b == ']' then brackets += 1
      else if b == '>' && brackets >= 2 then done = true
      else brackets = 0

  private def skipPI(): Unit =
    var question = false
    var done = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else if b == '>' && question then done = true
      else question = b == '?'

  /** Skips a markup declaration after `<!` (and, when `depth0` is 1, an opening `[`): ends at `>`
    * outside quotes and outside the bracketed internal subset.
    */
  private def skipDecl(depth0: Int): Unit =
    var depth = depth0
    var quote = 0
    var done = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else if quote != 0 then { if b == quote then quote = 0 }
      else if b == '"' || b == '\'' then quote = b
      else if b == '[' then depth += 1
      else if b == ']' then depth = math.max(0, depth - 1)
      else if b == '>' && depth == 0 then done = true
      else if b == '<' && depth > 0 then
        val c = read()
        if c == '?' then skipPI()
        else if c == '!' then
          val c2 = read()
          if c2 == '-' then
            val c3 = read()
            if c3 == '-' then skipComment() else unread(c3)
          else unread(c2)
        else unread(c)

  /** After `<!`: a comment, a CDATA section, or another markup declaration. */
  private def skipBang(): Unit =
    val c1 = read()
    if c1 == '-' then
      val c2 = read()
      if c2 == '-' then skipComment()
      else
        unread(c2)
        skipDecl(0)
    else if c1 == '[' then
      val cdata = "CDATA["
      var i = 0
      var mismatch = -2
      while i < cdata.length && mismatch == -2 do
        val c = read()
        if c == cdata.charAt(i) then i += 1 else mismatch = c
      if mismatch == -2 then skipCData()
      else
        unread(mismatch)
        skipDecl(1)
    else
      unread(c1)
      skipDecl(0)

  private enum TagEnd:
    case Open, SelfClosed, Broken

  /** The rest of a tag, starting with the already-read byte `first`: up to `>` outside quoted
    * attribute values. A `<` means the tag is broken, inside quotes too (XML 1.0 forbids `<` in an
    * attribute value, review H1); the `<` is pushed back.
    */
  private def tagRest(first: Int): TagEnd =
    var c = first
    var quote = 0
    var slash = false
    var result: Option[TagEnd] = None
    while result.isEmpty do
      if c < 0 then result = Some(TagEnd.Broken)
      else if c == '<' then
        unread(c)
        result = Some(TagEnd.Broken)
      else if quote != 0 then
        if c == quote then quote = 0
        slash = false
      else if c == '"' || c == '\'' then
        quote = c
        slash = false
      else if c == '>' then result = Some(if slash then TagEnd.SelfClosed else TagEnd.Open)
      else slash = c == '/'
      if result.isEmpty then c = read()
    result.get

  /** The next record of this split, or None when the split has no more records. */
  def next(): Option[ScannedRecord] =
    var found: Option[ScannedRecord] = None
    while !finished && found.isEmpty do
      pending match
        case Some((at, name, d)) =>
          pending = None
          if at >= end then finished = true else found = Some(capture(at, name, d))
        case None =>
          val b = read()
          if b < 0 then finished = true
          else if b == '<' then
            val at = pos - 1
            if at >= end then finished = true
            else
              val c = read()
              if c < 0 then finished = true
              else if c == '!' then skipBang()
              else if c == '?' then skipPI()
              else if c == '/' then
                tagRest(read())
                if unknownDepth > 0 then unknownDepth -= 1
              else if isNameStart(c) then
                val (name, d) = readName(c)
                if names.contains(name) && isDelimiter(d) then found = Some(capture(at, name, d))
                else
                  val tagEnd = tagRest(d)
                  if unknownDepth > 0 then
                    if tagEnd == TagEnd.Open then unknownDepth += 1
                  else if name != DblpScanner.RootName then
                    unknownCount += 1
                    if tagEnd == TagEnd.Open then unknownDepth = 1
              else unread(c)
    found

  private def capture(at: Long, name: String, delimiter: Int): ScannedRecord =
    // Records are top-level: whatever unknown element was open before is no longer counted as
    // the parent of later tags, so every split (each starts at a record) counts alike.
    unknownDepth = 0
    capturing = true
    count = 0
    size = 0L
    hasher = null
    lagLen = 0
    s"<$name".foreach(ch => append(ch.toInt))
    append(delimiter)
    var truncated = false
    var unterminated = false
    var done = false
    tagRest(delimiter) match
      case TagEnd.SelfClosed => done = true
      case TagEnd.Broken     => if pushback < 0 then truncated = true // input ended in the tag
      case TagEnd.Open       => ()
    while !done && !truncated do
      val b = read()
      if b < 0 then truncated = true
      else if b == '<' then
        val tagStart = pos - 1
        val sizeBefore = size - 1
        val c = read()
        if c < 0 then truncated = true
        else if c == '!' then skipBang()
        else if c == '?' then skipPI()
        else if c == '/' then
          val (n, d) = readName(read())
          if n == name then
            var e = d
            while isSpace(e) do e = read()
            if e == '>' then done = true
            else if e < 0 then truncated = true
            else tagRest(e)
          else if d < 0 then truncated = true
          else tagRest(d)
        else if isNameStart(c) then
          val (n, d) = readName(c)
          if names.contains(n) && isDelimiter(d) then
            // The next top-level record starts here: this record was never closed.
            truncated = true
            unterminated = true
            pending = Some((tagStart, n, d))
            // Drop the new record's `<name` and delimiter from this record (while buffering,
            // count is always min(size, maxRecordBytes)).
            rewindTo(sizeBefore)
          else if d < 0 then truncated = true
          else tagRest(d)
        else unread(c)
    capturing = false
    val tooLarge = size > maxRecordBytes
    val fullHash =
      if hasher != null && tooLarge then
        hasher.update(lag, 0, lagLen)
        Some(hasher.finish())
      else None
    hasher = null
    lagLen = 0
    ScannedRecord(
      at,
      name,
      truncated,
      unterminated,
      tooLarge,
      size,
      if buffer then java.util.Arrays.copyOf(arr, count) else Array.emptyByteArray,
      fullHash
    )

object DblpScanner:
  /** The document element of a DBLP file; not an unknown top-level element. */
  val RootName = "dblp"

  /** Size of the hold-back buffer of a too-large record's hash stream, and the bytes kept back at
    * each flush: more than the longest start tag a rewind removes (`<`, a record name, and one
    * delimiter byte; record names are at most 13 bytes, and `readName` keeps at most 64).
    */
  val LagBytes: Int = 1 << 16
  val LagKeep: Int = 128

/** Aligns the split boundaries of an uncompressed DBLP file to record starts.
  *
  * A byte-range split could start inside a comment, CDATA section, PI, or DOCTYPE, where no reader
  * can tell markup from text without the bytes before it. The planner therefore scans the file once
  * from byte 0 with [[DblpScanner]] (the same lexer the readers use) and moves every split boundary
  * forward to the first record start at or after it. Every split then starts outside any markup,
  * each reader tokenizes its split exactly as a single whole-file reader would, and J01 reads the
  * same records, with the same bytes and offsets, at every split size. The cost is one sequential
  * read of each multi-split file in the driver.
  */
object DblpSplitPlanner:
  /** For each boundary (ascending), the first record offset at or after it, or `fileLength` when no
    * record starts there.
    */
  def align(
      fs: FileSystem,
      path: Path,
      boundaries: Vector[Long],
      fileLength: Long,
      maxRecordBytes: Int
  ): Vector[Long] =
    val aligned = Array.fill(boundaries.size)(fileLength)
    val in = new BufferedInputStream(fs.open(path), 1 << 16)
    try
      val scanner =
        new DblpScanner(in, 0L, Long.MaxValue, DblpInput.RecordNames, maxRecordBytes, false)
      var i = 0
      var more = true
      while i < boundaries.size && more do
        scanner.next() match
          case None    => more = false
          case Some(r) =>
            while i < boundaries.size && boundaries(i) <= r.offset do
              aligned(i) = r.offset
              i += 1
      aligned.toVector
    finally in.close()

/** Input format for DBLP XML. Uncompressed files are split at byte boundaries that
  * [[DblpSplitPlanner]] aligns to record starts, and each reader reads complete top-level records
  * (see [[DblpScanner]]), so no record is ever split across mappers and the records read do not
  * depend on the split size. Gzip input (detected by magic bytes, including a truncated `.gz`
  * prefix) is not splittable and is read by one mapper.
  */
class DblpXmlInputFormat extends FileInputFormat[LongWritable, DblpRecordWritable]:
  override def isSplitable(context: JobContext, file: Path): Boolean =
    val conf = context.getConfiguration
    new CompressionCodecFactory(conf).getCodec(file) == null &&
    !DblpInput.isGzip(file.getFileSystem(conf), file)

  override def getSplits(job: JobContext): java.util.List[InputSplit] =
    val conf = job.getConfiguration
    val raw = super.getSplits(job).asScala.toVector.map(_.asInstanceOf[FileSplit])
    val files = raw.map(_.getPath).distinct
    val aligned = files.flatMap { path =>
      val splits = raw.filter(_.getPath == path).sortBy(_.getStart)
      if splits.size <= 1 then splits
      else
        val fs = path.getFileSystem(conf)
        val length = fs.getFileStatus(path).getLen
        val bounds = DblpSplitPlanner.align(
          fs,
          path,
          splits.tail.map(_.getStart),
          length,
          DblpInput.maxRecordBytes(conf)
        )
        val starts = splits.head.getStart +: bounds
        val ends = bounds :+ length
        splits.indices.flatMap { i =>
          val (s, e) = (starts(i), ends(i))
          if e > s then Some(new FileSplit(path, s, e - s, splits(i).getLocations)) else None
        }
    }
    new java.util.ArrayList[InputSplit](aligned.asJava)

  override def createRecordReader(
      split: InputSplit,
      context: TaskAttemptContext
  ): RecordReader[LongWritable, DblpRecordWritable] = new DblpRecordReader

/** Reads complete top-level DBLP records from one split with [[DblpScanner]].
  *
  * A record belongs to the split in which its start tag begins. The reader starts at the split
  * start (a record start, aligned by [[DblpSplitPlanner]], or byte 0), stops at the first record
  * start at or after the split end, and reads past the split end to finish the last record it
  * started. Every record therefore belongs to exactly one split and is read whole by one mapper. A
  * record whose closing tag never arrives is returned flagged `truncated`; a gzip stream that ends
  * early (`EOFException`) ends the input.
  */
class DblpRecordReader extends RecordReader[LongWritable, DblpRecordWritable]:
  private var raw: FSDataInputStream = null
  private var in: InputStream = null
  private var scanner: DblpScanner = null
  private var gzip = false
  private var fileLength = 1L
  private var start = 0L
  private var end = Long.MaxValue
  private var lastOffset = 0L
  private var finished = false
  private var encoding = "UTF-8"
  private var inputName = ""
  private var counterContext: TaskAttemptContext = null
  private var unknownReported = 0L
  private val key = new LongWritable()
  private var value = new DblpRecordWritable()

  override def initialize(split: InputSplit, context: TaskAttemptContext): Unit =
    val fileSplit = split.asInstanceOf[FileSplit]
    val conf: Configuration = context.getConfiguration
    val path = fileSplit.getPath
    val fs = path.getFileSystem(conf)
    encoding = DblpInput.declaredEncoding(fs, path)
    inputName = path.getName
    fileLength = math.max(1L, fs.getFileStatus(path).getLen)
    gzip = DblpInput.isGzip(fs, path)
    raw = fs.open(path)
    if gzip then
      in = new BufferedInputStream(new GZIPInputStream(raw, 1 << 16), 1 << 16)
      start = 0L
      end = Long.MaxValue
    else
      start = fileSplit.getStart
      end = start + fileSplit.getLength
      raw.seek(start)
      in = new BufferedInputStream(raw, 1 << 16)
    lastOffset = start
    counterContext = context
    scanner = new DblpScanner(
      in,
      start,
      end,
      DblpInput.RecordNames,
      DblpInput.maxRecordBytes(conf),
      true,
      Some(DblpInput.lenientCharset(encoding))
    )

  /** Adds the unknown top-level elements found since the last report to the task's detail counter
    * `UNKNOWN_TOP_LEVEL_ELEMENTS` (review H2). The reader counts them because the mapper never sees
    * them.
    */
  private def reportUnknown(): Unit =
    if scanner != null && counterContext != null then
      val n = scanner.unknownTopLevelElements - unknownReported
      if n > 0 then
        Option(counterContext.getCounter(Counters.DetailGroup, DblpInput.UnknownTopLevelElements))
          .foreach(_.increment(n))
        unknownReported += n

  override def nextKeyValue(): Boolean =
    if finished then false
    else
      val next = scanner.next()
      reportUnknown()
      next match
        case None =>
          finished = true
          false
        case Some(r) =>
          key.set(r.offset)
          lastOffset = r.offset
          value = new DblpRecordWritable(
            r.offset,
            inputName,
            encoding,
            r.name,
            r.truncated,
            r.tooLarge,
            r.size,
            r.bytes
          )
          value.unterminated = r.unterminated
          value.fullHash = r.fullHash
          true

  /** Unknown top-level elements this reader has found so far (review H2). */
  def unknownTopLevelElements: Long =
    if scanner == null then 0L else scanner.unknownTopLevelElements

  override def getCurrentKey: LongWritable = key
  override def getCurrentValue: DblpRecordWritable = value

  override def getProgress: Float =
    if finished then 1.0f
    else if gzip then math.min(1.0f, raw.getPos.toFloat / fileLength.toFloat)
    else if end == start then 1.0f
    else math.min(1.0f, (lastOffset - start).toFloat / (end - start).toFloat)

  override def close(): Unit = if in != null then in.close()
