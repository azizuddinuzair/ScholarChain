package scholarchain.hadoop.pipeline

import java.nio.file.{Files, Path => JPath, Paths}

import org.apache.hadoop.fs.Path

import scholarchain.core.config.{ConfigKeys, ConfigLoader}
import scholarchain.core.model.RunManifest
import scholarchain.hadoop.common.*

/** Parsed command line of the local bounded pipeline. Raw input paths are relative to
  * `pipeline.local.inputRoot` (or absolute).
  */
final case class LocalArgs(
    attempt: Int,
    codeVersion: String,
    dblp: SnapshotInput,
    dtd: String,
    openAlexWorks: Vector[SnapshotInput],
    openAlexAuthors: Vector[SnapshotInput],
    crossrefWorks: Vector[SnapshotInput],
    orcid: Vector[SnapshotInput],
    configFile: String
)

object LocalArgs:
  val DefaultConfigFile = "config/local-placeholders.conf"

  val Usage: String =
    """usage: LocalBoundedPipeline --attempt N --code-version REV --dblp SNAPSHOT=PATH --dtd PATH
      |  [--openalex-works SNAPSHOT=PATH]... [--openalex-authors SNAPSHOT=PATH]...
      |  [--crossref-works SNAPSHOT=PATH]... [--orcid SNAPSHOT=DIR]... [--config-file FILE]
      |Paths are relative to pipeline.local.inputRoot. --config-file is used only when
      |SCHOLARCHAIN_CONFIG_FILE is not set (default config/local-placeholders.conf).
      |REV is a free-text label; the run ID also covers the digest of the compiled code.
      |A run root that already exists is refused: use a new --attempt.""".stripMargin

  private def snap(flag: String, v: String): Either[String, SnapshotInput] =
    v.split("=", 2) match
      case Array(s, p) if s.trim.nonEmpty && p.trim.nonEmpty => Right(SnapshotInput(s.trim, p.trim))
      case _ => Left(s"$flag expects SNAPSHOT=PATH, got '$v'")

  def parse(args: Seq[String]): Either[String, LocalArgs] =
    val pairs = args.grouped(2).toVector
    if args.size % 2 != 0 then Left(s"every flag needs a value\n$Usage")
    else
      val bad = pairs
        .map(_.head)
        .filterNot(
          Set(
            "--attempt",
            "--code-version",
            "--dblp",
            "--dtd",
            "--openalex-works",
            "--openalex-authors",
            "--crossref-works",
            "--orcid",
            "--config-file"
          )
        )
      def all(flag: String) = pairs.collect { case Seq(`flag`, v) => v }
      def one(flag: String) = all(flag) match
        case Vector(v) => Right(v)
        case Vector()  => Left(s"$flag is required\n$Usage")
        case _         => Left(s"$flag given more than once")
      def many(flag: String) =
        all(flag).foldLeft[Either[String, Vector[SnapshotInput]]](Right(Vector.empty))((acc, v) =>
          acc.flatMap(xs => snap(flag, v).map(xs :+ _))
        )
      if bad.nonEmpty then Left(s"unknown flags: ${bad.mkString(", ")}\n$Usage")
      else
        for
          attemptText <- one("--attempt")
          attempt <- attemptText.toIntOption
            .filter(_ >= 1)
            .toRight("--attempt must be an integer >= 1")
          code <- one("--code-version")
          dblpText <- one("--dblp")
          dblp <- snap("--dblp", dblpText)
          dtd <- one("--dtd")
          ow <- many("--openalex-works")
          oa <- many("--openalex-authors")
          cw <- many("--crossref-works")
          oc <- many("--orcid")
        yield LocalArgs(
          attempt,
          code,
          dblp,
          dtd,
          ow,
          oa,
          cw,
          oc,
          all("--config-file").lastOption.getOrElse(DefaultConfigFile)
        )

/** Outcome of one local run. */
final case class LocalRunResult(
    manifest: RunManifest,
    runRoot: Path,
    settings: PipelineSettings,
    jobs: Vector[JobResult],
    report: Vector[String]
)

/** The local bounded pipeline: J01 to J09 through Hadoop's local job runner, on local files.
  *
  * {{{
  * sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedPipeline --attempt 1 ..."
  * }}}
  *
  * (`Test/runMain` puts the Provided Hadoop libraries on the classpath; see `JOBS.md` for the full
  * command.) Nothing is written outside `pipeline.local.outputRoot`; nothing is written to S3.
  */
