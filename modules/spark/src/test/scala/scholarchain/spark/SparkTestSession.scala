package scholarchain.spark

import java.nio.file.{Files, Path}

import org.apache.spark.sql.SparkSession

/** Base suite for Spark tests: the first test that touches the shared fixture run pays for the
  * whole pipeline, which can exceed munit's default 30 s timeout on a loaded machine.
  */
abstract class SparkSuite extends munit.FunSuite:
  override val munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(10, "min")

/** One local SparkSession shared by every suite in the forked test JVM (suites run one at a time).
  * Two cores and two shuffle partitions keep the fixtures fast while still exercising shuffles.
  */
object SparkTestSession:
  lazy val checkpointRoot: Path = Files.createTempDirectory("scholarchain-spark-checkpoints")

  lazy val spark: SparkSession =
    val s = SparkSession
      .builder()
      .master("local[2]")
      .appName("scholarchain-spark-tests")
      .config("spark.sql.shuffle.partitions", "2")
      .config("spark.ui.enabled", "false")
      .config("spark.sql.session.timeZone", "UTC")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .getOrCreate()
    s.sparkContext.setLogLevel("WARN")
    s.sparkContext.setCheckpointDir(checkpointRoot.toString)
    s
