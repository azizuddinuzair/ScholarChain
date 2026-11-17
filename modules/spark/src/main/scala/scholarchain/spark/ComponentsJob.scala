package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import org.apache.spark.storage.StorageLevel

import scholarchain.core.model.SizeBucket
import scholarchain.core.wire.SchemaVersions

/** Outputs of job 4.
  *
  * @param membership
  *   `windowId`, `researcherId`, `componentId`, `componentSize`, `inLargestComponent`, for every
  *   researcher with at least one work in the window.
  * @param summaries
  *   component-summary-v1 rows (flattened window columns), one per window.
  */
final case class ComponentsOutput(membership: DataFrame, summaries: DataFrame)

/** Job 4: connected components per window, by large-star/small-star ([[ConnectedComponents]]), run
  * once per window on that window's coauthor edges. Vertices are the researchers with at least one
  * work in the window, so a researcher without coauthors there is a singleton component. The
  * component ID is `ComponentId.of(window, policy, smallest researcher ID)`. The largest component
  * is the one with most researchers, ties broken by the smallest component ID.
  */
object ComponentsJob:

  val summarySchema: StructType = StructType(
    Seq(
      StructField("schemaVersion", StringType, nullable = false),
      StructField("windowId", StringType, nullable = false),
      StructField("windowStartYear", IntegerType, nullable = false),
      StructField("windowEndYear", IntegerType, nullable = false),
      StructField("researcherCount", LongType, nullable = false),
      StructField("componentCount", LongType, nullable = false),
      StructField("largestComponentId", StringType, nullable = true),
      StructField("largestComponentSize", LongType, nullable = false),
      StructField("largestComponentFraction", DoubleType, nullable = false),
      StructField("singletonCount", LongType, nullable = false),
      StructField(
        "sizeHistogram",
        ArrayType(
          StructType(
            Seq(
              StructField("minSize", LongType, nullable = false),
              StructField("maxSize", LongType, nullable = true),
              StructField("count", LongType, nullable = false)
            )
          ),
          containsNull = false
        ),
        nullable = false
      ),
      StructField("iterations", IntegerType, nullable = false),
      StructField("converged", BooleanType, nullable = false)
    )
  )

  def run(
      spark: SparkSession,
      coauthor: CoauthorResult,
      breadth: DataFrame,
      settings: GraphSettings,
      ctx: RunContext,
      ledger: RunLedger
  ): ComponentsOutput =
    val cfg = settings.spark
    val componentId = GraphColumns.componentId(settings.policyVersion)
    val perWindow = settings.windows.map(WindowSpec.of).map { w =>
      val vertices =
        breadth.where(col("windowId") === lit(w.windowId)).select(col("researcherId").as("id"))
      val edges = coauthor.edges
        .where(col("windowId") === lit(w.windowId))
        .select(col("researcherA").as("src"), col("researcherB").as("dst"))
      val cc = ConnectedComponents.run(
        vertices,
        edges,
        cfg.iterations.connectedComponents,
        cfg.checkpointInterval
      )
      val labelled = cc.labels
        .select(
          col("id").as("researcherId"),
          componentId(lit(w.startYear), lit(w.endYear), col("label")).as("componentId")
        )
        .persist(StorageLevel.MEMORY_AND_DISK)
      val sizes = labelled
        .groupBy("componentId")
        .agg(count(lit(1)).as("componentSize"))
        .persist(StorageLevel.MEMORY_AND_DISK)
      val totals = sizes
        .agg(
          coalesce(sum("componentSize"), lit(0L)),
          count(lit(1)),
          coalesce(sum(when(col("componentSize") === 1, 1L).otherwise(0L)), lit(0L))
        )
        .first()
      val researcherCount = totals.getLong(0)
      val componentCount = totals.getLong(1)
      val singletons = totals.getLong(2)
      val largest = sizes.orderBy(col("componentSize").desc, col("componentId")).limit(1).collect()
      val largestId = largest.headOption.map(_.getString(0))
      val largestSize = largest.headOption.map(_.getLong(1)).getOrElse(0L)
      val histogram = SizeBuckets.histogram(
        sizes
          .groupBy(SizeBuckets.indexColumn(col("componentSize")).as("bucket"))
          .count()
          .collect()
          .map(r => r.getInt(0) -> r.getLong(1))
          .toMap
      )
      val fraction = if researcherCount > 0 then largestSize.toDouble / researcherCount else 0.0
      ledger.count(s"componentIterations.${w.windowId}", cc.iterations.toLong)
      ledger.count(s"components.${w.windowId}", componentCount)
      ledger.count(s"largestComponentSize.${w.windowId}", largestSize)
      ledger.count(s"singletonComponents.${w.windowId}", singletons)
      ledger.invariant(
        s"componentsConverged.${w.windowId}",
        cc.converged,
        s"connected components ${if cc.converged then "converged" else "did NOT converge"} after " +
          s"${cc.iterations} rounds (cap ${cfg.iterations.connectedComponents})"
      )
      val summary = Row(
        SchemaVersions.ComponentSummary,
        w.windowId,
        w.startYear,
        w.endYear,
        researcherCount,
        componentCount,
        largestId.orNull,
        largestSize,
        fraction,
        singletons,
        histogram.map(b => Row(b.minSize, b.maxSize.map(Long.box).orNull, b.count)),
        cc.iterations,
        cc.converged
      )
      val membership = labelled
        .join(sizes, "componentId")
        .select(
          lit(w.windowId).as("windowId"),
          col("researcherId"),
          col("componentId"),
          col("componentSize"),
          (col("componentId") <=> lit(largestId.orNull)).as("inLargestComponent")
        )
      (membership, summary, () => { cc.release(); labelled.unpersist(); sizes.unpersist() })
    }
    val membership = GraphColumns.materialize(perWindow.map(_._1).reduce(_ union _))
    // Each window's components, labels and sizes are now copied into `membership`: release them.
    perWindow.foreach(_._3())
    val summaries = spark
      .createDataFrame(spark.sparkContext.parallelize(perWindow.map(_._2), 1), summarySchema)
      .withColumn(
        "provenance",
        GraphColumns.provenance(ctx, col("windowId"), SchemaVersions.ComponentSummary)
      )
    ComponentsOutput(membership, summaries)

  /** Bucket list helper for tests and reports. */
  def histogramOf(sizes: Seq[Long]): Vector[SizeBucket] =
    SizeBuckets.histogram(sizes.groupBy(SizeBuckets.indexOf).view.mapValues(_.size.toLong).toMap)
