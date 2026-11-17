package scholarchain.spark

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.wire.SchemaVersions

/** Assembles researcher-metrics-v3 rows (flattened window columns) from the breadth measures (job
  * 3), component membership (job 4), and, when those stages ran, community membership (job 6),
  * bridge measures (job 7), and coreness (job 8). A field whose stage did not run is null.
  * Betweenness is always null in Phase 6 (not computed). All joins are on (`windowId`,
  * `researcherId`); every input has exactly one row per researcher with a work in the window.
  */
object MetricsTable:

  def assemble(
      breadth: DataFrame,
      membership: DataFrame,
      ctx: RunContext,
      communities: Option[DataFrame] = None,
      bridges: Option[DataFrame] = None,
      cores: Option[DataFrame] = None
  ): DataFrame =
    val keys = Seq("windowId", "researcherId")
    val base = breadth.join(membership, keys)
    val withCommunities = communities.fold(
      base
        .withColumn("communityId", lit(null).cast(StringType))
        .withColumn("communitySize", lit(null).cast(LongType))
    )(c => base.join(c.select("windowId", "researcherId", "communityId", "communitySize"), keys))
    val withBridges = bridges.fold(
      withCommunities
        .withColumn("crossCommunityDegree", lit(null).cast(LongType))
        .withColumn("distinctOtherCommunityCount", lit(null).cast(LongType))
        .withColumn("participationCoefficient", lit(null).cast(DoubleType))
    )(b =>
      withCommunities.join(
        b.select(
          "windowId",
          "researcherId",
          "crossCommunityDegree",
          "distinctOtherCommunityCount",
          "participationCoefficient"
        ),
        keys
      )
    )
    val withCores = cores.fold(withBridges.withColumn("coreness", lit(null).cast(IntegerType)))(k =>
      withBridges.join(k.select("windowId", "researcherId", "coreness"), keys)
    )
    withCores.select(
      lit(SchemaVersions.ResearcherMetrics).as("schemaVersion"),
      col("researcherId"),
      col("windowId"),
      col("windowStartYear"),
      col("windowEndYear"),
      col("publicationCount"),
      col("distinctCoauthorCount"),
      col("totalCoauthorOccurrences"),
      col("averageCoauthorsPerPaper"),
      col("maximumCoauthorsOnOnePaper"),
      col("maximumTeamWorkIds"),
      col("maximumTeamWorkCount"),
      col("weightedDegree"),
      col("componentId"),
      col("componentSize"),
      col("inLargestComponent"),
      col("communityId"),
      col("communitySize"),
      lit(null).cast(DoubleType).as("approximateBetweenness"),
      col("crossCommunityDegree"),
      col("distinctOtherCommunityCount"),
      col("participationCoefficient"),
      col("participationCoefficient").as("bridgeScore"),
      col("coreness"),
      GraphColumns
        .provenance(ctx, col("researcherId"), SchemaVersions.ResearcherMetrics)
        .as("provenance")
    )
