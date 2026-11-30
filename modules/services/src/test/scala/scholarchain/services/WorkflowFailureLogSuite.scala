package scholarchain.services

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets

import scholarchain.core.config.ServiceName
import scholarchain.services.app.{WorkflowFailure, WorkflowFailureCategory}
import scholarchain.services.http.JsonLog

/** Phase 14 audit fix, routed follow-up of work order step 2: the `workflow-failed` log line of
  * AUDIT_RECORD_INVALID names the failed rules and the sizes involved (the value-free text that
  * `QueryWorkflow.invalidAuditMessage` writes after its prefix); every other category logs no
  * detail, because its text may hold store messages or values.
  */
class WorkflowFailureLogSuite extends munit.FunSuite:
  import WorkflowFailureCategory.*

  /** The shape `QueryWorkflow.invalidAuditMessage` writes (window-2 failure, pre-fix). */
  private val auditInvalid =
    "audit record is invalid (1 rules): llmFailures: an abstention on LLM_PROVIDER_ERROR names " +
      "at least one failed provider request [sizes: evidenceIds 12, llmFailures 0, llmCalls 0, " +
      "tokenCounts 0; abstentionReasons LLM_PROVIDER_ERROR]"

  private def line(message: String): collection.mutable.Map[String, ujson.Value] =
    val buf = ByteArrayOutputStream()
    val log = JsonLog(ServiceName.QUERY_API, PrintStream(buf, true, StandardCharsets.UTF_8))
    val f = WorkflowFailure.classify(message)
    log.warn("trace-x", "workflow-failed", WorkflowFailure.logFields("qry-1", f, message, 7L)*)
    ujson.read(buf.toString(StandardCharsets.UTF_8).trim).obj

  test("AUDIT_RECORD_INVALID: the log line names the rule and the sizes in field detail") {
    val o = line(auditInvalid)
    assertEquals(o("cause").str, "AUDIT_RECORD_INVALID")
    assertEquals(o("error").str, "INTERNAL")
    val d = o("detail").str
    assert(d.startsWith("(1 rules): llmFailures: an abstention on LLM_PROVIDER_ERROR"), d)
    assert(d.contains("llmFailures 0") && d.contains("evidenceIds 12"), d)
    assert(!d.contains("audit record is invalid"), "the prefix is the cause, not repeated")
    assertEquals(
      o.keySet.toSet,
      Set(
        "ts",
        "level",
        "service",
        "event",
        "traceId",
        "queryId",
        "cause",
        "error",
        "latencyMs",
        "detail"
      )
    )
  }

  test("every other category logs no detail, even when its text carries store values") {
    val planted = "planted-store-value-91c2"
    Vector(
      s"workflow context is invalid: traceId: $planted" -> CONTEXT_INVALID,
      s"audit write is incomplete: QueryAuditWrite(None,Some(Failed($planted)),Vector())" ->
        AUDIT_WRITE_FAILED,
      s"audit write is incomplete: QueryAuditWrite(None,Some(Rejected(Vector($planted))),Vector())" ->
        AUDIT_WRITE_REJECTED,
      s"audit read-back failed: $planted" -> AUDIT_READBACK_FAILED,
      s"AnswerResponse: $planted" -> WORKFLOW_INTERNAL
    ).foreach { (msg, cat) =>
      val o = line(msg)
      assertEquals(o("cause").str, cat.toString)
      assert(!o.contains("detail"), cat.toString)
      assert(!o.values.exists(v => ujson.write(v).contains(planted)), cat.toString)
      assertEquals(WorkflowFailure.logDetail(cat, msg), None)
    }
  }

  test("the detail is bounded, has no control characters, and needs the exact prefix") {
    val long = "audit record is invalid (1 rules): x\n\u0007" + ("y" * 5000)
    val d = WorkflowFailure.logDetail(AUDIT_RECORD_INVALID, long).get
    assert(d.length <= WorkflowFailure.MaxDetailChars + 3, d.length.toString)
    assert(!d.exists(Character.isISOControl), d.take(80))
    assertEquals(WorkflowFailure.logDetail(AUDIT_RECORD_INVALID, null), None)
    assertEquals(WorkflowFailure.logDetail(AUDIT_RECORD_INVALID, "audit record is invalid"), None)
    assertEquals(WorkflowFailure.logDetail(AUDIT_RECORD_INVALID, "something else"), None)
  }
