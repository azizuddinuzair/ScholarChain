package scholarchain.storage

import java.nio.charset.StandardCharsets

import scholarchain.core.model.SourceType
import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.graph.*
import scholarchain.storage.objectstore.*
import scholarchain.storage.vector.*

/** The GraphStore and VectorStore port fakes (step 5a surface; templates and the live adapters
  * follow in step 5b).
  */
class GraphAndVectorFakesSuite extends munit.FunSuite:

  // ---- GraphStore ---------------------------------------------------------------------------------

  private val prov =
    ObjectProvenance(GraphRunId, StorageContractVersions.NeptuneLoad, "spark:load-files")

  private def nodeCsv(label: NeptuneLabel, rows: Vector[(String, String)]): String =
    val header = NeptuneLoadContract.nodeHeader(label)
    val lines = rows.map { (id, run) =>
      Rfc4180.formatRecord(header.map {
        case ":ID"                            => id
        case ":LABEL"                         => label.toString
        case h if h.startsWith("graphRunId:") => run
        case _                                => ""
      })
    }
    (NeptuneLoadContract.nodeHeaderLine(label) +: lines).mkString("", "\n", "\n")

  private def relCsv(t: NeptuneRelType, rows: Vector[(String, String, String)]): String =
    val header = NeptuneLoadContract.relHeader(t)
    val lines = rows.map { (id, a, b) =>
      Rfc4180.formatRecord(header.map {
        case ":ID"       => id
        case ":START_ID" => a
        case ":END_ID"   => b
        case ":TYPE"     => t.toString
        case _           => ""
      })
    }
    (NeptuneLoadContract.relHeaderLine(t) +: lines).mkString("", "\n", "\n")

  private def graph(nodes: String, rels: String) =
    val (objects, _) = ObjectStore.inMemory(storage.retry)
    def put(path: String, text: String) =
      val l = S3Layout.loadFileKey(s"run=$GraphHex/$path").fold(es => fail(es.mkString), identity)
      assert(
        objects.put(l, text.getBytes(StandardCharsets.UTF_8), prov).isInstanceOf[PutResult.Written]
      )
    put("neptune/nodes/Researcher/part-00000.csv", nodes)
    put("neptune/edges/COAUTHORED_WITH/part-00000.csv", rels)
    val g = InMemoryGraphStore(objects, storage.neptune)
    val n = S3Layout.neptuneNodesPrefix(GraphRunId).fold(es => fail(es.mkString), identity)
    val e = S3Layout.neptuneEdgesPrefix(GraphRunId).fold(es => fail(es.mkString), identity)
    (g, n, e)

  private val Edge =
    "sc:coauthor-edge:c82a4a25d2f937dbee6abdf6ce4661d260dc997ee3e910e41351d23775fe50b4"

  test(
    "graph fake: node job then a dependent relationship job; Researcher graph run IDs are visible"
  ) {
    val (g, n, e) = graph(
      nodeCsv(NeptuneLabel.Researcher, Vector(R1 -> GraphRunId, R2 -> GraphRunId)),
      relCsv(NeptuneRelType.COAUTHORED_WITH, Vector((Edge, R1, R2)))
    )
    val nodeJob = g.startBulkLoad(BulkLoadRequest(n, Vector.empty)).fold(fail(_), identity)
    val relJob = g.startBulkLoad(BulkLoadRequest(e, Vector(nodeJob))).fold(fail(_), identity)
    assertEquals(
      g.bulkLoadStatus(nodeJob).map(s => (s.state, s.recordsLoaded)),
      Right((BulkLoadState.COMPLETED, 2L))
    )
    assertEquals(
      g.bulkLoadStatus(relJob).map(s => (s.state, s.recordsLoaded)),
      Right((BulkLoadState.COMPLETED, 1L))
    )
    assertEquals(g.researcherGraphRunIds(10), Right(Set(GraphRunId)))
    assertEquals((g.nodeCount(NeptuneLabel.Researcher), g.relationshipCount), (2, 1))
  }

  test(
    "graph fake: a relationship to a missing node fails the job; dependents of a failed job fail"
  ) {
    val (g, n, e) = graph(
      nodeCsv(NeptuneLabel.Researcher, Vector(R1 -> GraphRunId)),
      relCsv(NeptuneRelType.COAUTHORED_WITH, Vector((Edge, R1, R2)))
    )
    val nodeJob = g.startBulkLoad(BulkLoadRequest(n, Vector.empty)).fold(fail(_), identity)
    val relJob = g.startBulkLoad(BulkLoadRequest(e, Vector(nodeJob))).fold(fail(_), identity)
    val rel = g.bulkLoadStatus(relJob).fold(fail(_), identity)
    assertEquals((rel.state, rel.errorCount), (BulkLoadState.FAILED, 1L))
    assert(rel.errors.head.contains("missing"))
    val after = g.startBulkLoad(BulkLoadRequest(n, Vector(relJob))).fold(fail(_), identity)
    assertEquals(g.bulkLoadStatus(after).map(_.state), Right(BulkLoadState.FAILED))
    assert(g.startBulkLoad(BulkLoadRequest(n, Vector("no-such-job"))).isLeft)
    assert(g.bulkLoadStatus("no-such-job").isLeft)
  }

  // ---- VectorStore --------------------------------------------------------------------------------

  private val Index = storage.s3Vectors.indexes.researcherProfile
  private val Dim = 4

  private def record(
      entity: String,
      window: String,
      data: Vector[Float],
      text: String = "t"
  ): VectorRecord =
    val hash = "sha256:" + Digests.sha256Hex(text)
    val m = VectorMetadata(
      entity,
      window,
      VectorDocumentType.RESEARCHER_PROFILE,
      SourceType.DBLP,
      "embedding-model-v1",
      hash,
      s"s3://example-rag-bucket/texts/$Index/run_id=$GraphHex/${hash.stripPrefix("sha256:")}.json",
      GraphRunId
    )
    VectorRecord(VectorMetadataContract.keyOf(m).fold(e => fail(e.message), identity), data, m)

  private def vectors() =
    InMemoryVectorStore(Map(Index -> Dim), storage.s3Vectors.batchSize, storage.s3Vectors.maxTopK)

  test("vector fake: write, identical rewrite Unchanged, same key with different data a Conflict") {
    val v = vectors()
    val a = record(R1, "all-years", Vector(1f, 0f, 0f, 0f))
    assertEquals(v.putVectors(Index, Vector(a)).written, 1L)
    assertEquals(v.putVectors(Index, Vector(a)).unchanged, 1L)
    val r = v.putVectors(Index, Vector(a.copy(data = Vector(0f, 1f, 0f, 0f))))
    assertEquals((r.conflicts, r.newWrites), (1L, 0L))
    assertEquals(v.getVectors(Index, Vector(a.key)), Right(Vector(a)))
  }

  test(
    "vector fake: rejects duplicate keys in a batch, wrong dimension, a wrong key, unknown index, oversize batch"
  ) {
    val v = vectors()
    val a = record(R1, "all-years", Vector(1f, 0f, 0f, 0f))
    val dup = v.putVectors(Index, Vector(a, a))
    assertEquals((dup.rejected, dup.written), (2L, 0L))
    assertEquals(v.putVectors(Index, Vector(a.copy(data = Vector(1f, 0f)))).rejected, 1L)
    assertEquals(v.putVectors(Index, Vector(a.copy(key = "sc:vector:" + "0" * 64))).rejected, 1L)
    assertEquals(
      v.putVectors(Index, Vector(a.copy(data = Vector(Float.NaN, 0f, 0f, 0f)))).rejected,
      1L
    )
    assertEquals(v.putVectors("unknown-index", Vector(a)).rejected, 1L)
    val many = (0 to storage.s3Vectors.batchSize)
      .map(i => record(R1, s"w$i", Vector(1f, 0f, 0f, 0f)))
      .toVector
    assertEquals(v.putVectors(Index, many).rejected, many.size.toLong)
    assertEquals(v.size(Index), 0)
  }

  test(
    "vector fake: query orders by cosine distance then key, filters on filterable keys, bounds top-K"
  ) {
    val v = vectors()
    val near = record(R1, "all-years", Vector(1f, 0.1f, 0f, 0f), "near")
    val far = record(R2, "all-years", Vector(0f, 1f, 0f, 0f), "far")
    val other = record(R1, "y2015-2026", Vector(1f, 0f, 0f, 0f), "other")
    v.putVectors(Index, Vector(near, far, other))
    val q = Vector(1f, 0f, 0f, 0f)
    assertEquals(
      v.queryVectors(Index, q, 3, Map("windowId" -> "all-years")).map(_.map(_.key)),
      Right(Vector(near.key, far.key))
    )
    assertEquals(v.queryVectors(Index, q, 1, Map.empty).map(_.map(_.key)), Right(Vector(other.key)))
    assert(v.queryVectors(Index, q, 0, Map.empty).isLeft)
    assert(v.queryVectors(Index, q, storage.s3Vectors.maxTopK + 1, Map.empty).isLeft)
    assert(v.queryVectors(Index, q, 3, Map("textS3Uri" -> "x")).isLeft)
    assert(v.queryVectors(Index, Vector(1f), 3, Map.empty).isLeft)
  }
