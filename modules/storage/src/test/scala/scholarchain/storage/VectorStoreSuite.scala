package scholarchain.storage

import scala.jdk.CollectionConverters.*

import scholarchain.core.model.SourceType
import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.vector.*

/** S3 Vectors semantics ([[CheckedVectorStore]]) over the in-memory backend: metadata limits, long
  * text, dimensions, duplicate keys, conflicts, transient-failure retries, batching, and the live
  * filter document.
  */
class VectorStoreSuite extends munit.FunSuite:
  private val Index = storage.s3Vectors.indexes.researcherProfile
  private val Dim = 4

  private def store(dims: Map[String, Int] = Map(Index -> Dim)) =
    val backend = InMemoryVectorBackend(dims)
    val (retrier, sleeps) = recordingRetrier()
    (
      CheckedVectorStore(
        backend,
        retrier,
        storage.s3Vectors.indexes.all.toSet,
        storage.s3Vectors.batchSize,
        storage.s3Vectors.maxTopK
      ),
      backend,
      sleeps
    )

  private def metadata(
      entity: String,
      window: String,
      text: String,
      model: String = "embedding-model-v1"
  ) =
    val hash = "sha256:" + Digests.sha256Hex(text)
    VectorMetadata(
      entity,
      window,
      VectorDocumentType.RESEARCHER_PROFILE,
      SourceType.DBLP,
      model,
      hash,
      s"s3://example-rag-bucket/texts/$Index/run_id=$GraphHex/${hash.stripPrefix("sha256:")}.json",
      GraphRunId
    )

  private def record(
      entity: String,
      window: String,
      data: Vector[Float],
      text: String = "t",
      model: String = "embedding-model-v1"
  ) =
    val m = metadata(entity, window, text, model)
    VectorRecord(VectorMetadataContract.keyOf(m).fold(e => fail(e.message), identity), data, m)

  private def reasons(r: WriteReport) = r.problems.flatMap(_.reasons).mkString(" | ")

  test("long text never enters metadata: a value over 256 characters is rejected with a reason") {
    val (v, backend, _) = store()
    val longModel = "m" * 257
    val r = v.putVectors(
      Index,
      Vector(record(R1, "all-years", Vector(1f, 0f, 0f, 0f), model = longModel))
    )
    assertEquals((r.rejected, r.written), (1L, 0L))
    assert(reasons(r).contains("at most 256 characters"), reasons(r))
    assertEquals(backend.size(Index), 0)
  }

  test(
    "metadata size limits: the worst case under the 256-character rule fits 2 KB filterable and 40 KB total"
  ) {
    val m = metadata(R1, "w" * 256, "x", "e" * 256)
    val big = m.copy(entityId = "sc:" + "a" * 253)
    assert(
      VectorMetadataContract.jsonBytes(
        big.filterable
      ) <= VectorMetadataContract.MaxFilterableMetadataBytes
    )
    assert(
      VectorMetadataContract.jsonBytes(big.all) <= VectorMetadataContract.MaxTotalMetadataBytes
    )
    // The limits themselves are enforced by the contract check every put runs.
    assertEquals(VectorMetadataContract.MaxFilterableMetadataBytes, 2048)
    assertEquals(VectorMetadataContract.MaxTotalMetadataBytes, 40 * 1024)
  }

  test(
    "dimension outside 1-4096 or different from the index, and non-finite values, are rejected"
  ) {
    val (v, _, _) = store(Map(Index -> Dim))
    val a = record(R1, "all-years", Vector(1f, 0f, 0f, 0f))
    val cases = Vector(
      a.copy(data = Vector.empty),
      a.copy(data = Vector.fill(4097)(0.5f)),
      a.copy(data = Vector(1f, 0f)),
      a.copy(data = Vector(Float.PositiveInfinity, 0f, 0f, 0f))
    )
    cases.foreach { c =>
      val r = v.putVectors(Index, Vector(c))
      assertEquals(r.rejected, 1L, c.data.size.toString)
    }
    assert(reasons(v.putVectors(Index, Vector(cases(1)))).contains("[1, 4096]"))
  }

  test(
    "duplicate keys in one batch are rejected; a key with different content is a Conflict; reload is Unchanged"
  ) {
    val (v, backend, _) = store()
    val a = record(R1, "all-years", Vector(1f, 0f, 0f, 0f))
    val dup = v.putVectors(Index, Vector(a, a))
    assertEquals((dup.rejected, dup.written), (2L, 0L))
    assert(reasons(dup).contains("duplicate key"))
    assertEquals(v.putVectors(Index, Vector(a)).written, 1L)
    val again = v.putVectors(Index, Vector(a))
    assertEquals((again.unchanged, again.newWrites), (1L, 0L))
    // Another writer stored different data under the key: never overwritten.
    backend.plant(
      Index,
      RawVector(a.key, Vector(0f, 1f, 0f, 0f), VectorMetadataCodec.toMap(a.metadata))
    )
    val c = v.putVectors(Index, Vector(a))
    assertEquals((c.conflicts, c.newWrites), (1L, 0L))
    assertEquals(backend.putCalls, 1)
  }

  test(
    "transient failures are retried with the configured backoff; still failing after 5 attempts is Failed"
  ) {
    val (v, backend, sleeps) = store()
    backend.failNext(2)
    val r = v.putVectors(Index, Vector(record(R1, "all-years", Vector(1f, 0f, 0f, 0f))))
    assertEquals((r.written, r.retries), (1L, 2L))
    assertEquals(sleeps.size, 2)
    backend.failNext(100)
    val f = v.putVectors(Index, Vector(record(R2, "all-years", Vector(0f, 1f, 0f, 0f))))
    assertEquals((f.failed, f.written), (1L, 0L))
    assertEquals(f.retries, (storage.retry.maxAttempts - 1).toLong)
  }

  test(
    "batches hold at most batchSize vectors; putAll splits larger inputs and rejects repeated keys"
  ) {
    val (v, backend, _) = store()
    val n = storage.s3Vectors.batchSize * 2 + 2
    val many =
      (0 until n).map(i => record(R1, s"w$i", Vector(1f, i.toFloat, 0f, 0f), s"text $i")).toVector
    assertEquals(v.putVectors(Index, many).rejected, n.toLong)
    assertEquals(backend.putCalls, 0)
    val r = v.putAll(Index, many :+ many.head)
    assertEquals((r.written, r.rejected), ((n - 1).toLong, 2L))
    assertEquals(backend.putCalls, 3)
    assertEquals(backend.size(Index), n - 1)
  }

  test("an index that is not configured, or does not exist, is refused") {
    val (v, _, _) = store(Map(Index -> Dim, "not-configured" -> Dim))
    val a = record(R1, "all-years", Vector(1f, 0f, 0f, 0f))
    assertEquals(v.putVectors("not-configured", Vector(a)).rejected, 1L)
    val other = storage.s3Vectors.indexes.paperAbstract
    assert(reasons(v.putVectors(other, Vector(a))).contains("does not exist"))
    assert(v.queryVectors("not-configured", Vector(1f, 0f, 0f, 0f), 3, Map.empty).isLeft)
  }

  test(
    "query: top-K within [1, maxTopK], filterable keys only, bounded values; stored metadata is re-validated"
  ) {
    val (v, backend, _) = store()
    val near = record(R1, "all-years", Vector(1f, 0.1f, 0f, 0f), "near")
    val far = record(R2, "all-years", Vector(0f, 1f, 0f, 0f), "far")
    v.putVectors(Index, Vector(near, far))
    val q = Vector(1f, 0f, 0f, 0f)
    assertEquals(
      v.queryVectors(Index, q, 2, Map("windowId" -> "all-years")).map(_.map(_.key)),
      Right(Vector(near.key, far.key))
    )
    assert(v.queryVectors(Index, q, storage.s3Vectors.maxTopK + 1, Map.empty).isLeft)
    assert(v.queryVectors(Index, q, 3, Map("runId" -> GraphRunId)).isLeft)
    assert(v.queryVectors(Index, q, 3, Map("entityId" -> "x" * 257)).isLeft)
    backend.plant(Index, RawVector("sc:vector:" + "0" * 64, q, Map("note" -> "free text")))
    assert(v.queryVectors(Index, q, 3, Map.empty).left.exists(_.contains("metadata")))
  }

  test("the live S3 Vectors filter is a document, never query text") {
    assertEquals(S3VectorsBackend.filterDocument(Map.empty), None)
    val one = S3VectorsBackend.filterDocument(Map("windowId" -> "all-years\"}")).get
    assertEquals(one.asMap.asScala("windowId").asMap.asScala("$eq").asString, "all-years\"}")
    val two = S3VectorsBackend.filterDocument(Map("windowId" -> "w", "entityId" -> R1)).get
    val and = two.asMap.asScala("$and").asList.asScala.map(_.asMap.asScala.keys.head)
    assertEquals(and.toVector, Vector("entityId", "windowId"))
  }
