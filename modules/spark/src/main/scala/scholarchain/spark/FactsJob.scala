package scholarchain.spark

import org.apache.spark.sql.{Column, DataFrame, Row, SparkSession}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.model.PathStatus
import scholarchain.core.wire.SchemaVersions

/** Outputs of job 10: researcher-fact-v1, community-fact-v1, path-fact-v1, and work-fact-v1 rows
  * (flattened window columns).
  */
final case class FactsOutput(
    researchers: DataFrame,
    communities: DataFrame,
    paths: DataFrame,
    works: DataFrame
)

/** Job 10: semantic-context facts. Structured records only (IDs, metrics, ranked lists); no prose
  * and no model call. Rendering text from them is Phase 8.
  *
  * Every ranked or sampled list holds at most `representativeWorkCap` entries (the configured cap
  * of representative works, also used for top coauthors, top venues, and top members):
  *   - researcher: top coauthors by jointPublicationCount (desc, then ID), top venues by distinct
  *     works in the window (desc, then venue ID), representative works (most recent first, then
  *     work ID), topics of the window's works (sorted; topics exist only through ACCEPTED work
  *     links), institutions (sorted; only from ACCEPTED profile links);
  *   - community: top members by C_r (desc, then ID), top venues and representative works over the
  *     members' works in the window, topics of those works, cross-community edge count;
  *   - path: the benchmark path's researchers and display names, total joint works, first and last
  *     year, and the hops' representative works (in hop order, distinct);
  *   - work: title, year, venue, distinct canonical authors in author-position order, team size,
  *     topics. One row per window that contains the work's year.
  */
