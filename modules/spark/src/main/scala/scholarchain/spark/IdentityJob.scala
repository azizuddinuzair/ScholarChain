package scholarchain.spark

import org.apache.spark.sql.{Column, DataFrame, SparkSession}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.model.*
import scholarchain.core.wire.SchemaVersions

/** Outputs of job 1 (identity and authorship). Column names equal core record field names. */
final case class IdentityResult(
    researchers: DataFrame,
    resolutions: DataFrame,
    works: DataFrame,
    authored: DataFrame,
    venues: DataFrame,
    topics: DataFrame,
    institutions: DataFrame
):
  /** (`mentionId`, `researcherId`) for every resolved DBLP mention. */
  def mentionToResearcher: DataFrame = resolutions.select("mentionId", "researcherId")

/** Job 1: identity and authorship.
  *
  * Identity model (Phase 6 step 1): the base identity is the DBLP person name, the DBLP author
  * string including its homonym number (`AuthorPaperRecord.rawName` of a DBLP mention). The merge
  * graph has one vertex per DBLP person name and one edge per ACCEPTED researcher decision that
  * links two DBLP mentions with different names. Its connected components ("ACCEPTED-link
  * clusters") are computed in Spark ([[ConnectedComponents]]). Merge guards, in this order:
  *   1. a cluster of one name is UNMERGED;
  *   2. a cluster larger than `maxMergeClusterSize` is REJECTED_OVERSIZE (its names stay separate);
  *   3. a cluster in which a CONFLICT decision links two DBLP mentions with different member names
  *      is REJECTED_CONFLICT (its names stay separate);
  *   4. a cluster whose member names carry two or more different validated ORCIDs is
  *      REJECTED_ID_CONFLICT (its names stay separate; Phase 6 repair 01, ruling H2). The ORCIDs
  *      counted are exactly the ones a researcher would carry: the DBLP mentions' own ORCIDs and
  *      the ORCIDs of ACCEPTED-linked profiles and non-DBLP mentions;
  *   5. a cluster holding two or more DBLP names with DIFFERENT homonym numbers (for example
  *      `Bin Li 0006` and `Bin Li 0017`, whatever the spelling of the base name) is
  *      REJECTED_HOMONYM (its names stay separate; ruling H1). Names that all share one number,
  *      plus any names without a number, still merge;
  *   6. otherwise the cluster is MERGED into one researcher. A REJECTED decision inside a merged
  *      researcher does not block the merge; it is counted (`internalRejectedPairCount`).
  *
  * UNRESOLVED, REJECTED, and CONFLICT decisions never merge. A decision whose match path is
  * LLM_ADJUDICATED counts as UNRESOLVED whatever its outcome (Phase 5 ruling). ACCEPTED links from
  * a DBLP mention to a source author profile or to a non-DBLP mention attach that record's
  * validated ORCID or OpenAlex ID (and the profile's institution IDs) and merge nothing. Unresolved
  * mentions keep their own base identity: nothing is force-merged.
  */
