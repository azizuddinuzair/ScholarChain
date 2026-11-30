package scholarchain.rag.runtime

import java.nio.file.{Files, Path}

import scholarchain.core.config.{JitterMode, RetryPolicy}
import scholarchain.core.runtime.{
  AbstentionReason,
  LlmCallStatus,
  QueryAuditRecord,
  QueryEvidenceType,
  QueryOperation,
  WorkflowContext
}
import scholarchain.rag.runtime.llm.{
  GuardedLlm,
  LlmClient,
  LlmFailure,
  LlmGuardSettings,
  LlmSpendLedger
}
import scholarchain.rag.runtime.plan.{AnalysisShape, RequestConstraints, StructuredRequest}
import scholarchain.rag.runtime.retrieval.StageFailurePolicy
import scholarchain.rag.runtime.workflow.{QueryWorkflow, QueryWorkflowBuilder, WorkflowResult}
import scholarchain.storage.Retrier
import scholarchain.storage.graph.*
import scholarchain.storage.keyvalue.{InMemoryDynamoBackend, KeyValueTables}

import GraphFixture.*

/** Phase 14 audit fix, step 1 (diagnosis): AUDIT_RECORD_INVALID in AWS mode, window 2.
  *
  * Window 2 facts: every live structured query (t01, d01) ran its graph, vector, and text reads and
  * one Bedrock synthesis call (about 11 s), then failed with `workflow-failed
  * cause=AUDIT_RECORD_INVALID`. The service `/metrics` after both queries showed `llm.enabled:
  * true, calls: 0, inputTokens: 0, costUsd: 0` (target/smoke/20261130T002030Z/metrics-after.json):
  * the spend ledger held NO line, although a provider call was made for each query. So every
  * `LlmSpendLedger.append` failed in the ECS task.
  *
  * The chain this suite reproduces offline, with the AWS-mode composition (live Neptune adapter
  * over the HTTPS fake, the DynamoDB code path of the audit store over the in-memory DynamoDB
  * backend, a traced query-audit-v5 run) and a guarded LLM whose ledger file cannot be written:
  *
  *   1. `GuardedLlm.call` gets the provider reply, then `record` fails (ledger write), so it
  *      returns `LlmFailure.Permanent("LLM ledger write failed: ...")`.
  *   1. `AnswerSynthesisAgent.draft` maps Permanent to LLM_PROVIDER_ERROR.
  *   1. `QueryWorkflow.llmFailures` reads failures only from ledger lines; there is none.
  *   1. `QueryAuditRecord.validate` (core, Audit.scala, rule `llmFailures`: "an abstention on
  *      LLM_PROVIDER_ERROR names at least one failed provider request") rejects the record.
  *   1. `QueryWorkflow.writeAudit` returns Left("audit record is invalid: ..."), which the service
  *      classifies as AUDIT_RECORD_INVALID (HTTP 500). The DynamoDB store is never reached.
  *
  * The two `ledger write fails` tests FAIL on the current code (step 1 deliverable) and pass once
  * the owner fixes the root cause (step 2): a query whose LLM spend could not be recorded must not
  * produce an invalid audit; it fails closed (no claim shown) with an audit record that validates
  * and reads back through the DynamoDB code path. The control test shows that the same AWS-mode
  * composition with a writable ledger audits a live-LLM answer through DynamoDB without error.
  *
  * Step 2 (fix): the ledger accounts an unwritten line in memory, the guard stops the run and
  * withholds the reply (LLM_CAP_REACHED, the note names the exception class), a provider failure
  * keeps LLM_PROVIDER_ERROR with its in-memory failure line, later calls are refused before they
  * are sent, and an invalid audit is reported by field and rule with list sizes, never values.
  */