object FactsJob:

  val pathFactSchema: StructType = StructType(
    Seq(
      StructField("schemaVersion", StringType, nullable = false),
      StructField("pathEvidenceId", StringType, nullable = false),
      StructField("windowId", StringType, nullable = false),
      StructField("windowStartYear", IntegerType, nullable = false),
      StructField("windowEndYear", IntegerType, nullable = false),
      StructField("sourceResearcherId", StringType, nullable = false),
      StructField("targetResearcherId", StringType, nullable = false),
      StructField("status", StringType, nullable = false),
      StructField("hopCount", IntegerType, nullable = true),
      StructField("researcherIds", ArrayType(StringType, containsNull = false), nullable = false),
      StructField("displayNames", ArrayType(StringType, containsNull = false), nullable = false),
      StructField("totalJointPublicationCount", LongType, nullable = false),
      StructField("firstCollaborationYear", IntegerType, nullable = true),
      StructField("lastCollaborationYear", IntegerType, nullable = true),
      StructField(
        "representativeWorkIds",
        ArrayType(StringType, containsNull = false),
        nullable = false
      )
    )
  )

  /** Top `n` of a list of (-rank key, ID, payload…) structs: sorted ascending, sliced. */
  private def topN(structs: Column, n: Int): Column = slice(sort_array(structs), 1, n)

  private def sortedDistinct(arrays: Column): Column =
    array_sort(array_distinct(flatten(arrays)))

  def run(
      spark: SparkSession,
      identity: IdentityResult,
      coauthor: CoauthorResult,
      metrics: DataFrame,
      communities: CommunitiesOutput,
      paths: PathsOutput,
      settings: GraphSettings,
      ctx: RunContext,
      ledger: RunLedger
  ): FactsOutput =
    val cap = settings.spark.representativeWorkCap
    val specs = settings.windows.map(WindowSpec.of)
    val windows = broadcast(GraphColumns.windows(spark, specs))
    val emptyStrings = array().cast(ArrayType(StringType, containsNull = false))

    val workInfo = identity.works.select(
      col("workId"),
      col("title"),
      col("venueId"),
      coalesce(col("topicIds"), emptyStrings).as("topicIds")
    )
    // (window, researcher, work) for every team work dated in the window, with venue and topics.
    val researcherWorks = GraphColumns.materialize(
      coauthor.workTeams
        .select(col("workId"), col("year"), explode(col("researcherIds")).as("researcherId"))
        .join(windows, GraphColumns.inWindow(col("year")))
        .join(workInfo.drop("title"), Seq("workId"))
        .select("windowId", "researcherId", "workId", "year", "venueId", "topicIds")
    )

    // ---- Researcher facts ----------------------------------------------------------------------
    val venueCounts = researcherWorks
      .where(col("venueId").isNotNull)
      .groupBy("windowId", "researcherId", "venueId")
      .agg(count(lit(1)).as("n"))
      .groupBy("windowId", "researcherId")
      .agg(topN(collect_list(struct((-col("n")).as("k"), col("venueId"))), cap).as("v"))
      .select(
        col("windowId"),
        col("researcherId"),
        transform(
          col("v"),
          x => struct(x.getField("venueId").as("id"), (-x.getField("k")).as("count"))
        )
          .as("topVenues")
      )
    val workLists = researcherWorks
      .groupBy("windowId", "researcherId")
      .agg(
        topN(collect_list(struct((-col("year")).as("k"), col("workId"))), cap).as("rw"),
        sortedDistinct(collect_list(col("topicIds"))).as("topicIds")
      )
      .select(
        col("windowId"),
        col("researcherId"),
        transform(col("rw"), x => x.getField("workId")).as("representativeWorkIds"),
        col("topicIds")
      )
    val ends = coauthor.edges
      .select(
        col("windowId"),
        col("researcherA").as("researcherId"),
        col("researcherB").as("nbr"),
        col("jointPublicationCount")
      )
      .union(
        coauthor.edges.select(
          col("windowId"),
          col("researcherB").as("researcherId"),
          col("researcherA").as("nbr"),
          col("jointPublicationCount")
        )
      )
    val topCoauthors = ends
      .groupBy("windowId", "researcherId")
      .agg(
        topN(collect_list(struct((-col("jointPublicationCount")).as("k"), col("nbr"))), cap)
          .as("c")
      )
      .select(
        col("windowId"),
        col("researcherId"),
        transform(
          col("c"),
          x =>
            struct(
              x.getField("nbr").as("researcherId"),
              (-x.getField("k")).as("jointPublicationCount")
            )
        ).as("topCoauthors")
      )
    val emptyCoauthors = array().cast(
      ArrayType(
        StructType(
          Seq(
            StructField("researcherId", StringType, nullable = true),
            StructField("jointPublicationCount", LongType, nullable = true)
          )
        ),
        containsNull = false
      )
    )
    val emptyRefCounts = array().cast(
      ArrayType(
        StructType(
          Seq(
            StructField("id", StringType, nullable = true),
            StructField("count", LongType, nullable = true)
          )
        ),
        containsNull = false
      )
    )
    val keys = Seq("windowId", "researcherId")
    val researcherFacts = metrics
      .join(
        identity.researchers
          .select(
            "researcherId",
            "displayName",
            "dblpPersonNames",
            "externalIds",
            "institutionIds"
          ),
        Seq("researcherId")
      )
      .join(topCoauthors, keys, "left")
      .join(venueCounts, keys, "left")
      .join(workLists, keys, "left")
      .select(
        lit(SchemaVersions.ResearcherFact).as("schemaVersion"),
        col("researcherId"),
        col("windowId"),
        col("windowStartYear"),
        col("windowEndYear"),
        col("displayName"),
        col("dblpPersonNames"),
        col("externalIds"),
        col("publicationCount"),
        col("distinctCoauthorCount"),
        col("averageCoauthorsPerPaper"),
        col("maximumCoauthorsOnOnePaper"),
        col("weightedDegree"),
        col("componentId"),
        col("componentSize"),
        col("communityId"),
        col("coreness"),
        col("participationCoefficient"),
        coalesce(col("topCoauthors"), emptyCoauthors).as("topCoauthors"),
        coalesce(col("topVenues"), emptyRefCounts).as("topVenues"),
        coalesce(col("representativeWorkIds"), emptyStrings).as("representativeWorkIds"),
        coalesce(col("topicIds"), emptyStrings).as("topicIds"),
        col("institutionIds"),
        GraphColumns
          .provenance(ctx, col("researcherId"), SchemaVersions.ResearcherFact)
          .as("provenance")
      )

    // ---- Community facts -----------------------------------------------------------------------
    val members = communities.membership
      .select("windowId", "researcherId", "communityId")
      .join(metrics.select("windowId", "researcherId", "distinctCoauthorCount"), keys)
    val topMembers = members
      .groupBy("windowId", "communityId")
      .agg(
        topN(
          collect_list(struct((-col("distinctCoauthorCount")).as("k"), col("researcherId"))),
          cap
        ).as("m")
      )
      .select(
        col("windowId"),
        col("communityId"),
        transform(
          col("m"),
          x =>
            struct(
              x.getField("researcherId").as("researcherId"),
              (-x.getField("k")).as("distinctCoauthorCount")
            )
        ).as("topMembers")
      )
    val communityWorks = researcherWorks
      .join(members.select("windowId", "researcherId", "communityId"), keys)
      .select("windowId", "communityId", "workId", "year", "venueId", "topicIds")
      .distinct()
    val communityVenues = communityWorks
      .where(col("venueId").isNotNull)
      .groupBy("windowId", "communityId", "venueId")
      .agg(count(lit(1)).as("n"))
      .groupBy("windowId", "communityId")
      .agg(topN(collect_list(struct((-col("n")).as("k"), col("venueId"))), cap).as("v"))
      .select(
        col("windowId"),
        col("communityId"),
        transform(
          col("v"),
          x => struct(x.getField("venueId").as("id"), (-x.getField("k")).as("count"))
        )
          .as("topVenues")
      )
    val communityWorkLists = communityWorks
      .groupBy("windowId", "communityId")
      .agg(
        topN(collect_list(struct((-col("year")).as("k"), col("workId"))), cap).as("rw"),
        sortedDistinct(collect_list(col("topicIds"))).as("topicIds")
      )
      .select(
        col("windowId"),
        col("communityId"),
        transform(col("rw"), x => x.getField("workId")).as("representativeWorkIds"),
        col("topicIds")
      )
    val ckeys = Seq("windowId", "communityId")
    val communityFacts = communities.communities
      .select(
        "windowId",
        "windowStartYear",
        "windowEndYear",
        "communityId",
        "memberCount",
        "crossCommunityEdgeCount"
      )
      .join(topMembers, ckeys)
      .join(communityVenues, ckeys, "left")
      .join(communityWorkLists, ckeys, "left")
      .select(
        lit(SchemaVersions.CommunityFact).as("schemaVersion"),
        col("communityId"),
        col("windowId"),
        col("windowStartYear"),
        col("windowEndYear"),
        col("memberCount"),
        col("topMembers"),
        coalesce(col("topVenues"), emptyRefCounts).as("topVenues"),
        coalesce(col("topicIds"), emptyStrings).as("topicIds"),
        coalesce(col("representativeWorkIds"), emptyStrings).as("representativeWorkIds"),
        col("crossCommunityEdgeCount"),
        GraphColumns
          .provenance(ctx, col("communityId"), SchemaVersions.CommunityFact)
          .as("provenance")
      )

    // ---- Path facts (bounded: one per benchmark pair) ------------------------------------------
    val pathIds = paths.evidence.flatMap(_.researcherIds).distinct
    val names: Map[String, String] =
      if pathIds.isEmpty then Map.empty
      else
        identity.researchers
          .where(col("researcherId").isin(pathIds*))
          .select("researcherId", "displayName")
          .collect()
          .map(r => r.getString(0) -> r.getString(1))
          .toMap
    ledger.zero(
      "pathResearchersHaveNodes",
      pathIds.count(id => !names.contains(id)).toLong,
      "path researchers without a Researcher node"
    )
    val pathRows = paths.evidence.map { e =>
      val connected = e.status == PathStatus.CONNECTED
      Row(
        SchemaVersions.PathFact,
        e.pathEvidenceId,
        e.windowId,
        e.window.startYear,
        e.window.endYear,
        e.sourceResearcherId,
        e.targetResearcherId,
        e.status.toString,
        e.hopCount.map(Int.box).orNull,
        e.researcherIds,
        e.researcherIds.map(id => names.getOrElse(id, id)),
        e.hops.map(_.jointPublicationCount).sum,
        (if connected then e.hops.map(_.firstCollaborationYear).minOption else None)
          .map(Int.box)
          .orNull,
        (if connected then e.hops.map(_.lastCollaborationYear).maxOption else None)
          .map(Int.box)
          .orNull,
        e.hops.flatMap(_.representativeWorkIds).distinct
      )
    }
    val pathFacts = spark
      .createDataFrame(spark.sparkContext.parallelize(pathRows, 1), pathFactSchema)
      .withColumn(
        "provenance",
        GraphColumns.provenance(ctx, col("pathEvidenceId"), SchemaVersions.PathFact)
      )

    // ---- Work facts ----------------------------------------------------------------------------
    val authorOrder = identity.authored
      .groupBy("workId")
      .agg(
        array_distinct(
          transform(
            sort_array(collect_list(struct(col("authorPosition"), col("researcherId")))),
            x => x.getField("researcherId")
          )
        ).as("authorResearcherIds")
      )
    val workFacts = coauthor.workTeams
      .select("workId", "year")
      .join(windows, GraphColumns.inWindow(col("year")))
      .join(workInfo, Seq("workId"))
      .join(authorOrder, Seq("workId"))
      .select(
        lit(SchemaVersions.WorkFact).as("schemaVersion"),
        col("workId"),
        col("windowId"),
        col("windowStartYear"),
        col("windowEndYear"),
        col("title"),
        col("year"),
        col("venueId"),
        col("authorResearcherIds"),
        size(col("authorResearcherIds")).as("teamSize"),
        array_sort(array_distinct(col("topicIds"))).as("topicIds"),
        GraphColumns.provenance(ctx, col("workId"), SchemaVersions.WorkFact).as("provenance")
      )

    FactsOutput(researcherFacts, communityFacts, pathFacts, workFacts)
