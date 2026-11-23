package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.RuntimeOutputConfig
import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.ids.EvidenceBundleId
import scholarchain.core.model.{Provenance, SourceRef, SourceType}
import scholarchain.core.runtime.*
import scholarchain.core.storage.*
import scholarchain.core.wire.SchemaVersions
import scholarchain.storage.Fixtures.{GraphRunId, R1, recordingRetrier, session, storage}
import scholarchain.storage.keyvalue.*

/** Hand-built query-audit-v1 records and query-evidence-bundle-v1 bundles for the storage tests. */
object AuditFixtures:
  val Q = "qry-audit-1"
  val Window = "all-years"
  val T3 = "T3_METRICS_BY_RESEARCHER_AND_WINDOW"
  val At = "2026-11-20T10:00:00Z"
  val Later = "2026-11-21T09:30:00Z"

  def researcher(i: Int): String = "sc:researcher:sc-id-v1:" + Digests.sha256Hex(s"audit-r$i")

  def prov(schema: String, runId: String, policy: Option[String], model: Option[String]) =
    Provenance(
      Vector(SourceRef(SourceType.DBLP, "conf/example/Example2023", "2026-11-01")),
      runId,
      policy,
      model,
      None,
      schema
    )

  private def ok[A](e: Either[Vector[scholarchain.core.validation.ValidationError], A]): A =
    e.fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), identity)

  def metric(r: String, coauthors: Int): QueryEvidence =
    ok(
      QueryEvidence.create(
        QueryEvidenceType.METRIC_RECORD,
        Vector(r),
        Map(
          "distinctCoauthorCount" -> coauthors.toString,
          "researcherId" -> r,
          "windowId" -> Window
        ),
        Some(
          GraphEvidenceRef(
            GraphRunId,
            "graph-v1",
            Some(Window),
            T3,
            TemplateParameterHash.of(T3, Map("researcherId" -> r, "windowId" -> Window))
          )
        ),
        None,
        None,
        prov(SchemaVersions.QueryEvidence, GraphRunId, Some("graph-v1"), None)
      )
    )

  lazy val semantic: QueryEvidence =
    val dt = VectorDocumentType.RESEARCHER_PROFILE
    val rec = SubsetFixtures.v2(dt, R1, Vector(1f, 0f, 0f, 0f))
    ok(
      QueryEvidence.create(
        QueryEvidenceType.SEMANTIC_CONTEXT,
        Vector(R1),
        Map.empty,
        None,
        Some(
          SemanticEvidenceRef(
            0.75,
            SubsetFixtures.indexOf(dt),
            rec.key,
            rec.metadata.textKey,
            SubsetFixtures.ModelVersion,
            rec.metadata.textHash,
            Window
          )
        ),
        Some(SubsetFixtures.textOf(dt, R1)),
        prov(
          SchemaVersions.QueryEvidence,
          SubsetFixtures.EmbedRunId,
          None,
          Some(SubsetFixtures.ModelVersion)
        )
      )
    )

  def bundleOf(
      graph: Vector[QueryEvidence],
      semanticItems: Vector[QueryEvidence],
      q: String = Q,
      estimatedTokens: Int = 420
  ): QueryEvidenceBundle =
    QueryEvidenceBundle(
      SchemaVersions.QueryEvidenceBundle,
      EvidenceBundleId.of(q, (graph ++ semanticItems).map(_.evidenceId)),
      q,
      GraphRunId,
      graph,
      semanticItems,
      Option.when(semanticItems.nonEmpty)(EmbeddingInputType.QUERY),
      12000,
      estimatedTokens,
      "truncation-v1",
      Vector.empty,
      prov(SchemaVersions.QueryEvidenceBundle, GraphRunId, Some("graph-v1"), None)
    )

  lazy val bundle: QueryEvidenceBundle = bundleOf(Vector(metric(R1, 2)), Vector(semantic))

  def plan(q: String): QueryPlan = QueryPlan(
    SchemaVersions.QueryPlan,
    q,
    Vector(QueryOperation.RESEARCHER_PROFILE),
    Vector("Josiah Carberry"),
    Vector.empty,
    Window,
    Vector.empty,
    None,
    None,
    None,
    None,
    None,
    None,
    PlanSource.STRUCTURED,
    None,
    None
  )

  def auditOf(
      b: Option[QueryEvidenceBundle],
      q: String = Q,
      answerHash: String = "sha256:" + "a" * 64
  ): QueryAuditRecord =
    // Phase 10 D76: the current planned constructor. The request hash is the one the removed
    // query-audit-v1 path derived (QueryRequestHash of the plan's wire JSON), so stored items and
    // every expectation below are unchanged.
    QueryAuditRecord.planned(
      q,
      QueryRequestHash.of(upickle.default.writeJs(plan(q))),
      None,
      plan(q),
      Vector(R1),
      b.map(_.bundleId),
      b.toVector.flatMap(_.allEvidence.map(_.evidenceId)),
      Map("graphPolicyVersion" -> "graph-v1"),
      GraphRunId,
      Map("planner" -> "planner-v1"),
      Map("QueryPlan" -> SchemaVersions.QueryPlan),
      Map("llm" -> "claude-haiku-5-5"),
      Vector(StageTokens("planner", 1, 2000L, 200L)),
      Map("plan" -> 812L, "retrieve" -> 140L),
      VerificationCounts(1, 0, 0, 0),
      b.isEmpty,
      if b.isEmpty then Vector(AbstentionReason.values.head) else Vector.empty,
      answerHash,
      At
    )

  lazy val audit: QueryAuditRecord = auditOf(Some(bundle))

