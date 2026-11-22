package scholarchain.storage

import java.nio.file.Files

import scholarchain.core.config.RuntimeOutputConfig
import scholarchain.core.storage.{DynamoTable, PutCondition, QuerySessionStatus}
import scholarchain.storage.Fixtures.*
import scholarchain.storage.keyvalue.*

/** The file-backed QuerySession and EvidenceBundle tables: append-only JSONL in a fresh run folder,
  * with the same write outcomes as the DynamoDB adapter over the in-memory fake.
  */
class LocalAuditStoreSuite extends munit.FunSuite:
  private def runtimeOutput() = RuntimeOutputConfig(Files.createTempDirectory("runtime").toString)

  private def fresh(label: String = "q-run-1"): LocalAuditStore =
    LocalAuditStore
      .create(runtimeOutput(), label, storage.dynamodb, storage.retry)
      .fold(e => fail(e), identity)

  private def answered = session().copy(status = QuerySessionStatus.ANSWERED)

  test("the run folder is fresh: an existing folder and a malformed run label are refused") {
    val out = runtimeOutput()
    val s =
      LocalAuditStore.create(out, "run-a", storage.dynamodb, storage.retry).fold(fail(_), identity)
    assertEquals(s.folder, LocalAuditStore.folderOf(out, "run-a"))
    assert(s.folder.toString.endsWith("audit/run=run-a"))
    assert(LocalAuditStore.create(out, "run-a", storage.dynamodb, storage.retry).isLeft)
    assert(LocalAuditStore.create(out, "../escape", storage.dynamodb, storage.retry).isLeft)
    assert(LocalAuditStore.create(out, "", storage.dynamodb, storage.retry).isLeft)
  }

  test("QuerySession: written, unchanged on the same content, updated by appending a new line") {
    val s = fresh()
    assertEquals(s.querySession.put(session()), WriteOutcome.Written)
    assertEquals(s.querySession.put(session()), WriteOutcome.Unchanged)
    assertEquals(s.querySession.put(answered), WriteOutcome.Updated)
    assertEquals(s.querySession.get(ItemKey(QueryId, "session")), Right(Some(answered)))
    assertEquals(s.backend.lineCount(DynamoTable.QUERY_SESSION), 2L)
    s.close()
    // Reopen: the last line of the key is the current item.
    val again =
      LocalAuditStore.open(s.folder, storage.dynamodb, storage.retry).fold(fail(_), identity)
    assertEquals(again.querySession.get(ItemKey(QueryId, "session")), Right(Some(answered)))
  }

  test(
    "EvidenceBundle: written only if absent; different content is a Conflict and is never appended"
  ) {
    val s = fresh()
    assertEquals(s.evidenceBundle.put(evidenceRow), WriteOutcome.Written)
    // recordedAt is volatile: same content.
    assertEquals(
      s.evidenceBundle.put(evidenceRow.copy(recordedAt = "2026-11-18T00:00:00Z")),
      WriteOutcome.Unchanged
    )
    val altered = evidenceRow.copy(bundleProvenanceJson = """{"altered":true}""")
    assert(s.evidenceBundle.put(altered).isInstanceOf[WriteOutcome.Conflict])
    val batch = s.evidenceBundle.putAll(Vector(altered))
    assertEquals((batch.conflicts, batch.newWrites), (1L, 0L))
    assertEquals(s.backend.lineCount(DynamoTable.EVIDENCE_BUNDLE), 1L)
    assertEquals(
      s.evidenceBundle.get(ItemKey(QueryId, evidenceRow.evidenceId)),
      Right(Some(evidenceRow))
    )
    assertEquals(s.evidenceBundle.query(QueryId, None, 10), Right(Vector(evidenceRow)))
    s.close()
    val again =
      LocalAuditStore.open(s.folder, storage.dynamodb, storage.retry).fold(fail(_), identity)
    assert(again.evidenceBundle.put(altered).isInstanceOf[WriteOutcome.Conflict])
    assertEquals(again.backend.lineCount(DynamoTable.EVIDENCE_BUNDLE), 1L)
  }

  test("the same write sequence gives the same outcomes as the DynamoDB adapter over the fake") {
    val (mem, _) = KeyValueTables.inMemory(storage.dynamodb, storage.retry)
    val file = fresh()
    val altered = evidenceRow.copy(bundleProvenanceJson = """{"altered":true}""")
    def run(
        qs: KeyValueTable[scholarchain.core.storage.QuerySessionItem],
        eb: KeyValueTable[scholarchain.core.storage.EvidenceBundleItem]
    ) =
      Vector(
        qs.put(session()),
        qs.put(session()),
        qs.put(answered),
        qs.put(session("qry-test-2")),
        eb.put(evidenceRow),
        eb.put(evidenceRow),
        eb.put(altered)
      ).map(_.getClass.getSimpleName) :+ eb.putAll(Vector(evidenceRow, altered)).toJson.toString
    assertEquals(
      run(file.querySession, file.evidenceBundle),
      run(mem.querySession, mem.evidenceBundle)
    )
    assertEquals(
      file.querySession.query(QueryId, None, 10),
      mem.querySession.query(QueryId, None, 10)
    )
  }

  test(
    "only the QuerySession and EvidenceBundle tables are served; the files are append-only JSONL"
  ) {
    val s = fresh()
    val item = ledgerManifest().toItem
    intercept[IllegalArgumentException](
      s.backend.putItem(DynamoTable.RUN_LEDGER, item, PutCondition.IF_NOT_EXISTS)
    )
    s.querySession.put(session())
    s.querySession.put(answered)
    val lines = Files.readAllLines(s.backend.file(DynamoTable.QUERY_SESSION))
    assertEquals(lines.size, 2)
    assert(lines.get(0).contains("PLANNED") && lines.get(1).contains("ANSWERED"), lines.toString)
    assertEquals(
      scholarchain.core.storage.DynamoContract
        .parseItemLine(lines.get(1))
        .flatMap(scholarchain.core.storage.QuerySessionItem.fromItem),
      Right(answered)
    )
  }
