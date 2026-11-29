package scholarchain.core

import scala.io.Source

import scholarchain.core.RuntimeTestData.*
import scholarchain.core.SemanticTestData.*
import scholarchain.core.TestData.*
import scholarchain.core.config.{LlmPrices, PriceTier, TierPrice}
import scholarchain.core.ids.{EvidenceBundleId, EvidenceId, TextHash}
import scholarchain.core.model.*
import scholarchain.core.runtime.*
import scholarchain.core.storage.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.wire.{SchemaVersions, Wire, WireContract}

/** Phase 9 runtime contracts: query-plan-v3, resolution-result-v1, query-evidence-v1,
  * query-evidence-bundle-v1, answer-draft-v1, answer-claim-v2, answer-response-v2, query-audit-v3,
  * llm-spend-ledger-v2 (with LlmFailureDetail), vector-subset-v1, and s3-vectors-metadata-v2 with
  * the v1-to-v2 conversion.
  */
class RuntimeContractsSuite extends munit.FunSuite:

  private def fixture(name: String): String =
    val stream = getClass.getResourceAsStream(s"/wire/$name")
    assert(stream != null, s"missing test resource /wire/$name")
    val src = Source.fromInputStream(stream, "UTF-8")
    try src.mkString
    finally src.close()

  /** Frozen fixture: decoding gives the sample, and encoding the sample gives the fixture. */
  private def frozen[T](name: String, value: T)(using c: WireContract[T]): Unit =
    val text = fixture(name)
    assertEquals(Wire.decode[T](text), Right(value), s"decode $name")
    val encoded = Wire.encode(value).fold(es => fail(es.map(_.message).mkString("; ")), identity)
    assertEquals(ujson.read(encoded), ujson.read(text), s"encode $name")

  private def messages[T](value: T)(using c: WireContract[T]): Vector[String] =
    c.validate(value).map(_.message)

  private def valid[T](value: T)(using c: WireContract[T]): Unit =
    assertEquals(messages(value), Vector.empty)

  private def rejects[T](value: T, fragment: String)(using c: WireContract[T]): Unit =
    val m = messages(value)
    assert(m.exists(_.contains(fragment)), s"expected an error containing '$fragment', got $m")

  private def withField(json: String, field: String, value: ujson.Value): String =
    val obj = ujson.read(json)
    obj(field) = value
    ujson.write(obj)

  private def decodeFails[T](json: String)(using c: WireContract[T]): Unit =
    assert(Wire.decode[T](json).isLeft, s"decoded: $json")

  // ---- versions ---------------------------------------------------------------------------------

  test("Phase 9 schema versions: new v1 records, and v2 query, claim, and response records") {
    assertEquals(
      SchemaVersions.runtime,
      Vector(
        "resolution-result-v1",
        "query-evidence-v1",
        "query-evidence-bundle-v1",
        "answer-draft-v1",
        "query-audit-v4",
        "llm-spend-ledger-v3",
        "vector-subset-v1",
        "query-audit-v5" // Phase 10 Session B repair 02 (ruling R1): the traced audit
      )
    )
    val contracts = Vector(
      summon[WireContract[QueryPlan]],
      summon[WireContract[ResolutionResult]],
      summon[WireContract[QueryEvidence]],
      summon[WireContract[QueryEvidenceBundle]],
      summon[WireContract[AnswerDraft]],
      summon[WireContract[AnswerClaim]],
      summon[WireContract[AnswerResponse]],
      summon[WireContract[QueryAuditRecord]],
      summon[WireContract[LlmSpendLedgerLine]],
      summon[WireContract[VectorSubsetManifest]]
    ).map(c => (c.recordType, c.schemaVersion, c.hasProvenance))
    assertEquals(
      contracts,
      Vector(
        ("QueryPlan", "query-plan-v3", false),
        ("ResolutionResult", "resolution-result-v1", false),
        ("QueryEvidence", "query-evidence-v1", true),
        ("QueryEvidenceBundle", "query-evidence-bundle-v1", true),
        ("AnswerDraft", "answer-draft-v1", false),
        ("AnswerClaim", "answer-claim-v2", false),
        ("AnswerResponse", "answer-response-v2", false),
        ("QueryAuditRecord", "query-audit-v4", false),
        ("LlmSpendLedgerLine", "llm-spend-ledger-v3", false),
        ("VectorSubsetManifest", "vector-subset-v1", false)
      )
    )
    contracts.foreach((_, v, _) => assert(SchemaVersions.all.contains(v), v))
    assertEquals(SchemaVersions.all.distinct.size, SchemaVersions.all.size)
    // Every new Phase 9 record is still at its first version, except the audit (query-audit-v4,
    // Phase 9 repair 05) and the LLM spend ledger (llm-spend-ledger-v3, Phase 9 repair 05).
    SchemaVersions.runtime
      .filterNot(Set(SchemaVersions.QueryAudit, SchemaVersions.LlmSpendLedger))
      .foreach(v => assert(!SchemaVersions.retired.contains(v), v))
    // query-audit-v4 is not retired by query-audit-v5: both are current (repair 02 ruling R1).
    assert(!SchemaVersions.retired.values.flatten.toSet.contains("query-audit-v4"))
    assert(!SchemaVersions.retired.values.flatten.toSet.contains("query-audit-v5"))
    assertEquals(
      SchemaVersions.retired(SchemaVersions.QueryPlan),
      Set("query-plan-v1", "query-plan-v2")
    )
    assertEquals(
      SchemaVersions.retired(SchemaVersions.QueryAudit),
      Set("query-audit-v1", "query-audit-v2", "query-audit-v3")
    )
    assertEquals(
      SchemaVersions.supported(SchemaVersions.QueryAudit),
      Set("query-audit-v4", "query-audit-v5")
    )
    assertEquals(
      SchemaVersions.supported(SchemaVersions.QueryAuditTraced),
      Set("query-audit-v4", "query-audit-v5")
    )
    assertEquals(QueryAuditRecord.SupportedVersions, Set("query-audit-v4", "query-audit-v5"))
    // Every other record still accepts only its current version.
    SchemaVersions.all
      .filterNot(QueryAuditRecord.SupportedVersions.contains)
      .foreach(v => assertEquals(SchemaVersions.supported(v), Set(v), v))
    assertEquals(QueryAuditRecord.MaxLlmFailures, 8)
    assertEquals(QueryAuditRecord.MaxLlmCalls, 16)
    assertEquals(
      SchemaVersions.retired(SchemaVersions.LlmSpendLedger),
      Set("llm-spend-ledger-v1", "llm-spend-ledger-v2")
    )
    assertEquals(
      SchemaVersions.supported(SchemaVersions.LlmSpendLedger),
      Set("llm-spend-ledger-v3")
    )
    assertEquals(StorageContractVersions.S3VectorsMetadataV2, "s3-vectors-metadata-v2")
    // The Phase 7 load-file contract set is unchanged, so accepted load manifests still validate.
    assert(!StorageContractVersions.all.values.toSet.contains("s3-vectors-metadata-v2"))
  }

  test("v1 query, claim, and response payloads are rejected, not migrated") {
    Vector(
      () =>
        Wire.decode[QueryPlan](
          withField(fixture("query-plan-v3.json"), "schemaVersion", "query-plan-v1")
        ),
      () =>
        Wire.decode[AnswerClaim](
          withField(fixture("answer-claim-v2.json"), "schemaVersion", "answer-claim-v1")
        ),
      () =>
        Wire.decode[AnswerResponse](
          withField(fixture("answer-response-v2.json"), "schemaVersion", "answer-response-v1")
        )
    ).foreach { decode =>
      decode() match
        case Left(Vector(UnsupportedSchemaVersion(_, found, _))) => assert(found.endsWith("-v1"))
        case other                                               => fail(s"not rejected: $other")
    }
  }

  // ---- frozen fixtures --------------------------------------------------------------------------

  test("frozen wire example: QueryPlan (query-plan-v3)")(frozen("query-plan-v3.json", plan))
  test("frozen wire example: QueryPlan, the spec's /v1/query question (query-plan-v3)")(
    frozen("query-plan-v3-spec-question.json", specQuestionPlan)
  )

  test("the frozen query-plan-v2 payload is rejected, not migrated") {
    // query-plan-v2.json is the frozen Phase 9 step 1 payload; ids.py no longer rewrites it.
    Wire.decode[QueryPlan](fixture("query-plan-v2.json")) match
      case Left(Vector(UnsupportedSchemaVersion(_, "query-plan-v2", _))) => ()
      case other => fail(s"not rejected: $other")
    // A v3 payload missing a v3 field does not decode either (every key is required).
    Vector(
      "secondaryOrderings",
      "includeTeamSize",
      "includeBridgeMetrics",
      "includeCommunities",
      "includePaths"
    ).foreach { f =>
      val obj = ujson.read(fixture("query-plan-v3.json"))
      obj.obj.remove(f)
      decodeFails[QueryPlan](ujson.write(obj))
    }
  }
  test("frozen wire example: ResolutionResult (resolution-result-v1)")(
    frozen("resolution-result-v1.json", ambiguous)
  )
  test("frozen wire example: METRIC_RECORD QueryEvidence (query-evidence-v1)")(
    frozen("query-evidence-v1-metric.json", metricEvidence)
  )
  test("frozen wire example: SEMANTIC_CONTEXT QueryEvidence (query-evidence-v1)")(
    frozen("query-evidence-v1-semantic.json", semanticEvidence)
  )
  test("frozen wire example: QueryEvidenceBundle (query-evidence-bundle-v1)")(
    frozen("query-evidence-bundle-v1.json", bundle)
  )
  test("frozen wire example: AnswerDraft (answer-draft-v1)")(frozen("answer-draft-v1.json", draft))
  test("frozen wire example: AnswerClaim (answer-claim-v2)")(frozen("answer-claim-v2.json", claim))
  test("frozen wire example: AnswerResponse (answer-response-v2)")(
    frozen("answer-response-v2.json", response)
  )
  test("frozen wire example: QueryAuditRecord, planned shape (query-audit-v4)")(
    frozen("query-audit-v4.json", audit)
  )
  test("frozen wire example: QueryAuditRecord, unplanned shape (query-audit-v4)")(
    frozen("query-audit-v4-unplanned.json", unplannedAudit)
  )
  test("frozen wire example: QueryAuditRecord, provider error with llmFailures (query-audit-v4)")(
    frozen("query-audit-v4-provider-error.json", providerErrorAudit)
  )
  test("frozen wire example: QueryAuditRecord, synthesis truncated with llmCalls (query-audit-v4)")(
    frozen("query-audit-v4-synthesis-truncated.json", truncatedAudit)
  )
  test("frozen wire example: QueryAuditRecord, traced planned shape (query-audit-v5)")(
    frozen("query-audit-v5.json", tracedAudit)
  )
  test("frozen wire example: QueryAuditRecord, traced unplanned shape (query-audit-v5)")(
    frozen("query-audit-v5-unplanned.json", tracedUnplannedAudit)
  )

  test("R1: query-audit-v5 is query-audit-v4 plus traceId; existing v4 records still decode") {
    // Backward compatibility: every frozen v4 payload decodes, has no trace ID, and re-encodes
    // byte for byte as JSON (no traceId key is added).
    Vector(
      "query-audit-v4.json",
      "query-audit-v4-unplanned.json",
      "query-audit-v4-provider-error.json",
      "query-audit-v4-synthesis-truncated.json"
    ).foreach { name =>
      val a = Wire.decode[QueryAuditRecord](fixture(name)).fold(es => fail(s"$name: $es"), identity)
      assertEquals(a.schemaVersion, "query-audit-v4", name)
      assertEquals(a.traceId, None, name)
      val back = Wire.encode(a).fold(es => fail(es.toString), identity)
      assertEquals(ujson.read(back), ujson.read(fixture(name)), name)
      assert(!ujson.read(back).obj.contains("traceId"), name)
    }
    // The v5 fixtures are the v4 fixtures relabelled, plus traceId (and, in the unplanned one, the
    // recorded QueryAudit version): nothing else changed in the wire form.
    Vector(
      ("query-audit-v4.json", "query-audit-v5.json"),
      ("query-audit-v4-unplanned.json", "query-audit-v5-unplanned.json")
    ).foreach { (v4, v5) =>
      val old = ujson.read(fixture(v4))
      old("schemaVersion") = "query-audit-v5"
      old("traceId") = P10TraceId
      if old("schemaVersions").obj.contains("QueryAudit") then
        old("schemaVersions")("QueryAudit") = "query-audit-v5"
      assertEquals(old, ujson.read(fixture(v5)), v5)
    }
    // The factories pick the version from the trace ID, and withTraceId keeps every other field.
    assertEquals(tracedAudit.schemaVersion, "query-audit-v5")
    assertEquals(tracedAudit.traceId, Some(P10TraceId))
    assertEquals(audit.withTraceId(Some(P10TraceId)), tracedAudit)
    assertEquals(tracedAudit.withTraceId(None), audit)
    assertEquals(tracedUnplannedAudit.schemaVersion, "query-audit-v5")
    assertEquals(QueryAuditRecord.schemaVersionFor(None), SchemaVersions.QueryAudit)
    assertEquals(QueryAuditRecord.schemaVersionFor(Some("t")), SchemaVersions.QueryAuditTraced)
    val viaUnplanned = QueryAuditRecord.unplanned(
      unplannedAudit.queryId,
      unplannedAudit.requestHash,
      unplannedAudit.questionHash,
      unplannedAudit.metricVersions,
      unplannedAudit.graphRunId,
      unplannedAudit.promptVersions,
      unplannedAudit.schemaVersions,
      unplannedAudit.modelVersions,
      unplannedAudit.tokenCounts,
      unplannedAudit.stageLatenciesMs,
      unplannedAudit.abstentionReasons,
      unplannedAudit.answerHash,
      unplannedAudit.recordedAt,
      unplannedAudit.llmFailures,
      unplannedAudit.llmCalls,
      traceId = Some(P10TraceId)
    )
    assertEquals(viaUnplanned, unplannedAudit.withTraceId(Some(P10TraceId)))
    valid(viaUnplanned)
    valid(tracedAudit)
    valid(tracedUnplannedAudit)
    // The answer hash and every ID are unaffected by the trace ID (a measurement-like label).
    assertEquals(tracedAudit.answerHash, audit.answerHash)
    assertEquals(tracedAudit.requestHash, audit.requestHash)
  }

  test("R1: the version and the trace ID must agree; malformed trace IDs are rejected") {
    // v5 without a trace ID, v4 with one, a malformed ID, and JVM null.
    rejects(tracedAudit.copy(traceId = None), "carries a trace ID")
    rejects(audit.copy(traceId = Some(P10TraceId)), "carries no trace ID")
    rejects(tracedAudit.copy(traceId = Some("has space")), "trace ID")
    rejects(tracedAudit.copy(traceId = Some("x" * 129)), "trace ID")
    rejects(tracedAudit.copy(traceId = null), "traceId")
    // Wire: a v5 object without the key, or with null, does not decode.
    val noKey = ujson.read(fixture("query-audit-v5.json"))
    noKey.obj.remove("traceId")
    decodeFails[QueryAuditRecord](ujson.write(noKey))
    decodeFails[QueryAuditRecord](withField(fixture("query-audit-v5.json"), "traceId", ujson.Null))
    // A v4 object that carries the key is not canonical v4 (and not valid), so it is refused.
    val v4WithKey = ujson.read(fixture("query-audit-v4.json"))
    v4WithKey("traceId") = P10TraceId
    decodeFails[QueryAuditRecord](ujson.write(v4WithKey))
    val v4WithNull = ujson.read(fixture("query-audit-v4.json"))
    v4WithNull("traceId") = ujson.Null
    decodeFails[QueryAuditRecord](ujson.write(v4WithNull))
    // Encoding refuses an inconsistent record, so it can never be written.
    assert(Wire.encode(audit.copy(traceId = Some(P10TraceId))).isLeft)
    assert(Wire.encode(tracedAudit.copy(traceId = None)).isLeft)
    // Unknown keys stay refused in v5.
    val extra = ujson.read(fixture("query-audit-v5.json"))
    extra("requestId") = "r-1"
    decodeFails[QueryAuditRecord](ujson.write(extra))
  }

  test("frozen wire example: AnswerResponse, synthesis truncated (answer-response-v2)")(
    frozen("answer-response-v2-synthesis-truncated.json", truncatedAbstention)
  )
  test("frozen wire example: AnswerResponse, no verified claims (answer-response-v2)")(
    frozen("answer-response-v2-no-verified-claims.json", noVerifiedClaimsAbstention)
  )
  test("frozen wire example: AnswerResponse, planner abstention (answer-response-v2)")(
    frozen("answer-response-v2-planner-abstention.json", plannerAbstention)
  )

  test("the frozen query-audit-v1 payload is rejected, not migrated") {
    // query-audit-v1.json is the frozen pre-step-5 payload; ids.py no longer rewrites it.
    Wire.decode[QueryAuditRecord](fixture("query-audit-v1.json")) match
      case Left(Vector(UnsupportedSchemaVersion(_, "query-audit-v1", _))) => ()
      case other => fail(s"not rejected: $other")
    // A current payload missing a key added in v2, v3, or v4 does not decode (every key is
    // required; null for None, [] for no failures or calls).
    Vector("requestHash", "questionHash", "queryPlan", "llmFailures", "llmCalls").foreach { f =>
      val obj = ujson.read(fixture("query-audit-v4.json"))
      obj.obj.remove(f)
      decodeFails[QueryAuditRecord](ujson.write(obj))
    }
  }

  test("the frozen query-audit-v2 payloads are rejected, not migrated") {
    // query-audit-v2.json and query-audit-v2-unplanned.json are the frozen pre-repair-04-part-2
    // payloads; ids.py no longer rewrites them.
    Vector("query-audit-v2.json", "query-audit-v2-unplanned.json").foreach { name =>
      Wire.decode[QueryAuditRecord](fixture(name)) match
        case Left(Vector(UnsupportedSchemaVersion(_, "query-audit-v2", supported))) =>
          assertEquals(supported, Set("query-audit-v4", "query-audit-v5"))
        case other => fail(s"$name not rejected: $other")
      // Relabelled current, a v2 payload lacks `llmFailures`, so it still does not decode.
      decodeFails[QueryAuditRecord](withField(fixture(name), "schemaVersion", "query-audit-v4"))
    }
    // The v3 fixtures are the v2 fixtures plus `llmFailures` = [] (and, in the unplanned one, the
    // recorded QueryAudit version): nothing else changed in the wire form.
    Vector(
      ("query-audit-v2.json", "query-audit-v3.json"),
      ("query-audit-v2-unplanned.json", "query-audit-v3-unplanned.json")
    ).foreach { (v2, v3) =>
      val old = ujson.read(fixture(v2))
      old("schemaVersion") = "query-audit-v3"
      val keys = old.obj.keys.toVector
      val withFailures = ujson.Obj.from(
        keys.flatMap(k =>
          if k == "abstentionReasons" then Vector(k -> old(k), "llmFailures" -> ujson.Arr())
          else Vector(k -> old(k))
        )
      )
      old.obj.get("schemaVersions").foreach { m =>
        if m.obj.contains("QueryAudit") then
          withFailures("schemaVersions")("QueryAudit") = "query-audit-v3"
      }
      assertEquals(withFailures, ujson.read(fixture(v3)))
      assertEquals(withFailures.obj.keys.toVector, ujson.read(fixture(v3)).obj.keys.toVector)
    }
    // An unknown key inside a failure entry is rejected (no free-form text can ride along).
    val extra = ujson.read(fixture("query-audit-v4-provider-error.json"))
    extra("llmFailures")(0)("detail")("requestBody") = "{}"
    decodeFails[QueryAuditRecord](ujson.write(extra))
    val extraEntry = ujson.read(fixture("query-audit-v4-provider-error.json"))
    extraEntry("llmFailures")(0)("prompt") = "x"
    decodeFails[QueryAuditRecord](ujson.write(extraEntry))
  }

  test("the frozen query-audit-v3 payloads are rejected, not migrated") {
    // query-audit-v3*.json are the frozen pre-repair-05 payloads; ids.py no longer rewrites them.
    Vector(
      "query-audit-v3.json",
      "query-audit-v3-unplanned.json",
      "query-audit-v3-provider-error.json"
    ).foreach { name =>
      Wire.decode[QueryAuditRecord](fixture(name)) match
        case Left(Vector(UnsupportedSchemaVersion(_, "query-audit-v3", supported))) =>
          assertEquals(supported, Set("query-audit-v4", "query-audit-v5"))
        case other => fail(s"$name not rejected: $other")
      // Relabelled v4, a v3 payload lacks `llmCalls`, so it still does not decode.
      decodeFails[QueryAuditRecord](withField(fixture(name), "schemaVersion", "query-audit-v4"))
    }
    // The v4 fixtures are the v3 fixtures plus `llmCalls` after `llmFailures` (and the recorded
    // QueryAudit version where there is one): nothing else changed in the wire form.
    Vector(
      ("query-audit-v3.json", "query-audit-v4.json"),
      ("query-audit-v3-unplanned.json", "query-audit-v4-unplanned.json"),
      ("query-audit-v3-provider-error.json", "query-audit-v4-provider-error.json")
    ).foreach { (v3, v4) =>
      val current = ujson.read(fixture(v4))
      val old = ujson.read(fixture(v3))
      old("schemaVersion") = "query-audit-v4"
      val upgraded = ujson.Obj.from(
        old.obj.keys.toVector.flatMap(k =>
          if k == "llmFailures" then Vector(k -> old(k), "llmCalls" -> current("llmCalls"))
          else Vector(k -> old(k))
        )
      )
      if old("schemaVersions").obj.contains("QueryAudit") then
        upgraded("schemaVersions")("QueryAudit") = "query-audit-v4"
      assertEquals(upgraded, current, v4)
      assertEquals(upgraded.obj.keys.toVector, current.obj.keys.toVector, v4)
    }
    // An unknown key inside an llmCalls entry is rejected (no response text can ride along).
    val extra = ujson.read(fixture("query-audit-v4-synthesis-truncated.json"))
    extra("llmCalls")(1)("responseText") = "{\"claims\":["
    decodeFails[QueryAuditRecord](ujson.write(extra))
    // Each llmCalls entry needs all four keys (null for None).
    Vector("stage", "status", "stopReason", "rejectionReason").foreach { k =>
      val obj = ujson.read(fixture("query-audit-v4-synthesis-truncated.json"))
      obj("llmCalls")(1).obj.remove(k)
      decodeFails[QueryAuditRecord](ujson.write(obj))
    }
  }

  test("frozen wire example: LlmSpendLedgerLine (llm-spend-ledger-v3)")(
    frozen("llm-spend-ledger-v3.json", ledgerLine)
  )
  test("frozen wire example: LlmSpendLedgerLine, permanent failure (llm-spend-ledger-v3)")(
    frozen("llm-spend-ledger-v3-permanent-failure.json", failureLine)
  )
  test("frozen wire example: LlmSpendLedgerLine, truncated synthesis reply (llm-spend-ledger-v3)")(
    frozen("llm-spend-ledger-v3-truncated.json", truncatedLine)
  )

  test("the frozen llm-spend-ledger-v2 payloads are rejected, not migrated") {
    // llm-spend-ledger-v2*.json are the frozen pre-repair-05 payloads; ids.py no longer rewrites
    // them.
    Vector("llm-spend-ledger-v2.json", "llm-spend-ledger-v2-permanent-failure.json").foreach {
      name =>
        Wire.decode[LlmSpendLedgerLine](fixture(name)) match
          case Left(Vector(UnsupportedSchemaVersion(_, "llm-spend-ledger-v2", supported))) =>
            assertEquals(supported, Set("llm-spend-ledger-v3"))
          case other => fail(s"$name not rejected: $other")
        // Relabelled v3, a v2 line lacks `stopReason` and `rejectionReason`: it does not decode.
        decodeFails[LlmSpendLedgerLine](
          withField(fixture(name), "schemaVersion", "llm-spend-ledger-v3")
        )
    }
    // The v3 fixtures are the v2 fixtures plus the two keys at the end: nothing else changed.
    Vector(
      ("llm-spend-ledger-v2.json", "llm-spend-ledger-v3.json"),
      ("llm-spend-ledger-v2-permanent-failure.json", "llm-spend-ledger-v3-permanent-failure.json")
    ).foreach { (v2, v3) =>
      val current = ujson.read(fixture(v3))
      val old = ujson.read(fixture(v2))
      old("schemaVersion") = "llm-spend-ledger-v3"
      old("stopReason") = current("stopReason")
      old("rejectionReason") = current("rejectionReason")
      assertEquals(old, current, v3)
      assertEquals(old.obj.keys.toVector, current.obj.keys.toVector, v3)
    }
    // Both keys are required (null for None) and written as null when None.
    Vector("stopReason", "rejectionReason").foreach { k =>
      val obj = ujson.read(fixture("llm-spend-ledger-v3-truncated.json"))
      obj.obj.remove(k)
      decodeFails[LlmSpendLedgerLine](ujson.write(obj))
    }
    val json = Wire.encode(failureLine).fold(es => fail(es.map(_.message).mkString), identity)
    assertEquals(ujson.read(json)("stopReason"), ujson.Null)
    assertEquals(ujson.read(json)("rejectionReason"), ujson.Null)
  }
  test("frozen wire example: AnswerResponse, provider error (answer-response-v2)")(
    frozen("answer-response-v2-provider-error.json", providerErrorAbstention)
  )

  test("the frozen llm-spend-ledger-v1 payload is rejected, not migrated") {
    // llm-spend-ledger-v1.json is the frozen pre-repair-04 payload; ids.py no longer rewrites it.
    Wire.decode[LlmSpendLedgerLine](fixture("llm-spend-ledger-v1.json")) match
      case Left(Vector(UnsupportedSchemaVersion(_, "llm-spend-ledger-v1", _))) => ()
      case other => fail(s"not rejected: $other")
    // A v1 payload relabelled current lacks the `failure` key, so it does not decode (every key is
    // required; null for None), and an unknown key is rejected too.
    decodeFails[LlmSpendLedgerLine](
      withField(fixture("llm-spend-ledger-v1.json"), "schemaVersion", "llm-spend-ledger-v3")
    )
    decodeFails[LlmSpendLedgerLine](
      withField(fixture("llm-spend-ledger-v3.json"), "reason", "HTTP 400")
    )
    val detail = ujson.read(fixture("llm-spend-ledger-v3-permanent-failure.json"))
    detail("failure")("requestBody") = "{}"
    decodeFails[LlmSpendLedgerLine](ujson.write(detail))
    // The failure detail is written as null on a line that did not fail.
    val json = Wire.encode(ledgerLine).fold(es => fail(es.map(_.message).mkString), identity)
    assertEquals(ujson.read(json)("failure"), ujson.Null)
  }

  test("the frozen answer-response-v2 payloads still decode with LLM_PROVIDER_ERROR added") {
    // The added enum case does not change answer-response-v2's existing payloads.
    assertEquals(AbstentionReason.values.head, AbstentionReason.AMBIGUOUS_NAME)
    valid(providerErrorAbstention)
    assertEquals(
      Wire.decode[AnswerResponse](fixture("answer-response-v2-planner-abstention.json")),
      Right(plannerAbstention)
    )
    decodeFails[AnswerResponse](
      fixture("answer-response-v2-provider-error.json")
        .replace("LLM_PROVIDER_ERROR", "LLM_PROVIDER_FAILURE")
    )
  }

  test("SYNTHESIS_TRUNCATED and NO_VERIFIED_CLAIMS: added cases, answer-response-v2 unchanged") {
    // Phase 9 repair 05: two enum cases appended; every earlier answer-response-v2 payload decodes.
    assertEquals(
      AbstentionReason.values.toVector.slice(8, 11),
      Vector(
        AbstentionReason.LLM_PROVIDER_ERROR,
        AbstentionReason.SYNTHESIS_TRUNCATED,
        AbstentionReason.NO_VERIFIED_CLAIMS
      )
    )
    assertEquals(SchemaVersions.AnswerResponse, "answer-response-v2")
    Vector(
      "answer-response-v2.json" -> response,
      "answer-response-v2-planner-abstention.json" -> plannerAbstention,
      "answer-response-v2-provider-error.json" -> providerErrorAbstention
    ).foreach((name, r) => assertEquals(Wire.decode[AnswerResponse](fixture(name)), Right(r)))
    valid(truncatedAbstention)
    valid(noVerifiedClaimsAbstention)
    assertEquals(QueryAuditRecord.answerHash(truncatedAbstention), P9TruncatedAnswerHash)
    assertEquals(truncatedAudit.answerHash, P9TruncatedAnswerHash)
    // SYNTHESIS_TRUNCATED is not a planning reason: an unplanned audit cannot carry it.
    assert(
      !QueryAuditRecord.PlanningAbstentionReasons.contains(AbstentionReason.SYNTHESIS_TRUNCATED)
    )
    rejects(
      unplannedAudit.copy(abstentionReasons = Vector(AbstentionReason.SYNTHESIS_TRUNCATED)),
      "planning abstention reasons"
    )
    valid(truncatedAudit)
    // Misspelled values do not decode.
    decodeFails[AnswerResponse](
      fixture("answer-response-v2-synthesis-truncated.json")
        .replace("SYNTHESIS_TRUNCATED", "SYNTHESIS_TRUNCATION")
    )
  }

  test("answer validation: NO_VERIFIED_CLAIMS is an abstention that shows no claim") {
    valid(noVerifiedClaimsAbstention)
    // A shown verified claim contradicts the reason.
    rejects(
      noVerifiedClaimsAbstention.copy(answerText = claimText, verifiedClaims = Vector(claim)),
      "NO_VERIFIED_CLAIMS is an abstention"
    )
    // So does not abstaining.
    rejects(
      noVerifiedClaimsAbstention.copy(abstained = false),
      "NO_VERIFIED_CLAIMS is an abstention"
    )
    // Removed claims are allowed: they are not shown.
    valid(noVerifiedClaimsAbstention.copy(removedClaims = Vector.empty))
  }

  test("frozen wire example: AnswerResponse, retrieval stage unavailable (answer-response-v2)")(
    frozen(
      "answer-response-v2-retrieval-stage-unavailable.json",
      retrievalStageUnavailableAbstention
    )
  )
  test("frozen wire example: AnswerResponse, retrieval stage failed (answer-response-v2)")(
    frozen("answer-response-v2-retrieval-stage-failed.json", retrievalStageFailedAbstention)
  )

  test("RETRIEVAL_STAGE_FAILED and RETRIEVAL_STAGE_UNAVAILABLE: added cases, v2 unchanged") {
    // Phase 14 retrieval repair: two enum cases appended after NO_VERIFIED_CLAIMS, with their exact
    // wire names; every earlier answer-response-v2 payload still decodes to the same value.
    assertEquals(
      AbstentionReason.values.toVector.map(_.toString),
      Vector(
        "AMBIGUOUS_NAME",
        "NAME_NOT_FOUND",
        "EMPTY_EVIDENCE",
        "WINDOW_NOT_MATERIALIZED",
        "UNSUPPORTED_CONSTRAINT",
        "INVALID_LLM_OUTPUT",
        "PLAN_INVALID",
        "LLM_CAP_REACHED",
        "LLM_PROVIDER_ERROR",
        "SYNTHESIS_TRUNCATED",
        "NO_VERIFIED_CLAIMS",
        "RETRIEVAL_STAGE_FAILED",
        "RETRIEVAL_STAGE_UNAVAILABLE"
      )
    )
    assertEquals(SchemaVersions.AnswerResponse, "answer-response-v2")
    Vector(
      "answer-response-v2.json" -> response,
      "answer-response-v2-planner-abstention.json" -> plannerAbstention,
      "answer-response-v2-provider-error.json" -> providerErrorAbstention,
      "answer-response-v2-synthesis-truncated.json" -> truncatedAbstention,
      "answer-response-v2-no-verified-claims.json" -> noVerifiedClaimsAbstention
    ).foreach((name, r) => assertEquals(Wire.decode[AnswerResponse](fixture(name)), Right(r)))
    // Retryability is typed on the wire: only RETRIEVAL_STAGE_UNAVAILABLE is retryable.
    assertEquals(
      AbstentionReason.RetrievalStageFailures,
      Set(AbstentionReason.RETRIEVAL_STAGE_FAILED, AbstentionReason.RETRIEVAL_STAGE_UNAVAILABLE)
    )
    assertEquals(
      AbstentionReason.RetryableRetrievalStageFailures,
      Set(AbstentionReason.RETRIEVAL_STAGE_UNAVAILABLE)
    )
    // EMPTY_EVIDENCE is not a stage failure.
    assert(!AbstentionReason.RetrievalStageFailures.contains(AbstentionReason.EMPTY_EVIDENCE))
    // Stage failures happen after planning: an unplanned audit cannot carry them.
    AbstentionReason.RetrievalStageFailures.foreach { r =>
      assert(!QueryAuditRecord.PlanningAbstentionReasons.contains(r))
      rejects(unplannedAudit.copy(abstentionReasons = Vector(r)), "planning abstention reasons")
    }
    // A planned audit may carry them.
    valid(
      audit.copy(
        abstained = true,
        abstentionReasons = Vector(AbstentionReason.RETRIEVAL_STAGE_UNAVAILABLE)
      )
    )
    // Misspelled or lower-case values do not decode.
    decodeFails[AnswerResponse](
      fixture("answer-response-v2-retrieval-stage-unavailable.json")
        .replace("RETRIEVAL_STAGE_UNAVAILABLE", "RETRIEVAL_STAGE_TIMEOUT")
    )
    decodeFails[AnswerResponse](
      fixture("answer-response-v2-retrieval-stage-failed.json")
        .replace("RETRIEVAL_STAGE_FAILED", "retrieval_stage_failed")
    )
  }

  test("answer validation: a retrieval-stage failure abstains, shows no claim, and has a note") {
    Vector(retrievalStageUnavailableAbstention, retrievalStageFailedAbstention).foreach { a =>
      valid(a)
      // Not abstaining contradicts the reason.
      rejects(a.copy(abstained = false), "a retrieval-stage failure is an abstention")
      // So does a shown verified claim.
      rejects(
        a.copy(answerText = claimText, verifiedClaims = Vector(claim)),
        "a retrieval-stage failure is an abstention"
      )
      // A stage failure is never also EMPTY_EVIDENCE (that means retrieval succeeded).
      rejects(
        a.copy(abstentionReasons = a.abstentionReasons :+ AbstentionReason.EMPTY_EVIDENCE),
        "is not EMPTY_EVIDENCE"
      )
      // The answer names the failed stage in a note.
      rejects(a.copy(uncertaintyNotes = Vector.empty), "naming the failed stage")
    }
    // Both kinds may appear together (two stages failed with different error classes).
    valid(
      retrievalStageFailedAbstention.copy(
        abstentionReasons = Vector(
          AbstentionReason.RETRIEVAL_STAGE_FAILED,
          AbstentionReason.RETRIEVAL_STAGE_UNAVAILABLE
        )
      )
    )
    // EMPTY_EVIDENCE on its own, without a stage failure, stays valid.
    valid(
      retrievalStageFailedAbstention.copy(
        abstentionReasons = Vector(AbstentionReason.EMPTY_EVIDENCE)
      )
    )
  }
  test("frozen wire example: VectorSubsetManifest (vector-subset-v1)")(
    frozen("vector-subset-v1.json", subset)
  )

  // ---- query plan -------------------------------------------------------------------------------

  test("the operation allowlist is exactly the twelve Phase 9 operations") {
    assertEquals(
      QueryOperation.values.toVector.map(_.toString),
      Vector(
        "RANK_RESEARCHERS",
        "MAX_TEAM_SIZE",
        "DIRECT_COAUTHORS",
        "SHORTEST_PATH",
        "COMPONENT_LOOKUP",
        "COMMUNITY_LOOKUP",
        "COMMUNITY_COMPARE",
        "BRIDGE_RANKING",
        "TEMPORAL_COMPARISON",
        "RESEARCHER_PROFILE",
        "SEMANTIC_EXPLANATION",
        "SEMANTIC_TOPIC_CANDIDATES"
      )
    )
    assertEquals(
      QueryPlan.RankableMetrics.map(_.toString),
      Set(
        "PUBLICATION_COUNT",
        "DISTINCT_COAUTHOR_COUNT",
        "TOTAL_COAUTHOR_OCCURRENCES",
        "AVERAGE_COAUTHORS_PER_PAPER",
        "MAXIMUM_COAUTHORS_ON_ONE_PAPER",
        "WEIGHTED_DEGREE",
        "PARTICIPATION_COEFFICIENT",
        "CROSS_COMMUNITY_DEGREE",
        "CORENESS"
      )
    )
  }

  test("structured and planner plans validate") {
    valid(plan)
    valid(pathPlan)
    val rank = pathPlan.copy(
      operations = Vector(QueryOperation.RANK_RESEARCHERS),
      researcherNames = Vector.empty,
      metric = Some(CollaborationMetric.TOTAL_COAUTHOR_OCCURRENCES),
      k = Some(10),
      maxDepth = None
    )
    valid(rank)
    valid(rank.copy(operations = Vector(QueryOperation.BRIDGE_RANKING), metric = None))
    valid(
      pathPlan.copy(
        operations = Vector(QueryOperation.TEMPORAL_COMPARISON),
        researcherNames = Vector("Josiah Carberry"),
        comparisonWindowIds = Vector("y2005-2014", "y2015-2026"),
        maxDepth = None
      )
    )
    valid(
      rank.copy(
        operations = Vector(QueryOperation.SEMANTIC_TOPIC_CANDIDATES),
        metric = None,
        topicText = Some("graph neural networks")
      )
    )
  }

  test("injected database text cannot become an operation or a parameter") {
    val json = fixture("query-plan-v3.json")
    // Not an operation name.
    decodeFails[QueryPlan](
      withField(json, "operations", ujson.Arr("MATCH (n) DETACH DELETE n"))
    )
    decodeFails[QueryPlan](withField(json, "operations", ujson.Arr("GET_METRICS")))
    // No field can carry a query string.
    decodeFails[QueryPlan](withField(json, "cypher", "MATCH (n) DETACH DELETE n"))
    decodeFails[QueryPlan](withField(json, "query", "g.V().drop()"))
    // Names, windows, and constraint texts reject database syntax.
    rejects(
      plan.copy(researcherNames = Vector("Robert'); MATCH (n) DETACH DELETE n; //")),
      "researcherNames[0]"
    )
    rejects(plan.copy(researcherNames = Vector("x\" OR 1=1")), "researcherNames[0]")
    rejects(plan.copy(windowId = "all-years' OR 1=1"), "windowId")
    rejects(plan.copy(topicText = Some("x}) MATCH (n) DELETE n")), "topicText")
    rejects(plan.copy(institutionText = Some("MIT; DROP")), "institutionText")
    rejects(plan.copy(venueText = Some("$where")), "venueText")
    rejects(plan.copy(researcherNames = Vector("Line\nBreak")), "researcherNames[0]")
    // Secondary orderings are metric names only: no query text, no unknown metric, no free sort.
    val spec = fixture("query-plan-v3-spec-question.json")
    decodeFails[QueryPlan](
      withField(spec, "secondaryOrderings", ujson.Arr("MATCH (n) DETACH DELETE n"))
    )
    decodeFails[QueryPlan](withField(spec, "secondaryOrderings", ujson.Arr("ORDER BY n.name")))
    decodeFails[QueryPlan](withField(spec, "secondaryOrderings", "DISTINCT_COAUTHOR_COUNT"))
    decodeFails[QueryPlan](
      withField(spec, "secondaryOrderings", ujson.Arr(ujson.Obj("metric" -> "CORENESS")))
    )
    decodeFails[QueryPlan](withField(spec, "includePaths", "true"))
    decodeFails[QueryPlan](withField(spec, "includeTeamSize", "MATCH (n) RETURN n"))
  }

  test("query-plan-v3: the spec's representative /v1/query question round-trips") {
    // docs/course-spec.md, "POST /v1/query" request (verbatim analysis and constraint shape).
    val specRequest = ujson.read(
      """{
        |  "question": "Which researchers have the most distinct coauthors in distributed systems since 2015, which of them participated in the largest author teams, and which are the strongest bridges between collaboration communities?",
        |  "constraints": {"yearFrom": 2015, "yearTo": 2026, "topics": ["distributed systems"],
        |                  "institutions": [], "venues": []},
        |  "analysis": {"rankingMetric": "DISTINCT_COAUTHOR_COUNT", "includeTeamSize": true,
        |               "includeBridgeMetrics": true, "includeCommunities": true,
        |               "includePaths": true},
        |  "retrieval": {"graphLimit": 100, "vectorLimit": 30, "maxPathDepth": 6}
        |}""".stripMargin
    )
    val analysis = specRequest("analysis").obj
    val encoded = ujson.read(Wire.encode(specQuestionPlan).toOption.get)
    // The spec's metric name is a CollaborationMetric, and is the plan's one primary metric.
    assertEquals(
      upickle.default.read[CollaborationMetric](analysis("rankingMetric")),
      specQuestionPlan.metric.get
    )
    // Each analysis.include* flag of the spec is a plan field of the same name and value.
    analysis.keys.filter(_.startsWith("include")).foreach { flag =>
      assertEquals(encoded(flag), analysis(flag), flag)
    }
    assertEquals(
      analysis.keys.filter(_.startsWith("include")).toSet,
      Set("includeTeamSize", "includeBridgeMetrics", "includeCommunities", "includePaths")
    )
    // Constraints and retrieval limits map to typed fields; the question text is not in the plan.
    assertEquals(specQuestionPlan.windowId, "y2015-2026")
    assertEquals(specQuestionPlan.topicText, Some(specRequest("constraints")("topics")(0).str))
    assertEquals(specQuestionPlan.k, Some(specRequest("retrieval")("graphLimit").num.toInt))
    assertEquals(
      specQuestionPlan.maxDepth,
      Some(specRequest("retrieval")("maxPathDepth").num.toInt)
    )
    assert(!encoded.obj.keys.exists(Set("question", "query", "cypher")))
    assert(!encoded.obj.values.exists(_ == specRequest("question")))
    // Team size and bridge strength re-order the same ranked set: one plan, no dropped operation.
    assertEquals(
      specQuestionPlan.secondaryOrderings,
      Vector(
        CollaborationMetric.MAXIMUM_COAUTHORS_ON_ONE_PAPER,
        CollaborationMetric.PARTICIPATION_COEFFICIENT
      )
    )
    valid(specQuestionPlan)
    val configured = Set("all-years", "y1900-2004", "y2005-2014", "y2015-2026")
    assertEquals(QueryPlan.validateAgainst(specQuestionPlan, configured, 100, 6, 3), Vector.empty)
    // Round trip: encode, decode, equal; and the independent Python fixture is the same JSON.
    val text = Wire.encode(specQuestionPlan).toOption.get
    assertEquals(Wire.decode[QueryPlan](text), Right(specQuestionPlan))
    assertEquals(ujson.read(text), ujson.read(fixture("query-plan-v3-spec-question.json")))
  }

  test("query-plan-v3: analysis flags and secondary orderings are validated") {
    val s = specQuestionPlan
    valid(s.copy(secondaryOrderings = Vector.empty))
    valid(
      s.copy(
        includeTeamSize = false,
        includeBridgeMetrics = false,
        includeCommunities = false,
        includePaths = false,
        maxDepth = None
      )
    )
    // Every allowlisted metric except the primary is accepted (structural bound 8).
    val allOthers = QueryPlan.SecondaryOrderingMetrics.toVector
      .filterNot(_ == CollaborationMetric.DISTINCT_COAUTHOR_COUNT)
      .sortBy(_.toString)
    assertEquals(allOthers.size, QueryPlan.MaxSecondaryOrderingsBound)
    valid(s.copy(secondaryOrderings = allOthers))
    // Not allowlisted, duplicated, the primary metric again, null.
    rejects(
      s.copy(secondaryOrderings = Vector(CollaborationMetric.SHORTEST_PATH_LENGTH)),
      "not an allowlisted secondary-ordering metric"
    )
    rejects(
      s.copy(secondaryOrderings = Vector.fill(2)(CollaborationMetric.CORENESS)),
      "secondaryOrderings: must be distinct"
    )
    rejects(
      s.copy(secondaryOrderings = Vector(CollaborationMetric.DISTINCT_COAUTHOR_COUNT)),
      "must not repeat the primary metric"
    )
    rejects(s.copy(secondaryOrderings = Vector(null)), "must not contain null")
    rejects(s.copy(secondaryOrderings = null), "secondaryOrderings")
    // Secondary orderings re-order the RANK_RESEARCHERS set; without it there is nothing to order.
    rejects(
      pathPlan.copy(secondaryOrderings = Vector(CollaborationMetric.CORENESS)),
      "needs RANK_RESEARCHERS"
    )
    // includePaths needs a path depth bound.
    rejects(s.copy(maxDepth = None), "includePaths needs maxDepth")
    // The configured bound (retrieval.maxSecondaryOrderings) is enforced by validateAgainst.
    val configured = Set("all-years", "y1900-2004", "y2005-2014", "y2015-2026")
    assertEquals(QueryPlan.validateAgainst(s, configured, 100, 6, 2), Vector.empty)
    val over = QueryPlan.validateAgainst(s, configured, 100, 6, 1)
    assert(over.exists(_.message.contains("retrieval.maxSecondaryOrderings")), over)
    assert(QueryPlan.validateAgainst(s, configured, 100, 6, 0).nonEmpty)
    // The transitional four-argument form fails closed on any secondary ordering.
    assert(QueryPlan.validateAgainst(s, configured, 100, 6).nonEmpty)
    assertEquals(
      QueryPlan.validateAgainst(s.copy(secondaryOrderings = Vector.empty), configured, 100, 6),
      Vector.empty
    )
  }

  test("query-plan-v3: the transitional v2 parameter list builds a plan with no analysis") {
    val legacy = QueryPlan(
      SchemaVersions.QueryPlan,
      P9Query,
      Vector(QueryOperation.RESEARCHER_PROFILE, QueryOperation.SEMANTIC_EXPLANATION),
      Vector("Josiah Carberry"),
      Vector.empty,
      WindowId,
      Vector.empty,
      None,
      None,
      None,
      None,
      None,
      None,
      PlanSource.MERGED,
      Some("planner-v1"),
      Some(LlmModelId)
    )
    assertEquals(legacy, plan)
    assertEquals(legacy.schemaVersion, "query-plan-v3")
  }

  test("plan parameters are bounded and checked per operation") {
    val rank = pathPlan.copy(
      operations = Vector(QueryOperation.RANK_RESEARCHERS),
      researcherNames = Vector.empty,
      metric = Some(CollaborationMetric.DISTINCT_COAUTHOR_COUNT),
      k = Some(10),
      maxDepth = None
    )
    rejects(rank.copy(k = Some(101)), "k: must be in [1, 100]")
    rejects(rank.copy(k = Some(0)), "k: must be in [1, 100]")
    rejects(pathPlan.copy(maxDepth = Some(7)), "maxDepth: must be in [1, 6]")
    rejects(rank.copy(metric = Some(CollaborationMetric.SHORTEST_PATH_LENGTH)), "rankable metric")
    rejects(rank.copy(metric = None), "rankable metric")
    rejects(rank.copy(researcherNames = Vector("Josiah Carberry")), "take no researcher")
    rejects(pathPlan.copy(researcherNames = Vector("Josiah Carberry")), "exactly two researchers")
    rejects(pathPlan.copy(maxDepth = None), "needs maxDepth")
    rejects(
      plan.copy(operations = Vector(QueryOperation.DIRECT_COAUTHORS)),
      "DIRECT_COAUTHORS needs k"
    )
    rejects(
      plan.copy(
        operations = Vector(QueryOperation.TEMPORAL_COMPARISON),
        comparisonWindowIds = Vector("all-years")
      ),
      "needs two windows"
    )
    rejects(
      plan.copy(comparisonWindowIds = Vector("y2005-2014", "y2015-2026")),
      "only TEMPORAL_COMPARISON"
    )
    rejects(
      rank.copy(
        operations = Vector(QueryOperation.BRIDGE_RANKING),
        metric = Some(CollaborationMetric.CORENESS)
      ),
      "bridge metric"
    )
    rejects(
      plan.copy(operations = Vector.fill(2)(QueryOperation.RESEARCHER_PROFILE)),
      "operations: must be distinct"
    )
    rejects(plan.copy(operations = Vector.empty), "1 to 4 operations")
    rejects(plan.copy(researcherNames = Vector.fill(5)("Josiah Carberry")), "at most 4")
    rejects(plan.copy(researcherIds = Vector("not-a-researcher")), "researcherIds[0]")
    rejects(plan.copy(plannerModelVersion = None), "must record the planner prompt and model")
  }

  test("validateAgainst: configured windows only, k and depth within the configured limits") {
    val configured = Set("all-years", "y1900-2004", "y2005-2014", "y2015-2026")
    assertEquals(QueryPlan.validateAgainst(pathPlan, configured, 100, 6), Vector.empty)
    val unconfigured =
      QueryPlan.validateAgainst(plan.copy(windowId = "y2010-2020"), configured, 100, 6)
    assert(unconfigured.exists(_.message.contains("not a configured window")), unconfigured)
    assert(
      QueryPlan.validateAgainst(pathPlan.copy(maxDepth = Some(5)), configured, 100, 4).nonEmpty
    )
    assert(QueryPlan.validateAgainst(plan.copy(k = Some(50)), configured, 20, 6).nonEmpty)
  }

  // ---- resolution -------------------------------------------------------------------------------

  test("resolution statuses: RESOLVED one, AMBIGUOUS two or more, NOT_FOUND none") {
    valid(resolved)
    valid(ambiguous)
    valid(notFound)
    assertEquals(resolved.resolvedId, Some(R1))
    assertEquals(ambiguous.resolvedId, None)
    rejects(resolved.copy(candidates = Vector(certainCandidate, homonymCandidate)), "exactly one")
    rejects(ambiguous.copy(candidates = Vector(certainCandidate)), "two or more")
    rejects(notFound.copy(candidates = Vector(certainCandidate)), "no candidate")
    rejects(
      notFound.copy(reasonCodes = Vector(ResolutionReason.MULTIPLE_CANDIDATES)),
      "NO_CANDIDATE"
    )
  }

  test("identity uncertainty must surface, and candidates are ordered and well formed") {
    rejects(
      ambiguous.copy(reasonCodes = Vector(ResolutionReason.MULTIPLE_CANDIDATES)),
      "requires IDENTITY_UNCERTAIN"
    )
    rejects(ambiguous.copy(candidates = ambiguous.candidates.reverse), "ordered by researcher ID")
    rejects(ambiguous.copy(nameKey = "josiah"), "NameKey.normalize")
    rejects(
      resolved.copy(candidates =
        Vector(certainCandidate.copy(orcid = Some("orcid:0000-0002-1825-0097")))
      ),
      "bare ORCID"
    )
    rejects(
      resolved.copy(candidates = Vector(certainCandidate.copy(researcherId = "Josiah"))),
      "researcherId"
    )
    // A homonym-suffixed query keeps the base name key (name-key-v1).
    assertEquals(
      scholarchain.core.ids.NameKey.normalize("Josiah Carberry 0002"),
      "josiah carberry"
    )
    assert(!homonymCandidate.identityCertain)
    assert(certainCandidate.identityCertain)
  }

  // ---- evidence ---------------------------------------------------------------------------------

  test("query evidence IDs follow the documented formula (golden values)") {
    assertEquals(
      TemplateParameterHash.of(T3, Map("windowId" -> WindowId, "researcherId" -> R1)),
      P9ParameterHash
    )
    assertEquals(QueryEvidence.expectedId(metricEvidence), P9MetricEvidenceId)
    assertEquals(QueryEvidence.expectedId(semanticEvidence), P9SemanticEvidenceId)
    assertEquals(
      EvidenceBundleId.of(P9Query, Vector(P9SemanticEvidenceId, P9MetricEvidenceId)),
      P9BundleId
    )
    val built = QueryEvidence.create(
      QueryEvidenceType.METRIC_RECORD,
      Vector(R1),
      metricFields,
      Some(metricGraph),
      None,
      None,
      metricEvidence.provenance
    )
    assertEquals(built, Right(metricEvidence))
    assertEquals(
      P9TextKey,
      "texts/researcher-profile-v1/run_id=" + Hex + "/" + SemanticTextHash.drop(7) + ".json"
    )
  }

  test("query evidence IDs are stable: the score is a measurement, every asserted value counts") {
    val rescored = semanticEvidence.copy(semantic = Some(semanticRef.copy(score = 0.12)))
    assertEquals(QueryEvidence.expectedId(rescored), P9SemanticEvidenceId)
    valid(rescored)
    val changed = metricEvidence.copy(fields = metricFields.updated("distinctCoauthorCount", "3"))
    assertNotEquals(QueryEvidence.expectedId(changed), P9MetricEvidenceId)
    rejects(changed, "does not match the stable ID")
    val otherWindow =
      metricEvidence.copy(graph = Some(metricGraph.copy(windowId = Some("all-years"))))
    assertNotEquals(QueryEvidence.expectedId(otherWindow), P9MetricEvidenceId)
    // Path order is part of the meaning.
    val forward =
      QueryEvidenceId.of(QueryEvidenceType.PATH, Vector(R1, R2), GraphRunIdValue, ExcerptHash)
    val backward =
      QueryEvidenceId.of(QueryEvidenceType.PATH, Vector(R2, R1), GraphRunIdValue, ExcerptHash)
    assertNotEquals(forward, backward)
    // A different tag from evidence-v2 IDs, so the two kinds never collide.
    assertNotEquals(
      forward,
      EvidenceId.of(EvidenceType.GRAPH_PATH, Vector(R1, R2), GraphRunIdValue, ExcerptHash)
    )
  }

  test("query evidence validation") {
    valid(metricEvidence)
    valid(semanticEvidence)
    decodeFails[QueryEvidence](
      withField(fixture("query-evidence-v1-metric.json"), "provenance", ujson.Null)
    )
    def rebuilt(e: QueryEvidence): QueryEvidence = e.copy(evidenceId = QueryEvidence.expectedId(e))
    rejects(
      rebuilt(metricEvidence.copy(semantic = Some(semanticRef))),
      "graph evidence has no semantic"
    )
    rejects(
      rebuilt(metricEvidence.copy(graph = Some(metricGraph.copy(windowId = None)))),
      "needs a window"
    )
    rejects(rebuilt(metricEvidence.copy(subjectIds = Vector(R1, R2))), "one researcher")
    rejects(rebuilt(metricEvidence.copy(fields = Map("bad key" -> "1"))), "malformed")
    rejects(
      rebuilt(
        metricEvidence.copy(graph = Some(metricGraph.copy(templateId = "MATCH (n) DELETE n")))
      ),
      "template ID"
    )
    rejects(rebuilt(semanticEvidence.copy(text = Some("tampered text"))), "semantic.textHash")
    rejects(
      rebuilt(
        semanticEvidence.copy(semantic =
          Some(semanticRef.copy(textKey = "s3://some-bucket/" + P9TextKey))
        )
      ),
      "not a URI"
    )
    rejects(
      rebuilt(semanticEvidence.copy(semantic = Some(semanticRef.copy(score = 1.5)))),
      "cosine score"
    )
    val path = rebuilt(
      metricEvidence.copy(
        evidenceType = QueryEvidenceType.PATH,
        subjectIds = Vector(R1, R2, R3),
        fields = Map("hopCount" -> "2")
      )
    )
    valid(path)
    rejects(rebuilt(path.copy(fields = Map("hopCount" -> "3"))), "hopCount")
    rejects(rebuilt(path.copy(subjectIds = Vector(R1, R2, R1))), "each researcher once")
  }

  test("the bundle keeps graph evidence and semantic context in separate sections") {
    valid(bundle)
    def rebundled(b: QueryEvidenceBundle): QueryEvidenceBundle =
      b.copy(bundleId = EvidenceBundleId.of(b.queryId, b.allEvidence.map(_.evidenceId)))
    rejects(
      rebundled(
        bundle.copy(
          graphEvidence = Vector(metricEvidence, semanticEvidence),
          semanticEvidence = Vector.empty
        )
      ),
      "graph evidence only"
    )
    rejects(
      rebundled(
        bundle.copy(
          semanticEvidence = Vector(semanticEvidence, metricEvidence),
          graphEvidence = Vector.empty
        )
      ),
      "SEMANTIC_CONTEXT only"
    )
    rejects(rebundled(bundle.copy(graphRunId = RunIdValue)), "bundle's graph run")
    rejects(rebundled(bundle.copy(queryEmbeddingInputType = None)), "queryEmbeddingInputType")
    rejects(rebundled(bundle.copy(estimatedTokens = 12001)), "estimatedTokens")
    rejects(rebundled(bundle.copy(droppedEvidenceIds = Vector(P9MetricEvidenceId))), "not kept")
    rejects(
      rebundled(bundle.copy(graphEvidence = Vector(metricEvidence, metricEvidence))),
      "duplicate evidenceId"
    )
    rejects(bundle.copy(semanticEvidence = Vector.empty), "does not match the stable ID")
    assertEquals(bundle.byId.keySet, Set(P9MetricEvidenceId, P9SemanticEvidenceId))
  }

  // ---- answers ----------------------------------------------------------------------------------

  test("the AnswerDraft schema is strict") {
    valid(draft)
    val json = fixture("answer-draft-v1.json")
    decodeFails[AnswerDraft](withField(json, "reasoning", "hidden chain of thought"))
    decodeFails[AnswerDraft](withField(json, "schemaVersion", "answer-draft-v0"))
    val obj = ujson.read(json)
    obj("claims")(0)("claimType") = "OPINION"
    decodeFails[AnswerDraft](ujson.write(obj))
    val noAssertions = ujson.read(json)
    noAssertions("claims")(0).obj.remove("assertions")
    decodeFails[AnswerDraft](ujson.write(noAssertions))
    val c0 = draft.claims.head
    rejects(
      draft.copy(claims =
        Vector(c0.copy(assertions = Vector(Assertion("x", "1", P9SemanticEvidenceId))))
      ),
      "one of the claim's evidenceIds"
    )
    rejects(draft.copy(claims = Vector.fill(31)(c0)), "at most 30 claims")
    rejects(draft.copy(claims = Vector(c0.copy(text = "a\u0000b"))), "control characters")
    rejects(draft.copy(claims = Vector(c0.copy(evidenceIds = Vector("evidence-1")))), "evidence ID")
  }

  test("answer claims: status rules and the topic uncertainty label") {
    valid(claim)
    valid(removedClaim)
    rejects(claim.copy(evidenceIds = Vector.empty, assertions = Vector.empty), "cites evidence")
    rejects(claim.copy(status = VerificationStatus.PARTIALLY_SUPPORTED), "carries a label")
    valid(
      claim.copy(status = VerificationStatus.PARTIALLY_SUPPORTED, label = Some("partly supported"))
    )
    rejects(removedClaim.copy(findings = Vector.empty), "lists its findings")
    val topic = claim.copy(claimType = ClaimType.TOPIC_ASSOCIATION)
    rejects(topic, "TOPIC_ASSOCIATION claim carries a label")
    valid(topic.copy(label = Some("topic association from vector similarity; uncertain")))
    assertEquals(topic.copy(label = Some("uncertain")).displayLine, s"[uncertain] $claimText")
  }

  test("answer text is built only from verified and labelled claims") {
    valid(response)
    rejects(
      response.copy(answerText = claimText + " Also, he is the most influential."),
      "renderAnswer"
    )
    rejects(response.copy(answerText = ""), "renderAnswer")
    rejects(
      response.copy(verifiedClaims = Vector(removedClaim), removedClaims = Vector.empty),
      "wrong list"
    )
    rejects(response.copy(removedClaims = Vector(claim.copy(claimId = "claim-3"))), "wrong list")
    val labelled = claim.copy(
      claimId = "claim-4",
      status = VerificationStatus.PARTIALLY_SUPPORTED,
      label = Some("partly supported")
    )
    val both = response.copy(
      labelledClaims = Vector(labelled),
      answerText = AnswerResponse.renderAnswer(Vector(claim), Vector(labelled))
    )
    valid(both)
    assertEquals(both.answerText, s"$claimText\n[partly supported] $claimText")
    rejects(response.copy(removedClaims = Vector(removedClaim, removedClaim)), "duplicate claimId")
  }

  test("abstention requires reasons, ambiguous candidates, and the available windows") {
    val abstaining = response.copy(
      answerText = "",
      verifiedClaims = Vector.empty,
      removedClaims = Vector.empty,
      abstained = true
    )
    rejects(abstaining, "lists its reasons")
    rejects(
      abstaining.copy(abstentionReasons = Vector(AbstentionReason.AMBIGUOUS_NAME)),
      "lists the candidates"
    )
    valid(
      abstaining.copy(
        abstentionReasons = Vector(AbstentionReason.AMBIGUOUS_NAME),
        ambiguousNames = Vector(ambiguous)
      )
    )
    rejects(
      abstaining.copy(
        abstentionReasons = Vector(AbstentionReason.AMBIGUOUS_NAME),
        ambiguousNames = Vector(resolved)
      ),
      "must be AMBIGUOUS"
    )
    rejects(
      abstaining.copy(
        abstentionReasons = Vector(AbstentionReason.WINDOW_NOT_MATERIALIZED),
        windowId = None
      ),
      "lists the configured windows"
    )
    valid(
      abstaining.copy(
        abstentionReasons = Vector(AbstentionReason.WINDOW_NOT_MATERIALIZED),
        windowId = None,
        availableWindowIds = Vector("all-years", "y1900-2004", "y2005-2014", "y2015-2026")
      )
    )
  }

  // ---- audit ------------------------------------------------------------------------------------

  test("the audit answer hash matches the independent implementation") {
    assertEquals(QueryAuditRecord.answerHash(response), P9AnswerHash)
    assertNotEquals(
      QueryAuditRecord.answerHash(response.copy(uncertaintyNotes = Vector.empty)),
      P9AnswerHash
    )
  }

  private def requestsFixture: ujson.Value = ujson.read(fixture("query-audit-v2-requests.json"))

  test("request and question hashes match the independent implementation") {
    val rq = requestsFixture
    assertEquals(QueryRequestHash.of(rq("planned")), P9RequestHash)
    assertEquals(QueryRequestHash.of(rq("unplanned")), P9UnplannedRequestHash)
    assertEquals(QuestionHash.of(rq("planned")("question").str), P9QuestionHash)
    assertEquals(QuestionHash.of(rq("unplanned")("question").str), P9UnplannedQuestionHash)
    // The fixture is indented with keys in insertion order: the hash is over the canonical form,
    // so key order and whitespace never matter, and the JSON-text form agrees.
    val reordered = ujson.Obj.from(rq("planned").obj.toVector.reverse)
    assertEquals(QueryRequestHash.of(reordered), P9RequestHash)
    assertEquals(
      QueryRequestHash.ofJson(ujson.write(rq("planned"), indent = 4)),
      Right(P9RequestHash)
    )
    assert(QueryRequestHash.ofJson("not json").isLeft)
    // Any content change changes the hash; the two hashes are domain-separated.
    val q = rq("planned")("question").str
    assertNotEquals(QuestionHash.of(q + " "), P9QuestionHash)
    assertNotEquals(QuestionHash.of(q), TextHash.of(q))
    assertNotEquals(QueryRequestHash.of(ujson.Str(q)), QuestionHash.of(q))
    val changed = ujson.copy(rq("planned"))
    changed("k") = 11
    assertNotEquals(QueryRequestHash.of(changed), P9RequestHash)
    // The audit never holds the question text, only its hash.
    Vector(audit, unplannedAudit).foreach { a =>
      val json = Wire.encode(a).fold(es => fail(es.map(_.message).mkString), identity)
      Vector("planned", "unplanned").foreach(k => assert(!json.contains(rq(k)("question").str)))
    }
  }

  test("the audit answer hash of a planner abstention matches the independent implementation") {
    valid(plannerAbstention)
    assertEquals(QueryAuditRecord.answerHash(plannerAbstention), P9UnplannedAnswerHash)
    assertEquals(unplannedAudit.answerHash, P9UnplannedAnswerHash)
  }

  test("audit factories: planned and unplanned shapes") {
    assertEquals(audit.schemaVersion, "query-audit-v4")
    assertEquals(audit.queryPlan, Some(plan))
    assert(audit.isPlanned && !unplannedAudit.isPlanned)
    // The transitional accessor returns the plan of a planned audit and fails on an unplanned one.
    assertEquals(audit.plan, plan)
    intercept[NoSuchElementException](unplannedAudit.plan)
    assertEquals(unplannedAudit.schemaVersion, "query-audit-v4")
    assertEquals(unplannedAudit.queryPlan, None)
    // The trailing default: callers that pass no failures record none.
    assertEquals(audit.llmFailures, Vector.empty)
    assertEquals(unplannedAudit.llmFailures, Vector.empty)
    assertEquals(providerErrorAudit.llmFailures, Vector(plannerFailure))
    assertEquals(unplannedAudit.resolvedResearcherIds, Vector.empty)
    assertEquals(unplannedAudit.evidenceBundleId, None)
    assertEquals(unplannedAudit.evidenceIds, Vector.empty)
    assertEquals(unplannedAudit.verificationCounts, VerificationCounts(0, 0, 0, 0))
    assert(unplannedAudit.abstained)
    valid(audit)
    valid(unplannedAudit)
    assertEquals(QueryAuditRecord.PlannerStage, "planner")
    assertEquals(QueryAuditRecord.PlannerSchemaKey, "PlanProposal")
    assertEquals(QueryAuditRecord.NotUsed, "not-used")
    assertEquals(
      QueryAuditRecord.PlanningAbstentionReasons,
      Set(
        AbstentionReason.WINDOW_NOT_MATERIALIZED,
        AbstentionReason.PLAN_INVALID,
        AbstentionReason.INVALID_LLM_OUTPUT,
        AbstentionReason.LLM_CAP_REACHED,
        AbstentionReason.UNSUPPORTED_CONSTRAINT,
        AbstentionReason.LLM_PROVIDER_ERROR
      )
    )
    // A planner provider error gives a valid unplanned audit (the reason is not INVALID_LLM_OUTPUT)
    // when it names the failure; without `llmFailures` it is rejected (query-audit-v3).
    valid(providerErrorAudit)
    assertEquals(
      providerErrorAudit.answerHash,
      QueryAuditRecord.answerHash(providerErrorAbstention)
    )
    assertEquals(QueryAuditRecord.answerHash(providerErrorAbstention), P9ProviderErrorAnswerHash)
    rejects(providerErrorAudit.copy(llmFailures = Vector.empty), "LLM_PROVIDER_ERROR names")
    rejects(
      unplannedAudit.copy(
        abstentionReasons = Vector(AbstentionReason.LLM_PROVIDER_ERROR),
        answerHash = QueryAuditRecord.answerHash(providerErrorAbstention)
      ),
      "LLM_PROVIDER_ERROR names"
    )
    // An abstention before planning: no planner call, so no tokens and versions "not-used"; the
    // request hash, a structured-only request without a question, latency, and answer hash remain.
    val beforePlanning = QueryAuditRecord.unplanned(
      P9UnplannedQuery,
      P9UnplannedRequestHash,
      None,
      Map.empty,
      GraphRunIdValue,
      Map("planner" -> "not-used", "synthesis" -> "not-used"),
      Map("QueryAudit" -> "query-audit-v4"),
      Map("planner" -> "not-used"),
      Vector.empty,
      Map("planner" -> 0L),
      Vector(AbstentionReason.WINDOW_NOT_MATERIALIZED),
      P9UnplannedAnswerHash,
      "2026-11-20T09:30:01Z"
    )
    valid(beforePlanning)
    val json = Wire.encode(beforePlanning).fold(es => fail(es.map(_.message).mkString), identity)
    assertEquals(ujson.read(json)("queryPlan"), ujson.Null)
    assertEquals(ujson.read(json)("questionHash"), ujson.Null)
    // No failure is written as an empty list, never omitted.
    assertEquals(ujson.read(json)("llmFailures"), ujson.Arr())
    assertEquals(Wire.decode[QueryAuditRecord](json), Right(beforePlanning))
  }

  test("audit validation: the unplanned shape") {
    rejects(unplannedAudit.copy(abstained = false), "must be an abstention")
    rejects(unplannedAudit.copy(abstentionReasons = Vector.empty), "planning abstention reasons")
    rejects(
      unplannedAudit.copy(abstentionReasons =
        Vector(AbstentionReason.INVALID_LLM_OUTPUT, AbstentionReason.EMPTY_EVIDENCE)
      ),
      "planning abstention reasons"
    )
    rejects(
      unplannedAudit.copy(abstentionReasons = Vector(AbstentionReason.AMBIGUOUS_NAME)),
      "planning abstention reasons"
    )
    rejects(unplannedAudit.copy(resolvedResearcherIds = Vector(R1)), "resolves no researcher")
    rejects(unplannedAudit.copy(evidenceBundleId = Some(P9BundleId)), "no bundle")
    rejects(unplannedAudit.copy(evidenceIds = Vector(P9MetricEvidenceId)), "no bundle")
    rejects(
      unplannedAudit.copy(verificationCounts = VerificationCounts(0, 0, 1, 0)),
      "verified no claim"
    )
    rejects(unplannedAudit.copy(stageLatenciesMs = Map("other" -> 3L)), "'planner' latency")
    // A planner call was sent (calls > 0): its prompt, model, and schema versions are required.
    rejects(
      unplannedAudit.copy(promptVersions = Map("planner" -> "not-used")),
      "its version must be recorded"
    )
    rejects(unplannedAudit.copy(modelVersions = Map.empty), "its version must be recorded")
    rejects(
      unplannedAudit.copy(schemaVersions = Map("QueryPlan" -> "query-plan-v3")),
      "its version must be recorded"
    )
    // No call sent (a refused call at a cap): versions may be "not-used".
    valid(
      unplannedAudit.copy(
        tokenCounts = Vector(StageTokens("planner", 0, 0L, 0L)),
        promptVersions = Map("planner" -> "not-used"),
        modelVersions = Map("planner" -> "not-used"),
        schemaVersions = Map.empty,
        abstentionReasons = Vector(AbstentionReason.LLM_CAP_REACHED)
      )
    )
    rejects(unplannedAudit.copy(requestHash = "abc"), "requestHash")
    rejects(unplannedAudit.copy(questionHash = Some("abc")), "questionHash")
    rejects(unplannedAudit.copy(queryPlan = null), "JVM null")
    rejects(unplannedAudit.copy(questionHash = null), "JVM null")
    // The planned shape keeps its rules: a plan's own validation and query ID.
    rejects(audit.copy(requestHash = "sha256:xyz"), "requestHash")
    rejects(audit.copy(queryPlan = Some(plan.copy(windowId = ""))), "queryPlan")
  }

  /** The deprecated query-audit-v1 parameter list (Phase 10 D76: kept, deprecated, until the
    * storage test that still calls it moves to `planned` / `unplanned`).
    */
  @scala.annotation.nowarn("cat=deprecation")
  private def legacyAudit(
      schemaVersion: String,
      queryId: String,
      plan: QueryPlan,
      resolvedResearcherIds: Vector[String],
      evidenceBundleId: Option[String],
      evidenceIds: Vector[String],
      metricVersions: Map[String, String],
      graphRunId: String,
      promptVersions: Map[String, String],
      schemaVersions: Map[String, String],
      modelVersions: Map[String, String],
      tokenCounts: Vector[StageTokens],
      stageLatenciesMs: Map[String, Long],
      verificationCounts: VerificationCounts,
      abstained: Boolean,
      abstentionReasons: Vector[AbstentionReason],
      answerHash: String,
      recordedAt: String
  ): QueryAuditRecord =
    QueryAuditRecord(
      schemaVersion,
      queryId,
      plan,
      resolvedResearcherIds,
      evidenceBundleId,
      evidenceIds,
      metricVersions,
      graphRunId,
      promptVersions,
      schemaVersions,
      modelVersions,
      tokenCounts,
      stageLatenciesMs,
      verificationCounts,
      abstained,
      abstentionReasons,
      answerHash,
      recordedAt
    )

  test("the transitional query-audit-v1 parameter list builds a valid planned query-audit-v3") {
    val t = legacyAudit(
      SchemaVersions.QueryAudit,
      audit.queryId,
      plan,
      audit.resolvedResearcherIds,
      audit.evidenceBundleId,
      audit.evidenceIds,
      audit.metricVersions,
      audit.graphRunId,
      audit.promptVersions,
      audit.schemaVersions,
      audit.modelVersions,
      audit.tokenCounts,
      audit.stageLatenciesMs,
      audit.verificationCounts,
      audit.abstained,
      audit.abstentionReasons,
      audit.answerHash,
      audit.recordedAt
    )
    valid(t)
    assertEquals(t.queryPlan, Some(plan))
    assertEquals(t.questionHash, None)
    assertEquals(t.requestHash, QueryRequestHash.of(upickle.default.writeJs(plan)))
    assertEquals(t.llmFailures, Vector.empty)
    assertEquals(t.llmCalls, Vector.empty)
    assertEquals(
      t.copy(
        requestHash = P9RequestHash,
        questionHash = Some(P9QuestionHash),
        llmCalls = audit.llmCalls
      ),
      audit
    )
    // It cannot record a provider failure, so an LLM_PROVIDER_ERROR abstention built with it fails.
    val noFailures = legacyAudit(
      SchemaVersions.QueryAudit,
      audit.queryId,
      plan,
      Vector.empty,
      None,
      Vector.empty,
      audit.metricVersions,
      audit.graphRunId,
      audit.promptVersions,
      audit.schemaVersions,
      audit.modelVersions,
      audit.tokenCounts,
      audit.stageLatenciesMs,
      VerificationCounts(0, 0, 0, 0),
      true,
      Vector(AbstentionReason.LLM_PROVIDER_ERROR),
      audit.answerHash,
      audit.recordedAt
    )
    rejects(noFailures, "LLM_PROVIDER_ERROR names")
    valid(noFailures.copy(llmFailures = Vector(plannerFailure.copy(stage = "synthesis"))))
  }

  test("audit validation: llmFailures (query-audit-v3)") {
    valid(providerErrorAudit)
    // Required on either shape when LLM_PROVIDER_ERROR is among the reasons: a synthesis provider
    // error on a planned query must name its failure too.
    val synthesisError = audit.copy(
      abstained = true,
      abstentionReasons = Vector(AbstentionReason.LLM_PROVIDER_ERROR),
      verificationCounts = VerificationCounts(0, 0, 0, 0)
    )
    rejects(synthesisError, "LLM_PROVIDER_ERROR names")
    val transient = LlmCallFailure(
      "synthesis",
      LlmCallStatus.TRANSIENT_FAILURE,
      LlmFailureDetail(LlmFailureKind.HTTP_ERROR_STATUS, Some(529), Some("overloaded_error"), None)
    )
    valid(synthesisError.copy(llmFailures = Vector(transient, plannerFailure)))
    // Allowed without LLM_PROVIDER_ERROR: a transient failure followed by a successful retry.
    valid(audit.copy(llmFailures = Vector(transient)))
    // At most MaxLlmFailures entries.
    valid(audit.copy(llmFailures = Vector.fill(QueryAuditRecord.MaxLlmFailures)(transient)))
    rejects(
      audit.copy(llmFailures = Vector.fill(QueryAuditRecord.MaxLlmFailures + 1)(transient)),
      "at most 8 entries"
    )
    // Every entry is a valid LlmCallFailure.
    rejects(audit.copy(llmFailures = Vector(transient.copy(stage = "bad stage"))), "llmFailures[0]")
    rejects(
      audit.copy(llmFailures = Vector(transient, transient.copy(status = LlmCallStatus.SUCCEEDED))),
      "llmFailures[1]"
    )
    rejects(
      audit.copy(llmFailures = Vector(transient.copy(status = LlmCallStatus.MALFORMED_OUTPUT))),
      "TRANSIENT_FAILURE or PERMANENT_FAILURE"
    )
    rejects(
      audit.copy(llmFailures =
        Vector(transient.copy(detail = transient.detail.copy(httpStatus = Some(200))))
      ),
      "HTTP_ERROR_STATUS requires a non-2xx status"
    )
    rejects(
      audit.copy(llmFailures =
        Vector(
          transient.copy(detail = transient.detail.copy(message = Some("x-api-key: redacted?")))
        )
      ),
      "key-shaped"
    )
    rejects(audit.copy(llmFailures = Vector(transient.copy(detail = null))), "detail")
    rejects(audit.copy(llmFailures = Vector(null)), "llmFailures[0]")
    rejects(audit.copy(llmFailures = null), "JVM null")
    // Wire.encode refuses an invalid audit, so a bad failure entry is never written.
    assert(Wire.encode(providerErrorAudit.copy(llmFailures = Vector.empty)).isLeft)
  }

  test("audit validation") {
    valid(audit)
    rejects(audit.copy(queryPlan = Some(plan.copy(queryId = "qry-other"))), "the audit's queryId")
    rejects(audit.copy(abstained = true), "lists its reasons")
    rejects(
      audit.copy(tokenCounts = audit.tokenCounts ++ audit.tokenCounts),
      "stages must be distinct"
    )
    rejects(audit.copy(answerHash = "abc"), "answerHash")
    rejects(
      audit.copy(evidenceIds = Vector(P9MetricEvidenceId, P9MetricEvidenceId)),
      "must be distinct"
    )
    rejects(audit.copy(stageLatenciesMs = Map("plan" -> -1L)), "must be >= 0")
    assertEquals(audit.verificationCounts.total, 2)
  }

  // ---- LLM spend ledger -------------------------------------------------------------------------

  private val prices = LlmPrices(100000L, TierPrice(0.10, 0.50), TierPrice(0.50, 2.50))

  test("the LLM spend ledger: costs from the configured prices, running sums") {
    valid(plannerLine)
    valid(ledgerLine)
    assertEquals(
      LlmSpendLedgerLine.validateLedger(Vector(plannerLine, ledgerLine), prices),
      Vector.empty
    )
    val count = ledgerLine.copy(
      sequence = 3L,
      time = "2026-11-19T12:00:06Z",
      operation = LlmOperation.COUNT_TOKENS,
      stage = "estimate",
      outputTokens = 0L,
      costUsd = 0.0,
      cumulativeCalls = 2L,
      stopReason = None
    )
    assertEquals(
      LlmSpendLedgerLine.validateLedger(Vector(plannerLine, ledgerLine, count), prices),
      Vector.empty
    )
    def ledgerFails(lines: Vector[LlmSpendLedgerLine]): Unit =
      assert(LlmSpendLedgerLine.validateLedger(lines, prices).nonEmpty, lines.toString)
    ledgerFails(Vector(plannerLine, ledgerLine.copy(costUsd = 0.001, cumulativeCostUsd = 0.0013)))
    ledgerFails(Vector(plannerLine, ledgerLine.copy(priceTier = PriceTier.LONG_CONTEXT)))
    ledgerFails(Vector(plannerLine, ledgerLine.copy(cumulativeCalls = 1L)))
    ledgerFails(Vector(plannerLine, ledgerLine.copy(sequence = 3L)))
    ledgerFails(Vector(plannerLine, ledgerLine.copy(time = "2026-11-19T11:00:00Z")))
    ledgerFails(Vector(plannerLine, ledgerLine.copy(ledgerRunId = "other-run")))
    rejects(count.copy(costUsd = 0.01, cumulativeCostUsd = 0.01), "COUNT_TOKENS call costs 0")
    rejects(ledgerLine.copy(status = LlmCallStatus.REFUSED_BY_CAP), "sent nothing")
    rejects(ledgerLine.copy(costUsd = Double.NaN), "finite amount")
    // A call refused by a cap is not counted as a sent call.
    val refused = ledgerLine.copy(
      sequence = 3L,
      time = "2026-11-19T12:00:07Z",
      inputTokens = 0L,
      outputTokens = 0L,
      costUsd = 0.0,
      status = LlmCallStatus.REFUSED_BY_CAP,
      stopReason = None
    )
    assertEquals(
      LlmSpendLedgerLine.validateLedger(Vector(plannerLine, ledgerLine, refused), prices),
      Vector.empty
    )
  }

  // ---- LLM failure detail (llm-spend-ledger-v2, Phase 9 repair 04) -------------------------------

  private def detailMessages(d: LlmFailureDetail): Vector[String] =
    LlmFailureDetail.validate(d).map(_.message)

  private def detailRejects(d: LlmFailureDetail, fragment: String): Unit =
    val m = detailMessages(d)
    assert(m.exists(_.contains(fragment)), s"expected an error containing '$fragment', got $m")

  private def detailValid(d: LlmFailureDetail): Unit = assertEquals(detailMessages(d), Vector.empty)

  private def withMessage(m: String): LlmFailureDetail = http400Failure.copy(message = Some(m))

  test("failure detail: HTTP status rules per failure kind") {
    detailValid(http400Failure)
    detailValid(http400Failure.copy(httpStatus = Some(529), providerErrorType = None))
    detailValid(http400Failure.copy(httpStatus = Some(302), message = None))
    import LlmFailureKind.*
    detailRejects(http400Failure.copy(httpStatus = None), "requires a non-2xx status")
    detailRejects(http400Failure.copy(httpStatus = Some(200)), "requires a non-2xx status")
    detailRejects(http400Failure.copy(httpStatus = Some(99)), "100 to 599")
    detailRejects(http400Failure.copy(httpStatus = Some(600)), "100 to 599")
    // A 200 with an unparseable body is MALFORMED_RESPONSE with its 2xx status.
    val malformed = LlmFailureDetail(MALFORMED_RESPONSE, Some(200), None, Some("no input_tokens"))
    detailValid(malformed)
    detailValid(malformed.copy(httpStatus = None))
    detailRejects(malformed.copy(httpStatus = Some(500)), "MALFORMED_RESPONSE has a 2xx status")
    detailValid(LlmFailureDetail(OVERSIZED_RESPONSE, Some(200), None, None))
    Vector(TIMEOUT, CONNECTION_FAILED, INTERRUPTED).foreach { k =>
      detailValid(LlmFailureDetail(k, None, None, Some("the request timed out")))
      detailRejects(LlmFailureDetail(k, Some(504), None, None), "received no HTTP response")
    }
    detailValid(LlmFailureDetail(CLIENT_EXCEPTION, None, None, Some("IOException")))
    detailRejects(http400Failure.copy(kind = null), "kind")
    detailRejects(http400Failure.copy(httpStatus = null), "JVM null")
    detailRejects(http400Failure.copy(message = null), "JVM null")
  }

  test("failure detail: the provider message is bounded and has no control characters") {
    detailValid(withMessage("ab " * 100)) // exactly MaxMessageChars
    assertEquals(LlmFailureDetail.MaxMessageChars, 300)
    detailRejects(withMessage("ab " * 100 + "c"), "1 to 300 characters")
    detailRejects(withMessage(""), "not blank")
    detailRejects(withMessage("   "), "not blank")
    Vector("line one\nline two", "tab\there", "nul\u0000", "esc\u001b[2J", "bidi‮override")
      .foreach(m => detailRejects(withMessage(m), "control or format characters"))
    detailRejects(http400Failure.copy(providerErrorType = Some("bad type")), "must be a name")
    detailRejects(http400Failure.copy(providerErrorType = Some("")), "must be a name")
    detailValid(http400Failure.copy(providerErrorType = Some("ValidationException")))
  }

  test("failure detail: key-shaped strings are rejected (backstop behind the redaction)") {
    // Synthetic key shapes only; none is a real credential.
    val keyShaped = Vector(
      "invalid x-api-key sk-ant-api03-FAKE",
      "SK-ANT-ADMIN01-FAKE",
      "key sk-proj-abcdefghijklmnop1234 rejected",
      "voyage pa-abcdefghijklmnopqrstuvwx",
      "aws AKIAABCDEFGHIJKLMNOP denied",
      "Bearer abcdefgh12345678",
      "header x-api-key: [redacted]",
      "Authorization=whatever",
      "api_key = something",
      "-----BEGIN RSA PRIVATE KEY-----",
      "blob Zx9Qw8Er7Ty6Ui5Op4As3Df2Gh1Jk0LzXcVbNm12 end"
    )
    keyShaped.foreach { m =>
      assert(LlmFailureDetail.looksSecret(m), m)
      detailRejects(withMessage(m), "key-shaped")
    }
    // The provider error type is checked too (a key prefix fits the name form).
    detailRejects(http400Failure.copy(providerErrorType = Some("sk-ant-api03-FAKE")), "like a key")
    // Ordinary provider messages pass.
    Vector(
      "messages.0.content: text content blocks must be non-empty",
      "Overloaded",
      "model: claude-haiku-5-5 is not available",
      "request_id req_011CU9abcdefghijklmnop, max_tokens: 1024 > 512",
      "the response body exceeds the size limit"
    ).foreach { m =>
      assert(!LlmFailureDetail.looksSecret(m), m)
      detailValid(withMessage(m))
    }
  }

  test("llm-spend-ledger-v2: a failure detail only on a failure line, validated") {
    valid(failureLine)
    assertEquals(
      LlmSpendLedgerLine.validateLedger(Vector(plannerLine, ledgerLine, failureLine), prices),
      Vector.empty
    )
    // The failed request was sent, so it counts against the call cap; it costs nothing.
    assert(LlmSpendLedgerLine.sent(failureLine))
    assertEquals(
      LlmCallStatus.Failures,
      Set(LlmCallStatus.TRANSIENT_FAILURE, LlmCallStatus.PERMANENT_FAILURE)
    )
    val timeout =
      LlmFailureDetail(LlmFailureKind.TIMEOUT, None, None, Some("the request timed out"))
    valid(failureLine.copy(status = LlmCallStatus.TRANSIENT_FAILURE, failure = Some(timeout)))
    Vector(
      LlmCallStatus.SUCCEEDED,
      LlmCallStatus.MALFORMED_OUTPUT,
      LlmCallStatus.REFUSED_BY_CAP
    ).foreach(s =>
      rejects(failureLine.copy(status = s), "only a TRANSIENT_FAILURE or PERMANENT_FAILURE line")
    )
    rejects(ledgerLine.copy(failure = Some(http400Failure)), "only a TRANSIENT_FAILURE")
    rejects(failureLine.copy(failure = Some(withMessage("x-api-key sk-ant-FAKE"))), "key-shaped")
    rejects(
      failureLine.copy(failure = Some(http400Failure.copy(httpStatus = Some(204)))),
      "non-2xx"
    )
    rejects(failureLine.copy(failure = null), "failure")
    rejects(failureLine.copy(failure = Some(null)), "failure")
    val invalid = failureLine.copy(failure = Some(withMessage("a\nb")))
    assert(Wire.encode(invalid).isLeft, "an invalid failure detail is never written")
  }

  test("llm-spend-ledger-v3: the transitional v1 parameter list builds a line without detail") {
    val t = LlmSpendLedgerLine(
      SchemaVersions.LlmSpendLedger,
      failureLine.ledgerRunId,
      failureLine.sequence,
      failureLine.time,
      failureLine.provider,
      failureLine.model,
      failureLine.operation,
      failureLine.stage,
      failureLine.queryId,
      failureLine.inputTokens,
      failureLine.outputTokens,
      failureLine.priceTier,
      failureLine.costUsd,
      failureLine.cumulativeCalls,
      failureLine.cumulativeCostUsd,
      failureLine.status
    )
    assertEquals(t.schemaVersion, "llm-spend-ledger-v3")
    assertEquals(t.failure, None)
    assertEquals((t.stopReason, t.rejectionReason), (None, None))
    assertEquals(t.copy(failure = Some(http400Failure)), failureLine)
    // Accepted for now: core does not yet require the detail on a failure line (see LlmSpend).
    valid(t)
  }

  test("llm-spend-ledger-v3: the transitional v2 parameter lists build a line without notes") {
    // `new LlmSpendLedgerLine(<v2 list>)` (the rag writer's form) and the v2 apply both give
    // stopReason and rejectionReason None.
    val viaNew = new LlmSpendLedgerLine(
      SchemaVersions.LlmSpendLedger,
      truncatedLine.ledgerRunId,
      truncatedLine.sequence,
      truncatedLine.time,
      truncatedLine.provider,
      truncatedLine.model,
      truncatedLine.operation,
      truncatedLine.stage,
      truncatedLine.queryId,
      truncatedLine.inputTokens,
      truncatedLine.outputTokens,
      truncatedLine.priceTier,
      truncatedLine.costUsd,
      truncatedLine.cumulativeCalls,
      truncatedLine.cumulativeCostUsd,
      truncatedLine.status,
      None
    )
    val viaApply = LlmSpendLedgerLine(
      SchemaVersions.LlmSpendLedger,
      truncatedLine.ledgerRunId,
      truncatedLine.sequence,
      truncatedLine.time,
      truncatedLine.provider,
      truncatedLine.model,
      truncatedLine.operation,
      truncatedLine.stage,
      truncatedLine.queryId,
      truncatedLine.inputTokens,
      truncatedLine.outputTokens,
      truncatedLine.priceTier,
      truncatedLine.costUsd,
      truncatedLine.cumulativeCalls,
      truncatedLine.cumulativeCostUsd,
      truncatedLine.status,
      None
    )
    assertEquals(viaNew, viaApply)
    assertEquals((viaNew.stopReason, viaNew.rejectionReason), (None, None))
    assertEquals(
      viaNew.copy(stopReason = Some("max_tokens"), rejectionReason = Some(TruncatedReason7)),
      truncatedLine
    )
    valid(viaNew)
  }

  test("llm-spend-ledger-v3: stopReason and rejectionReason, validated") {
    valid(ledgerLine)
    valid(truncatedLine)
    assertEquals(
      LlmSpendLedgerLine.validateLedger(
        Vector(plannerLine, ledgerLine, failureLine, truncatedLine),
        prices
      ),
      Vector.empty
    )
    // Stop reasons the providers return are accepted on any sent request.
    Vector("end_turn", "max_tokens", "stop_sequence", "tool_use", "refusal", "pause_turn").foreach(
      s => valid(ledgerLine.copy(stopReason = Some(s)))
    )
    valid(failureLine.copy(stopReason = Some("end_turn")))
    // Malformed stop reasons are rejected: not a snake_case token, too long, blank, key-shaped.
    Vector("", "End_Turn", "max tokens", "1abc", "a" * 65, "max_tokens\n", "end-turn").foreach(s =>
      rejects(ledgerLine.copy(stopReason = Some(s)), "stopReason")
    )
    valid(ledgerLine.copy(stopReason = Some("a" * 64)))
    // Never on a line that was not sent or that has no output.
    rejects(
      plannerLine.copy(
        status = LlmCallStatus.REFUSED_BY_CAP,
        inputTokens = 0L,
        outputTokens = 0L,
        costUsd = 0.0,
        stopReason = Some("end_turn")
      ),
      "refused by a cap"
    )
    rejects(
      plannerLine.copy(
        operation = LlmOperation.COUNT_TOKENS,
        outputTokens = 0L,
        costUsd = 0.0,
        stopReason = Some("end_turn")
      ),
      "COUNT_TOKENS call has no stop reason"
    )
    // A rejection reason only on MALFORMED_OUTPUT, bounded, single-line, not key-shaped.
    Vector(LlmCallStatus.SUCCEEDED, LlmCallStatus.PERMANENT_FAILURE).foreach(s =>
      rejects(
        truncatedLine.copy(status = s, failure = None),
        "only a MALFORMED_OUTPUT request carries a parser rejection reason"
      )
    )
    // (Spaced text: a run of 40 or more token characters would be refused as key-shaped.)
    valid(truncatedLine.copy(rejectionReason = Some("word " * 60)))
    rejects(truncatedLine.copy(rejectionReason = Some("word " * 60 + "x")), "1 to 300 characters")
    rejects(truncatedLine.copy(rejectionReason = Some("   ")), "1 to 300 characters")
    rejects(truncatedLine.copy(rejectionReason = Some("line one\nline two")), "control or format")
    rejects(truncatedLine.copy(rejectionReason = Some("a​b")), "control or format")
    Vector(
      "draft cites sk-ant-api03-FAKEFAKE",
      "x-api-key: abc",
      "Bearer abcdefgh12345678",
      "claim 2 cites sc:evidence:" + "a" * 64
    ).foreach(m => rejects(truncatedLine.copy(rejectionReason = Some(m)), "key-shaped"))
    // A MALFORMED_OUTPUT line may omit either value.
    valid(truncatedLine.copy(stopReason = None, rejectionReason = None))
    // JVM nulls are rejected, and an invalid line is never written.
    rejects(truncatedLine.copy(stopReason = null), "stopReason/rejectionReason")
    rejects(truncatedLine.copy(rejectionReason = null), "stopReason/rejectionReason")
    assert(Wire.encode(truncatedLine.copy(stopReason = Some("Max Tokens"))).isLeft)
  }

  test("audit validation: llmCalls (query-audit-v4)") {
    valid(audit)
    valid(truncatedAudit)
    valid(unplannedAudit)
    valid(providerErrorAudit)
    // Empty is valid (callers written before query-audit-v4 record none).
    valid(audit.copy(llmCalls = Vector.empty))
    val ok = truncatedAudit.llmCalls(1)
    // At most MaxLlmCalls entries.
    valid(audit.copy(llmCalls = Vector.fill(QueryAuditRecord.MaxLlmCalls)(ok)))
    rejects(
      audit.copy(llmCalls = Vector.fill(QueryAuditRecord.MaxLlmCalls + 1)(ok)),
      "at most 16 entries"
    )
    // Each entry follows the LlmCallOutcome rules, reported with its index.
    rejects(audit.copy(llmCalls = Vector(ok, ok.copy(stage = "bad stage"))), "llmCalls[1]")
    rejects(audit.copy(llmCalls = Vector(ok.copy(stopReason = Some("MAX")))), "stopReason")
    rejects(
      audit.copy(llmCalls = Vector(ok.copy(status = LlmCallStatus.SUCCEEDED))),
      "only a MALFORMED_OUTPUT request"
    )
    rejects(
      audit.copy(llmCalls =
        Vector(ok.copy(status = LlmCallStatus.REFUSED_BY_CAP, rejectionReason = None))
      ),
      "refused by a cap"
    )
    rejects(
      audit.copy(llmCalls = Vector(ok.copy(rejectionReason = Some("token sk-ant-FAKE")))),
      "key-shaped"
    )
    rejects(audit.copy(llmCalls = Vector(ok.copy(status = null))), "status")
    rejects(audit.copy(llmCalls = Vector(null)), "llmCalls[0]")
    rejects(audit.copy(llmCalls = null), "JVM null")
    assert(Wire.encode(audit.copy(llmCalls = Vector(ok.copy(stopReason = Some(""))))).isLeft)
  }

  test("LlmCallOutcome: stage, status, stop reason, rejection reason") {
    assertEquals(LlmCallOutcome.MaxTokens, "max_tokens")
    assertEquals(LlmCallOutcome.MaxRejectionReasonChars, 300)
    truncatedAudit.llmCalls.foreach(o => assertEquals(LlmCallOutcome.validate(o), Vector.empty))
    def outcomeRejects(x: LlmCallOutcome, fragment: String): Unit =
      val m = LlmCallOutcome.validate(x).map(_.message)
      assert(m.exists(_.contains(fragment)), s"expected '$fragment', got $m")
    val o = truncatedAudit.llmCalls(1)
    outcomeRejects(o.copy(stage = null), "stage name")
    outcomeRejects(o.copy(stopReason = Some("max-tokens")), "stopReason")
    outcomeRejects(o.copy(rejectionReason = Some("")), "rejectionReason")
    val json = upickle.default.write(o)
    assertEquals(upickle.default.read[LlmCallOutcome](json), o)
    assert(
      scala.util
        .Try(upickle.default.read[LlmCallOutcome](json.dropRight(1) + ",\"x\":1}"))
        .isFailure
    )
  }

  test("LlmCallFailure (the planned query-audit-v3 entry): stage, failure status, valid detail") {
    val f = LlmCallFailure("planner", LlmCallStatus.PERMANENT_FAILURE, http400Failure)
    assertEquals(LlmCallFailure.validate(f), Vector.empty)
    def callRejects(x: LlmCallFailure, fragment: String): Unit =
      val m = LlmCallFailure.validate(x).map(_.message)
      assert(m.exists(_.contains(fragment)), s"expected '$fragment', got $m")
    callRejects(f.copy(status = LlmCallStatus.SUCCEEDED), "TRANSIENT_FAILURE or PERMANENT_FAILURE")
    callRejects(f.copy(status = LlmCallStatus.MALFORMED_OUTPUT), "TRANSIENT_FAILURE or")
    callRejects(f.copy(stage = "bad stage"), "stage name")
    callRejects(f.copy(stage = null), "stage name")
    callRejects(f.copy(detail = withMessage("Bearer abcdefgh12345678")), "key-shaped")
    callRejects(f.copy(detail = null), "detail")
    val json = upickle.default.write(f)
    assertEquals(upickle.default.read[LlmCallFailure](json), f)
    assert(
      scala.util
        .Try(upickle.default.read[LlmCallFailure](json.dropRight(1) + ",\"x\":1}"))
        .isFailure
    )
  }

  // ---- s3-vectors-metadata-v2 -------------------------------------------------------------------

  private val Bucket = "example-rag-bucket"

  private val v1: VectorMetadata = VectorMetadata(
    R1,
    WindowId,
    VectorDocumentType.RESEARCHER_PROFILE,
    SourceType.DBLP,
    ModelVersion,
    SemanticTextHash,
    s"s3://$Bucket/$P9TextKey",
    EmbeddingRunIdValue
  )

  private val v2: VectorMetadataV2 = VectorMetadataV2(
    R1,
    WindowId,
    VectorDocumentType.RESEARCHER_PROFILE,
    SourceType.DBLP,
    ModelVersion,
    SemanticTextHash,
    P9TextKey,
    EmbeddingRunIdValue
  )

  test("v1 stays readable, and v1-to-v2 strips the configured bucket and keeps the vector key") {
    assertEquals(VectorMetadataContract.validate(v1), Vector.empty)
    assertEquals(VectorMetadataV2Contract.fromV1(v1, Bucket), Right(v2))
    assertEquals(VectorMetadataV2Contract.keyOf(v2), VectorMetadataContract.keyOf(v1))
    assertEquals(VectorMetadataV2Contract.keyOf(v2), Right(SemanticVectorKey))
    assertEquals(
      VectorMetadataV2Contract.validateRecord(SemanticVectorKey, v2, 1024, Set(Bucket)),
      Vector.empty
    )
    assertEquals(VectorMetadataV2Contract.convertAll(Vector(v1, v1), Bucket), Right(Vector(v2, v2)))
    assertEquals(
      VectorMetadataV2Contract.NonFilterableKeys,
      Vector("textHash", "textKey", "runId")
    )
    assertEquals(v2.all.map(_._1), VectorMetadataV2Contract.AllKeys)
    assert(!v2.all.exists((_, v) => v.contains(Bucket)))
    assertEquals(VectorMetadataV2Contract.fromPairs(v2.all.toMap), Right(v2))
  }

  test("the conversion refuses a wrong bucket, a mix of buckets, and a missing configured bucket") {
    val other = v1.copy(textS3Uri = s"s3://other-bucket/$P9TextKey")
    assert(
      VectorMetadataV2Contract
        .fromV1(other, Bucket)
        .left
        .exists(_.exists(_.message.contains("other than the configured")))
    )
    val mixed = VectorMetadataV2Contract.convertAll(Vector(v1, other), Bucket)
    assert(mixed.left.exists(_.exists(_.message.contains("mix of buckets"))), mixed)
    assert(VectorMetadataV2Contract.convertAll(Vector(other, other), Bucket).isLeft)
    Vector(null, "", "Not A Bucket").foreach { b =>
      assert(
        VectorMetadataV2Contract
          .fromV1(v1, b)
          .left
          .exists(_.exists(_.message.contains("SCHOLARCHAIN_RAG_BUCKET"))),
        String.valueOf(b)
      )
    }
    assert(VectorMetadataV2Contract.fromV1(v1.copy(textS3Uri = "https://x/y"), Bucket).isLeft)
  }

  test("v2 textKey validation: no URI, no bucket name, the text layout, the text hash") {
    def keyRejected(key: String, fragment: String, buckets: Set[String] = Set(Bucket)): Unit =
      val es = VectorMetadataV2Contract.validate(v2.copy(textKey = key), buckets).map(_.message)
      assert(es.exists(_.contains(fragment)), s"$key -> $es")
    keyRejected(s"s3://$Bucket/$P9TextKey", "not a URI")
    keyRejected(s"S3://$Bucket/$P9TextKey", "not a URI")
    keyRejected(s"$Bucket/$P9TextKey", "bucket name")
    keyRejected("texts/researcher-profile-v1/" + P9TextKey.split('/').last, "texts/<index>")
    keyRejected(P9TextKey.replace(SemanticTextHash.drop(7), ExcerptHash.drop(7)), "text hash")
    keyRejected("texts/" + "a" * 300, "at most 256")
    assert(
      VectorMetadataV2Contract
        .validateTextKey(P9TextKey, Some("paper-abstract-v1"), SemanticTextHash, Set.empty)
        .nonEmpty
    )
    assertEquals(
      VectorMetadataV2Contract
        .validateTextKey(P9TextKey, Some("researcher-profile-v1"), SemanticTextHash, Set.empty),
      Vector.empty
    )
    assert(
      VectorMetadataV2Contract
        .fromPairs(v1.all.toMap)
        .left
        .exists(_.exists(_.message.contains("fromV1")))
    )
    assert(VectorMetadataV2Contract.fromPairs(v2.all.toMap + ("extra" -> "x")).isLeft)
    assert(VectorMetadataV2Contract.fromPairs(v2.all.toMap - "runId").isLeft)
  }

  // ---- vector-subset-v1 -------------------------------------------------------------------------

  test("the subset cap is 10,000 and is enforced") {
    assertEquals(VectorSubsetContract.MaxVectors, 10000)
    assertEquals(VectorSubsetContract.checkCap(10000L, 10000), Right(10000L))
    assert(VectorSubsetContract.checkCap(10001L, 10000).isLeft)
    assert(VectorSubsetContract.checkCap(11L, 10).isLeft)
    assert(VectorSubsetContract.checkCap(1L, 10001).isLeft)
    rejects(subset.copy(maxVectors = 10001), "maxVectors")
    val big = subset.copy(
      maxVectors = 10000,
      totalVectors = 10001L,
      indexes = Vector(
        subset.indexes.head.copy(
          count = 10001L,
          vectorsFile = subset.indexes.head.vectorsFile.copy(bytes = 10001L * 4 * 4)
        )
      )
    )
    rejects(big, "at most maxVectors and at most 10000")
  }

  test("subset manifest validation") {
    valid(subset)
    rejects(subset.copy(totalVectors = 4L), "sum of the index counts")
    rejects(subset.copy(metadataContract = "s3-vectors-metadata-v1"), "s3-vectors-metadata-v2")
    rejects(subset.copy(vectorEncoding = "float16"), "float32-le")
    val ix = subset.indexes.head
    rejects(
      subset.copy(indexes =
        Vector(ix.copy(vectorsFile = ix.vectorsFile.copy(bytes = 31L)), subset.indexes(1))
      ),
      "count * dimension * 4"
    )
    rejects(
      subset.copy(indexes =
        Vector(
          ix.copy(metadataFile = ix.metadataFile.copy(path = "../x/metadata.jsonl")),
          subset.indexes(1)
        )
      ),
      "<index>/metadata.jsonl"
    )
    rejects(subset.copy(indexes = Vector(ix, ix), totalVectors = 4L), "must be distinct")
    rejects(subset.copy(sourceEmbeddingManifestSha256 = "f236"), "sourceEmbeddingManifestSha256")
    rejects(subset.copy(createdAt = "yesterday"), "createdAt")
    assertEquals(
      VectorSubsetContract.selectionConfigHash(
        Map("windowIds" -> "all-years", "maxVectors" -> "10")
      ),
      P9SelectionHash
    )
  }

  test("text hashes used by the samples are consistent") {
    assertEquals(TextHash.of(SemanticText), SemanticTextHash)
  }
