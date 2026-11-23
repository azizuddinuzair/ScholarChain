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

import scholarchain.core.ids.TextHash
import scholarchain.hadoop.{TestConfig, TestSupport}
import scholarchain.hadoop.common.Settings

/** Record boundaries of the DBLP XML input format: whole file, every split size, gzip, and the
  * truncated final record.
  *
  * D75: every test's timeout comes from test configuration (`dblpReader.timeoutSeconds` in
  * `hadoop-test.properties`, larger than munit's 30 s default). The every-split-size tests read
  * each distinct split once ([[SplitCache]]), and a separate guard fails if the reader becomes
  * pathologically slow (`dblpReader.throughputBudgetSeconds`).
  */
class DblpReaderSuite extends munit.FunSuite:
  override val munitTimeout =
    scala.concurrent.duration.Duration(TestConfig.seconds("dblpReader.timeoutSeconds"), "s")

  final case class Rec(
      offset: Long,
      recordType: String,
      truncated: Boolean,
      tooLarge: Boolean,
      text: String,
      fullHash: Option[String] = None
  )

  /** Records and unknown-element count of each split already read, by (file, start, length, record
    * limit). The reader is deterministic for a given split, and the input format aligns split
    * boundaries to record starts, so many split sizes produce the same splits: reading each
    * distinct split once checks exactly the same splits as reading all of them, at a fraction of
    * the cost (D75).
    */
  private final class SplitCache:
    val entries =
      scala.collection.mutable.HashMap.empty[(String, Long, Long, Int), (Vector[Rec], Long)]
    var hits = 0L

  private def read(
      file: Path,
      maxSplit: Long = Long.MaxValue,
      maxRecordBytes: Int = 1 << 24,
      cache: Option[SplitCache] = None
  ): Vector[Rec] = readCounting(file, maxSplit, maxRecordBytes, cache)._1

  /** A job configuration with Hadoop's default resources parsed once (D75). Building a fresh
    * `Configuration` and `Job` per read parses the default XML resources again each time, which
    * dominated the every-split-size tests (about 1,300 reads each); a copy of this one does not.
    */
  private lazy val baseConf: Configuration =
    val c = Job.getInstance(new Configuration()).getConfiguration
    c.set("fs.defaultFS", "file:///")
    c.size() // forces the default resources to load now
    c

  /** The records of every split, and the sum of the readers' unknown top-level element counts. */
  private def readCounting(
      file: Path,
      maxSplit: Long = Long.MaxValue,
      maxRecordBytes: Int = 1 << 24,
      cache: Option[SplitCache] = None
  ): (Vector[Rec], Long) =
    val conf = new Configuration(baseConf)
    conf.setInt(Settings.DblpMaxRecordBytes, maxRecordBytes)
    val job = Job.getInstance(conf)
    FileInputFormat.setInputPaths(job, new HPath(file.toString))
    FileInputFormat.setMaxInputSplitSize(job, maxSplit)
    FileInputFormat.setMinInputSplitSize(job, 1L)
    val format = new DblpXmlInputFormat
    val splits = format.getSplits(job).asScala.toVector
    var unknown = 0L
    def readSplit(split: org.apache.hadoop.mapreduce.InputSplit): (Vector[Rec], Long) =
      val ctx = new TaskAttemptContextImpl(job.getConfiguration, new TaskAttemptID())
      val reader = format.createRecordReader(split, ctx).asInstanceOf[DblpRecordReader]
      reader.initialize(split, ctx)
      val out = Vector.newBuilder[Rec]
      while reader.nextKeyValue() do
        val v = reader.getCurrentValue
        out += Rec(
          v.offset,
          v.recordType,
          v.truncated,
          v.tooLarge,
          new String(v.bytes, StandardCharsets.ISO_8859_1),
          v.fullHash
        )
      val u = reader.unknownTopLevelElements
      reader.close()
      (out.result(), u)
    val recs = splits.flatMap { split =>
      val (r, u) = cache match
        case None    => readSplit(split)
        case Some(c) =>
          val fs = split.asInstanceOf[org.apache.hadoop.mapreduce.lib.input.FileSplit]
          val k = (file.toString, fs.getStart, fs.getLength, maxRecordBytes)
          c.entries.get(k) match
            case Some(hit) =>
              c.hits += 1
              hit
            case None =>
              val v = readSplit(split)
              c.entries(k) = v
              v
      unknown += u
      r
    }
    (recs, unknown)

  private def writeFile(name: String, text: String, charset: java.nio.charset.Charset): Path =
    val f = TestSupport.workDir("reader").resolve(name)
    Files.write(f, text.getBytes(charset))
    f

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
    // Every split size is still checked; each distinct split is read once (D75).
    val cache = new SplitCache
    (1L to size).foreach(s =>
      assertEquals(read(lexical, s, cache = Some(cache)), whole, s"split size $s")
    )
    assert(
      cache.entries.nonEmpty && cache.hits > 0,
      s"${cache.entries.size} splits, ${cache.hits} hits"
    )
  }

  // D75: the guard against a pathologically slow reader, independent of the fixture tests above.
  test("reader slowness guard: a ~4 MB lexical document is read within the configured budget") {
    val n = 25000
    val records = (0 until n).map { i =>
      s"<article key=\"perf/r$i\" mdate=\"2020-01-01\"><!-- </article> <article key=\"x/c$i\"> -->" +
        s"<title>Title $i <![CDATA[ </article> ]]> &amp; more</title><author>Author $i</author>" +
        "<year>2020</year></article>"
    }
    val f = writeFile("perf.xml", doc(records*), StandardCharsets.UTF_8)
    assert(Files.size(f) > 3L * 1024 * 1024, s"${Files.size(f)} bytes")
    val budget = TestConfig.seconds("dblpReader.throughputBudgetSeconds")
    val started = System.nanoTime()
    val whole = read(f)
    val split = read(f, maxSplit = 256L * 1024)
    val secs = (System.nanoTime() - started) / 1e9
    assertEquals(whole.size, n)
    assert(whole.forall(r => !r.truncated && !r.tooLarge))
    assertEquals(keyOf(whole.last), s"perf/r${n - 1}")
    assertEquals(split, whole)
    assert(secs <= budget.toDouble, f"read took $secs%.1f s, budget $budget s")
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

  // Phase 5 Session B, carried Phase 4 review findings H1 to H3.

  private def doc(records: String*): String =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" + records.mkString("\n") + "\n</dblp>\n"

  test("an unclosed attribute quote does not swallow the records after it (H1)") {
    val bad = "<article key=\"h1/a><title>T</title></article>"
    val next = "<article key=\"h1/c\"><title>U</title></article>"
    val last = "<inproceedings key=\"h1/e\"><title>V</title></inproceedings>"
    val f = writeFile("h1.xml", doc(bad, next, last), StandardCharsets.UTF_8)
    val recs = read(f)
    // Before the fix: one truncated record holding all three (the quote stayed open until the next
    // `"`, flipping parity through every later record).
    assertEquals(recs.map(_.text), Vector(bad, next, last))
    assertEquals(recs.map(_.truncated), Vector(false, false, false))
    assertEquals(recs.map(_.recordType), Vector("article", "article", "inproceedings"))
    val size = Files.size(f)
    val cache = new SplitCache
    (1L to size).foreach(s => assertEquals(read(f, s, cache = Some(cache)), recs, s"split size $s"))
  }

  test("an unclosed quote in an unknown tag outside records does not swallow records (H1)") {
    val f = writeFile(
      "h1-outside.xml",
      doc("<note text=\"open>", "<article key=\"h1/k\"><title>K</title></article>"),
      StandardCharsets.UTF_8
    )
    assertEquals(read(f).map(_.text), Vector("<article key=\"h1/k\"><title>K</title></article>"))
  }

  test("unknown top-level elements are counted once each, at every split size (H2)") {
    val f = writeFile(
      "h2.xml",
      doc(
        "<articel key=\"h2/x/Z\"><author>A</author><title>T</title></articel>",
        "<article key=\"h2/g\"><title>G</title></article>",
        "<article&#32;key=\"h2/x/W\"><title>W</title></article>",
        "<foo/>",
        "<article key=\"h2/i\"><title>I</title></article>"
      ),
      StandardCharsets.UTF_8
    )
    val (recs, unknown) = readCounting(f)
    assertEquals(recs.map(keyOf), Vector("h2/g", "h2/i"))
    // `articel`, `article&#32;...`, and `foo`; not the `dblp` root, and not the elements nested
    // inside an unknown element.
    assertEquals(unknown, 3L)
    val size = Files.size(f)
    val cache = new SplitCache
    (1L to size).foreach { s =>
      val (r, u) = readCounting(f, s, cache = Some(cache))
      assertEquals(r, recs, s"split size $s")
      assertEquals(u, 3L, s"split size $s")
    }
    // The committed fixtures hold no unknown top-level element.
    assertEquals(readCounting(mini)._2, 0L)
    assertEquals(readCounting(lexical)._2, 0L)
  }

  /** A title of `n` characters mixing 1-, 2-, 3-, and 4-byte UTF-8 characters. */
  private def mixed(n: Int, tag: String): String =
    (0 until n).map { i =>
      if i % 7 == 0 then "é"
      else if i % 11 == 0 then "€"
      else if i % 13 == 0 then "😀"
      else "a"
    }.mkString + tag

  test("a too-large record carries the hash of its complete text, not of its prefix (H3)") {
    // Two records over the limit with the same first bytes; the second is long enough to pass the
    // hold-back buffer several times. Both differ only after the limit.
    val pad = mixed(3000, "")
    val a = s"<article key=\"h3/same\"><title>$pad</title><note>one</note></article>"
    val b = s"<article key=\"h3/same\"><title>$pad${mixed(200000, "x")}</title></article>"
    val small = "<article key=\"h3/small\"><title>S</title></article>"
    val f = writeFile("h3.xml", doc(a, b, small), StandardCharsets.UTF_8)
    val recs = read(f, maxRecordBytes = 1024)
    assertEquals(recs.map(_.tooLarge), Vector(true, true, false))
    assertEquals(recs(0).text, recs(1).text) // the same buffered prefix
    assertEquals(recs(0).fullHash, Some(TextHash.of(a)))
    assertEquals(recs(1).fullHash, Some(TextHash.of(b)))
    assertEquals(recs(2).fullHash, None)
    assertEquals(read(f, maxSplit = 5000L, maxRecordBytes = 1024), recs)
  }

  test("an unterminated too-large record's hash excludes the next record's start tag (H3)") {
    val open = s"<article key=\"h3/open\"><title>${mixed(80000, "z")}</title>\n"
    val next = "<article key=\"h3/next\"><title>N</title></article>"
    val f = writeFile("h3-open.xml", doc(open + next), StandardCharsets.UTF_8)
    val recs = read(f, maxRecordBytes = 1024)
    assertEquals(recs.map(_.truncated), Vector(true, false))
    assertEquals(recs(0).fullHash, Some(TextHash.of(open)))
    // Over the limit by fewer bytes than the rewound start tag: no longer too large, no hash.
    val edge = "<article key=\"h3/e\"><title>" + "e" * (1024 - 30) + "</title>"
    val f2 = writeFile("h3-edge.xml", doc(edge + next), StandardCharsets.UTF_8)
    val r2 = read(f2, maxRecordBytes = edge.length + 3)
    assertEquals((r2(0).tooLarge, r2(0).fullHash, r2(0).text), (false, None, edge))
  }

  test("StreamingTextHash equals TextHash of the leniently decoded bytes, in any chunking (H3)") {
    val rnd = new scala.util.Random(441)
    val charsets = Vector("UTF-8", "ISO-8859-1", "windows-1252", "UTF-16LE")
      .map(java.nio.charset.Charset.forName)
    for cs <- charsets; round <- 0 until 20 do
      val bytes = new Array[Byte](rnd.nextInt(40000))
      // Mostly valid text with some random (often malformed) bytes.
      val valid = mixed(bytes.length / 2, "").getBytes(cs)
      System.arraycopy(valid, 0, bytes, 0, math.min(valid.length, bytes.length))
      (0 until bytes.length / 50).foreach(_ =>
        bytes(rnd.nextInt(bytes.length)) = rnd.nextInt.toByte
      )
      val h = new StreamingTextHash(cs)
      var i = 0
      while i < bytes.length do
        val n = math.min(bytes.length - i, 1 + rnd.nextInt(9000))
        h.update(bytes, i, n)
        i += n
      assertEquals(h.finish(), TextHash.of(new String(bytes, cs)), s"$cs round $round")
  }
