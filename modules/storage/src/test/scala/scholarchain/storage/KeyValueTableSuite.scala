package scholarchain.storage

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.config.{JitterMode, RetryPolicy}
import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.keyvalue.*

/** KeyValue tables over the in-memory DynamoDB fake (no AWS). */
class KeyValueTableSuite extends munit.FunSuite:

  private def tables(batch: Int = storage.dynamodb.batchSize, draw: Double = 0.5) =
    val backend = InMemoryDynamoBackend()
    val (retrier, sleeps) = recordingRetrier(draw = draw)
    (KeyValueTables(backend, batch, retrier), backend, sleeps)

  /** Records the size of every batch request, then delegates. */
  private final class Recording(inner: DynamoBackend) extends DynamoBackend:
    val putBatchSizes: ArrayBuffer[Int] = ArrayBuffer.empty
    val getBatchSizes: ArrayBuffer[Int] = ArrayBuffer.empty
    def getItem(t: DynamoTable, k: ItemKey) = inner.getItem(t, k)
    def batchGetItems(t: DynamoTable, ks: Vector[ItemKey]) =
      getBatchSizes += ks.size
      inner.batchGetItems(t, ks)
    def putItem(t: DynamoTable, i: Item, c: PutCondition) = inner.putItem(t, i, c)
    def batchPutItems(t: DynamoTable, is: Vector[Item]) =
      putBatchSizes += is.size
      inner.batchPutItems(t, is)
    def query(t: DynamoTable, p: String, s: Option[String], l: Int) = inner.query(t, p, s, l)

  test(
    "configuration: batch size 25 and retry policy 5 attempts, 200 ms base, 5 s cap, full jitter"
  ) {
    assertEquals(storage.dynamodb.batchSize, 25)
    assertEquals(storage.retry, RetryPolicy(5, 200, 5000, JitterMode.FULL))
  }

  test("serialization round trip of all five item types through the fake") {
    val (t, backend, _) = tables()
    val link = linkItem(1)
    assertEquals(t.entityLinkCache.put(link), WriteOutcome.Written)
    assertEquals(
      t.entityLinkCache.get(ItemKey(link.mentionId, link.researcherId)),
      Right(Some(link))
    )
    val m = ledgerManifest()
    assertEquals(t.runLedger.put(m), WriteOutcome.Written)
    assertEquals(t.runLedger.get(ItemKey(GraphRunId, "manifest")), Right(Some(m)))
    val s = session()
    assertEquals(t.querySession.put(s), WriteOutcome.Written)
    assertEquals(t.querySession.get(ItemKey(s.queryId, "session")), Right(Some(s)))
    assertEquals(s.expiresAtEpochSeconds - s.createdAtEpochSeconds, 604800L)
    assertEquals(t.evidenceBundle.put(evidenceRow), WriteOutcome.Written)
    assertEquals(
      t.evidenceBundle.get(ItemKey(QueryId, evidenceRow.evidenceId)),
      Right(Some(evidenceRow))
    )
    val a = artifact()
    assertEquals(t.artifactRegistry.put(a), WriteOutcome.Written)
    assertEquals(t.artifactRegistry.get(ItemKey("LOAD_FILE", a.artifactId)), Right(Some(a)))
    // The stored item is the contract's DynamoDB JSON form, and survives the JSONL line format.
    val stored = backend.items(DynamoTable.ENTITY_LINK_CACHE).head
    val line = DynamoContract.itemLine(stored)
    assertEquals(
      DynamoContract.parseItemLine(line).flatMap(EntityLinkCacheItem.fromItem),
      Right(link)
    )
    assertEquals(stored.get("contractVersion"), Some(AttributeValue.S("dynamodb-items-v1")))
  }

  test("idempotent reload: the same 60 items loaded twice leave the same state and 0 new writes") {
    val (t, backend, _) = tables()
    val items = (1 to 60).map(linkItem(_)).toVector
    val first = t.entityLinkCache.putAll(items)
    assertEquals((first.written, first.unchanged, first.failureCount), (60L, 0L, 0L))
    val stateAfterFirst = backend.items(DynamoTable.ENTITY_LINK_CACHE)
    val writesAfterFirst = backend.writes
    val callsAfterFirst = backend.batchPutCalls
    val second = t.entityLinkCache.putAll(items)
    assertEquals(second.newWrites, 0L)
    assertEquals((second.unchanged, second.failureCount), (60L, 0L))
    assertEquals(backend.writes, writesAfterFirst)
    assertEquals(backend.batchPutCalls, callsAfterFirst)
    assertEquals(backend.items(DynamoTable.ENTITY_LINK_CACHE), stateAfterFirst)
    assertEquals(stateAfterFirst.size, 60)
  }

  test("a changed UNCONDITIONAL item is Updated (EntityLinkCache from a later graph run)") {
    val (t, _, _) = tables()
    t.entityLinkCache.putAll(Vector(linkItem(1), linkItem(2)))
    val r = t.entityLinkCache.putAll(Vector(linkItem(1).copy(confidence = 0.5), linkItem(2)))
    assertEquals((r.updated, r.unchanged, r.written), (1L, 1L, 0L))
    assertEquals(
      t.entityLinkCache.get(ItemKey(mentionId(1), R1)).map(_.map(_.confidence)),
      Right(Some(0.5))
    )
  }

  test("batches never exceed the configured size; 60 items take 3 batch writes of at most 25") {
    val rec = Recording(InMemoryDynamoBackend())
    val (retrier, _) = recordingRetrier()
    val table = KeyValueTable(rec, ItemCodecs.entityLinkCache, 25, retrier)
    table.putAll((1 to 60).map(linkItem(_)))
    assertEquals(rec.putBatchSizes.toVector, Vector(25, 25, 10))
    assert(rec.getBatchSizes.forall(_ <= 25))
    intercept[IllegalArgumentException](KeyValueTable(rec, ItemCodecs.entityLinkCache, 26, retrier))
    intercept[IllegalArgumentException](KeyValueTable(rec, ItemCodecs.entityLinkCache, 0, retrier))
  }

  test("the fake enforces DynamoDB batch limits and distinct keys") {
    val backend = InMemoryDynamoBackend()
    val items = (1 to 26).map(i => linkItem(i).toItem).toVector
    intercept[IllegalArgumentException](backend.batchPutItems(DynamoTable.ENTITY_LINK_CACHE, items))
    intercept[IllegalArgumentException](
      backend.batchPutItems(DynamoTable.ENTITY_LINK_CACHE, Vector(items(0), items(0)))
    )
    assertEquals(backend.itemCount(DynamoTable.ENTITY_LINK_CACHE), 0)
  }

  test(
    "RunLedger manifest row: written only if absent; a different row is a Conflict, never overwritten"
  ) {
    val (t, backend, _) = tables()
    val m = ledgerManifest()
    assertEquals(m.putCondition, PutCondition.IF_NOT_EXISTS)
    assertEquals(t.runLedger.put(m), WriteOutcome.Written)
    // Only recordedAt differs (volatile): the same content, nothing written.
    val writes = backend.writes
    assertEquals(
      t.runLedger.put(ledgerManifest(at = "2026-11-18T00:00:00Z")),
      WriteOutcome.Unchanged
    )
    val conflict = t.runLedger.put(ledgerManifest(detail = """{"kind":"other"}"""))
    assert(conflict.isInstanceOf[WriteOutcome.Conflict], conflict.toString)
    assertEquals(backend.writes, writes)
    assertEquals(t.runLedger.get(ItemKey(GraphRunId, "manifest")), Right(Some(m)))
    // Step rows are UNCONDITIONAL: a status change is an update.
    assertEquals(t.runLedger.put(ledgerStep(1, LedgerStatus.STARTED)), WriteOutcome.Written)
    assertEquals(t.runLedger.put(ledgerStep(1, LedgerStatus.SUCCEEDED)), WriteOutcome.Updated)
  }

  test("EvidenceBundle: audit rows are never overwritten (put and putAll report a Conflict)") {
    val (t, backend, _) = tables()
    assertEquals(t.evidenceBundle.put(evidenceRow), WriteOutcome.Written)
    assertEquals(
      t.evidenceBundle.put(evidenceRow.copy(recordedAt = "2026-11-18T00:00:00Z")),
      WriteOutcome.Unchanged
    )
    val altered = evidenceRow.copy(bundleProvenanceJson = """{"altered":true}""")
    assert(t.evidenceBundle.put(altered).isInstanceOf[WriteOutcome.Conflict])
    val batch = t.evidenceBundle.putAll(Vector(altered))
    assertEquals((batch.conflicts, batch.newWrites), (1L, 0L))
    assertEquals(batch.problems.map(_.kind), Vector("conflict"))
    assertEquals(
      t.evidenceBundle.get(ItemKey(QueryId, evidenceRow.evidenceId)),
      Right(Some(evidenceRow))
    )
    assertEquals(backend.itemCount(DynamoTable.EVIDENCE_BUNDLE), 1)
  }

  test("ArtifactRegistry: the same artifact ID can never point at different bytes") {
    val (t, _, _) = tables()
    assertEquals(t.artifactRegistry.putAll(Vector(artifact())).written, 1L)
    val other = artifact(sha = "0" * 64)
    val r = t.artifactRegistry.putAll(Vector(other))
    assertEquals((r.conflicts, r.newWrites), (1L, 0L))
    assertEquals(
      t.artifactRegistry.get(ItemKey("LOAD_FILE", other.artifactId)).map(_.map(_.sha256)),
      Right(Some(Sha))
    )
  }

  test("a conditional create that loses a race compares with the stored item") {
    val (t, backend, _) = tables()
    // Another writer stored the row first; put() goes straight to the conditional create, the
    // condition fails, and the stored row is compared.
    backend.plant(DynamoTable.RUN_LEDGER, ledgerManifest().toItem)
    assertEquals(t.runLedger.put(ledgerManifest()), WriteOutcome.Unchanged)
    assertEquals(backend.putItemCalls, 1)
  }

  test("malformed items are rejected with a reason and never reach the table") {
    val (t, backend, _) = tables()
    val bad = linkItem(1).copy(mentionId = "mention-1")
    val r1 = t.entityLinkCache.put(bad)
    r1 match
      case WriteOutcome.Rejected(reasons) =>
        assert(reasons.exists(_.contains("mentionId")), reasons.toString)
      case other => fail(s"expected Rejected, got $other")
    val unmerged = linkItem(2).copy(mergeStatus = scholarchain.core.model.MergeStatus.UNMERGED)
    val outOfRange = linkItem(3).copy(confidence = 1.5)
    val report =
      t.entityLinkCache.putAll(Vector(bad, unmerged, outOfRange, linkItem(4)), i => i.mentionId)
    assertEquals((report.rejected, report.written), (3L, 1L))
    assertEquals(report.problems.map(_.ref), Vector("mention-1", mentionId(2), mentionId(3)))
    assert(report.problems(1).reasons.exists(_.contains("UNMERGED")))
    assertEquals(backend.itemCount(DynamoTable.ENTITY_LINK_CACHE), 1)
    // A stored item that breaks the contract is reported on read, not returned.
    backend.plant(DynamoTable.ENTITY_LINK_CACHE, linkItem(5).toItem - "contractVersion")
    assert(t.entityLinkCache.get(ItemKey(mentionId(5), R1)).isLeft)
  }

  test("a key repeated in one load: identical is Unchanged, different content is Rejected") {
    val (t, backend, _) = tables()
    val r =
      t.entityLinkCache.putAll(Vector(linkItem(1), linkItem(1), linkItem(1).copy(confidence = 0.1)))
    assertEquals((r.written, r.unchanged, r.rejected), (1L, 1L, 1L))
    assertEquals(
      t.entityLinkCache.get(ItemKey(mentionId(1), R1)).map(_.map(_.confidence)),
      Right(Some(0.97))
    )
    assertEquals(backend.writes, 1L)
  }

  test("unprocessed items are retried with the configured backoff until written") {
    val (t, backend, sleeps) = tables(draw = 0.999)
    backend.leaveUnprocessed(5, 2)
    val r = t.entityLinkCache.putAll((1 to 25).map(linkItem(_)))
    assertEquals((r.written, r.failed, r.retries), (25L, 0L, 2L))
    assertEquals(backend.itemCount(DynamoTable.ENTITY_LINK_CACHE), 25)
    assertEquals(backend.batchPutCalls, 3)
    // Full jitter with draw 0.999: just under the ceilings 200 ms and 400 ms.
    assertEquals(sleeps.toVector, Vector(200L, 400L))
  }

  test("items still unprocessed after maxAttempts rounds are reported as failed, not written") {
    val (t, backend, sleeps) = tables()
    backend.leaveUnprocessed(3, 3, 3, 3, 3)
    val r = t.entityLinkCache.putAll((1 to 10).map(linkItem(_)))
    assertEquals((r.written, r.failed, r.retries), (7L, 3L, 4L))
    assertEquals(backend.batchPutCalls, 5)
    assertEquals(sleeps.size, 4)
    assert(r.problems.forall(p => p.kind == "failed" && p.reasons.head.contains("unprocessed")))
    assertEquals(backend.itemCount(DynamoTable.ENTITY_LINK_CACHE), 7)
  }

  test("unprocessed keys of the batch read are retried") {
    val (t, backend, _) = tables()
    backend.leaveUnprocessedKeys(4)
    val r = t.entityLinkCache.putAll((1 to 10).map(linkItem(_)))
    assertEquals((r.written, r.retries), (10L, 1L))
  }

  test("transient failures are retried; exhausted retries are a recorded failure") {
    val (t, backend, sleeps) = tables()
    backend.failNext(2)
    assertEquals(t.entityLinkCache.put(linkItem(1)), WriteOutcome.Written)
    assertEquals(sleeps.size, 2)
    backend.failNext(100)
    val r = t.entityLinkCache.putAll(Vector(linkItem(2)))
    assertEquals((r.failed, r.written), (1L, 0L))
    assertEquals(r.retries, 4L)
  }

  test("query: one partition in sort-key order, by prefix, and bounded") {
    val (t, _, _) = tables()
    Vector(3, 1, 2).foreach(n => t.runLedger.put(ledgerStep(n, LedgerStatus.SUCCEEDED)))
    t.runLedger.put(ledgerManifest())
    val steps = t.runLedger.query(GraphRunId, Some("step#"), 10).map(_.map(_.entryKey.render))
    assertEquals(steps, Right(Vector("step#001", "step#002", "step#003")))
    assertEquals(t.runLedger.query(GraphRunId, None, 2).map(_.size), Right(2))
    assert(t.runLedger.query(GraphRunId, None, 0).isLeft)
    assert(t.runLedger.query(GraphRunId, None, DynamoBackend.MaxQueryLimit + 1).isLeft)
  }

  test(
    "retrier: delay ceilings double up to the cap; full jitter stays in [0, ceiling]; others are not retried"
  ) {
    val policy = storage.retry
    val (none, _) = recordingRetrier(policy.copy(jitter = JitterMode.NONE))
    assertEquals(
      (1 to 7).map(none.delayMs).toVector,
      Vector(200L, 400L, 800L, 1600L, 3200L, 5000L, 5000L)
    )
    val (low, _) = recordingRetrier(policy, draw = 0.0)
    val (high, _) = recordingRetrier(policy, draw = 0.999999)
    assertEquals(low.delayMs(3), 0L)
    assertEquals(high.delayMs(3), 800L)
    val (r, sleeps) = recordingRetrier()
    var calls = 0
    intercept[IllegalStateException](r.run { calls += 1; throw IllegalStateException("permanent") })
    assertEquals((calls, sleeps.size), (1, 0))
    calls = 0
    intercept[TransientStorageException](r.run { calls += 1; throw TransientStorageException("t") })
    assertEquals((calls, sleeps.size, r.retries), (5, 4, 4L))
  }
