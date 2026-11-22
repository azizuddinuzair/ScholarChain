package scholarchain.core.runtime

import upickle.default.ReadWriter

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.CollaborationMetric
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** The closed allowlist of operations a [[QueryPlan]] can request (Phase 9). Each case serializes
  * as its exact name. No other operation exists: a planner output naming anything else fails to
  * decode, and no field of a plan can carry a query string.
  *
  *   - RANK_RESEARCHERS: top `k` researchers of the window by one metric of
  *     [[QueryPlan.RankableMetrics]].
  *   - MAX_TEAM_SIZE: the largest team (M_r) with its work IDs, for the named researchers or the
  *     top `k` of the window.
  *   - DIRECT_COAUTHORS: the coauthors of one researcher in the window (at most `k`).
  *   - SHORTEST_PATH: a bounded shortest coauthorship path between two researchers (`maxDepth`).
  *   - COMPONENT_LOOKUP, COMMUNITY_LOOKUP: the component or community of each named researcher.
  *   - COMMUNITY_COMPARE: the communities of two researchers compared.
  *   - BRIDGE_RANKING: top `k` bridge researchers (participation coefficient or cross-community
  *     degree).
  *   - TEMPORAL_COMPARISON: metrics compared across configured windows only.
  *   - RESEARCHER_PROFILE: identity, metrics, and top coauthors of each named researcher.
  *   - SEMANTIC_EXPLANATION: semantic context for already resolved entities (after resolution).
  *   - SEMANTIC_TOPIC_CANDIDATES: researcher candidates for a topic from vector scores, then
  *     metrics from the graph; every topic association is labelled uncertain.
  */
enum QueryOperation derives ReadWriter:
  case RANK_RESEARCHERS, MAX_TEAM_SIZE, DIRECT_COAUTHORS, SHORTEST_PATH, COMPONENT_LOOKUP,
    COMMUNITY_LOOKUP, COMMUNITY_COMPARE, BRIDGE_RANKING, TEMPORAL_COMPARISON, RESEARCHER_PROFILE,
    SEMANTIC_EXPLANATION, SEMANTIC_TOPIC_CANDIDATES

/** Where a plan's fields came from. STRUCTURED: the structured request alone. LLM: the planner
  * filled every field from free text. MERGED: the planner filled the fields the structured request
  * left empty (structured fields win on conflict).
  */
enum PlanSource derives ReadWriter:
  case STRUCTURED, LLM, MERGED

