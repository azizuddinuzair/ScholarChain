package scholarchain.storage.preflight

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, RandomAccessFile}
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.zip.GZIPInputStream

import scala.util.control.NonFatal

/** Raw Snappy block decompression (the format Parquet's SNAPPY codec uses; no framing). */
object Snappy:
  private def fail(msg: String): Nothing = throw IllegalArgumentException(s"snappy: $msg")

  def decompress(in: Array[Byte], off: Int, len: Int): Array[Byte] =
    val end = off + len
    var pos = off
    var expected = 0L
    var shift = 0
    var more = true
    while more do
      if pos >= end || shift > 28 then fail("bad length header")
      val b = in(pos) & 0xff
      pos += 1
      expected |= (b & 0x7fL) << shift
      shift += 7
      more = (b & 0x80) != 0
    if expected > Int.MaxValue - 16 then fail("block too large")
    val out = new Array[Byte](expected.toInt)
    var op = 0
    def copy(offset: Int, length: Int): Unit =
      if offset <= 0 || offset > op then fail(s"bad copy offset $offset at $op")
      if op + length > out.length then fail("copy overruns the output")
      var i = 0
      while i < length do
        out(op) = out(op - offset)
        op += 1
        i += 1
    def le(n: Int): Int =
      if pos + n > end then fail("truncated input")
      var v = 0
      var i = 0
      while i < n do
        v |= (in(pos + i) & 0xff) << (8 * i)
        i += 1
      pos += n
      v
    while pos < end do
      val tag = in(pos) & 0xff
      pos += 1
      (tag & 3) match
        case 0 =>
          var l = tag >>> 2
          if l >= 60 then l = le(l - 59)
          l += 1
          if l <= 0 || pos + l > end || op + l > out.length then fail("bad literal")
          System.arraycopy(in, pos, out, op, l)
          pos += l
          op += l
        case 1 =>
          val l = ((tag >>> 2) & 7) + 4
          copy(((tag >>> 5) << 8) | le(1), l)
        case 2 => copy(le(2), (tag >>> 2) + 1)
        case _ => copy(le(4), (tag >>> 2) + 1)
    if op != out.length then fail(s"decoded $op bytes, header says ${out.length}")
    out

/** Thrift compact protocol values (only what Parquet metadata needs). */
enum TValue:
  case TBool(v: Boolean)
  case TInt(v: Long)
  case TDouble(v: Double)
  case TBin(v: Array[Byte])
  case TList(v: Vector[TValue])
  case TMap(v: Vector[(TValue, TValue)])
  case TStruct(fields: Map[Int, TValue])

  def int(id: Int): Option[Long] = this match
    case TStruct(f) => f.get(id).collect { case TInt(v) => v }
    case _          => None

  def bool(id: Int): Option[Boolean] = this match
    case TStruct(f) => f.get(id).collect { case TBool(v) => v }
    case _          => None

  def str(id: Int): Option[String] = this match
    case TStruct(f) => f.get(id).collect { case TBin(v) => String(v, StandardCharsets.UTF_8) }
    case _          => None

  def struct(id: Int): Option[TValue] = this match
    case TStruct(f) => f.get(id).collect { case s: TStruct => s }
    case _          => None

  def list(id: Int): Vector[TValue] = this match
    case TStruct(f) => f.get(id).collect { case TList(xs) => xs }.getOrElse(Vector.empty)
    case _          => Vector.empty

