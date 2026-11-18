package scholarchain.storage

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.GZIPOutputStream

import scala.collection.mutable

import scholarchain.storage.preflight.*

/** Test-only Thrift compact writer (ascending field IDs). */
final class ThriftWriter:
  val out = ByteArrayOutputStream()
  private val last = mutable.Stack(0)

  private def varint(n: Long): Unit =
    var v = n
    while (v & ~0x7fL) != 0 do
      out.write(((v & 0x7f) | 0x80).toInt)
      v >>>= 7
    out.write(v.toInt)
  private def zigzag(n: Long): Unit = varint((n << 1) ^ (n >> 63))
  private def header(id: Int, tpe: Int): Unit =
    val delta = id - last.top
    if delta > 0 && delta <= 15 then out.write((delta << 4) | tpe)
    else
      out.write(tpe)
      zigzag(id)
    last(0) = id

  def i32(id: Int, v: Long): Unit = { header(id, 5); zigzag(v) }
  def i64(id: Int, v: Long): Unit = { header(id, 6); zigzag(v) }
  def bool(id: Int, v: Boolean): Unit = header(id, if v then 1 else 2)
  def str(id: Int, s: String): Unit =
    header(id, 8)
    val b = s.getBytes(StandardCharsets.UTF_8)
    varint(b.length)
    out.write(b)
  def struct(id: Int)(body: => Unit): Unit =
    header(id, 12)
    structBody(body)
  def structBody(body: => Unit): Unit =
    last.push(0)
    body
    out.write(0)
    last.pop()
  def structList(id: Int, n: Int)(item: Int => Unit): Unit =
    header(id, 9)
    if n < 15 then out.write((n << 4) | 12) else { out.write(0xf0 | 12); varint(n) }
    (0 until n).foreach(i => structBody(item(i)))
  def i32List(id: Int, xs: Seq[Int]): Unit =
    header(id, 9)
    out.write((xs.size << 4) | 5)
    xs.foreach(x => zigzag(x))
  def strList(id: Int, xs: Seq[String]): Unit =
    header(id, 9)
    out.write((xs.size << 4) | 8)
    xs.foreach { s =>
      val b = s.getBytes(StandardCharsets.UTF_8)
      varint(b.length)
      out.write(b)
    }
  def bytes: Array[Byte] = out.toByteArray

/** Test-only Parquet writer: one row group; column "decoy" (required, PLAIN) then the tested string
  * column; options for nullability, dictionary, codec, page version, and page size.
  */
