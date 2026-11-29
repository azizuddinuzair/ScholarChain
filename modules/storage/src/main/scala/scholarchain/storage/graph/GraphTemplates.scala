package scholarchain.storage.graph

import scholarchain.core.config.NeptuneSettings
import scholarchain.core.ids.{IdFormats, NameKey, ResearcherMetricsNodeId}

/** The read templates, by allowlist ID. */
enum TemplateId:
  case T1_RESEARCHER_BY_ID, T2_RESEARCHERS_BY_NAME_KEY, T3_METRICS_BY_RESEARCHER_AND_WINDOW,
    T4_COAUTHORS_IN_WINDOW, T5_SHORTEST_PATH, T5_PATH_EDGES, T6_COMMUNITY_MEMBERS,
    T7_TOP_RESEARCHERS, T8_WORK_BY_ID, T9_INSTITUTIONS_OF_RESEARCHER,
    GUARD_RESEARCHER_GRAPH_RUN_IDS

/** One openCypher query: a constant text from [[GraphTemplates.CypherTexts]] and the parameters
  * that carry every value. The text never contains a caller value.
  */
final case class CypherQuery(
    template: TemplateId,
    text: String,
    parameters: ujson.Obj,
    timeoutMs: Long
):
  def parametersJson: String = ujson.write(parameters)
  def param(name: String): ujson.Value = parameters.value(name)

/** One Gremlin query (T5 only). Neptune's Gremlin endpoint takes no parameter bindings, so the text
  * is built only from values that passed the core stable-ID validators, the window-ID form, and a
  * character allowlist without quotes or backslashes, plus integers within their bounds.
  */
final case class GremlinQuery(template: TemplateId, text: String, timeoutMs: Long)

/** The fixed allowlist of parameterized Neptune read templates (Phase 7, T1 to T8), shared by the
  * live adapter and the fake: both validate requests here, so they accept and reject the same
  * inputs.
  *
  * Rules:
  *   - openCypher texts are constants; IDs, window IDs, name keys, and limits are query parameters.
  *     The T7 metric selects one constant text per [[RankMetric]] (nine since Phase 9); it is an
  *     enum, never text. T9 (Phase 9) reads a researcher's AFFILIATED_WITH institutions.
  *   - Every template has a result limit (in [1, `maxResultLimit`], at most 100) and the configured
  *     query timeout.
  *   - The T5 Gremlin text accepts only researcher IDs that pass `IdFormats.isResearcherId` and the
  *     Gremlin-safe character set, a window ID of the window-ID form, and integers within bounds;
  *     any other input is rejected before a query string is built.
  *   - Caller free text never reaches a template: a name key must already be normalized
  *     (`NameKey.normalize(k) == k`) and is passed only as a parameter.
  */
