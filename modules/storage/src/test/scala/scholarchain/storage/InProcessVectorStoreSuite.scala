package scholarchain.storage

import java.nio.file.{Files, Path, StandardOpenOption}

import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.SubsetFixtures.*
import scholarchain.storage.objectstore.*
import scholarchain.storage.vector.*

/** The vector-subset-v1 snapshot and the in-process vector store: exact cosine ranking with
  * committed expected values, filters, the top-K bound, read-only puts, and every load refusal
  * (SHA-256, model version, cap, existing directory), from a local directory and from an object
  * store.
  */
class InProcessVectorStoreSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](_ => Files.createTempDirectory("sc-inprocess"), deleteTree)

  private val Limit = 30
  private val q = Vector(1f, 0f, 0f, 0f)

  private def open(
      dir: Path,
      e: SnapshotExpectations = expect
  ): Either[String, InProcessVectorStore] =
    VectorSubsetSnapshot.readLocal(dir, e).map(InProcessVectorStore.of(_, e, Limit))

  private def keyOf(entity: String) =
    (researcherRecords ++ pathRecords).find(_.metadata.entityId == entity).get.key

  tmp.test("write then read: manifest counts, SHA-256s, and v2 metadata survive") { dir =>
    val snap = dir.resolve("s")
    val (m, sha) = writeSmallSnapshot(snap)
    assertEquals(m.totalVectors, 6L)
    assertEquals(
      m.indexes.map(i => i.index -> i.count),
      Vector(names.collaborationPath -> 1L, names.researcherProfile -> 5L)
    )
    assertEquals(m.metadataContract, VectorMetadataV2Contract.Version)
    assertEquals(
      sha,
      Digests.sha256Hex(Files.readAllBytes(snap.resolve(VectorSubsetContract.ManifestFileName)))
    )
    val s = open(snap).fold(fail(_), identity)
    assertEquals(s.snapshot.manifestSha256, sha)
    assertEquals(
      s.snapshot.indexes(names.researcherProfile).metadata,
      researcherRecords.map(_.metadata)
    )
  }

  tmp.test("exact cosine ranking against (1,0,0,0): committed scores, ties by ascending key") {
    dir =>
      val snap = dir.resolve("s")
      writeSmallSnapshot(snap)
      val s = open(snap).fold(fail(_), identity)
      val hits = s.queryVectorsV2(names.researcherProfile, q, 5, Map.empty).fold(fail(_), identity)
      // A (1,0,0,0) and D (2,0,0,0): cos 1 (tie, by key); C (1,1,0,0): cos 1/sqrt(2);
      // B (0,1,0,0): cos 0; E (-1,0,0,0): cos -1.
      val tie = Vector(keyOf(ResearcherA), keyOf(ResearcherD)).sorted
      assertEquals(
        hits.map(_.key),
        tie ++ Vector(keyOf(ResearcherC), keyOf(ResearcherB), keyOf(ResearcherE))
      )
      val expected = Vector(1.0, 1.0, 0.7071067811865476, 0.0, -1.0)
      hits.map(_.score).zip(expected).foreach((a, b) => assertEqualsDouble(a, b, 1e-12))
      assertEquals(hits(2).textKey, researcherRecords(2).metadata.textKey)
      assertEquals(hits(2).metadata.entityId, ResearcherC)
  }

  tmp.test("filters: entityId, windowId, documentType; unknown filter keys are refused") { dir =>
    val snap = dir.resolve("s")
    writeSmallSnapshot(snap)
    val s = open(snap).fold(fail(_), identity)
    val idx = names.researcherProfile
    def ids(f: Map[String, String]) =
      s.queryVectorsV2(idx, q, 5, f).map(_.map(_.metadata.entityId))
    assertEquals(ids(Map("entityId" -> ResearcherC)), Right(Vector(ResearcherC)))
    assertEquals(ids(Map("windowId" -> "y2015-2026")), Right(Vector(ResearcherB)))
    assertEquals(ids(Map("documentType" -> "collaboration-path")), Right(Vector()))
    assertEquals(
      ids(Map("documentType" -> "researcher-profile", "windowId" -> "all-years")).map(_.size),
      Right(4)
    )
    assert(ids(Map("textKey" -> "x")).isLeft)
    assert(ids(Map("runId" -> EmbedRunId)).isLeft)
  }

  tmp.test("top-K is bounded by vectorLimit; the query dimension is checked") { dir =>
    val snap = dir.resolve("s")
    writeSmallSnapshot(snap)
    val e = expect
    val s =
      VectorSubsetSnapshot.readLocal(snap, e).map(InProcessVectorStore.of(_, e, 2)).toOption.get
    assertEquals(s.queryVectorsV2(names.researcherProfile, q, 2, Map.empty).map(_.size), Right(2))
    assert(s.queryVectorsV2(names.researcherProfile, q, 3, Map.empty).isLeft)
    assert(s.queryVectorsV2(names.researcherProfile, q, 0, Map.empty).isLeft)
    assert(s.queryVectorsV2(names.researcherProfile, Vector(1f, 0f), 2, Map.empty).isLeft)
    assertEquals(s.topKLimit, 2)
  }

  tmp.test("v2 reads: getVectorsV2 and getMetadataV2; v1 reads name the version and fail") { dir =>
    val snap = dir.resolve("s")
    writeSmallSnapshot(snap)
    val s = open(snap).fold(fail(_), identity)
    val k = keyOf(ResearcherA)
    assertEquals(
      s.getVectorsV2(names.researcherProfile, Vector(k)).map(_.map(_.data)),
      Right(Vector(Vector(1f, 0f, 0f, 0f)))
    )
    assertEquals(
      s.getMetadataV2(names.researcherProfile, Vector(k, "absent")).map(_.keySet),
      Right(Set(k))
    )
    assert(s.queryVectors(names.researcherProfile, q, 1, Map.empty).left.exists(_.contains("v2")))
    assert(s.getMetadata(names.researcherProfile, Vector(k)).left.exists(_.contains("v2")))
  }

  tmp.test("the store is read-only: every put is rejected") { dir =>
    val snap = dir.resolve("s")
    writeSmallSnapshot(snap)
    val s = open(snap).fold(fail(_), identity)
    val rep = s.putVectorsV2(names.researcherProfile, researcherRecords.take(2))
    assertEquals((rep.rejected, rep.written), (2L, 0L))
    assertEquals(s.putVectors(names.researcherProfile, Vector()).total, 0L)
    assertEquals(s.putAllV2(names.researcherProfile, researcherRecords).rejected, 5L)
  }

  tmp.test("a changed byte in any snapshot file is refused (SHA-256 against the manifest)") { dir =>
    val snap = dir.resolve("s")
    writeSmallSnapshot(snap)
    val f = snap.resolve(names.researcherProfile).resolve(VectorSubsetContract.VectorsFileName)
    val bytes = Files.readAllBytes(f)
    bytes(0) = (bytes(0) ^ 1).toByte
    Files.write(f, bytes, StandardOpenOption.TRUNCATE_EXISTING)
    assert(clue(open(snap)).left.exists(_.contains("SHA-256")))
  }

  tmp.test("a model version or dimension other than the configured one is refused") { dir =>
    val snap = dir.resolve("s")
    writeSmallSnapshot(snap)
    assert(
      open(snap, expect.copy(embeddingModelVersion = "voyage-4/1024/float")).left
        .exists(_.contains("model version mismatch"))
    )
    assert(open(snap, expect.copy(dimension = 8)).left.exists(_.contains("dimension mismatch")))
  }

  tmp.test("a textKey containing a known bucket name is refused at load") { dir =>
    val snap = dir.resolve("s")
    writeSmallSnapshot(snap)
    // The index name itself contains the "bucket" here, so every textKey contains it.
    val e = expect.copy(knownBuckets = Set(names.researcherProfile))
    assert(clue(open(snap, e)).left.exists(_.contains("bucket")))
  }

  tmp.test("writing refuses more vectors than the cap, and an existing directory") { dir =>
    val over = VectorSubsetSnapshot.write(
      dir.resolve("over"),
      header(5),
      Vector(
        (
          names.researcherProfile,
          VectorDocumentType.RESEARCHER_PROFILE,
          researcherRecords ++ researcherRecords.take(1)
        )
      )
    )
    assert(clue(over).left.exists(_.contains("exceed the subset cap")))
    assert(!Files.exists(dir.resolve("over")))
    writeSmallSnapshot(dir.resolve("s"))
    assert(
      VectorSubsetSnapshot
        .write(dir.resolve("s"), header(10), Vector())
        .left
        .exists(_.contains("exists"))
    )
  }

  tmp.test("loading through an object store gives the same snapshot and ranking") { dir =>
    val snap = dir.resolve("s")
    val (_, sha) = writeSmallSnapshot(snap)
    val (objects, _) = ObjectStore.inMemory(storage.retry)
    val prov = ObjectProvenance(GraphRunId, "vector-subset-v1", "vector-subset/test")
    val prefix = s"vector-subsets/run_id=$GraphHex/"
    Files.walk(snap).filter(Files.isRegularFile(_)).forEach { p =>
      val rel = snap.relativize(p).toString
      objects.put(S3Location(BucketRole.RAG, prefix + rel), Files.readAllBytes(p), prov)
    }
    val key = prefix + VectorSubsetContract.ManifestFileName
    val fromS3 = VectorSubsetSnapshot.readObjects(objects, key, expect).fold(fail(_), identity)
    assertEquals(fromS3.manifestSha256, sha)
    val a = InProcessVectorStore
      .of(fromS3, expect, Limit)
      .queryVectorsV2(names.researcherProfile, q, 5, Map.empty)
    val b = open(snap).flatMap(_.queryVectorsV2(names.researcherProfile, q, 5, Map.empty))
    assertEquals(a, b)
    assert(VectorSubsetSnapshot.readObjects(objects, prefix + "other.json", expect).isLeft)
    assert(
      VectorSubsetSnapshot
        .readObjects(objects, s"vector-subsets/x/${VectorSubsetContract.ManifestFileName}", expect)
        .left
        .exists(_.contains("absent"))
    )
  }

  test("open from configuration refuses to start without a snapshot location") {
    val r = InProcessVectorStore.open(config)
    assert(clue(r).left.exists(_.contains("localDir is not set")))
  }