/** The QuerySession and EvidenceBundle ports for dynamodb-query-audit-v1 ([[QueryAuditStore]]), run
  * over the DynamoDB adapter's in-memory fake and over the local file-backed adapter, with the same
  * expectations for both.
  */
class QueryAuditStoreSuite extends munit.FunSuite:
  import AuditFixtures.*

  private final case class Adapter(
      name: String,
      store: QueryAuditStore,
      v1: (KeyValueTable[QuerySessionItem], KeyValueTable[EvidenceBundleItem]),
      writes: () => Long,
      items: DynamoTable => Vector[Item],
      reopen: () => QueryAuditStore
  )

  private def memAdapter(): Adapter =
    val (t, b) = KeyValueTables.inMemory(storage.dynamodb, storage.retry)
    Adapter(
      "dynamodb-fake",
      t.queryAudit,
      (t.querySession, t.evidenceBundle),
      () => b.writes,
      b.items,
      () => t.queryAudit
    )

  private def fileItems(folder: Path, t: DynamoTable): Vector[Item] =
    val f = folder.resolve(s"${t.logicalName}.jsonl")
    if !Files.exists(f) then Vector.empty
    else
      Files
        .readAllLines(f, StandardCharsets.UTF_8)
        .asScala
        .toVector
        .map(l => DynamoContract.parseItemLine(l).fold(es => fail(es.toString), identity))

  private def fileAdapter(): Adapter =
    val out = RuntimeOutputConfig(Files.createTempDirectory("audit-runtime").toString)
    val s = LocalAuditStore
      .create(out, "audit-run", storage.dynamodb, storage.retry)
      .fold(e => fail(e), identity)
    Adapter(
      "local-file",
      s.queryAudit,
      (s.querySession, s.evidenceBundle),
      () => LocalAuditStore.Tables.toVector.map(s.backend.lineCount).sum,
      t => fileItems(s.folder, t),
      () =>
        s.close()
        LocalAuditStore
          .open(s.folder, storage.dynamodb, storage.retry)
          .fold(e => fail(e), identity)
          .queryAudit
    )

  private def both(body: Adapter => Unit): Unit =
    Vector(memAdapter(), fileAdapter()).foreach { a =>
      try body(a)
      catch
        case e: munit.FailException =>
          fail(s"[${a.name}] ${e.getMessage}", e)
    }

  private def rowsOf(b: QueryEvidenceBundle, at: String = At): QueryEvidenceBundleRows =
    QueryEvidenceBundleRows.fromBundle(b, at).fold(es => fail(es.toString), identity)

  test("round trip: audit and bundle are written rows, header, audit, and read back assembled") {
    both { a =>
      val w = a.store.record(audit, Some(bundle))
      assert(w.complete, w)
      val bw = w.bundle.get
      assertEquals((bw.rows.written, bw.rows.total), (2L, 2L))
      assertEquals(bw.header, Some(WriteOutcome.Written))
      assertEquals(w.audit, Some(WriteOutcome.Written))
      assertEquals(a.writes(), 4L)
      assertEquals(a.store.getAudit(Q), Right(Some(audit)))
      assertEquals(a.store.getBundle(Q), Right(Some(bundle)))
      assertEquals(a.store.readQuery(Q), Right(Some(StoredQuery(audit, Some(bundle)))))
      // Keys: audit SK "audit", header SK "bundle", rows SK = evidence ID under the row prefix.
      assertEquals(
        a.items(DynamoTable.QUERY_SESSION).map(_("sessionKey")),
        Vector(AttributeValue.S("audit"))
      )
      val sks = a.items(DynamoTable.EVIDENCE_BUNDLE).map(_("evidenceId")).collect {
        case AttributeValue.S(s) => s
      }
      assertEquals(sks.toSet, Set("bundle") ++ bundle.allEvidence.map(_.evidenceId))
      assert(sks.filter(_ != "bundle").forall(_.startsWith(QueryAuditStore.RowPrefix)))
      // Reopened (the file adapter replays its JSONL): the same reads.
      val again = a.reopen()
      assertEquals(again.readQuery(Q), Right(Some(StoredQuery(audit, Some(bundle)))))
      // Absent query: nothing.
      assertEquals(again.readQuery("qry-absent"), Right(None))
      assertEquals(again.getBundle("qry-absent"), Right(None))
    }
  }

  test("round trip: an abstaining audit without a bundle stores the audit item only") {
    both { a =>
      val abstain = auditOf(None, "qry-abstain")
      val w = a.store.record(abstain, None)
      assert(w.complete, w)
      assertEquals(w.bundle, None)
      assertEquals(a.items(DynamoTable.EVIDENCE_BUNDLE), Vector.empty)
      assertEquals(a.store.readQuery("qry-abstain"), Right(Some(StoredQuery(abstain, None))))
      assertEquals(a.store.getBundle("qry-abstain"), Right(None))
    }
  }

  test("idempotent rewrite: the same audit and bundle write nothing, even with a new recordedAt") {
    both { a =>
      assert(a.store.record(audit, Some(bundle)).complete)
      val before = a.writes()
      val again = a.store.record(audit, Some(bundle))
      assert(again.complete, again)
      assertEquals((again.bundle.get.rows.unchanged, again.bundle.get.rows.newWrites), (2L, 0L))
      assertEquals(again.bundle.get.header, Some(WriteOutcome.Unchanged))
      assertEquals(again.audit, Some(WriteOutcome.Unchanged))
      // recordedAt on header and rows is volatile.
      val later = a.store.putBundle(bundle, Later)
      assert(later.complete, later)
      assertEquals(later.header, Some(WriteOutcome.Unchanged))
      assertEquals(a.writes(), before)
      assertEquals(a.store.getBundle(Q), Right(Some(bundle)))
    }
  }

  test("conflict: different content under the same query ID is never written") {
    both { a =>
      assert(a.store.record(audit, Some(bundle)).complete)
      val before = a.writes()
      // A different audit record (answer hash) for the stored query.
      val otherAnswer = audit.copy(answerHash = "sha256:" + "b" * 64)
      assert(a.store.putAudit(otherAnswer).isInstanceOf[WriteOutcome.Conflict])
      val viaRecord = a.store.record(otherAnswer, Some(bundle))
      assert(!viaRecord.complete)
      assert(viaRecord.audit.exists(_.isInstanceOf[WriteOutcome.Conflict]), viaRecord)
      // A different bundle (other evidence) for the same query: refused before any write.
      val other = bundleOf(Vector(metric(researcher(1), 5)), Vector.empty)
      val ow = a.store.putBundle(other, At)
      assert(!ow.complete && ow.header.isEmpty && ow.rows.total == 0L, ow)
      assert(ow.problems.exists(_.contains("different bundle header")), ow.problems)
      // The same evidence with a different header field: refused before any write.
      val retuned = bundle.copy(estimatedTokens = 500)
      val rw = a.store.putBundle(retuned, At)
      assert(rw.problems.exists(_.contains("different bundle header")), rw.problems)
      // An audit that does not match its bundle: nothing written at all.
      val mismatched =
        a.store.record(auditOf(Some(other)).copy(evidenceIds = Vector.empty), Some(other))
      assertEquals((mismatched.bundle, mismatched.audit), (None, None))
      assert(mismatched.problems.exists(_.contains("evidenceIds")), mismatched.problems)
      assertEquals(a.writes(), before)
      assertEquals(a.store.readQuery(Q), Right(Some(StoredQuery(audit, Some(bundle)))))
    }
  }

  test("conflict: rows of another bundle in the partition refuse the bundle (no header written)") {
    both { a =>
      val other = bundleOf(Vector(metric(researcher(2), 3)), Vector.empty)
      // Rows of `other` only (an interrupted write of another bundle).
      assertEquals(a.store.rows.putAll(rowsOf(other).rows).written, 1L)
      val before = a.writes()
      val w = a.store.putBundle(bundle, At)
      assert(w.problems.exists(_.contains("another bundle")), w.problems)
      assertEquals((w.header, a.writes()), (None, before))
    }
  }

  test("conflict: a row stored with different content stops the header") {
    both { a =>
      val rs = rowsOf(bundle)
      // The semantic row of this bundle is stored at a wrong position (different content).
      val wrong = rs.rows(1).copy(position = 7)
      assertEquals(a.store.rows.put(wrong), WriteOutcome.Written)
      val w = a.store.putBundle(bundle, At)
      assertEquals((w.rows.written, w.rows.conflicts), (1L, 1L))
      assertEquals(w.header, None)
      assert(w.problems.exists(_.contains("header not written")), w.problems)
      assert(!w.complete)
      // The header was never written, so the bundle is not readable and the audit is refused.
      assert(a.store.getBundle(Q).left.exists(_.exists(_.contains("incomplete"))))
      val r = a.store.record(audit, Some(bundle))
      assertEquals(r.audit, None)
      assertEquals(a.store.getAudit(Q), Right(None))
    }
  }

  test("partial bundle: rows without a header are refused on read, and a rewrite finishes them") {
    both { a =>
      val rs = rowsOf(bundle)
      assertEquals(a.store.rows.putAll(rs.rows).written, 2L)
      val partial = a.store.getBundle(Q)
      assert(partial.left.exists(_.exists(_.contains("without a header"))), partial)
      val w = a.store.putBundle(bundle, At)
      assert(w.complete, w)
      assertEquals((w.rows.unchanged, w.header), (2L, Some(WriteOutcome.Written)))
      assertEquals(a.store.getBundle(Q), Right(Some(bundle)))
    }
  }

  test("missing rows: a header whose rows are not all present is refused on read") {
    both { a =>
      val rs = rowsOf(bundle)
      // Only the graph row, then the header directly (bypassing the store's write order).
      assertEquals(a.store.rows.put(rs.rows.head), WriteOutcome.Written)
      assertEquals(a.store.headers.put(rs.header), WriteOutcome.Written)
      val r = a.store.getBundle(Q)
      assert(r.left.exists(_.exists(_.contains("semantic rows"))), r)
      // An audit item that names the bundle is not read as a valid query either.
      assertEquals(a.store.putAudit(audit), WriteOutcome.Written)
      assert(a.store.readQuery(Q).isLeft)
    }
  }

  test("missing bundle: an audit that names a bundle which is not stored is refused on read") {
    both { a =>
      assertEquals(a.store.putAudit(audit), WriteOutcome.Written)
      assertEquals(a.store.getAudit(Q), Right(Some(audit)))
      val r = a.store.readQuery(Q)
      assert(r.left.exists(_.exists(_.contains("not stored"))), r)
    }
  }

  test("transient failures: rows not stored after the retries stop the header; a retry finishes") {
    val inner = InMemoryDynamoBackend()
    val backend = RowWriteFailingBackend(inner)
    val (retrier, sleeps) = recordingRetrier()
    val store = QueryAuditStore(backend, storage.dynamodb.batchSize, retrier)
    val rs = rowsOf(bundle)
    assertEquals(store.rows.put(rs.rows.head), WriteOutcome.Written)
    // Prechecks and reads succeed; every conditional create of an evidence row fails.
    backend.failRowWrites = true
    val failed = store.putBundle(bundle, At)
    assert(!failed.complete)
    assertEquals((failed.rows.unchanged, failed.rows.failed), (1L, 1L))
    assertEquals(failed.header, None)
    assert(failed.problems.exists(_.contains("header not written")), failed.problems)
    assert(sleeps.nonEmpty, "retries were attempted with backoff")
    assert(store.getBundle(Q).isLeft, "rows without a header are not a bundle")
    // The failure stops; the same bundle again finishes the write.
    backend.failRowWrites = false
    val w = store.putBundle(bundle, At)
    assert(w.complete, w)
    assertEquals((w.rows.unchanged, w.rows.written), (1L, 1L))
    assertEquals(store.getBundle(Q), Right(Some(bundle)))
  }

  test("mixed contract: an EvidenceBundle partition with dynamodb-items-v1 rows is refused") {
    both { a =>
      val (_, v1Evidence) = a.v1
      val v1Row = Fixtures.evidenceRow
      assertEquals(v1Evidence.put(v1Row), WriteOutcome.Written)
      val q = Fixtures.QueryId
      val b = bundleOf(Vector(metric(R1, 2)), Vector.empty, q)
      val before = a.writes()
      val w = a.store.putBundle(b, At)
      assert(w.problems.exists(_.contains("mixed")), w.problems)
      assertEquals((w.header, a.writes()), (None, before))
      val r = a.store.getBundle(q)
      assert(r.left.exists(_.exists(_.contains("mixed"))), r)
      // dynamodb-items-v1 behaviour is unchanged: the v1 row reads as before.
      assertEquals(v1Evidence.get(ItemKey(q, v1Row.evidenceId)), Right(Some(v1Row)))
      assertEquals(v1Evidence.query(q, None, 10), Right(Vector(v1Row)))
    }
  }

  test("mixed contract: QuerySession holds the v1 session row and the audit item side by side") {
    both { a =>
      val (v1Session, v1Evidence) = a.v1
      val s = session(Q)
      assertEquals(v1Session.put(s), WriteOutcome.Written)
      assert(a.store.record(audit, Some(bundle)).complete)
      assertEquals(v1Session.get(ItemKey(Q, QuerySessionItem.SessionKey)), Right(Some(s)))
      assertEquals(v1Session.query(Q, Some(QuerySessionItem.SessionKey), 10), Right(Vector(s)))
      assertEquals(a.store.getAudit(Q), Right(Some(audit)))
      // A v1 reader rejects the new items rather than misreading them (v1 behaviour unchanged):
      // an unprefixed QuerySession query and an EvidenceBundle query of a Phase 9 partition.
      assert(v1Session.query(Q, None, 10).isLeft)
      assert(v1Evidence.query(Q, Some(QueryAuditStore.RowPrefix), 10).isLeft)
      assert(v1Evidence.get(ItemKey(Q, bundle.allEvidence.head.evidenceId)).isLeft)
      assertEquals(a.store.getBundle(Q), Right(Some(bundle)))
    }
  }

  test("parity: the same write sequence gives the same outcomes and items on both adapters") {
    val big = bundleOf(
      (0 until 30).toVector.map(i => metric(researcher(i), i + 1)),
      Vector(semantic),
      "qry-big"
    )
    val bigAudit = auditOf(Some(big), "qry-big")
    val abstain = auditOf(None, "qry-abstain")
    def run(a: Adapter): Vector[String] =
      def summary(w: QueryAuditWrite) =
        Vector(
          w.complete.toString,
          w.bundle.map(_.rows.toJson.toString).getOrElse("-"),
          w.bundle.flatMap(_.header).map(_.getClass.getSimpleName).getOrElse("-"),
          w.audit.map(_.getClass.getSimpleName).getOrElse("-"),
          w.problems.mkString("|")
        ).mkString(" ")
      Vector(
        summary(a.store.record(audit, Some(bundle))),
        summary(a.store.record(audit, Some(bundle))),
        summary(a.store.record(audit.copy(answerHash = "sha256:" + "c" * 64), Some(bundle))),
        summary(a.store.record(bigAudit, Some(big))),
        summary(a.store.record(bigAudit, Some(big))),
        summary(a.store.record(abstain, None)),
        a.store.putBundle(bundleOf(Vector(metric(researcher(99), 1)), Vector.empty), At).toString,
        a.store.readQuery(Q).toString,
        a.store.readQuery("qry-big").toString,
        a.store.readQuery("qry-abstain").toString
      )
    val mem = memAdapter()
    val file = fileAdapter()
    val m = run(mem)
    assertEquals(run(file), m)
    assert(m(3).startsWith("true"), m(3))
    // 30 + 1 rows go through bounded batches of conditional creates.
    assert(m(3).contains("\"written\":31"), m(3))
    LocalAuditStore.Tables.foreach { t =>
      assertEquals(file.items(t).toSet, mem.items(t).toSet, t.toString)
    }
    assertEquals(file.reopen().readQuery("qry-big"), Right(Some(StoredQuery(bigAudit, Some(big)))))
  }

  test("the live DynamoDB adapter maps every new item to SDK attributes and back losslessly") {
    val rs = rowsOf(bundle)
    val items = Vector(
      ItemCodecs.queryAudit.encode(
        QueryAuditItem.from(audit).fold(es => fail(es.toString), identity)
      ),
      ItemCodecs.queryEvidenceHeader.encode(rs.header)
    ) ++ rs.rows.map(ItemCodecs.queryEvidenceRow.encode)
    items.foreach { e =>
      val item = e.fold(es => fail(es.toString), identity)
      assertEquals(LiveDynamoBackend.fromSdk(LiveDynamoBackend.toSdk(item)), item)
    }
  }

  test(
    "bounds: a bundle above the readable size and an invalid bundle are refused before any write"
  ) {
    val a = memAdapter()
    val many =
      (0 until QueryAuditStore.MaxBundleItems + 1).toVector.map(i => metric(researcher(i), 1))
    val tooBig = bundleOf(many, Vector.empty, "qry-too-big")
    val w = a.store.putBundle(tooBig, At)
    assert(w.problems.exists(_.contains(s"at most ${QueryAuditStore.MaxBundleItems}")), w.problems)
    val invalid = bundle.copy(bundleId = "sc:evidence-bundle:" + "0" * 64)
    assert(a.store.putBundle(invalid, At).problems.nonEmpty)
    assert(
      a.store.putAudit(audit.copy(recordedAt = "yesterday")).isInstanceOf[WriteOutcome.Rejected]
    )
    assertEquals(a.writes(), 0L)
    assertEquals(QueryAuditStore.MaxBundleItems, DynamoBackend.MaxQueryLimit - 1)
    assert(IdFormatsCheck.rowPrefixMatchesEvidenceIds)
  }

