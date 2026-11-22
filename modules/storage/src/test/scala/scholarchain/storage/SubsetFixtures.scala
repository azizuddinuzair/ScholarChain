package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scholarchain.core.config.{EmbeddingConfig, EmbeddingDtype, EmbeddingProvider}
import scholarchain.core.ids.TextHash
import scholarchain.core.model.SourceType
import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.vector.*

/** Shared data of the Phase 9 vector-subset tests: 4-dimension vectors, a fake model version, a
  * test RAG bucket, and v1 and v2 records whose texts and text keys follow s3-layout-v1.
  */
object SubsetFixtures:
  val Dim: Int = 4
  val Bucket: String = "scholarchain-local-rag"
  val OtherBucket: String = "scholarchain-other-rag"
  val ModelVersion: String =
    EmbeddingConfig.modelVersion(EmbeddingProvider.FAKE, "voyage-4", Dim, EmbeddingDtype.FLOAT)
  val EmbedRunId: String = "sc:run:" + Digests.sha256Hex("embedding-run")
  val names = storage.s3Vectors.indexes
  val expect: SnapshotExpectations = SnapshotExpectations(ModelVersion, Dim, names, Set(Bucket))

  def indexOf(dt: VectorDocumentType): String = expect.documentTypes.map(_.swap)(dt)

  def textOf(dt: VectorDocumentType, entity: String): String = s"${dt.wireName} text of $entity"

  def textKey(index: String, textHash: String): String =
    s"texts/$index/run_id=$GraphHex/${textHash.stripPrefix("sha256:")}.json"

  /** The bytes of a semantic text object (`{"textHash","renderedText"}`). */
  def textBytes(text: String): Array[Byte] =
    ujson
      .write(ujson.Obj("textHash" -> TextHash.of(text), "renderedText" -> text))
      .getBytes(StandardCharsets.UTF_8)

  def v1(
      dt: VectorDocumentType,
      entity: String,
      data: Vector[Float],
      window: String = "all-years",
      bucket: String = Bucket
  ): VectorRecord =
    val h = TextHash.of(textOf(dt, entity))
    val m = VectorMetadata(
      entity,
      window,
      dt,
      SourceType.DBLP,
      ModelVersion,
      h,
      s"s3://$bucket/${textKey(indexOf(dt), h)}",
      EmbedRunId
    )
    VectorRecord(VectorMetadataContract.keyOf(m).fold(e => sys.error(e.message), identity), data, m)

  def v2(
      dt: VectorDocumentType,
      entity: String,
      data: Vector[Float],
      window: String = "all-years"
  ): VectorRecordV2 =
    val r = v1(dt, entity, data, window)
    val m = VectorMetadataV2Contract
      .fromV1(r.metadata, Bucket)
      .fold(es => sys.error(es.toString), identity)
    VectorRecordV2(r.key, r.data, m)

  def header(maxVectors: Int): VectorSubsetSnapshot.Header =
    VectorSubsetSnapshot.Header(
      EmbedRunId,
      Sha,
      GraphRunId,
      ModelVersion,
      Dim,
      "vector-subset-selection-v1",
      "sha256:" + Digests.sha256Hex("selection"),
      maxVectors,
      At
    )

  val ResearcherA = "openalex:A1001"
  val ResearcherB = "openalex:A1002"
  val ResearcherC = "openalex:A1003"
  val ResearcherD = "openalex:A1004"
  val ResearcherE = "openalex:A1005"
  val PathP: String = "sc:path-evidence:" + Digests.sha256Hex("path-p")

  /** A small snapshot: five researcher profiles (hand-checkable cosine ranking against (1,0,0,0))
    * and one collaboration path.
    */
  val researcherRecords: Vector[VectorRecordV2] = Vector(
    v2(VectorDocumentType.RESEARCHER_PROFILE, ResearcherA, Vector(1f, 0f, 0f, 0f)),
    v2(VectorDocumentType.RESEARCHER_PROFILE, ResearcherB, Vector(0f, 1f, 0f, 0f), "y2015-2026"),
    v2(VectorDocumentType.RESEARCHER_PROFILE, ResearcherC, Vector(1f, 1f, 0f, 0f)),
    v2(VectorDocumentType.RESEARCHER_PROFILE, ResearcherD, Vector(2f, 0f, 0f, 0f)),
    v2(VectorDocumentType.RESEARCHER_PROFILE, ResearcherE, Vector(-1f, 0f, 0f, 0f))
  )
  val pathRecords: Vector[VectorRecordV2] =
    Vector(v2(VectorDocumentType.COLLABORATION_PATH, PathP, Vector(0f, 0f, 1f, 0f)))

  def writeSmallSnapshot(dir: Path, maxVectors: Int = 10): (VectorSubsetManifest, String) =
    VectorSubsetSnapshot
      .write(
        dir,
        header(maxVectors),
        Vector(
          (names.researcherProfile, VectorDocumentType.RESEARCHER_PROFILE, researcherRecords),
          (names.collaborationPath, VectorDocumentType.COLLABORATION_PATH, pathRecords)
        )
      )
      .fold(e => sys.error(e), identity)

  def deleteTree(d: Path): Unit =
    if Files.exists(d) then
      Files.walk(d).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))
