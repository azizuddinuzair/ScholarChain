package scholarchain.spark

import java.nio.file.{Files, Path}

import org.apache.spark.sql.Row

/** One pipeline run over [[GraphFixture]], shared by the suites (run lazily, once per test JVM).
  * Assertions read the Parquet tables the run wrote, so they check the real outputs.
  */
object FixtureRun:
  lazy val root: Path = GraphFixture.write(Files.createTempDirectory("scholarchain-graph-fixture"))
  lazy val settings: GraphSettings =
    GraphFixture.settings(GraphFixture.sparkConfig(root, SparkTestSession.checkpointRoot.toString))

  lazy val result: PipelineResult =
    val spark = SparkTestSession.spark
    val cfg = settings.spark
    val inputs = GraphInputs.load(spark, cfg.inputs.erRunDir, cfg.inputs.hadoopOutputRoot, settings)
    GraphPipeline.run(
      spark,
      inputs,
      settings,
      cfg.outputRoot,
      Stage.values.toVector,
      "fixture-code"
    )

  /** Every row of a written table (`relative` to the run directory). Fixture tables are tiny. */
  def table(relative: String): Vector[Row] =
    SparkTestSession.spark.read.parquet(s"${result.runDir}/$relative").collect().toVector

  def counter(name: String): Long = result.ledger.counter(name)

  /** Label (see [[GraphFixture.label]]) of a researcher ID. */
  def lbl(id: String): String =
    GraphFixture.labelOfId.getOrElse(
      id,
      throw new NoSuchElementException(s"unexpected researcher $id")
    )
