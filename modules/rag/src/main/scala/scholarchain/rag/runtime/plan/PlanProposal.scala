package scholarchain.rag.runtime.plan

import upickle.default.ReadWriter

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{QueryOperation, QueryPlan}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.WireContract
import scholarchain.rag.runtime.prompt.Prompts

/** The planner LLM output (plan-proposal-v2; JSON schema in
  * `prompts/schemas/plan-proposal-v2.schema.json`). Strict: unknown keys, missing keys, and
  * non-canonical values fail to decode (core `Wire.decode`), operations and metrics outside their
  * enums fail to decode, and every text must have the query-plan-v3 character form. A proposal is
  * only an input to the planner: windows are mapped, structured fields override it, and the
  * resulting [[QueryPlan]] is validated again.
  *
  * plan-proposal-v2 adds the query-plan-v3 analysis shape: `secondaryOrderings` (metric names of
  * [[QueryPlan.SecondaryOrderingMetrics]] only, distinct, never the primary metric) and the four
  * include flags. A proposal can name which metrics re-order the ranked set, but it cannot carry an
  * order: no field holds researcher IDs or positions, so an attempt to supply an order is an
  * unknown key or a non-metric value and fails to decode. The order itself is computed in code over
  * retrieved values (`SecondaryOrdering`).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class PlanProposal(
    schemaVersion: String,
    operations: Vector[QueryOperation],
    researcherNames: Vector[String],
    windowId: Option[String],
    yearFrom: Option[Int],
    yearTo: Option[Int],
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
    venueText: Option[String]
) derives ReadWriter

object PlanProposal:
  given WireContract[PlanProposal] =
    WireContract("PlanProposal", Prompts.PlanProposalSchemaVersion, false, validate)

  /** Field names, in schema order (a test compares them with the JSON schema's `required`). */
  val FieldNames: Vector[String] = Vector(
    "schemaVersion",
    "operations",
    "researcherNames",
    "windowId",
    "yearFrom",
    "yearTo",
    "comparisonWindowIds",
    "metric",
    "secondaryOrderings",
    "includeTeamSize",
    "includeBridgeMetrics",
    "includeCommunities",
    "includePaths",
    "k",
    "maxDepth",
    "topicText",
    "institutionText",
    "venueText"
  )

  def validate(p: PlanProposal): Vector[ValidationError] =
    val c = Checks("PlanProposal")
    c.schema(p.schemaVersion, Prompts.PlanProposalSchemaVersion)
    if p.operations == null || p.researcherNames == null || p.comparisonWindowIds == null ||
      p.secondaryOrderings == null
    then
      c.require(false, "operations", "lists must not be null")
      return c.result
    c.require(
      p.operations.nonEmpty && p.operations.size <= QueryPlan.MaxOperations,
      "operations",
      s"must list 1 to ${QueryPlan.MaxOperations} operations"
    )
    c.require(p.operations.distinct.size == p.operations.size, "operations", "must be distinct")
    c.require(
      p.researcherNames.size <= QueryPlan.MaxResearchers,
      "researcherNames",
      s"at most ${QueryPlan.MaxResearchers}"
    )
    p.researcherNames.zipWithIndex.foreach((n, i) =>
      c.require(
        n != null && QueryPlan.NameForm.matches(n) && n == n.trim,
        s"researcherNames[$i]",
        "must be a person name"
      )
    )
    (p.windowId.toVector ++ p.comparisonWindowIds).foreach(c.windowId("windowId", _))
    c.require(
      p.comparisonWindowIds.size <= QueryPlan.MaxOperations,
      "comparisonWindowIds",
      "at most 4"
    )
    Vector("yearFrom" -> p.yearFrom, "yearTo" -> p.yearTo).foreach((f, y) =>
      y.foreach(v => c.require(v >= 1000 && v <= 9999, f, "must be a four-digit year"))
    )
    val s = p.secondaryOrderings
    c.require(!s.contains(null), "secondaryOrderings", "must not contain null")
    s.zipWithIndex.foreach((m, i) =>
      c.require(
        m == null || QueryPlan.SecondaryOrderingMetrics.contains(m),
        s"secondaryOrderings[$i]",
        s"$m is not an allowlisted secondary-ordering metric"
      )
    )
    c.require(s.distinct.size == s.size, "secondaryOrderings", "must be distinct")
    c.require(
      s.size <= QueryPlan.MaxSecondaryOrderingsBound,
      "secondaryOrderings",
      s"at most ${QueryPlan.MaxSecondaryOrderingsBound}"
    )
    c.require(
      p.metric.forall(m => !s.contains(m)),
      "secondaryOrderings",
      "must not repeat the primary metric"
    )
    p.k.foreach(k =>
      c.require(k >= 1 && k <= QueryPlan.MaxK, "k", s"must be in [1, ${QueryPlan.MaxK}]")
    )
    p.maxDepth.foreach(d =>
      c.require(d >= 1 && d <= QueryPlan.MaxPathDepth, "maxDepth", "must be in [1, 6]")
    )
    Vector(
      "topicText" -> p.topicText,
      "institutionText" -> p.institutionText,
      "venueText" -> p.venueText
    )
      .foreach((f, v) =>
        v.foreach(t =>
          c.require(
            t != null && QueryPlan.ConstraintTextForm.matches(t) && t == t.trim,
            f,
            "must be a short constraint text"
          )
        )
      )
    c.result