/** Reader of Thrift compact protocol structs from a byte array. */
final class ThriftCompactReader(buf: Array[Byte], start: Int, end: Int):
  private var p = start
  def position: Int = p

  private def fail(msg: String): Nothing =
    throw IllegalArgumentException(s"thrift: $msg at offset $p")

  private def byte(): Int =
    if p >= end then fail("truncated")
    val b = buf(p) & 0xff
    p += 1
    b

  private def varint(): Long =
    var result = 0L
    var shift = 0
    var more = true
    while more do
      if shift > 63 then fail("varint too long")
      val b = byte()
      result |= (b & 0x7fL) << shift
      shift += 7
      more = (b & 0x80) != 0
    result

  private def zigzag(): Long =
    val n = varint()
    (n >>> 1) ^ -(n & 1)

  private def value(tpe: Int, depth: Int): TValue =
    if depth > 64 then fail("nesting too deep")
    tpe match
      case 1         => TValue.TBool(true)
      case 2         => TValue.TBool(false)
      case 3         => TValue.TInt(byte().toByte.toLong)
      case 4 | 5 | 6 => TValue.TInt(zigzag())
      case 7         =>
        if p + 8 > end then fail("truncated double")
        var bits = 0L
        var i = 0
        while i < 8 do
          bits |= (buf(p + i) & 0xffL) << (8 * i)
          i += 1
        p += 8
        TValue.TDouble(java.lang.Double.longBitsToDouble(bits))
      case 8 =>
        val n = varint()
        if n < 0 || p + n > end then fail("bad binary length")
        val out = java.util.Arrays.copyOfRange(buf, p, p + n.toInt)
        p += n.toInt
        TValue.TBin(out)
      case 9 | 10 =>
        val h = byte()
        val size = if (h >>> 4) == 15 then varint() else (h >>> 4).toLong
        val et = h & 0x0f
        if size < 0 || size > end - p + 1 then fail("bad list size")
        TValue.TList(Vector.fill(size.toInt) {
          if et == 1 || et == 2 then TValue.TBool(byte() == 1) else value(et, depth + 1)
        })
      case 11 =>
        val size = varint()
        if size == 0 then TValue.TMap(Vector.empty)
        else
          if size < 0 || size > end - p then fail("bad map size")
          val kv = byte()
          TValue.TMap(
            Vector.fill(size.toInt)((value(kv >>> 4, depth + 1), value(kv & 0x0f, depth + 1)))
          )
      case 12 => struct(depth + 1)
      case t  => fail(s"unknown type $t")

  /** Reads one struct (fields until STOP). */
  def struct(depth: Int = 0): TValue =
    val fields = Map.newBuilder[Int, TValue]
    var last = 0
    var done = false
    while !done do
      val h = byte()
      if h == 0 then done = true
      else
        val tpe = h & 0x0f
        val delta = h >>> 4
        val id = if delta == 0 then zigzag().toInt else last + delta
        last = id
        fields += id -> value(tpe, depth)
    TValue.TStruct(fields.result())

/** A read-only reader of one top-level string (BYTE_ARRAY) column of a Parquet file, enough for the
  * preflight to read the support table's `edgeId` column without a Parquet library: footer and page
  * headers (Thrift compact), UNCOMPRESSED, SNAPPY, and GZIP codecs, data pages v1 and v2, PLAIN and
  * dictionary (PLAIN_DICTIONARY, RLE_DICTIONARY) encodings, RLE definition levels of a REQUIRED or
  * OPTIONAL column. Anything else is refused with a reason, never guessed.
  */