object IdentityJob:
  private val Mention = MatchRefKind.MENTION.toString
  private val Profile = MatchRefKind.SOURCE_AUTHOR_PROFILE.toString
  private val Accepted = MatchOutcome.ACCEPTED.toString
  private val Rejected = MatchOutcome.REJECTED.toString
  private val Unresolved = MatchOutcome.UNRESOLVED.toString
  private val Conflict = MatchOutcome.CONFLICT.toString
  private val Llm = MatchPath.LLM_ADJUDICATED.toString
  private val OrcidType = ExternalIdTypes.Orcid
  private val OpenAlexType = ExternalIdTypes.OpenAlex

  /** A trailing DBLP homonym number (as in `DblpPersonName`): whitespace and four digits. */
  private val HomonymRegex = "\\s\\d{4}$"

  /** Effective outcome: an LLM-adjudicated decision counts as UNRESOLVED (Phase 5 ruling). */
  def effectiveOutcome(decision: Column, matchPath: Column): Column =
    when(matchPath === lit(Llm), lit(Unresolved)).otherwise(decision)

  private def materialize(df: DataFrame): DataFrame = GraphColumns.materialize(df)

  /** The merge status of a cluster row (`clusterSize`, `conflictCount`, `orcidCount`,
    * `homonymNumberCount`). Guard order (Phase 6 repair 01): UNMERGED (one name),
    * REJECTED_OVERSIZE, REJECTED_CONFLICT, REJECTED_ID_CONFLICT, REJECTED_HOMONYM, otherwise
    * MERGED. The first guard that applies decides; a cluster hitting several guards is counted
    * under the first only.
    */
  def mergeGuard(maxMergeClusterSize: Int): Column =
    when(col("clusterSize") === 1, lit(MergeStatus.UNMERGED.toString))
      .when(col("clusterSize") > maxMergeClusterSize, lit(MergeStatus.REJECTED_OVERSIZE.toString))
      .when(col("conflictCount") > 0, lit(MergeStatus.REJECTED_CONFLICT.toString))
      .when(col("orcidCount") >= 2, lit(MergeStatus.REJECTED_ID_CONFLICT.toString))
      .when(col("homonymNumberCount") >= 2, lit(MergeStatus.REJECTED_HOMONYM.toString))
      .otherwise(lit(MergeStatus.MERGED.toString))

  /** Number of example pairs or clusters recorded as report notes per homonym class (a report
    * format, like the 3a homonym link examples; not a graph parameter).
    */
  private val HomonymExamples = 5

  /** The homonym number of a DBLP person name (`"0001"` in `"Wei Wang 0001"`), or "" without one.
    */
  def homonymNumber(name: Column): Column = regexp_extract(name, "\\s(\\d{4})$", 1)

  /** Splits ACCEPTED links between two homonym-numbered DBLP names, and MERGED clusters, by the
    * homonym number (Phase 6 human instruction for the step 4 report):
    *   - (a) SAME number, different spelling (for example `Chee Wei Tan 0001` / `Chee-Wei Tan
    *     0001`): likely one person;
    *   - (b) DIFFERENT numbers (for example `... 0001` / `... 0002`): DBLP says different persons.
    *
    * Counters: links (decisions) and distinct name pairs of each class; MERGED clusters holding two
    * names with one number (a) and clusters holding two different numbers (b) (a cluster can be
    * both). Notes: up to [[HomonymExamples]] examples of each, smallest names first.
    *
    * @param links
    *   `nameS`, `nameT`: ACCEPTED decisions between two different homonym-numbered names.
    * @param mergedNames
    *   `researcherKey`, `name`: the names of MERGED clusters.
    */
  def homonymSplit(links: DataFrame, mergedNames: DataFrame, ledger: RunLedger): Unit =
    val classified = materialize(
      links
        .select(
          least(col("nameS"), col("nameT")).as("a"),
          greatest(col("nameS"), col("nameT")).as("b")
        )
        .withColumn("same", homonymNumber(col("a")) === homonymNumber(col("b")))
    )
    for (same, tag) <- Seq(true -> "SameNumber", false -> "DifferentNumbers") do
      val part = classified.where(col("same") === lit(same))
      ledger.count(s"acceptedHomonymLinks$tag", part.count())
      val pairs = part.select("a", "b").distinct()
      ledger.count(s"acceptedHomonymNamePairs$tag", pairs.count())
      pairs
        .orderBy("a", "b")
        .limit(HomonymExamples)
        .collect()
        .zipWithIndex
        .foreach((r, i) =>
          ledger
            .note(s"homonymLink${tag}Example${i + 1}", s"${r.getString(0)} <-> ${r.getString(1)}")
        )
    val numbered = mergedNames
      .withColumn("number", homonymNumber(col("name")))
      .where(col("number") =!= lit(""))
    val perCluster = materialize(
      numbered
        .groupBy("researcherKey", "number")
        .agg(count(lit(1)).as("n"))
        .groupBy("researcherKey")
        .agg(max("n").as("maxPerNumber"), count(lit(1)).as("numbers"))
        .join(
          mergedNames.groupBy("researcherKey").agg(sort_array(collect_list("name")).as("names")),
          "researcherKey"
        )
    )
    for (cond, tag) <- Seq(
        (col("maxPerNumber") >= 2L) -> "SameNumber",
        (col("numbers") >= 2L) -> "DifferentNumbers"
      )
    do
      val part = perCluster.where(cond)
      ledger.count(s"mergedClustersWithHomonym$tag", part.count())
      part
        .orderBy("researcherKey")
        .limit(HomonymExamples)
        .collect()
        .zipWithIndex
        .foreach((r, i) =>
          ledger.note(
            s"mergedCluster${tag}Example${i + 1}",
            r.getSeq[String](r.fieldIndex("names")).mkString(" | ")
          )
        )

  def run(
      spark: SparkSession,
      in: GraphInputs,
      settings: GraphSettings,
      ctx: RunContext,
      ledger: RunLedger
  ): IdentityResult =
    val cfg = settings.spark

    // ---- DBLP mentions and their base identities --------------------------------------------
    val dblp = lit(SourceType.DBLP.toString)
    val apSource = col("provenance.sources").getItem(0).getField("dataset")
    ledger.zero(
      "authorPapersAreDblp",
      in.authorPapers.where(!(apSource <=> dblp)).count(),
      "author-paper rows from a source other than DBLP (excluded)"
    )
    val blankName = col("rawName").isNull || trim(col("rawName")) === lit("")
    val dblpAp = in.authorPapers.where(apSource <=> dblp)
    ledger.zero(
      "dblpMentionsHaveName",
      dblpAp.where(blankName).count(),
      "DBLP mentions with a blank DBLP person name (excluded)"
    )
    val mentions = materialize(
      dblpAp
        .where(!blankName)
        .select(
          col("mentionId"),
          col("workId"),
          col("authorPosition"),
          col("rawName").as("name"),
          GraphColumns.validOrcid(col("orcid")).as("mentionOrcid"),
          col("provenance.sources").getItem(0).getField("sourceRecordId").as("dblpRecordId")
        )
    )
    val mentionCount = mentions.count()
    ledger.count("dblpMentions", mentionCount)
    ledger.zero(
      "dblpMentionIdsDistinct",
      mentionCount - mentions.select("mentionId").distinct().count(),
      "duplicate DBLP mention IDs"
    )

    // ---- Researcher decisions, with the effective outcome ------------------------------------
    val dec = materialize(
      in.researcherDecisions.select(
        concat_ws("|", col("sourceKind"), col("sourceId"), col("targetKind"), col("targetId"))
          .as("decisionKey"),
        col("sourceKind"),
        col("sourceId"),
        col("targetKind"),
        col("targetId"),
        col("matchPath"),
        col("confidence"),
        effectiveOutcome(col("decision"), col("matchPath")).as("outcome")
      )
    )
    val decisionCount = dec.count()
    ledger.count("researcherDecisions", decisionCount)
    ledger.count(
      "researcherDecisionsLlmAdjudicatedTreatedUnresolved",
      dec.where(col("matchPath") === lit(Llm)).count()
    )
    Seq(Accepted, Rejected, Unresolved, Conflict).foreach { o =>
      ledger.count(s"researcherDecisions.$o", dec.where(col("outcome") === lit(o)).count())
    }
    ledger.zero(
      "researcherDecisionKeysDistinct",
      decisionCount - dec.select("decisionKey").distinct().count(),
      "researcher decisions repeating an endpoint pair (counted once)"
    )

    val endpoints = dec
      .select(
        col("decisionKey"),
        col("outcome"),
        col("matchPath"),
        col("confidence"),
        col("sourceKind").as("kind"),
        col("sourceId").as("id"),
        lit("S").as("side")
      )
      .union(
        dec.select(
          col("decisionKey"),
          col("outcome"),
          col("matchPath"),
          col("confidence"),
          col("targetKind").as("kind"),
          col("targetId").as("id"),
          lit("T").as("side")
        )
      )
    // Decision endpoints that are DBLP mentions.
    val dm = materialize(
      endpoints
        .where(col("kind") === lit(Mention))
        .join(mentions.select(col("mentionId").as("id"), col("name")), "id")
    )
    val pairS = dm
      .where(col("side") === lit("S"))
      .select(
        col("decisionKey"),
        col("outcome"),
        col("confidence"),
        col("id").as("mentionS"),
        col("name").as("nameS")
      )
    val pairT = dm
      .where(col("side") === lit("T"))
      .select(col("decisionKey"), col("id").as("mentionT"), col("name").as("nameT"))
    // Decisions whose two endpoints are both DBLP mentions.
    val dblpPairs = materialize(pairS.join(pairT, "decisionKey"))

    // ---- ACCEPTED links from a DBLP mention to a profile or a non-DBLP mention -----------------
    // Computed per mention, before the merge guards: the ORCIDs they attach feed guard 4 (H2).
    val acceptedDblpSide = dm
      .where(col("outcome") === lit(Accepted))
      .select(col("decisionKey"), col("id").as("mentionId"), col("side"))
    val acceptedOther = endpoints
      .where(col("outcome") === lit(Accepted))
      .select(
        col("decisionKey"),
        col("kind").as("otherKind"),
        col("id").as("otherId"),
        col("side").as("otherSide")
      )
    val mentionLinks = acceptedDblpSide
      .join(acceptedOther, "decisionKey")
      .where(col("side") =!= col("otherSide"))
    val profileLinksByMention = materialize(
      mentionLinks
        .where(col("otherKind") === lit(Profile))
        .join(in.profiles, col("otherId") === col("profileId"))
    )
    val externalMentions = in.sourceWorks
      .select(col("source"), explode(col("authors")).as("a"))
      .select(
        col("a.mentionId").as("extMentionId"),
        col("source").as("extSource"),
        col("a.orcid").as("extOrcid"),
        col("a.sourceAuthorId").as("extSourceAuthorId")
      )
    val externalLinksByMention = materialize(
      mentionLinks
        .where(col("otherKind") === lit(Mention))
        .join(mentions.select(col("mentionId").as("otherId")), Seq("otherId"), "left_anti")
        .join(externalMentions, col("otherId") === col("extMentionId"))
    )
    // Validated ORCIDs per DBLP person name, from the same three sources as `externalIds` below.
    val mentionNames = mentions.select("mentionId", "name")
    val nameOrcids = materialize(
      mentions
        .select(col("name"), col("mentionOrcid").as("orcid"))
        .union(
          profileLinksByMention
            .select(col("mentionId"), GraphColumns.validOrcid(col("orcid")).as("orcid"))
            .join(mentionNames, "mentionId")
            .select("name", "orcid")
        )
        .union(
          externalLinksByMention
            .select(col("mentionId"), GraphColumns.validOrcid(col("extOrcid")).as("orcid"))
            .join(mentionNames, "mentionId")
            .select("name", "orcid")
        )
        .where(col("orcid").isNotNull)
        .distinct()
    )

    // ---- Merge graph over DBLP person names --------------------------------------------------
    val mergeLinks = dblpPairs.where(
      col("outcome") === lit(Accepted) && col("nameS") =!= col("nameT")
    )
    val mergeEdges = materialize(
      mergeLinks
        .select(
          least(col("nameS"), col("nameT")).as("src"),
          greatest(col("nameS"), col("nameT")).as("dst"),
          col("confidence")
        )
        .groupBy("src", "dst")
        .agg(min("confidence").as("confidence"))
    )
    ledger.count("acceptedLinksBetweenDistinctNames", mergeLinks.count())
    ledger.count("mergeGraphEdges", mergeEdges.count())
    val homonym = mergeLinks.where(
      col("nameS").rlike(HomonymRegex) && col("nameT").rlike(HomonymRegex)
    )
    ledger.count("acceptedLinksBetweenTwoHomonymNames", homonym.count())

    val nameVertices = mentions.select(col("name").as("id")).distinct()
    val cc = ConnectedComponents.run(
      nameVertices,
      mergeEdges.select("src", "dst"),
      cfg.iterations.connectedComponents,
      cfg.checkpointInterval
    )
    ledger.count("mergeClusterIterations", cc.iterations.toLong)
    ledger.invariant(
      "mergeClustersConverged",
      cc.converged,
      s"merge-graph components ${if cc.converged then "converged" else "did NOT converge"} " +
        s"after ${cc.iterations} rounds (cap ${cfg.iterations.connectedComponents})"
    )
    val labels = materialize(cc.labels.select(col("id").as("name"), col("label")))
    cc.release()
    val sizes = labels.groupBy("label").agg(count(lit(1)).as("clusterSize"))
    val labelS = labels.select(col("name").as("nameS"), col("label").as("labelS"))
    val labelT = labels.select(col("name").as("nameT"), col("label").as("labelT"))
    val conflicts = dblpPairs
      .where(col("outcome") === lit(Conflict) && col("nameS") =!= col("nameT"))
      .join(labelS, "nameS")
      .join(labelT, "nameT")
      .where(col("labelS") === col("labelT"))
      .groupBy(col("labelS").as("label"))
      .agg(count(lit(1)).as("conflictCount"))
    val clusterConfidence = mergeEdges
      .join(labels, col("src") === col("name"))
      .groupBy("label")
      .agg(min("confidence").as("clusterConfidence"))
    // Guard 4 (H2): distinct validated ORCIDs over the cluster's names.
    val orcidCounts = nameOrcids
      .join(labels, "name")
      .groupBy("label")
      .agg(countDistinct("orcid").as("orcidCount"))
    // Guard 5 (H1): distinct DBLP homonym numbers over the cluster's names.
    val homonymCounts = labels
      .withColumn("number", homonymNumber(col("name")))
      .where(col("number") =!= lit(""))
      .groupBy("label")
      .agg(countDistinct("number").as("homonymNumberCount"))
    val cap = cfg.maxMergeClusterSize
    val clusters = materialize(
      sizes
        .join(conflicts, Seq("label"), "left")
        .join(clusterConfidence, Seq("label"), "left")
        .join(orcidCounts, Seq("label"), "left")
        .join(homonymCounts, Seq("label"), "left")
        .select(
          col("label"),
          col("clusterSize"),
          coalesce(col("conflictCount"), lit(0L)).as("conflictCount"),
          coalesce(col("orcidCount"), lit(0L)).as("orcidCount"),
          coalesce(col("homonymNumberCount"), lit(0L)).as("homonymNumberCount"),
          col("clusterConfidence")
        )
        .withColumn("mergeStatus", mergeGuard(cap))
    )
    mergeCounters(clusters, ledger)

    // Name -> researcher key: a MERGED cluster is one researcher keyed by its smallest name; every
    // other name is its own researcher.
    val names = materialize(
      labels
        .join(clusters, "label")
        .select(
          col("name"),
          col("label").as("clusterLabel"),
          col("mergeStatus"),
          col("clusterSize"),
          col("clusterConfidence"),
          when(col("mergeStatus") === lit(MergeStatus.MERGED.toString), col("label"))
            .otherwise(col("name"))
            .as("researcherKey")
        )
    )
    ledger.count(
      "namesInOversizeClusters",
      names.where(col("mergeStatus") === lit(MergeStatus.REJECTED_OVERSIZE.toString)).count()
    )
    val mentionsK = materialize(mentions.join(names.select("name", "researcherKey"), "name"))
    ledger.count(
      "mentionsInOversizeClusters",
      mentions
        .join(
          names.where(col("mergeStatus") === lit(MergeStatus.REJECTED_OVERSIZE.toString)),
          "name"
        )
        .count()
    )
    ledger.count(
      "mergedClustersWithTwoHomonymNames",
      names
        .where(
          col("mergeStatus") === lit(MergeStatus.MERGED.toString) && col("name").rlike(HomonymRegex)
        )
        .groupBy("researcherKey")
        .count()
        .where(col("count") >= 2)
        .count()
    )
    homonym
      .select(
        least(col("nameS"), col("nameT")).as("a"),
        greatest(col("nameS"), col("nameT")).as("b")
      )
      .distinct()
      .orderBy("a", "b")
      .limit(5)
      .collect()
      .zipWithIndex
      .foreach((r, i) =>
        ledger.note(s"homonymLinkExample${i + 1}", s"${r.getString(0)} <-> ${r.getString(1)}")
      )
    homonymSplit(
      homonym.select("nameS", "nameT"),
      names
        .where(col("mergeStatus") === lit(MergeStatus.MERGED.toString))
        .select("researcherKey", "name"),
      ledger
    )
    ledger.zero(
      "mergedClustersHaveOneHomonymNumber",
      ledger.counter("mergedClustersWithHomonymDifferentNumbers"),
      "MERGED clusters holding DBLP names with different homonym numbers (ruling H1)"
    )
    guardCounters(names, mentions, nameOrcids, ledger)

    // ---- External IDs and institutions from ACCEPTED links -----------------------------------
    val mentionKeys = mentionsK.select("mentionId", "researcherKey")
    val profileLinks = materialize(profileLinksByMention.join(mentionKeys, "mentionId"))
    ledger.count("acceptedProfileLinks", profileLinks.count())
    val externalLinks = materialize(externalLinksByMention.join(mentionKeys, "mentionId"))
    ledger.count("acceptedExternalMentionLinks", externalLinks.count())
    ledger.count(
      "acceptedDecisionsWithoutDblpMention",
      dec
        .where(col("outcome") === lit(Accepted))
        .join(dm.select("decisionKey").distinct(), Seq("decisionKey"), "left_anti")
        .count()
    )

    def ext(df: DataFrame, idType: String, value: Column): DataFrame =
      df.select(col("researcherKey"), lit(idType).as("idType"), value.as("value"))
        .where(col("value").isNotNull)
    val externalIds = materialize(
      ext(mentionsK, OrcidType, col("mentionOrcid"))
        .union(ext(profileLinks, OrcidType, GraphColumns.validOrcid(col("orcid"))))
        .union(
          ext(profileLinks, OpenAlexType, GraphColumns.validOpenAlexAuthor(col("openAlexAuthorId")))
        )
        .union(ext(externalLinks, OrcidType, GraphColumns.validOrcid(col("extOrcid"))))
        .union(
          ext(
            externalLinks.where(col("extSource") === lit(SourceType.OPENALEX.toString)),
            OpenAlexType,
            GraphColumns.validOpenAlexAuthor(col("extSourceAuthorId"))
          )
        )
        .distinct()
    )
    val withForm = externalIds.withColumn(
      "form",
      when(col("idType") === lit(OrcidType), concat(lit("orcid:"), col("value")))
        .otherwise(concat(lit("openalex:"), col("value")))
    )
    val sharedForms = withForm
      .groupBy("form")
      .agg(countDistinct("researcherKey").as("holders"))
      .where(col("holders") > 1)
      .select("form")
    ledger.count("sharedExternalIds", sharedForms.count())
    val extAgg = externalIds
      .groupBy("researcherKey")
      .agg(sort_array(collect_set(struct(col("idType"), col("value")))).as("externalIds"))
    val sharedAgg = withForm
      .join(sharedForms, "form")
      .groupBy("researcherKey")
      .agg(collect_set("form").as("sharedForms"))

    val referencedInstitutions = profileLinks
      .select(col("researcherKey"), explode(col("affiliations")).as("aff"))
      .select(col("researcherKey"), col("aff.institutionId").as("institutionId"))
      .where(col("institutionId").isNotNull && GraphColumns.isEntityId(col("institutionId")))
      .distinct()
    val knownInstitutions = in.institutions.select("institutionId").distinct()
    val researcherInstitutions = materialize(
      referencedInstitutions.join(knownInstitutions, "institutionId")
    )
    ledger.count(
      "institutionReferencesWithoutRecord",
      referencedInstitutions.join(knownInstitutions, Seq("institutionId"), "left_anti").count()
    )
    val instAgg = researcherInstitutions
      .groupBy("researcherKey")
      .agg(sort_array(collect_set("institutionId")).as("institutionIds"))

    // ---- Decision counts ----------------------------------------------------------------------
    def outcomeCounts(df: DataFrame, key: String): DataFrame =
      df.groupBy(key)
        .agg(
          sum(when(col("outcome") === lit(Accepted), 1L).otherwise(0L)).as("acceptedDecisionCount"),
          sum(when(col("outcome") === lit(Unresolved), 1L).otherwise(0L))
            .as("unresolvedDecisionCount"),
          sum(when(col("outcome") === lit(Conflict), 1L).otherwise(0L)).as("conflictDecisionCount"),
          sum(when(col("outcome") === lit(Rejected), 1L).otherwise(0L)).as("rejectedDecisionCount")
        )
    val countCols = Seq(
      "acceptedDecisionCount",
      "unresolvedDecisionCount",
      "conflictDecisionCount",
      "rejectedDecisionCount"
    )
    def zeroFill(df: DataFrame): DataFrame =
      countCols.foldLeft(df)((d, c) => d.withColumn(c, coalesce(col(c), lit(0L))))
    def statusOf(prefix: String): Column =
      when(col("conflictDecisionCount") > 0, lit(Conflict))
        .when(col("unresolvedDecisionCount") > 0, lit(Unresolved))
        .otherwise(lit(Accepted))
        .as(prefix)

    val researcherDecisionCounts = outcomeCounts(
      dm.join(mentionsK.select(col("mentionId").as("id"), col("researcherKey")), "id")
        .select("researcherKey", "decisionKey", "outcome")
        .distinct(),
      "researcherKey"
    )
    val keyS = mentionsK.select(col("mentionId").as("mentionS"), col("researcherKey").as("keyS"))
    val keyT = mentionsK.select(col("mentionId").as("mentionT"), col("researcherKey").as("keyT"))
    val internalRejected = dblpPairs
      .where(col("outcome") === lit(Rejected))
      .join(keyS, "mentionS")
      .join(keyT, "mentionT")
      .where(col("keyS") === col("keyT"))
      .groupBy(col("keyS").as("researcherKey"))
      .agg(count(lit(1)).as("internalRejectedPairCount"))

    // ---- Researchers ----------------------------------------------------------------------------
    val byName = mentionsK.groupBy("researcherKey", "name").agg(count(lit(1)).as("n"))
    val displayNames = byName
      .withColumn(
        "rank",
        row_number().over(Window.partitionBy("researcherKey").orderBy(col("n").desc, col("name")))
      )
      .where(col("rank") === 1)
      .select(col("researcherKey"), col("name").as("displayName"))
    val base = names
      .groupBy("researcherKey")
      .agg(
        sort_array(collect_set("name")).as("dblpPersonNames"),
        min("mergeStatus").as("mergeStatus"),
        max("clusterSize").cast(IntegerType).as("mergeClusterSize"),
        min("clusterConfidence").as("clusterConfidence")
      )
    val mentionAgg =
      mentionsK.groupBy("researcherKey").agg(sort_array(collect_list("mentionId")).as("mentionIds"))
    val emptyExt = array().cast(ArrayType(Schemas.externalId))
    val emptyStrings = array().cast(ArrayType(StringType))
    val assembled = zeroFill(
      base
        .join(mentionAgg, "researcherKey")
        .join(displayNames, "researcherKey")
        .join(extAgg, Seq("researcherKey"), "left")
        .join(sharedAgg, Seq("researcherKey"), "left")
        .join(instAgg, Seq("researcherKey"), "left")
        .join(researcherDecisionCounts, Seq("researcherKey"), "left")
        .join(internalRejected, Seq("researcherKey"), "left")
    )
      .withColumn("externalIds", coalesce(col("externalIds"), emptyExt))
      .withColumn("sharedForms", coalesce(col("sharedForms"), emptyStrings))
      .withColumn("institutionIds", coalesce(col("institutionIds"), emptyStrings))
      .withColumn("internalRejectedPairCount", coalesce(col("internalRejectedPairCount"), lit(0L)))
      .withColumn(
        "orcids",
        transform(
          filter(col("externalIds"), x => x.getField("idType") === lit(OrcidType)),
          x => x.getField("value")
        )
      )
      .withColumn(
        "openAlexIds",
        transform(
          filter(col("externalIds"), x => x.getField("idType") === lit(OpenAlexType)),
          x => x.getField("value")
        )
      )
      .withColumn(
        "researcherId",
        GraphColumns.canonicalResearcherId(settings.identityVersion)(
          col("dblpPersonNames"),
          col("orcids"),
          col("openAlexIds"),
          col("sharedForms")
        )
      )
    val merged = col("mergeStatus") === lit(MergeStatus.MERGED.toString)
    val researcherKeyed = materialize(
      assembled.select(
        col("researcherKey"),
        lit(SchemaVersions.CanonicalResearcher).as("schemaVersion"),
        col("researcherId"),
        col("displayName"),
        when(size(col("orcids")) === 1, col("orcids").getItem(0)).as("orcid"),
        when(size(col("openAlexIds")) === 1, col("openAlexIds").getItem(0)).as("openAlexAuthorId"),
        lit(null).cast(StringType).as("dblpPersonKey"),
        col("mentionIds"),
        col("institutionIds"),
        when(merged, col("clusterConfidence")).otherwise(lit(1.0)).as("identityConfidence"),
        statusOf("identityStatus"),
        col("dblpPersonNames"),
        col("externalIds"),
        col("mergeStatus"),
        col("mergeClusterSize"),
        col("internalRejectedPairCount"),
        col("acceptedDecisionCount"),
        col("unresolvedDecisionCount"),
        col("conflictDecisionCount"),
        col("rejectedDecisionCount"),
        GraphColumns
          .provenance(ctx, col("researcherId"), SchemaVersions.CanonicalResearcher)
          .as("provenance")
      )
    )
    val researcherCount = researcherKeyed.count()
    ledger.count("researchers", researcherCount)
    ledger.zero(
      "researcherIdsDistinct",
      researcherCount - researcherKeyed.select("researcherId").distinct().count(),
      "researcher IDs shared by two researchers"
    )
    ledger.count(
      "researchersWithInstitution",
      researcherKeyed.where(size(col("institutionIds")) > 0).count()
    )
    ledger.count(
      "researchersWithExternalId",
      researcherKeyed.where(size(col("externalIds")) > 0).count()
    )
    ledger.count(
      "mergedResearchersWithInternalRejectedPair",
      researcherKeyed.where(merged && col("internalRejectedPairCount") > 0).count()
    )
    ledger.zero(
      "mergedResearchersHaveAtMostOneOrcid",
      researcherKeyed
        .where(
          merged && size(
            filter(col("externalIds"), x => x.getField("idType") === lit(OrcidType))
          ) >= 2
        )
        .count(),
      "MERGED researchers carrying two or more different validated ORCIDs (ruling H2)"
    )

    // ---- RESOLVES_TO ----------------------------------------------------------------------------
    val acceptedPathsOrder = MatchPath.values.filterNot(_ == MatchPath.LLM_ADJUDICATED).toSeq
    val mentionDecisionCounts = dm
      .select(col("id").as("mentionId"), col("decisionKey"), col("outcome"), col("matchPath"))
      .distinct()
      .groupBy("mentionId")
      .agg(
        sum(when(col("outcome") === lit(Accepted), 1L).otherwise(0L)).as("acceptedDecisionCount"),
        sum(when(col("outcome") === lit(Unresolved), 1L).otherwise(0L))
          .as("unresolvedDecisionCount"),
        sum(when(col("outcome") === lit(Conflict), 1L).otherwise(0L)).as("conflictDecisionCount"),
        sum(when(col("outcome") === lit(Rejected), 1L).otherwise(0L)).as("rejectedDecisionCount"),
        collect_set(when(col("outcome") === lit(Accepted), col("matchPath"))).as("paths")
      )
    val orderedPaths = filter(
      array(acceptedPathsOrder.map(p => lit(p.toString))*),
      p => array_contains(coalesce(col("paths"), emptyStrings), p)
    )
    val rk = researcherKeyed.select(
      col("researcherKey"),
      col("researcherId"),
      col("mergeStatus"),
      col("identityConfidence")
    )
    val resolutions = materialize(
      zeroFill(
        mentionsK
          .join(rk, "researcherKey")
          .join(mentionDecisionCounts, Seq("mentionId"), "left")
      ).select(
        lit(SchemaVersions.MentionResolution).as("schemaVersion"),
        col("mentionId"),
        col("workId"),
        col("authorPosition"),
        col("researcherId"),
        col("name").as("dblpPersonName"),
        when(merged, lit(ResolutionPath.ACCEPTED_LINK_MERGE.toString))
          .otherwise(lit(ResolutionPath.DBLP_PERSON_NAME.toString))
          .as("resolutionPath"),
        col("mergeStatus"),
        orderedPaths.as("acceptedMatchPaths"),
        col("identityConfidence").as("confidence"),
        statusOf("resolutionStatus"),
        col("acceptedDecisionCount"),
        col("unresolvedDecisionCount"),
        col("conflictDecisionCount"),
        col("rejectedDecisionCount"),
        GraphColumns
          .provenance(ctx, col("dblpRecordId"), SchemaVersions.MentionResolution)
          .as("provenance"),
        col("dblpRecordId")
      )
    )
    ledger.zero(
      "everyDblpMentionResolves",
      mentionCount - resolutions.count(),
      "DBLP mentions without a RESOLVES_TO record"
    )

    // ---- Works, venues, topics ----------------------------------------------------------------
    val workDec = in.workDecisions.select(
      col("sourceKind"),
      col("sourceId"),
      col("targetKind"),
      col("targetId"),
      effectiveOutcome(col("decision"), col("matchPath")).as("outcome")
    )
    val acceptedWorkLinks =
      workDec.where(col("outcome") === lit(Accepted) && col("targetKind") === lit("WORK"))
    val sourceKeyed = in.sourceWorks.select(
      concat(col("source"), lit(":"), col("sourceRecordId")).as("recordKey"),
      col("workId").as("sourceWorkId"),
      col("topicIds").as("linkedTopicIds")
    )
    val linkedBySource = acceptedWorkLinks
      .where(col("sourceKind") === lit(MatchRefKind.SOURCE_RECORD.toString))
      .join(sourceKeyed, col("sourceId") === col("recordKey"))
    val linkedByWork = acceptedWorkLinks
      .where(col("sourceKind") === lit(MatchRefKind.WORK.toString))
      .join(sourceKeyed, col("sourceId") === col("sourceWorkId"))
    val linkedTopicRefs = linkedBySource
      .select(col("targetId").as("workId"), explode(col("linkedTopicIds")).as("topicId"))
      .union(
        linkedByWork
          .select(col("targetId").as("workId"), explode(col("linkedTopicIds")).as("topicId"))
      )
      .distinct()
    val knownTopics = in.topics.select("topicId").distinct()
    val linkedTopics = linkedTopicRefs.join(knownTopics, "topicId")
    ledger.count("acceptedWorkLinks", acceptedWorkLinks.count())
    ledger.count(
      "topicReferencesWithoutRecord",
      linkedTopicRefs.join(knownTopics, Seq("topicId"), "left_anti").count()
    )
    val topicAgg = linkedTopics.groupBy("workId").agg(collect_set("topicId").as("linked"))
    // One Work node per work ID. Two DBLP records can share a work ID (observed: two editions of a
    // book with one DOI). The record the publication team was built from is kept (its mentions are
    // the ones AUTHORED and the teams refer to); otherwise the smallest DBLP key. Dropped records
    // are counted and listed (bounded).
    val teamRecords = in.teams.select(
      col("workId"),
      col("provenance.sources").getItem(0).getField("sourceRecordId").as("teamRecordId")
    )
    val rankedWorks = materialize(
      in.works
        .join(teamRecords, Seq("workId"), "left")
        .withColumn(
          "recordRank",
          row_number().over(
            Window
              .partitionBy("workId")
              .orderBy(
                when(col("sourceRecordId") <=> col("teamRecordId"), 0).otherwise(1),
                col("sourceRecordId")
              )
          )
        )
    )
    val droppedWorks = rankedWorks.where(col("recordRank") > 1)
    ledger.count("duplicateWorkRecordsDropped", droppedWorks.count())
    droppedWorks
      .orderBy("workId", "sourceRecordId")
      .select("workId", "sourceRecordId")
      .limit(5)
      .collect()
      .zipWithIndex
      .foreach((r, i) =>
        ledger.note(
          s"duplicateWorkRecordDropped${i + 1}",
          s"${r.getString(0)} (DBLP record ${r.getString(1)})"
        )
      )
    val works = materialize(
      rankedWorks
        .where(col("recordRank") === 1)
        .join(topicAgg, Seq("workId"), "left")
        .withColumn(
          "topicIds",
          array_sort(
            array_distinct(
              concat(coalesce(col("topicIds"), emptyStrings), coalesce(col("linked"), emptyStrings))
            )
          )
        )
        .select(
          col("schemaVersion"),
          col("workId"),
          col("source"),
          col("sourceRecordId"),
          col("title"),
          col("normalizedTitle"),
          col("year"),
          col("venueId"),
          col("doi"),
          col("arxivId"),
          col("publicationType"),
          col("authors"),
          col("topicIds"),
          col("abstractTextRef"),
          GraphColumns.restamp(ctx, col("provenance"), SchemaVersions.Work).as("provenance")
        )
    )
    val workCount = works.count()
    ledger.count("works", workCount)
    ledger.zero(
      "workIdsDistinct",
      workCount - works.select("workId").distinct().count(),
      "Work nodes repeating a work ID"
    )
    ledger.count("worksWithTopic", works.where(size(col("topicIds")) > 0).count())
    val venues = materialize(
      in.venues.select(
        col("schemaVersion"),
        col("venueId"),
        col("name"),
        col("normalizedName"),
        col("venueType"),
        col("issns"),
        GraphColumns.restamp(ctx, col("provenance"), SchemaVersions.Venue).as("provenance")
      )
    )
    ledger.count("venues", venues.count())
    ledger.zero(
      "workVenuesExist",
      works
        .where(col("venueId").isNotNull)
        .join(venues.select("venueId"), Seq("venueId"), "left_anti")
        .count(),
      "works whose venueId has no Venue node"
    )
    val topics = in.topics
      .join(works.select(explode(col("topicIds")).as("topicId")).distinct(), "topicId")
      .select(
        col("schemaVersion"),
        col("topicId"),
        col("name"),
        col("parentTopicId"),
        GraphColumns.restamp(ctx, col("provenance"), SchemaVersions.Topic).as("provenance")
      )
    val institutions = in.institutions
      .join(researcherInstitutions.select("institutionId").distinct(), "institutionId")
      .select(
        col("schemaVersion"),
        col("institutionId"),
        col("name"),
        col("rorId"),
        col("countryCode"),
        GraphColumns.restamp(ctx, col("provenance"), SchemaVersions.Institution).as("provenance")
      )

    // ---- AUTHORED -------------------------------------------------------------------------------
    val authored = materialize(
      resolutions.select(
        lit(SchemaVersions.Authorship).as("schemaVersion"),
        col("workId"),
        col("mentionId"),
        col("researcherId"),
        col("authorPosition"),
        col("confidence").as("matchConfidence"),
        col("resolutionStatus").as("matchOutcome"),
        GraphColumns
          .provenance(ctx, col("dblpRecordId"), SchemaVersions.Authorship)
          .as("provenance")
      )
    )
    ledger.count("authoredEdges", authored.count())
    val danglingResearcher =
      authored
        .join(researcherKeyed.select("researcherId"), Seq("researcherId"), "left_anti")
        .count()
    val danglingWork = authored.join(works.select("workId"), Seq("workId"), "left_anti").count()
    ledger.zero(
      "authoredPointsToResearcher",
      danglingResearcher,
      "AUTHORED edges without a Researcher"
    )
    ledger.zero("authoredPointsToWork", danglingWork, "AUTHORED edges without a Work")
    if danglingResearcher + danglingWork > 0 then
      throw new IllegalStateException(
        s"Hard invariant failed: $danglingResearcher AUTHORED edges without a Researcher and " +
          s"$danglingWork without a Work."
      )

    IdentityResult(
      researchers = researcherKeyed.drop("researcherKey"),
      resolutions = resolutions.drop("dblpRecordId"),
      works = works,
      authored = authored,
      venues = venues,
      topics = topics,
      institutions = institutions
    )

  /** Per-status name and mention counts, and up to [[HomonymExamples]] example clusters (smallest
    * name first) for REJECTED_ID_CONFLICT and REJECTED_HOMONYM (aggregates and bounded notes only).
    *
    * @param names
    *   `name`, `clusterLabel`, `mergeStatus`: one row per DBLP person name.
    * @param mentions
    *   `mentionId`, `name`: one row per DBLP mention.
    * @param nameOrcids
    *   `name`, `orcid`: the validated ORCIDs each name carries.
    */
  private def guardCounters(
      names: DataFrame,
      mentions: DataFrame,
      nameOrcids: DataFrame,
      ledger: RunLedger
  ): Unit =
    val byStatus =
      names.groupBy("mergeStatus").count().collect().map(r => r.getString(0) -> r.getLong(1)).toMap
    val mentionsByStatus = mentions
      .select("name")
      .join(names.select("name", "mergeStatus"), "name")
      .groupBy("mergeStatus")
      .count()
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap
    MergeStatus.values.foreach { s =>
      ledger.count(s"namesByMergeStatus.$s", byStatus.getOrElse(s.toString, 0L))
      ledger.count(s"mentionsByMergeStatus.$s", mentionsByStatus.getOrElse(s.toString, 0L))
    }
    // A REJECTED_* name is its own researcher; its cluster is recovered through `clusterLabel`.
    for (status, tag) <- Seq(
        MergeStatus.REJECTED_ID_CONFLICT -> "IdConflict",
        MergeStatus.REJECTED_HOMONYM -> "Homonym"
      )
    do
      val members = names.where(col("mergeStatus") === lit(status.toString))
      val withOrcids = members
        .join(nameOrcids, Seq("name"), "left")
        .groupBy("clusterLabel")
        .agg(
          sort_array(collect_set("name")).as("names"),
          sort_array(collect_set("orcid")).as("orcids")
        )
      withOrcids
        .orderBy("clusterLabel")
        .limit(HomonymExamples)
        .collect()
        .zipWithIndex
        .foreach((r, i) =>
          val ns = r.getSeq[String](r.fieldIndex("names")).mkString(" | ")
          val os = r.getSeq[String](r.fieldIndex("orcids"))
          ledger.note(
            s"rejected${tag}ClusterExample${i + 1}",
            if os.isEmpty then ns else s"$ns [ORCIDs ${os.mkString(", ")}]"
          )
        )

  /** Merge statistics: cluster counts by status and size bucket (aggregates only). */
  private def mergeCounters(clusters: DataFrame, ledger: RunLedger): Unit =
    clusters
      .groupBy("mergeStatus")
      .count()
      .collect()
      .foreach(r => ledger.count(s"mergeClusters.${r.getString(0)}", r.getLong(1)))
    MergeStatus.values.foreach { s =>
      if !ledger.counters.contains(s"mergeClusters.$s") then ledger.count(s"mergeClusters.$s", 0L)
    }
    ledger.count(
      "mergeClustersOversizeWithConflict",
      clusters
        .where(
          col("mergeStatus") === lit(MergeStatus.REJECTED_OVERSIZE.toString) &&
            col("conflictCount") > 0
        )
        .count()
    )
    // Clusters of two or more names that meet the H2 or H1 condition, whatever guard decided them
    // (an earlier guard can take precedence; the per-status counters count the first guard only).
    ledger.count(
      "mergeClustersWithTwoOrcids",
      clusters.where(col("clusterSize") > 1 && col("orcidCount") >= 2).count()
    )
    ledger.count(
      "mergeClustersWithTwoHomonymNumbers",
      clusters.where(col("clusterSize") > 1 && col("homonymNumberCount") >= 2).count()
    )
    val hist = clusters
      .groupBy(SizeBuckets.indexColumn(col("clusterSize")).as("bucket"))
      .count()
      .collect()
      .map(r => r.getInt(0) -> r.getLong(1))
      .toMap
    SizeBuckets.histogram(hist).foreach { b =>
      val label = b.maxSize.fold(s"${b.minSize}+")(m => s"${b.minSize}-$m")
      ledger.count(s"mergeClusterSizeHistogram.$label", b.count)
    }
    clusters
      .orderBy(col("clusterSize").desc, col("label"))
      .limit(10)
      .collect()
      .zipWithIndex
      .foreach((r, i) =>
        ledger.note(
          f"largestMergeCluster${i + 1}%02d",
          s"size=${r.getAs[Long]("clusterSize")} status=${r.getAs[String]("mergeStatus")} " +
            s"smallestName=${r.getAs[String]("label")}"
        )
      )
