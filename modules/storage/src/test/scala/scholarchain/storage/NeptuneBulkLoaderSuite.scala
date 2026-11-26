package scholarchain.storage

import java.nio.charset.StandardCharsets

import scholarchain.core.model.LoadTarget
import scholarchain.core.storage.*
import scholarchain.core.wire.SchemaVersions
import scholarchain.storage.Fixtures.*
import scholarchain.storage.graph.*
import scholarchain.storage.load.*
import scholarchain.storage.objectstore.*

/** Neptune bulk load: node job then a dependent relationship job, the guard against a second graph
  * run, bounded polling, and the uploader that puts the manifest's files at the load prefixes.
  */
class NeptuneBulkLoaderSuite extends munit.FunSuite:

  private def manifestOf(run: String): ManifestFile =
    val hex = run.stripPrefix("sc:run:")
    val entries = PhaseSixGraph.files(run).map { (path, text) =>
      val bytes = text.getBytes(StandardCharsets.UTF_8)
      val element = path.split("/")(2)
      LoadFileEntry(
        s"run=$hex/$path",
        LoadTarget.NEPTUNE,
        element,
        text.count(_ == '\n').toLong - 1,
        bytes.length.toLong,
        Digests.sha256Hex(bytes)
      )
    }
    ManifestFile(
      LoadFilesManifest(
        SchemaVersions.LoadFilesManifest,
        run,
        StorageContractVersions.all,
        entries
      ),
      Sha,
      100
    )

  /** A simulated clock: sleeping advances it. */
  private final class SimClock:
    var now = 0L
    val sleeps = scala.collection.mutable.ArrayBuffer.empty[Long]
    def clock(): Long = now
    def sleep(ms: Long): Unit =
      sleeps += ms
      now += ms

  private def fakeWithFiles(runs: String*): InMemoryGraphStore =
    val (objects, _) = ObjectStore.inMemory(storage.retry)
    runs.foreach(r => PhaseSixGraph.upload(objects, r))
    InMemoryGraphStore(objects, storage.neptune)

  test("loads the node files, then the relationship files in a job that depends on the node job") {
    val g = fakeWithFiles(GraphRunId)
    val clock = SimClock()
    val loader = NeptuneBulkLoader(g, storage.neptune, () => clock.clock(), clock.sleep)
    val report = loader.load(manifestOf(GraphRunId)).fold(fail(_), identity)
    assert(report.succeeded, report.toJson.toString)
    val (expectedNodes, expectedRels) = loader.expected(manifestOf(GraphRunId).manifest)
    assertEquals(
      (report.nodes.expectedRows, report.nodes.recordsLoaded),
      (expectedNodes, expectedNodes)
    )
    assertEquals(
      (report.relationships.expectedRows, report.relationships.recordsLoaded),
      (expectedRels, expectedRels)
    )
    assert(report.nodes.countsMatch && report.relationships.countsMatch)
    assertEquals(report.nodes.source, s"load-files/run_id=$GraphHex/neptune/nodes/")
    assertEquals(report.relationships.source, s"load-files/run_id=$GraphHex/neptune/edges/")
    assertEquals(report.existingGraphRunIds, Set.empty[String])
    assertEquals(g.nodeCount(NeptuneLabel.Researcher), 21)
  }

  test("reloading the same graph run passes the guard and leaves the same graph (stable IDs)") {
    val g = fakeWithFiles(GraphRunId)
    val clock = SimClock()
    val loader = NeptuneBulkLoader(g, storage.neptune, () => clock.clock(), clock.sleep)
    assert(loader.load(manifestOf(GraphRunId)).exists(_.succeeded))
    val (nodes, rels) = (g.nodeCount, g.relationshipCount)
    val second = loader.load(manifestOf(GraphRunId)).fold(fail(_), identity)
    assert(second.succeeded)
    assertEquals(second.existingGraphRunIds, Set(GraphRunId))
    assertEquals((g.nodeCount, g.relationshipCount), (nodes, rels))
  }

  test("refuses, starting no job, when the graph holds Researcher nodes of another graph run") {
    val g = fakeWithFiles(GraphRunId, OtherRunId)
    val clock = SimClock()
    val loader = NeptuneBulkLoader(g, storage.neptune, () => clock.clock(), clock.sleep)
    assert(loader.load(manifestOf(OtherRunId)).exists(_.succeeded))
    val refused = loader.load(manifestOf(GraphRunId))
    assert(
      refused.left.exists(m => m.contains("refused") && m.contains(OtherRunId)),
      refused.toString
    )
    // Only the two jobs of the first load exist.
    assert(g.bulkLoadStatus("fake-load-000003").isLeft)
  }

  test("a failed node job fails the dependent relationship job; errors are reported, not hidden") {
    val (objects, _) = ObjectStore.inMemory(storage.retry)
    // Relationship files only: the relationship job finds no start and end nodes.
    PhaseSixGraph.files(GraphRunId).filter(_._1.contains("/edges/")).foreach { (path, text) =>
      objects.put(
        S3Layout.loadFileKey(s"run=$GraphHex/$path").toOption.get,
        text.getBytes(StandardCharsets.UTF_8),
        ObjectProvenance(GraphRunId, StorageContractVersions.NeptuneLoad, "spark:load-files")
      )
    }
    objects.put(
      S3Layout.loadFileKey(s"run=$GraphHex/neptune/nodes/Work/part-00000.csv").toOption.get,
      "not,a,neptune,header\n".getBytes(StandardCharsets.UTF_8),
      ObjectProvenance(GraphRunId, StorageContractVersions.NeptuneLoad, "spark:load-files")
    )
    val g = InMemoryGraphStore(objects, storage.neptune)
    val clock = SimClock()
    val report = NeptuneBulkLoader(g, storage.neptune, () => clock.clock(), clock.sleep)
      .load(manifestOf(GraphRunId))
      .fold(fail(_), identity)
    assert(!report.succeeded)
    assertEquals(report.nodes.state, "FAILED")
    assert(report.nodes.errors.exists(_.contains("unknown header")), report.nodes.errors.toString)
    assertEquals(report.relationships.state, "FAILED")
    assert(report.relationships.errors.exists(_.contains("dependency failed")))
  }

  test(
    "a job that does not finish within loadTimeoutMs is reported TIMED_OUT after bounded polls"
  ) {
    val client = FixtureNeptuneClient(PhaseSixGraph.loadedFake())
    client.statusPayload =
      ujson.Obj("overallStatus" -> ujson.Obj("status" -> "LOAD_IN_PROGRESS", "totalRecords" -> 5))
    val g = NeptuneGraphStore(
      client,
      GraphTemplates(storage.neptune),
      recordingRetrier()._1,
      Some(NeptuneGraphStore.LoadTarget("example-graph-bucket", "example-role", "example-region"))
    )
    // The live stub answers the guard query from the fixture, which holds GraphRunId.
    val clock = SimClock()
    val report = NeptuneBulkLoader(g, storage.neptune, () => clock.clock(), clock.sleep)
      .load(manifestOf(GraphRunId))
      .fold(fail(_), identity)
    val n = storage.neptune
    assertEquals(report.nodes.state, "TIMED_OUT")
    assertEquals(report.relationships.state, "TIMED_OUT")
    assert(report.nodes.polls <= (n.loadTimeoutMs / n.loadPollIntervalMs + 1).toInt)
    assert(report.nodes.elapsedMs >= n.loadTimeoutMs)
    assert(clock.sleeps.forall(_ == n.loadPollIntervalMs))
    assertEquals(
      client.loaderJobs.map(_.dependencies),
      scala.collection.mutable.ArrayBuffer(Vector.empty, Vector("load-1"))
    )
    assert(
      client.loaderJobs.forall(
        _.sourceUri.startsWith(s"s3://example-graph-bucket/load-files/run_id=$GraphHex/neptune/")
      )
    )
  }

  test("the uploader puts exactly the manifest's files, checked by SHA-256, and is idempotent") {
    val dir = java.nio.file.Files.createTempDirectory("sc-upload")
    try
      val m = manifestOf(GraphRunId).manifest
      PhaseSixGraph.files(GraphRunId).foreach { (path, text) =>
        val p = dir.resolve(s"run=$GraphHex").resolve(path)
        java.nio.file.Files.createDirectories(p.getParent)
        java.nio.file.Files.writeString(p, text)
      }
      val (objects, _) = ObjectStore.inMemory(storage.retry)
      val first = LoadFileUploader.upload(dir, m, objects)
      assertEquals((first.written, first.failureCount), (m.files.size.toLong, 0L))
      val again = LoadFileUploader.upload(dir, m, objects)
      assertEquals((again.unchanged, again.newWrites), (m.files.size.toLong, 0L))
      val stored = objects
        .get(S3Layout.loadFileKey(m.files.head.path).toOption.get)
        .fold(fail(_), identity)
        .get
      assertEquals(stored.provenance.runId, GraphRunId)
      // A file that differs from its manifest entry is rejected and not uploaded.
      val tampered = m.copy(files = m.files.map(f => f.copy(sha256 = Sha)))
      val (empty, _) = ObjectStore.inMemory(storage.retry)
      val r = LoadFileUploader.upload(dir, tampered, empty)
      assertEquals((r.rejected, r.newWrites), (m.files.size.toLong, 0L))
    finally
      java.nio.file.Files
        .walk(dir)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(java.nio.file.Files.delete(_))
  }
