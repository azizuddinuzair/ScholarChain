package scholarchain.spark

import java.nio.file.Paths

import org.apache.spark.sql.SparkSession

import scholarchain.core.config.{ConfigKey, ConfigKeys, ConfigLoader}
import scholarchain.core.semantic.FactFilesLayout
import scholarchain.core.storage.LoadFilesLayout

/** Entry point of the graph pipeline.
  *
  * {{{
  * GraphPipelineMain --code-version <git sha> [--config <file>] [--stages identity,coauthor,...]
  *                   [--er-run-dir <uri>] [--hadoop-output-root <uri>] [--output-root <uri>]
  *                   [--checkpoint-dir <uri>] [--master <spark master>]
  * }}}
  *
  *   - `--config`: the HOCON file to load (sets `SCHOLARCHAIN_CONFIG_FILE` unless it is already
  *     set), for example `config/local-placeholders.conf` for a local run. The configuration file
  *     is read from the driver's local file system (under spark-submit cluster mode, ship it with
  *     `--files`); it is configuration, not data.
  *   - `--stages`: comma-separated stages; default every stage. Each stage needs the earlier ones.
  *   - `--master`: Spark master for a local run (for example `local[*]`). Omit it under
  *     spark-submit, which sets the master (the `spark.master` property). The code never sets a
  *     master of its own: without `--master` and without `spark.master`, Spark refuses to start.
  *   - `--code-version`: recorded in the graph run manifest (the git SHA of the code).
  *   - Location options ([[PathOptions]]): each one overrides one configuration key, with the
  *     precedence argument > environment variable > file. The value is any Hadoop or Spark URI
  *     (`s3://`, `hdfs://`, `file://`) or a plain path, and passes the same core validation as the
  *     configured value (it is handed to the config loader as that key's environment variable). A
  *     stage accepts only the location options it reads ([[allowedPathOptions]]). All data IO goes
  *     through the Hadoop `FileSystem` of each path and Spark readers and writers.
  *
  * Phase 7 load files (runs alone, reads an existing accepted graph run, writes under
  * `scholarchain.load.outputRoot`; [[LoadFilesJob]]):
  * {{{
  * GraphPipelineMain --stages load-files --graph-run-dir <dir> [--load-output-root <uri>]
  *                   [--checkpoint-dir <uri>] [--config <file>] [--master <m>]
  * }}}
  *
  * Phase 8 fact files and the J08 pair cross-check (each runs alone and reads an existing accepted
  * graph run; [[FactFilesJob]], [[PairCrosscheckJob]]):
  * {{{
  * GraphPipelineMain --stages fact-files --graph-run-dir <dir> [--fact-file-root <uri>]
  *                   [--checkpoint-dir <uri>] [--config <file>] [--master <m>]
  * GraphPipelineMain --stages pair-crosscheck --graph-run-dir <dir> [--crosscheck-root <dir>]
  *                   [--hadoop-output-root <uri>] [--checkpoint-dir <uri>] [--config <file>]
  *                   [--master <m>]
  * }}}
  * Fact files go under `scholarchain.embeddingOutput.factFileRoot`; the cross-check reads the J08
  * output of the Hadoop run the graph run manifest records, under
  * `scholarchain.spark.inputs.hadoopOutputRoot`, and writes under `--crosscheck-root` (default
  * [[DefaultCrosscheckRoot]], the location the Phase 8 work order names).
  *
  * Exit codes: 0 when every invariant passed; 3 when the run completed and wrote its manifest but
  * at least one invariant failed (for example an iteration cap reached without convergence), or
  * when the pair cross-check wrote its result but found a disagreement; 2 for usage or
  * configuration errors. Other failures throw.
  */
