package scholarchain.spark

import java.nio.file.Paths

import org.apache.spark.sql.SparkSession

import scholarchain.core.config.{ConfigKeys, ConfigLoader}
import scholarchain.core.storage.LoadFilesLayout

/** Entry point of the graph pipeline.
  *
  * {{{
  * GraphPipelineMain --code-version <git sha> [--config <file>] [--stages identity,coauthor,...]
  *                   [--master <spark master>]
  * }}}
  *
  *   - `--config`: the HOCON file to load (sets `SCHOLARCHAIN_CONFIG_FILE` unless it is already
  *     set), for example `config/local-placeholders.conf` for a local run.
  *   - `--stages`: comma-separated stages; default every stage. Each stage needs the earlier ones.
  *   - `--master`: Spark master for a local run (for example `local[*]`). Omit it under
  *     spark-submit, which sets the master.
  *   - `--code-version`: recorded in the graph run manifest (the git SHA of the code).
  *
  * Phase 7 load files (runs alone, reads an existing accepted graph run, writes under
  * `scholarchain.load.outputRoot`; [[LoadFilesJob]]):
  * {{{
  * GraphPipelineMain --stages load-files --graph-run-dir <dir> [--config <file>] [--master <m>]
  * }}}
  *
  * Exit codes: 0 when every invariant passed; 3 when the run completed and wrote its manifest but
  * at least one invariant failed (for example an iteration cap reached without convergence); 2 for
  * usage or configuration errors. Other failures throw.
  */
object GraphPipelineMain:

  /** `loadFilesFrom` is set for the Phase 7 `load-files` stage (`--stages load-files
    * --graph-run-dir <dir>`), which runs alone and needs no code version; `stages` is then empty.
    */
  final case class Args(
      configFile: Option[String],
      stages: Vector[Stage],
      master: Option[String],
      codeVersion: String,
      loadFilesFrom: Option[String] = None
  )

  def parse(args: Seq[String]): Either[String, Args] =
    val known = Set("config", "stages", "master", "code-version", "graph-run-dir")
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
      if ids.contains(LoadFilesJob.StageId) then
        if ids != Vector(LoadFilesJob.StageId) then
          Left(s"stage ${LoadFilesJob.StageId} runs alone (it reads an existing graph run)")
        else
          m.get("graph-run-dir")
            .filter(_.trim.nonEmpty)
            .toRight(s"--stages ${LoadFilesJob.StageId} needs --graph-run-dir <dir>")
            .map(dir =>
              Args(
                m.get("config"),
                Vector.empty,
                m.get("master"),
                m.getOrElse("code-version", ""),
                Some(dir)
              )
            )
      else if m.contains("graph-run-dir") then
        Left(s"--graph-run-dir is used only with --stages ${LoadFilesJob.StageId}")
      else
        for
          code <- m
            .get("code-version")
            .filter(_.trim.nonEmpty)
            .toRight("--code-version is required")
          stages <- m.get("stages").fold(Right(Stage.values.toVector))(Stage.parse)
        yield Args(m.get("config"), stages, m.get("master"), code)
    }

  def main(argv: Array[String]): Unit =
    val args = parse(argv.toSeq) match
      case Right(a)  => a
      case Left(msg) =>
        System.err.println(s"GraphPipelineMain: $msg")
        sys.exit(2)
    val env = args.configFile match
      case Some(f) if !sys.env.get(ConfigKeys.ConfigFileEnvVar).exists(_.trim.nonEmpty) =>
        sys.env + (ConfigKeys.ConfigFileEnvVar -> f)
      case _ => sys.env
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
    val spark = args.master.fold(builder)(m => builder.master(m)).getOrCreate()
    spark.sparkContext.setCheckpointDir(settings.spark.checkpointDir)
    try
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
