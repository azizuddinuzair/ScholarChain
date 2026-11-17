package scholarchain.spark

import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions.*

import scholarchain.core.wire.SchemaVersions

/** Outputs of job 6.
  *
  * @param membership
  *   `windowId`, `researcherId`, `communityId`, `communitySize`: every researcher with a work in
  *   the window (community membership; also written on the researcher metrics rows).
  * @param communities
  *   community-v1 rows (flattened window columns), one per window and community.
  * @param links
  *   community-link-v1 rows: cross-community coauthor edges aggregated per community pair.
  */
final case class CommunitiesOutput(membership: DataFrame, communities: DataFrame, links: DataFrame)

/** Job 6: communities per window by synchronous label propagation weighted by
  * `jointPublicationCount` ([[LabelPropagation]]), run once per window on that window's coauthor
  * edges. Vertices are the researchers with a work in the window; one without coauthors is a
  * community of one. The community ID is `CommunityId.of(window, policy, final label)`.
  *
  * Limitations: synchronous label propagation can oscillate (reported per window as a failed
  * `communitiesConverged` invariant, with the changes per iteration as counters); communities are
  * computed independently per window, so community IDs are not aligned across windows; the result
  * depends on the self-vote rule and the smallest-label tie-break described in
  * [[LabelPropagation]].
  */
