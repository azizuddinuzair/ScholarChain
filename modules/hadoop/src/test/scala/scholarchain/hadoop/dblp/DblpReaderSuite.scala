package scholarchain.hadoop.dblp

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.GZIPOutputStream

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{Path => HPath}
import org.apache.hadoop.mapreduce.{Job, TaskAttemptID}
import org.apache.hadoop.mapreduce.lib.input.FileInputFormat
import org.apache.hadoop.mapreduce.task.TaskAttemptContextImpl

import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.common.Settings

/** Record boundaries of the DBLP XML input format: whole file, every split size, gzip, and the
  * truncated final record.
  */
class DblpReaderSuite extends munit.FunSuite:
  final case class Rec(
      offset: Long,
      recordType: String,
      truncated: Boolean,
      tooLarge: Boolean,
      text: String
  )

  private def read(
      file: Path,
      maxSplit: Long = Long.MaxValue,
      maxRecordBytes: Int = 1 << 24
  ): Vector[Rec] =
    val conf = new Configuration()
    conf.set("fs.defaultFS", "file:///")
    conf.setInt(Settings.DblpMaxRecordBytes, maxRecordBytes)
    val job = Job.getInstance(conf)
    FileInputFormat.setInputPaths(job, new HPath(file.toString))
    FileInputFormat.setMaxInputSplitSize(job, maxSplit)
    FileInputFormat.setMinInputSplitSize(job, 1L)
    val format = new DblpXmlInputFormat
    val splits = format.getSplits(job).asScala.toVector
    splits.flatMap { split =>
      val ctx = new TaskAttemptContextImpl(job.getConfiguration, new TaskAttemptID())
      val reader = format.createRecordReader(split, ctx)
      reader.initialize(split, ctx)
      val out = Vector.newBuilder[Rec]
      while reader.nextKeyValue() do
        val v = reader.getCurrentValue
        out += Rec(
          v.offset,
          v.recordType,
          v.truncated,
          v.tooLarge,
          new String(v.bytes, StandardCharsets.ISO_8859_1)
        )
      reader.close()
      out.result()
    }

  private val mini = TestSupport.fixture("dblp/mini.xml")

  test("reads every top-level record of the fixture in document order, last one truncated") {
    val recs = read(mini)
    assertEquals(
      recs.map(_.recordType),
      Vector(
        "article",
        "inproceedings",
        "inproceedings",
        "www",
        "proceedings",
        "incollection",
        "article",
        "article",
        "article",
        "inproceedings",
        "article",
        "article"
      )
    )
    assertEquals(recs.map(_.truncated), Vector.fill(11)(false) :+ true)
    assert(
      recs.head.text.startsWith("<article mdate=\"2020-01-01\" key=\"journals/tst/AlphaGD20\">")
    )
    assert(recs.head.text.endsWith("</article>"))
    // Records that touch each other (</article><inproceedings ...>) are still separated.
    assert(recs(1).text.startsWith("<inproceedings mdate=\"2021-01-01\" key=\"conf/tst/Solo21\">"))
    assert(!recs.exists(_.text.contains("<dblp>")))
  }

  test("every split size yields the same records exactly once (records near split boundaries)") {
    val whole = read(mini)
    val size = Files.size(mini)
    for maxSplit <- Vector(1L, 7L, 64L, 97L, 200L, 333L, 1000L, size - 1, size) do
      val split = read(mini, maxSplit)
      assertEquals(split.map(_.offset), whole.map(_.offset), s"offsets, split size $maxSplit")
      assertEquals(split, whole, s"records, split size $maxSplit")
  }

  test("a split that starts inside a record does not emit the record's tail") {
    val whole = read(mini)
    // A split boundary one byte after the first record starts.
    val split = read(mini, whole.head.offset + 1)
    assertEquals(split.count(_.offset == whole.head.offset), 1)
  }

  test("gzip input (including a truncated gzip prefix) is read by one reader and ends cleanly") {
    val dir = TestSupport.workDir("gzip")
    val bytes = Files.readAllBytes(mini)
    val bos = new ByteArrayOutputStream()
    val gz = new GZIPOutputStream(bos)
    gz.write(bytes)
    gz.close()
    val full = dir.resolve("mini.xml.gz.prefix-full")
    Files.write(full, bos.toByteArray)
    assertEquals(read(full, maxSplit = 50L), read(mini))
    // Cut the compressed stream in the middle: complete records before the cut, then a truncated
    // record, and no exception from the decompressor.
    val cut = dir.resolve("mini.xml.gz.prefix-cut")
    Files.write(cut, bos.toByteArray.take(bos.size() * 2 / 3))
    val partial = read(cut, maxSplit = 50L)
    val whole = read(mini)
    assert(partial.nonEmpty && partial.size < whole.size, s"${partial.size} of ${whole.size}")
    assertEquals(partial.init, whole.take(partial.size - 1))
    assert(partial.last.truncated || partial.last == whole(partial.size - 1))
  }

  test("a record larger than the byte limit is flagged too large and not buffered whole") {
    val recs = read(mini, maxRecordBytes = 120)
    val big =
      recs.find(_.text.startsWith("<article mdate=\"2020-01-01\" key=\"journals/tst/AlphaGD20\""))
    assert(big.exists(_.tooLarge))
    assert(big.exists(_.text.length <= 120))
    assertEquals(recs.size, read(mini).size)
  }

  // Repair 04 (review M1, M2, M3): XML lexical context.
  private val lexical = TestSupport.fixture("dblp/lexical.xml")

  private def keyOf(r: Rec): String = "key=\"([^\"]*)\"".r.findFirstMatchIn(r.text).get.group(1)

  test("comments, CDATA, PIs, and the DOCTYPE subset never start or end a record (M1)") {
    val recs = read(lexical)
    assertEquals(
      recs.map(keyOf),
      Vector(
        "journals/lex/One20",
        "journals/lex/Empty20",
        "journals/lex/Attr20",
        "conf/lex/Spaced20",
        "journals/lex/Open20",
        "journals/lex/AfterOpen20",
        "journals/lex/Last20"
      )
    )
    assert(!recs.exists(r => r.text.startsWith("<article key=\"x/")), recs.map(_.text).toString)
    // The CDATA section holding `</article>` stays inside its record.
    assert(recs.head.text.endsWith("<year>2020</year></article>"), recs.head.text)
    assert(recs.head.text.contains("<![CDATA[ quoting <article key=\"x/cdata/D1\">"))
    // A comment holding the record's own end tag does not end it.
    assert(recs(3).text.contains("<title>Spaced end</title>"), recs(3).text)
  }

  test("a self-closing record with attributes is one complete record (M2)") {
    val recs = read(lexical)
    assertEquals(recs(1).text, "<article key=\"journals/lex/Empty20\" mdate=\"2020-01-01\"/>")
    assert(!recs(1).truncated)
    // `/>` and `>` inside a quoted attribute value do not end the start tag.
    assert(recs(2).text.contains("<title>Attribute with angle</title>"), recs(2).text)
  }

  test("end tags with whitespace before '>' are recognized (M3)") {
    val recs = read(lexical)
    assert(recs(2).text.endsWith("</article\n>"), recs(2).text)
    assert(recs(3).text.endsWith("</inproceedings   >"), recs(3).text)
    assertEquals(recs(3).recordType, "inproceedings")
    assert(!recs(2).truncated && !recs(3).truncated)
  }

  test("an unclosed record ends where the next record starts and does not swallow it (M3)") {
    val recs = read(lexical)
    val open = recs(4)
    assert(open.truncated)
    assert(open.text.endsWith("<year>2020</year>\n"), open.text)
    assert(!open.text.contains("AfterOpen20"))
    assertEquals(keyOf(recs(5)), "journals/lex/AfterOpen20")
    assert(!recs(5).truncated)
  }

  test("the lexical fixture yields the same records at every split size (M1)") {
    val whole = read(lexical)
    val size = Files.size(lexical)
    (1L to size).foreach(s => assertEquals(read(lexical, s), whole, s"split size $s"))
  }

  test("split boundaries are aligned to record starts (never inside markup)") {
    val conf = new Configuration()
    conf.set("fs.defaultFS", "file:///")
    val job = Job.getInstance(conf)
    FileInputFormat.setInputPaths(job, new HPath(lexical.toString))
    FileInputFormat.setMaxInputSplitSize(job, 40L)
    FileInputFormat.setMinInputSplitSize(job, 1L)
    val splits = new DblpXmlInputFormat()
      .getSplits(job)
      .asScala
      .toVector
      .map(_.asInstanceOf[org.apache.hadoop.mapreduce.lib.input.FileSplit])
    val offsets = read(lexical).map(_.offset).toSet
    assertEquals(splits.head.getStart, 0L)
    splits.tail.foreach(s => assert(offsets.contains(s.getStart), s"split at ${s.getStart}"))
    splits.sliding(2).foreach {
      case Vector(a, b) => assertEquals(a.getStart + a.getLength, b.getStart)
      case _            => ()
    }
    assertEquals(splits.last.getStart + splits.last.getLength, Files.size(lexical))
  }

  test("the declared encoding is read from the XML declaration") {
    val conf = new Configuration()
    val fs = new HPath(mini.toString).getFileSystem(conf)
    assertEquals(DblpInput.declaredEncoding(fs, new HPath(mini.toString)), "ISO-8859-1")
    val utf = TestSupport.fixture("dblp/unicode-utf8.xml")
    assertEquals(DblpInput.declaredEncoding(fs, new HPath(utf.toString)), "UTF-8")
  }
