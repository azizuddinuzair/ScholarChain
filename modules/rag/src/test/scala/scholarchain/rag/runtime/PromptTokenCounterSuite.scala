package scholarchain.rag.runtime

import java.nio.file.Files

import scholarchain.core.runtime.{LlmCallStatus, LlmOperation}
import scholarchain.rag.runtime.answer.{AnswerSynthesisAgent, SynthesisSettings}
import scholarchain.core.config.LlmProvider
import scholarchain.rag.runtime.llm.{
  LlmClient,
  LlmFailure,
  LlmRequest,
  LlmResponse,
  ScriptedLlmClient
}
import scholarchain.rag.runtime.plan.{PlannerSettings, QueryPlannerAgent}
import scholarchain.rag.runtime.workflow.*

import GraphFixture.*
import WorkflowFixture.*

/** The step 5 token counter: only the free token-counting endpoint, never a MESSAGES request, and
  * every count in the ledger at $0 (no real data, no network).
  */
class PromptTokenCounterSuite extends munit.FunSuite:
  private val spec = ujson.read(
    """{"schemaVersion":"query-requests-v1","requests":[
      |{"queryId":"q-path","question":"How is Ada connected to Alan?",
      | "operations":["SHORTEST_PATH"],"researcherNames":["Ada Lovelace","Alan Turing"],
      | "windowId":"all-years"},
      |{"queryId":"q-win","question":"Top collaborators of the early 1990s?",
      | "constraints":{"yearFrom":1990,"yearTo":1995},
      | "analysis":{"rankingMetric":"DISTINCT_COAUTHOR_COUNT"},"k":3}]}""".stripMargin
  )

  /** A provider whose token counting always fails and which records any MESSAGES send. */
  private final class FailingCounter extends LlmClient:
    val provider: LlmProvider = LlmProvider.FAKE
    val model: String = "failing-counter"
    var requests: Vector[LlmRequest] = Vector.empty
    def send(request: LlmRequest): Either[LlmFailure, LlmResponse] =
      requests :+= request
      Left(LlmFailure.Permanent("send must not be called"))
    def countTokens(request: LlmRequest): Either[LlmFailure, Long] =
      Left(LlmFailure.Permanent("HTTP 401 (redacted)"))

  private def counterWith(client: LlmClient, maxFailures: Int = 2) =
    val g = guarded(client)
    val synth = AnswerSynthesisAgent.create(SynthesisSettings.from(config), g).toOption.get
    val planner = QueryPlannerAgent.create(PlannerSettings.from(config), Some(g)).toOption.get
    val out = tempDir("counts").resolve("token-counts.jsonl")
    (PromptTokenCounter(g, synth, planner.systemText, out, maxFailures), g, out)

  test("dry-run results are counted with count_tokens only; no MESSAGES request is sent") {
    val s = setup(label = "count-tokens")
    val reqs = QueryRequestFile.parse(ujson.write(spec)).toOption.get
    // No scripted reply exists: any MESSAGES send would fail and show up in client.requests.
    val client = ScriptedLlmClient(Vector.empty)
    val (counter, g, out) = counterWith(client)
    val fixed = counter.countPrompts()
    assertEquals(fixed.map(_.stage), Vector("synthesis-system", "planner-system"))
    val dir = tempDir("count-run").resolve("run=c")
    val summary = QueryRunner
      .run(s.workflow, reqs, dir, () => None, _ => (), r => counter.countResult(r))
      .toOption
      .get
    assertEquals((summary.queries, summary.abstained), (2, 1))
    assertEquals(client.requests, Vector.empty, "no MESSAGES request")
    // The path query synthesized (counted); the window abstention did not.
    val synth = counter.all.filter(_.stage == "synthesis")
    assertEquals(synth.flatMap(_.queryId), Vector("q-path"))
    val c = synth.head
    // The fake counts chars / 4; the count is of the exact prompt a live call would send.
    assertEquals(c.countedInputTokens, Some(math.max(1L, c.promptChars / 4L)))
    assertEquals(c.charsPer35Estimate, math.ceil(c.promptChars / 3.5).toLong)
    assert(c.bundleEstimatedTokens.exists(_ > 0))
    // Ledger: COUNT_TOKENS lines only, $0, the call cap untouched.
    val lines = g.ledger.lines
    assertEquals(lines.size, 3)
    assert(lines.forall(l => l.operation == LlmOperation.COUNT_TOKENS), lines)
    assert(lines.forall(l => l.costUsd == 0.0 && l.status == LlmCallStatus.SUCCEEDED), lines)
    assertEquals((g.ledger.cumulativeCalls, g.ledger.cumulativeCostUsd), (0L, 0.0))
    // One JSON line per count.
    assertEquals(Files.readAllLines(out).size, 3)
  }

  test("the counted request is exactly the synthesis request built from the dry-run input") {
    val s = setup(label = "count-exact")
    val req = QueryRequestFile.parse(ujson.write(spec)).toOption.get.head
    val r = s.workflow.answer(req).toOption.get
    val in = r.synthesisInput.get
    assertEquals(in.bundle, r.bundle.get)
    val client = ScriptedLlmClient(Vector.empty)
    val (counter, g, _) = counterWith(client)
    val synth = AnswerSynthesisAgent.create(SynthesisSettings.from(config), g).toOption.get
    val p = counter.countResult(r).get
    assertEquals(p.promptChars, synth.request(in, retry = false).promptChars)
  }

  test("count failures are recorded and counting stops after maxFailures") {
    val s = setup(label = "count-fail")
    val failing = FailingCounter()
    val (counter, g, _) = counterWith(failing, maxFailures = 1)
    val fixed = counter.countPrompts()
    assertEquals(fixed.map(_.countedInputTokens), Vector(None, None))
    assert(fixed.head.failure.exists(_.contains("401")))
    assert(fixed(1).failure.exists(_.contains("earlier count failures")))
    val req = QueryRequestFile.parse(ujson.write(spec)).toOption.get.head
    val p = counter.countResult(s.workflow.answer(req).toOption.get).get
    assertEquals(p.countedInputTokens, None)
    assertEquals(failing.requests, Vector.empty)
    assertEquals(g.ledger.lines, Vector.empty, "failed counts write no ledger line")
  }

  test("--count-tokens is a dry-run option only") {
    val ok = QueryMainArgs
      .parse(Seq("--dry-run", "--count-tokens", "--question-file", "q.json"))
      .toOption
      .get
    assert(ok.countTokens)
    assert(!QueryMainArgs.parse(Seq("--dry-run", "--question-file", "q")).toOption.get.countTokens)
    assert(
      QueryMainArgs
        .parse(
          Seq("--run", "--cap-dollars", "1", "--cap-calls", "2", "--count-tokens") ++
            Seq("--question-file", "q")
        )
        .isLeft
    )
  }