object ParquetStrings:
  private val Magic = "PAR1".getBytes(StandardCharsets.US_ASCII)

  final case class Footer(
      numRows: Long,
      columns: Map[String, (Int, Int)],
      rowGroups: Vector[TValue]
  )

  private def fail(msg: String): Nothing = throw IllegalArgumentException(msg)

  private def readBytes(f: RandomAccessFile, offset: Long, length: Long): Array[Byte] =
    if offset < 0 || length < 0 || length > Int.MaxValue || offset + length > f.length then
      fail(s"range $offset+$length is outside the file")
    val out = new Array[Byte](length.toInt)
    f.seek(offset)
    f.readFully(out)
    out

  /** Top-level columns: name -> (physical type, maximum definition level). */
  private def topLevelColumns(schema: Vector[TValue]): Map[String, (Int, Int)] =
    if schema.isEmpty then fail("empty schema")
    def subtree(i: Int): Int =
      val children = schema(i).int(5).getOrElse(0L).toInt
      var size = 1
      var c = 0
      while c < children do
        size += subtree(i + size)
        c += 1
      size
    val out = Map.newBuilder[String, (Int, Int)]
    var i = 1
    var c = 0
    val rootChildren = schema(0).int(5).getOrElse(0L).toInt
    while c < rootChildren do
      val e = schema(i)
      val isGroup = e.int(5).exists(_ > 0)
      val rep = e.int(3).getOrElse(0L).toInt
      if !isGroup && rep != 2 then
        out += e.str(4).getOrElse("") -> (e.int(1).getOrElse(-1L).toInt, if rep == 1 then 1 else 0)
      i += subtree(i)
      c += 1
    out.result()

  def footer(path: Path): Either[String, Footer] =
    try
      val f = RandomAccessFile(path.toFile, "r")
      try
        val len = f.length
        if len < 12 then fail("file too short")
        val head = readBytes(f, 0, 4)
        val tail = readBytes(f, len - 8, 8)
        if !head.sameElements(Magic) || !tail.drop(4).sameElements(Magic) then
          fail("not a Parquet file")
        val footerLen =
          (tail(0) & 0xffL) | ((tail(1) & 0xffL) << 8) | ((tail(2) & 0xffL) << 16) | ((tail(
            3
          ) & 0xffL) << 24)
        val bytes = readBytes(f, len - 8 - footerLen, footerLen)
        val meta = ThriftCompactReader(bytes, 0, bytes.length).struct()
        Right(Footer(meta.int(3).getOrElse(-1L), topLevelColumns(meta.list(2)), meta.list(4)))
      finally f.close()
    catch case NonFatal(e) => Left(s"$path: ${e.getMessage}")

  private def decompress(codec: Int, bytes: Array[Byte], uncompressed: Int): Array[Byte] =
    val out = codec match
      case 0 => bytes
      case 1 => Snappy.decompress(bytes, 0, bytes.length)
      case 2 =>
        val in = GZIPInputStream(ByteArrayInputStream(bytes))
        try
          val o = ByteArrayOutputStream(uncompressed)
          in.transferTo(o)
          o.toByteArray
        finally in.close()
      case c => fail(s"unsupported codec $c")
    if out.length != uncompressed then
      fail(s"page decompressed to ${out.length}, expected $uncompressed")
    out

  /** RLE / bit-packed hybrid decoding of `count` values of `bitWidth` bits. */
  def rleHybrid(buf: Array[Byte], start: Int, end: Int, bitWidth: Int, count: Int): Array[Int] =
    if bitWidth < 0 || bitWidth > 32 then fail(s"bad bit width $bitWidth")
    val out = new Array[Int](count)
    var n = 0
    var p = start
    def varint(): Long =
      var r = 0L
      var s = 0
      var more = true
      while more do
        if p >= end || s > 35 then fail("bad RLE header")
        val b = buf(p) & 0xff
        p += 1
        r |= (b & 0x7fL) << s
        s += 7
        more = (b & 0x80) != 0
      r
    val valueBytes = (bitWidth + 7) / 8
    while n < count do
      if p >= end then fail(s"RLE data ends after $n of $count values")
      val h = varint()
      if (h & 1) == 0 then
        val run = (h >>> 1).toInt
        if p + valueBytes > end then fail("truncated RLE run")
        var v = 0
        var i = 0
        while i < valueBytes do
          v |= (buf(p + i) & 0xff) << (8 * i)
          i += 1
        p += valueBytes
        var k = 0
        while k < run && n < count do
          out(n) = v
          n += 1
          k += 1
      else
        val groups = (h >>> 1).toInt
        val total = groups * 8
        val bytes = groups * bitWidth
        if p + bytes > end then fail("truncated bit-packed run")
        var k = 0
        while k < total do
          if n < count then
            var v = 0L
            var b = 0
            while b < bitWidth do
              val bit = k.toLong * bitWidth + b
              val byte = buf(p + (bit >>> 3).toInt) & 0xff
              v |= ((byte >>> (bit & 7).toInt) & 1).toLong << b
              b += 1
            out(n) = v.toInt
            n += 1
          k += 1
        p += bytes
    out

  private def plainStrings(
      buf: Array[Byte],
      start: Int,
      end: Int,
      count: Int
  ): (Array[String], Int) =
    val out = new Array[String](count)
    var p = start
    var i = 0
    while i < count do
      if p + 4 > end then fail("truncated PLAIN value")
      val l = (buf(p) & 0xff) | ((buf(p + 1) & 0xff) << 8) | ((buf(p + 2) & 0xff) << 16) | ((buf(
        p + 3
      ) & 0xff) << 24)
      p += 4
      if l < 0 || p + l > end then fail("bad PLAIN value length")
      out(i) = String(buf, p, l, StandardCharsets.UTF_8)
      p += l
      i += 1
    (out, p)

  /** Calls `f` for every value of the column (None for a null), in row order; returns the number of
    * values read.
    */
  def readColumn(path: Path, column: String)(f: Option[String] => Unit): Either[String, Long] =
    footer(path).flatMap { ft =>
      try
        val (physical, maxDef) = ft.columns.getOrElse(column, fail(s"no top-level column $column"))
        if physical != 6 then fail(s"column $column is not BYTE_ARRAY (type $physical)")
        val file = RandomAccessFile(path.toFile, "r")
        var total = 0L
        try
          ft.rowGroups.foreach { rg =>
            val chunk = rg
              .list(1)
              .flatMap(_.struct(3))
              .find(m =>
                m.list(3).collect { case TValue.TBin(b) =>
                  String(b, StandardCharsets.UTF_8)
                } == Vector(column)
              )
              .getOrElse(fail(s"row group has no chunk for $column"))
            val codec = chunk.int(4).getOrElse(0L).toInt
            val numValues = chunk.int(5).getOrElse(0L)
            val dataOffset = chunk.int(9).getOrElse(fail("no data page offset"))
            val start = chunk.int(11).filter(o => o > 0 && o < dataOffset).getOrElse(dataOffset)
            val size = chunk.int(7).getOrElse(fail("no compressed size"))
            val bytes = readBytes(file, start, size)
            var p = 0
            var dict: Array[String] = Array.empty
            var read = 0L
            while read < numValues do
              val r = ThriftCompactReader(bytes, p, bytes.length)
              val header = r.struct()
              p = r.position
              val pageType = header.int(1).getOrElse(-1L).toInt
              val uncompressed = header.int(2).getOrElse(-1L).toInt
              val compressed = header.int(3).getOrElse(-1L).toInt
              if compressed < 0 || p + compressed > bytes.length then fail("bad page size")
              val raw = java.util.Arrays.copyOfRange(bytes, p, p + compressed)
              p += compressed
              pageType match
                case 2 =>
                  val dh = header.struct(7).getOrElse(fail("no dictionary page header"))
                  val enc = dh.int(2).getOrElse(0L)
                  if enc != 0 && enc != 2 then fail(s"unsupported dictionary encoding $enc")
                  val body = decompress(codec, raw, uncompressed)
                  dict = plainStrings(body, 0, body.length, dh.int(1).getOrElse(0L).toInt)._1
                case 0 =>
                  val dh = header.struct(5).getOrElse(fail("no data page header"))
                  val n = dh.int(1).getOrElse(0L).toInt
                  val body = decompress(codec, raw, uncompressed)
                  var q = 0
                  val defs =
                    if maxDef == 0 then Array.fill(n)(0)
                    else
                      if dh.int(3).getOrElse(3L) != 3 then fail("definition levels are not RLE")
                      val l = (body(q) & 0xff) | ((body(q + 1) & 0xff) << 8) | ((body(
                        q + 2
                      ) & 0xff) << 16) | ((body(q + 3) & 0xff) << 24)
                      q += 4
                      val d = rleHybrid(body, q, q + l, 1, n)
                      q += l
                      d
                  emit(body, q, body.length, dh.int(2).getOrElse(0L).toInt, defs, maxDef, dict, f)
                  read += n
                case 3 =>
                  val dh = header.struct(8).getOrElse(fail("no data page v2 header"))
                  val n = dh.int(1).getOrElse(0L).toInt
                  val defLen = dh.int(5).getOrElse(0L).toInt
                  val repLen = dh.int(6).getOrElse(0L).toInt
                  if repLen != 0 then fail("repetition levels are not supported")
                  val defs =
                    if maxDef == 0 then Array.fill(n)(0) else rleHybrid(raw, 0, defLen, 1, n)
                  val valuesRaw = java.util.Arrays.copyOfRange(raw, defLen, raw.length)
                  val body =
                    if dh.bool(7).getOrElse(true) then
                      decompress(codec, valuesRaw, uncompressed - defLen)
                    else valuesRaw
                  emit(body, 0, body.length, dh.int(4).getOrElse(0L).toInt, defs, maxDef, dict, f)
                  read += n
                case 1 => ()
                case t => fail(s"unknown page type $t")
            total += read
          }
        finally file.close()
        if total != ft.numRows then fail(s"read $total values, footer says ${ft.numRows} rows")
        Right(total)
      catch case NonFatal(e) => Left(s"$path: ${e.getMessage}")
    }

  private def emit(
      body: Array[Byte],
      start: Int,
      end: Int,
      encoding: Int,
      defs: Array[Int],
      maxDef: Int,
      dict: Array[String],
      f: Option[String] => Unit
  ): Unit =
    val present = defs.count(_ == maxDef)
    val values: Array[String] = encoding match
      case 0     => plainStrings(body, start, end, present)._1
      case 2 | 8 =>
        if present == 0 then Array.empty
        else
          if start >= end then fail("missing dictionary bit width")
          val width = body(start) & 0xff
          rleHybrid(body, start + 1, end, width, present).map { i =>
            if i < 0 || i >= dict.length then fail(s"dictionary index $i out of range") else dict(i)
          }
      case e => fail(s"unsupported data encoding $e")
    var v = 0
    defs.foreach { d =>
      if d == maxDef then
        f(Some(values(v)))
        v += 1
      else f(None)
    }