/** Delegates to the in-memory fake; while `failRowWrites` is set, every put of an evidence row
  * (EvidenceBundle, SK other than `bundle`) throws a transient failure.
  */
private final class RowWriteFailingBackend(inner: InMemoryDynamoBackend) extends DynamoBackend:
  @volatile var failRowWrites: Boolean = false

  private def isRow(t: DynamoTable, item: Item): Boolean =
    t == DynamoTable.EVIDENCE_BUNDLE &&
      !item.get("evidenceId").contains(AttributeValue.S(QueryAuditContract.BundleHeaderKey))

  def getItem(t: DynamoTable, key: ItemKey): Option[Item] = inner.getItem(t, key)
  def batchGetItems(t: DynamoTable, keys: Vector[ItemKey]): BatchGetResult =
    inner.batchGetItems(t, keys)
  def putItem(t: DynamoTable, item: Item, condition: PutCondition): Boolean =
    if failRowWrites && isRow(t, item) then throw TransientStorageException("injected row failure")
    inner.putItem(t, item, condition)
  def batchPutItems(t: DynamoTable, items: Vector[Item]): Vector[Item] =
    if failRowWrites && items.exists(isRow(t, _)) then
      throw TransientStorageException("injected row failure")
    inner.batchPutItems(t, items)
  def query(t: DynamoTable, partition: String, prefix: Option[String], limit: Int): Vector[Item] =
    inner.query(t, partition, prefix, limit)

/** The row prefix is the evidence ID prefix. */
private object IdFormatsCheck:
  def rowPrefixMatchesEvidenceIds: Boolean =
    scholarchain.core.ids.IdFormats.EvidenceIdForm
      .matches(QueryAuditStore.RowPrefix + "0" * 64) &&
      !scholarchain.core.ids.IdFormats.EvidenceIdForm.matches(QueryAuditContract.BundleHeaderKey)
