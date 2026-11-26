package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.Instant

import scholarchain.core.model.LoadTarget
import scholarchain.core.storage.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.Fixtures.*
import scholarchain.storage.keyvalue.*
import scholarchain.storage.load.*

/** EntityLinkCache JSONL loading and manifest registration over the fake (no AWS). */
class DynamoDbLoaderSuite extends munit.FunSuite:

  private val tempRoot = FunFixture[Path](
    _ => Files.createTempDirectory("storage-load-test"),
    dir =>
      // Test scratch files only (created by this suite under the JVM temp directory).
      Files
        .walk(dir)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(p => Files.deleteIfExists(p))
  )

  private val ElcPath = s"run=$GraphHex/${LoadFilesLayout.EntityLinkCacheFile}"
  private val CsvPath =
    s"run=$GraphHex/${LoadFilesLayout.nodeDir(NeptuneLabel.Researcher)}/part-00000.csv"

  private def write(root: Path, rel: String, text: String): (String, Long) =
    val p = root.resolve(rel)
    Files.createDirectories(p.getParent)
    Files.write(p, text.getBytes(StandardCharsets.UTF_8))
    Digests.fileSha256Hex(p)

  /** Writes an export with `lines` as the JSONL content; `rowCount` defaults to the line count. */
  private def writeExport(root: Path, lines: Vector[String], rowCount: Option[Long] = None): Unit =
    val (elcSha, elcBytes) = write(root, ElcPath, lines.map(_ + "\n").mkString)
    val (csvSha, csvBytes) =
      write(root, CsvPath, NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Researcher) + "\n")
    val manifest = LoadFilesManifest(
      SchemaVersions.LoadFilesManifest,
      GraphRunId,
      StorageContractVersions.all,
      Vector(
        LoadFileEntry(CsvPath, LoadTarget.NEPTUNE, "Researcher", 0, csvBytes, csvSha),
        LoadFileEntry(
          ElcPath,
          LoadTarget.DYNAMODB,
          "EntityLinkCache",
          rowCount.getOrElse(lines.size.toLong),
          elcBytes,
          elcSha
        )
      )
    )
    val json = Wire.encode(manifest).fold(es => fail(es.map(_.message).mkString("; ")), identity)
    write(root, s"run=$GraphHex/${LoadFilesLayout.ManifestFile}", json)

  private def lineOf(i: Int): String = DynamoContract.itemLine(linkItem(i).toItem)

  private def fresh() =
    val (retrier, _) = recordingRetrier()
    val backend = InMemoryDynamoBackend()
    (KeyValueTables(backend, storage.dynamodb.batchSize, retrier), backend)

  private var clock = Instant.parse(At)
  private val now = () => { clock = clock.plusSeconds(60); clock }

  tempRoot.test("first load writes every item, registers the manifest, and records load#dynamodb") {
    root =>
      writeExport(root, (1 to 40).map(lineOf).toVector)
      val (t, backend) = fresh()
      val r = DynamoDbLoader.load(root, GraphRunId, t, TestBucket, now).fold(fail(_), identity)
      assertEquals(r.failureCount, 0L)
      assertEquals(
        r.files.map(f => (f.path, f.lines, f.write.written, f.rowCountMatches)),
        Vector((ElcPath, 40L, 40L, true))
      )
      assertEquals(r.registration.manifestRow, WriteOutcome.Written)
      assertEquals(r.registration.artifacts.written, 3L)
      assertEquals(r.ledgerRow, WriteOutcome.Written)
      assertEquals(backend.itemCount(DynamoTable.ENTITY_LINK_CACHE), 40)
      val elcArtifact =
        t.artifactRegistry.get(ItemKey("LOAD_FILE", ElcPath)).fold(e => fail(e.mkString), _.get)
      assertEquals(
        elcArtifact.s3Uri,
        s"s3://$TestBucket/load-files/run_id=$GraphHex/dynamodb/EntityLinkCache.jsonl"
      )
      assertEquals(elcArtifact.schemaVersion, "dynamodb-items-v1")
      assertEquals(elcArtifact.rowCount, Some(40L))
      val csvArtifact =
        t.artifactRegistry.get(ItemKey("LOAD_FILE", CsvPath)).fold(e => fail(e.mkString), _.get)
      assertEquals(csvArtifact.schemaVersion, StorageContractVersions.NeptuneLoad)
      assertEquals(csvArtifact.schemaVersion, "neptune-load-v2")
      val manifestArtifact = t.artifactRegistry
        .get(ItemKey("LOAD_FILES_MANIFEST", s"run=$GraphHex/load-files-manifest.json"))
        .fold(e => fail(e.mkString), _.get)
      assertEquals(manifestArtifact.schemaVersion, "load-files-manifest-v1")
      assertEquals(
        manifestArtifact.sha256,
        Digests.fileSha256Hex(root.resolve(s"run=$GraphHex/load-files-manifest.json"))._1
      )
      val ledger =
        t.runLedger.get(ItemKey(GraphRunId, "load#dynamodb")).fold(e => fail(e.mkString), _.get)
      assertEquals(
        (ledger.status, ledger.itemCount, ledger.failureCount),
        (LedgerStatus.SUCCEEDED, Some(43L), 0L)
      )
      val manifestRow =
        t.runLedger.get(ItemKey(GraphRunId, "manifest")).fold(e => fail(e.mkString), _.get)
      assert(manifestRow.detailJson.contains(manifestArtifact.sha256))
      assert(!ledger.detailJson.contains(root.toString), "ledger rows hold relative paths only")
  }

  tempRoot.test(
    "idempotent reload: a second load writes 0 new items and leaves the tables unchanged"
  ) { root =>
    writeExport(root, (1 to 40).map(lineOf).toVector)
    val (t, backend) = fresh()
    DynamoDbLoader.load(root, GraphRunId, t, TestBucket, now).fold(fail(_), identity)
    val elcBefore = backend.items(DynamoTable.ENTITY_LINK_CACHE)
    val artifactsBefore = backend.items(DynamoTable.ARTIFACT_REGISTRY)
    val manifestBefore = t.runLedger.get(ItemKey(GraphRunId, "manifest"))
    val r = DynamoDbLoader.load(root, GraphRunId, t, TestBucket, now).fold(fail(_), identity)
    assertEquals(r.files.head.write.newWrites, 0L)
    assertEquals(r.files.head.write.unchanged, 40L)
    assertEquals(r.registration.manifestRow, WriteOutcome.Unchanged)
    assertEquals((r.registration.artifacts.newWrites, r.registration.artifacts.unchanged), (0L, 3L))
    assertEquals(backend.items(DynamoTable.ENTITY_LINK_CACHE), elcBefore)
    assertEquals(backend.items(DynamoTable.ARTIFACT_REGISTRY), artifactsBefore)
    assertEquals(t.runLedger.get(ItemKey(GraphRunId, "manifest")), manifestBefore)
    val ledger =
      t.runLedger.get(ItemKey(GraphRunId, "load#dynamodb")).fold(e => fail(e.mkString), _.get)
    assertEquals((ledger.status, ledger.itemCount), (LedgerStatus.SUCCEEDED, Some(0L)))
  }

  tempRoot.test("a file that differs from its manifest entry is not loaded at all") { root =>
    writeExport(root, (1 to 5).map(lineOf).toVector)
    Files.write(root.resolve(ElcPath), (lineOf(9) + "\n").getBytes(StandardCharsets.UTF_8))
    val (t, backend) = fresh()
    val r = DynamoDbLoader.load(root, GraphRunId, t, TestBucket, now)
    assert(r.left.exists(_.contains("differs from its manifest entry")), r.toString)
    assertEquals(backend.itemCount(DynamoTable.ENTITY_LINK_CACHE), 0)
  }

  tempRoot.test(
    "malformed lines are rejected with line numbers and reasons; the ledger records FAILED"
  ) { root =>
    val lines = Vector(
      lineOf(1),
      """{"Item":{"mentionId":{"S":"bad"}}}""",
      "not json",
      DynamoContract.itemLine(linkItem(4, run = OtherRunId).toItem),
      lineOf(5)
    )
    writeExport(root, lines)
    val (t, backend) = fresh()
    val r = DynamoDbLoader.load(root, GraphRunId, t, TestBucket, now).fold(fail(_), identity)
    val w = r.files.head.write
    assertEquals((w.written, w.rejected), (2L, 3L))
    assertEquals(w.problems.map(_.ref), Vector("line 2", "line 3", "line 4"))
    assert(w.problems(2).reasons.head.contains("graphRunId"))
    assert(w.problems(0).reasons.nonEmpty)
    assertEquals(backend.itemCount(DynamoTable.ENTITY_LINK_CACHE), 2)
    val ledger =
      t.runLedger.get(ItemKey(GraphRunId, "load#dynamodb")).fold(e => fail(e.mkString), _.get)
    assertEquals((ledger.status, ledger.failureCount), (LedgerStatus.FAILED, 3L))
    assert(ledger.detailJson.contains("line 2"))
  }

  tempRoot.test("a line count that differs from the manifest row count is a recorded failure") {
    root =>
      writeExport(root, (1 to 3).map(lineOf).toVector, rowCount = Some(4))
      val (t, _) = fresh()
      val r = DynamoDbLoader.load(root, GraphRunId, t, TestBucket, now).fold(fail(_), identity)
      assertEquals(r.files.head.rowCountMatches, false)
      assertEquals(r.failureCount, 1L)
      val ledger =
        t.runLedger.get(ItemKey(GraphRunId, "load#dynamodb")).fold(e => fail(e.mkString), _.get)
      assertEquals(ledger.status, LedgerStatus.FAILED)
  }

  tempRoot.test("the loader refuses a run that is not the manifest's graph run") { root =>
    writeExport(root, Vector(lineOf(1)))
    val (t, _) = fresh()
    assert(DynamoDbLoader.load(root, OtherRunId, t, TestBucket, now).isLeft)
  }

  tempRoot.test("unprocessed items during a load are retried and counted in the ledger") { root =>
    writeExport(root, (1 to 30).map(lineOf).toVector)
    val (t, backend) = fresh()
    // Artifact rows are conditional creates (no batch write), so the first batch write is the
    // first EntityLinkCache batch.
    backend.leaveUnprocessed(4)
    val r = DynamoDbLoader.load(root, GraphRunId, t, TestBucket, now).fold(fail(_), identity)
    assertEquals((r.files.head.write.written, r.files.head.write.retries), (30L, 1L))
    val ledger =
      t.runLedger.get(ItemKey(GraphRunId, "load#dynamodb")).fold(e => fail(e.mkString), _.get)
    assertEquals((ledger.retryCount, ledger.status), (1L, LedgerStatus.SUCCEEDED))
  }
