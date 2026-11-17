package scholarchain.spark

import org.apache.spark.sql.functions.*

/** Proves the build wiring: a local SparkSession starts on JDK 17 in the forked test JVM, runs a
  * shuffle, and returns an exact aggregate.
  */
class SparkSmokeSuite extends SparkSuite:
  test("a local SparkSession starts and runs a shuffle with an exact result") {
    val spark = SparkTestSession.spark
    val df = spark.range(0, 1000).withColumn("bucket", col("id") % 7)
    val counts = df.groupBy("bucket").count().orderBy("bucket").collect()
    assertEquals(counts.length, 7)
    assertEquals(counts.map(_.getLong(1)).sum, 1000L)
    // 1000 = 7 * 142 + 6, so buckets 0..5 hold 143 rows and bucket 6 holds 142.
    assertEquals(counts.map(_.getLong(1)).toVector, Vector.fill(6)(143L) :+ 142L)
    assertEquals(spark.version.take(3), "4.1")
  }
