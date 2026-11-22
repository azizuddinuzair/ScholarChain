package scholarchain.rag.runtime.plan

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{QueryOperation, QueryPlan}

/** Constraints of a query (the `constraints` object of the Phase 10 `POST /v1/query` request). */
final case class RequestConstraints(
    yearFrom: Option[Int],
    yearTo: Option[Int],
    topics: Vector[String],
    institutions: Vector[String],
    venues: Vector[String]
)

object RequestConstraints:
  val empty: RequestConstraints =
    RequestConstraints(None, None, Vector.empty, Vector.empty, Vector.empty)

/** Analysis shape (the `analysis` object of `POST /v1/query`), mapped onto query-plan-v3.
  *
  * The four include flags are copied to the plan's flags of the same name; retrieval then fetches
  * that secondary data for the plan's researchers (named researchers, and the RANK_RESEARCHERS
  * result set). `secondaryOrderings` are copied to the plan; when none is given and the plan ranks
  * researchers, includeTeamSize implies an ordering by MAXIMUM_COAUTHORS_ON_ONE_PAPER and
  * includeBridgeMetrics one by PARTICIPATION_COEFFICIENT (in that order, skipping the primary
  * metric). Orderings are sorts in code over retrieved values, never made by a model.
  *
  * Operations implied (see [[StructuredRequest.impliedOperations]]):
  *   - no named researcher and a `rankingMetric`: RANK_RESEARCHERS only (the flags apply to its
  *     result set; no separate BRIDGE_RANKING or MAX_TEAM_SIZE set is added);
  *   - no named researcher and no `rankingMetric`: includeBridgeMetrics adds BRIDGE_RANKING and
  *     includeTeamSize adds MAX_TEAM_SIZE (top k);
  *   - named researchers: includeTeamSize adds MAX_TEAM_SIZE, includeCommunities COMMUNITY_LOOKUP,
  *     and includePaths with exactly two researchers SHORTEST_PATH.
  *
  * @param secondaryOrderings
  *   allowlisted metrics ([[QueryPlan.SecondaryOrderingMetrics]]) that re-order the primary result
  *   set, highest value first; empty when not given.
  */
final case class AnalysisShape(
    rankingMetric: Option[CollaborationMetric],
    includeTeamSize: Boolean,
    includeBridgeMetrics: Boolean,
    includeCommunities: Boolean,
    includePaths: Boolean,
    secondaryOrderings: Vector[CollaborationMetric] = Vector.empty
)

object AnalysisShape:
  val empty: AnalysisShape = AnalysisShape(None, false, false, false, false, Vector.empty)

/** The structured part of a query request (what Phase 10 maps its REST model onto). Every field is
  * typed; the free-text `question` is the only input the planner LLM sees, and only when the
  * structured fields name no operation. Structured fields always win over LLM-proposed fields.
  *
  * @param operations
  *   explicit operations (allowlist only). When non-empty, or when the analysis shape yields
  *   operations, no LLM is called.
  * @param windowId
  *   an exact configured window ID; otherwise `constraints.yearFrom` / `yearTo` select one.
  * @param graphLimit
  *   `retrieval.graphLimit` of the request: the default `k` for operations that need one.
  */
final case class StructuredRequest(
    queryId: String,
    question: Option[String],
    operations: Vector[QueryOperation],
    researcherNames: Vector[String],
    researcherIds: Vector[String],
    windowId: Option[String],
    comparisonWindowIds: Vector[String],
    k: Option[Int],
    maxDepth: Option[Int],
    graphLimit: Option[Int],
    constraints: RequestConstraints,
    analysis: AnalysisShape
):
  /** True when any field besides the question was given. */
  def hasStructuredFields: Boolean =
    operations.nonEmpty || researcherNames.nonEmpty || researcherIds.nonEmpty ||
      windowId.isDefined || comparisonWindowIds.nonEmpty || k.isDefined || maxDepth.isDefined ||
      constraints != RequestConstraints.empty || analysis != AnalysisShape.empty

object StructuredRequest:
  /** Longest accepted question, in characters (a contract bound of the request). */
  val MaxQuestionChars: Int = 2000

  /** A request with only a question. */
  def question(queryId: String, text: String): StructuredRequest =
    StructuredRequest(
      queryId,
      Some(text),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      None,
      Vector.empty,
      None,
      None,
      None,
      RequestConstraints.empty,
      AnalysisShape.empty
    )

  /** Operations implied by the analysis shape (see [[AnalysisShape]]). */
  def impliedOperations(r: StructuredRequest): Vector[QueryOperation] =
    val n = r.researcherNames.size + r.researcherIds.size
    val a = r.analysis
    if n == 0 && a.rankingMetric.isDefined then Vector(QueryOperation.RANK_RESEARCHERS)
    else if n == 0 then
      Vector(
        Option.when(a.includeBridgeMetrics)(QueryOperation.BRIDGE_RANKING),
        Option.when(a.includeTeamSize)(QueryOperation.MAX_TEAM_SIZE)
      ).flatten
    else
      Vector(
        Option.when(a.includeTeamSize)(QueryOperation.MAX_TEAM_SIZE),
        Option.when(a.includeCommunities)(QueryOperation.COMMUNITY_LOOKUP),
        Option.when(a.includePaths && n == 2)(QueryOperation.SHORTEST_PATH)
      ).flatten

  /** Shape checks of the request itself (before planning). */
  def validate(r: StructuredRequest): Vector[String] =
    Vector(
      Option.when(r.queryId == null || !scholarchain.core.ids.IdFormats.Token.matches(r.queryId))(
        "queryId must be a token"
      ),
      Option.when(r.question.exists(q => q == null || q.isBlank))("question must not be blank"),
      Option.when(r.question.exists(q => q != null && q.length > MaxQuestionChars))(
        s"question must be at most $MaxQuestionChars characters"
      ),
      Option.when(r.researcherNames.size + r.researcherIds.size > QueryPlan.MaxResearchers)(
        s"at most ${QueryPlan.MaxResearchers} researchers"
      ),
      Option.when(r.operations.size > QueryPlan.MaxOperations)(
        s"at most ${QueryPlan.MaxOperations} operations"
      ),
      Option.when(r.graphLimit.exists(g => g < 1 || g > QueryPlan.MaxK))(
        s"graphLimit must be in [1, ${QueryPlan.MaxK}]"
      ),
      Option.when(
        r.analysis == null || r.analysis.secondaryOrderings == null ||
          r.analysis.secondaryOrderings.contains(null)
      )("analysis.secondaryOrderings must be a list of metrics"),
      Option.when(
        r.analysis != null && r.analysis.secondaryOrderings != null &&
          r.analysis.secondaryOrderings.size > QueryPlan.MaxSecondaryOrderingsBound
      )(s"at most ${QueryPlan.MaxSecondaryOrderingsBound} secondary orderings")
    ).flatten