/** A validated query plan (query-plan-v3). Typed parameters only: researcher names (resolved later
  * through the graph name index only), researcher IDs, configured window IDs, one primary ranking
  * metric, a bounded list of allowlisted secondary-ordering metrics, four analysis flags, `k`, a
  * path depth, and short constraint texts. No field holds database code: names and texts have a
  * restricted character set ([[QueryPlan.NameForm]], [[QueryPlan.ConstraintTextForm]]) and reach a
  * graph template only as a normalized name-key parameter, or (topic text) only as an embedding
  * input. Metrics are enum values, flags are booleans. A runtime record without provenance; the
  * audit record ties it to its evidence.
  *
  * query-plan-v3 (Phase 9, pre-emptive routing before step 4b) adds the `/v1/query` analysis shape
  * of the course spec (`analysis.includeTeamSize`, `includeBridgeMetrics`, `includeCommunities`,
  * `includePaths`) and `secondaryOrderings`, so the spec's representative question (rank by one
  * metric, then show team size and bridge importance of the same researchers) fits one plan.
  *
  * @param researcherNames
  *   names as the user gave them, in request order (1 to 4); resolved only by the name index.
  * @param researcherIds
  *   researcher IDs given by a structured request (already resolved).
  * @param windowId
  *   the configured window every metric uses (`QueryPlan.validateAgainst` checks membership).
  * @param comparisonWindowIds
  *   for TEMPORAL_COMPARISON: two or more distinct configured windows; empty otherwise.
  * @param metric
  *   the one primary ranking metric: for RANK_RESEARCHERS (required, one of
  *   [[QueryPlan.RankableMetrics]]) and BRIDGE_RANKING (optional, one of
  *   [[QueryPlan.BridgeMetrics]]).
  * @param secondaryOrderings
  *   further orderings of the primary result set (the RANK_RESEARCHERS top `k`), in request order,
  *   each highest value first. Each is a metric of [[QueryPlan.SecondaryOrderingMetrics]],
  *   distinct, and different from `metric`; they never change which researchers are in the set.
  *   Applied in code over retrieved metric values, never by a model. The configured bound
  *   (`retrieval.maxSecondaryOrderings`) is checked by [[QueryPlan.validateAgainst]]. Empty when
  *   not requested.
  * @param includeTeamSize
  *   `analysis.includeTeamSize`: also retrieve M_r (maximum coauthors on one paper) and the work
  *   IDs that reach it, for the plan's researchers.
  * @param includeBridgeMetrics
  *   `analysis.includeBridgeMetrics`: also retrieve the bridge participation coefficient and the
  *   cross-community degree of the plan's researchers.
  * @param includeCommunities
  *   `analysis.includeCommunities`: also retrieve the community of the plan's researchers.
  * @param includePaths
  *   `analysis.includePaths`: also retrieve bounded shortest paths between the plan's researchers;
  *   needs `maxDepth`.
  * @param k
  *   result count, in [1, [[QueryPlan.MaxK]]].
  * @param maxDepth
  *   SHORTEST_PATH hop bound, in [1, [[QueryPlan.MaxPathDepth]]].
  * @param topicText
  *   topic constraint; an embedding input only, never a graph parameter.
  * @param institutionText
  *   institution constraint; answered from the graph only where evidence exists.
  * @param venueText
  *   venue constraint as given; always UNSUPPORTED_CONSTRAINT (no venue filter exists).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryPlan(
    schemaVersion: String,
    queryId: String,
    operations: Vector[QueryOperation],
    researcherNames: Vector[String],
    researcherIds: Vector[String],
    windowId: String,
    comparisonWindowIds: Vector[String],
    metric: Option[CollaborationMetric],
    secondaryOrderings: Vector[CollaborationMetric],
    includeTeamSize: Boolean,
    includeBridgeMetrics: Boolean,
    includeCommunities: Boolean,
    includePaths: Boolean,
    k: Option[Int],
    maxDepth: Option[Int],
    topicText: Option[String],
    institutionText: Option[String],
    venueText: Option[String],
    planSource: PlanSource,
    plannerPromptVersion: Option[String],
    plannerModelVersion: Option[String]
) derives ReadWriter:
  /** Names plus IDs: the researchers the plan refers to. */
  def researcherCount: Int = researcherNames.size + researcherIds.size

