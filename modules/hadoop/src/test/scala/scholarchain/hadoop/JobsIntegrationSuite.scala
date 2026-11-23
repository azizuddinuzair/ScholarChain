package scholarchain.hadoop

import java.nio.file.{Files, Path}

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.ids.{RunId, TextHash}
import scholarchain.core.model.*
import scholarchain.core.wire.{WireContract, Wire}
import scholarchain.entityresolution.features.MatchFeatures
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.pipeline.{OutputDigest, OutputFiles, Pipeline}
import scholarchain.hadoop.teams.{CoauthorPairExpansionJob, PublicationTeamJob, TeamTags}

/** J01, J07, and J08 executed by Hadoop's local job runner on fixtures. */
class JobsIntegrationSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private val snapshot = "2026-11-01"

  private def conf(dir: Path): Configuration =
    Pipeline.localConfiguration(dir.resolve("_tmp").toString)

  private def records[T](c: Configuration, dir: HPath)(using w: WireContract[T]): Vector[T] =
    val out = Vector.newBuilder[T]
    OutputFiles.partFiles(c, dir).foreach { f =>
      OutputFiles.lines(c, f.getPath) { l =>
        Wire.decode[T](l) match
          case Right(v) => out += v
          case Left(e)  => fail(s"${w.recordType} in $dir failed validation: ${e.map(_.message)}")
      }
    }
    out.result()

  private def runJ01(
      dir: Path,
      settings: PipelineSettings,
      maxSplit: Option[Long] = None
  ): (Configuration, HPath, JobResult) =
    val c = conf(dir)
    val out = new HPath(dir.resolve(Stage.J01.stageId).toString)
    val job = DblpExtractJob.configure(
      c,
      settings,
      TestSupport.fixture("dblp/mini.xml").toString,
      TestSupport.dtd.toString,
      snapshot,
      out
    )
    maxSplit.foreach { m =>
      job.getConfiguration.setLong("mapreduce.input.fileinputformat.split.maxsize", m)
      job.getConfiguration.setLong("mapreduce.input.fileinputformat.split.minsize", 1L)
    }
    (c, out, JobSupport.run(job, Stage.J01, out))

  test("J01 extracts works, venues, and versioned rejects with every required counter") {
    val dir = TestSupport.workDir("j01")
    val (c, out, r) = runJ01(dir, TestSupport.settings())
    assert(!r.skipped)
    Counters.Required.foreach(n => assert(r.counters(Counters.Group).contains(n), n))
    assertEquals(r.counter(Counters.Input), 12L)
    assertEquals(r.counter(Counters.Rejected), 7L)
    assertEquals(r.counter(Counters.Duplicate), 1L)
    assertEquals(r.counter(Counters.SchemaFailure), 0L)
    assertEquals(r.counter("TRUNCATED_RECORDS", Counters.DetailGroup), 1L)
    assert(r.counter("MAP_INPUT_RECORDS", "org.apache.hadoop.mapreduce.TaskCounter") == 12L)
    assert(r.counter("REDUCE_INPUT_GROUPS", "org.apache.hadoop.mapreduce.TaskCounter") > 0L)
    val works = records[WorkRecord](c, new HPath(out, OutputNames.Works))
    assertEquals(
      works.map(_.sourceRecordId).sorted,
      Vector(
        "conf/tst/Solo21",
        "conf/tst/WangWZ22",
        "journals/tst/AlphaGD20",
        "journals/tst/Team23",
        "reference/tst/NoAuthors14"
      )
    )
    // The duplicate key keeps the first copy in input order.
    assertEquals(
      works.find(_.sourceRecordId == "conf/tst/Solo21").map(_.title),
      Some("Single Author Paper.")
    )
    val venues = records[Venue](c, new HPath(out, OutputNames.Venues))
    assertEquals(
      venues.map(v => v.venueId -> v.name).sorted,
      Vector(
        "dblp-venue:conf/tst" -> "TST",
        "dblp-venue:journals/tst" -> "Test Journal",
        "dblp-venue:reference/tst" -> "Test Encyclopedia"
      )
    )
    assertEquals(r.counter(Counters.Accepted), (works.size + venues.size).toLong)
    val rejects = records[RejectRecord](c, new HPath(out, OutputNames.Rejects))
    assertEquals(
      rejects.map(x => x.sourceRecordKey.get -> x.reasonCode).sortBy(_._1),
      Vector(
        "conf/tst/2021" -> RejectReason.UNSUPPORTED_RECORD_TYPE,
        "conf/tst/Solo21" -> RejectReason.DUPLICATE_RECORD,
        "homepages/00/0000" -> RejectReason.UNSUPPORTED_RECORD_TYPE,
        "journals/tst/BadEntity" -> RejectReason.MALFORMED_XML,
        "journals/tst/BadYear" -> RejectReason.INVALID_YEAR,
        "journals/tst/NoTitle" -> RejectReason.MISSING_REQUIRED_FIELD,
        "journals/tst/Trunc24" -> RejectReason.MALFORMED_XML
      ).sortBy(_._1)
    )
    // Repair 04 step 4c: the duplicate-key reject carries the excerpt and hash of its own raw XML
    // record (the second copy of conf/tst/Solo21), never of the derived work JSON (which holds the
    // run ID).
    val xml = Files.readString(TestSupport.fixture("dblp/mini.xml"))
    def rawRecord(startTag: String, endTag: String): String =
      val start = xml.indexOf(startTag)
      assert(start >= 0, startTag)
      xml.substring(start, xml.indexOf(endTag, start) + endTag.length)
    val secondSolo =
      rawRecord("<inproceedings mdate=\"2021-01-02\" key=\"conf/tst/Solo21\">", "</inproceedings>")
    val dup = rejects.filter(_.reasonCode == RejectReason.DUPLICATE_RECORD)
    assertEquals(dup.map(_.rawHash), Vector(Some(TextHash.of(secondSolo))))
    assertEquals(dup.map(_.excerpt), Vector(Some(Rejects.fitChars(secondSolo, 256))))
    assert(!dup.head.excerpt.get.contains(TestSupport.runId.stripPrefix("sc:run:")))
    // One raw-ref line per kept work, for J07: work ID, DBLP key, and the kept copy's raw record.
    val rawRefs = Vector.newBuilder[String]
    OutputFiles
      .partFiles(c, new HPath(out, OutputNames.RawRefs))
      .foreach(f => OutputFiles.lines(c, f.getPath)(rawRefs += _))
    val refs = rawRefs.result().map(_.split("\t", -1).toVector)
    assertEquals(refs.map(_(1)).sorted, works.map(_.sourceRecordId).sorted)
    // raw-ref-v2: the fourth field is J07's author class (review Q4).
    assertEquals(
      refs.map(r => r(1) -> r(3)).sorted,
      works.map(w => w.sourceRecordId -> (if w.authors.nonEmpty then "A" else "N")).sorted
    )
    assertEquals(
      refs.map(r => r(1) -> r(0)).sorted,
      works.map(w => w.sourceRecordId -> w.workId).sorted
    )
    val firstSolo =
      rawRecord("<inproceedings mdate=\"2021-01-01\" key=\"conf/tst/Solo21\">", "</inproceedings>")
    assertEquals(
      refs.find(_(1) == "conf/tst/Solo21").flatMap(r => RawText.decode(r(2))),
      Some(RawText.of(firstSolo))
    )
    assert(Files.exists(dir.resolve(Stage.J01.stageId).resolve("_SUCCESS")))
    assert(Files.exists(dir.resolve(Stage.J01.stageId).resolve("_counters.json")))
    // Outputs are compressed with the configured codec.
    assert(OutputFiles.partFiles(c, out).forall(_.getPath.getName.endsWith(".snappy")))
  }

  test("J01 output does not depend on how the XML is split across mappers") {
    val a = TestSupport.workDir("j01-whole")
    val b = TestSupport.workDir("j01-split")
    val (c, _, ra) = runJ01(a, TestSupport.settings())
    val (_, _, rb) = runJ01(b, TestSupport.settings(reducers = 3), maxSplit = Some(97L))
    assert(rb.counter("MAP_INPUT_RECORDS", "org.apache.hadoop.mapreduce.TaskCounter") == 12L)
    val da = OutputDigest.digests(c, new HPath(a.toString))
    val db = OutputDigest.digests(c, new HPath(b.toString))
    assertEquals(OutputDigest.mismatches(da, db), Vector.empty)
    assertEquals(ra.counters(Counters.Group), rb.counters(Counters.Group))
  }

  test("J01 never reuses or overwrites existing output, complete or partial (ruling 10)") {
    val dir = TestSupport.workDir("j01-idem")
    val (c, out, first) = runJ01(dir, TestSupport.settings())
    assert(!first.skipped)
    val before = OutputDigest.digests(c, new HPath(dir.toString))
    val again = intercept[IllegalStateException](runJ01(dir, TestSupport.settings()))
    assert(again.getMessage.contains("new --attempt"), again.getMessage)
    assertEquals(OutputDigest.digests(c, new HPath(dir.toString)), before)
    val partial = TestSupport.workDir("j01-partial")
    Files.createDirectories(partial.resolve(Stage.J01.stageId).resolve("works"))
    val err = intercept[IllegalStateException](runJ01(partial, TestSupport.settings()))
    assert(err.getMessage.contains("new --attempt"), err.getMessage)
    assert(out != null)
  }

  // Repair 04 (review M1 to M3): J01 output does not depend on split size, shown on the lexical
  // fixture (comments, CDATA, PIs, DOCTYPE subset, self-closing record, spaced end tags, an
  // unclosed record) and on the committed 120-record DBLP sample, each at four split sizes.
  private def j01At(file: Path, tag: String, maxSplit: Option[Long]) =
    val dir = TestSupport.workDir(tag)
    val c = conf(dir)
    val out = new HPath(dir.resolve(Stage.J01.stageId).toString)
    val job = DblpExtractJob.configure(
      c,
      TestSupport.settings(),
      file.toString,
      TestSupport.dtd.toString,
      snapshot,
      out
    )
    maxSplit.foreach { m =>
      job.getConfiguration.setLong("mapreduce.input.fileinputformat.split.maxsize", m)
      job.getConfiguration.setLong("mapreduce.input.fileinputformat.split.minsize", 1L)
    }
    val splits = new scholarchain.hadoop.dblp.DblpXmlInputFormat().getSplits(job).size
    val r = JobSupport.run(job, Stage.J01, out)
    println(
      s"J01 ${file.getFileName} max split ${maxSplit.getOrElse("none")}: $splits input splits"
    )
    (r, OutputDigest.digests(c, new HPath(dir.toString)))

  for (fixture, sizes) <- Vector(
      TestSupport.fixture("dblp/lexical.xml") -> Vector(13L, 61L, 257L),
      TestSupport.repoRoot.resolve("datasets/samples/dblp/dblp-2026-11-01-sample.xml") ->
        Vector(1000L, 7919L, 30000L)
    )
  do
    test(s"J01 output is identical at every split size: ${fixture.getFileName}") {
      val (whole, wholeDigests) = j01At(fixture, "j01-whole-split", None)
      println(s"J01 split-size check ${fixture.getFileName}: whole file")
      OutputDigest.render(wholeDigests).foreach(l => println("  " + l))
      sizes.foreach { s =>
        val (r, d) = j01At(fixture, s"j01-split-$s", Some(s))
        val maps = r.counter("MAP_INPUT_RECORDS", "org.apache.hadoop.mapreduce.TaskCounter")
        println(
          s"J01 split-size check ${fixture.getFileName}: max split $s bytes, " +
            s"mismatches ${OutputDigest.mismatches(wholeDigests, d).size}, map input records $maps"
        )
        assertEquals(OutputDigest.mismatches(wholeDigests, d), Vector.empty, s"split size $s")
        assertEquals(r.counters(Counters.Group), whole.counters(Counters.Group), s"split size $s")
        assertEquals(r.counters(Counters.DetailGroup), whole.counters(Counters.DetailGroup))
      }
    }

  test("J01 on the lexical fixture: commented, CDATA, and PI records never become works") {
    val (r, _) = j01At(TestSupport.fixture("dblp/lexical.xml"), "j01-lexical", Some(61L))
    val dir = new HPath(r.outputDir)
    val c = conf(TestSupport.workDir("j01-lexical-read"))
    val works = records[WorkRecord](c, new HPath(dir, OutputNames.Works))
    assertEquals(
      works.map(_.sourceRecordId).sorted,
      Vector(
        "conf/lex/Spaced20",
        "journals/lex/AfterOpen20",
        "journals/lex/Attr20",
        "journals/lex/Last20",
        "journals/lex/One20"
      )
    )
    assertEquals(
      works.find(_.sourceRecordId == "journals/lex/One20").map(_.title),
      Some("One quoting <article key=\"x/cdata/D1\"> and </article>")
    )
    val rejects = records[RejectRecord](c, new HPath(dir, OutputNames.Rejects))
    assertEquals(
      rejects.map(x => x.sourceRecordKey -> x.reasonCode).sortBy(_._1.toString),
      Vector(
        Some("journals/lex/Empty20") -> RejectReason.MISSING_REQUIRED_FIELD,
        Some("journals/lex/Open20") -> RejectReason.MALFORMED_XML
      )
    )
    assert(
      rejects.exists(_.detail.startsWith("unterminated record")),
      rejects.map(_.detail).toString
    )
    assertEquals(r.counter(Counters.Input), 7L)
  }

  // Phase 5 Session B (review H2, H3): J01 counts unknown top-level elements through the job's
  // counters, and a too-large record's reject carries the hash of the complete raw record.
  test("J01 counts unknown top-level elements and hashes oversize records whole (H2, H3)") {
    val dir = TestSupport.workDir("j01-h2-h3")
    val big = "<article mdate=\"2020-01-01\" key=\"journals/h3/Big20\"><author>Ann Lee</author>" +
      "<title>" + ("Long title words " * 400) + "</title><year>2020</year></article>"
    val bigVariant = big.replace("<year>2020</year>", "<year>2021</year>")
    val ok = "<article mdate=\"2020-01-01\" key=\"journals/h3/Ok20\"><author>Ann Lee</author>" +
      "<title>Fine</title><year>2020</year></article>"
    val xml = dir.resolve("h2h3.xml")
    Files.writeString(
      xml,
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" +
        Vector(
          big,
          "<articel key=\"journals/h2/Typo20\"><title>T</title></articel>",
          ok,
          "<www key=\"homepages/h2/X\"><title>Home</title></www>",
          "<unknownthing/>",
          bigVariant.replace("Big20", "Big21")
        ).mkString("\n") + "\n</dblp>\n"
    )
    val c = conf(dir)
    val out = new HPath(dir.resolve(Stage.J01.stageId).toString)
    val r = JobSupport.run(
      DblpExtractJob.configure(
        c,
        TestSupport.settings().copy(maxRecordBytes = 2048),
        xml.toString,
        TestSupport.dtd.toString,
        snapshot,
        out
      ),
      Stage.J01,
      out
    )
    assertEquals(r.counter("UNKNOWN_TOP_LEVEL_ELEMENTS", Counters.DetailGroup), 2L)
    assertEquals(r.counter(Counters.Input), 4L)
    val rejects = records[RejectRecord](c, new HPath(out, OutputNames.Rejects))
    val tooLarge = rejects.filter(_.reasonCode == RejectReason.RECORD_TOO_LARGE)
    assertEquals(
      tooLarge.flatMap(_.sourceRecordKey).sorted,
      Vector("journals/h3/Big20", "journals/h3/Big21")
    )
    val byKey = tooLarge.map(x => x.sourceRecordKey.get -> x).toMap
    // The hash covers the complete record (before the fix: only its first 2048 bytes, so the two
    // hashes below were of prefixes); the excerpt still comes from the buffered first bytes.
    assertEquals(byKey("journals/h3/Big20").rawHash, Some(TextHash.of(big)))
    assertEquals(
      byKey("journals/h3/Big21").rawHash,
      Some(TextHash.of(bigVariant.replace("Big20", "Big21")))
    )
    assertEquals(byKey("journals/h3/Big20").excerpt, Some(Rejects.fitChars(big, 256)))
  }

  // Q3 ruling and review m4: records sharing one DOI keep the smallest DBLP key; J07 streams the
  // duplicates (secondary sort) instead of buffering every row of the work ID.
  private val dupKeys =
    Vector("journals/dup/E5", "journals/dup/B2", "journals/dup/D4", "journals/dup/A1")

  /** The raw XML records of the shared-DOI fixture, by DBLP key. */
  private val dupRecords: Map[String, String] = dupKeys.zipWithIndex.map { (k, i) =>
    val authors = (0 to i).map(j => s"<author>Person$j Dup$i</author>").mkString
    k -> (s"<article key=\"$k\">$authors<title>Shared DOI $i</title><year>2020</year>" +
      "<ee>https://doi.org/10.5555/dup.1</ee></article>")
  }.toMap

  /** J01 then J07 on the shared-DOI fixture, with the given run ID, and with or without the J01
    * raw-ref input of J07.
    */
  private def dupDoi(
      tag: String,
      runId: String,
      rawRefs: Boolean,
      recs: Vector[String] = dupKeys.map(dupRecords)
  ) =
    val dir = TestSupport.workDir(tag)
    val xml = dir.resolve("dup.xml")
    Files.writeString(
      xml,
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" +
        recs.mkString("\n") + "\n</dblp>\n"
    )
    val c = conf(dir)
    val j01 = new HPath(dir.resolve(Stage.J01.stageId).toString)
    JobSupport.run(
      DblpExtractJob.configure(
        c,
        TestSupport.settings().copy(runId = runId),
        xml.toString,
        TestSupport.dtd.toString,
        snapshot,
        j01
      ),
      Stage.J01,
      j01
    )
    def input(tag: String, output: String) =
      InputSpec(tag, new HPath(j01, output).toString, InputMode.LINES, None, "run")
    val j07 = new HPath(dir.resolve(Stage.J07.stageId).toString)
    val r07 = JobSupport.run(
      PublicationTeamJob.configure(
        c,
        TestSupport.settings(reducers = 3).copy(runId = runId),
        Vector(input(TeamTags.Works, OutputNames.Works)) ++
          (if rawRefs then Vector(input(TeamTags.RawRefs, OutputNames.RawRefs)) else Vector.empty),
        j07
      ),
      Stage.J07,
      j07
    )
    (c, j07, r07, records[RejectRecord](c, new HPath(j07, OutputNames.Rejects)))

  private val otherRunId: String =
    RunId
      .of(
        RunInputs(
          "run-manifest-v1",
          "test",
          "test",
          "sha256:" + "0" * 64,
          Map.empty,
          Map.empty,
          Map.empty
        ),
        2
      )
      .toOption
      .get

  test("J07 keeps the smallest DBLP key among records sharing a DOI and rejects the others") {
    val (c, j07, r07, rejects) = dupDoi("j07-dup-doi", TestSupport.runId, rawRefs = true)
    val teams = records[MentionTeam](c, new HPath(j07, OutputNames.Teams))
    assertEquals(
      teams.map(t => (t.workId, t.provenance.sources.head.sourceRecordId, t.teamSize)),
      Vector(("doi:10.5555/dup.1", "journals/dup/A1", 4))
    )
    val papers = records[AuthorPaperRecord](c, new HPath(j07, OutputNames.AuthorPapers))
    assertEquals(papers.map(_.authorPosition).sorted, Vector(0, 1, 2, 3))
    assertEquals(papers.map(_.mentionId).sorted, teams.head.mentionIds.sorted)
    assertEquals(
      rejects.map(x => x.sourceRecordKey.get -> x.reasonCode).sortBy(_._1),
      Vector("journals/dup/B2", "journals/dup/D4", "journals/dup/E5").map(
        _ -> RejectReason.DUPLICATE_RECORD
      )
    )
    assertEquals(r07.counter(Counters.Duplicate), 3L)
    assertEquals(r07.counter(Counters.Accepted), 1L)
  }

  // Phase 4 review Q4: the kept record is the smallest DBLP key among the records that have
  // authors. Before the fix the smallest key (A0, no authors) was kept, rejected as NO_AUTHORS, and
  // the authored records were rejected as duplicates, so the work got no team.
  test("J07 keeps the smallest key among records with authors when the smallest has none (Q4)") {
    def rec(key: String, authors: Int) =
      val as = (0 until authors).map(j => s"<author>Person$j Q4</author>").mkString
      s"<article key=\"$key\">$as<title>Shared DOI Q4</title><year>2020</year>" +
        "<ee>https://doi.org/10.5555/q4.1</ee></article>"
    val recs = Vector(
      "journals/q4/C2" -> rec("journals/q4/C2", 3),
      "journals/q4/A0" -> rec("journals/q4/A0", 0),
      "journals/q4/B1" -> rec("journals/q4/B1", 2),
      "journals/q4/A00" -> rec("journals/q4/A00", 0)
    )
    val (c, j07, r07, rejects) =
      dupDoi("j07-q4", TestSupport.runId, rawRefs = true, recs.map(_._2))
    val teams = records[MentionTeam](c, new HPath(j07, OutputNames.Teams))
    assertEquals(
      teams.map(t => (t.workId, t.provenance.sources.head.sourceRecordId, t.teamSize)),
      Vector(("doi:10.5555/q4.1", "journals/q4/B1", 2))
    )
    assertEquals(
      rejects.map(x => x.sourceRecordKey.get -> x.reasonCode).sortBy(_._1),
      Vector("journals/q4/A0", "journals/q4/A00", "journals/q4/C2").map(
        _ -> RejectReason.DUPLICATE_RECORD
      )
    )
    // Every reject still carries its own raw record's hash (raw-ref rows sort with their record).
    val raw = recs.toMap
    rejects.foreach(x => assertEquals(x.rawHash, Some(TextHash.of(raw(x.sourceRecordKey.get)))))
    assertEquals(r07.counter("REJECTS_WITHOUT_RAW_TEXT", Counters.DetailGroup), 0L)
    assertEquals(r07.counter(Counters.Accepted), 1L)
    // With no authored record at all, the smallest key is the NO_AUTHORS reject.
    val (_, _, _, none) = dupDoi(
      "j07-q4-none",
      TestSupport.runId,
      rawRefs = true,
      Vector(rec("journals/q4/Z9", 0), rec("journals/q4/Y8", 0))
    )
    assertEquals(
      none.map(x => x.sourceRecordKey.get -> x.reasonCode).sortBy(_._1),
      Vector(
        "journals/q4/Y8" -> RejectReason.NO_AUTHORS,
        "journals/q4/Z9" -> RejectReason.DUPLICATE_RECORD
      )
    )
  }

  // Repair 04 step 4c (RepeatedRunsSuite rawHash finding): a J07 duplicate-record reject carries
  // the excerpt and hash of its own raw XML record, read through J01's raw-ref output, so it is the
  // same on every attempt; it never hashes the derived JSON (which holds the run ID).
  test("J07 duplicate rejects carry the raw XML record's hash, equal across attempts") {
    val (_, _, r1, rejects1) = dupDoi("j07-raw-1", TestSupport.runId, rawRefs = true)
    val (_, _, _, rejects2) = dupDoi("j07-raw-2", otherRunId, rawRefs = true)
    assertEquals(rejects1.size, 3)
    rejects1.foreach { x =>
      val raw = dupRecords(x.sourceRecordKey.get)
      assertEquals(x.rawHash, Some(TextHash.of(raw)), x.toString)
      assertEquals(x.excerpt, Some(Rejects.fitChars(raw, 256)), x.toString)
    }
    // J01 keeps all four works (distinct DBLP keys); J07 deduplicates by work ID.
    assertEquals(r1.counter("RAW_REF_RECORDS", Counters.DetailGroup), 4L)
    assertEquals(r1.counter("REJECTS_WITHOUT_RAW_TEXT", Counters.DetailGroup), 0L)
    assertEquals(rejects2.map(_.runId).distinct, Vector(otherRunId))
    def attemptFree(rs: Vector[RejectRecord]) =
      rs.map(_.copy(runId = "")).sortBy(_.sourceRecordKey.toString)
    assertEquals(attemptFree(rejects2), attemptFree(rejects1))
  }

  test("J07 without raw refs: duplicate rejects carry no raw hash, never a derived-JSON hash") {
    val (_, _, r07, rejects) = dupDoi("j07-no-raw", TestSupport.runId, rawRefs = false)
    assertEquals(rejects.size, 3)
    rejects.foreach { x =>
      assertEquals(x.rawHash, None, x.toString)
      assertEquals(x.excerpt, None, x.toString)
    }
    assertEquals(r07.counter("REJECTS_WITHOUT_RAW_TEXT", Counters.DetailGroup), 3L)
  }

  // Review M5: an unreadable intermediate line, or a key BlockingKey.parse cannot read, becomes a
  // reject; J04 and J06 complete and still emit the candidates of the good lines.
  private def badInternalInput(dir: Path, block: Boolean): Path =
    def work(key: String) =
      WorkRecord(
        scholarchain.core.wire.SchemaVersions.Work,
        "doi:10.5555/m5.1",
        SourceType.DBLP,
        key,
        "Readable groups survive",
        "readable groups survive",
        Some(2020),
        None,
        Some("10.5555/m5.1"),
        None,
        Some("article"),
        Vector.empty,
        Vector.empty,
        None,
        Provenance(
          Vector(SourceRef(SourceType.DBLP, key, snapshot)),
          TestSupport.runId,
          Some("er-v1"),
          None,
          None,
          scholarchain.core.wire.SchemaVersions.Work
        )
      )
    val (a, _) = EntityRefs.fromWork(work("journals/m5/A"), 100)
    val (b, _) = EntityRefs.fromWork(work("journals/m5/B"), 100)
    val good = "er-v1/WD/doi:10.5555/m5.1"
    val bad = "er-v1/WD/doi:10.5555/m5 space"
    def line(k: String) =
      if block then
        upickle.default.write(scholarchain.hadoop.blocking.BlockRecord(k, k, Vector(a, b)))
      else upickle.default.write(scholarchain.hadoop.exact.ExactIndexRecord(k, Vector(a, b)))
    val f = dir.resolve("in/internal.jsonl")
    Files.createDirectories(f.getParent)
    Files.writeString(f, Vector("{not json", line(bad), line(good)).mkString("\n") + "\n")
    f

  for (stage, block) <- Vector(Stage.J04 -> false, Stage.J06 -> true) do
    test(s"${stage.stageId}: unreadable lines and unparseable keys are rejects, not job failures") {
      val dir = TestSupport.workDir(s"m5-${stage.stageId}")
      val input = badInternalInput(dir, block)
      val c = conf(dir)
      val out = new HPath(dir.resolve(stage.stageId).toString)
      val spec = Vector(
        InputSpec(if block then "blocks" else "index", input.toString, InputMode.LINES, None, "run")
      )
      val job =
        if block then
          scholarchain.hadoop.blocking.CandidateJoinJob.configure(
            c,
            TestSupport.settings(),
            spec,
            out
          )
        else
          scholarchain.hadoop.exact.ExactIdentifierJoinJob.configure(
            c,
            TestSupport.settings(),
            spec,
            out
          )
      val r = JobSupport.run(job, stage, out)
      val rejects = records[RejectRecord](c, new HPath(out, OutputNames.Rejects))
      assertEquals(
        rejects.map(_.reasonCode),
        Vector.fill(2)(RejectReason.CONTRACT_VALIDATION_FAILED)
      )
      assertEquals(rejects.flatMap(_.byteOffset).sorted, Vector(0L, 10L))
      assert(
        rejects.exists(_.detail.contains("cannot be read back")),
        rejects.map(_.detail).toString
      )
      assertEquals(r.counter(Counters.Rejected), 2L)
      assertEquals(r.counter(Counters.SchemaFailure), 2L)
      val candidates = records[MatchCandidate](c, new HPath(out, OutputNames.Candidates))
      assertEquals(candidates.size, 1)
      assertEquals(candidates.head.featureSetVersion, MatchFeatures.FeatureSetVersion)
      assertEquals(candidates.head.provenance.modelVersion, None)
      // Repair 04 step 4c: an unreadable intermediate line is derived data (it carries the run ID),
      // so its reject carries no excerpt and no raw hash.
      rejects.foreach { x =>
        assertEquals(x.rawHash, None, x.toString)
        assertEquals(x.excerpt, None, x.toString)
      }
    }

  private def teamsAndPairs(dir: Path, settings: PipelineSettings) =
    val (c, j01, _) = runJ01(dir, settings)
    val j07 = new HPath(dir.resolve(Stage.J07.stageId).toString)
    val r07 = JobSupport.run(
      PublicationTeamJob.configure(
        c,
        settings,
        Vector(
          InputSpec(
            TeamTags.Works,
            new HPath(j01, OutputNames.Works).toString,
            InputMode.LINES,
            None,
            "run"
          )
        ),
        j07
      ),
      Stage.J07,
      j07
    )
    val j08 = new HPath(dir.resolve(Stage.J08.stageId).toString)
    val r08 = JobSupport.run(
      CoauthorPairExpansionJob.configure(
        c,
        settings,
        Vector(
          InputSpec(
            TeamTags.Teams,
            new HPath(j07, OutputNames.Teams).toString,
            InputMode.LINES,
            None,
            "run"
          )
        ),
        j08
      ),
      Stage.J08,
      j08
    )
    (c, j07, r07, j08, r08)

  test("J07 builds ordered teams and author-paper records; J08 emits n*(n-1)/2 pairs per work") {
    val dir = TestSupport.workDir("j07-j08")
    val (c, j07, r07, j08, r08) = teamsAndPairs(dir, TestSupport.settings())
    val teams = records[MentionTeam](c, new HPath(j07, OutputNames.Teams))
    assertEquals(
      teams.map(t => t.workId -> t.teamSize).sorted,
      Vector(
        "arxiv:2201.00001" -> 3,
        "dblp:conf/tst/Solo21" -> 1,
        "doi:10.5555/test.0001" -> 3,
        "doi:10.5555/test.0005" -> 5
      )
    )
    val papers = records[AuthorPaperRecord](c, new HPath(j07, OutputNames.AuthorPapers))
    assertEquals(papers.size, 12)
    teams.foreach { t =>
      val mine = papers.filter(_.workId == t.workId).sortBy(_.authorPosition)
      assertEquals(mine.map(_.mentionId), t.mentionIds)
    }
    val rejects = records[RejectRecord](c, new HPath(j07, OutputNames.Rejects))
    assertEquals(
      rejects.map(r => r.sourceRecordKey -> r.reasonCode),
      Vector(Some("reference/tst/NoAuthors14") -> RejectReason.NO_AUTHORS)
    )
    assertEquals(r07.counter(Counters.Accepted), 4L)
    assertEquals(r07.counter(Counters.OversizeTeam), 0L)
    val pairs = records[MentionPairCandidate](c, new HPath(j08, OutputNames.Pairs))
    assertEquals(pairs.size, 3 + 0 + 3 + 10)
    assertEquals(r08.counter(Counters.EmittedPair), 16L)
    teams.foreach { t =>
      val mine = pairs.filter(_.workId == t.workId)
      assertEquals(mine.size.toLong, t.teamSize.toLong * (t.teamSize - 1) / 2, t.workId)
      assertEquals(mine.map(p => (p.mentionA, p.mentionB)).distinct.size, mine.size)
      mine.foreach { p =>
        assertEquals(t.mentionIds(p.positionA), p.mentionA)
        assertEquals(t.mentionIds(p.positionB), p.mentionB)
        assertEquals(p.year, t.year)
        assertEquals(p.provenance.sources, t.provenance.sources)
      }
    }
  }

  // D69: a team above maxPairExpansionPerWork is expanded in full, in chunks (row-major blocks of
  // at most maxPairExpansionPerWork pairs, each its own reduce group).
  test(
    "giant teams are counted and listed; a team above the pair bound is chunked, fully expanded"
  ) {
    val lines = (c: org.apache.hadoop.conf.Configuration, dir: HPath) =>
      val out = Vector.newBuilder[String]
      OutputFiles.partFiles(c, dir).foreach(f => OutputFiles.lines(c, f.getPath)(out += _))
      out.result()
    // Cap 3: the 3-author teams (3 pairs) are not chunked; the 5-author team (10 pairs) is cut
    // into blocks of 3 + 3 + 3 + 1 pairs. Three reducers, so the blocks are spread over them.
    val dir = TestSupport.workDir("giant")
    val (c, j07, r07, j08, r08) =
      teamsAndPairs(dir, TestSupport.settings(reducers = 3, giant = 4, maxPairs = 3L))
    assertEquals(r07.counter(Counters.OversizeTeam), 1L)
    assertEquals(r08.counter(Counters.OversizeTeam), 1L)
    assertEquals(r08.counter("CHUNKED_TEAMS", Counters.DetailGroup), 1L)
    assertEquals(r08.counter("PAIR_BLOCKS", Counters.DetailGroup), 4L)
    assertEquals(r08.counter("TEAMS_EXPANDED", Counters.DetailGroup), 3L)
    assertEquals(r08.counter("UNEXPANDED_TEAMS", Counters.DetailGroup), 0L)
    assertEquals(r08.counter(Counters.EmittedPair), 3L + 3L + 10L)
    val teams = records[MentionTeam](c, new HPath(j07, OutputNames.Teams))
    val pairs = records[MentionPairCandidate](c, new HPath(j08, OutputNames.Pairs))
    teams.foreach { t =>
      val n = t.teamSize
      val mine = pairs.filter(_.workId == t.workId)
      assertEquals(mine.size.toLong, n.toLong * (n - 1) / 2, s"exactly n(n-1)/2: ${t.workId}")
      val pos =
        mine.map(p => (math.min(p.positionA, p.positionB), math.max(p.positionA, p.positionB)))
      assertEquals(pos.distinct.size, pos.size, s"no duplicates: ${t.workId}")
      assert(
        mine.forall(p => p.positionA != p.positionB && p.mentionA != p.mentionB),
        "no self-pair"
      )
      assertEquals(pos.toSet, (for i <- 0 until n; j <- i + 1 until n yield (i, j)).toSet)
      mine.foreach { p =>
        assertEquals(p.teamSize, n)
        assertEquals(p.year, t.year)
        assertEquals(t.mentionIds(p.positionA), p.mentionA)
        assertEquals(t.mentionIds(p.positionB), p.mentionB)
        assertEquals(p.provenance.sources, t.provenance.sources)
        assertEquals(p.provenance.runId, t.provenance.runId)
        assertEquals(
          p.provenance.schemaVersion,
          scholarchain.core.wire.SchemaVersions.MentionPairCandidate
        )
      }
    }
    // Nothing is listed as unexpanded any more; J07 lists the oversize team as expanded.
    assertEquals(
      OutputFiles.partFiles(c, new HPath(j08, OutputNames.UnexpandedTeams)),
      Vector.empty
    )
    assertEquals(
      lines(c, new HPath(j07, OutputNames.OversizeTeams)).map { l =>
        val o = ujson.read(l)
        (o("workId").str, o("pairCount").num.toLong, o("expanded").bool)
      },
      Vector(("doi:10.5555/test.0005", 10L, true))
    )
    // The chunked output holds exactly the records of an unchunked run (same run ID, so the same
    // JSON lines, provenance included), whatever the reducer count.
    val (c2, _, _, j08b, r08b) =
      teamsAndPairs(TestSupport.workDir("giant-unchunked"), TestSupport.settings(reducers = 1))
    assertEquals(r08b.counter("CHUNKED_TEAMS", Counters.DetailGroup), 0L)
    assertEquals(
      lines(c, new HPath(j08, OutputNames.Pairs)).sorted,
      lines(c2, new HPath(j08b, OutputNames.Pairs)).sorted
    )
  }