class AwsAuditFailureSuite extends munit.FunSuite:
  private val WindowTwoTrace = "58446b3b14a84988a3ee81e1fd80520c"

  private def traced: WorkflowContext =
    WorkflowContext.traced(WindowTwoTrace).fold(e => fail(e), identity)

  /** A ledger path that cannot be written: its parent is a regular file, so the first append fails
    * in `Files.createDirectories` (the way a non-writable runtime output root fails in the task),
    * while `LlmSpendLedger.open` still succeeds (an absent file is an empty ledger), exactly as the
    * service starts in ECS with readyz ok.
    */
  private def unwritableLedgerPath(): Path =
    val blocker = tempDir("aws-audit-ledger").resolve("not-a-directory")
    Files.writeString(blocker, "a regular file where the ledger directory should be\n")
    blocker.resolve("service-llm").resolve("llm-spend-ledger.jsonl")

  private def guarded(client: LlmClient, ledgerPath: Path): GuardedLlm =
    val s = LlmGuardSettings.from(config).fold(e => fail(e), identity)
    val ledger =
      LlmSpendLedger.open(ledgerPath, "svc-query-api-test", s.prices).fold(e => fail(e), identity)
    GuardedLlm(client, s, ledger, Clocks.fixedInstant, () => 0L, _ => ())

  final case class Composition(
      workflow: QueryWorkflow,
      llm: GuardedLlm,
      tables: KeyValueTables,
      backend: InMemoryDynamoBackend
  )

  /** The AWS-mode composition: Neptune adapter over the HTTPS fake, the DynamoDB audit code path
    * over the in-memory backend, the live (LLM) workflow.
    */
  private def aws(llm: GuardedLlm): Composition =
    val neptune = NeptuneGraphStore(
      NeptuneHttpsFake(GraphFixture.graph()),
      GraphTemplates(config.storage.neptune),
      Retrier(RetryPolicy(1, 0L, 0L, JitterMode.NONE), _ => (), () => 0.0),
      None
    )
    val (tables, backend) =
      KeyValueTables.inMemory(config.storage.dynamodb, RetryPolicy(1, 0L, 0L, JitterMode.NONE))
    val wf = QueryWorkflowBuilder
      .build(
        config,
        neptune,
        Run,
        None,
        Some(llm),
        tables.queryAudit,
        None,
        Clocks.fixedInstant,
        () => 0L,
        StageFailurePolicy.default.copy(log = _ => ())
      )
      .fold(e => fail(e), identity)
    Composition(wf, llm, tables, backend)

  private def req(
      queryId: String,
      op: QueryOperation,
      names: Vector[String] = Vector.empty,
      ids: Vector[String] = Vector.empty,
      k: Option[Int] = None
  ): StructuredRequest =
    StructuredRequest(
      queryId,
      Some("Who are this researcher's most frequent coauthors?"),
      Vector(op),
      names,
      ids,
      Some(All),
      Vector.empty,
      k,
      None,
      None,
      RequestConstraints.empty,
      AnalysisShape.empty
    )

  /** The window-2 smoke shapes on fixture researchers (structured, so no planner call). */
  private val d01 =
    req("qry-aws-audit-d01", QueryOperation.DIRECT_COAUTHORS, Vector("Ada Lovelace"), k = Some(10))
  private val t01 = req("qry-aws-audit-t01", QueryOperation.MAX_TEAM_SIZE, Vector("Ada Lovelace"))

  /** A schema-valid draft with no claim (with an unwritable ledger the reply is never used). */
  private def emptyDraftClient(): FunctionLlmClient =
    FunctionLlmClient(_ => Right(WorkflowFixture.draftJson(Nil)))

  /** The query must be audited (Right), its audit valid and read back through the DynamoDB code
    * path, and the answer must fail closed: no claim shown when the LLM spend was not recorded.
    */
  private def assertAuditedFailClosed(c: Composition, r: StructuredRequest): WorkflowResult =
    val res = c.workflow.answer(r, traced) match
      case Left(e)  => fail(s"workflow Left (services: AUDIT_RECORD_INVALID, HTTP 500): $e")
      case Right(x) => x
    assertEquals(QueryAuditRecord.validate(res.audit), Vector.empty)
    assertEquals(res.audit.traceId, Some(WindowTwoTrace))
    val stored =
      c.tables.queryAudit.readQuery(r.queryId).fold(e => fail(e.mkString("; ")), identity)
    assertEquals(stored.map(_.audit), Some(res.audit))
    assert(res.response.abstained, res.response.abstentionReasons)
    assertEquals(res.response.verifiedClaims, Vector.empty)
    res

  test("ledger write fails after the provider call, d01 shape: audited, fails closed, no 500") {
    val client = emptyDraftClient()
    val path = unwritableLedgerPath()
    val c = aws(guarded(client, path))
    val res = assertAuditedFailClosed(c, d01)
    // The provider was called once (the window-2 Bedrock call), yet nothing reached the ledger
    // file. Step 2: the spend is accounted in memory, so the caps and the audit see it.
    assertEquals(client.requests.map(_.stage), Vector("synthesis"))
    assert(!Files.exists(path), "nothing reached the ledger file")
    assertEquals(c.llm.ledger.lines.size, 1)
    assertEquals(c.llm.ledger.unpersistedLines, 1)
    assertEquals(c.llm.ledger.cumulativeCalls, 1L)
    assert(c.llm.ledger.writeFailure.isDefined)
    assert(
      res.bundle.exists(_.graphEvidence.exists(_.evidenceType == QueryEvidenceType.COAUTHOR_EDGE)),
      "the graph reads produced coauthor evidence, as in window 2"
    )
    // The withheld reply is not a provider error: the run is stopped (LLM_CAP_REACHED), the audit
    // records the sent request and its tokens, and the note names the exception class only.
    val reasons = res.response.abstentionReasons
    assert(reasons.contains(AbstentionReason.LLM_CAP_REACHED), reasons)
    assert(!reasons.contains(AbstentionReason.LLM_PROVIDER_ERROR), reasons)
    assertEquals(
      res.audit.llmCalls.map(o => (o.stage, o.status)),
      Vector(("synthesis", LlmCallStatus.SUCCEEDED))
    )
    assertEquals(res.audit.tokenCounts.find(_.stage == "synthesis").map(_.calls), Some(1))
    val note = res.response.uncertaintyNotes
      .find(_.contains("could not be recorded"))
      .getOrElse(fail(res.response.uncertaintyNotes.toString))
    assert(note.contains(c.llm.ledger.writeFailure.get), note)
    assert(!note.contains(path.toString) && !note.contains("not-a-directory"), note)
    assert(c.llm.stoppedReason.exists(_.contains("spend ledger could not be written")))
  }

  test("ledger write fails after the provider call, t01 shape: audited, fails closed, no 500") {
    val client = emptyDraftClient()
    val c = aws(guarded(client, unwritableLedgerPath()))
    assertAuditedFailClosed(c, t01)
    assertEquals(client.requests.map(_.stage), Vector("synthesis"))
  }

  test("after a ledger write failure the next query sends nothing and is still audited") {
    val client = emptyDraftClient()
    val c = aws(guarded(client, unwritableLedgerPath()))
    assertAuditedFailClosed(c, d01)
    val second = assertAuditedFailClosed(c, t01)
    // No second unrecorded spend: the refused call was never sent.
    assertEquals(client.requests.size, 1)
    assertEquals(
      second.audit.llmCalls.map(o => (o.stage, o.status)),
      Vector(("synthesis", LlmCallStatus.REFUSED_BY_CAP))
    )
    assertEquals(c.llm.ledger.cumulativeCalls, 1L)
    assertEquals(c.llm.ledger.unpersistedLines, 2)
  }

  test("a provider failure with an unwritable ledger keeps LLM_PROVIDER_ERROR and names it") {
    val client = FunctionLlmClient(_ => Left(LlmFailure.Permanent("provider said no", None)))
    val c = aws(guarded(client, unwritableLedgerPath()))
    val res = assertAuditedFailClosed(c, d01)
    assert(res.response.abstentionReasons.contains(AbstentionReason.LLM_PROVIDER_ERROR))
    assertEquals(
      res.audit.llmFailures.map(f => (f.stage, f.status)),
      Vector(("synthesis", LlmCallStatus.PERMANENT_FAILURE))
    )
    assert(c.llm.stoppedReason.isDefined, "the run stops when spend cannot be written")
  }

  test("planner call with an unwritable ledger: a valid unplanned audit, no 500") {
    // The planner's reply (a draft, not a plan) is malformed; its retry is refused by the stop.
    val client = emptyDraftClient()
    val c = aws(guarded(client, unwritableLedgerPath()))
    val r = StructuredRequest(
      "qry-aws-audit-plan",
      Some("Who bridges communities?"),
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
    val res = assertAuditedFailClosed(c, r)
    assert(!res.audit.isPlanned)
    assertEquals(client.requests.size, 1)
    assert(res.response.abstentionReasons.contains(AbstentionReason.LLM_CAP_REACHED))
  }

  test("an invalid audit is reported by field and rule with sizes, never values") {
    val client = emptyDraftClient()
    val c = aws(guarded(client, tempDir("aws-audit-msg").resolve("llm-spend-ledger.jsonl")))
    val ok = c.workflow.answer(d01.copy(queryId = "qry-aws-audit-msg"), traced) match
      case Left(e)  => fail(e)
      case Right(x) => x
    val secretish = "researcher-value-that-must-not-be-logged"
    val bad = ok.audit.copy(
      resolvedResearcherIds = Vector(secretish),
      abstentionReasons = Vector(AbstentionReason.LLM_PROVIDER_ERROR),
      abstained = true,
      llmFailures = Vector.empty
    )
    val es = QueryAuditRecord.validate(bad)
    assert(es.nonEmpty)
    val m = QueryWorkflow.invalidAuditMessage(bad, es)
    assert(m.startsWith("audit record is invalid"), m)
    assert(m.contains("llmFailures: an abstention on LLM_PROVIDER_ERROR"), m)
    assert(m.contains("resolvedResearcherIds"), m)
    assert(m.contains("llmFailures 0") && m.contains("abstentionReasons LLM_PROVIDER_ERROR"), m)
    assert(!m.contains(secretish), m)
    assert(!m.contains(WindowTwoTrace) && !m.contains(ok.audit.answerHash), m)
  }

  test("control: writable ledger, same composition, the live answer is audited through DynamoDB") {
    val client = emptyDraftClient()
    val c = aws(guarded(client, tempDir("aws-audit-ok").resolve("llm-spend-ledger.jsonl")))
    val res = c.workflow.answer(d01.copy(queryId = "qry-aws-audit-ok"), traced) match
      case Left(e)  => fail(s"workflow Left: $e")
      case Right(r) => r
    assertEquals(QueryAuditRecord.validate(res.audit), Vector.empty)
    assertEquals(c.llm.ledger.lines.size, client.requests.size)
    assert(res.audit.llmCalls.nonEmpty, "the sent request is in the audit's llmCalls")
    assert(!res.response.abstentionReasons.contains(AbstentionReason.LLM_PROVIDER_ERROR))
    val stored =
      c.tables.queryAudit.readQuery("qry-aws-audit-ok").fold(e => fail(e.mkString("; ")), identity)
    assertEquals(stored.map(_.audit), Some(res.audit))
  }