object GraphPipelineMain:

  /** Stages that run alone against an existing graph run (`--graph-run-dir`). */
  val StandaloneStages: Vector[String] =
    Vector(LoadFilesJob.StageId, FactFilesJob.StageId, PairCrosscheckJob.StageId)

  val DefaultCrosscheckRoot: String = "target/crosscheck"

  /** `standalone` is set for a stage that runs alone (`--stages <stage> --graph-run-dir <dir>`):
    * the Phase 7 `load-files` stage or a Phase 8 stage. It needs no code version, and `stages` is
    * then empty.
    */
  final case class Args(
      configFile: Option[String],
      stages: Vector[Stage],
      master: Option[String],
      codeVersion: String,
      standalone: Option[(String, String)] = None,
      crosscheckRoot: String = DefaultCrosscheckRoot,
      locations: Map[String, String] = Map.empty
  ):
    /** The graph run directory when the stage is `load-files`. */
    def loadFilesFrom: Option[String] =
      standalone.collect { case (s, dir) if s == LoadFilesJob.StageId => dir }

    /** The environment handed to the config loader: `base` plus `SCHOLARCHAIN_CONFIG_FILE` from
      * `--config` (unless `base` already sets it) plus one entry per location option, under its
      * key's environment variable, replacing any value in `base` (argument > environment > file).
      * The loader applies these entries over the file and validates them like any configured
      * location.
      */
    def environment(base: Map[String, String]): Map[String, String] =
      val withConfig = configFile match
        case Some(f) if !base.get(ConfigKeys.ConfigFileEnvVar).exists(_.trim.nonEmpty) =>
          base + (ConfigKeys.ConfigFileEnvVar -> f)
        case _ => base
      withConfig ++ locations.map((option, value) => envVarOf(option) -> value)

  /** Location options and the configuration key each one overrides. */
  val PathOptions: Vector[(String, ConfigKey)] = Vector(
    "er-run-dir" -> ConfigKeys.SparkErRunDir,
    "hadoop-output-root" -> ConfigKeys.SparkHadoopOutputRoot,
    "output-root" -> ConfigKeys.SparkOutputRoot,
    "checkpoint-dir" -> ConfigKeys.SparkCheckpointDir,
    "load-output-root" -> ConfigKeys.LoadOutputRoot,
    "fact-file-root" -> ConfigKeys.FactFileRoot
  )

  private def envVarOf(option: String): String =
    PathOptions
      .collectFirst { case (o, k) if o == option => k.envVar }
      .flatten
      .getOrElse(throw new IllegalArgumentException(s"no environment variable for --$option"))

  /** The location options a run reads: the full pipeline (`None`) or one standalone stage. */
  def allowedPathOptions(standalone: Option[String]): Set[String] = standalone match
    case None => Set("er-run-dir", "hadoop-output-root", "output-root", "checkpoint-dir")
    case Some(LoadFilesJob.StageId)      => Set("load-output-root", "checkpoint-dir")
    case Some(FactFilesJob.StageId)      => Set("fact-file-root", "checkpoint-dir")
    case Some(PairCrosscheckJob.StageId) => Set("hadoop-output-root", "checkpoint-dir")
    case Some(_)                         => Set("checkpoint-dir")

  /** The location options in `m`, refused when blank or not read by the run. */
  private def locationsOf(
      m: Map[String, String],
      standalone: Option[String]
  ): Either[String, Map[String, String]] =
    val present = PathOptions.map(_._1).filter(m.contains)
    val allowed = allowedPathOptions(standalone)
    val run = standalone.fold("the full pipeline")(s => s"--stages $s")
    present.find(o => !allowed.contains(o)) match
      case Some(o) =>
        val accepted = allowed.toVector.sorted.map("--" + _).mkString(", ")
        Left(s"--$o is not read by $run (it accepts $accepted)")
      case None =>
        present.find(o => m(o).trim.isEmpty) match
          case Some(o) => Left(s"--$o must not be blank")
          case None    => Right(present.map(o => o -> m(o)).toMap)

  def parse(args: Seq[String]): Either[String, Args] =
    val known =
      Set("config", "stages", "master", "code-version", "graph-run-dir", "crosscheck-root") ++
        PathOptions.map(_._1)
    def loop(rest: List[String], acc: Map[String, String]): Either[String, Map[String, String]] =
      rest match
        case Nil                                                                       => Right(acc)
        case flag :: value :: tail if flag.startsWith("--") && !value.startsWith("--") =>
          val key = flag.stripPrefix("--")
          if !known.contains(key) then Left(s"unknown option $flag")
          else if acc.contains(key) then Left(s"option $flag given twice")
          else loop(tail, acc + (key -> value))
        case other :: _ => Left(s"unexpected argument '$other' (options take one value each)")
    def listed(m: Map[String, String]): Vector[String] =
      m.get("stages").toVector.flatMap(_.split(",").map(_.trim).filter(_.nonEmpty))
    loop(args.toList, Map.empty).flatMap { m =>
      val ids = listed(m)
      val standalone = ids.filter(StandaloneStages.contains)
      if m.contains("crosscheck-root") && ids != Vector(PairCrosscheckJob.StageId) then
        Left(s"--crosscheck-root is used only with --stages ${PairCrosscheckJob.StageId}")
      else if standalone.nonEmpty then
        val stage = standalone.head
        if ids != Vector(stage) then
          Left(s"stage $stage runs alone (it reads an existing graph run)")
        else
          m.get("graph-run-dir")
            .filter(_.trim.nonEmpty)
            .toRight(s"--stages $stage needs --graph-run-dir <dir>")
            .flatMap { dir =>
              val root = m.getOrElse("crosscheck-root", DefaultCrosscheckRoot)
              if root.trim.isEmpty then Left("--crosscheck-root must not be blank")
              else
                locationsOf(m, Some(stage)).map { locations =>
                  Args(
                    m.get("config"),
                    Vector.empty,
                    m.get("master"),
                    m.getOrElse("code-version", ""),
                    Some(stage -> dir),
                    root,
                    locations
                  )
                }
            }
      else if m.contains("graph-run-dir") then
        Left(s"--graph-run-dir is used only with --stages ${StandaloneStages.mkString(" | ")}")
      else
        for
          code <- m
            .get("code-version")
            .filter(_.trim.nonEmpty)
            .toRight("--code-version is required")
          stages <- m.get("stages").fold(Right(Stage.values.toVector))(Stage.parse)
          locations <- locationsOf(m, None)
        yield Args(
          m.get("config"),
          stages,
          m.get("master"),
          code,
          locations = locations
        )
    }

  def main(argv: Array[String]): Unit =
    val args = parse(argv.toSeq) match
      case Right(a)  => a
      case Left(msg) =>
        System.err.println(s"GraphPipelineMain: $msg")
        sys.exit(2)
    val env = args.environment(sys.env)
    val config = ConfigLoader.load(env, Paths.get("").toAbsolutePath) match
      case Right(c)     => c
      case Left(errors) =>
        System.err.println("Invalid ScholarChain configuration:")
        errors.foreach(e => System.err.println(s"  - ${e.message}"))
        sys.exit(2)
    val settings = GraphSettings.from(config)
    val builder = SparkSession
      .builder()
      .appName("scholarchain-graph")
      .config("spark.sql.shuffle.partitions", settings.spark.partitions.toString)
      .config("spark.sql.session.timeZone", "UTC")
      // Reliable checkpoints (GraphColumns.materialize, iterative jobs) are deleted once no
      // longer referenced, so the checkpoint directory does not grow with every stage.
      .config("spark.cleaner.referenceTracking.cleanCheckpoints", "true")
    // No master of our own: spark-submit supplies it as the `spark.master` property; `--master`
    // is only for local runs.
    val spark = args.master.fold(builder)(m => builder.master(m)).getOrCreate()
    println(s"spark master ${spark.sparkContext.master}")
    spark.sparkContext.setCheckpointDir(settings.spark.checkpointDir)
    try
      args.standalone.foreach {
        case (FactFilesJob.StageId, dir) =>
          val started = System.nanoTime()
          val r = FactFilesJob.run(
            spark,
            dir,
            config.embeddingOutput.factFileRoot,
            settings.spark.allYearsWindowId,
            settings.spark.partitions
          )
          val seconds = (System.nanoTime() - started) / 1e9
          println(s"graph run ${r.graphRunId}")
          println(s"selected window ${r.selectedWindowId}")
          println(s"fact-file directory ${r.outRunDir}")
          r.files.foreach(f =>
            println(
              s"file ${f.entry.path} rows=${f.entry.rowCount} bytes=${f.entry.bytes} " +
                s"sha256=${f.entry.sha256}"
            )
          )
          r.manifest.sourceTables.foreach(t =>
            println(
              s"source ${t.tableName} ${t.schemaVersion} rows=${t.rowCount} " +
                s"filesVerified=${t.files.size}"
            )
          )
          r.counters.foreach((k, v) => println(s"counter $k = $v"))
          println(s"manifest ${FactFilesLayout.ManifestFileName} sha256=${r.manifestSha256}")
          println(f"wall time $seconds%.1f s")
          spark.stop()
          sys.exit(0)
        case (PairCrosscheckJob.StageId, dir) =>
          val started = System.nanoTime()
          val r = PairCrosscheckJob.run(
            spark,
            dir,
            settings.spark.inputs.hadoopOutputRoot,
            args.crosscheckRoot,
            settings.spark.allYearsWindowId
          )
          val seconds = (System.nanoTime() - started) / 1e9
          print(r.json)
          println(s"result ${r.outFile}")
          println(f"wall time $seconds%.1f s")
          spark.stop()
          sys.exit(if r.agreement then 0 else 3)
        case _ => ()
      }
      args.loadFilesFrom.foreach { dir =>
        val started = System.nanoTime()
        val r = LoadFilesJob.run(spark, dir, config.load.outputRoot, settings.spark.partitions)
        val seconds = (System.nanoTime() - started) / 1e9
        println(s"graph run ${r.graphRunId}")
        println(s"load-file directory ${r.outRunDir}")
        r.elements.foreach(e =>
          println(
            s"element ${e.target} ${e.element}: rows=${e.rows} bytes=${e.bytes} files=${e.files} " +
              s"replacedLineBreakValues=${e.replacedValues}"
          )
        )
        println(s"total nodes ${r.nodeCount}")
        println(s"total relationships ${r.relationshipCount}")
        println(s"replacedLineBreakValues total ${r.elements.map(_.replacedValues).sum}")
        r.manifest.files.foreach(f =>
          println(s"file ${f.path} rows=${f.rowCount} bytes=${f.bytes} sha256=${f.sha256}")
        )
        println(s"manifest ${LoadFilesLayout.ManifestFile} sha256=${r.manifestSha256}")
        println(f"wall time $seconds%.1f s")
        spark.stop()
        sys.exit(0)
      }
      val started = System.nanoTime()
      val inputs = GraphInputs.load(
        spark,
        settings.spark.inputs.erRunDir,
        settings.spark.inputs.hadoopOutputRoot,
        settings
      )
      val result = GraphPipeline.run(
        spark,
        inputs,
        settings,
        settings.spark.outputRoot,
        args.stages,
        args.codeVersion
      )
      val seconds = (System.nanoTime() - started) / 1e9
      println(s"graph run ${result.graphRunId}")
      println(s"run directory ${result.runDir}")
      println(f"wall time $seconds%.1f s")
      result.ledger.counters.toVector.sortBy(_._1).foreach((k, v) => println(s"counter $k = $v"))
      result.ledger.invariants.foreach(i =>
        println(s"invariant ${i.name}: ${if i.passed then "PASS" else "FAIL"} (${i.detail})")
      )
      result.ledger.notes.foreach((k, v) => println(s"note $k: $v"))
      result.ledger.tables.foreach(t => println(s"table ${t.tableName} -> ${t.path}"))
      val failed = result.ledger.failedInvariants
      spark.stop()
      if failed.nonEmpty then
        System.err.println(
          s"${failed.size} invariant(s) failed: ${failed.map(_.name).mkString(", ")}"
        )
        sys.exit(3)
    finally if !spark.sparkContext.isStopped then spark.stop()