final class GraphTemplates(settings: NeptuneSettings):
  import GraphTemplates.*

  require(settings.maxResultLimit >= 1 && settings.maxResultLimit <= HardMaxLimit)
  require(settings.maxPathDepth >= 1 && settings.maxPathDepth <= HardMaxPathDepth)

  def maxResultLimit: Int = settings.maxResultLimit
  def maxPathDepth: Int = settings.maxPathDepth
  def timeoutMs: Long = settings.queryTimeoutMs

  private def cypher(t: TemplateId, params: (String, ujson.Value)*): CypherQuery =
    CypherQuery(t, CypherTexts(t), ujson.Obj.from(params), settings.queryTimeoutMs)

  private def limitOk(limit: Int, max: Int): Either[String, Int] =
    if limit >= 1 && limit <= max then Right(limit) else Left(s"limit must be in [1, $max]")

  def researcherById(researcherId: String): Either[String, CypherQuery] =
    researcher("researcherId", researcherId).map(id =>
      cypher(TemplateId.T1_RESEARCHER_BY_ID, "researcherId" -> id)
    )

  def researchersByNameKey(nameKey: String, limit: Int): Either[String, CypherQuery] =
    for
      k <- normalizedNameKey(nameKey)
      l <- limitOk(limit, maxResultLimit)
    yield
      // Exact delimited match on the stored ';'-joined String (neptune-load-v2): the three
      // patterns are built here from the validated key and passed as parameters, never text.
      val (prefix, suffix, infix) = NameKeyList.patterns(k)
      cypher(
        TemplateId.T2_RESEARCHERS_BY_NAME_KEY,
        "nameKey" -> k,
        "nameKeyPrefix" -> prefix,
        "nameKeySuffix" -> suffix,
        "nameKeyInfix" -> infix,
        "limit" -> l
      )

  def metricsByResearcherAndWindow(
      researcherId: String,
      windowId: String
  ): Either[String, CypherQuery] =
    for
      r <- researcher("researcherId", researcherId)
      w <- window(windowId)
      id <- ResearcherMetricsNodeId.of(r, w).left.map(_.message)
    yield cypher(TemplateId.T3_METRICS_BY_RESEARCHER_AND_WINDOW, "metricsNodeId" -> id)

  def coauthorsInWindow(
      researcherId: String,
      windowId: String,
      limit: Int
  ): Either[String, CypherQuery] =
    for
      r <- researcher("researcherId", researcherId)
      w <- window(windowId)
      l <- limitOk(limit, maxResultLimit)
    yield cypher(
      TemplateId.T4_COAUTHORS_IN_WINDOW,
      "researcherId" -> r,
      "windowId" -> w,
      "limit" -> l
    )

  /** Validated T5 request (shared by the live adapter and the fake). */
  def pathRequest(
      sourceId: String,
      targetId: String,
      windowId: String,
      maxDepth: Int
  ): Either[String, PathRequest] =
    for
      s <- gremlinResearcher("sourceId", sourceId)
      t <- gremlinResearcher("targetId", targetId)
      _ <- if s == t then Left("sourceId and targetId must differ") else Right(())
      w <- window(windowId)
      d <-
        if maxDepth >= 1 && maxDepth <= settings.maxPathDepth then Right(maxDepth)
        else Left(s"maxDepth must be in [1, ${settings.maxPathDepth}]")
    yield PathRequest(s, t, w, d, settings.maxResultLimit)

  /** The Gremlin text of T5 at exactly `depth` hops: simple paths from source to target whose every
    * hop is a COAUTHORED_WITH relationship of the window, as alternating vertex and edge IDs, at
    * most `candidateCap` of them. The adapter runs depth 1, 2, ... and stops at the first depth
    * with a path, so every returned path is a shortest path.
    */
  def pathAtDepth(request: PathRequest, depth: Int): Either[String, GremlinQuery] =
    pathAtDepth(request, depth, settings.queryTimeoutMs)

  /** [[pathAtDepth]] with the time left of the search's budget: `budgetMs` (in [1, the configured
    * query timeout]) is both the Gremlin `evaluationTimeout` and the client timeout of this level.
    */
  def pathAtDepth(request: PathRequest, depth: Int, budgetMs: Long): Either[String, GremlinQuery] =
    for
      s <- gremlinResearcher("sourceId", request.sourceId)
      t <- gremlinResearcher("targetId", request.targetId)
      w <- window(request.windowId)
      d <-
        if depth >= 1 && depth <= request.maxDepth && depth <= settings.maxPathDepth then
          Right(depth)
        else Left(s"depth must be in [1, ${request.maxDepth}]")
      c <- limitOk(request.candidateCap, maxResultLimit)
      b <-
        if budgetMs >= 1 && budgetMs <= settings.queryTimeoutMs then Right(budgetMs)
        else Left(s"budgetMs must be in [1, ${settings.queryTimeoutMs}]")
    yield GremlinQuery(
      TemplateId.T5_SHORTEST_PATH,
      s"g.with('evaluationTimeout', ${b}L).V('$s').hasLabel('Researcher')" +
        s".repeat(bothE('COAUTHORED_WITH').has('windowId', '$w').otherV().hasLabel('Researcher')" +
        s".simplePath()).times($d).hasId('$t').path().by(T.id).limit($c)",
      b
    )

  /** Properties of the COAUTHORED_WITH relationships of one T5 path (internal to T5). */
  def pathEdges(edgeIds: Vector[String]): Either[String, CypherQuery] =
    if edgeIds.isEmpty || edgeIds.size > settings.maxPathDepth then
      Left(s"a path has 1 to ${settings.maxPathDepth} edges")
    else
      edgeIds.find(e => e == null || !IdFormats.CoauthorEdgeIdForm.matches(e)) match
        case Some(bad) => Left(s"edge ID '$bad' is not a coauthor edge ID")
        case None      =>
          Right(
            cypher(
              TemplateId.T5_PATH_EDGES,
              "edgeIds" -> ujson.Arr.from(edgeIds.map(ujson.Str(_))),
              "limit" -> edgeIds.size
            )
          )

  def communityMembers(
      communityId: String,
      windowId: String,
      limit: Int
  ): Either[String, CypherQuery] =
    for
      c <-
        if communityId != null && IdFormats.CommunityIdForm.matches(communityId) then
          Right(communityId)
        else Left(s"communityId '$communityId' is not a community ID")
      w <- window(windowId)
      l <- limitOk(limit, maxResultLimit)
    yield cypher(
      TemplateId.T6_COMMUNITY_MEMBERS,
      "communityId" -> c,
      "windowId" -> w,
      "limit" -> l
    )

  def topResearchers(
      metric: RankMetric,
      windowId: String,
      limit: Int
  ): Either[String, CypherQuery] =
    for
      m <- Option(metric).toRight("metric is required")
      w <- window(windowId)
      l <- limitOk(limit, math.min(maxResultLimit, MaxTopResearchers))
    yield CypherQuery(
      TemplateId.T7_TOP_RESEARCHERS,
      TopResearcherTexts(m),
      ujson.Obj("windowId" -> w, "limit" -> l),
      settings.queryTimeoutMs
    )

  def workById(workId: String): Either[String, CypherQuery] =
    if workId != null && IdFormats.isWorkId(workId) then
      Right(cypher(TemplateId.T8_WORK_BY_ID, "workId" -> workId))
    else Left(s"workId '$workId' is not a work ID")

  /** T9 (Phase 9): institutions of one researcher over AFFILIATED_WITH, by institution ID. */
  def institutionsOfResearcher(researcherId: String, limit: Int): Either[String, CypherQuery] =
    for
      r <- researcher("researcherId", researcherId)
      l <- limitOk(limit, maxResultLimit)
    yield cypher(TemplateId.T9_INSTITUTIONS_OF_RESEARCHER, "researcherId" -> r, "limit" -> l)

  def researcherGraphRunIds(limit: Int): Either[String, CypherQuery] =
    limitOk(limit, maxResultLimit).map(l =>
      cypher(TemplateId.GUARD_RESEARCHER_GRAPH_RUN_IDS, "limit" -> l)
    )

