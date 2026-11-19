package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.{ByteBuffer, ByteOrder}

import scholarchain.core.model.SourceType
import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.objectstore.*
import scholarchain.storage.vector.*

/** The local file-backed stores keep the port semantics of the fakes and the live adapters: a
  * changed object or vector under an existing key is a Conflict, an identical re-put is Unchanged,
  * reads verify SHA-256, state survives reopening, and an interrupted append is recovered without
  * touching committed data.
  */
class LocalStoresSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](
    _ => Files.createTempDirectory("sc-local-stores"),
    d => Files.walk(d).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))
  )

  private val Index = storage.s3Vectors.indexes.researcherProfile
  private val Dim = 4
  private val prov = ObjectProvenance(GraphRunId, "semantic-templates-v1", "fact-files/x.jsonl")
  private def textLoc(name: String) =
    S3Location(BucketRole.RAG, s"texts/$Index/run_id=$GraphHex/$name.json")
  private def bytes(s: String) = s.getBytes(StandardCharsets.UTF_8)

  private def objectStore(root: Path) = LocalObjectBackend.store(root, storage.retry)

  // ---- objects -----------------------------------------------------------------------------------

  tmp.test("object: written once, identical re-put Unchanged, different bytes Conflict") { dir =>
    val (s, _) = objectStore(dir)
    val loc = textLoc("a")
    assert(clue(s.put(loc, bytes("one"), prov)).isInstanceOf[PutResult.Written])
    assertEquals(s.put(loc, bytes("one"), prov), PutResult.Unchanged(Digests.sha256Hex("one")))
    assertEquals(s.put(loc, bytes("two"), prov), PutResult.Conflict(Some(Digests.sha256Hex("one"))))
    val got = s.get(loc).toOption.flatten.get
    assertEquals(new String(got.byteArray, StandardCharsets.UTF_8), "one")
    assertEquals(got.provenance, prov)
  }

  tmp.test("object: mirrors the bucket key on disk with its SHA-256 and provenance beside it") {
    dir =>
      val (s, _) = objectStore(dir)
      val loc = textLoc("b")
      s.put(loc, bytes("text"), prov)
      val file = dir.resolve("rag").resolve(loc.key)
      assertEquals(Files.readString(file), "text")
      val meta = ujson.read(Files.readString(file.resolveSibling("b.json.scmeta")))
      assertEquals(meta("metadata")(ObjectMetadata.Sha256).str, Digests.sha256Hex("text"))
      assertEquals(meta("metadata")(ObjectMetadata.RunId).str, GraphRunId)
      assertEquals(meta("metadata")(ObjectMetadata.Source).str, prov.source)
  }

  tmp.test("object: state survives reopening; get detects bytes changed behind the store") { dir =>
    val loc = textLoc("c")
    objectStore(dir)._1.put(loc, bytes("kept"), prov)
    val (again, _) = objectStore(dir)
    assertEquals(
      again.put(loc, bytes("kept"), prov),
      PutResult.Unchanged(Digests.sha256Hex("kept"))
    )
    Files.writeString(dir.resolve("rag").resolve(loc.key), "tampered")
    assert(again.get(loc).left.exists(_.contains("differs")), again.get(loc))
  }

  tmp.test("object: list is in key order, bounded, and never shows sidecars or temporary files") {
    dir =>
      val (s, _) = objectStore(dir)
      Vector("c", "a", "b").foreach(n => s.put(textLoc(n), bytes(n), prov))
      Files.writeString(dir.resolve("rag").resolve(s"texts/$Index/run_id=$GraphHex/.sctmp-x"), "x")
      val prefix = S3Location(BucketRole.RAG, s"texts/$Index/")
      val keys = s.list(prefix, 10).map(_.map(_.location.key.split('/').last))
      assertEquals(keys, Right(Vector("a.json", "b.json", "c.json")))
      assertEquals(s.list(prefix, 2).map(_.size), Right(2))
  }

  tmp.test(
    "object: an orphan sidecar (interrupted put) is replaced; keys naming sidecars are refused"
  ) { dir =>
    val (s, backend) = objectStore(dir)
    val loc = textLoc("d")
    val file = dir.resolve("rag").resolve(loc.key)
    Files.createDirectories(file.getParent)
    Files.writeString(file.resolveSibling("d.json.scmeta"), """{"metadata":{}}""")
    assert(s.put(loc, bytes("fresh"), prov).isInstanceOf[PutResult.Written])
    assertEquals(s.get(loc).map(_.map(_.sha256)), Right(Some(Digests.sha256Hex("fresh"))))
    val bad = S3Location(BucketRole.RAG, s"texts/$Index/x.json.scmeta")
    assert(s.put(bad, bytes("x"), prov).isInstanceOf[PutResult.Failed])
    intercept[IllegalArgumentException](
      backend.putIfAbsent(textLoc("e"), bytes("x"), Map.empty, Digests.hexToBase64("0" * 64))
    )
  }

  // ---- vectors -----------------------------------------------------------------------------------

  private def vectorStore(root: Path, dim: Int = Dim) =
    val backend = LocalVectorBackend(root, storage.s3Vectors.indexes.all.map(_ -> dim).toMap)
    val (retrier, _) = recordingRetrier()
    (
      CheckedVectorStore(
        backend,
        retrier,
        storage.s3Vectors.indexes.all.toSet,
        storage.s3Vectors.batchSize,
        storage.s3Vectors.maxTopK
      ),
      backend
    )

  private def record(
      entity: String,
      data: Vector[Float],
      text: String,
      window: String = "all-years"
  ) =
    val hash = "sha256:" + Digests.sha256Hex(text)
    val m = VectorMetadata(
      entity,
      window,
      VectorDocumentType.RESEARCHER_PROFILE,
      SourceType.DBLP,
      "fake:voyage-4/4/float",
      hash,
      s"s3://example-rag-bucket/texts/$Index/run_id=$GraphHex/${hash.stripPrefix("sha256:")}.json",
      GraphRunId
    )
    VectorRecord(VectorMetadataContract.keyOf(m).fold(e => fail(e.message), identity), data, m)

  private def researcher(i: Int) = "sc:researcher:sc-id-v1:" + Digests.sha256Hex(s"r$i")

  tmp.test(
    "vector: identical re-put Unchanged, a changed vector under an existing key a Conflict"
  ) { dir =>
    val (v, backend) = vectorStore(dir)
    val a = record(R1, Vector(1f, 0f, 0f, 0f), "a")
    assertEquals(v.putVectors(Index, Vector(a)).written, 1L)
    val again = v.putVectors(Index, Vector(a))
    assertEquals((again.unchanged, again.newWrites), (1L, 0L))
    val changed = v.putVectors(Index, Vector(a.copy(data = Vector(0f, 1f, 0f, 0f))))
    assertEquals((changed.conflicts, changed.newWrites), (1L, 0L))
    val meta = v.putVectors(Index, Vector(a.copy(metadata = a.metadata.copy(runId = OtherRunId))))
    assertEquals(meta.conflicts, 1L)
    assertEquals(backend.size(Index), 1)
    assertEquals(v.getVectors(Index, Vector(a.key)).map(_.map(_.data)), Right(Vector(a.data)))
    // The backend itself never overwrites, even when called past the port.
    intercept[IllegalStateException](
      backend.put(
        Index,
        Vector(RawVector(a.key, Vector(0f, 0f, 1f, 0f), VectorMetadataCodec.toMap(a.metadata)))
      )
    )
  }

  tmp.test(
    "vector: little-endian float32 data, metadata JSONL and key index, readable after reopening"
  ) { dir =>
    val (v, _) = vectorStore(dir)
    val a = record(R1, Vector(1.5f, -2f, 0.25f, 3f), "a")
    val b = record(R2, Vector(0f, 1f, 0f, 0f), "b")
    v.putVectors(Index, Vector(a, b))
    val raw = Files.readAllBytes(dir.resolve(Index).resolve("vectors.f32"))
    assertEquals(raw.length, 2 * Dim * 4)
    val fb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
    assertEquals((0 until 4).map(i => fb.getFloat(i * 4)).toVector, a.data)
    val metaLines = Files.readAllLines(dir.resolve(Index).resolve("metadata.jsonl"))
    assertEquals(metaLines.size, 2)
    assertEquals(ujson.read(metaLines.get(1))("key").str, b.key)
    val keyLines = Files.readAllLines(dir.resolve(Index).resolve("keys.tsv"))
    assertEquals(keyLines.get(0).split('\t').head, a.key)
    val (reopened, rb) = vectorStore(dir)
    assertEquals(rb.size(Index), 2)
    assertEquals(
      reopened.getVectors(Index, Vector(b.key, a.key)).map(_.map(r => (r.key, r.data, r.metadata))),
      Right(Vector((b.key, b.data, b.metadata), (a.key, a.data, a.metadata)))
    )
    assertEquals(reopened.getMetadata(Index, Vector(a.key)).map(_.keySet), Right(Set(a.key)))
    assertEquals(reopened.putVectors(Index, Vector(a)).unchanged, 1L)
  }

  tmp.test("vector: exact cosine top-K equals the in-memory fake, with filters and ties by key") {
    dir =>
      val (local, _) = vectorStore(dir)
      val fake = InMemoryVectorStore(
        Map(Index -> Dim),
        storage.s3Vectors.batchSize,
        storage.s3Vectors.maxTopK
      )
      val rnd = new scala.util.Random(7)
      val rs = (0 until 60).toVector.map { i =>
        val d = if i % 10 == 0 then Vector(1f, 0f, 0f, 0f) // ties
        else Vector.fill(Dim)(rnd.nextFloat() * 2f - 1f)
        record(researcher(i), d, s"t$i", if i % 2 == 0 then "all-years" else "y2015-2026")
      }
      assertEquals(local.putAll(Index, rs).written, 60L)
      assertEquals(fake.putAll(Index, rs).written, 60L)
      val queries = Vector(Vector(1f, 0f, 0f, 0f), Vector(0.3f, -0.2f, 0.9f, 0.1f))
      val filters = Vector(
        Map.empty[String, String],
        Map("windowId" -> "y2015-2026"),
        Map("entityId" -> researcher(3))
      )
      for q <- queries; f <- filters; k <- Vector(1, 5, 30) do
        val l = local.queryVectors(Index, q, k, f)
        val m = fake.queryVectors(Index, q, k, f)
        assertEquals(l.map(_.map(_.key)), m.map(_.map(_.key)), s"q=$q f=$f k=$k")
        l.toOption.get
          .zip(m.toOption.get)
          .foreach((x, y) => assertEqualsDouble(x.distance, y.distance, 1e-9))
      val ties =
        local.queryVectors(Index, Vector(1f, 0f, 0f, 0f), 6, Map.empty).toOption.get.map(_.key)
      assertEquals(ties, ties.sorted, "equal distances are ordered by key")
  }

  tmp.test(
    "vector: top-K above 30, non-filterable filter keys, and a wrong query dimension are refused"
  ) { dir =>
    val (v, _) = vectorStore(dir)
    v.putVectors(Index, Vector(record(R1, Vector(1f, 0f, 0f, 0f), "a")))
    val q = Vector(1f, 0f, 0f, 0f)
    assert(v.queryVectors(Index, q, 31, Map.empty).isLeft)
    assert(v.queryVectors(Index, q, 0, Map.empty).isLeft)
    assert(v.queryVectors(Index, q, 3, Map("textS3Uri" -> "s3://x/y")).isLeft)
    assert(v.queryVectors(Index, q, 3, Map("runId" -> GraphRunId)).isLeft)
    assert(v.queryVectors(Index, Vector(1f, 0f), 3, Map.empty).isLeft)
    assertEquals(v.queryVectors(Index, q, 30, Map.empty).map(_.size), Right(1))
  }

  tmp.test(
    "vector: an interrupted append is truncated before the next write; committed data stays"
  ) { dir =>
    val (v, _) = vectorStore(dir)
    val a = record(R1, Vector(1f, 0f, 0f, 0f), "a")
    v.putVectors(Index, Vector(a))
    val ixDir = dir.resolve(Index)
    // Simulate a crash in the middle of the next append: vector and metadata bytes written,
    // a partial key line without its newline.
    Files.write(ixDir.resolve("vectors.f32"), Array.fill[Byte](10)(7), StandardOpenOption.APPEND)
    Files.write(
      ixDir.resolve("metadata.jsonl"),
      bytes("{\"key\":\"partial"),
      StandardOpenOption.APPEND
    )
    Files.write(ixDir.resolve("keys.tsv"), bytes("sc:vector:abc\t1"), StandardOpenOption.APPEND)
    val (reopened, rb) = vectorStore(dir)
    assertEquals(rb.size(Index), 1)
    val b = record(R2, Vector(0f, 1f, 0f, 0f), "b")
    assertEquals(reopened.putVectors(Index, Vector(b)).written, 1L)
    assert(rb.uncommittedBytesDiscarded > 0L)
    assertEquals(Files.size(ixDir.resolve("vectors.f32")), 2L * Dim * 4)
    val (third, tb) = vectorStore(dir)
    assertEquals(tb.size(Index), 2)
    assertEquals(
      third.getVectors(Index, Vector(a.key, b.key)).map(_.map(_.data)),
      Right(Vector(a.data, b.data))
    )
  }

  tmp.test(
    "vector: a vector changed on disk fails its SHA-256 check; a dimension change is refused"
  ) { dir =>
    val (v, _) = vectorStore(dir)
    val a = record(R1, Vector(1f, 0f, 0f, 0f), "a")
    v.putVectors(Index, Vector(a))
    val (other, _) = vectorStore(dir, dim = 8)
    assert(other.getVectors(Index, Vector(a.key)).left.exists(_.contains("dimension")))
    val f = dir.resolve(Index).resolve("vectors.f32")
    val raw = Files.readAllBytes(f)
    raw(0) = (raw(0) ^ 1).toByte
    Files.write(f, raw)
    val (reopened, _) = vectorStore(dir)
    assert(reopened.getVectors(Index, Vector(a.key)).left.exists(_.contains("SHA-256")))
  }
