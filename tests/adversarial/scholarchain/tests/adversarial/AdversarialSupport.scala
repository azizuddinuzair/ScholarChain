package scholarchain.tests.adversarial

import java.nio.charset.{Charset, StandardCharsets}
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{Path => HPath}
import org.apache.hadoop.mapreduce.{Job, TaskAttemptID}
import org.apache.hadoop.mapreduce.lib.input.FileInputFormat
import org.apache.hadoop.mapreduce.task.TaskAttemptContextImpl

import scholarchain.core.config.{BlockingConfig, CompressionCodecName, ReducerConfig}
import scholarchain.core.ids.RunId
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire, WireContract}
import scholarchain.hadoop.blocking.{BlockingKeyJob, CandidateJoinJob}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.{
  DblpExtract,
  DblpExtractJob,
  DblpRecordParser,
  DblpRecordWritable,
  DblpXmlInputFormat,
  DtdEntities,
  ExtractContext,
  ExtractOutcome
}
import scholarchain.hadoop.exact.{ExactIdentifierIndexJob, ExactIdentifierJoinJob, RecordTags}
import scholarchain.hadoop.pipeline.{OutputFiles, Pipeline}
import scholarchain.hadoop.sources.SourceNormalizeJob
import scholarchain.hadoop.teams.{CoauthorPairExpansionJob, PublicationTeamJob, TeamTags}

/** Shared helpers for the adversarial suites (test-engineer). Every fixture is written by the
  * suites themselves into a fresh directory under `tests/target/adversarial-work`; nothing outside
  * `target/` is written, and no AWS or network resource is used.
  */
