package scholarchain.storage

import java.nio.file.{Files, Path}

import scholarchain.core.ids.TextHash
import scholarchain.core.model.LoadTarget
import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.SubsetFixtures.*
import scholarchain.storage.keyvalue.{ItemKey, KeyValueTables}
import scholarchain.storage.objectstore.*
import scholarchain.storage.vector.*

/** The TextStore read by textKey (hash verified, bucket never in the key) and the subset uploader
  * (snapshot files and texts into the RAG bucket of a fake object store, content-hash idempotent,
  * counts and bytes in RunLedger).
  */
class SubsetUploadSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](_ => Files.createTempDirectory("sc-subset-upload"), deleteTree)
  private val prov = ObjectProvenance(GraphRunId, "semantic-templates-v1", "fact-files/x.jsonl")

  /** A local object root holding the text of every small-snapshot record. */
  private def localTexts(root: Path): ObjectStore =
    val (s, _) = LocalObjectBackend.store(root, storage.retry)
    (researcherRecords ++ pathRecords).foreach { r =>
      val text = textOf(r.metadata.documentType, r.metadata.entityId)
      val res = s.put(S3Location(BucketRole.RAG, r.metadata.textKey), textBytes(text), prov)
      assert(res.isInstanceOf[PutResult.Written] || res.isInstanceOf[PutResult.Unchanged])
    }
    s

  // ---- TextStore ---------------------------------------------------------------------------------

  tmp.test("text store: reads by textKey and verifies the text hash") { dir =>
    localTexts(dir.resolve("objects"))
    val t = TextStore
      .local(dir.resolve("objects").resolve("rag"), Set(Bucket), storage.retry)
      .fold(fail(_), identity)
    val m = researcherRecords(2).metadata
    assertEquals(t.read(m.textKey, m.textHash), Right(textOf(m.documentType, m.entityId)))
    val other = researcherRecords(0).metadata.textHash
    assert(t.read(m.textKey, other).left.exists(_.contains("refused")))
  }

  tmp.test("text store: URIs, bucket names, absent texts, and tampered texts are refused") { dir =>
    val objects = localTexts(dir.resolve("objects"))
    val t = TextStore.overObjects(objects, Set(Bucket))
    val m = researcherRecords(0).metadata
    assert(t.read(s"s3://$Bucket/${m.textKey}", m.textHash).left.exists(_.contains("refused")))
    val withBucket = TextStore.overObjects(objects, Set(names.researcherProfile))
    assert(withBucket.read(m.textKey, m.textHash).left.exists(_.contains("bucket")))
    val absentHash = TextHash.of("never stored")
    assert(
      t.read(textKey(names.researcherProfile, absentHash), absentHash)
        .left
        .exists(_.contains("absent"))
    )
    val file = dir.resolve("objects").resolve("rag").resolve(m.textKey)
    Files.writeString(file, "tampered")
    assert(t.read(m.textKey, m.textHash).isLeft)
  }

  test("text store: the local root must be the rag directory of an object root") {
    assert(
      TextStore.local(java.nio.file.Paths.get("target/elsewhere"), Set(), storage.retry).isLeft
    )
  }

  test("text store: a bad expected hash is refused before any read") {
    val (objects, _) = ObjectStore.inMemory(storage.retry)
    assert(TextStore.overObjects(objects, Set()).read("texts/x", "md5:1").isLeft)
  }

  // ---- uploader ----------------------------------------------------------------------------------

  private val ManifestKey =
    s"vector-subsets/run_id=$GraphHex/${VectorSubsetContract.ManifestFileName}"

  tmp.test(
    "uploader: snapshot files then texts; a rerun is Unchanged; RunLedger has counts and bytes"
  ) { dir =>
    val snap = dir.resolve("snap")
    val (m, sha) = writeSmallSnapshot(snap)
    val texts = localTexts(dir.resolve("objects"))
    val (target, backend) = ObjectStore.inMemory(storage.retry)
    val (tables, _) = KeyValueTables.inMemory(storage.dynamodb, storage.retry)
    val first = SubsetUploader
      .upload(snap, expect, ManifestKey, target, texts, tables.runLedger)
      .fold(fail(_), identity)
    val fileBytes = m.indexes.map(i => i.vectorsFile.bytes + i.metadataFile.bytes).sum +
      Files.size(snap.resolve(VectorSubsetContract.ManifestFileName))
    assertEquals(first.runId, s"sc:run:$sha")
    assertEquals((first.snapshotFiles.written, first.snapshotFiles.failureCount), (5L, 0L))
    assertEquals(first.snapshotBytesWritten, fileBytes)
    assertEquals((first.texts.written, first.texts.failureCount), (6L, 0L))
    assert(first.textBytesWritten > 0)
    assertEquals(backend.objectCount, 11)
    val manifestObj = target.get(S3Location(BucketRole.RAG, ManifestKey)).toOption.flatten.get
    assertEquals(manifestObj.sha256, sha)
    assertEquals(manifestObj.provenance.runId, GraphRunId)
    assertEquals(manifestObj.provenance.schemaVersion, "vector-subset-v1")
    val second = SubsetUploader
      .upload(snap, expect, ManifestKey, target, texts, tables.runLedger)
      .fold(fail(_), identity)
    assertEquals((second.snapshotFiles.unchanged, second.texts.unchanged), (5L, 6L))
    assertEquals((second.snapshotBytesWritten, second.textBytesWritten), (0L, 0L))
    assertEquals(second.textBytesTotal, first.textBytesTotal)
    val step = tables.runLedger
      .get(ItemKey(first.runId, LedgerEntryKey.Step(1).render))
      .fold(e => fail(e.mkString), identity)
      .get
    assertEquals(step.status, LedgerStatus.SUCCEEDED)
    assertEquals(step.itemCount, Some(11L))
    val detail = ujson.read(step.detailJson)
    assertEquals(detail("textObjects")("unchanged").num, 6.0)
    assertEquals(detail("snapshotBytesTotal").num, fileBytes.toDouble)
    val load = tables.runLedger
      .get(ItemKey(first.runId, LedgerEntryKey.Load(LoadTarget.S3).render))
      .fold(e => fail(e.mkString), identity)
      .get
    assertEquals(ujson.read(load.detailJson)("bytesWritten").num, 0.0)
    // The stored snapshot loads back through the object store.
    assert(VectorSubsetSnapshot.readObjects(target, ManifestKey, expect).isRight)
  }

  tmp.test("uploader: a different object at a text key is a Conflict, never overwritten") { dir =>
    val snap = dir.resolve("snap")
    writeSmallSnapshot(snap)
    val texts = localTexts(dir.resolve("objects"))
    val (target, _) = ObjectStore.inMemory(storage.retry)
    val (tables, _) = KeyValueTables.inMemory(storage.dynamodb, storage.retry)
    val loc = S3Location(BucketRole.RAG, researcherRecords(0).metadata.textKey)
    target.put(loc, "other".getBytes, prov)
    val rep = SubsetUploader
      .upload(snap, expect, ManifestKey, target, texts, tables.runLedger)
      .fold(fail(_), identity)
    assertEquals((rep.texts.conflicts, rep.texts.written), (1L, 5L))
    assertEquals(target.get(loc).toOption.flatten.map(o => new String(o.byteArray)), Some("other"))
    val step = tables.runLedger.get(ItemKey(rep.runId, "step#001")).toOption.flatten.get
    assertEquals((step.status, step.failureCount), (LedgerStatus.FAILED, 1L))
  }

  tmp.test("uploader: a bad manifest key or a damaged snapshot is refused before any write") {
    dir =>
      val snap = dir.resolve("snap")
      writeSmallSnapshot(snap)
      val texts = localTexts(dir.resolve("objects"))
      val (target, backend) = ObjectStore.inMemory(storage.retry)
      val (tables, _) = KeyValueTables.inMemory(storage.dynamodb, storage.retry)
      assert(
        SubsetUploader.upload(snap, expect, "subset.json", target, texts, tables.runLedger).isLeft
      )
      Files.writeString(snap.resolve(names.collaborationPath).resolve("metadata.jsonl"), "{}\n")
      assert(
        SubsetUploader.upload(snap, expect, ManifestKey, target, texts, tables.runLedger).isLeft
      )
      assertEquals(backend.objectCount, 0)
  }
