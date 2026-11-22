package scholarchain.rag.runtime

import java.nio.file.Files

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{AnswerResponse, QueryOperation, QueryRequestHash, QuestionHash}
import scholarchain.core.storage.QueryAuditContract
import scholarchain.core.wire.Wire
import scholarchain.rag.runtime.workflow.*

import GraphFixture.*
import WorkflowFixture.*

/** QueryMain arguments, the query-requests-v1 question file, and the runner's outputs and stop rule
  * (no real data, no network).
  */
class QueryMainSuite extends munit.FunSuite:
  test("--run requires both caps; --dry-run takes none; exactly one mode") {
    val ok = QueryMainArgs.parse(Seq("--dry-run", "--question-file", "q.json")).toOption.get
    assertEquals((ok.mode, ok.semantic, ok.capDollars), (QueryMode.DRY_RUN, true, None))
    val run = QueryMainArgs
      .parse(Seq("--run", "--cap-dollars", "0.5", "--cap-calls", "20", "--question-file", "q.json"))
      .toOption
      .get
    assertEquals((run.mode, run.capDollars, run.capCalls), (QueryMode.RUN, Some(0.5), Some(20)))
    def bad(args: String*) = assert(QueryMainArgs.parse(args).isLeft, args)
    bad("--run", "--question-file", "q.json")
    bad("--run", "--cap-dollars", "0.5", "--question-file", "q.json")
    bad("--dry-run", "--cap-calls", "3", "--question-file", "q.json")
    bad("--dry-run", "--run", "--question-file", "q.json")
    bad("--question-file", "q.json")
    bad("--dry-run")
    bad("--dry-run", "--question-file", "q.json", "--execute", "MATCH (n) DELETE n")
    bad("--dry-run", "--question-file", "q.json", "--run-label", "../escape")
    bad("--dry-run", "--dry-run", "--question-file", "q.json")
    assertEquals(
      QueryMainArgs
        .parse(Seq("--dry-run", "--no-semantic", "--question-file", "q"))
        .map(_.semantic),
      Right(false)
    )
  }

  private val specFile = ujson.write(
    ujson.Obj(
      "schemaVersion" -> "query-requests-v1",
      "requests" -> ujson.Arr(
        ujson.Obj(
          "queryId" -> "q-spec",
          "question" -> "Who are the broadest collaborators in distributed systems since 2015?",
          "constraints" -> ujson
            .Obj("yearFrom" -> 2015, "topics" -> ujson.Arr("distributed systems")),
          "analysis" -> ujson.Obj(
            "rankingMetric" -> "DISTINCT_COAUTHOR_COUNT",
            "includeTeamSize" -> true,
            "includeBridgeMetrics" -> true,
            "includeCommunities" -> true,
            "includePaths" -> true
          ),
          "k" -> 10
        ),
        ujson.Obj(
          "queryId" -> "q-path",
          "operations" -> ujson.Arr("SHORTEST_PATH"),
          "researcherNames" -> ujson.Arr("Ada Lovelace", "Alan Turing"),
          "windowId" -> "all-years"
        )
      )
    )
  )

  test("the question file maps onto structured requests, strictly") {
    val reqs = QueryRequestFile.parse(specFile).toOption.get
    assertEquals(reqs.map(_.queryId), Vector("q-spec", "q-path"))
    val s = reqs.head
    assertEquals(s.constraints.yearFrom, Some(2015))
    assertEquals(s.constraints.topics, Vector("distributed systems"))
    assertEquals(s.analysis.rankingMetric, Some(CollaborationMetric.DISTINCT_COAUTHOR_COUNT))
    assert(s.analysis.includeTeamSize && s.analysis.includePaths)
    assertEquals(reqs(1).operations, Vector(QueryOperation.SHORTEST_PATH))
    def bad(f: ujson.Value => Unit) =
      val j = ujson.read(specFile)
      f(j)
      assert(QueryRequestFile.parse(ujson.write(j)).isLeft, ujson.write(j))
    bad(j => j("requests")(0)("cypher") = "MATCH (n) DETACH DELETE n")
    bad(j => j("requests")(1)("operations") = ujson.Arr("DELETE_ALL"))
    bad(j => j("requests")(0)("analysis")("rankingMetric") = "citations")
    bad(j => j("requests")(1)("queryId") = "q-spec")
    bad(j => j("schemaVersion") = "query-requests-v0")
    bad(j => j("requests")(0)("k") = "ten")
    bad(j => j("requests") = ujson.Arr())
    assert(QueryRequestFile.parse("not json").isLeft)
  }

  private def file(reqs: Seq[ujson.Value]): String =
    ujson.write(
      ujson.Obj("schemaVersion" -> "query-requests-v1", "requests" -> ujson.Arr.from(reqs))
    )

  test("toJson is the inverse of the question-file parser and has a frozen full form") {
    val reqs = QueryRequestFile.parse(specFile).toOption.get
    // Round trip: parse(toJson(r)) == r for every request.
    assertEquals(QueryRequestFile.parse(file(reqs.map(QueryRequestFile.toJson))), Right(reqs))
    // Frozen canonical form of the second request (hand-checkable: every key, sorted, defaults).
    val frozen =
      """{"analysis":{"includeBridgeMetrics":false,"includeCommunities":false,""" +
        """"includePaths":false,"includeTeamSize":false,"rankingMetric":null,""" +
        """"secondaryOrderings":[]},"comparisonWindowIds":[],"constraints":{"institutions":[],""" +
        """"topics":[],"venues":[],"yearFrom":null,"yearTo":null},"graphLimit":null,"k":null,""" +
        """"maxDepth":null,"operations":["SHORTEST_PATH"],"queryId":"q-path","question":null,""" +
        """"researcherIds":[],"researcherNames":["Ada Lovelace","Alan Turing"],""" +
        """"windowId":"all-years"}"""
    assertEquals(
      QueryAuditContract.canonicalJson(ujson.write(QueryRequestFile.toJson(reqs(1)))),
      Right(frozen)
    )
    assertEquals(
      QueryRequestFile.requestHash(reqs(1)),
      QueryRequestHash.ofJson(frozen).toOption.get
    )
    // The sparse spelling in the file and the full spelling give the same request, so the same hash.
    val full = QueryRequestFile.parse(file(Seq(ujson.read(frozen)))).toOption.get
    assertEquals(full, Vector(reqs(1)))
    // Content changes the hash; the question hash is over the exact text.
    assertNotEquals(
      QueryRequestFile.requestHash(reqs(1).copy(windowId = Some("y2015-2026"))),
      QueryRequestFile.requestHash(reqs(1))
    )
    assertEquals(QueryRequestFile.questionHash(reqs(1)), None)
    assertEquals(
      QueryRequestFile.questionHash(reqs.head),
      Some(QuestionHash.of(reqs.head.question.get))
    )
    assertNotEquals(
      QueryRequestFile.questionHash(reqs.head.copy(question = reqs.head.question.map(_ + " "))),
      QueryRequestFile.questionHash(reqs.head)
    )
    // JVM nulls from a programmatic caller are written as null, never thrown on.
    val nulls = reqs(1).copy(question = null, operations = null, analysis = null)
    val j = QueryRequestFile.toJson(nulls)
    assertEquals(
      (j("question"), j("operations"), j("analysis")),
      (ujson.Null, ujson.Null, ujson.Null)
    )
    assert(QueryRequestFile.requestHash(nulls).startsWith("sha256:"))
    assertEquals(QueryRequestFile.questionHash(nulls), None)
  }

  test("the runner audits every answered request, including a planner abstention") {
    val s = setup(label = "runner-abstain")
    val window = ujson.Obj(
      "queryId" -> "q-win",
      "question" -> "Top collaborators of the early 1990s?",
      "constraints" -> ujson.Obj("yearFrom" -> 1990, "yearTo" -> 1995),
      "analysis" -> ujson.Obj("rankingMetric" -> "DISTINCT_COAUTHOR_COUNT"),
      "k" -> 3
    )
    val reqs = QueryRequestFile
      .parse(file(Seq(window, ujson.read(specFile)("requests")(1))))
      .toOption
      .get
    val out = tempDir("runner").resolve("run=abstain")
    val logs = scala.collection.mutable.ArrayBuffer.empty[String]
    val summary = QueryRunner.run(s.workflow, reqs, out, () => None, logs += _).toOption.get
    assertEquals(
      (summary.queries, summary.abstained, summary.audited, summary.failures),
      (2, 1, 2, Vector.empty)
    )
    assert(logs.exists(l => l.startsWith("q-win:") && l.contains("audit=written-unplanned")), logs)
    val stored = s.audit.queryAudit.readQuery("q-win").toOption.flatten.get
    assertEquals(stored.audit.queryPlan, None)
    assertEquals(stored.audit.requestHash, QueryRequestFile.requestHash(reqs.head))
  }

  test("the runner writes one validated answer per request and a summary; it stops on a reason") {
    val s = setup(label = "runner")
    val reqs = QueryRequestFile.parse(specFile).toOption.get
    val out = tempDir("runner").resolve("run=x")
    val logs = scala.collection.mutable.ArrayBuffer.empty[String]
    val summary = QueryRunner.run(s.workflow, reqs, out, () => None, logs += _).toOption.get
    assertEquals((summary.queries, summary.audited, summary.failures), (2, 2, Vector.empty))
    val lines = Files.readAllLines(out.resolve("answers.jsonl")).toArray.toVector.map(_.toString)
    assertEquals(lines.size, 2)
    val decoded = lines.map(l => Wire.decode[AnswerResponse](l).toOption.get)
    assertEquals(decoded.map(_.queryId), Vector("q-spec", "q-path"))
    assert(Files.exists(out.resolve("run-summary.json")))
    assert(QueryRunner.run(s.workflow, reqs, out, () => None, _ => ()).isLeft, "no reuse")
    // A stop reason after the first query ends the run before the second.
    val s2 = setup(label = "runner-stop")
    val out2 = tempDir("runner").resolve("run=y")
    val stopped = QueryRunner.run(s2.workflow, reqs, out2, () => Some("cap"), _ => ()).toOption.get
    assertEquals(stopped.stoppedReason, Some("cap"))
    assertEquals(Files.readAllLines(out2.resolve("answers.jsonl")).size, 1)
  }