object QueryPlan:
  /** Transitional construction path with the query-plan-v2 parameter list (no analysis flags, no
    * secondary orderings). It builds a query-plan-v3 plan whose new fields are empty or false, so
    * callers written against v2 keep compiling until they fill the analysis shape. Prefer the full
    * constructor for new code.
    */
  def apply(
      schemaVersion: String,
      queryId: String,
      operations: Vector[QueryOperation],
      researcherNames: Vector[String],
      researcherIds: Vector[String],
      windowId: String,
      comparisonWindowIds: Vector[String],
      metric: Option[CollaborationMetric],
      k: Option[Int],
      maxDepth: Option[Int],
      topicText: Option[String],
      institutionText: Option[String],
      venueText: Option[String],
      planSource: PlanSource,
      plannerPromptVersion: Option[String],
      plannerModelVersion: Option[String]
  ): QueryPlan =
    new QueryPlan(
      schemaVersion,
      queryId,
      operations,
      researcherNames,
      researcherIds,
      windowId,
      comparisonWindowIds,
      metric,
      Vector.empty,
      false,
      false,
      false,
      false,
      k,
      maxDepth,
      topicText,
      institutionText,
      venueText,
      planSource,
      plannerPromptVersion,
      plannerModelVersion
    )

  /** Hard bound of `k` (equals the Phase 7 template result limit, 100). */
  val MaxK: Int = 100

  /** Hard bound of `maxDepth` (equals the Phase 7 T5 bound, 6). */
  val MaxPathDepth: Int = 6

  val MaxOperations: Int = 4
  val MaxResearchers: Int = 4
  val MaxTextChars: Int = 200

  /** Metrics RANK_RESEARCHERS may rank by: P_r, C_r, T_r, A_r, M_r, W_r, the bridge participation
    * coefficient, cross-community degree, and coreness.
    */
  val RankableMetrics: Set[CollaborationMetric] = Set(
    CollaborationMetric.PUBLICATION_COUNT,
    CollaborationMetric.DISTINCT_COAUTHOR_COUNT,
    CollaborationMetric.TOTAL_COAUTHOR_OCCURRENCES,
    CollaborationMetric.AVERAGE_COAUTHORS_PER_PAPER,
    CollaborationMetric.MAXIMUM_COAUTHORS_ON_ONE_PAPER,
    CollaborationMetric.WEIGHTED_DEGREE,
    CollaborationMetric.PARTICIPATION_COEFFICIENT,
    CollaborationMetric.CROSS_COMMUNITY_DEGREE,
    CollaborationMetric.CORENESS
  )

  /** Metrics a secondary ordering may use: the rankable metrics (each a stored per-researcher value
    * of the window, so the ordering is a deterministic sort over retrieved values).
    */
  val SecondaryOrderingMetrics: Set[CollaborationMetric] = RankableMetrics

  /** Structural upper bound of `secondaryOrderings`: every allowlisted metric except the primary
    * one. The tunable bound is `retrieval.maxSecondaryOrderings` (at most this value).
    */
  val MaxSecondaryOrderingsBound: Int = SecondaryOrderingMetrics.size - 1

  /** Operations whose result is the primary result set that secondary orderings re-order. */
  val PrimaryRankingOperations: Set[QueryOperation] = Set(QueryOperation.RANK_RESEARCHERS)

  /** Metrics BRIDGE_RANKING may rank by. */
  val BridgeMetrics: Set[CollaborationMetric] = Set(
    CollaborationMetric.PARTICIPATION_COEFFICIENT,
    CollaborationMetric.CROSS_COMMUNITY_DEGREE
  )

  /** A person name: Unicode letters and marks, digits (DBLP homonym suffixes such as `0001`),
    * spaces, and `.`, `-`, `'`, `,`; 1 to 200 characters, starting with a letter. No quote,
    * parenthesis, brace, bracket, semicolon, `$`, backtick, backslash, `=`, `<`, `>`, or control
    * character, so no database syntax fits.
    */
  val NameForm: scala.util.matching.Regex = """\p{L}[\p{L}\p{M}0-9 .,'\-]{0,199}""".r

  /** A constraint text (topic, institution, venue): 1 to 200 characters of letters, marks, digits,
    * spaces, and `.`, `,`, `'`, `-`, `&`, `/`, `+`, `#`, `:`; starting with a letter or digit.
    */
  val ConstraintTextForm: scala.util.matching.Regex =
    """[\p{L}\p{N}][\p{L}\p{M}\p{N} .,'\-&/+#:]{0,199}""".r

  private val NoNames = Set(
    QueryOperation.RANK_RESEARCHERS,
    QueryOperation.BRIDGE_RANKING,
    QueryOperation.SEMANTIC_TOPIC_CANDIDATES
  )

  given WireContract[QueryPlan] =
    WireContract("QueryPlan", SchemaVersions.QueryPlan, false, validate)

  /** Structural validation (no configuration needed). */
  def validate(p: QueryPlan): Vector[ValidationError] =
    val c = Checks("QueryPlan")
    c.schema(p.schemaVersion, SchemaVersions.QueryPlan)
    c.token("queryId", p.queryId)
    if p.operations == null || p.researcherNames == null || p.researcherIds == null ||
      p.comparisonWindowIds == null || p.secondaryOrderings == null
    then
      c.add(
        BlankField(
          "operations/researcherNames/researcherIds/comparisonWindowIds/secondaryOrderings"
        )
      )
      return c.result
    c.require(
      p.operations.nonEmpty && p.operations.size <= MaxOperations,
      "operations",
      s"must list 1 to $MaxOperations operations"
    )
    c.require(p.operations.distinct.size == p.operations.size, "operations", "must be distinct")
    c.require(!p.operations.contains(null), "operations", "must not contain null")
    p.researcherNames.zipWithIndex.foreach { (n, i) =>
      c.require(
        n != null && NameForm.matches(n) && n == n.trim,
        s"researcherNames[$i]",
        "must be a person name (letters, digits, spaces, '.', ',', '\\'', '-'; at most " +
          s"$MaxTextChars characters)"
      )
    }
    p.researcherIds.zipWithIndex.foreach((r, i) => c.researcherId(s"researcherIds[$i]", r))
    c.require(
      p.researcherCount <= MaxResearchers,
      "researcherNames",
      s"names plus IDs must be at most $MaxResearchers"
    )
    c.windowId("windowId", p.windowId)
    p.comparisonWindowIds.zipWithIndex.foreach((w, i) => c.windowId(s"comparisonWindowIds[$i]", w))
    c.require(
      p.comparisonWindowIds.distinct.size == p.comparisonWindowIds.size,
      "comparisonWindowIds",
      "must be distinct"
    )
    if p.metric == null || p.k == null || p.maxDepth == null || p.topicText == null ||
      p.institutionText == null || p.venueText == null || p.plannerPromptVersion == null ||
      p.plannerModelVersion == null
    then c.add(BlankField("optional field written as JVM null"))
    else
      p.k.foreach(k => c.require(k >= 1 && k <= MaxK, "k", s"must be in [1, $MaxK]"))
      p.maxDepth.foreach(d =>
        c.require(d >= 1 && d <= MaxPathDepth, "maxDepth", s"must be in [1, $MaxPathDepth]")
      )
      Vector(
        "topicText" -> p.topicText,
        "institutionText" -> p.institutionText,
        "venueText" -> p.venueText
      ).foreach { (f, v) =>
        v.foreach(t =>
          c.require(
            t != null && ConstraintTextForm.matches(t) && t == t.trim,
            f,
            s"must be a short constraint text (at most $MaxTextChars characters, no quotes, " +
              "parentheses, braces, brackets, semicolons, '$', backticks, backslashes, '=', '<', " +
              "'>', or control characters)"
          )
        )
      }
      c.nonBlankOpt("plannerPromptVersion", p.plannerPromptVersion)
      c.nonBlankOpt("plannerModelVersion", p.plannerModelVersion)
      if p.planSource == null then c.add(BlankField("planSource"))
      if p.planSource != null && p.planSource != PlanSource.STRUCTURED then
        c.require(
          p.plannerPromptVersion.isDefined && p.plannerModelVersion.isDefined,
          "plannerPromptVersion",
          "an LLM or MERGED plan must record the planner prompt and model versions"
        )
      if !p.operations.contains(null) then
        operationRules(c, p)
        analysisRules(c, p)
    c.result

  private def analysisRules(c: Checks, p: QueryPlan): Unit =
    val s = p.secondaryOrderings
    c.require(!s.contains(null), "secondaryOrderings", "must not contain null")
    if !s.contains(null) then
      s.zipWithIndex.foreach((m, i) =>
        c.require(
          SecondaryOrderingMetrics.contains(m),
          s"secondaryOrderings[$i]",
          s"$m is not an allowlisted secondary-ordering metric"
        )
      )
      c.require(s.distinct.size == s.size, "secondaryOrderings", "must be distinct")
      c.require(
        s.size <= MaxSecondaryOrderingsBound,
        "secondaryOrderings",
        s"must list at most $MaxSecondaryOrderingsBound metrics"
      )
      c.require(
        p.metric.forall(m => !s.contains(m)),
        "secondaryOrderings",
        "must not repeat the primary metric"
      )
      if s.nonEmpty then
        c.require(
          p.operations.exists(PrimaryRankingOperations.contains),
          "secondaryOrderings",
          "re-order the primary result set, so the plan needs " +
            PrimaryRankingOperations.toVector.map(_.toString).sorted.mkString(" or ")
        )
    if p.includePaths then
      c.require(p.maxDepth.isDefined, "maxDepth", "includePaths needs maxDepth")

  private def operationRules(c: Checks, p: QueryPlan): Unit =
    val n = p.researcherCount
    def need(cond: Boolean, field: String, reason: String): Unit = c.require(cond, field, reason)
    p.operations.foreach {
      case op @ QueryOperation.RANK_RESEARCHERS =>
        need(p.metric.exists(RankableMetrics.contains), "metric", s"$op needs a rankable metric")
        need(p.k.isDefined, "k", s"$op needs k")
      case op @ QueryOperation.MAX_TEAM_SIZE =>
        need(n >= 1 || p.k.isDefined, "k", s"$op needs researchers or k")
      case op @ QueryOperation.DIRECT_COAUTHORS =>
        need(n == 1, "researcherNames", s"$op needs exactly one researcher")
        need(p.k.isDefined, "k", s"$op needs k")
      case op @ QueryOperation.SHORTEST_PATH =>
        need(n == 2, "researcherNames", s"$op needs exactly two researchers")
        need(p.maxDepth.isDefined, "maxDepth", s"$op needs maxDepth")
      case op @ (QueryOperation.COMPONENT_LOOKUP | QueryOperation.COMMUNITY_LOOKUP |
          QueryOperation.RESEARCHER_PROFILE) =>
        need(n >= 1, "researcherNames", s"$op needs at least one researcher")
      case op @ QueryOperation.COMMUNITY_COMPARE =>
        need(n == 2, "researcherNames", s"$op needs exactly two researchers")
      case op @ QueryOperation.BRIDGE_RANKING =>
        need(p.k.isDefined, "k", s"$op needs k")
        need(p.metric.forall(BridgeMetrics.contains), "metric", s"$op ranks by a bridge metric")
      case op @ QueryOperation.TEMPORAL_COMPARISON =>
        need(p.comparisonWindowIds.size >= 2, "comparisonWindowIds", s"$op needs two windows")
        need(n >= 1 || p.metric.isDefined, "metric", s"$op needs researchers or a metric")
      case op @ QueryOperation.SEMANTIC_EXPLANATION =>
        need(n >= 1 || p.topicText.isDefined, "topicText", s"$op needs researchers or a topic")
      case op @ QueryOperation.SEMANTIC_TOPIC_CANDIDATES =>
        need(p.topicText.isDefined, "topicText", s"$op needs topicText")
        need(p.k.isDefined, "k", s"$op needs k")
    }
    if p.operations.forall(NoNames.contains) then
      need(n == 0, "researcherNames", "ranking and topic operations take no researcher")
    if !p.operations.contains(QueryOperation.TEMPORAL_COMPARISON) then
      need(
        p.comparisonWindowIds.isEmpty,
        "comparisonWindowIds",
        "only TEMPORAL_COMPARISON compares windows"
      )

  /** Configuration-aware checks: every window ID is a configured window, `k` is at most the
    * configured graph limit (`retrieval.graphLimit`), `maxDepth` is at most the configured path
    * depth (`retrieval.maxPathDepth`), and `secondaryOrderings` lists at most
    * `retrieval.maxSecondaryOrderings` metrics.
    */
  def validateAgainst(
      p: QueryPlan,
      configuredWindowIds: Set[String],
      graphLimit: Int,
      maxPathDepth: Int,
      maxSecondaryOrderings: Int
  ): Vector[ValidationError] =
    val c = Checks("QueryPlan")
    if p.secondaryOrderings != null then
      c.require(
        p.secondaryOrderings.size <= maxSecondaryOrderings,
        "secondaryOrderings",
        s"must list at most $maxSecondaryOrderings metrics (retrieval.maxSecondaryOrderings)"
      )
    c.result ++ validateWindowsAndLimits(p, configuredWindowIds, graphLimit, maxPathDepth)

  /** Transitional query-plan-v2 form without the secondary-ordering bound. It fails closed: a plan
    * with any secondary ordering is rejected, because its configured bound was not supplied. Use
    * the five-argument form.
    */
  def validateAgainst(
      p: QueryPlan,
      configuredWindowIds: Set[String],
      graphLimit: Int,
      maxPathDepth: Int
  ): Vector[ValidationError] =
    validateAgainst(p, configuredWindowIds, graphLimit, maxPathDepth, 0)

  private def validateWindowsAndLimits(
      p: QueryPlan,
      configuredWindowIds: Set[String],
      graphLimit: Int,
      maxPathDepth: Int
  ): Vector[ValidationError] =
    val c = Checks("QueryPlan")
    (p.windowId +: p.comparisonWindowIds).foreach(w =>
      c.require(
        configuredWindowIds.contains(w),
        "windowId",
        s"'$w' is not a configured window (configured: " +
          configuredWindowIds.toVector.sorted.mkString(", ") + ")"
      )
    )
    p.k.foreach(k => c.require(k <= graphLimit, "k", s"must be at most $graphLimit"))
    p.maxDepth.foreach(d =>
      c.require(d <= maxPathDepth, "maxDepth", s"must be at most $maxPathDepth")
    )
    c.result

  /** True when `id` is a researcher ID (for callers building plans). */
  def isResearcherId(id: String): Boolean = id != null && IdFormats.isResearcherId(id)
