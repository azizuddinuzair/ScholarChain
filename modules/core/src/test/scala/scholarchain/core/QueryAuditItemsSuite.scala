package scholarchain.core

import scala.io.Source

import scholarchain.core.RuntimeTestData.*
import scholarchain.core.TestData.*
import scholarchain.core.runtime.*
import scholarchain.core.storage.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.wire.{SchemaVersions, Wire}

/** dynamodb-query-audit-v1: the query-audit-v4 audit item (QuerySession table) and the
  * query-evidence-bundle-v1 header and rows (EvidenceBundle table).
  */
class QueryAuditItemsSuite extends munit.FunSuite:

  private val At = "2026-11-19T12:00:01Z"

  private def ok[A](e: Either[Vector[ValidationError], A]): A =
    e.fold(es => fail(es.map(_.message).mkString("; ")), identity)

  private def fixture(name: String): String =
    val stream = getClass.getResourceAsStream(s"/wire/$name")
    assert(stream != null, s"missing test resource /wire/$name")
    val src = Source.fromInputStream(stream, "UTF-8")
    try src.mkString
    finally src.close()

  private def canonical(json: String): String =
    QueryAuditContract.canonicalJson(json).fold(m => fail(m), identity)

  private def roundTripLine[A](
      encoded: Map[String, AttributeValue],
      decode: Map[String, AttributeValue] => Either[Vector[ValidationError], A]
  ): A =
    ok(DynamoContract.parseItemLine(DynamoContract.itemLine(encoded)).flatMap(decode))

  private def messages(e: Either[Vector[ValidationError], ?]): Vector[String] =
    e.left.toOption.getOrElse(Vector.empty).map(_.message)

  private def hexId(prefix: String, i: Int): String = prefix + f"$i%064x"

  private val auditItem = ok(QueryAuditItem.from(audit))
  private val bundleRows = ok(QueryEvidenceBundleRows.fromBundle(bundle, At))

  // ---- contract identity ---------------------------------------------------------------------------

  test("contract version, tables, sort key values, and write conditions are frozen") {
    assertEquals(QueryAuditContract.Version, "dynamodb-query-audit-v1")
    assertEquals(StorageContractVersions.DynamoDbQueryAudit, "dynamodb-query-audit-v1")
    assertEquals(QueryAuditContract.AuditSessionKey, "audit")
    assertEquals(QueryAuditContract.BundleHeaderKey, "bundle")
    assertEquals(QueryAuditContract.MaxAuditJsonBytes, 350 * 1024)
    assertEquals(QueryAuditItem.Table, DynamoTable.QUERY_SESSION)
    assertEquals(QueryEvidenceBundleHeaderItem.Table, DynamoTable.EVIDENCE_BUNDLE)
    assertEquals(QueryEvidenceRowItem.Table, DynamoTable.EVIDENCE_BUNDLE)
    assertEquals(auditItem.putCondition, PutCondition.IF_NOT_EXISTS)
    assertEquals(bundleRows.header.putCondition, PutCondition.IF_NOT_EXISTS)
    bundleRows.rows.foreach(r => assertEquals(r.putCondition, PutCondition.IF_NOT_EXISTS))
    assertEquals(
      QueryAuditContract.VolatileAttributes,
      Map(
        QueryAuditItemKind.AUDIT -> Set.empty[String],
        QueryAuditItemKind.QUERY_EVIDENCE_BUNDLE_HEADER -> Set("recordedAt"),
        QueryAuditItemKind.QUERY_EVIDENCE_ROW -> Set("recordedAt")
      )
    )
    // dynamodb-items-v1 and the Phase 7 load-file contract set are unchanged.
    assertEquals(DynamoContract.Version, "dynamodb-items-v1")
    assertEquals(StorageContractVersions.all.get("dynamodb-items"), Some("dynamodb-items-v1"))
    assert(!StorageContractVersions.all.values.exists(_ == QueryAuditContract.Version))
  }

  // ---- audit item ----------------------------------------------------------------------------------

  test("audit item: frozen attributes, canonical query-audit-v4 JSON, lossless round trip") {
    val item = ok(QueryAuditItem.encode(auditItem))
    assertEquals(
      item.keySet,
      Set(
        "queryId",
        "sessionKey",
        "auditSchemaVersion",
        "auditJson",
        "graphRunId",
        "evidenceBundleId",
        "answerHash",
        "abstained",
        "recordedAt",
        "contractVersion"
      )
    )
    assertEquals(item("queryId"), AttributeValue.S(P9Query))
    assertEquals(item("sessionKey"), AttributeValue.S("audit"))
    assertEquals(item("contractVersion"), AttributeValue.S("dynamodb-query-audit-v1"))
    assertEquals(item("auditSchemaVersion"), AttributeValue.S("query-audit-v4"))
    assertEquals(item("graphRunId"), AttributeValue.S(GraphRunIdValue))
    assertEquals(item("evidenceBundleId"), AttributeValue.S(P9BundleId))
    assertEquals(item("answerHash"), AttributeValue.S(P9AnswerHash))
    assertEquals(item("abstained"), AttributeValue.BOOL(false))
    assertEquals(item("recordedAt"), AttributeValue.S("2026-11-19T12:00:00Z"))
    assert(!item.contains("expiresAt"), "the audit item never expires")
    // The JSON is the frozen query-audit-v4 fixture in canonical form.
    assertEquals(item("auditJson"), AttributeValue.S(canonical(fixture("query-audit-v4.json"))))
    assertEquals(roundTripLine(item, QueryAuditItem.fromItem), auditItem)
    assertEquals(auditItem.record, Right(audit))
  }

  test("audit item: the unplanned query-audit-v4 shape fits the same item layout") {
    val u = ok(QueryAuditItem.from(unplannedAudit))
    val item = ok(QueryAuditItem.encode(u))
    // Same attribute set as a planned audit without a bundle: no new attribute, no evidenceBundleId.
    assertEquals(
      item.keySet,
      Set(
        "queryId",
        "sessionKey",
        "auditSchemaVersion",
        "auditJson",
        "graphRunId",
        "answerHash",
        "abstained",
        "recordedAt",
        "contractVersion"
      )
    )
    assertEquals(item("queryId"), AttributeValue.S(P9UnplannedQuery))
    assertEquals(item("auditSchemaVersion"), AttributeValue.S("query-audit-v4"))
    assertEquals(item("contractVersion"), AttributeValue.S("dynamodb-query-audit-v1"))
    assertEquals(item("graphRunId"), AttributeValue.S(GraphRunIdValue))
    assertEquals(item("answerHash"), AttributeValue.S(P9UnplannedAnswerHash))
    assertEquals(item("abstained"), AttributeValue.BOOL(true))
    assertEquals(item("recordedAt"), AttributeValue.S("2026-11-20T09:30:00Z"))
    assert(!item.contains("expiresAt"))
    assertEquals(
      item("auditJson"),
      AttributeValue.S(canonical(fixture("query-audit-v4-unplanned.json")))
    )
    assertEquals(roundTripLine(item, QueryAuditItem.fromItem), u)
    assertEquals(u.record, Right(unplannedAudit))
    assertEquals(
      QueryAuditContract.classify(DynamoTable.QUERY_SESSION, item),
      Right(QueryAuditItemKind.AUDIT)
    )
    // crossCheck: an unplanned audit goes without a bundle and never with one.
    assertEquals(QueryAuditContract.crossCheck(unplannedAudit, None), Vector.empty)
    assert(QueryAuditContract.crossCheck(unplannedAudit, Some(bundle)).nonEmpty)
    // An unplanned item that claims a bundle fails the record's own validation.
    assert(QueryAuditItem.validate(u.copy(evidenceBundleId = Some(P9BundleId))).nonEmpty)
  }

  test("audit item: a query-audit-v1 item (retired) is rejected, not migrated") {
    val v1Json = canonical(fixture("query-audit-v1.json"))
    val v1 = auditItem.copy(auditSchemaVersion = "query-audit-v1", auditJson = v1Json)
    val errs = QueryAuditItem.validate(v1)
    assert(errs.exists(_.isInstanceOf[UnsupportedSchemaVersion]), errs)
    val item = auditItem.toItem ++ Map(
      "auditSchemaVersion" -> AttributeValue.S("query-audit-v1"),
      "auditJson" -> AttributeValue.S(v1Json)
    )
    val read = QueryAuditItem.fromItem(item)
    assert(read.left.exists(_.exists(_.isInstanceOf[UnsupportedSchemaVersion])), read)
  }

  test("audit item: query-audit-v2 items (retired) are rejected, not migrated") {
    Vector("query-audit-v2.json", "query-audit-v2-unplanned.json").foreach { name =>
      val v2Json = canonical(fixture(name))
      val v2 = auditItem.copy(auditSchemaVersion = "query-audit-v2", auditJson = v2Json)
      val errs = QueryAuditItem.validate(v2)
      assert(errs.exists(_.isInstanceOf[UnsupportedSchemaVersion]), errs)
      val item = auditItem.toItem ++ Map(
        "auditSchemaVersion" -> AttributeValue.S("query-audit-v2"),
        "auditJson" -> AttributeValue.S(v2Json)
      )
      val read = QueryAuditItem.fromItem(item)
      assert(read.left.exists(_.exists(_.isInstanceOf[UnsupportedSchemaVersion])), read)
      // A v2 JSON under a current attribute is rejected too (the JSON's own version is checked).
      val mixed = QueryAuditItem.validate(auditItem.copy(auditJson = v2Json))
      assert(mixed.exists(_.isInstanceOf[UnsupportedSchemaVersion]), mixed)
    }
  }

  test("audit item: query-audit-v3 items (retired) are rejected, not migrated") {
    Vector(
      "query-audit-v3.json",
      "query-audit-v3-unplanned.json",
      "query-audit-v3-provider-error.json"
    ).foreach { name =>
      val v3Json = canonical(fixture(name))
      val v3 = auditItem.copy(auditSchemaVersion = "query-audit-v3", auditJson = v3Json)
      val errs = QueryAuditItem.validate(v3)
      assert(errs.exists(_.isInstanceOf[UnsupportedSchemaVersion]), errs)
      val item = auditItem.toItem ++ Map(
        "auditSchemaVersion" -> AttributeValue.S("query-audit-v3"),
        "auditJson" -> AttributeValue.S(v3Json)
      )
      val read = QueryAuditItem.fromItem(item)
      assert(read.left.exists(_.exists(_.isInstanceOf[UnsupportedSchemaVersion])), read)
      // A v3 JSON under a v4 attribute is rejected too (the JSON's own version is checked).
      val mixed = QueryAuditItem.validate(auditItem.copy(auditJson = v3Json))
      assert(mixed.exists(_.isInstanceOf[UnsupportedSchemaVersion]), mixed)
    }
  }

  test("audit item (repair 02 R1): a traced query-audit-v5 record keeps traceId inside the JSON") {
    Vector(
      (tracedAudit, "query-audit-v5.json", audit),
      (tracedUnplannedAudit, "query-audit-v5-unplanned.json", unplannedAudit)
    ).foreach { (traced, name, untraced) =>
      val t = ok(QueryAuditItem.from(traced))
      val item = ok(QueryAuditItem.encode(t))
      // Same item layout as the untraced record: the trace ID adds no attribute.
      assertEquals(item.keySet, ok(QueryAuditItem.encode(ok(QueryAuditItem.from(untraced)))).keySet)
      assertEquals(item("auditSchemaVersion"), AttributeValue.S("query-audit-v5"))
      assertEquals(item("auditJson"), AttributeValue.S(canonical(fixture(name))))
      assertEquals(roundTripLine(item, QueryAuditItem.fromItem), t)
      assertEquals(t.record.map(_.traceId), Right(Some(P10TraceId)))
      // The attribute must still name the JSON's own version.
      val mislabelled = QueryAuditItem.validate(t.copy(auditSchemaVersion = "query-audit-v4"))
      assert(mislabelled.exists(_.message.contains("auditSchemaVersion")), mislabelled)
    }
    // Existing v4 items stay readable (backward compatible).
    assertEquals(
      roundTripLine(ok(QueryAuditItem.encode(auditItem)), QueryAuditItem.fromItem).record,
      Right(audit)
    )
  }

  test("audit item: a truncation audit keeps llmCalls inside the JSON, same layout") {
    val t = ok(QueryAuditItem.from(truncatedAudit))
    val item = ok(QueryAuditItem.encode(t))
    assertEquals(item.keySet, ok(QueryAuditItem.encode(auditItem)).keySet)
    assertEquals(item("abstained"), AttributeValue.BOOL(true))
    assertEquals(
      item("auditJson"),
      AttributeValue.S(canonical(fixture("query-audit-v4-synthesis-truncated.json")))
    )
    assertEquals(roundTripLine(item, QueryAuditItem.fromItem), t)
    assertEquals(t.record, Right(truncatedAudit))
  }

  test("audit item: a provider-error audit keeps llmFailures inside the JSON, same layout") {
    val p = ok(QueryAuditItem.from(providerErrorAudit))
    val item = ok(QueryAuditItem.encode(p))
    assertEquals(
      item.keySet,
      ok(QueryAuditItem.encode(ok(QueryAuditItem.from(unplannedAudit)))).keySet
    )
    assertEquals(
      item("auditJson"),
      AttributeValue.S(canonical(fixture("query-audit-v4-provider-error.json")))
    )
    assertEquals(roundTripLine(item, QueryAuditItem.fromItem), p)
    assertEquals(p.record, Right(providerErrorAudit))
  }

  test("audit item: stable content, whatever the map order of the record") {
    val fromFixture = ok(Wire.decode[QueryAuditRecord](fixture("query-audit-v4.json")))
    val reordered = audit.copy(
      stageLatenciesMs = audit.stageLatenciesMs.toVector.reverse.toMap,
      promptVersions = audit.promptVersions.toVector.reverse.toMap
    )
    val lines = Vector(audit, fromFixture, reordered).map(r =>
      DynamoContract.itemLine(ok(QueryAuditItem.encode(ok(QueryAuditItem.from(r)))))
    )
    assertEquals(lines.distinct.size, 1, lines.mkString("\n"))
    // An abstaining audit without a bundle has no evidenceBundleId attribute.
    val abstaining = audit.copy(
      evidenceBundleId = None,
      evidenceIds = Vector.empty,
      abstained = true,
      abstentionReasons = Vector(AbstentionReason.values.head)
    )
    val a = ok(QueryAuditItem.from(abstaining))
    val item = ok(QueryAuditItem.encode(a))
    assert(!item.contains("evidenceBundleId"))
    assertEquals(item("abstained"), AttributeValue.BOOL(true))
    assertEquals(roundTripLine(item, QueryAuditItem.fromItem), a)
  }

  test("audit item: unsupported contract and schema versions are rejected") {
    val item = ok(QueryAuditItem.encode(auditItem))
    val v1 =
      QueryAuditItem.fromItem(item + ("contractVersion" -> AttributeValue.S("dynamodb-items-v1")))
    assert(v1.left.exists(_.exists(_.isInstanceOf[UnsupportedSchemaVersion])), v1)
    val v0 =
      QueryAuditItem.fromItem(item + ("auditSchemaVersion" -> AttributeValue.S("query-audit-v0")))
    assert(v0.left.exists(_.exists(_.isInstanceOf[UnsupportedSchemaVersion])), v0)
    val current = "\"" + SchemaVersions.QueryAudit + "\""
    assert(auditItem.auditJson.contains(current))
    val oldJson = auditItem.auditJson.replace(current, "\"query-audit-v0\"")
    val inner = QueryAuditItem.validate(auditItem.copy(auditJson = oldJson))
    assert(inner.exists(_.isInstanceOf[UnsupportedSchemaVersion]), inner)
    // The two contracts never read each other's QuerySession items.
    assert(QuerySessionItem.fromItem(item).isLeft)
    val session = ok(
      QuerySessionItem.create(P9Query, QuerySessionStatus.ANSWERED, 1_800_000_000L, 60L, None, None)
    )
    assert(QueryAuditItem.fromItem(ok(QuerySessionItem.encode(session))).isLeft)
  }

  test("audit item: projections must equal the record; keys and TTL are checked") {
    def errs(a: QueryAuditItem) = QueryAuditItem.validate(a).map(_.message)
    val otherRun = "sc:run:" + "1" * 64
    assert(errs(auditItem.copy(graphRunId = otherRun)).exists(_.contains("graphRunId")))
    assert(errs(auditItem.copy(answerHash = "sha256:" + "0" * 64)).exists(_.contains("answerHash")))
    assert(errs(auditItem.copy(abstained = true)).exists(_.contains("abstained")))
    assert(errs(auditItem.copy(recordedAt = At)).exists(_.contains("recordedAt")))
    assert(errs(auditItem.copy(evidenceBundleId = None)).exists(_.contains("evidenceBundleId")))
    assert(errs(auditItem.copy(queryId = "qry-other")).exists(_.contains("partition key")))
    val pretty = ujson.write(ujson.read(auditItem.auditJson), indent = 2)
    assert(errs(auditItem.copy(auditJson = pretty)).exists(_.contains("canonical")))
    assert(errs(auditItem.copy(auditJson = "not json")).nonEmpty)
    val item = ok(QueryAuditItem.encode(auditItem))
    val withTtl = QueryAuditItem.fromItem(item + ("expiresAt" -> DynamoContract.num(1L)))
    assert(messages(withTtl).exists(_.contains("TTL")), withTtl)
    val wrongKey = QueryAuditItem.fromItem(item + ("sessionKey" -> AttributeValue.S("session")))
    assert(messages(wrongKey).exists(_.contains("sessionKey")), wrongKey)
    val wrongType = QueryAuditItem.fromItem(item + ("abstained" -> AttributeValue.S("false")))
    assert(messages(wrongType).exists(_.contains("BOOL")), wrongType)
    val missing = QueryAuditItem.fromItem(item - "auditJson")
    assert(missing.left.exists(_.contains(BlankField("auditJson"))), missing)
  }

  test("audit item: size limits (audit JSON, item, partition key) refuse, never truncate") {
    val manyIds = (0 until 5000).toVector.map(hexId("sc:evidence:", _))
    val big = audit.copy(evidenceBundleId = None, evidenceIds = manyIds)
    val tooBig = QueryAuditItem.from(big)
    assert(messages(tooBig).exists(_.contains(s"at most ${350 * 1024} bytes")), messages(tooBig))
    val longKey = auditItem.copy(queryId = "q" * 2100)
    assert(messages(QueryAuditItem.encode(longKey)).exists(_.contains("2048 bytes")))
    val hugeItem =
      ok(QueryAuditItem.encode(auditItem)) + ("pad" -> AttributeValue.S("y" * 401 * 1024))
    assert(
      DynamoContract
        .checkLimits(DynamoTable.QUERY_SESSION, hugeItem)
        .exists(_.message.contains("item must be"))
    )
  }

  // ---- evidence bundle header and rows -------------------------------------------------------------

  private val provenanceJson =
    """{"modelVersion":null,"policyVersion":"graph-v1","promptVersion":null,""" +
      s""""runId":"$GraphRunIdValue","schemaVersion":"query-evidence-bundle-v1",""" +
      s""""sources":[{"dataset":"DBLP","snapshot":"$Snapshot","sourceRecordId":"$R1"}]}"""

  test("bundle header: frozen JSONL line") {
    val line = DynamoContract.itemLine(ok(QueryEvidenceBundleHeaderItem.encode(bundleRows.header)))
    assertEquals(
      line,
      s"""{"Item":{"bundleId":{"S":"$P9BundleId"},""" +
        """"bundleSchemaVersion":{"S":"query-evidence-bundle-v1"},""" +
        """"contextTokenBudget":{"N":"12000"},""" +
        """"contractVersion":{"S":"dynamodb-query-audit-v1"},""" +
        """"droppedEvidenceIds":{"L":[]},"estimatedTokens":{"N":"420"},""" +
        """"evidenceId":{"S":"bundle"},""" +
        s""""graphEvidenceIds":{"L":[{"S":"$P9MetricEvidenceId"}]},""" +
        s""""graphRunId":{"S":"$GraphRunIdValue"},"itemCount":{"N":"2"},""" +
        s""""provenanceJson":{"S":${ujson.Str(provenanceJson).render()}},""" +
        """"queryEmbeddingInputType":{"S":"QUERY"},""" +
        s""""queryId":{"S":"$P9Query"},"recordedAt":{"S":"$At"},""" +
        s""""semanticEvidenceIds":{"L":[{"S":"$P9SemanticEvidenceId"}]},""" +
        """"truncationPolicyVersion":{"S":"truncation-v1"}}}"""
    )
    assertEquals(
      roundTripLine(
        ok(QueryEvidenceBundleHeaderItem.encode(bundleRows.header)),
        QueryEvidenceBundleHeaderItem.fromItem
      ),
      bundleRows.header
    )
  }

  test("bundle rows: one row per item keyed by evidence ID, canonical query-evidence-v1 JSON") {
    val rows = bundleRows.rows
    assertEquals(rows.map(_.evidenceId), Vector(P9MetricEvidenceId, P9SemanticEvidenceId))
    assertEquals(
      rows.map(r => (r.section, r.position, r.evidenceType)),
      Vector(
        (QueryEvidenceSection.GRAPH, 0, QueryEvidenceType.METRIC_RECORD),
        (QueryEvidenceSection.SEMANTIC, 0, QueryEvidenceType.SEMANTIC_CONTEXT)
      )
    )
    assertEquals(rows.head.itemJson, canonical(fixture("query-evidence-v1-metric.json")))
    assertEquals(rows(1).itemJson, canonical(fixture("query-evidence-v1-semantic.json")))
    rows.foreach { r =>
      val item = ok(QueryEvidenceRowItem.encode(r))
      assertEquals(
        item.keySet,
        Set(
          "queryId",
          "evidenceId",
          "bundleId",
          "section",
          "position",
          "evidenceType",
          "itemJson",
          "recordedAt",
          "contractVersion"
        )
      )
      assertEquals(item("contractVersion"), AttributeValue.S("dynamodb-query-audit-v1"))
      assertEquals(item("queryId"), AttributeValue.S(P9Query))
      assertEquals(item("bundleId"), AttributeValue.S(P9BundleId))
      assertEquals(roundTripLine(item, QueryEvidenceRowItem.fromItem), r)
    }
    assertEquals(rows.map(_.evidence), Vector(Right(metricEvidence), Right(semanticEvidence)))
  }

  test("bundle: assemble rebuilds the bundle from header and rows in any order") {
    assertEquals(
      QueryEvidenceBundleRows.assemble(bundleRows.header, bundleRows.rows),
      Right(bundle)
    )
    assertEquals(
      QueryEvidenceBundleRows.assemble(bundleRows.header, bundleRows.rows.reverse),
      Right(bundle)
    )
    // The same bundle always gives the same items (stable keys and content).
    val again = ok(QueryEvidenceBundleRows.fromBundle(bundle, At))
    assertEquals(again, bundleRows)
    // A bundle with dropped evidence and no semantic section.
    val dropped = hexId("sc:evidence:", 7)
    val graphOnly = bundle.copy(
      semanticEvidence = Vector.empty,
      queryEmbeddingInputType = None,
      droppedEvidenceIds = Vector(dropped),
      bundleId = scholarchain.core.ids.EvidenceBundleId.of(P9Query, Vector(P9MetricEvidenceId))
    )
    val g = ok(QueryEvidenceBundleRows.fromBundle(graphOnly, At))
    val headerItem = ok(QueryEvidenceBundleHeaderItem.encode(g.header))
    assert(!headerItem.contains("queryEmbeddingInputType"))
    assertEquals(
      headerItem("droppedEvidenceIds"),
      AttributeValue.L(Vector(AttributeValue.S(dropped)))
    )
    val back = roundTripLine(headerItem, QueryEvidenceBundleHeaderItem.fromItem)
    assertEquals(QueryEvidenceBundleRows.assemble(back, g.rows), Right(graphOnly))
  }

  test("bundle: assemble refuses missing, foreign, misplaced, or tampered rows") {
    val h = bundleRows.header
    val rows = bundleRows.rows
    def refused(hh: QueryEvidenceBundleHeaderItem, rs: Vector[QueryEvidenceRowItem]) =
      val r = QueryEvidenceBundleRows.assemble(hh, rs)
      assert(r.isLeft, r)
      messages(r)
    assert(refused(h, rows.take(1)).exists(_.contains("semantic rows")))
    assert(refused(h, Vector.empty).exists(_.contains("graph rows")))
    assert(refused(h, rows :+ rows.head).exists(_.contains("graph rows")))
    assert(refused(h, rows.map(_.copy(position = 1))).nonEmpty)
    val foreign = "sc:evidence-bundle:" + "0" * 64
    assert(refused(h, rows.map(_.copy(bundleId = foreign))).exists(_.contains("bundle")))
    // A header whose ID lists were changed no longer matches its bundle ID.
    val tampered = h.copy(semanticEvidenceIds = Vector.empty)
    val errs = QueryEvidenceBundleHeaderItem.validate(tampered)
    assert(errs.exists(_.isInstanceOf[StableIdMismatch]), errs)
    assert(refused(tampered, rows).nonEmpty)
  }

  test("bundle items: unsupported versions and inconsistent rows are rejected") {
    val header = ok(QueryEvidenceBundleHeaderItem.encode(bundleRows.header))
    val row = ok(QueryEvidenceRowItem.encode(bundleRows.rows.head))
    def unsupported(e: Either[Vector[ValidationError], ?]) =
      assert(e.left.exists(_.exists(_.isInstanceOf[UnsupportedSchemaVersion])), e)
    unsupported(
      QueryEvidenceRowItem.fromItem(
        row + ("contractVersion" -> AttributeValue.S("dynamodb-items-v1"))
      )
    )
    unsupported(
      QueryEvidenceBundleHeaderItem.fromItem(
        header + ("bundleSchemaVersion" -> AttributeValue.S("evidence-bundle-v2"))
      )
    )
    val oldItemJson =
      bundleRows.rows.head.itemJson.replace("\"query-evidence-v1\"", "\"query-evidence-v0\"")
    assert(
      QueryEvidenceRowItem
        .validate(bundleRows.rows.head.copy(itemJson = oldItemJson))
        .exists(_.isInstanceOf[UnsupportedSchemaVersion])
    )
    // dynamodb-items-v1 EvidenceBundleItem readers reject the new rows.
    assert(EvidenceBundleItem.fromItem(row).isLeft)
    assert(EvidenceBundleItem.fromItem(header).isLeft)
    // A v1 evidence row is not read as a new row.
    val v1Row =
      ok(EvidenceBundleItem.encode(ok(EvidenceBundleItem.fromBundle(evidenceBundle, At)).head))
    assert(QueryEvidenceRowItem.fromItem(v1Row).isLeft)
    def errs(r: QueryEvidenceRowItem) = QueryEvidenceRowItem.validate(r).map(_.message)
    val r = bundleRows.rows.head
    assert(errs(r.copy(section = QueryEvidenceSection.SEMANTIC)).exists(_.contains("section")))
    assert(errs(r.copy(evidenceId = P9SemanticEvidenceId)).exists(_.contains("sort key")))
    assert(
      errs(r.copy(evidenceType = QueryEvidenceType.PATH)).exists(_.contains("evidenceType"))
    )
    assert(errs(r.copy(position = -1)).exists(_.contains("position")))
    val pretty = ujson.write(ujson.read(r.itemJson), indent = 2)
    assert(errs(r.copy(itemJson = pretty)).exists(_.contains("canonical")))
    val badCount =
      QueryEvidenceBundleHeaderItem.fromItem(header + ("itemCount" -> DynamoContract.num(3L)))
    assert(messages(badCount).exists(_.contains("itemCount")), badCount)
    val headerWrongKey =
      QueryEvidenceBundleHeaderItem.fromItem(
        header + ("evidenceId" -> AttributeValue.S(P9MetricEvidenceId))
      )
    assert(messages(headerWrongKey).exists(_.contains("evidenceId")), headerWrongKey)
  }

  test("bundle items: size limits (evidence item JSON, header item, sort key) refuse") {
    val r = bundleRows.rows.head
    val big = r.copy(itemJson = "x" * (350 * 1024 + 1))
    assert(
      QueryEvidenceRowItem.validate(big).exists(_.message.contains(s"at most ${350 * 1024} bytes"))
    )
    val manyIds = (0 until 6000).toVector.map(hexId("sc:evidence:", _))
    val bigHeader = bundleRows.header.copy(graphEvidenceIds = manyIds)
    assert(
      messages(QueryEvidenceBundleHeaderItem.encode(bigHeader)).exists(_.contains("item must be"))
    )
    val longSort =
      ok(QueryEvidenceRowItem.encode(r)) + ("evidenceId" -> AttributeValue.S("e" * 1100))
    assert(
      DynamoContract
        .checkLimits(DynamoTable.EVIDENCE_BUNDLE, longSort)
        .exists(_.message.contains("1024 bytes"))
    )
    // A bundle whose evidence text cannot fit is refused by fromBundle, not truncated.
    val tooManyFields = metricEvidence.fields ++
      (0 until 60).map(i => s"pad$i" -> ("\u0001" * 1024)).toMap
    val fat = QueryEvidence
      .create(
        metricEvidence.evidenceType,
        metricEvidence.subjectIds,
        tooManyFields,
        metricEvidence.graph,
        None,
        None,
        metricEvidence.provenance
      )
    val fatEvidence = ok(fat)
    val fatBundle = bundle.copy(
      graphEvidence = Vector(fatEvidence),
      bundleId = scholarchain.core.ids.EvidenceBundleId
        .of(P9Query, Vector(fatEvidence.evidenceId, P9SemanticEvidenceId))
    )
    val refused = QueryEvidenceBundleRows.fromBundle(fatBundle, At)
    assert(messages(refused).exists(_.contains("itemJson")), messages(refused))
  }

  // ---- classification and cross-checks -------------------------------------------------------------

  test("classify tells the item types of both contracts apart") {
    val session = ok(
      QuerySessionItem.create(P9Query, QuerySessionStatus.ANSWERED, 1_800_000_000L, 60L, None, None)
    )
    val v1Row = ok(EvidenceBundleItem.fromBundle(evidenceBundle, At)).head
    val cases = Vector(
      (DynamoTable.QUERY_SESSION, ok(QuerySessionItem.encode(session)), QueryAuditItemKind.SESSION),
      (DynamoTable.QUERY_SESSION, ok(QueryAuditItem.encode(auditItem)), QueryAuditItemKind.AUDIT),
      (
        DynamoTable.EVIDENCE_BUNDLE,
        ok(EvidenceBundleItem.encode(v1Row)),
        QueryAuditItemKind.EVIDENCE_ITEM_V1
      ),
      (
        DynamoTable.EVIDENCE_BUNDLE,
        ok(QueryEvidenceBundleHeaderItem.encode(bundleRows.header)),
        QueryAuditItemKind.QUERY_EVIDENCE_BUNDLE_HEADER
      ),
      (
        DynamoTable.EVIDENCE_BUNDLE,
        ok(QueryEvidenceRowItem.encode(bundleRows.rows.head)),
        QueryAuditItemKind.QUERY_EVIDENCE_ROW
      )
    )
    cases.foreach((t, item, kind) =>
      assertEquals(QueryAuditContract.classify(t, item), Right(kind))
    )
    val audit = ok(QueryAuditItem.encode(auditItem))
    assert(
      QueryAuditContract
        .classify(DynamoTable.QUERY_SESSION, audit + ("sessionKey" -> AttributeValue.S("x")))
        .isLeft
    )
    assert(QueryAuditContract.classify(DynamoTable.QUERY_SESSION, audit - "contractVersion").isLeft)
    assert(QueryAuditContract.classify(DynamoTable.RUN_LEDGER, audit).isLeft)
  }

  test("crossCheck: the audit names exactly the stored bundle") {
    assertEquals(QueryAuditContract.crossCheck(audit, Some(bundle)), Vector.empty)
    val fewer = audit.copy(evidenceIds = Vector(P9MetricEvidenceId))
    assert(
      QueryAuditContract.crossCheck(fewer, Some(bundle)).exists(_.message.contains("evidenceIds"))
    )
    val otherBundle = audit.copy(evidenceBundleId = Some("sc:evidence-bundle:" + "0" * 64))
    assert(
      QueryAuditContract
        .crossCheck(otherBundle, Some(bundle))
        .exists(_.message.contains("evidenceBundleId"))
    )
    assert(QueryAuditContract.crossCheck(audit, None).nonEmpty)
    assertEquals(
      QueryAuditContract.crossCheck(
        audit.copy(evidenceBundleId = None, evidenceIds = Vector.empty),
        None
      ),
      Vector.empty
    )
    assertEquals(SchemaVersions.QueryAudit, "query-audit-v4")
    assertEquals(SchemaVersions.QueryEvidenceBundle, "query-evidence-bundle-v1")
  }