object AdversarialSupport:

  /** Repository root: the nearest ancestor of the working directory holding `build.sbt` and
    * `datasets/` (forked tests may start in the `tests/` project directory).
    */
  val repoRoot: Path =
    val start = Paths.get(sys.props("user.dir")).toAbsolutePath.normalize
    Iterator
      .iterate(start)(_.getParent)
      .takeWhile(_ != null)
      .find(p =>
        Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("datasets"))
      )
      .getOrElse(throw new IllegalStateException(s"no repository root above $start"))

  /** The committed DBLP DTD (read in place, never modified). */
  val dtd: Path = repoRoot.resolve("datasets/samples/dblp/dblp.dtd")

  val snapshot = "2026-11-01"

  /** A fresh directory under `tests/target/adversarial-work`. */
  def workDir(name: String): Path =
    val base = repoRoot.resolve("tests/target/adversarial-work")
    Files.createDirectories(base)
    Files.createTempDirectory(base, name + "-")

  val runId: String =
    RunId
      .of(
        RunInputs(
          SchemaVersions.RunManifest,
          "adversarial",
          "test-engineer",
          "sha256:" + "0" * 64,
          Map.empty,
          Map.empty,
          Map.empty
        ),
        1
      )
      .toOption
      .get

  val retainedTypes: Vector[String] =
    Vector("article", "inproceedings", "incollection", "book", "phdthesis", "mastersthesis")

  def blocking(maxBlockSize: Int = 200, maxSplitInputSize: Int = 20000): BlockingConfig =
    BlockingConfig(
      maxBlockSize,
      maxSplitInputSize,
      Vector("RESEARCHER_COAUTHOR", "RESEARCHER_AFFILIATION"),
      Vector("WORK_FULL_TITLE", "WORK_VENUE"),
      4,
      8
    )

  def settings(
      reducers: Int = 2,
      giant: Int = 100,
      maxPairs: Long = 499500L,
      maxBlockSize: Int = 200,
      maxSplitInputSize: Int = 20000
  ): PipelineSettings =
    PipelineSettings(
      runId,
      "er-v1",
      blocking(maxBlockSize, maxSplitInputSize),
      giant,
      maxPairs,
      retainedTypes,
      CompressionCodecName.SNAPPY,
      ReducerConfig(reducers, Map.empty),
      PipelineSettings.DefaultMaxRecordBytes
    )

  def conf(dir: Path): Configuration = Pipeline.localConfiguration(dir.resolve("_tmp").toString)

  // ---- Fixture writing ---------------------------------------------------------------------

  /** The string of the given Unicode code points. Fixtures name every non-ASCII character by code
    * point, so combining marks, bidi controls, and look-alike letters stay visible in review.
    */
  def cps(points: Int*): String = points.map(p => new String(Character.toChars(p))).mkString

  def write(path: Path, text: String, charset: Charset = StandardCharsets.UTF_8): Path =
    Files.createDirectories(path.getParent)
    Files.write(path, text.getBytes(charset))
    path

  /** A DBLP XML document: declaration, DOCTYPE (with an optional internal subset), `<dblp>`, the
    * records, and `</dblp>`.
    */
  def dblpDoc(
      encoding: String,
      records: Seq[String],
      internalSubset: Option[String] = None
  ): String =
    val doctype = internalSubset match
      case Some(s) => s"<!DOCTYPE dblp SYSTEM \"dblp.dtd\" [\n$s\n]>"
      case None    => "<!DOCTYPE dblp SYSTEM \"dblp.dtd\">"
    s"<?xml version=\"1.0\" encoding=\"$encoding\"?>\n$doctype\n<dblp>\n" +
      records.mkString("\n") + "\n</dblp>\n"

  /** A simple DBLP article record. */
  def article(
      key: String,
      title: String,
      authors: Seq[String] = Seq("Ann Lee"),
      year: Option[String] = Some("2020"),
      extra: String = ""
  ): String =
    val as = authors.map(a => s"<author>$a</author>").mkString
    val y = year.fold("")(v => s"<year>$v</year>")
    s"<article mdate=\"2020-01-01\" key=\"$key\">$as<title>$title</title>$y$extra</article>"

  // ---- Pure DBLP extraction (the J01 mapper's logic, without Hadoop) -----------------------

  /** Entities declared in the committed DTD. */
  lazy val dtdEntities: Map[String, String] = DtdEntities.load(Files.readAllBytes(dtd))

  def extractContext: ExtractContext =
    ExtractContext(Stage.J01.stageId, runId, snapshot, retainedTypes.toSet, "er-v1")

  /** Extracts one raw DBLP record (bytes in `encoding`) as the J01 mapper does. */
  def extract(record: String, encoding: String = "UTF-8"): ExtractOutcome =
    val bytes = record.getBytes(Charset.forName(encoding))
    val recordType = record.drop(1).takeWhile(c => c >= 'a' && c <= 'z')
    val rec = new DblpRecordWritable(
      0L,
      "adversarial.xml",
      encoding,
      recordType,
      false,
      false,
      bytes.length.toLong,
      bytes
    )
    DblpExtract.extract(rec, new DblpRecordParser(dtdEntities), extractContext)

  def accepted(record: String, encoding: String = "UTF-8"): WorkRecord =
    extract(record, encoding) match
      case ExtractOutcome.Accepted(w, _, _, _) => w
      case ExtractOutcome.Rejected(r, _, _)    =>
        throw new AssertionError(s"expected acceptance, got ${r.reasonCode}: ${r.detail}")

  def rejected(record: String, encoding: String = "UTF-8"): ExtractOutcome.Rejected =
    extract(record, encoding) match
      case r: ExtractOutcome.Rejected          => r
      case ExtractOutcome.Accepted(w, _, _, _) =>
        throw new AssertionError(s"expected a reject, got work ${w.workId} titled '${w.title}'")

  // ---- DBLP record reader ------------------------------------------------------------------

  final case class RawRec(offset: Long, recordType: String, truncated: Boolean, text: String)

  /** Every record the DBLP input format yields for `file`, split at `maxSplit` bytes. */
  def readDblp(file: Path, maxSplit: Long = Long.MaxValue): Vector[RawRec] =
    val c = new Configuration()
    c.set("fs.defaultFS", "file:///")
    // The record limit is set explicitly, as `Settings.write` does for a pipeline job, so the
    // reader never relies on its bare-configuration fallback (Phase 4 review H5).
    c.setInt(Settings.DblpMaxRecordBytes, settings().maxRecordBytes)
    val job = Job.getInstance(c)
    FileInputFormat.setInputPaths(job, new HPath(file.toString))
    FileInputFormat.setMaxInputSplitSize(job, maxSplit)
    FileInputFormat.setMinInputSplitSize(job, 1L)
    val format = new DblpXmlInputFormat
    format.getSplits(job).asScala.toVector.flatMap { split =>
      val ctx = new TaskAttemptContextImpl(job.getConfiguration, new TaskAttemptID())
      val reader = format.createRecordReader(split, ctx)
      reader.initialize(split, ctx)
      val out = Vector.newBuilder[RawRec]
      try
        while reader.nextKeyValue() do
          val v = reader.getCurrentValue
          out += RawRec(
            v.offset,
            v.recordType,
            v.truncated,
            new String(v.bytes, StandardCharsets.UTF_8)
          )
      finally reader.close()
      out.result()
    }

  // ---- Output reading ----------------------------------------------------------------------

  def lines(c: Configuration, dir: HPath): Vector[String] =
    val out = Vector.newBuilder[String]
    OutputFiles.partFiles(c, dir).foreach(f => OutputFiles.lines(c, f.getPath)(out += _))
    out.result()

  /** Records of one output, each decoded and validated by `core`; a failure fails the test. */
  def records[T](c: Configuration, dir: HPath)(using w: WireContract[T]): Vector[T] =
    lines(c, dir).map { l =>
      Wire.decode[T](l) match
        case Right(v) => v
        case Left(e)  =>
          throw new AssertionError(
            s"${w.recordType} in $dir failed validation: ${e.map(_.message)}"
          )
    }

  def rejects(c: Configuration, stageDir: HPath): Vector[RejectRecord] =
    records[RejectRecord](c, new HPath(stageDir, OutputNames.Rejects))

  // ---- Job runners -------------------------------------------------------------------------

  final case class Ran(c: Configuration, dir: HPath, result: JobResult)

  def stageDir(root: Path, stage: Stage): HPath = new HPath(root.resolve(stage.stageId).toString)

  def internal(tag: String, path: HPath): InputSpec =
    InputSpec(tag, path.toString, InputMode.LINES, None, "run", optional = true)

  def runJ01(
      root: Path,
      s: PipelineSettings,
      dblp: Path,
      maxSplit: Option[Long] = None
  ): Ran =
    val c = conf(root)
    val out = stageDir(root, Stage.J01)
    val job = DblpExtractJob.configure(c, s, dblp.toString, dtd.toString, snapshot, out)
    maxSplit.foreach { m =>
      job.getConfiguration.setLong("mapreduce.input.fileinputformat.split.maxsize", m)
      job.getConfiguration.setLong("mapreduce.input.fileinputformat.split.minsize", 1L)
    }
    Ran(c, out, JobSupport.run(job, Stage.J01, out))

  def runJ02(root: Path, s: PipelineSettings, inputs: Seq[InputSpec]): Ran =
    val c = conf(root)
    val out = stageDir(root, Stage.J02)
    Ran(c, out, JobSupport.run(SourceNormalizeJob.configure(c, s, inputs, out), Stage.J02, out))

  /** Works (and profiles) inputs of J03 and J05 from the J01 and optional J02 outputs of `root`. */
  def normalizedInputs(root: Path): Vector[InputSpec] =
    Vector(
      internal(RecordTags.Works, new HPath(stageDir(root, Stage.J01), OutputNames.Works)),
      internal(RecordTags.Works, new HPath(stageDir(root, Stage.J02), OutputNames.Works)),
      internal(RecordTags.Profiles, new HPath(stageDir(root, Stage.J02), OutputNames.Profiles))
    )

  def runJ03(root: Path, s: PipelineSettings): Ran =
    val c = conf(root)
    val out = stageDir(root, Stage.J03)
    Ran(
      c,
      out,
      JobSupport.run(
        ExactIdentifierIndexJob.configure(c, s, normalizedInputs(root), out),
        Stage.J03,
        out
      )
    )

  def runJ04(root: Path, s: PipelineSettings): Ran =
    val c = conf(root)
    val out = stageDir(root, Stage.J04)
    val in = Vector(internal("index", new HPath(stageDir(root, Stage.J03), OutputNames.ExactIndex)))
    Ran(c, out, JobSupport.run(ExactIdentifierJoinJob.configure(c, s, in, out), Stage.J04, out))

  def runJ05(root: Path, s: PipelineSettings): Ran =
    val c = conf(root)
    val out = stageDir(root, Stage.J05)
    Ran(
      c,
      out,
      JobSupport.run(BlockingKeyJob.configure(c, s, normalizedInputs(root), out), Stage.J05, out)
    )

  def runJ06(root: Path, s: PipelineSettings): Ran =
    val c = conf(root)
    val out = stageDir(root, Stage.J06)
    val in = Vector(internal("blocks", new HPath(stageDir(root, Stage.J05), OutputNames.Blocks)))
    Ran(c, out, JobSupport.run(CandidateJoinJob.configure(c, s, in, out), Stage.J06, out))

  def runJ07(root: Path, s: PipelineSettings): Ran =
    val c = conf(root)
    val out = stageDir(root, Stage.J07)
    val in =
      Vector(internal(TeamTags.Works, new HPath(stageDir(root, Stage.J01), OutputNames.Works)))
    Ran(c, out, JobSupport.run(PublicationTeamJob.configure(c, s, in, out), Stage.J07, out))

  def runJ08(root: Path, s: PipelineSettings): Ran =
    val c = conf(root)
    val out = stageDir(root, Stage.J08)
    val in =
      Vector(internal(TeamTags.Teams, new HPath(stageDir(root, Stage.J07), OutputNames.Teams)))
    Ran(
      c,
      out,
      JobSupport.run(CoauthorPairExpansionJob.configure(c, s, in, out), Stage.J08, out)
    )
