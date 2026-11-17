package scholarchain.spark

import org.apache.spark.sql.{Column, DataFrame, Row, SparkSession}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.wire.SchemaVersions

/** Outputs of job 9.
  *
  * @param trend
  *   temporal-trend-v1 rows (flattened window columns), one per configured window.
  * @param deltas
  *   researcher-temporal-delta-v1 rows: the top `temporalDeltaTopK` researchers by all-years C_r,
  *   for each pair of consecutive dated windows; None when fewer than two dated windows are
  *   configured (no table is written then).
  */
final case class TemporalOutput(trend: DataFrame, deltas: Option[DataFrame])

/** Job 9: temporal views.
  *
  * Trend table (the required temporal output), one row per window: researchers (with a work in the
  * window), works (team works dated in the window), AUTHORED edges of those works, coauthor edges,
  * mean and max team size (distinct canonical researchers per work), the largest component's
  * fraction, the community count, and the mean coreness over the window's researchers. Window
  * inclusion: a work belongs to a window when its year is in [start, end]; works without a year are
  * in no window (their count is on every row).
  *
  * Deltas: for the top `temporalDeltaTopK` researchers by all-years distinct coauthors (ties:
  * smallest ID; rank 1-based), one row per pair of consecutive dated windows (dated windows ordered
  * by start year) with C_r, A_r, M_r, coreness, PC_r, and largest-component membership in both
  * windows; a side is null when the researcher has no work in that window, and a row with both
  * sides null is not written (counted). Community membership is not compared: community IDs are not
  * aligned across windows.
  */
