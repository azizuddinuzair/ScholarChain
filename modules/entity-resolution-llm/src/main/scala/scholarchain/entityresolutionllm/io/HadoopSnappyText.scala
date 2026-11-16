package scholarchain.entityresolutionllm.io

import java.io.{BufferedInputStream, DataInputStream, EOFException, InputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

/** Reads the text part files that `modules/hadoop` writes with Hadoop's `SnappyCodec`, without
  * Hadoop or a native library on the classpath (this project depends on `core` and
  * `entityResolution` only).
  *
  * Hadoop's block compressor stream format: repeated blocks of a 4-byte big-endian uncompressed
  * block length, followed by one or more chunks, each a 4-byte big-endian compressed length and
  * that many bytes of raw Snappy data, until the chunks decompress to the block length. Raw Snappy
  * is a varint uncompressed length followed by literal and copy elements
  * (https://github.com/google/snappy/blob/main/format_description.txt).
  *
  * Every structural problem is an exception: a truncated or corrupt file is never read as fewer
  * records.
  */
object HadoopSnappyText:

  /** Largest accepted uncompressed block or chunk (Hadoop's default buffer is 256 KiB). */
  val MaxBlockBytes: Int = 64 * 1024 * 1024

  final class CorruptInput(msg: String) extends RuntimeException(msg)

  /** Decompresses one raw Snappy buffer. */
  def decompressRaw(in: Array[Byte]): Array[Byte] =
    var i = 0
    def byte(): Int =
      if i >= in.length then throw new CorruptInput("raw snappy: unexpected end of input")
      val b = in(i) & 0xff
      i += 1
      b
    var n = 0L
    var shift = 0
    var more = true
    while more do
      val c = byte()
      n |= (c & 0x7fL) << shift
      shift += 7
      more = c >= 0x80
      if shift > 35 then throw new CorruptInput("raw snappy: length varint too long")
    if n > MaxBlockBytes then throw new CorruptInput(s"raw snappy: length $n is too large")
    val out = new Array[Byte](n.toInt)
    var o = 0
    def le(k: Int): Int =
      var v = 0
      var j = 0
      while j < k do
        v |= byte() << (8 * j)
        j += 1
      v
    while i < in.length do
      val tag = byte()
      (tag & 3) match
        case 0 =>
          var len = tag >>> 2
          if len >= 60 then len = le(len - 59)
          len += 1
          if len <= 0 || i + len > in.length || o + len > out.length then
            throw new CorruptInput("raw snappy: literal out of range")
          System.arraycopy(in, i, out, o, len)
          i += len
          o += len
        case t =>
          val (len, off) = t match
            case 1 =>
              val l = ((tag >>> 2) & 7) + 4
              (l, ((tag >>> 5) << 8) | byte())
            case 2 => ((tag >>> 2) + 1, le(2))
            case _ => ((tag >>> 2) + 1, le(4))
          if off <= 0 || off > o || o + len > out.length then
            throw new CorruptInput("raw snappy: copy out of range")
          var j = 0
          while j < len do
            out(o) = out(o - off)
            o += 1
            j += 1
    if o != out.length then
      throw new CorruptInput(s"raw snappy: produced $o bytes, header said ${out.length}")
    out

  private def readInt(in: DataInputStream, allowEof: Boolean): Option[Int] =
    val b0 = in.read()
    if b0 < 0 then
      if allowEof then None else throw new CorruptInput("hadoop snappy: truncated length")
    else
      val rest =
        try (in.readUnsignedByte() << 16) | (in.readUnsignedByte() << 8) | in.readUnsignedByte()
        catch case _: EOFException => throw new CorruptInput("hadoop snappy: truncated length")
      Some((b0 << 24) | rest)

  /** The decompressed bytes of one Hadoop Snappy stream, block by block. */
  def blocks(raw: InputStream): Iterator[Array[Byte]] =
    val in = new DataInputStream(new BufferedInputStream(raw, 1 << 16))
    new Iterator[Array[Byte]]:
      private var nextBlock: Option[Array[Byte]] = advance()
      private def advance(): Option[Array[Byte]] =
        readInt(in, allowEof = true).map { total =>
          if total < 0 || total > MaxBlockBytes then
            throw new CorruptInput(s"hadoop snappy: block length $total out of range")
          val out = new java.io.ByteArrayOutputStream(total)
          while out.size < total do
            val cl = readInt(in, allowEof = false).get
            if cl <= 0 || cl > MaxBlockBytes then
              throw new CorruptInput(s"hadoop snappy: chunk length $cl out of range")
            val chunk = new Array[Byte](cl)
            try in.readFully(chunk)
            catch case _: EOFException => throw new CorruptInput("hadoop snappy: truncated chunk")
            out.write(decompressRaw(chunk))
          if out.size != total then
            throw new CorruptInput(s"hadoop snappy: block is ${out.size} bytes, header said $total")
          out.toByteArray
        }
      def hasNext: Boolean = nextBlock.isDefined
      def next(): Array[Byte] =
        val b = nextBlock.getOrElse(throw new NoSuchElementException)
        nextBlock = advance()
        b

  /** The UTF-8 lines of one part file, in order (a line may span blocks). The last line must end
    * with a newline, as Hadoop's text output writes it.
    */
  def lines(file: Path): Iterator[String] =
    val stream = Files.newInputStream(file)
    val bs = blocks(stream)
    val pending = new java.io.ByteArrayOutputStream()
    val ready = scala.collection.mutable.Queue.empty[String]
    var closed = false
    def fill(): Unit =
      while ready.isEmpty && !closed do
        if bs.hasNext then
          val b = bs.next()
          var start = 0
          var k = 0
          while k < b.length do
            if b(k) == '\n'.toByte then
              pending.write(b, start, k - start)
              ready.enqueue(new String(pending.toByteArray, StandardCharsets.UTF_8))
              pending.reset()
              start = k + 1
            k += 1
          pending.write(b, start, b.length - start)
        else
          stream.close()
          closed = true
          if pending.size > 0 then
            throw new CorruptInput(s"$file: the last line has no newline (truncated output?)")
    new Iterator[String]:
      def hasNext: Boolean =
        fill()
        ready.nonEmpty
      def next(): String =
        fill()
        if ready.isEmpty then throw new NoSuchElementException
        ready.dequeue()

  /** The part files of one output directory (`part-*`, sorted by name; hidden and CRC files are
    * skipped). Refused when the directory has none.
    */
  def partFiles(dir: Path): Vector[Path] =
    if !Files.isDirectory(dir) then throw new CorruptInput(s"$dir is not a directory")
    val s = Files.list(dir)
    val parts =
      try
        s.iterator.asScala
          .filter(p => p.getFileName.toString.startsWith("part-"))
          .toVector
          .sortBy(_.getFileName.toString)
      finally s.close()
    if parts.isEmpty then throw new CorruptInput(s"$dir has no part files")
    parts

  /** Every line of every part file of `dir`, in part-file order. */
  def allLines(dir: Path): Iterator[String] =
    partFiles(dir).iterator.flatMap(lines)
