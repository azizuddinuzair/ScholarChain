package scholarchain.hadoop.pipeline

import java.nio.file.{Path => JPath, Paths}

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.util.{Tool, ToolRunner}

import scholarchain.core.config.{ConfigKeys, ConfigLoader}

/** Parsed command line of the cluster driver: the input root and output root URIs, plus the
  * [[LocalArgs]] flags (attempt, code version, inputs as `SNAPSHOT=PATH`, DTD, configuration file).
  */
final case class DriverArgs(inputRoot: String, outputRoot: String, run: LocalArgs)

object DriverArgs:
  val Usage: String =
    """usage: hadoop jar scholarchain-hadoop-<version>.jar scholarchain.hadoop.pipeline.PipelineDriver
      |  [generic Hadoop options, for example -D mapreduce.job.queuename=Q]
      |  --input-root URI --output-root URI --attempt N --code-version REV
      |  --dblp SNAPSHOT=PATH --dtd PATH
      |  [--openalex-works SNAPSHOT=PATH]... [--openalex-authors SNAPSHOT=PATH]...
      |  [--crossref-works SNAPSHOT=PATH]... [--orcid SNAPSHOT=DIR]... [--config-file FILE]
      |URIs are Hadoop paths (s3://, hdfs://, file://). An input PATH relative to --input-root is
      |named by that relative path in the run manifest (so the run ID does not depend on where the
      |inputs are stored); an absolute PATH or URI is used and named as given. Output goes to
      |<output-root>/snapshot=dblp-<snapshot>/run=<run ID hex>/; an existing run root is refused
      |(use a new --attempt). --config-file is a local file on the driver host, used only when
      |SCHOLARCHAIN_CONFIG_FILE is not set (default config/local-placeholders.conf).""".stripMargin

  private val RootFlags = Set("--input-root", "--output-root")

  def parse(args: Seq[String]): Either[String, DriverArgs] =
    if args.size % 2 != 0 then Left(s"every flag needs a value\n$Usage")
    else
      val pairs = args.grouped(2).toVector
      def one(flag: String) = pairs.collect { case Seq(`flag`, v) => v } match
        case Vector(v) if v.trim.nonEmpty => Right(v.trim)
        case Vector(_)                    => Left(s"$flag is empty\n$Usage")
        case Vector()                     => Left(s"$flag is required\n$Usage")
        case _                            => Left(s"$flag given more than once")
      val rest = pairs.filterNot(p => RootFlags.contains(p.head)).flatten
      for
        in <- one("--input-root")
        out <- one("--output-root")
        r <- LocalArgs
          .parse(rest)
          .left
          .map(e => e.linesIterator.nextOption().getOrElse(e) + "\n" + Usage)
      yield DriverArgs(in, out, r)

/** Cluster-mode driver (D68): runs J01 to J09 in order, as real MapReduce jobs submitted with the
  * Hadoop configuration it is given (YARN on EMR; the local job runner in tests), on input and
  * output URIs from its arguments. Run through `ToolRunner`, so generic Hadoop options (`-D`,
  * `-conf`, `-libjars`) are honored.
  *
  * The run ID and the DBLP snapshot come from the run manifest it builds (exactly as the local
  * bounded pipeline: input snapshots, configuration hash, code digest, attempt), and name the run
  * root `<output-root>/snapshot=dblp-<snapshot>/run=<hex>/`. Outputs are fail-if-exists: an
  * existing run root, stage directory, or job output directory is refused before anything is
  * written there (ruling 10). Each job writes `_counters.json`, and the run writes
  * `run-manifest.json` and `run-outputs.json` (counters and content digests per job) under the run
  * root. All data IO goes through Hadoop FileSystem paths; the master and every path come from the
  * Hadoop configuration and the arguments.
  *
  * Exit codes: 0 success, 2 bad arguments; any other failure (missing input, existing output,
  * failed job) is thrown, so `hadoop jar` exits non-zero.
  */
final class PipelineDriver(env: Map[String, String], workingDir: JPath, log: String => Unit)
    extends Configured
    with Tool:
  @volatile private var last: Option[LocalRunResult] = None

  /** The result of the last successful [[run]] of this instance (for callers such as tests). */
  def lastResult: Option[LocalRunResult] = last

  override def run(args: Array[String]): Int =
    DriverArgs.parse(args.toVector) match
      case Left(err) =>
        System.err.println(err)
        2
      case Right(a) =>
        val conf = Option(getConf).getOrElse(new Configuration())
        val result = PipelineDriver.execute(conf, a, env, workingDir, log)
        last = Some(result)
        result.report.foreach(log)
        0

object PipelineDriver:
  def main(args: Array[String]): Unit =
    val code = ToolRunner.run(
      new Configuration(),
      new PipelineDriver(sys.env, Paths.get("").toAbsolutePath, println),
      args
    )
    sys.exit(code)

  /** Resolves an input against the input root: an absolute path or a URI with a scheme is used as
    * given; anything else is relative to the root. The input must exist.
    */
  def resolve(conf: Configuration, inputRoot: Path, p: String): Path =
    val raw = new Path(p)
    val r = if raw.isAbsolute || raw.toUri.getScheme != null then raw else new Path(inputRoot, p)
    val fs = r.getFileSystem(conf)
    if !fs.exists(r) then throw new IllegalArgumentException(s"input not found: $r")
    fs.makeQualified(r)

  def execute(
      conf: Configuration,
      a: DriverArgs,
      env: Map[String, String],
      workingDir: JPath,
      log: String => Unit
  ): LocalRunResult =
    val effectiveEnv =
      if env.get(ConfigKeys.ConfigFileEnvVar).exists(_.trim.nonEmpty) then env
      else env + (ConfigKeys.ConfigFileEnvVar -> a.run.configFile)
    val config = ConfigLoader.load(effectiveEnv, workingDir) match
      case Right(c)     => c
      case Left(errors) => throw new IllegalStateException(errors.map(_.message).mkString("\n"))
    val rootPath = new Path(a.inputRoot)
    val inputRoot = rootPath.getFileSystem(conf).makeQualified(rootPath)
    val rootPrefix = inputRoot.toString.stripSuffix("/") + "/"
    val l = a.run
    def one(x: SnapshotInput) = x.copy(path = resolve(conf, inputRoot, x.path).toString)
    val inputs = PipelineInputs(
      one(l.dblp),
      resolve(conf, inputRoot, l.dtd).toString,
      l.openAlexWorks.map(one),
      l.openAlexAuthors.map(one),
      l.crossrefWorks.map(one),
      l.orcid.map(one)
    )
    val display: String => String = p =>
      if p.startsWith(rootPrefix) then p.stripPrefix(rootPrefix) else p
    val outRoot = new Path(a.outputRoot)
    val r = Pipeline.execute(
      conf,
      config,
      inputs,
      display,
      outRoot.getFileSystem(conf).makeQualified(outRoot).toString,
      l.codeVersion,
      l.attempt,
      log
    )
    val outputManifest = new Path(r.runRoot, Pipeline.OutputManifestFile)
    val report =
      Vector(
        "==== ScholarChain Hadoop pipeline driver ====",
        s"run ID: ${r.manifest.runId}",
        s"attempt: ${r.manifest.attempt}  code version label: ${r.manifest.codeVersion}  config hash: ${r.manifest.configHash}",
        s"input root: $inputRoot",
        s"run root: ${r.runRoot}",
        s"run output manifest: $outputManifest",
        "==== counters per job ===="
      ) ++ r.jobs.flatMap(j =>
        RunReport.counterBlock(j, r.settings.reducers.forJob(j.stage.reducerName))
      )
    r.copy(report = report)
