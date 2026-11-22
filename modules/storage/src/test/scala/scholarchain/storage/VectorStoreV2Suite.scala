package scholarchain.storage

import java.nio.file.{Files, Path}

import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.SubsetFixtures.*
import scholarchain.storage.vector.*

/** The S3 Vectors port with s3-vectors-metadata-v2 (against the in-memory fake, which shares the
  * live adapter's port code) and the Phase 8b upload path that converts v1 to v2: the bucket rule,
  * key stability, idempotent re-puts, and refusals before any write.
  */
class VectorStoreV2Suite extends munit.FunSuite:
  private val tmp = FunFixture[Path](_ => Files.createTempDirectory("sc-vectors-v2"), deleteTree)
  private val Index = names.researcherProfile

  private def fake() =
    InMemoryVectorStore(names.all.map(_ -> Dim).toMap, storage.s3Vectors.batchSize, 30)

  test(
    "v2 put: written, identical re-put Unchanged, changed data Conflict; query returns textKey"
  ) {
    val v = fake()
    val rs = researcherRecords.take(3)
    assertEquals(v.putVectorsV2(Index, rs).written, 3L)
    assertEquals(v.putVectorsV2(Index, rs).unchanged, 3L)
    val changed = rs(0).copy(data = Vector(0f, 0f, 0f, 1f))
    assertEquals(v.putVectorsV2(Index, Vector(changed)).conflicts, 1L)
    val hits = v.queryVectorsV2(Index, Vector(1f, 0f, 0f, 0f), 1, Map.empty).fold(fail(_), identity)
    assertEquals(hits.map(_.metadata.entityId), Vector(ResearcherA))
    assertEquals(hits.head.textKey, rs(0).metadata.textKey)
    assertEqualsDouble(hits.head.score, 1.0, 1e-12)
    assert(
      v.queryVectors(Index, Vector(1f, 0f, 0f, 0f), 1, Map.empty).left.exists(_.contains("v2"))
    )
  }

  test("v2 put: a textKey of another index, a URI, or a known bucket is rejected") {
    val v = InMemoryVectorStore(
      names.all.map(_ -> Dim).toMap,
      storage.s3Vectors.batchSize,
      30,
      InMemoryVectorBackend(names.all.map(_ -> Dim).toMap),
      storage.retry
    )
    val r = researcherRecords(0)
    assertEquals(v.putVectorsV2(names.paperAbstract, Vector(r)).rejected, 1L)
    val uri = r.copy(metadata = r.metadata.copy(textKey = s"s3://$Bucket/${r.metadata.textKey}"))
    val rep = v.putVectorsV2(Index, Vector(uri))
    assertEquals(rep.rejected, 1L)
    assert(rep.problems.head.reasons.exists(_.contains("not a URI")))
    val checked = CheckedVectorStore(
      InMemoryVectorBackend(names.all.map(_ -> Dim).toMap),
      Retrier(storage.retry, _ => (), () => 0.0),
      names.all.toSet,
      storage.s3Vectors.batchSize,
      30,
      Set(Index)
    )
    assert(
      checked.putVectorsV2(Index, Vector(r)).problems.head.reasons.exists(_.contains("bucket"))
    )
  }

  private def localV1(dir: Path, records: Vector[VectorRecord]) =
    val (store, backend) = LocalVectorBackend.store(dir, storage.s3Vectors, Dim, storage.retry)
    assertEquals(store.putAll(Index, records).written, records.size.toLong)
    (store, backend)

  private val v1Records = Vector(
    v1(VectorDocumentType.RESEARCHER_PROFILE, ResearcherA, Vector(1f, 0f, 0f, 0f)),
    v1(VectorDocumentType.RESEARCHER_PROFILE, ResearcherB, Vector(0f, 1f, 0f, 0f)),
    v1(VectorDocumentType.RESEARCHER_PROFILE, ResearcherC, Vector(1f, 1f, 0f, 0f))
  )

  tmp.test("8b upload: v1 converted to v2 with the configured bucket; keys and data unchanged") {
    dir =>
      val (src, backend) = localV1(dir, v1Records)
      val target = fake()
      val rep = VectorUploadV2
        .uploadIndex(src, backend.keys(Index), target, Index, Some(Bucket))
        .fold(fail(_), identity)
      assertEquals(rep.written, 3L)
      val got = target.getVectorsV2(Index, v1Records.map(_.key)).fold(fail(_), identity)
      assertEquals(got.map(_.key).toSet, v1Records.map(_.key).toSet)
      got.foreach { g =>
        val o = v1Records.find(_.key == g.key).get
        assertEquals(g.data, o.data)
        assertEquals(s"s3://$Bucket/${g.metadata.textKey}", o.metadata.textS3Uri)
        assert(!g.metadata.textKey.contains(Bucket))
      }
      val again = VectorUploadV2.uploadIndex(src, backend.keys(Index), target, Index, Some(Bucket))
      assertEquals(again.map(_.unchanged), Right(3L))
  }

  tmp.test("8b upload: a wrong bucket, a mix of buckets, or no bucket refuses before any write") {
    dir =>
      val mixed = v1Records.take(2) :+
        v1(
          VectorDocumentType.RESEARCHER_PROFILE,
          ResearcherD,
          Vector(2f, 0f, 0f, 0f),
          bucket = OtherBucket
        )
      val (src, backend) = localV1(dir, mixed)
      val target = fake()
      val keys = backend.keys(Index)
      assert(clue(VectorUploadV2.uploadIndex(src, keys, target, Index, Some(Bucket))).isLeft)
      assert(VectorUploadV2.uploadIndex(src, keys.take(2), target, Index, Some(OtherBucket)).isLeft)
      assert(
        VectorUploadV2
          .uploadIndex(src, keys, target, Index, None)
          .left
          .exists(_.contains("storage.ragBucket"))
      )
      assertEquals(target.size(Index), 0)
      val rep = VectorUploadV2.convertAndPut(target, Index, v1Records, Some(OtherBucket))
      assertEquals((rep.rejected, rep.written), (3L, 0L))
  }
