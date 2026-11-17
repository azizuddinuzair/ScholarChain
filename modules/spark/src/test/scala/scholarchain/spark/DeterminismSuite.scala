package scholarchain.spark

import java.nio.file.Files

import org.apache.spark.sql.Row

/** Same inputs plus same configuration give the same logical output: a second full run of the
  * fixture into another output root (locations are not part of the config hash) produces the same
  * graph run ID, identical sorted rows in every table, and the same counters, invariants, and load
  * manifest tables (file names and bytes may differ; Spark names part files per job).
  */
class DeterminismSuite extends SparkSuite:

  private def rows(runDir: String, relative: String): Vector[String] =
    def render(v: Any): String = v match
      case null                          => "null"
      case r: Row                        => r.toSeq.map(render).mkString("(", ",", ")")
      case s: scala.collection.Seq[?]    => s.map(render).mkString("[", ",", "]")
      case m: scala.collection.Map[?, ?] =>
        m.toSeq.map((k, x) => s"${render(k)}=${render(x)}").sorted.mkString("{", ",", "}")
      case other => other.toString
    val df = SparkTestSession.spark.read.parquet(s"$runDir/$relative")
    // Columns in a fixed order (the window partition column is read back last).
    df.select(df.columns.sorted.map(df.col)*).collect().map(render).toVector.sorted

  test("two runs on the fixture produce identical sorted output in every table") {
    val first = FixtureRun.result
    val s = FixtureRun.settings
    val secondRoot = Files.createTempDirectory("scholarchain-graph-determinism").resolve("graph")
    val settings2 = s.copy(spark = s.spark.copy(outputRoot = secondRoot.toString))
    val spark = SparkTestSession.spark
    val in =
      GraphInputs.load(spark, s.spark.inputs.erRunDir, s.spark.inputs.hadoopOutputRoot, settings2)
    val second = GraphPipeline.run(
      spark,
      in,
      settings2,
      secondRoot.toString,
      Stage.values.toVector,
      "fixture-code"
    )

    assertEquals(second.graphRunId, first.graphRunId)
    val tables = first.ledger.tables.map(_.path)
    assertEquals(second.ledger.tables.map(_.path), tables)
    assertEquals(tables.size, 21)
    tables.foreach { t =>
      val a = rows(first.runDir, t)
      assert(a.nonEmpty, t)
      assertEquals(rows(second.runDir, t), a, t)
    }
    assertEquals(second.manifest.counters, first.manifest.counters)
    assertEquals(second.manifest.invariants, first.manifest.invariants)
    assertEquals(
      second.manifest.copy(stageMetrics = Vector.empty),
      first.manifest.copy(stageMetrics = Vector.empty)
    )
    assertEquals(
      second.loadManifests.map(m =>
        m.target -> m.tables.map(t => (t.tableName, t.path, t.rowCount, t.schemaVersion))
      ),
      first.loadManifests.map(m =>
        m.target -> m.tables.map(t => (t.tableName, t.path, t.rowCount, t.schemaVersion))
      )
    )
  }
