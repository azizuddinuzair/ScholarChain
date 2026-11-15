package scholarchain.hadoop.common

import java.nio.file.Files

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.pipeline.{OutputFiles, Pipeline}
import scholarchain.hadoop.sources.{SourceNormalizeJob, SourceTags}

/** Repair 04, review M4: reject excerpts and details fit the `core` limits, which count UTF-16
  * chars, without splitting a surrogate pair or a grapheme cluster; one bad line never stops J02.
  */
class RejectsSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private def cps(points: Int*): String = points.map(p => new String(Character.toChars(p))).mkString
  private val doubleStruckA = cps(0x1d538) // two UTF-16 chars
  private val grinning = cps(0x1f600) // two UTF-16 chars

  private def reject(detail: String, raw: String) =
    Rejects.record(
      Stage.J02.stageId,
      SourceType.OPENALEX,
      None,
      Some("works.jsonl"),
      Some(0L),
      RejectReason.MALFORMED_JSON,
      detail,
      Some(raw),
      TestSupport.runId,
      "s"
    )

  test("an excerpt of supplementary-plane characters fits 256 UTF-16 chars and validates") {
    val r = reject("unexpected end of input", "{\"title\": \"" + doubleStruckA * 300)
    assert(Wire.encode(r).isRight, Wire.encode(r).left.toOption.map(_.map(_.message)).toString)
    val e = r.excerpt.get
    assert(e.length <= RejectRecord.MaxExcerptLength, e.length.toString)
    // Cut on a code point boundary: the last char is not a lone high surrogate.
    assert(!Character.isHighSurrogate(e.charAt(e.length - 1)))
    assertEquals(e.length, 11 + 2 * ((RejectRecord.MaxExcerptLength - 11) / 2))
  }

  test("a detail of emoji fits 512 UTF-16 chars with its ellipsis and validates") {
    val r = reject("bad: " + grinning * 400, "x")
    assert(Wire.encode(r).isRight, Wire.encode(r).left.toOption.map(_.map(_.message)).toString)
    assert(r.detail.length <= RejectRecord.MaxDetailLength, r.detail.length.toString)
    assert(r.detail.endsWith("..."))
    val body = r.detail.stripSuffix("...")
    assert(!Character.isHighSurrogate(body.charAt(body.length - 1)))
  }

  test("truncation never separates a base letter from its combining marks") {
    // "e" + COMBINING ACUTE ACCENT is one grapheme cluster of two chars.
    val cluster = "e" + cps(0x301)
    val s = "a" + cluster * 200
    val cut = Rejects.fitChars(s, 256)
    assert(cut.length <= 256)
    assertEquals(cut.length, 255) // "a" + 127 clusters; a 128th would need 257 chars
    assert(cut.endsWith(cluster))
  }

  test("a first cluster longer than the limit is cut on a code point boundary") {
    val zalgo = "a" + cps(0x301) * 300
    val cut = Rejects.fitChars(zalgo, 10)
    assertEquals(cut.length, 10)
    val astral = doubleStruckA + cps(0x301) * 20 // one cluster starting with a surrogate pair
    val cut2 = Rejects.fitChars(astral, 1)
    assertEquals(cut2, "")
    assertEquals(Rejects.fitChars("short", 256), "short")
  }

  // Repair 04 step 6a: the limit falling on the high surrogate of a code point that continues a
  // cluster (an emoji after a ZWJ, a skin-tone modifier, the second regional indicator of a flag)
  // must not cut the cluster. JDK 17 BreakIterator.getCharacterInstance splits all three, so
  // fitChars uses `\X`; these cases fail when the boundary search sees a lone high surrogate.
  private val family = cps(0x1f468, 0x200d, 0x1f469, 0x200d, 0x1f467, 0x200d, 0x1f466) // 11
  private val thumbs = cps(0x1f44d, 0x1f3fd) // 4
  private val flag = cps(0x1f1fa, 0x1f1f8) // 4

  test("truncation never cuts a ZWJ sequence when the limit falls inside it") {
    // Every offset of the limit within a family: the cut keeps only whole families.
    for pre <- 0 until family.length do
      val s = "x" * pre + family * 30
      val cut = Rejects.fitChars(s, 256)
      val whole = (256 - pre) / family.length
      assertEquals(cut, "x" * pre + family * whole, s"prefix $pre")
  }

  test("truncation never separates an emoji from its skin-tone modifier or a flag's halves") {
    for pre <- 0 until 4 do
      assertEquals(
        Rejects.fitChars("a" * pre + thumbs * 100, 256),
        "a" * pre + thumbs * ((256 - pre) / 4),
        s"thumbs, prefix $pre"
      )
      assertEquals(
        Rejects.fitChars("a" * pre + flag * 100, 256),
        "a" * pre + flag * ((256 - pre) / 4),
        s"flags, prefix $pre"
      )
  }

  test("a reject detail and excerpt keep whole ZWJ sequences within the core limits") {
    val r = reject(family * 100, family * 30)
    assert(Wire.encode(r).isRight, Wire.encode(r).left.toOption.map(_.map(_.message)).toString)
    assertEquals(r.excerpt, Some(family * 23)) // 253 chars; a 24th would need 264
    assertEquals(r.detail, family * 46 + "...") // 506 + 3; a 47th would need 517 + 3
    assert(r.detail.length <= RejectRecord.MaxDetailLength)
  }

  // Repair 04 step 4c: the raw text a reject carries travels through shuffles and internal files as
  // one tab- and newline-free field.
  test("RawText survives its one-field encoding; bad fields do not decode") {
    val raw = "<article key=\"a/b\">\n\t<title>" + grinning * 200 + ",x</title></article>"
    val r = RawText.of(raw)
    assertEquals(r.hash, Some(scholarchain.core.ids.TextHash.of(raw)))
    assertEquals(r.excerpt, Some(Rejects.fitChars(raw, RejectRecord.MaxExcerptLength)))
    assert(!r.encode.exists(c => c == '\t' || c == '\n' || c == '\r'), r.encode)
    assertEquals(RawText.decode(r.encode), Some(r))
    assertEquals(RawText.decode(RawText.Absent.encode), Some(RawText.Absent))
    assertEquals(RawText.decode(RawText.fragment("TST").encode), Some(RawText(Some("TST"), None)))
    assertEquals(RawText.decode("no comma"), None)
    assertEquals(RawText.decode("sha256:short,"), None)
    assertEquals(RawText.decode("," + "!!not base64!!"), None)
    // A reject built from it carries exactly that excerpt and hash.
    val rej = Rejects.withRaw(
      Stage.J01.stageId,
      SourceType.DBLP,
      Some("a/b"),
      None,
      None,
      RejectReason.DUPLICATE_RECORD,
      "dup",
      r,
      TestSupport.runId,
      "s"
    )
    assertEquals((rej.excerpt, rej.rawHash), (r.excerpt, r.hash))
    assertEquals(
      rej,
      reject("dup", raw).copy(
        stageId = Stage.J01.stageId,
        sourceType = SourceType.DBLP,
        sourceRecordKey = Some("a/b"),
        inputName = None,
        byteOffset = None,
        reasonCode = RejectReason.DUPLICATE_RECORD
      )
    )
  }

  test("J02: a duplicate source record's reject carries the raw line's hash, equal across runs") {
    val root = TestSupport.workDir("rejects-j02-dup")
    val file = root.resolve("in/works.jsonl")
    Files.createDirectories(file.getParent)
    val line =
      "{\"id\": \"https://openalex.org/W7\", \"title\": \"Twice\", \"publication_year\": 2020}"
    Files.writeString(file, line + "\n" + line + "\n")
    val spec = InputSpec(
      SourceTags.OpenAlexWorks,
      file.toString,
      InputMode.LINES,
      Some(SourceType.OPENALEX),
      "s"
    )
    def runWith(runId: String, tag: String): Vector[RejectRecord] =
      val c = Pipeline.localConfiguration(root.resolve(s"_tmp-$tag").toString)
      val out = new HPath(root.resolve(s"$tag-${Stage.J02.stageId}").toString)
      JobSupport.run(
        SourceNormalizeJob
          .configure(c, TestSupport.settings().copy(runId = runId), Vector(spec), out),
        Stage.J02,
        out
      )
      val rejects = Vector.newBuilder[RejectRecord]
      OutputFiles
        .partFiles(c, new HPath(out, OutputNames.Rejects))
        .foreach(f =>
          OutputFiles.lines(c, f.getPath)(l => rejects += Wire.decode[RejectRecord](l).toOption.get)
        )
      rejects.result()
    val other = scholarchain.core.ids.RunId
      .of(
        RunInputs(
          "run-manifest-v1",
          "t",
          "t",
          "sha256:" + "0" * 64,
          Map.empty,
          Map.empty,
          Map.empty
        ),
        9
      )
      .toOption
      .get
    val a = runWith(TestSupport.runId, "a")
    val b = runWith(other, "b")
    assertEquals(a.map(_.reasonCode), Vector(RejectReason.DUPLICATE_RECORD))
    assertEquals(a.head.rawHash, Some(scholarchain.core.ids.TextHash.of(line)))
    assertEquals(a.head.excerpt, Some(line))
    assertEquals(b.map(_.copy(runId = "")), a.map(_.copy(runId = "")))
  }

  test("J02: a malformed line of supplementary-plane characters reaches the reject output") {
    val root = TestSupport.workDir("rejects-astral")
    val file = root.resolve("in/works.jsonl")
    Files.createDirectories(file.getParent)
    Files.writeString(
      file,
      "{\"id\": \"https://openalex.org/W1\", \"title\": \"" + grinning * 200 + "\n" +
        "{\"id\": \"https://openalex.org/W2\", \"title\": \"Fine\"}\n"
    )
    val c = Pipeline.localConfiguration(root.resolve("_tmp").toString)
    val out = new HPath(root.resolve(Stage.J02.stageId).toString)
    val spec = InputSpec(
      SourceTags.OpenAlexWorks,
      file.toString,
      InputMode.LINES,
      Some(SourceType.OPENALEX),
      "s"
    )
    val r = JobSupport.run(
      SourceNormalizeJob.configure(c, TestSupport.settings(), Vector(spec), out),
      Stage.J02,
      out
    )
    val rejects = Vector.newBuilder[RejectRecord]
    OutputFiles
      .partFiles(c, new HPath(out, OutputNames.Rejects))
      .foreach(f =>
        OutputFiles.lines(c, f.getPath)(l => rejects += Wire.decode[RejectRecord](l).toOption.get)
      )
    assertEquals(rejects.result().map(_.reasonCode), Vector(RejectReason.MALFORMED_JSON))
    assertEquals(r.counter(Counters.Accepted), 1L)
    assertEquals(r.counter("REJECTS_FALLBACK_ENCODED", Counters.DetailGroup), 0L)
  }
