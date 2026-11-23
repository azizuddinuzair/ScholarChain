package scholarchain.spark

import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.functions.col

import scholarchain.core.config.{ConfigKeys, ConfigLoader}

/** D71 (Phase 10 step 6): `GraphPipelineMain` runs under spark-submit from the packaged jar.
  *
  *   - Location options: every data location can come from the command line as a Hadoop/Spark URI,
  *     overriding the configuration (argument > environment > file), and passes core validation.
  *   - spark-submit entry: `main` is started in a child JVM exactly as spark-submit starts it. The
  *     master arrives only as the `spark.master` system property (spark-submit turns `--master` and
  *     `--conf` into system properties before it calls `main`), there is no `--master` argument,
  *     every location is a `file://` URI, and the working directory holds none of the config's
  *     relative defaults. A second child JVM gets no master at all and must be refused by Spark,
  *     which proves that the code sets no master of its own. spark-submit itself is not run (Phase
  *     10 human decision at launch, cut line 3).
  */
class SparkSubmitEntrySuite extends SparkSuite:

  /** The repository root (the forked test JVM runs in the module directory). */
  private lazy val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("config/scholarchain.conf")))
      .getOrElse(throw new IllegalStateException("repository root with config/ not found"))

  private def repoConfig: String = repoRoot.resolve("config/scholarchain.conf").toString

  /** The one environment variable the configuration requires (an EMR step sets it the same way). */
  private val localEnv: Map[String, String] = Map(ConfigKeys.Environment.envVar.get -> "local")

  private def uri(p: Path): String = p.toAbsolutePath.normalize.toUri.toString

  // ---- command line ----------------------------------------------------------------------------

  test("location options: the full pipeline takes its four locations from the command line") {
    val a = GraphPipelineMain.parse(
      Seq(
        "--code-version",
        "c",
        "--er-run-dir",
        "s3://b/er/run=x",
        "--hadoop-output-root",
        "hdfs:///hadoop",
        "--output-root",
        "file:///out/graph",
        "--checkpoint-dir",
        "hdfs:///ckpt"
      )
    )
    assertEquals(
      a.map(_.locations),
      Right(
        Map(
          "er-run-dir" -> "s3://b/er/run=x",
          "hadoop-output-root" -> "hdfs:///hadoop",
          "output-root" -> "file:///out/graph",
          "checkpoint-dir" -> "hdfs:///ckpt"
        )
      )
    )
    assertEquals(a.map(_.master), Right(None))
    assertEquals(
      GraphPipelineMain.parse(Seq("--code-version", "c")).map(_.locations),
      Right(Map.empty)
    )
  }

  test("location options: each run accepts only the locations it reads; blank values are refused") {
    def left(args: String*) = GraphPipelineMain.parse(args).left.toOption
    assert(
      left("--code-version", "c", "--load-output-root", "s3://b/l").exists(_.contains("not read"))
    )
    assert(
      left("--code-version", "c", "--fact-file-root", "s3://b/f").exists(_.contains("not read"))
    )
    assert(
      left("--stages", "load-files", "--graph-run-dir", "g", "--er-run-dir", "s3://b/e")
        .exists(_.contains("not read by --stages load-files"))
    )
    assert(
      left("--stages", "pair-crosscheck", "--graph-run-dir", "g", "--output-root", "s3://b/o")
        .exists(_.contains("not read"))
    )
    assert(
      left("--code-version", "c", "--output-root", " ").exists(_.contains("must not be blank"))
    )
    assert(
      left("--code-version", "c", "--output-root", "a", "--output-root", "b")
        .exists(_.contains("given twice"))
    )
    assertEquals(
      GraphPipelineMain
        .parse(
          Seq("--stages", "load-files", "--graph-run-dir", "g", "--load-output-root", "s3://b/l")
        )
        .map(_.locations),
      Right(Map("load-output-root" -> "s3://b/l"))
    )
    assertEquals(
      GraphPipelineMain
        .parse(
          Seq("--stages", "fact-files", "--graph-run-dir", "g", "--fact-file-root", "s3://b/f")
        )
        .map(_.locations),
      Right(Map("fact-file-root" -> "s3://b/f"))
    )
    assertEquals(
      GraphPipelineMain
        .parse(
          Seq(
            "--stages",
            "pair-crosscheck",
            "--graph-run-dir",
            "g",
            "--hadoop-output-root",
            "s3://b/h"
          )
        )
        .map(_.locations),
      Right(Map("hadoop-output-root" -> "s3://b/h"))
    )
  }

  test(
    "location options: an argument replaces the environment value; --config keeps env priority"
  ) {
    val args = GraphPipelineMain
      .parse(Seq("--code-version", "c", "--config", "x.conf", "--output-root", "s3://b/new"))
      .toOption
      .get
    val outVar = ConfigKeys.SparkOutputRoot.envVar.get
    val env = args.environment(Map(outVar -> "s3://b/old", "OTHER" -> "kept"))
    assertEquals(env.get(outVar), Some("s3://b/new"))
    assertEquals(env.get(ConfigKeys.ConfigFileEnvVar), Some("x.conf"))
    assertEquals(env.get("OTHER"), Some("kept"))
    val preset = args.environment(Map(ConfigKeys.ConfigFileEnvVar -> "set.conf"))
    assertEquals(preset.get(ConfigKeys.ConfigFileEnvVar), Some("set.conf"))
  }

  test("location options: URIs reach the loaded configuration and pass core validation") {
    val args = GraphPipelineMain
      .parse(
        Seq(
          "--code-version",
          "c",
          "--config",
          repoConfig,
          "--er-run-dir",
          "s3://bucket/er/run=abc",
          "--hadoop-output-root",
          "file:///data/hadoop",
          "--output-root",
          "s3://bucket/graph",
          "--checkpoint-dir",
          "hdfs:///scholarchain/checkpoints"
        )
      )
      .toOption
      .get
    // The file default and an environment value both lose to the argument.
    val base = localEnv + (ConfigKeys.SparkOutputRoot.envVar.get -> "target/from-env")
    val config = ConfigLoader.load(args.environment(base), repoRoot) match
      case Right(c)     => c
      case Left(errors) => fail(errors.map(_.message).mkString("; "))
    assertEquals(config.spark.inputs.erRunDir, "s3://bucket/er/run=abc")
    assertEquals(config.spark.inputs.hadoopOutputRoot, "file:///data/hadoop")
    assertEquals(config.spark.outputRoot, "s3://bucket/graph")
    assertEquals(config.spark.checkpointDir, "hdfs:///scholarchain/checkpoints")
    // An argument is validated like a configured location: evaluation/ is refused.
    val bad = GraphPipelineMain
      .parse(
        Seq("--code-version", "c", "--config", repoConfig, "--er-run-dir", "s3://b/evaluation/x")
      )
      .toOption
      .get
    val refused = ConfigLoader.load(bad.environment(localEnv), repoRoot)
    assert(refused.left.exists(_.exists(_.message.contains("evaluation"))), refused.toString)
  }

  // ---- spark-submit entry (child JVM) ----------------------------------------------------------

  /** A config file that includes the repository config and sets the fixture's graph values, so the
    * child run shapes the graph exactly like [[FixtureRun]]. Locations are not set: they come from
    * the command line.
    */
  private def overlay(dir: Path): Path =
    val s = FixtureRun.settings.spark
    val windows =
      s.windows.map(w => s"${w.windowId}=${w.window.startYear}-${w.window.endYear}").mkString(",")
    val pairs = s.benchmark.explicitPairs.map(p => s"${p.a}|${p.b}").mkString(",")
    val text =
      s"""include "${repoConfig.replace("\\", "/")}"
         |scholarchain.spark {
         |  graphPolicyVersion = "${s.graphPolicyVersion}"
         |  partitions = ${s.partitions}
         |  checkpointInterval = ${s.checkpointInterval}
         |  windows = "$windows"
         |  allYearsWindowId = "${s.allYearsWindowId}"
         |  maxMergeClusterSize = ${s.maxMergeClusterSize}
         |  representativeWorkCap = ${s.representativeWorkCap}
         |  maxTeamWorkCap = ${s.maxTeamWorkCap}
         |  temporalDeltaTopK = ${s.temporalDeltaTopK}
         |  iterations {
         |    connectedComponents = ${s.iterations.connectedComponents}
         |    labelPropagation = ${s.iterations.labelPropagation}
         |    kCore = ${s.iterations.kCore}
         |  }
         |  paths { maxDepth = ${s.paths.maxDepth}, maxSources = ${s.paths.maxSources} }
         |  benchmark {
         |    topK = ${s.benchmark.topK}
         |    randomPairs = ${s.benchmark.randomPairs}
         |    seed = ${s.benchmark.seed}
         |    explicitPairs = "$pairs"
         |  }
         |  distance {
         |    sampleSize = ${s.distance.sampleSize}
         |    seed = ${s.distance.seed}
         |    depthCap = ${s.distance.depthCap}
         |  }
         |}
         |""".stripMargin
    val f = dir.resolve("entry-fixture.conf")
    Files.writeString(f, text, StandardCharsets.UTF_8)
    f

  private final case class Child(exitCode: Int, output: String)

  /** Starts `GraphPipelineMain.main` in a fresh JVM with the test classpath (which holds the
    * Provided Spark and Hadoop jars, as the EMR classpath does), the Spark Java 17 module options
    * of this JVM, `systemProperties` as spark-submit sets them, no `SCHOLARCHAIN_*` environment,
    * and `workDir` as working directory.
    */
  private def runChild(
      workDir: Path,
      systemProperties: Map[String, String],
      args: Seq[String]
  ): Child =
    val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val inherited =
      ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toVector.filter(a =>
        a.startsWith("--add-") || a == "-XX:+IgnoreUnrecognizedVMOptions" ||
          a.startsWith("-Djava.io.tmpdir=") || a.startsWith("-Dfile.encoding=")
      )
    val props = systemProperties.toVector.sorted.map((k, v) => s"-D$k=$v")
    val command = Vector(java, "-Xmx1g") ++ inherited ++ props ++
      Vector(
        "-cp",
        System.getProperty("java.class.path"),
        "scholarchain.spark.GraphPipelineMain"
      ) ++
      args
    val log = Files.createTempFile(workDir, "child-", ".log")
    val pb = new ProcessBuilder(command.asJava)
      .directory(workDir.toFile)
      .redirectErrorStream(true)
      .redirectOutput(log.toFile)
    pb.environment().keySet().removeIf(_.startsWith("SCHOLARCHAIN_"))
    localEnv.foreach((k, v) => pb.environment().put(k, v))
    val process = pb.start()
    if !process.waitFor(8, TimeUnit.MINUTES) then
      process.destroyForcibly()
      fail(s"GraphPipelineMain child JVM did not finish in 8 minutes; log: $log")
    Child(process.exitValue(), Files.readString(log, StandardCharsets.UTF_8))

  /** spark-submit `--conf` values other than the master, as system properties. */
  private val submitConf = Map(
    "spark.app.name" -> "scholarchain-graph",
    "spark.ui.enabled" -> "false",
    "spark.driver.host" -> "127.0.0.1",
    "spark.driver.bindAddress" -> "127.0.0.1"
  )

  private def entryArgs(conf: Path, fixture: Path, out: Path, ckpt: Path): Seq[String] = Seq(
    "--code-version",
    "entry-test",
    "--config",
    conf.toString,
    "--er-run-dir",
    uri(fixture.resolve("er")),
    "--hadoop-output-root",
    uri(fixture.resolve("hadoop")),
    "--output-root",
    uri(out),
    "--checkpoint-dir",
    uri(ckpt)
  )

  test("spark-submit entry: master from spark.master, every location a file:// URI, same graph") {
    val base = Files.createTempDirectory("scholarchain-entry")
    val fixture = GraphFixture.write(base.resolve("fixture"))
    val work = Files.createDirectories(base.resolve("work"))
    val out = base.resolve("graph-out")
    val ckpt = base.resolve("checkpoints")
    val conf = overlay(base)
    val args = entryArgs(conf, fixture, out, ckpt)
    assert(!args.contains("--master"))
    assert(args.filter(_.contains("/")).drop(1).forall(_.startsWith("file:/")), args.toString)

    val child = runChild(work, submitConf + ("spark.master" -> "local[2]"), args)
    assertEquals(child.exitCode, 0, child.output)
    val lines = child.output.linesIterator.toVector
    assert(lines.contains("spark master local[2]"), child.output)
    assert(!lines.exists(l => l.startsWith("invariant ") && l.contains(": FAIL")), child.output)

    // The run ID the child printed is the one computed in this JVM from the same configuration
    // (loaded with the same arguments) and the same file:// inputs.
    val parsed = GraphPipelineMain.parse(args).toOption.get
    val config = ConfigLoader.load(parsed.environment(localEnv), work) match
      case Right(c)     => c
      case Left(errors) => fail(errors.map(_.message).mkString("; "))
    val settings = GraphSettings.from(config)
    assertEquals(settings.spark.outputRoot, parsed.locations("output-root"))
    assert(settings.spark.outputRoot.startsWith("file:/"))
    val inputs = GraphInputs.load(
      SparkTestSession.spark,
      settings.spark.inputs.erRunDir,
      settings.spark.inputs.hadoopOutputRoot,
      settings
    )
    val runId = GraphPipeline.graphRunId(inputs, settings)
    assert(lines.contains(s"graph run $runId"), child.output)

    // Everything was written under the URI locations, nothing under the working directory (whose
    // relative config defaults, such as target/graph, would otherwise be used).
    val runDir = out.resolve(s"run=${runId.stripPrefix("sc:run:")}")
    assert(Files.isRegularFile(runDir.resolve(GraphPipeline.ManifestFile)))
    assert(Files.isDirectory(ckpt))
    assertEquals(
      Files
        .list(work)
        .iterator()
        .asScala
        .filterNot(_.getFileName.toString.startsWith("child-"))
        .toVector,
      Vector.empty
    )

    // Same graph as the in-process fixture run (the graph-shaping configuration is the same).
    val spark = SparkTestSession.spark
    def childTable(relative: String) = spark.read.parquet(uri(runDir.resolve(relative)))
    Seq(
      "nodes/type=researcher",
      "nodes/type=work",
      "edges/type=authored",
      "edges/type=coauthor",
      "edges/type=coauthor-support",
      "metrics/type=researcher",
      "metrics/type=component-summary",
      "metrics/type=community",
      "path-evidence"
    ).foreach { t =>
      assertEquals(childTable(t).count(), FixtureRun.table(t).size.toLong, t)
    }
    val keyCols = Seq("windowId", "researcherA", "researcherB", "jointPublicationCount")
    def keys(rows: Iterable[org.apache.spark.sql.Row]) =
      rows.map(r => keyCols.map(c => String.valueOf(r.getAs[Any](c))).mkString("|")).toVector.sorted
    assertEquals(
      keys(childTable("edges/type=coauthor").select(keyCols.map(col)*).collect()),
      keys(FixtureRun.table("edges/type=coauthor"))
    )
  }

  test("spark-submit entry: with no spark.master and no --master, Spark refuses to start") {
    val base = Files.createTempDirectory("scholarchain-entry-nomaster")
    val fixture = GraphFixture.write(base.resolve("fixture"))
    val work = Files.createDirectories(base.resolve("work"))
    val out = base.resolve("graph-out")
    val child =
      runChild(work, submitConf, entryArgs(overlay(base), fixture, out, base.resolve("c")))
    assertEquals(child.exitCode, 1, child.output)
    assert(child.output.contains("A master URL must be set"), child.output)
    assert(!Files.exists(out))
  }
