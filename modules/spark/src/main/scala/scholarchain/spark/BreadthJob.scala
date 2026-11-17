package scholarchain.spark

import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions.*

/** Job 3: collaboration breadth and team size, per researcher and window. The measures stay
  * separate; there is no composite score.
  *
  * Team of work w: its set of distinct canonical researchers; n_w is that set's size.
  *   - P_r: works of r in the window.
  *   - C_r: distinct coauthors (edges of r in the window's coauthor graph).
  *   - T_r = Σ (n_w − 1) over r's works, from the team records.
  *   - A_r = T_r / P_r.
  *   - M_r = max (n_w − 1), with every work attaining it (sorted ascending, capped at
  *     `maxTeamWorkCap`, plus the full count).
  *   - W_r = Σ jointPublicationCount over r's edges, from the edge table.
  *
  * W_r equals T_r when every team is fully expanded into pairs (each joint work adds one to the
  * weight of each of the n_w − 1 edges of r). The number of researchers where they differ is
  * reported with its cause; with J07 teams expanded in full by job 2 it is expected to be 0.
  *
  * Output columns: the window columns, `researcherId`, `publicationCount`, `distinctCoauthorCount`,
  * `totalCoauthorOccurrences`, `averageCoauthorsPerPaper`, `maximumCoauthorsOnOnePaper`,
  * `maximumTeamWorkIds`, `maximumTeamWorkCount`, `weightedDegree`.
  */
object BreadthJob:

  def run(
      spark: SparkSession,
      coauthor: CoauthorResult,
      settings: GraphSettings,
      ledger: RunLedger
  ): DataFrame =
    val cfg = settings.spark
    val windowSpecs = settings.windows.map(WindowSpec.of)
    val windows = broadcast(GraphColumns.windows(spark, windowSpecs))
    val byWork = coauthor.workTeams
      .select(
        col("workId"),
        col("year"),
        (size(col("researcherIds")) - 1).as("coauthors"),
        explode(col("researcherIds")).as("researcherId")
      )
      .join(windows, GraphColumns.inWindow(col("year")))
    val teamMeasures = byWork
      .groupBy(col("windowId"), col("windowStartYear"), col("windowEndYear"), col("researcherId"))
      .agg(
        count(lit(1)).as("publicationCount"),
        sum("coauthors").cast("long").as("totalCoauthorOccurrences"),
        max("coauthors").cast("long").as("maximumCoauthorsOnOnePaper"),
        collect_list(struct(col("coauthors"), col("workId"))).as("teamWorks")
      )
      .withColumn(
        "maxWorks",
        sort_array(
          transform(
            filter(
              col("teamWorks"),
              x => x.getField("coauthors") === col("maximumCoauthorsOnOnePaper")
            ),
            x => x.getField("workId")
          )
        )
      )
    val ends = coauthor.edges
      .select(
        col("windowId"),
        col("researcherA").as("researcherId"),
        col("jointPublicationCount")
      )
      .union(
        coauthor.edges.select(
          col("windowId"),
          col("researcherB").as("researcherId"),
          col("jointPublicationCount")
        )
      )
    val degree = ends
      .groupBy("windowId", "researcherId")
      .agg(
        count(lit(1)).as("distinctCoauthorCount"),
        sum("jointPublicationCount").as("weightedDegree")
      )
    val breadthRows = teamMeasures
      .join(degree, Seq("windowId", "researcherId"), "left")
      .select(
        col("windowId"),
        col("windowStartYear"),
        col("windowEndYear"),
        col("researcherId"),
        col("publicationCount"),
        coalesce(col("distinctCoauthorCount"), lit(0L)).as("distinctCoauthorCount"),
        col("totalCoauthorOccurrences"),
        (col("totalCoauthorOccurrences").cast("double") / col("publicationCount").cast("double"))
          .as("averageCoauthorsPerPaper"),
        col("maximumCoauthorsOnOnePaper"),
        slice(col("maxWorks"), 1, cfg.maxTeamWorkCap).as("maximumTeamWorkIds"),
        size(col("maxWorks")).cast("long").as("maximumTeamWorkCount"),
        coalesce(col("weightedDegree"), lit(0L)).as("weightedDegree")
      )
    val breadth = GraphColumns.materialize(breadthRows)

    val stats = breadth
      .groupBy("windowId")
      .agg(
        count(lit(1)).as("researchers"),
        sum(when(col("weightedDegree") =!= col("totalCoauthorOccurrences"), 1L).otherwise(0L))
          .as("wNotT")
      )
      .collect()
      .map(r => r.getString(0) -> (r.getLong(1), r.getLong(2)))
      .toMap
    val endpointsWithoutWork = degree
      .join(
        teamMeasures.select("windowId", "researcherId"),
        Seq("windowId", "researcherId"),
        "left_anti"
      )
      .count()
    ledger.zero(
      "edgeEndpointsHaveWorksInWindow",
      endpointsWithoutWork,
      "edge endpoints with no work in the edge's window"
    )
    windowSpecs.foreach { w =>
      val (n, wNotT) = stats.getOrElse(w.windowId, (0L, 0L))
      ledger.count(s"researchers.${w.windowId}", n)
      ledger.count(s"researchersWithWeightedDegreeNotEqualT.${w.windowId}", wNotT)
      ledger.invariant(
        s"weightedDegreeEqualsT.${w.windowId}",
        wNotT == 0L,
        if wNotT == 0L then
          "W_r = T_r for every researcher: every team is fully expanded into pairs"
        else
          s"$wNotT researchers have W_r != T_r; cause: a team not fully expanded into pairs " +
            "(team mentions without a researcher, see teamMentionsResolve)"
      )
    }
    breadth