object CommunitiesJob:

  def run(
      spark: SparkSession,
      coauthor: CoauthorResult,
      breadth: DataFrame,
      components: ComponentsOutput,
      settings: GraphSettings,
      ctx: RunContext,
      ledger: RunLedger
  ): CommunitiesOutput =
    val cfg = settings.spark
    val communityId = GraphColumns.communityId(settings.policyVersion)
    val perWindow = settings.windows.map(WindowSpec.of).map { w =>
      val vertices =
        breadth.where(col("windowId") === lit(w.windowId)).select(col("researcherId").as("id"))
      val edges = coauthor.edges
        .where(col("windowId") === lit(w.windowId))
        .select(
          col("researcherA").as("src"),
          col("researcherB").as("dst"),
          col("jointPublicationCount").as("weight")
        )
      val lpa = LabelPropagation.run(
        vertices,
        edges,
        cfg.iterations.labelPropagation,
        cfg.checkpointInterval
      )
      ledger.count(s"communityIterations.${w.windowId}", lpa.iterations.toLong)
      lpa.changes.zipWithIndex
        .foreach((n, i) => ledger.count(f"communityChanges.${w.windowId}.iteration${i + 1}%03d", n))
      ledger.invariant(
        s"communitiesConverged.${w.windowId}",
        lpa.converged,
        s"label propagation ${if lpa.converged then "converged" else "did NOT converge"} after " +
          s"${lpa.iterations} iterations (cap ${cfg.iterations.labelPropagation}); changes per " +
          s"iteration: ${lpa.changes.mkString(",")}"
      )
      val rows = lpa.labels.select(
        lit(w.windowId).as("windowId"),
        lit(w.startYear).as("windowStartYear"),
        lit(w.endYear).as("windowEndYear"),
        col("id").as("researcherId"),
        col("label")
      )
      (rows, lpa)
    }
    val labelled = GraphColumns.materialize(
      perWindow
        .map(_._1)
        .reduce(_ union _)
        .withColumn(
          "communityId",
          communityId(col("windowStartYear"), col("windowEndYear"), col("label"))
        )
    )
    // Each window's final label table is now copied into `labelled`: release its blocks.
    perWindow.foreach(_._2.release())
    val sizes = labelled.groupBy("windowId", "communityId").agg(count(lit(1)).as("communitySize"))
    val membership = GraphColumns.materialize(
      labelled
        .join(sizes, Seq("windowId", "communityId"))
        .select("windowId", "researcherId", "communityId", "communitySize")
    )

    // Each edge with the communities of its two endpoints.
    val ofA = membership.select(
      col("windowId"),
      col("researcherId").as("researcherA"),
      col("communityId").as("communityOfA")
    )
    val ofB = membership.select(
      col("windowId"),
      col("researcherId").as("researcherB"),
      col("communityId").as("communityOfB")
    )
    val edgeCommunities = coauthor.edges
      .select("windowId", "researcherA", "researcherB", "jointPublicationCount")
      .join(ofA, Seq("windowId", "researcherA"))
      .join(ofB, Seq("windowId", "researcherB"))
    val edgeCommunitiesMat = GraphColumns.materialize(edgeCommunities)
    val internal = edgeCommunitiesMat
      .where(col("communityOfA") === col("communityOfB"))
      .groupBy(col("windowId"), col("communityOfA").as("communityId"))
      .agg(
        count(lit(1)).as("internalEdgeCount"),
        sum("jointPublicationCount").as("internalJointPublicationCount")
      )
    val cross = edgeCommunitiesMat.where(col("communityOfA") =!= col("communityOfB"))
    val crossCounts = cross
      .select(col("windowId"), col("communityOfA").as("communityId"))
      .union(cross.select(col("windowId"), col("communityOfB").as("communityId")))
      .groupBy("windowId", "communityId")
      .agg(count(lit(1)).as("crossCommunityEdgeCount"))

    // The community's component: every member is in one component (labels spread along edges).
    val componentOf = labelled
      .join(
        components.membership.select("windowId", "researcherId", "componentId"),
        Seq("windowId", "researcherId")
      )
      .groupBy("windowId", "communityId")
      .agg(
        min("componentId").as("componentId"),
        countDistinct("componentId").as("components"),
        // min, not first: deterministic whatever the row order (all members share these values;
        // the communityInsideOneComponent invariant checks the label and component).
        min("label").as("label"),
        countDistinct("label").as("labels"),
        min("windowStartYear").as("windowStartYear"),
        min("windowEndYear").as("windowEndYear")
      )
    val communities = GraphColumns.materialize(
      componentOf
        .join(sizes, Seq("windowId", "communityId"))
        .join(internal, Seq("windowId", "communityId"), "left")
        .join(crossCounts, Seq("windowId", "communityId"), "left")
        .select(
          lit(SchemaVersions.Community).as("schemaVersion"),
          col("communityId"),
          col("windowId"),
          col("windowStartYear"),
          col("windowEndYear"),
          col("label").as("labelResearcherId"),
          col("componentId"),
          col("communitySize").as("memberCount"),
          coalesce(col("internalEdgeCount"), lit(0L)).as("internalEdgeCount"),
          coalesce(col("internalJointPublicationCount"), lit(0L))
            .as("internalJointPublicationCount"),
          coalesce(col("crossCommunityEdgeCount"), lit(0L)).as("crossCommunityEdgeCount"),
          GraphColumns
            .provenance(ctx, col("communityId"), SchemaVersions.Community)
            .as("provenance"),
          col("components"),
          col("labels")
        )
    )

    val links = cross
      .select(
        col("windowId"),
        least(col("communityOfA"), col("communityOfB")).as("communityA"),
        greatest(col("communityOfA"), col("communityOfB")).as("communityB"),
        col("jointPublicationCount")
      )
      .groupBy("windowId", "communityA", "communityB")
      .agg(count(lit(1)).as("edgeCount"), sum("jointPublicationCount").as("jointPublicationCount"))
      .join(
        broadcast(GraphColumns.windows(spark, settings.windows.map(WindowSpec.of))),
        Seq("windowId")
      )
      .select(
        (lit(SchemaVersions.CommunityLink).as("schemaVersion") +: col("communityA") +:
          col("communityB") +: GraphColumns.windowCols) ++
          Seq(
            col("edgeCount"),
            col("jointPublicationCount"),
            GraphColumns
              .provenance(
                ctx,
                concat_ws("|", col("communityA"), col("communityB")),
                SchemaVersions.CommunityLink
              )
              .as("provenance")
          )*
      )

    // ---- Counters and invariants (aggregates only) -------------------------------------------
    val stats = communities
      .groupBy("windowId")
      .agg(
        count(lit(1)).as("n"),
        sum(when(col("components") =!= 1L || col("labels") =!= 1L, 1L).otherwise(0L)).as("bad"),
        max("memberCount").as("largest"),
        sum(when(col("memberCount") === 1L, 1L).otherwise(0L)).as("singletons")
      )
      .collect()
      .map(r => r.getString(0) -> (r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)))
      .toMap
    settings.windows.map(WindowSpec.of).foreach { w =>
      val (n, bad, largest, singletons) = stats.getOrElse(w.windowId, (0L, 0L, 0L, 0L))
      ledger.count(s"communities.${w.windowId}", n)
      ledger.count(s"largestCommunitySize.${w.windowId}", largest)
      ledger.count(s"singletonCommunities.${w.windowId}", singletons)
      ledger.zero(
        s"communityInsideOneComponent.${w.windowId}",
        bad,
        "communities spanning more than one component or holding more than one label"
      )
    }
    ledger.count(
      "crossCommunityEdges",
      cross.count()
    )
    CommunitiesOutput(
      membership = membership,
      communities = communities.drop("components", "labels"),
      links = links
    )
