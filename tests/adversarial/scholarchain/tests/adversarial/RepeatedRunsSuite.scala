package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.model.{RunInputs, RunManifest}
import scholarchain.core.wire.SchemaVersions
import scholarchain.hadoop.common.{Counters, JobResult, OutputNames, Stage}
import scholarchain.hadoop.pipeline.{
  OutputDigest,
  OutputFiles,
  Pipeline,
  PipelineInputs,
  RunLayout,
  SnapshotInput
}

/** Repeated runs (Phase 4 gate item "repeated runs produce equivalent logical output"): the full
  * J01 to J09 pipeline over an adversarial fixture set gives equivalent output when run twice, when
  * run with a different reducer count and split size, and when run again with a new attempt number
  * into its own output path. A rerun into an existing run's output is refused and leaves that
  * output unchanged (repair 04 ruling 10). Owner of the behaviour under test: `hadoop-engineer`.
  */
class RepeatedRunsSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(20, "min")

  // Non-ASCII fixture text by code point: precomposed (NFC) and decomposed (NFD) accents, Turkish
  // dotted capital I and dotless i, and Arabic.
  private val nfcTitle = s"Caf${cps(0xe9)} Networks"
  private val nfdTitle = s"Cafe${cps(0x301)} Networks"
  private val nfcName = s"Jos${cps(0xe9)} Garc${cps(0xed)}a"
  private val nfdName = s"Jose${cps(0x301)} Garci${cps(0x301)}a"
  private val turkishTitle = s"${cps(0x130)}ndexing"
  private val turkishName = s"${cps(0x130)}smail Y${cps(0x131)}lmaz"
  private val arabicWord = cps(0x634, 0x628, 0x643, 0x627, 0x62a)
  private val arabicName = cps(0x645, 0x62d, 0x645, 0x62f, 0x20, 0x627, 0x644, 0x639, 0x644, 0x64a)

  private def fixtures(root: java.nio.file.Path): PipelineInputs =
    val in = root.resolve("in")
    val team = (1 to 12).map(i => f"Member$i%02d Person$i%02d")
    val dblpText = dblpDoc(
      "UTF-8",
      Seq(
        article(
          "journals/rr/Entity20",
          "&Auml;rger &amp; &eacute;t&eacute;",
          Seq("J&uuml;rgen M&uuml;ller", "Ann Lee")
        ),
        article("journals/rr/Undef20", "Undefined &nosuchentity;"),
        article("journals/rr/Cdata20", "<![CDATA[a & <b> c]]> d"),
        article(
          "journals/rr/Nested20",
          "H<sub>2</sub>O <i>in <b>vivo</b></i>",
          Seq("Ann Lee", "Bo Kim")
        ),
        article("journals/rr/Nfc20", nfcTitle, Seq(nfcName, "Ann Lee")),
        article("journals/rr/Nfd20", nfdTitle, Seq(nfdName, "Ann Lee")),
        article("journals/rr/Tr20", turkishTitle, Seq(turkishName, "ISMAIL YILMAZ")),
        article("journals/rr/Rtl20", arabicWord, Seq(arabicName)),
        article(
          "journals/rr/Dup20",
          "First",
          Seq("Cy Dee"),
          extra = "<ee>https://doi.org/10.5555/RR.1</ee>"
        ),
        article("journals/rr/Dup20", "Second", Seq("Cy Dee")),
        article(
          "journals/rr/Doi21",
          "Same DOI",
          Seq("Cy Dee"),
          extra = "<ee>https://doi.org/10.5555/rr.1</ee>"
        ),
        article("journals/rr/Team20", "Twelve authors", team),
        article("journals/rr/Z1", "Common one", Seq("Wei Zhang")),
        article("journals/rr/Z2", "Common two", Seq("Zhang, Wei")),
        article("journals/rr/Z3", "Common three", Seq("Wei Zhang 0001")),
        "<article key=\"journals/rr/NoTitle20\"><author>A B</author></article>"
      )
    ).stripSuffix("</dblp>\n") +
      // The input ends inside a record: a truncated final record, as in the DBLP prefix file.
      "<article key=\"journals/rr/Trunc20\"><author>Cut Off</author><title>Trunc"
    val dblp = write(in.resolve("dblp.xml"), dblpText)
    val oa = write(
      in.resolve("openalex-works.jsonl"),
      "{\"id\": \"https://openalex.org/W1\", \"doi\": \"https://doi.org/10.5555/rr.1\", " +
        "\"title\": \"First\", \"publication_year\": 2020, " +
        "\"authorships\": [{\"raw_author_name\": \"Cy Dee\"}]}\n" +
        "{\"id\": \"https://openalex.org/W2\", \"title\": \"Broken\n" +
        "\n" +
        s"{\"id\": \"https://openalex.org/W3\", \"title\": \"$nfcTitle\", " +
        "\"publication_year\": 2020}\n"
    )
    val oaAuthors = write(
      in.resolve("openalex-authors.jsonl"),
      "{\"id\": \"https://openalex.org/A1\", \"display_name\": \"Cy Dee\"}\n{\"id\":\n"
    )
    val cr = write(
      in.resolve("crossref-works.jsonl"),
      "{\"message\": {\"DOI\": \"10.5555/RR.1\", \"title\": [\"First\"], " +
        "\"author\": [{\"given\": \"Cy\", \"family\": \"Dee\"}]}}\n{\"message\": [\n"
    )
    write(
      in.resolve("orcid/0000-0001-0000-0001.xml"),
      "<?xml version='1.0'?><record:record xmlns:record=\"http://www.orcid.org/ns/record\">" +
        "<broken>"
    )
    PipelineInputs(
      SnapshotInput(snapshot, dblp.toString),
      dtd.toString,
      Vector(SnapshotInput("oa-s", oa.toString)),
      Vector(SnapshotInput("oa-s", oaAuthors.toString)),
      Vector(SnapshotInput("cr-s", cr.toString)),
      Vector(SnapshotInput("or-s", in.resolve("orcid").toString))
    )

  private def run(root: java.nio.file.Path, reducers: Int, maxSplit: Option[Long]) =
    val base: Configuration = conf(root)
    maxSplit.foreach { m =>
      base.setLong("mapreduce.input.fileinputformat.split.maxsize", m)
      base.setLong("mapreduce.input.fileinputformat.split.minsize", 1L)
    }
    val runRoot = new HPath(root.resolve("run").toString)
    val results =
      Pipeline.run(base, settings(reducers = reducers), fixtures(root), runRoot, _ => ())
    (base, runRoot, results)

  private def required(rs: Vector[JobResult]) = rs.map(r => r.stage -> r.counters(Counters.Group))

  /** An output directory relative to the run root, as `OutputDigest` names it. */
  private def outDir(stage: Stage, output: String): String = s"${stage.stageId}/$output"

  test("two runs, and a run with other reducer and split counts, give equivalent output") {
    val (ca, ra, resA) = run(workDir("repeat-a"), reducers = 2, maxSplit = None)
    val (cb, rb, resB) = run(workDir("repeat-b"), reducers = 2, maxSplit = None)
    val (cc, rc, resC) = run(workDir("repeat-c"), reducers = 3, maxSplit = Some(61L))
    assertEquals(resA.map(_.stage), Stage.values.toVector)
    assert((resA ++ resB ++ resC).forall(!_.skipped))

    val da = OutputDigest.digests(ca, ra)
    val db = OutputDigest.digests(cb, rb)
    val dc = OutputDigest.digests(cc, rc)
    assertEquals(OutputDigest.mismatches(da, db), Vector.empty)
    assertEquals(OutputDigest.mismatches(da, dc), Vector.empty)
    assertEquals(required(resA), required(resB))
    assertEquals(required(resA), required(resC))

    // The fixture exercised every stage: each of these outputs exists and holds records. Directory
    // names derive from the production constants (`Stage.stageId`, and `OutputNames`, which builds
    // on `SchemaVersions` and `InternalFormats`), never literals.
    val outputs = da.map(d => d.dir -> d.records).toMap
    for o <- Vector(
        outDir(Stage.J01, OutputNames.Works),
        outDir(Stage.J01, OutputNames.Rejects),
        outDir(Stage.J02, OutputNames.Works),
        outDir(Stage.J02, OutputNames.Rejects),
        outDir(Stage.J03, OutputNames.ExactIndex),
        outDir(Stage.J04, OutputNames.Candidates),
        outDir(Stage.J05, OutputNames.Blocks),
        outDir(Stage.J06, OutputNames.Candidates),
        outDir(Stage.J07, OutputNames.Teams),
        outDir(Stage.J07, OutputNames.Rejects),
        outDir(Stage.J08, OutputNames.Pairs),
        outDir(Stage.J09, OutputNames.Pairs)
      )
    do assert(outputs.get(o).exists(_ > 0L), s"$o missing or empty: ${outputs.get(o)}")
    // Exact counts. J01: 17 records read (16 complete + 1 truncated); rejects are the undefined
    // entity, the repeated key, the missing title, and the truncated record.
    assertEquals(resA.head.counter(Counters.Input), 17L)
    assertEquals(outputs(outDir(Stage.J01, OutputNames.Rejects)), 4L)
    assertEquals(outputs(outDir(Stage.J01, OutputNames.Works)), 13L)
    // J08: one team of 12 (66 pairs), five teams of 2 (one pair each), and six single-author
    // teams (none).
    assertEquals(outputs(outDir(Stage.J08, OutputNames.Pairs)), 66L + 5L)
  }

  /** SHA-256 of every file under a local directory, by path relative to it (bytes, not records). */
  private def fileBytes(dir: java.nio.file.Path): Map[String, String] =
    val walk = Files.walk(dir)
    try
      walk.iterator.asScala
        .filter(Files.isRegularFile(_))
        .map { p =>
          val md = MessageDigest.getInstance("SHA-256")
          dir
            .relativize(p)
            .toString -> md.digest(Files.readAllBytes(p)).map("%02x".format(_)).mkString
        }
        .toMap
    finally walk.close()

  // Ruling 10 (repair 04, finding m3): a rerun into an existing run's output is refused, never
  // skipped or reused, and the original outputs, their record digests, and their bytes stay as
  // they were.
  test("rerunning into an existing run's output is refused and leaves that output unchanged") {
    val root = workDir("repeat-idem")
    val (c, runRoot, first) = run(root, reducers = 2, maxSplit = None)
    assertEquals(first.map(_.stage), Stage.values.toVector)
    assert(first.forall(!_.skipped))
    val runDir = root.resolve("run")
    val digestsBefore = OutputDigest.digests(c, runRoot)
    val bytesBefore = fileBytes(runDir)
    assert(digestsBefore.nonEmpty)
    assert(bytesBefore.contains(Pipeline.OutputManifestFile), bytesBefore.keys.toVector.sorted)
    // The digests the pipeline recorded for this invocation are the digests of what is on disk.
    assertEquals(first.flatMap(_.outputs).sortBy(_.dir), digestsBefore.sortBy(_.dir))

    val refused = intercept[IllegalStateException](run(root, reducers = 2, maxSplit = None))
    assert(refused.getMessage.contains("earlier invocation"), refused.getMessage)
    assert(refused.getMessage.contains("ruling 10"), refused.getMessage)

    assertEquals(OutputDigest.digests(c, runRoot), digestsBefore)
    assertEquals(fileBytes(runDir), bytesBefore)
  }

  /** Per-output digest over the sorted per-record SHA-256 digests (as [[OutputDigest]]), with every
    * occurrence of the run's own run ID hex replaced by a fixed token first. Each derived record
    * carries its run ID in provenance (CLAUDE.md), so this is the record content that must not
    * depend on the attempt. Nothing else is masked.
    */
  private def maskedDigests(
      c: Configuration,
      runRoot: HPath,
      runIdHex: String
  ): Map[String, (Long, String)] =
    OutputFiles
      .outputDirs(c, runRoot)
      .groupBy(OutputDigest.outputOf)
      .map { (output, dirs) =>
        val md = MessageDigest.getInstance("SHA-256")
        val hashes = scala.collection.mutable.ArrayBuffer.empty[Array[Byte]]
        dirs.sorted.foreach { rel =>
          val partition = rel.stripPrefix(output).stripPrefix("/")
          val dir = new HPath(runRoot, rel)
          val files = dir
            .getFileSystem(c)
            .listStatus(dir)
            .toVector
            .filter(_.getPath.getName.startsWith("part-"))
            .sortBy(_.getPath.toString)
          files.foreach { f =>
            OutputFiles.lines(c, f.getPath) { l =>
              val masked = l.replace(runIdHex, "<RUN-ID>")
              hashes += md.digest((partition + "\n" + masked).getBytes(StandardCharsets.UTF_8))
            }
          }
        }
        val sorted = hashes.toArray
        java.util.Arrays.sort(
          sorted,
          (a: Array[Byte], b: Array[Byte]) => java.util.Arrays.compareUnsigned(a, b)
        )
        sorted.foreach(md.update)
        output -> (sorted.length.toLong, md.digest().map("%02x".format(_)).mkString)
      }

  /** Text of every data file (`part-*`) under `dir`, recursively. */
  private def runText(c: Configuration, dir: HPath): String =
    OutputFiles
      .partFiles(c, dir)
      .map { f =>
        val sb = new StringBuilder
        OutputFiles.lines(c, f.getPath)(l => sb.append(l).append('\n'))
        sb.toString
      }
      .mkString

  private final case class Attempt(m: RunManifest, root: HPath, results: Vector[JobResult]):
    val hex: String = m.runId.stripPrefix("sc:run:")

  /** Two full pipeline runs on the same inputs (one fixture directory, written once) with attempt
    * numbers 1 and 2, each into the run root `RunLayout` derives from its run ID, as the pipeline
    * driver does. Shared by the two attempt tests below, so the pipeline runs twice, not four
    * times.
    */
  private lazy val attempts: (Configuration, Attempt, Attempt) =
    val root = workDir("repeat-attempts")
    val inputs = fixtures(root)
    val runInputs = RunInputs(
      SchemaVersions.RunManifest,
      "adversarial-attempts",
      "test-engineer",
      "sha256:" + "0" * 64,
      Map("dblp" -> snapshot),
      Map("entityResolution" -> "er-v1"),
      Map.empty
    )
    def manifest(attempt: Int): RunManifest =
      RunManifest.create(runInputs, attempt) match
        case Right(m) => m
        case Left(e)  => fail(s"attempt $attempt: ${e.message}")
    val outputRoot = root.resolve("out").toString
    val c = conf(root)
    def attempt(n: Int) =
      val m = manifest(n)
      val runRoot = RunLayout.runRoot(outputRoot, snapshot, m.runId)
      Pipeline.writeManifest(c, runRoot, m)
      val s = settings(reducers = 2).copy(runId = m.runId)
      Attempt(m, runRoot, Pipeline.run(c, s, inputs, runRoot, _ => ()))
    (c, attempt(1), attempt(2))

  /** Names each output whose digests differ, with up to five masked records found in one attempt
    * only, so a failure shows the differing field.
    */
  private def differences(
      c: Configuration,
      a1: Attempt,
      a2: Attempt,
      d1: Map[String, (Long, String)],
      d2: Map[String, (Long, String)]
  ): Vector[String] =
    d1.keys.toVector.sorted.filter(o => d2.get(o) != d1.get(o)).map { o =>
      def masked(a: Attempt) = runText(c, new HPath(a.root, o)).linesIterator
        .map(l => l.replace(a.hex, "<RUN-ID>"))
        .toVector
      val x = masked(a1)
      val y = masked(a2)
      s"$o\n  attempt 1 only: ${x.diff(y).take(5).mkString("\n    ")}" +
        s"\n  attempt 2 only: ${y.diff(x).take(5).mkString("\n    ")}"
    }

  // Phase 4 gate item "repeated runs produce equivalent logical output" (ruling 10): two runs with
  // the same inputs and different attempt numbers get different run IDs, write to separate output
  // paths, and their per-output sorted record digests match. Every derived record carries its own
  // run ID in provenance (CLAUDE.md), so the run ID literal is masked before digesting, and only the
  // run ID: every other field, including the reject `rawHash`, must be equal across attempts
  // (repair 04, step 4d).
  test("two attempts on the same inputs write separate output paths with equal record digests") {
    val (c, a1, a2) = attempts
    assertEquals((a1.m.attempt, a2.m.attempt), (1, 2))
    assertNotEquals(a1.m.runId, a2.m.runId)
    assertNotEquals(a1.root, a2.root)
    assert(!a1.root.toString.startsWith(a2.root.toString + "/"), s"${a1.root} inside ${a2.root}")
    assert(!a2.root.toString.startsWith(a1.root.toString + "/"), s"${a2.root} inside ${a1.root}")
    assertEquals(a1.results.map(_.stage), Stage.values.toVector)
    assertEquals(a2.results.map(_.stage), Stage.values.toVector)
    assert((a1.results ++ a2.results).forall(!_.skipped))
    assertEquals(required(a1.results), required(a2.results))

    // Provenance: each attempt's records carry its own run ID and never the other attempt's.
    val text1 = runText(c, a1.root)
    val text2 = runText(c, a2.root)
    assert(text1.contains(a1.hex) && !text1.contains(a2.hex))
    assert(text2.contains(a2.hex) && !text2.contains(a1.hex))

    val d1 = maskedDigests(c, a1.root, a1.hex)
    val d2 = maskedDigests(c, a2.root, a2.hex)
    assert(d1.size >= 12, d1.keys.toVector.sorted)
    assertEquals(d1.keySet, d2.keySet)
    val diff = differences(c, a1, a2, d1, d2)
    assert(diff.isEmpty, diff.mkString("\n"))
    assertEquals(d1, d2)
    // Same outputs and record counts as the pipeline's own per-output digests of each attempt.
    val counts1 = a1.results.flatMap(_.outputs).map(d => d.dir -> d.records).toMap
    val counts2 = a2.results.flatMap(_.outputs).map(d => d.dir -> d.records).toMap
    assertEquals(counts1, d1.map((k, v) => k -> v._1))
    assertEquals(counts2, d2.map((k, v) => k -> v._1))
    // Outputs that hold no run ID have equal pipeline digests across attempts, unmasked.
    val p1 = a1.results.flatMap(_.outputs).map(d => d.dir -> d).toMap
    val p2 = a2.results.flatMap(_.outputs).map(d => d.dir -> d).toMap
    val plain =
      p1.keys.toVector.sorted.filterNot(o => runText(c, new HPath(a1.root, o)).contains(a1.hex))
    assert(plain.nonEmpty)
    plain.foreach(o => assertEquals(p1(o), p2(o), o))
  }

  /** Every `rawHash` value in the data files of one output of an attempt, in file order. */
  private def rawHashes(c: Configuration, a: Attempt, output: String): Vector[String] =
    val RawHash = "\"rawHash\":\"(sha256:[0-9a-f]{64})\"".r
    runText(c, new HPath(a.root, output)).linesIterator
      .flatMap(l => RawHash.findAllMatchIn(l).map(_.group(1)))
      .toVector

  // `core` RejectRecord documents `rawHash` as the hash of the complete raw source record, so it
  // never depends on the attempt (repair 04, step 4c fix of the J01 DblpExtractJob and J07 TeamJobs
  // duplicate rejects, which earlier hashed derived JSON carrying the run ID). Only the run ID
  // literal is masked here. The J01 and J07 reject outputs must actually hold rawHash values (the
  // fixture's repeated key journals/rr/Dup20 and shared DOI journals/rr/Doi21), so the equality
  // below is not met by an absent field.
  test("two attempts on the same inputs give equal record digests with only the run ID masked") {
    val (c, a1, a2) = attempts
    val d1 = maskedDigests(c, a1.root, a1.hex)
    val d2 = maskedDigests(c, a2.root, a2.hex)
    assert(d1.size >= 12, d1.keys.toVector.sorted)
    val diff = differences(c, a1, a2, d1, d2)
    assert(diff.isEmpty, diff.mkString("\n"))
    assertEquals(d1, d2)
    for o <- Vector(outDir(Stage.J01, OutputNames.Rejects), outDir(Stage.J07, OutputNames.Rejects))
    do
      val h1 = rawHashes(c, a1, o)
      val h2 = rawHashes(c, a2, o)
      assert(h1.nonEmpty, s"$o: no rawHash in attempt 1")
      assertEquals(h1.sorted, h2.sorted, o)
  }
