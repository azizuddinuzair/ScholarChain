package scholarchain.spark

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

/** Job 7: bridge measures per researcher and window, from the window's coauthor edges and the
  * window's label-propagation communities (job 6).
  *
  * For researcher r with k_r distinct coauthors, of whom k_rc are in community c (r's own community
  * included):
  *   - participation coefficient PC_r = 1 − Σ_c (k_rc / k_r)², 0 when k_r = 0;
  *   - crossCommunityDegree = coauthors outside r's own community;
  *   - distinctOtherCommunityCount = distinct communities other than r's own among the coauthors;
  *   - bridgeScore = PC_r.
  *
  * Limitations: PC depends on the label-propagation communities (and so on their tie-breaks and
  * possible non-convergence); it is not path-based (no betweenness is computed in this phase); it
  * is 0 for a researcher with one coauthor (and at most 1 − 1/k_r in general), so it should be read
  * alongside C_r = k_r. Unweighted: every distinct coauthor counts once, whatever the
  * jointPublicationCount.
  *
  * Output: `windowId`, `researcherId`, `crossCommunityDegree`, `distinctOtherCommunityCount`,
  * `participationCoefficient` for every researcher with a work in the window.
  */
object BridgesJob:

  def run(
      coauthor: CoauthorResult,
      communities: CommunitiesOutput,
      settings: GraphSettings,
      ledger: RunLedger
  ): DataFrame =
    val m = communities.membership.select("windowId", "researcherId", "communityId")
    val ends = coauthor.edges
      .select(col("windowId"), col("researcherA").as("researcherId"), col("researcherB").as("nbr"))
      .union(
        coauthor.edges.select(
          col("windowId"),
          col("researcherB").as("researcherId"),
          col("researcherA").as("nbr")
        )
      )
    val withCommunities = ends
      .join(
        m.select(col("windowId"), col("researcherId").as("nbr"), col("communityId").as("nc")),
        Seq("windowId", "nbr")
      )
      .join(
        m.select(col("windowId"), col("researcherId"), col("communityId").as("oc")),
        Seq("windowId", "researcherId")
      )
    val perCommunity = withCommunities
      .groupBy("windowId", "researcherId", "nc", "oc")
      .agg(count(lit(1)).as("krc"))
    val perResearcher = perCommunity
      .groupBy("windowId", "researcherId")
      .agg(
        sum("krc").as("k"),
        sum(col("krc") * col("krc")).as("sq"),
        sum(when(col("nc") =!= col("oc"), col("krc")).otherwise(0L)).as("cross"),
        sum(when(col("nc") =!= col("oc"), 1L).otherwise(0L)).as("otherCommunities")
      )
    // PC = (k² − Σ k_rc²) / k², from exact integer sums (0.0 exactly when every coauthor shares one
    // community).
    val bridges = GraphColumns.materialize(
      m.select("windowId", "researcherId")
        .join(perResearcher, Seq("windowId", "researcherId"), "left")
        .select(
          col("windowId"),
          col("researcherId"),
          coalesce(col("cross"), lit(0L)).as("crossCommunityDegree"),
          coalesce(col("otherCommunities"), lit(0L)).as("distinctOtherCommunityCount"),
          when(col("k").isNull || col("k") === 0L, lit(0.0))
            .otherwise(
              (col("k") * col("k") - col("sq")).cast("double") / (col("k") * col("k"))
                .cast("double")
            )
            .as("participationCoefficient")
        )
    )
    val stats = bridges
      .groupBy("windowId")
      .agg(
        sum(when(col("participationCoefficient") > 0.0, 1L).otherwise(0L)).as("positive"),
        sum(when(col("crossCommunityDegree") > 0L, 1L).otherwise(0L)).as("crossing")
      )
      .collect()
      .map(r => r.getString(0) -> (r.getLong(1), r.getLong(2)))
      .toMap
    settings.windows.map(WindowSpec.of).foreach { w =>
      val (positive, crossing) = stats.getOrElse(w.windowId, (0L, 0L))
      ledger.count(s"researchersWithPositivePC.${w.windowId}", positive)
      ledger.count(s"researchersWithCrossCommunityCoauthors.${w.windowId}", crossing)
    }
    bridges