object TemporalJob:

  val trendSchema: StructType = StructType(
    Seq(
      StructField("schemaVersion", StringType, nullable = false),
      StructField("windowId", StringType, nullable = false),
      StructField("windowStartYear", IntegerType, nullable = false),
      StructField("windowEndYear", IntegerType, nullable = false),
      StructField("researcherCount", LongType, nullable = false),
      StructField("workCount", LongType, nullable = false),
      StructField("authoredEdgeCount", LongType, nullable = false),
      StructField("coauthorEdgeCount", LongType, nullable = false),
      StructField("meanTeamSize", DoubleType, nullable = false),
      StructField("maxTeamSize", LongType, nullable = false),
      StructField("largestComponentFraction", DoubleType, nullable = false),
      StructField("communityCount", LongType, nullable = false),
      StructField("meanCoreness", DoubleType, nullable = false),
      StructField("yearlessWorksExcluded", LongType, nullable = false)
    )
  )

  def run(
      spark: SparkSession,
      identity: IdentityResult,
      coauthor: CoauthorResult,
      components: ComponentsOutput,
      communities: CommunitiesOutput,
      metrics: DataFrame,
      settings: GraphSettings,
      ctx: RunContext,
      ledger: RunLedger
  ): TemporalOutput =
    val cfg = settings.spark
    val specs = settings.windows.map(WindowSpec.of)
    val windows = broadcast(GraphColumns.windows(spark, specs))

    def byWindow(df: DataFrame, aggs: Column*): Map[String, Row] =
      df.groupBy("windowId")
        .agg(aggs.head, aggs.tail*)
        .collect()
        .map(r => r.getString(0) -> r)
        .toMap

    val researcherStats = byWindow(
      metrics,
      count(lit(1)).as("n"),
      coalesce(avg(col("coreness").cast("double")), lit(0.0)).as("meanCore")
    )
    val datedTeams = coauthor.workTeams
      .select(col("workId"), col("year"), size(col("researcherIds")).cast("long").as("team"))
      .join(windows, GraphColumns.inWindow(col("year")))
    val workStats = byWindow(
      datedTeams,
      count(lit(1)).as("works"),
      avg(col("team").cast("double")).as("meanTeam"),
      max("team").as("maxTeam")
    )
    val authoredStats = byWindow(
      identity.authored
        .select("workId")
        .join(coauthor.workTeams.select("workId", "year"), "workId")
        .join(windows, GraphColumns.inWindow(col("year"))),
      count(lit(1)).as("authored")
    )
    val edgeStats = byWindow(coauthor.edges, count(lit(1)).as("edges"))
    val fractions = byWindow(components.summaries, max("largestComponentFraction").as("f"))
    val communityStats = byWindow(communities.communities, count(lit(1)).as("communities"))
    val yearless = coauthor.workTeams.where(col("year").isNull).count()

    def long(m: Map[String, Row], w: String, i: Int): Long =
      m.get(w).filterNot(_.isNullAt(i)).map(_.getLong(i)).getOrElse(0L)
    def dbl(m: Map[String, Row], w: String, i: Int): Double =
      m.get(w).filterNot(_.isNullAt(i)).map(_.getDouble(i)).getOrElse(0.0)

    val trendRows = specs.map { w =>
      val id = w.windowId
      Row(
        SchemaVersions.TemporalTrend,
        id,
        w.startYear,
        w.endYear,
        long(researcherStats, id, 1),
        long(workStats, id, 1),
        long(authoredStats, id, 1),
        long(edgeStats, id, 1),
        dbl(workStats, id, 2),
        long(workStats, id, 3),
        dbl(fractions, id, 1),
        long(communityStats, id, 1),
        dbl(researcherStats, id, 2),
        yearless
      )
    }
    trendRows.foreach(r =>
      ledger.note(
        s"trend ${r.getString(1)}",
        s"researchers ${r.getLong(4)}, works ${r.getLong(5)}, authored ${r.getLong(6)}, " +
          s"coauthor edges ${r.getLong(7)}, mean team ${r.getDouble(8)}, max team ${r.getLong(9)}, " +
          s"largest fraction ${r.getDouble(10)}, communities ${r.getLong(11)}, " +
          s"mean coreness ${r.getDouble(12)}, yearless $yearless"
      )
    )
    val trend = spark
      .createDataFrame(spark.sparkContext.parallelize(trendRows, 1), trendSchema)
      .withColumn(
        "provenance",
        GraphColumns.provenance(ctx, col("windowId"), SchemaVersions.TemporalTrend)
      )

    // ---- Per-researcher deltas for the top K by all-years C_r -------------------------------
    val top = metrics
      .where(col("windowId") === lit(cfg.allYearsWindowId))
      .orderBy(col("distinctCoauthorCount").desc, col("researcherId"))
      .limit(cfg.temporalDeltaTopK)
      .select(
        col("researcherId"),
        row_number()
          .over(Window.orderBy(col("distinctCoauthorCount").desc, col("researcherId")))
          .as("allYearsRank")
      )
    val topMat = GraphColumns.materialize(top)
    def point(windowId: String): DataFrame =
      metrics
        .where(col("windowId") === lit(windowId))
        .select(
          col("researcherId"),
          struct(
            col("distinctCoauthorCount"),
            col("averageCoauthorsPerPaper"),
            col("maximumCoauthorsOnOnePaper"),
            col("coreness"),
            col("participationCoefficient"),
            col("inLargestComponent")
          ).as(s"p")
        )
    val pairs = cfg.datedWindows
      .map(WindowSpec.of)
      .sliding(2)
      .collect { case Vector(a, b) =>
        (a, b)
      }
      .toVector
    val deltaParts = pairs.map { (from, to) =>
      topMat
        .join(point(from.windowId).withColumnRenamed("p", "from"), Seq("researcherId"), "left")
        .join(point(to.windowId).withColumnRenamed("p", "to"), Seq("researcherId"), "left")
        .select(
          lit(SchemaVersions.ResearcherTemporalDelta).as("schemaVersion"),
          col("researcherId"),
          col("allYearsRank").cast("int").as("allYearsRank"),
          lit(from.windowId).as("fromWindowId"),
          lit(from.startYear).as("fromWindowStartYear"),
          lit(from.endYear).as("fromWindowEndYear"),
          lit(to.windowId).as("toWindowId"),
          lit(to.startYear).as("toWindowStartYear"),
          lit(to.endYear).as("toWindowEndYear"),
          col("from"),
          col("to")
        )
    }
    val deltas = deltaParts.reduceOption(_ union _).map { all =>
      val m = GraphColumns.materialize(all)
      val empty = m.where(col("from").isNull && col("to").isNull).count()
      ledger.count("temporalDeltaRowsWithoutDatedWork", empty)
      m.where(col("from").isNotNull || col("to").isNotNull)
        .withColumn(
          "provenance",
          GraphColumns.provenance(
            ctx,
            col("researcherId"),
            SchemaVersions.ResearcherTemporalDelta
          )
        )
    }
    ledger.count("temporalDeltaResearchers", topMat.count())
    ledger.count("temporalDeltaWindowPairs", pairs.size.toLong)
    TemporalOutput(trend, deltas)