/** A validated T5 request. `candidateCap` bounds the shortest paths examined for the tie-break. */
final case class PathRequest(
    sourceId: String,
    targetId: String,
    windowId: String,
    maxDepth: Int,
    candidateCap: Int
)

object GraphTemplates:
  /** Hard bounds of this adapter, whatever the configuration says. */
  val HardMaxLimit: Int = 100
  val HardMaxPathDepth: Int = 6
  val MaxTopResearchers: Int = 100

  /** Characters a value embedded in the Gremlin text may contain (no quote, backslash, space). */
  val GremlinSafe: scala.util.matching.Regex = "[A-Za-z0-9:._\\-]{1,200}".r

  private def researcher(field: String, v: String): Either[String, String] =
    if v != null && IdFormats.isResearcherId(v) then Right(v)
    else Left(s"$field '$v' is not a researcher ID")

  private def gremlinResearcher(field: String, v: String): Either[String, String] =
    researcher(field, v).flatMap(id =>
      if GremlinSafe.matches(id) then Right(id)
      else Left(s"$field contains characters outside the Gremlin-safe set")
    )

  private def window(v: String): Either[String, String] =
    if v != null && v.length <= 64 && IdFormats.WindowIdForm.matches(v) then Right(v)
    else Left(s"windowId '$v' is not a window ID")

  private def normalizedNameKey(v: String): Either[String, String] =
    if v == null || v.isEmpty || v.length > 256 then Left("nameKey must be 1 to 256 characters")
    else if NameKey.normalize(v) != v then
      Left("nameKey must be a normalized name key (NameKey.normalize)")
    else Right(v)

  private val ResearcherReturn = "RETURN id(r) AS nodeId, properties(r) AS props"

  /** The openCypher allowlist: every query text the adapter can send. */
  val CypherTexts: Map[TemplateId, String] = Map(
    TemplateId.T1_RESEARCHER_BY_ID ->
      s"MATCH (r:Researcher) WHERE id(r) = $$researcherId $ResearcherReturn LIMIT 1",
    TemplateId.T2_RESEARCHERS_BY_NAME_KEY ->
      ("MATCH (r:Researcher) WHERE (r.nameKeys = $nameKey OR " +
        "r.nameKeys STARTS WITH $nameKeyPrefix OR r.nameKeys ENDS WITH $nameKeySuffix OR " +
        s"r.nameKeys CONTAINS $$nameKeyInfix) $ResearcherReturn " +
        "ORDER BY nodeId ASC LIMIT $limit"),
    TemplateId.T3_METRICS_BY_RESEARCHER_AND_WINDOW ->
      ("MATCH (m:ResearcherMetrics) WHERE id(m) = $metricsNodeId " +
        "RETURN id(m) AS nodeId, properties(m) AS props LIMIT 1"),
    TemplateId.T4_COAUTHORS_IN_WINDOW ->
      ("MATCH (r:Researcher)-[e:COAUTHORED_WITH]-(c:Researcher) " +
        "WHERE id(r) = $researcherId AND e.windowId = $windowId " +
        "RETURN id(c) AS coauthorId, properties(c) AS coauthorProps, id(e) AS edgeId, " +
        "id(startNode(e)) AS startId, id(endNode(e)) AS endId, properties(e) AS edgeProps " +
        "ORDER BY e.jointPublicationCount DESC, coauthorId ASC LIMIT $limit"),
    TemplateId.T5_PATH_EDGES ->
      ("MATCH (a:Researcher)-[e:COAUTHORED_WITH]->(b:Researcher) WHERE id(e) IN $edgeIds " +
        "RETURN id(e) AS edgeId, id(a) AS startId, id(b) AS endId, properties(e) AS edgeProps " +
        "LIMIT $limit"),
    // Phase 14 retrieval repair: the metrics nodes are selected, ordered, and limited FIRST (by
    // `researcherId`, which equals the HAS_METRICS start node's ID under neptune-load-v2), and
    // only the at most `limit` survivors are expanded to their Researcher and projected; the
    // pre-repair text expanded and projected every metrics node of the window before sorting.
    TemplateId.T6_COMMUNITY_MEMBERS ->
      ("MATCH (m:ResearcherMetrics) " +
        "WHERE m.windowId = $windowId AND m.communityId = $communityId " +
        "WITH m ORDER BY m.researcherId ASC LIMIT $limit " +
        "MATCH (r:Researcher)-[:HAS_METRICS]->(m) " +
        "RETURN id(r) AS nodeId, properties(r) AS props, id(m) AS metricsId, " +
        "properties(m) AS metricsProps ORDER BY nodeId ASC LIMIT $limit"),
    TemplateId.T8_WORK_BY_ID ->
      "MATCH (w:Work) WHERE id(w) = $workId RETURN id(w) AS nodeId, properties(w) AS props LIMIT 1",
    TemplateId.T9_INSTITUTIONS_OF_RESEARCHER ->
      ("MATCH (r:Researcher)-[e:AFFILIATED_WITH]->(i:Institution) WHERE id(r) = $researcherId " +
        "RETURN id(i) AS institutionId, properties(i) AS institutionProps, id(e) AS edgeId, " +
        "id(startNode(e)) AS startId, id(endNode(e)) AS endId, properties(e) AS edgeProps " +
        "ORDER BY institutionId ASC LIMIT $limit"),
    TemplateId.GUARD_RESEARCHER_GRAPH_RUN_IDS ->
      ("MATCH (r:Researcher) WHERE r.graphRunId IS NOT NULL " +
        "RETURN DISTINCT r.graphRunId AS graphRunId LIMIT $limit")
  )

  /** T7 texts, one constant per allowlisted metric (ties: smaller researcher ID first). Phase 14
    * retrieval repair: the window's metrics nodes are ranked and limited first (top-k on one
    * property; ties by `researcherId`, which equals the HAS_METRICS start node's ID under
    * neptune-load-v2), then only the at most `limit` survivors are expanded to their Researcher and
    * projected; the final ORDER BY restates the rank order after the expansion.
    */
  val TopResearcherTexts: Map[RankMetric, String] = RankMetric.values.map { m =>
    m -> ("MATCH (m:ResearcherMetrics) " +
      s"WHERE m.windowId = $$windowId AND m.${m.property} IS NOT NULL " +
      s"WITH m ORDER BY m.${m.property} DESC, m.researcherId ASC LIMIT $$limit " +
      "MATCH (r:Researcher)-[:HAS_METRICS]->(m) " +
      s"RETURN id(r) AS nodeId, properties(r) AS props, id(m) AS metricsId, " +
      s"properties(m) AS metricsProps, m.${m.property} AS value " +
      "ORDER BY value DESC, nodeId ASC LIMIT $limit")
  }.toMap

  /** Every query text the adapter can send through openCypher. */
  def allCypherTexts: Set[String] = CypherTexts.values.toSet ++ TopResearcherTexts.values
