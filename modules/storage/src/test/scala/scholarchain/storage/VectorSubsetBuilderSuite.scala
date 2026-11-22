package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scholarchain.core.config.{EmbeddingDtype, EmbeddingProvider, VectorSubsetSelection}
import scholarchain.core.embedding.*
import scholarchain.core.ids.EmbeddingRunId
import scholarchain.core.model.{CollaborationMetric, LoadFile, LoadTarget}
import scholarchain.core.semantic.{
  FactFileContract,
  FactFileEntry,
  FactFilesLayout,
  FactFilesManifest,
  FactSourceTable
}
import scholarchain.core.storage.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.Fixtures.*
import scholarchain.storage.SubsetFixtures.*
import scholarchain.storage.objectstore.*
import scholarchain.storage.vector.*

/** The subset builder end to end on a synthetic Phase 8 run (manifests, fact file, load file, local
  * vector and object stores, known-answer file), with the expected selection derived by hand below,
  * and its refusals: wrong or missing bucket, a mix of buckets, the cap, an existing output folder,
  * and a source manifest of another SHA-256.
  *
  * Hand derivation (windows all-years then y2015-2026; metrics C then K; N = 1; caps: researchers
  * 3, communities 2, vectors 12):
  *   - paths P (1) and topics T (1): all.
  *   - researchers: known-answer R1; lists all-years/C: A2 9, A4 9 (tie, A2 < A4) -> [A2];
  *     all-years/K: A3 8 -> [A3]; y2015/C and y2015/K: A5 -> [A5]. Rank 1 adds A2 and A3, reaching
  *     the cap 3: R1, A2, A3.
  *   - communities: all-years C1 3, C2 2, C3 1; y2015 C9 (no vector). Cap 2: C1, C2.
  *   - works: budget 12 - 1 - 1 - 3 - 2 = 5. Known-answer W1; M_r pass R1 -> W2, A2 -> W3, A3 -> W3
  *     (seen), W4; representative pass R1 -> W5 (5 = budget).
  */
class VectorSubsetBuilderSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](_ => Files.createTempDirectory("sc-subset-build"), deleteTree)

  private val R1 = "orcid:0000-0002-1825-0097"
  private def a(i: Int) = s"openalex:A$i"
  private def c(i: Int) = "sc:community:" + Digests.sha256Hex(s"community-$i")
  private def w(i: Int) = f"doi:10.5555/scholarchain.test.$i%04d"
  private val P = PathP
  private val T = "openalex:I1"
  private val Researchers = Vector(R1, a(2), a(3), a(4), a(5))
  private val Communities = Vector(c(1), c(2), c(3))
  private val Works = (1 to 7).map(w).toVector
  private val Windows = Vector("all-years", "y2015-2026")

  private val selection = VectorSubsetSelection(
    Windows,
    Vector(CollaborationMetric.DISTINCT_COAUTHOR_COUNT, CollaborationMetric.CORENESS),
    1,
    3,
    2
  )

  private def write(p: Path, s: String): Path =
    Files.createDirectories(p.getParent)
    Files.writeString(p, s, StandardCharsets.UTF_8)

  /** Writes the synthetic Phase 8 run; returns the settings. `bucketOf` names each entity's bucket.
    */
  private def synthetic(dir: Path, bucketOf: String => String = _ => Bucket): SubsetBuildSettings =
    val run = dir.resolve("embeddings").resolve(s"run=$GraphHex")
    // ---- vectors and texts ----
    val (vectors, _) =
      LocalVectorBackend.store(run.resolve("vectors"), storage.s3Vectors, Dim, storage.retry)
    val (objects, _) = LocalObjectBackend.store(run.resolve("objects"), storage.retry)
    val prov = ObjectProvenance(GraphRunId, "semantic-templates-v1", "fact-files/x.jsonl")
    val entities = Vector(
      VectorDocumentType.RESEARCHER_PROFILE -> Researchers,
      VectorDocumentType.COLLABORATION_COMMUNITY -> Communities,
      VectorDocumentType.PAPER_ABSTRACT -> Works,
      VectorDocumentType.COLLABORATION_PATH -> Vector(P),
      VectorDocumentType.TOPIC_INSTITUTION_SUMMARY -> Vector(T)
    )
    entities.foreach { (dt, ids) =>
      val rs = ids.zipWithIndex.map((e, i) =>
        v1(dt, e, Vector(1f, i.toFloat, 0.5f, 0f), bucket = bucketOf(e))
      )
      assertEquals(vectors.putAll(indexOf(dt), rs).written, rs.size.toLong)
      ids.foreach { e =>
        val text = textOf(dt, e)
        val key = textKey(indexOf(dt), scholarchain.core.ids.TextHash.of(text))
        assert(
          objects
            .put(S3Location(BucketRole.RAG, key), textBytes(text), prov)
            .isInstanceOf[PutResult.Written]
        )
      }
    }
    // ---- fact files ----
    val factRoot = dir.resolve("facts")
    val profileLines = Vector(
      R1 -> Vector(w(5), w(1)),
      a(2) -> Vector(w(6)),
      a(3) -> Vector(w(7)),
      a(4) -> Vector(),
      a(5) -> Vector()
    ).map((id, reps) =>
      ujson.write(
        ujson.Obj(
          "schemaVersion" -> "fact-file-v1",
          "documentType" -> "researcher-profile",
          "entityId" -> id,
          "windowId" -> "all-years",
          "fact" -> ujson.Obj("representativeWorkIds" -> ujson.Arr.from(reps))
        )
      ) + "\n"
    )
    val profilePath = FactFilesLayout.filePath(GraphRunId, VectorDocumentType.RESEARCHER_PROFILE)
    val profileFile = write(factRoot.resolve(profilePath), profileLines.mkString)
    val (profileSha, profileBytes) = Digests.fileSha256Hex(profileFile)
    val fm = FactFilesManifest(
      SchemaVersions.FactFilesManifest,
      GraphRunId,
      "all-years",
      VectorDocumentType.values.toVector.map { dt =>
        if dt == VectorDocumentType.RESEARCHER_PROFILE then
          FactFileEntry(profilePath, dt, 5, profileBytes, profileSha)
        else FactFileEntry(FactFilesLayout.filePath(GraphRunId, dt), dt, 0, 0, Sha)
      },
      FactFileContract.RequiredFieldSources
        .map(s => s.tableName -> s.sourceSchemaVersion)
        .distinct
        .map { (t, v) =>
          FactSourceTable(
            t,
            s"run=$GraphHex/t/$t",
            v,
            1,
            Vector(LoadFile(s"run=$GraphHex/t/$t/p.parquet", Sha, 1))
          )
        },
      FactFileContract.RequiredFieldSources
    )
    val fmFile = write(
      factRoot.resolve(s"run=$GraphHex/fact-files-manifest.json"),
      Wire.encode(fm).fold(e => fail(e.toString), identity)
    )
    // ---- load files ----
    val loadRoot = dir.resolve("load")
    val header = ":ID,:LABEL,researcherId:String,windowId:String,distinctCoauthorCount:Long," +
      "coreness:Int,maximumTeamWorkIds:String,communityId:String,communitySize:Long"
    def mrow(
        id: String,
        win: String,
        cc: Int,
        k: Int,
        mt: Vector[String],
        comm: String,
        size: Int
    ) =
      Rfc4180.formatRecord(
        Vector(
          s"sc:researcher-metrics:${Digests.sha256Hex(id + win)}",
          "ResearcherMetrics",
          id,
          win,
          cc.toString,
          k.toString,
          ujson.write(ujson.Arr.from(mt)),
          comm,
          size.toString
        )
      )
    val metricRows = Vector(
      mrow(R1, "all-years", 1, 1, Vector(w(2)), c(1), 3),
      mrow(a(2), "all-years", 9, 2, Vector(w(3)), c(1), 3),
      mrow(a(3), "all-years", 5, 8, Vector(w(4), w(3)), c(2), 2),
      mrow(a(4), "all-years", 9, 1, Vector(w(5)), c(3), 1),
      mrow(a(5), "all-years", 0, 0, Vector(w(6)), c(3), 1),
      mrow(a(5), "y2015-2026", 7, 7, Vector(w(6)), c(9), 5),
      mrow(a(2), "y2015-2026", 3, 1, Vector(w(3)), c(9), 5),
      mrow(a(3), "y2005-2014", 99, 99, Vector(w(7)), c(8), 9)
    )
    val csvPath = s"run=$GraphHex/neptune/nodes/ResearcherMetrics/part-00000.csv"
    val csv = write(loadRoot.resolve(csvPath), (header +: metricRows).map(_ + "\n").mkString)
    val (csvSha, csvBytes) = Digests.fileSha256Hex(csv)
    val lm = LoadFilesManifest(
      SchemaVersions.LoadFilesManifest,
      GraphRunId,
      LoadFilesManifest.RequiredContracts.map(n => n -> StorageContractVersions.all(n)).toMap,
      Vector(
        LoadFileEntry(
          csvPath,
          LoadTarget.NEPTUNE,
          "ResearcherMetrics",
          metricRows.size.toLong,
          csvBytes,
          csvSha
        )
      )
    )
    write(
      loadRoot.resolve(s"run=$GraphHex/load-files-manifest.json"),
      Wire.encode(lm).fold(e => fail(e.toString), identity)
    )
    // ---- embedding manifest ----
    val fmSha = Digests.fileSha256Hex(fmFile)._1
    val em = EmbeddingRunManifest(
      SchemaVersions.EmbeddingRunManifest,
      EmbeddingRunId
        .of(GraphRunId, fmSha, "semantic-templates-v1", ModelVersion)
        .fold(e => fail(e.message), identity),
      GraphRunId,
      fmSha,
      "semantic-templates-v1",
      EmbeddingProvider.FAKE,
      "voyage-4",
      Dim,
      EmbeddingDtype.FLOAT,
      ModelVersion,
      entities.map((dt, ids) =>
        IndexInputCount(indexOf(dt), dt, ids.size.toLong, 0, ids.size.toLong, 0)
      ),
      1,
      10,
      0,
      0,
      100,
      0,
      0.0,
      0,
      0.0,
      0.0,
      At,
      At,
      EmbeddingRunStatus.COMPLETED,
      EmbeddingOutputRoots("objects", "vectors", "spend-ledger.jsonl")
    )
    val emFile = write(
      run.resolve("manifests/attempt=001/embedding-run-manifest.json"),
      Wire.encode(em).fold(e => fail(e.toString), identity)
    )
    // ---- known answers ----
    val ka = write(
      dir.resolve("known-answer-queries-v1.json"),
      ujson.write(
        ujson.Obj(
          "schemaVersion" -> "known-answer-queries-v1",
          "graphRunId" -> GraphRunId,
          "topK" -> 5,
          "queries" -> ujson.Arr(
            ujson.Obj(
              "id" -> "r1",
              "text" -> "x",
              "documentType" -> "researcher-profile",
              "expectedEntityId" -> R1
            ),
            ujson.Obj(
              "id" -> "w1",
              "text" -> "x",
              "documentType" -> "paper-abstract",
              "expectedEntityId" -> w(1)
            ),
            ujson.Obj(
              "id" -> "p",
              "text" -> "x",
              "documentType" -> "collaboration-path",
              "expectedEntityId" -> P
            ),
            ujson.Obj(
              "id" -> "t",
              "text" -> "x",
              "documentType" -> "topic-institution-summary",
              "expectedEntityId" -> T
            )
          )
        )
      )
    )
    SubsetBuildSettings(
      run,
      Digests.fileSha256Hex(emFile)._1,
      factRoot,
      loadRoot,
      ka,
      dir.resolve("out"),
      None,
      Some(Bucket),
      names,
      ModelVersion,
      Dim,
      12,
      "vector-subset-selection-v1",
      selection,
      Set("all-years", "y2005-2014", "y2015-2026"),
      storage.retry
    )

  tmp.test("builds the hand-derived selection, converts to v2, and the snapshot loads and probes") {
    dir =>
      val s = synthetic(dir)
      val r = VectorSubsetBuilder.build(s).fold(fail(_), identity)
      assertEquals(
        r.outputDir,
        dir.resolve("out").resolve(s"run=$GraphHex").toAbsolutePath.normalize
      )
      val snap = VectorSubsetSnapshot.readLocal(r.snapshotDir, expect).fold(fail(_), identity)
      assertEquals(snap.manifestSha256, r.manifestSha256)
      assertEquals(snap.manifest.totalVectors, 12L)
      assertEquals(snap.manifest.sourceEmbeddingManifestSha256, s.sourceManifestSha256)
      def ids(dt: VectorDocumentType) = snap.indexes(indexOf(dt)).metadata.map(_.entityId)
      assertEquals(ids(VectorDocumentType.COLLABORATION_PATH), Vector(P))
      assertEquals(ids(VectorDocumentType.TOPIC_INSTITUTION_SUMMARY), Vector(T))
      assertEquals(ids(VectorDocumentType.RESEARCHER_PROFILE), Vector(a(2), a(3), R1)) // sorted
      assertEquals(ids(VectorDocumentType.COLLABORATION_COMMUNITY), Vector(c(1), c(2)).sorted)
      assertEquals(ids(VectorDocumentType.PAPER_ABSTRACT), (1 to 5).map(w).toVector)
      // Keys unchanged by the conversion; no bucket in any metadata value.
      snap.indexes.values.foreach { ix =>
        ix.keys.zip(ix.metadata).foreach { (k, m) =>
          assertEquals(VectorMetadataV2Contract.keyOf(m), Right(k))
          assert(!m.all.exists(_._2.contains(Bucket)), m)
        }
      }
      val reasons = Files
        .readAllLines(r.outputDir.resolve(VectorSubsetBuilder.SelectionRecordFile))
        .toArray
        .toVector
        .map(l => ujson.read(l.toString))
        .map(o => o("entityId").str -> o("reason").str)
        .toMap
      assertEquals(reasons(R1), "known-answer")
      assertEquals(reasons(a(2)), "top:all-years:DISTINCT_COAUTHOR_COUNT:rank=1")
      assertEquals(reasons(a(3)), "top:all-years:CORENESS:rank=1")
      assertEquals(reasons(c(2)), "largest:all-years:rank=2")
      assertEquals(reasons(w(4)), s"max-team-work:${a(3)}")
      assertEquals(reasons(w(5)), s"representative-work:$R1")
      assertEquals(r.report("workBudget").num, 5.0)
      val store = InProcessVectorStore.of(snap, expect, 30)
      val probes = VectorSubsetProbe
        .probe(
          store,
          Vector(
            ("r1", VectorDocumentType.RESEARCHER_PROFILE, R1),
            ("w1", VectorDocumentType.PAPER_ABSTRACT, w(1))
          ),
          indexOf,
          5
        )
        .fold(fail(_), identity)
      assertEquals(probes.arr.map(_("rankOfExpected").num).toVector, Vector(1.0, 1.0))
  }

  tmp.test("the same inputs give byte-identical snapshot files (createdAt aside)") { dir =>
    val s = synthetic(dir)
    val fixed = () => java.time.Instant.parse(At)
    val r1 = VectorSubsetBuilder
      .build(s.copy(outputDir = Some(dir.resolve("o1"))), fixed)
      .fold(fail(_), identity)
    val r2 = VectorSubsetBuilder
      .build(s.copy(outputDir = Some(dir.resolve("o2"))), fixed)
      .fold(fail(_), identity)
    assertEquals(r1.manifestSha256, r2.manifestSha256)
  }

  tmp.test("refuses a wrong bucket, a missing bucket, and a mix of buckets") { dir =>
    val s = synthetic(dir)
    assert(
      clue(VectorSubsetBuilder.build(s.copy(ragBucket = Some(OtherBucket)))).left
        .exists(_.contains("conversion refused"))
    )
    assert(
      VectorSubsetBuilder
        .build(s.copy(ragBucket = None))
        .left
        .exists(_.contains("SCHOLARCHAIN_RAG_BUCKET"))
    )
    assert(!Files.exists(dir.resolve("out")) || Files.list(dir.resolve("out")).count() == 0)
  }

  tmp.test("refuses a mix of buckets among the selected vectors") { dir =>
    val s = synthetic(dir, e => if e == w(3) then OtherBucket else Bucket)
    assert(clue(VectorSubsetBuilder.build(s)).left.exists(_.contains("different buckets")))
  }

  tmp.test("refuses when the other indexes leave no room under the cap, and an existing folder") {
    dir =>
      val s = synthetic(dir)
      assert(VectorSubsetBuilder.build(s.copy(maxVectors = 6)).left.exists(_.contains("negative")))
      assert(VectorSubsetBuilder.build(s.copy(maxVectors = 10001)).isLeft)
      val out = Files.createDirectories(dir.resolve("taken"))
      assert(
        VectorSubsetBuilder.build(s.copy(outputDir = Some(out))).left.exists(_.contains("exists"))
      )
  }

  tmp.test("refuses a source manifest of another SHA-256, and an unconfigured window") { dir =>
    val s = synthetic(dir)
    assert(
      VectorSubsetBuilder
        .build(s.copy(sourceManifestSha256 = Sha))
        .left
        .exists(_.contains("SHA-256"))
    )
    assert(
      VectorSubsetBuilder
        .build(s.copy(selection = selection.copy(windowIds = Vector("y1999-2000"))))
        .left
        .exists(_.contains("not configured"))
    )
  }
