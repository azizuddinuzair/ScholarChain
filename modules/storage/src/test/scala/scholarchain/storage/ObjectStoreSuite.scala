package scholarchain.storage

import java.nio.charset.StandardCharsets

import scholarchain.core.model.LoadTarget
import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.objectstore.*

/** The object store over the in-memory S3 fake (no AWS). */
class ObjectStoreSuite extends munit.FunSuite:

  private val prov = ObjectProvenance(GraphRunId, "load-files-manifest-v1", "spark:load-files")

  private def store() =
    val backend = InMemoryObjectBackend()
    val (retrier, sleeps) = recordingRetrier()
    (HashCheckedObjectStore(backend, retrier), backend, sleeps)

  private def loc(path: String): S3Location =
    S3Layout
      .loadFileKey(s"run=$GraphHex/$path")
      .fold(es => fail(es.map(_.message).mkString), identity)

  private def bytes(s: String) = s.getBytes(StandardCharsets.UTF_8)

  test("put records SHA-256 and provenance; an identical put is skipped (Unchanged)") {
    val (s, backend, _) = store()
    val l = loc("load-files-manifest.json")
    val sha = Digests.sha256Hex(bytes("{}"))
    assertEquals(s.put(l, bytes("{}"), prov), PutResult.Written(sha))
    assertEquals(s.put(l, bytes("{}"), prov), PutResult.Unchanged(sha))
    assertEquals(backend.putIfAbsentCalls, 1)
    val got = s.get(l).fold(fail(_), _.get)
    assertEquals(got.byteArray.toVector, bytes("{}").toVector)
    assertEquals((got.sha256, got.provenance), (sha, prov))
    assertEquals(s.head(l), Right(Some(ObjectSummary(2, Some(sha), Some(prov)))))
    assertEquals(l.key, s"load-files/run_id=$GraphHex/load-files-manifest.json")
  }

  test("a different object at an existing key is a Conflict and is never overwritten") {
    val (s, _, _) = store()
    val l = loc("dynamodb/EntityLinkCache.jsonl")
    s.put(l, bytes("a"), prov)
    assertEquals(
      s.put(l, bytes("b"), prov),
      PutResult.Conflict(Some(Digests.sha256Hex(bytes("a"))))
    )
    assertEquals(s.get(l).map(_.map(_.byteArray.toVector)), Right(Some(bytes("a").toVector)))
  }

  test("a create-only put that loses a race compares with the stored object") {
    val inner = InMemoryObjectBackend()
    val l = loc("x.csv")
    // Hides the object from the first head, as if another writer created it in between.
    val racing = new ObjectBackend:
      private var hidden = true
      def head(x: S3Location) =
        if hidden then
          hidden = false
          None
        else inner.head(x)
      def putIfAbsent(x: S3Location, b: Array[Byte], m: Map[String, String], c: String) =
        inner.putIfAbsent(x, b, m, c)
      def get(x: S3Location) = inner.get(x)
      def list(p: S3Location, n: Int) = inner.list(p, n)
    val (retrier, _) = recordingRetrier()
    HashCheckedObjectStore(inner, retrier).put(l, bytes("same"), prov)
    val s = HashCheckedObjectStore(racing, retrier)
    assertEquals(
      s.put(l, bytes("same"), prov),
      PutResult.Unchanged(Digests.sha256Hex(bytes("same")))
    )
    assertEquals(s.put(l, bytes("other"), prov).isInstanceOf[PutResult.Conflict], true)
  }

  test("get verifies the bytes: a tampered object or one without metadata is an error") {
    val (s, backend, _) = store()
    val l = loc("a.csv")
    backend.plant(l, bytes("tampered"), ObjectMetadata.of(Digests.sha256Hex(bytes("orig")), prov))
    assert(s.get(l).left.exists(_.contains("differs")), s.get(l).toString)
    val l2 = loc("b.csv")
    backend.plant(l2, bytes("x"), Map.empty)
    assert(s.get(l2).isLeft)
    assertEquals(s.get(loc("absent.csv")), Right(None))
  }

  test("invalid keys and missing provenance are rejected before any call") {
    val (s, backend, _) = store()
    val bad = Vector(
      S3Location(BucketRole.GRAPH, "../escape"),
      S3Location(BucketRole.GRAPH, "has space/x"),
      S3Location(BucketRole.GRAPH, "prefix/")
    )
    bad.foreach(l => assert(s.put(l, bytes("x"), prov).isInstanceOf[PutResult.Rejected], l.key))
    val l = loc("c.csv")
    Vector(
      prov.copy(runId = "run-1"),
      prov.copy(schemaVersion = "Bad Version"),
      prov.copy(source = "has space"),
      null
    ).foreach(p =>
      assert(s.put(l, bytes("x"), p).isInstanceOf[PutResult.Rejected], String.valueOf(p))
    )
    assertEquals(backend.objectCount, 0)
  }

  test("transient failures are retried with backoff; exhausted retries fail the put") {
    val (s, backend, sleeps) = store()
    backend.failNext(3)
    assert(s.put(loc("d.csv"), bytes("x"), prov).isInstanceOf[PutResult.Written])
    assertEquals((sleeps.size, s.retries), (3, 3L))
    backend.failNext(50)
    assert(s.put(loc("e.csv"), bytes("x"), prov).isInstanceOf[PutResult.Failed])
  }

  test("list: key order, bounded by maxKeys, prefix must end in '/'") {
    val (s, _, _) = store()
    Vector(
      "neptune/nodes/Work/p2.csv",
      "neptune/nodes/Work/p1.csv",
      "neptune/edges/AUTHORED/p1.csv"
    )
      .foreach(p => s.put(loc(p), bytes(p), prov))
    val nodes = S3Layout.neptuneNodesPrefix(GraphRunId).fold(es => fail(es.mkString), identity)
    assertEquals(
      s.list(nodes, 10).map(_.map(_.location.key.split("/").last)),
      Right(Vector("p1.csv", "p2.csv"))
    )
    assertEquals(s.list(nodes, 1).map(_.size), Right(1))
    assert(s.list(nodes, 0).isLeft)
    assert(s.list(nodes, ObjectStore.MaxListKeys + 1).isLeft)
    assert(s.list(S3Location(BucketRole.GRAPH, "load-files"), 10).isLeft)
  }

  test("LoadTarget keys stay under the run's load-files prefix") {
    assertEquals(
      S3Layout.loadManifestKey(GraphRunId, LoadTarget.DYNAMODB).map(_.key),
      Right(s"manifests/run_id=$GraphHex/load-manifests/dynamodb.json")
    )
  }
