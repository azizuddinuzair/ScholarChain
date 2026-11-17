package scholarchain.spark

import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions.*

import scholarchain.core.wire.SchemaVersions

/** Outputs of job 2.
  *
  * @param workTeams
  *   one row per team work: `workId`, `year` (nullable), `teamSize` (author positions),
  *   `mentionCount`, `researcherIds` (distinct canonical researchers, sorted), `dblpRecordId`.
  * @param edges
  *   coauthor-edge-v3 rows (flattened window columns), one per window and canonical pair.
  * @param support
  *   coauthor-edge-support-v1 rows, one per window, edge, and joint work.
  */
final case class CoauthorResult(workTeams: DataFrame, edges: DataFrame, support: DataFrame)

/** Job 2: the coauthor graph per window.
  *
  * Input (Phase 6 human ruling, "J07 teams only"): the Hadoop publication teams (`MentionTeam`,
  * J07). Each team's mentions are resolved to canonical researchers (job 1); the team of a work is
  * its set of distinct researchers, and every pair of distinct researchers in it is one
  * coauthorship on that work. Pairs are generated inside each team row (no join), in canonical
  * order (`researcherA < researcherB`, the core `CanonicalPair` rule; Spark's binary string order
  * equals `String.compareTo` for the ASCII stable-ID alphabet). Two mentions on one work that
  * resolve to one researcher form a self-pair, which is counted and dropped.
  *
  * Aggregation per window: a work belongs to a window when its year is in [start, end]; works with
  * no year belong to no window (counted). `jointPublicationCount` is the number of distinct joint
  * works (pairs are unique per work, so it is the row count), first and last year are their min and
  * max, and `representativeWorkIds` holds up to `representativeWorkCap` works, most recent first,
  * then by work ID.
  */
