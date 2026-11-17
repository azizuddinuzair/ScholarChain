package scholarchain.spark

import scala.collection.mutable

import org.apache.spark.sql.{DataFrame, SaveMode}

import scholarchain.core.model.{InvariantResult, SizeBucket}

/** Driver-side record of one graph run: named counters, invariant results, and the tables written.
  * Only aggregates reach it (counts, histograms, convergence flags); never a node or edge table.
  */
final class RunLedger:
  private val countersMap = mutable.LinkedHashMap.empty[String, Long]
  private val invariantsMap = mutable.LinkedHashMap.empty[String, InvariantResult]
  private val tablesBuf = mutable.ArrayBuffer.empty[WrittenTable]
  private val notesMap = mutable.LinkedHashMap.empty[String, String]

  def count(name: String, value: Long): Unit = countersMap(name) = value

  def invariant(name: String, passed: Boolean, detail: String): Unit =
    invariantsMap(name) = InvariantResult(name, passed, detail)

  /** An invariant whose violation count must be 0. */
  def zero(name: String, violations: Long, what: String): Unit =
    invariant(name, violations == 0L, s"$violations $what")

  def tableWritten(t: WrittenTable): Unit = tablesBuf += t

  /** A report line for the operator (bounded: top-N lists and examples). Printed at the end of a
    * run; not part of the run manifest, whose counters are numeric.
    */
  def note(key: String, value: String): Unit = notesMap(key) = value
  def notes: Vector[(String, String)] = notesMap.toVector

  def counters: Map[String, Long] = countersMap.toMap
  def counter(name: String): Long = countersMap(name)
  def invariants: Vector[InvariantResult] = invariantsMap.values.toVector
  def invariantResult(name: String): InvariantResult = invariantsMap(name)
  def tables: Vector[WrittenTable] = tablesBuf.toVector
  def failedInvariants: Vector[InvariantResult] = invariants.filterNot(_.passed)

/** One table written under the run directory. `path` is relative to the run directory. */
final case class WrittenTable(
    tableName: String,
    path: String,
    schemaVersion: String,
    partitionColumns: Vector[String]
)

/** Output layout under `<outputRoot>/run=<graph run hex>/` (course spec layout): `nodes/type=…`,
  * `edges/type=…`, `metrics/type=…/window=…`, `path-evidence/window=…`, and
  * `semantic-summaries/type=…/window=…` (one table per fact record type, since the four fact
  * records have different schemas). Windowed tables are partitioned by the column `window` (the
  * window ID).
  */
final case class GraphLayout(runDir: String):
  def node(t: String): String = s"nodes/type=$t"
  def edge(t: String): String = s"edges/type=$t"
  def metric(t: String): String = s"metrics/type=$t"
  def pathEvidence: String = "path-evidence"
  def semantic(t: String): String = s"semantic-summaries/type=$t"
  def absolute(relative: String): String = s"$runDir/$relative"

  /** Writes `df` as Parquet at `relative`, failing if the path exists (graph data is never
    * overwritten by an agent; escalation rule 2). Windowed tables get the `window` partition
    * column.
    */
  def write(
      ledger: RunLedger,
      df: DataFrame,
      tableName: String,
      relative: String,
      schemaVersion: String,
      windowed: Boolean
  ): Unit =
    val writer =
      if windowed then
        df.withColumn(GraphColumns.PartitionColumn, df.col("windowId"))
          .write
          .partitionBy(GraphColumns.PartitionColumn)
      else df.write
    writer.mode(SaveMode.ErrorIfExists).parquet(absolute(relative))
    ledger.tableWritten(
      WrittenTable(
        tableName,
        relative,
        schemaVersion,
        if windowed then Vector(GraphColumns.PartitionColumn) else Vector.empty
      )
    )

/** Size buckets used for every size histogram (components, merge clusters): 1, 2, 3–5, 6–10, 11–25,
  * 26–100, 101–1,000, and over 1,000, as listed in the Phase 6 work order (step 4 report). They are
  * a report format, not a tunable parameter.
  */
object SizeBuckets:
  val bounds: Vector[(Long, Option[Long])] = Vector(
    (1L, Some(1L)),
    (2L, Some(2L)),
    (3L, Some(5L)),
    (6L, Some(10L)),
    (11L, Some(25L)),
    (26L, Some(100L)),
    (101L, Some(1000L)),
    (1001L, None)
  )

  /** Index of the bucket that holds `size` (>= 1). */
  def indexOf(size: Long): Int =
    bounds.indexWhere((lo, hi) => size >= lo && hi.forall(size <= _))

  /** A Spark column expression giving the bucket index of a size column. */
  def indexColumn(size: org.apache.spark.sql.Column): org.apache.spark.sql.Column =
    import org.apache.spark.sql.functions.{lit, when}
    bounds.zipWithIndex.reverse.foldLeft(lit(-1)) { case (acc, ((lo, hi), idx)) =>
      val cond = hi.fold(size >= lo)(h => size >= lo && size <= h)
      when(cond, lit(idx)).otherwise(acc)
    }

  /** Full histogram (every bucket, zero counts included) from (bucket index -> count) aggregates.
    */
  def histogram(counts: Map[Int, Long]): Vector[SizeBucket] =
    bounds.zipWithIndex.map { case ((lo, hi), idx) =>
      SizeBucket(lo, hi, counts.getOrElse(idx, 0L))
    }
