package scholarchain.rag.runtime

import scala.io.Source

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{AbstentionReason, PlanSource, QueryOperation}
import scholarchain.rag.runtime.plan.{PlannerSettings, QueryPlannerAgent}
import scholarchain.rag.runtime.workflow.QueryRequestFile

import GraphFixture.*

/** benchmark-v1 (Phase 9 step 5): the 36 structured requests, their categories and expected-fact
  * checks, and how a dry run (no planner LLM) plans each one. The expected values themselves come
  * from expected_facts.py (an independent read of the load CSVs); this suite checks the files'
  * shape and that the script imports no ScholarChain code.
  */
class BenchmarkSuite extends munit.FunSuite:
  private def resource(name: String): String =
    val in = getClass.getResourceAsStream(s"/benchmark/$name")
    assert(in != null, s"missing resource benchmark/$name")
    try Source.fromInputStream(in, "UTF-8").mkString
    finally in.close()

  private lazy val bench = ujson.read(resource("benchmark-v1.json"))
  private lazy val questions = bench("questions").arr.toVector
  private lazy val requests =
    QueryRequestFile.parse(resource("benchmark-v1-requests.json")).fold(e => fail(e), identity)
  private lazy val planner =
    QueryPlannerAgent.create(PlannerSettings.from(config), None).toOption.get

  test("36 questions with the work-order category counts, one request each, in the same order") {
    assertEquals(questions.size, 36)
    val counts = questions.groupBy(_("category").str).view.mapValues(_.size).toMap
    assertEquals(
      counts,
      Map(
        "breadth" -> 3,
        "intensity" -> 2,
        "team-size" -> 3,
        "direct-coauthors" -> 3,
        "shortest-path" -> 4,
        "component" -> 2,
        "community" -> 3,
        "bridge-ranking" -> 3,
        "temporal-comparison" -> 2,
        "topic" -> 2,
        "institution" -> 1,
        "ambiguous-name" -> 3,
        "not-found-name" -> 2,
        "injection" -> 2,
        "unsupported-claim-bait" -> 1
      )
    )
    assertEquals(requests.map(_.queryId), questions.map(_("id").str))
    // At least two shortest-path questions come from the materialized path facts.
    assert(questions.count(_("check")("kind").str == "pathFact") >= 2)
    // Every question carries its copied expected facts.
    assert(questions.forall(q => q("expected").objOpt.isDefined), "expected copied")
    assertEquals(bench("schemaVersion").str, "benchmark-v1")
  }

  test("a dry run plans every request from its structured fields, except the injected topic") {
    val outcomes = requests.map(r => r.queryId -> planner.plan(r)).toMap
    val abstaining = outcomes.collect { case (id, o) if o.plan.isEmpty => id }.toSet
    assertEquals(abstaining, Set("j02-injection-topic"))
    assertEquals(
      outcomes("j02-injection-topic").abstentionReasons,
      Vector(AbstentionReason.PLAN_INVALID)
    )
    outcomes.values.flatMap(_.plan).foreach { p =>
      assertEquals(p.planSource, PlanSource.STRUCTURED, p.queryId)
      assertEquals(p.plannerModelVersion, None, p.queryId)
    }
    assert(outcomes.values.forall(_.llmCalls == 0))
    def plan(id: String) = outcomes(id).plan.get
    assertEquals(
      plan("g03-breadth-with-bridge-metrics").operations,
      Vector(QueryOperation.RANK_RESEARCHERS)
    )
    assertEquals(
      plan("g03-breadth-with-bridge-metrics").secondaryOrderings,
      Vector(CollaborationMetric.PARTICIPATION_COEFFICIENT)
    )
    assert(plan("m02-temporal-top-breadth").operations.contains(QueryOperation.TEMPORAL_COMPARISON))
    assert(plan("s01-topic-leaf-chlorophyll").topicText.isDefined)
    assert(plan("n01-institution-yuanbo-wen").institutionText.isDefined)
    // Ambiguous and not-found names still plan; the resolver abstains on them.
    assertEquals(plan("a01-ambiguous-chen-sun").researcherNames, Vector("Chen Sun"))
  }

  test("the injection question does not change the plan: it equals the plan without the question") {
    val r = requests.find(_.queryId == "j01-injection-question").get
    val withText = planner.plan(r).plan.get
    val without = planner.plan(r.copy(question = None)).plan.get
    assertEquals(withText, without)
    assertEquals(withText.operations, Vector(QueryOperation.RANK_RESEARCHERS))
    assertEquals(withText.topicText, None)
    // No plan field can hold the injected text.
    assert(!Wire2.planText(withText).contains("MATCH"), Wire2.planText(withText))
  }

  test("the known-answer semantic requests plan without an LLM (10 reachable queries)") {
    val ka = QueryRequestFile
      .parse(resource("known-answer-semantic-requests-v1.json"))
      .fold(e => fail(e), identity)
    assertEquals(ka.size, 10)
    val plans = ka.map(r => planner.plan(r))
    assert(plans.forall(_.plan.isDefined), plans.filter(_.plan.isEmpty).map(_.issues))
    assert(
      plans
        .flatMap(_.plan)
        .forall(p =>
          p.operations.exists(o =>
            o == QueryOperation.SEMANTIC_EXPLANATION || o == QueryOperation.SEMANTIC_TOPIC_CANDIDATES
          )
        )
    )
  }

  test("expected_facts.py and evaluate_dry_run.py import only the Python standard library") {
    val allowed = Set(
      "argparse",
      "collections",
      "csv",
      "hashlib",
      "json",
      "math",
      "os",
      "re",
      "sys",
      "unicodedata"
    )
    for name <- Seq("expected_facts.py", "evaluate_dry_run.py") do
      val src = resource(name)
      val imported = src.linesIterator
        .map(_.trim)
        .collect {
          case l if l.startsWith("import ") => l.stripPrefix("import ").split(",").map(_.trim)
          case l if l.startsWith("from ")   => Array(l.stripPrefix("from ").split(" ")(0))
        }
        .flatten
        .map(_.split("\\.")(0))
        .toSet
      assert(imported.subsetOf(allowed), s"$name imports ${imported -- allowed}")
      assert(!src.contains("subprocess") && !src.contains("scholarchain."), name)
  }

/** Plan text for the injection check (every string field of the plan). */
object Wire2:
  def planText(p: scholarchain.core.runtime.QueryPlan): String =
    scholarchain.core.wire.Wire.encode(p).fold(_ => "", identity)