object CoauthorGraphJob:

  def run(
      spark: SparkSession,
      in: GraphInputs,
      identity: IdentityResult,
      settings: GraphSettings,
      ctx: RunContext,
      ledger: RunLedger
  ): CoauthorResult =
    val cfg = settings.spark
    val windowSpecs = settings.windows.map(WindowSpec.of)
    val windows = broadcast(GraphColumns.windows(spark, windowSpecs))

    // ---- Teams and their resolved researchers --------------------------------------------
    val teams = in.teams
    val teamCount = teams.count()
    ledger.count("coauthorInput.J07MentionTeams", teamCount)
    ledger.note("coauthorInput", GraphInputs.HadoopOutputs.Teams)
    ledger.zero(
      "teamWorkIdsDistinct",
      teamCount - teams.select("workId").distinct().count(),
      "publication teams repeating a work ID"
    )
    ledger.zero(
      "teamSizeMatchesMentions",
      teams.where(size(col("mentionIds")) =!= col("teamSize")).count(),
      "teams whose teamSize differs from their number of mentions"
    )
    val teamMentions = teams
      .select(
        col("workId"),
        col("year"),
        col("teamSize"),
        col("provenance.sources").getItem(0).getField("sourceRecordId").as("dblpRecordId"),
        explode(col("mentionIds")).as("mentionId")
      )
      .join(identity.mentionToResearcher, Seq("mentionId"), "left")
    ledger.zero(
      "teamMentionsResolve",
      teamMentions.where(col("researcherId").isNull).count(),
      "team mentions without a resolved researcher (dropped from their team)"
    )
    val resolved = teamMentions.where(col("researcherId").isNotNull)
    val workTeams = GraphColumns.materialize(
      resolved
        .groupBy("workId", "year", "teamSize", "dblpRecordId")
        .agg(
          count(lit(1)).as("mentionCount"),
          sort_array(collect_set("researcherId")).as("researcherIds")
        )
    )
    ledger.count("teamWorks", workTeams.count())
    ledger.count("yearlessWorksExcluded", workTeams.where(col("year").isNull).count())
    ledger.count(
      "worksWithFewerResearchersThanMentions",
      workTeams.where(size(col("researcherIds")) =!= col("mentionCount")).count()
    )

    // Self-pairs: mention pairs on one work that resolve to one researcher, C(k, 2) per researcher.
    val workSelfPairs = resolved
      .groupBy("workId", "year", "researcherId")
      .agg(count(lit(1)).as("k"))
      .groupBy("workId", "year")
      .agg(sum((col("k") * (col("k") - 1)).divide(2).cast("long")).as("selfPairs"))
    ledger.count(
      "selfPairsDropped.allWorks",
      workSelfPairs.agg(coalesce(sum("selfPairs"), lit(0L))).first().getLong(0)
    )

    // ---- Pairs, per window -----------------------------------------------------------------
    val pairs = workTeams
      .where(size(col("researcherIds")) >= 2)
      .select(
        col("workId"),
        col("year"),
        col("dblpRecordId"),
        col("researcherIds"),
        explode(col("researcherIds")).as("researcherA")
      )
      .select(
        col("workId"),
        col("year"),
        col("dblpRecordId"),
        col("researcherA"),
        explode(filter(col("researcherIds"), x => x > col("researcherA"))).as("researcherB")
      )
    val edgeId = GraphColumns.coauthorEdgeId(settings.policyVersion)
    val pairsInWindows = GraphColumns.materialize(
      pairs
        .join(windows, GraphColumns.inWindow(col("year")))
        .withColumn(
          "edgeId",
          edgeId(
            col("researcherA"),
            col("researcherB"),
            col("windowStartYear"),
            col("windowEndYear")
          )
        )
        .repartition(cfg.partitions, col("windowId"), col("researcherA"), col("researcherB"))
    )

    val support = pairsInWindows.select(
      (lit(SchemaVersions.CoauthorEdgeSupport).as("schemaVersion") +: col("edgeId") +:
        col("researcherA") +: col("researcherB") +: GraphColumns.windowCols) ++
        Seq(
          col("workId"),
          col("year"),
          GraphColumns
            .provenance(ctx, col("dblpRecordId"), SchemaVersions.CoauthorEdgeSupport)
            .as("provenance")
        )*
    )

    val recent = sort_array(collect_list(struct((-col("year")).as("negYear"), col("workId"))))
    val edgeRows = pairsInWindows
      .groupBy(
        col("windowId"),
        col("windowStartYear"),
        col("windowEndYear"),
        col("researcherA"),
        col("researcherB"),
        col("edgeId")
      )
      .agg(
        count(lit(1)).as("jointPublicationCount"),
        min("year").as("firstCollaborationYear"),
        max("year").as("lastCollaborationYear"),
        recent.as("recent")
      )
      .select(
        (lit(SchemaVersions.CoauthorEdge).as("schemaVersion") +: col("edgeId") +:
          col("researcherA") +: col("researcherB") +: GraphColumns.windowCols) ++
          Seq(
            col("jointPublicationCount"),
            col("firstCollaborationYear"),
            col("lastCollaborationYear"),
            transform(slice(col("recent"), 1, cfg.representativeWorkCap), x => x.getField("workId"))
              .as("representativeWorkIds"),
            col("jointPublicationCount").as("supportRowCount"),
            GraphColumns
              .provenance(ctx, col("edgeId"), SchemaVersions.CoauthorEdge)
              .as("provenance")
          )*
      )
    val edges = GraphColumns.materialize(edgeRows)

    // ---- Per-window counters and invariants (aggregates only) ------------------------------
    val edgeStats = edges
      .groupBy("windowId")
      .agg(count(lit(1)).as("edges"), sum("jointPublicationCount").as("jpc"))
      .collect()
      .map(r => r.getString(0) -> (r.getLong(1), r.getLong(2)))
      .toMap
    val supportStats = pairsInWindows
      .groupBy("windowId")
      .agg(count(lit(1)).as("rows"), countDistinct("edgeId", "workId").as("distinctRows"))
      .collect()
      .map(r => r.getString(0) -> (r.getLong(1), r.getLong(2)))
      .toMap
    val selfStats = workSelfPairs
      .join(windows, GraphColumns.inWindow(col("year")))
      .groupBy("windowId")
      .agg(sum("selfPairs").as("s"))
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap
    val workStats = workTeams
      .join(windows, GraphColumns.inWindow(col("year")))
      .groupBy("windowId")
      .count()
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap
    windowSpecs.foreach { w =>
      val (e, jpc) = edgeStats.getOrElse(w.windowId, (0L, 0L))
      val (rows, distinctRows) = supportStats.getOrElse(w.windowId, (0L, 0L))
      ledger.count(s"coauthorEdges.${w.windowId}", e)
      ledger.count(s"coauthorSupportRows.${w.windowId}", rows)
      ledger.count(s"selfPairsDropped.${w.windowId}", selfStats.getOrElse(w.windowId, 0L))
      ledger.count(s"works.${w.windowId}", workStats.getOrElse(w.windowId, 0L))
      ledger.zero(
        s"supportRowsMatchJointPublications.${w.windowId}",
        math.abs(rows - jpc) + (rows - distinctRows),
        "difference between support rows and the sum of jointPublicationCount, plus repeated " +
          "(edge, work) support rows"
      )
    }

    CoauthorResult(workTeams = workTeams, edges = edges, support = support)