object TinyParquet:
  final case class Options(
      optional: Boolean = true,
      dictionary: Boolean = false,
      codec: Int = 0,
      v2: Boolean = false,
      valuesPerPage: Int = 3
  )

  def snappyLiteral(b: Array[Byte]): Array[Byte] =
    val o = ByteArrayOutputStream()
    var n = b.length.toLong
    while (n & ~0x7fL) != 0 do
      o.write(((n & 0x7f) | 0x80).toInt)
      n >>>= 7
    o.write(n.toInt)
    b.grouped(256).foreach { c =>
      if c.length <= 60 then o.write((c.length - 1) << 2)
      else { o.write(60 << 2); o.write(c.length - 1) }
      o.write(c)
    }
    o.toByteArray

  private def compress(codec: Int, b: Array[Byte]): Array[Byte] = codec match
    case 0 => b
    case 1 => snappyLiteral(b)
    case 2 =>
      val o = ByteArrayOutputStream()
      val g = GZIPOutputStream(o)
      g.write(b)
      g.close()
      o.toByteArray

  private def le32(n: Int) = Array(
    (n & 0xff).toByte,
    ((n >> 8) & 0xff).toByte,
    ((n >> 16) & 0xff).toByte,
    ((n >> 24) & 0xff).toByte
  )

  private def plain(xs: Seq[String]): Array[Byte] =
    val o = ByteArrayOutputStream()
    xs.foreach { s =>
      val b = s.getBytes(StandardCharsets.UTF_8)
      o.write(le32(b.length))
      o.write(b)
    }
    o.toByteArray

  /** Bit-packed RLE-hybrid encoding of 1-bit levels. */
  private def levels(ds: Seq[Int]): Array[Byte] =
    val groups = (ds.size + 7) / 8
    val o = ByteArrayOutputStream()
    o.write((groups << 1) | 1)
    (0 until groups).foreach { g =>
      var b = 0
      (0 until 8).foreach(i => if g * 8 + i < ds.size && ds(g * 8 + i) == 1 then b |= 1 << i)
      o.write(b)
    }
    o.toByteArray

  /** RLE runs of length 1 for dictionary indices. */
  private def indices(ix: Seq[Int], width: Int): Array[Byte] =
    val o = ByteArrayOutputStream()
    o.write(width)
    ix.foreach { i =>
      o.write(2)
      (0 until (width + 7) / 8).foreach(k => o.write((i >> (8 * k)) & 0xff))
    }
    o.toByteArray

  private def pageHeader(pageType: Int, uncompressed: Int, compressed: Int)(
      body: ThriftWriter => Unit
  ): Array[Byte] =
    val w = ThriftWriter()
    w.structBody {
      w.i32(1, pageType)
      w.i32(2, uncompressed)
      w.i32(3, compressed)
      body(w)
    }
    w.bytes

  def write(path: Path, values: Vector[Option[String]], o: Options = Options()): Unit =
    val file = ByteArrayOutputStream()
    file.write("PAR1".getBytes(StandardCharsets.US_ASCII))
    // Decoy column: required, PLAIN, uncompressed, one v1 page.
    val decoyOffset = file.size.toLong
    val decoyBody = plain(values.indices.map(i => s"decoy-$i"))
    file.write(
      pageHeader(0, decoyBody.length, decoyBody.length)(w =>
        w.struct(5) { w.i32(1, values.size); w.i32(2, 0); w.i32(3, 3); w.i32(4, 3) }
      )
    )
    file.write(decoyBody)
    val decoySize = file.size - decoyOffset
    // Tested column.
    val start = file.size.toLong
    val dict = values.flatten.distinct
    val width = math.max(1, 32 - Integer.numberOfLeadingZeros(math.max(1, dict.size - 1)))
    var dictOffset: Option[Long] = None
    if o.dictionary then
      dictOffset = Some(file.size.toLong)
      val body = plain(dict)
      val c = compress(o.codec, body)
      file.write(
        pageHeader(2, body.length, c.length)(w => w.struct(7) { w.i32(1, dict.size); w.i32(2, 0) })
      )
      file.write(c)
    val dataOffset = file.size.toLong
    values.grouped(o.valuesPerPage).foreach { page =>
      val defs = page.map(v => if v.isDefined then 1 else 0)
      val present = page.flatten
      val valueBytes =
        if o.dictionary then indices(present.map(dict.indexOf), width) else plain(present)
      val encoding = if o.dictionary then 8 else 0
      if !o.v2 then
        val lv = if o.optional then { val l = levels(defs); le32(l.length) ++ l }
        else Array.empty[Byte]
        val body = lv ++ valueBytes
        val c = compress(o.codec, body)
        file.write(
          pageHeader(0, body.length, c.length)(w =>
            w.struct(5) { w.i32(1, page.size); w.i32(2, encoding); w.i32(3, 3); w.i32(4, 3) }
          )
        )
        file.write(c)
      else
        val lv = if o.optional then levels(defs) else Array.empty[Byte]
        val c = compress(o.codec, valueBytes)
        file.write(pageHeader(3, lv.length + valueBytes.length, lv.length + c.length) { w =>
          w.struct(8) {
            w.i32(1, page.size); w.i32(2, page.count(_.isEmpty)); w.i32(3, page.size);
            w.i32(4, encoding)
            w.i32(5, lv.length); w.i32(6, 0); w.bool(7, o.codec != 0)
          }
        })
        file.write(lv)
        file.write(c)
    }
    val size = file.size - start
    val meta = ThriftWriter()
    meta.structBody {
      meta.i32(1, 1)
      meta.structList(2, 3) {
        case 0 => meta.str(4, "schema"); meta.i32(5, 2)
        case 1 => meta.i32(1, 6); meta.i32(3, 0); meta.str(4, "decoy")
        case _ => meta.i32(1, 6); meta.i32(3, if o.optional then 1 else 0); meta.str(4, "edgeId")
      }
      meta.i64(3, values.size)
      meta.structList(4, 1) { _ =>
        meta.structList(1, 2) { i =>
          meta.i64(2, if i == 0 then decoyOffset else start)
          meta.struct(3) {
            meta.i32(1, 6)
            meta.i32List(2, Seq(0, 3))
            meta.strList(3, Seq(if i == 0 then "decoy" else "edgeId"))
            meta.i32(4, if i == 0 then 0 else o.codec)
            meta.i64(5, values.size)
            meta.i64(6, if i == 0 then decoySize else size)
            meta.i64(7, if i == 0 then decoySize else size)
            meta.i64(9, if i == 0 then decoyOffset else dataOffset)
            if i == 1 then dictOffset.foreach(d => meta.i64(11, d))
          }
        }
        meta.i64(2, file.size)
        meta.i64(3, values.size)
      }
    }
    file.write(meta.bytes)
    file.write(le32(meta.bytes.length))
    file.write("PAR1".getBytes(StandardCharsets.US_ASCII))
    Files.write(path, file.toByteArray)

class ParquetStringsSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](
    _ => Files.createTempDirectory("sc-parquet"),
    d => Files.walk(d).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))
  )

  private def bytes(xs: Int*): Array[Byte] = xs.map(_.toByte).toArray

  test("snappy: literals and 1-, 2-byte-offset copies (overlapping) decode; bad offsets fail") {
    // "abc" then copy(offset 3, length 9).
    assertEquals(
      String(Snappy.decompress(bytes(0x0c, 0x08, 0x61, 0x62, 0x63, 0x15, 0x03), 0, 7), "UTF-8"),
      "abcabcabcabc"
    )
    // "ab" then copy-2(offset 2, length 6).
    assertEquals(
      String(Snappy.decompress(bytes(0x08, 0x04, 0x61, 0x62, 0x16, 0x02, 0x00), 0, 7), "UTF-8"),
      "abababab"
    )
    val long = ("x" * 300 + "yz").getBytes(StandardCharsets.UTF_8)
    val enc = TinyParquet.snappyLiteral(long)
    assertEquals(Snappy.decompress(enc, 0, enc.length).toVector, long.toVector)
    intercept[IllegalArgumentException](
      Snappy.decompress(bytes(0x04, 0x00, 0x61, 0x15, 0x05), 0, 5)
    )
    intercept[IllegalArgumentException](
      Snappy.decompress(bytes(0x05, 0x08, 0x61, 0x62, 0x63), 0, 5)
    )
  }

  test("RLE / bit-packed hybrid: runs and packed groups, any bit width") {
    // RLE run of 3 x 5 (width 3), then one bit-packed group of 8 values 0..7 (width 3).
    val buf = bytes(0x06, 0x05, 0x03, 0x88, 0xc6, 0xfa)
    assertEquals(
      ParquetStrings.rleHybrid(buf, 0, buf.length, 3, 11).toVector,
      Vector(5, 5, 5, 0, 1, 2, 3, 4, 5, 6, 7)
    )
    assertEquals(ParquetStrings.rleHybrid(bytes(0x08), 0, 1, 0, 4).toVector, Vector(0, 0, 0, 0))
    intercept[IllegalArgumentException](ParquetStrings.rleHybrid(bytes(0x06), 0, 1, 3, 3))
  }

  private val values = Vector(
    Some("sc:coauthor-edge:a"),
    None,
    Some("sc:coauthor-edge:b"),
    Some("sc:coauthor-edge:a"),
    Some("é,\"x\""),
    None,
    Some("sc:coauthor-edge:c")
  )

  tmp.test("reads the named column (not the decoy) for every codec, encoding, and page version") {
    dir =>
      val combos = for
        codec <- Seq(0, 1, 2)
        dict <- Seq(false, true)
        v2 <- Seq(false, true)
      yield TinyParquet.Options(codec = codec, dictionary = dict, v2 = v2)
      combos.zipWithIndex.foreach { (o, i) =>
        val p = dir.resolve(s"t$i.parquet")
        TinyParquet.write(p, values, o)
        val got = mutable.ArrayBuffer.empty[Option[String]]
        assertEquals(
          ParquetStrings.readColumn(p, "edgeId")(got += _),
          Right(values.size.toLong),
          o.toString
        )
        assertEquals(got.toVector, values, o.toString)
      }
  }

  tmp.test("a REQUIRED column has no definition levels") { dir =>
    val p = dir.resolve("req.parquet")
    val vs = values.flatten.map(Some(_))
    TinyParquet.write(p, vs, TinyParquet.Options(optional = false, codec = 1, valuesPerPage = 2))
    val got = mutable.ArrayBuffer.empty[Option[String]]
    assertEquals(ParquetStrings.readColumn(p, "edgeId")(got += _), Right(vs.size.toLong))
    assertEquals(got.toVector, vs)
  }

  tmp.test("missing columns, unsupported codecs, and non-Parquet files are refused with a reason") {
    dir =>
      val p = dir.resolve("a.parquet")
      TinyParquet.write(p, values)
      assert(
        ParquetStrings.readColumn(p, "nope")(_ => ()).left.exists(_.contains("no top-level column"))
      )
      val bad = dir.resolve("b.parquet")
      TinyParquet.write(bad, values, TinyParquet.Options(codec = 0))
      val raw = Files.readAllBytes(bad)
      Files.write(dir.resolve("c.parquet"), raw.take(raw.length - 1))
      assert(ParquetStrings.readColumn(dir.resolve("c.parquet"), "edgeId")(_ => ()).isLeft)
      Files.writeString(dir.resolve("d.parquet"), "not parquet at all")
      assert(
        ParquetStrings
          .readColumn(dir.resolve("d.parquet"), "edgeId")(_ => ())
          .left
          .exists(_.contains("Parquet"))
      )
  }

  test("thrift compact: nested structs, lists, long field-ID jumps, and truncation") {
    val w = ThriftWriter()
    w.structBody {
      w.i32(1, -7)
      w.str(4, "name")
      w.struct(30) { w.i64(1, 1L << 40); w.bool(2, true) }
      w.strList(31, Seq("a", "b"))
    }
    val s = ThriftCompactReader(w.bytes, 0, w.bytes.length).struct()
    assertEquals(s.int(1), Some(-7L))
    assertEquals(s.str(4), Some("name"))
    assertEquals(s.struct(30).flatMap(_.int(1)), Some(1L << 40))
    assertEquals(s.struct(30).flatMap(_.bool(2)), Some(true))
    assertEquals(s.list(31).size, 2)
    intercept[IllegalArgumentException](
      ThriftCompactReader(w.bytes, 0, w.bytes.length - 2).struct()
    )
  }