object LocalBoundedPipeline:
  def main(args: Array[String]): Unit =
    LocalArgs.parse(args.toVector) match
      case Left(err) => throw new IllegalArgumentException(err)
      case Right(a)  =>
        val result = run(a, sys.env, Paths.get("").toAbsolutePath, println)
        result.report.foreach(println)

  def run(
      a: LocalArgs,
      env: Map[String, String],
      workingDir: JPath,
      log: String => Unit
  ): LocalRunResult =
    val effectiveEnv =
      if env.get(ConfigKeys.ConfigFileEnvVar).exists(_.trim.nonEmpty) then env
      else env + (ConfigKeys.ConfigFileEnvVar -> a.configFile)
    val config = ConfigLoader.load(effectiveEnv, workingDir) match
      case Right(c)     => c
      case Left(errors) => throw new IllegalStateException(errors.map(_.message).mkString("\n"))
    val inputRoot = workingDir.resolve(config.pipeline.local.inputRoot).normalize
    val outputRoot = workingDir.resolve(config.pipeline.local.outputRoot).normalize
    def resolve(p: String): String =
      val r = inputRoot.resolve(p).normalize
      if !Files.exists(r) then throw new IllegalArgumentException(s"input not found: $r")
      r.toString
    def resolveAll(xs: Vector[SnapshotInput]) = xs.map(x => x.copy(path = resolve(x.path)))
    val inputs = PipelineInputs(
      a.dblp.copy(path = resolve(a.dblp.path)),
      resolve(a.dtd),
      resolveAll(a.openAlexWorks),
      resolveAll(a.openAlexAuthors),
      resolveAll(a.crossrefWorks),
      resolveAll(a.orcid)
    )
    // The manifest names inputs by their paths relative to the input root, so the run ID does not
    // depend on where the repository is checked out.
    val display: String => String = p =>
      val rel = inputRoot.relativize(Paths.get(p)).toString
      if rel.startsWith("..") then p else rel
    val conf = Pipeline.localConfiguration(
      outputRoot.resolve("_hadoop-tmp").toString,
      Some(config.pipeline.local.maxTasks)
    )
    val codeDigest = CodeDigest.of()
    val manifest = Pipeline.manifest(
      config,
      inputs,
      Pipeline.sha256(conf, inputs.dtdPath),
      a.codeVersion,
      codeDigest,
      a.attempt,
      display
    ) match
      case Right(m) => m
      case Left(e)  => throw new IllegalStateException(e)
    val settings = PipelineSettings.fromConfig(config, manifest.runId) match
      case Right(s) => s
      case Left(e)  => throw new IllegalStateException(e)
    val runRoot = RunLayout.runRoot(outputRoot.toString, inputs.dblp.snapshot, manifest.runId)
    // Refuses a run root of an earlier invocation (ruling 10).
    Pipeline.writeManifest(conf, runRoot, manifest)
    log(s"run ID: ${manifest.runId}")
    log(s"code digest: $codeDigest")
    log(s"run root: $runRoot")
    val jobs = Pipeline.run(conf, settings, inputs, runRoot, log)
    LocalRunResult(
      manifest,
      runRoot,
      settings,
      jobs,
      report(conf, manifest, settings, runRoot, jobs)
    )

  /** The run report. It reports only jobs run in this invocation: it refuses a job result not run
    * now, and a run root holding any output that no job of this invocation digested (ruling 10).
    * Output digests come from the digests computed right after each job ran (the run output
    * manifest), not from a later re-read.
    */
  def report(
      conf: org.apache.hadoop.conf.Configuration,
      manifest: RunManifest,
      settings: PipelineSettings,
      runRoot: Path,
      jobs: Vector[JobResult]
  ): Vector[String] =
    if jobs.exists(_.skipped) then
      throw new IllegalStateException("refusing to report a job not run in this invocation")
    val digests = jobs.flatMap(_.outputs)
    val onDisk = OutputFiles.outputDirs(conf, runRoot).map(OutputDigest.outputOf).distinct.sorted
    val foreign = onDisk.filterNot(digests.map(_.dir).toSet)
    if foreign.nonEmpty then
      throw new IllegalStateException(
        s"refusing to report: $runRoot holds outputs not produced in this invocation: " +
          foreign.mkString(", ")
      )
    val x = RunReport.extremes(conf, runRoot, settings.maxPairExpansionPerWork)
    val outputManifest = new Path(runRoot, Pipeline.OutputManifestFile)
    Vector(
      "==== ScholarChain local bounded pipeline ====",
      s"run ID: ${manifest.runId}",
      s"attempt: ${manifest.attempt}  code version label: ${manifest.codeVersion}  config hash: ${manifest.configHash}",
      s"code digest (core, entityResolution, hadoop classes): ${manifest.parameters.getOrElse("code.sha256", "-")}",
      s"run output manifest: $outputManifest sha256 ${Pipeline.sha256(conf, outputManifest.toString)}",
      s"input snapshots: ${manifest.inputSnapshots.toVector.sorted.map((k, v) => s"$k=$v").mkString(", ")}",
      s"run root: $runRoot",
      s"intermediate and output codec: ${settings.codec.configName}",
      "==== counters per job ===="
    ) ++ jobs.flatMap(j =>
      RunReport.counterBlock(j, settings.reducers.forJob(j.stage.reducerName))
    ) ++
      Vector("==== rejects by stage and reason (up to 2 examples) ====") ++
      RunReport.rejects(conf, runRoot, 2) ++
      Vector(
        "==== extremes ====",
        s"maximum observed team size: ${x.maxTeamSize} (${x.maxTeamWork})",
        s"largest pair expansion: ${x.largestExpansion} pairs (${x.largestExpansionWork})",
        s"largest observed blocking group: ${x.largestGroup} members (${x.largestGroupKey})",
        s"largest emitted bounded block: ${x.largestBlock} members (${x.largestBlockKey})",
        "==== outputs (directory, records, sorted-record SHA-256) ===="
      ) ++ OutputDigest.render(digests)
