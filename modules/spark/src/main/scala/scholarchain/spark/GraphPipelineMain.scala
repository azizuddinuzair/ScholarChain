package scholarchain.spark

import java.nio.file.Paths

import org.apache.spark.sql.SparkSession

import scholarchain.core.config.{ConfigKeys, ConfigLoader}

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
  * Exit codes: 0 when every invariant passed; 3 when the run completed and wrote its manifest but
  * at least one invariant failed (for example an iteration cap reached without convergence); 2 for
  * usage or configuration errors. Other failures throw.
  */
object GraphPipelineMain:

  final case class Args(
      configFile: Option[String],
      stages: Vector[Stage],
      master: Option[String],
      codeVersion: String
  )

  def parse(args: Seq[String]): Either[String, Args] =
    def loop(rest: List[String], acc: Map[String, String]): Either[String, Map[String, String]] =
      rest match
        case Nil                                                                       => Right(acc)
        case flag :: value :: tail if flag.startsWith("--") && !value.startsWith("--") =>
          val key = flag.stripPrefix("--")
          if !Set("config", "stages", "master", "code-version").contains(key) then
            Left(s"unknown option $flag")
          else if acc.contains(key) then Left(s"option $flag given twice")
          else loop(tail, acc + (key -> value))
        case other :: _ => Left(s"unexpected argument '$other' (options take one value each)")
    for
      m <- loop(args.toList, Map.empty)
      code <- m.get("code-version").filter(_.trim.nonEmpty).toRight("--code-version is required")
      stages <- m.get("stages").fold(Right(Stage.values.toVector))(Stage.parse)
    yield Args(m.get("config"), stages, m.get("master"), code)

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
