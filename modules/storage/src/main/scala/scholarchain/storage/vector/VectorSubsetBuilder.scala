package scholarchain.storage.vector

import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardCopyOption, StandardOpenOption}
import java.nio.{ByteBuffer, ByteOrder}
import java.time.Instant
import java.util.{HexFormat, UUID}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

import scholarchain.core.config.{
  ConfigLoader,
  RetryPolicy,
  ScholarChainConfig,
  VectorIndexNames,
  VectorSubsetSelection
}
import scholarchain.core.embedding.{EmbeddingRunManifest, EmbeddingRunStatus}
import scholarchain.core.model.CollaborationMetric
import scholarchain.core.semantic.FactFilesManifest
import scholarchain.core.storage.{
  LoadFilesManifest,
  Rfc4180,
  S3Layout,
  VectorDocumentType,
  VectorMetadata,
  VectorMetadataContract,
  VectorMetadataV2Contract,
  VectorSubsetContract
}
import scholarchain.core.wire.Wire
import scholarchain.storage.Digests
import scholarchain.storage.objectstore.TextStore

/** Settings of one subset build. [[SubsetBuildSettings.fromConfig]] takes every value from
  * configuration (`vectorSubset`, `embedding`, `embeddingOutput`, `load`, `storage`, `spark`).
  *
  * @param outputDir
  *   the build folder to create; default `<outputRoot>/run=<graph run hex>`. Refused when it
  *   exists.
  * @param ragBucket
  *   `storage.ragBucket`: every stripped `textS3Uri` bucket must equal it.
  * @param configuredWindows
  *   `spark.windows` IDs; every selection window must be one of them.
  */
final case class SubsetBuildSettings(
    sourceRunDir: Path,
    sourceManifestSha256: String,
    factFileRoot: Path,
    loadRoot: Path,
    knownAnswerQueriesPath: Path,
    outputRoot: Path,
    outputDir: Option[Path],
    ragBucket: Option[String],
    indexes: VectorIndexNames,
    embeddingModelVersion: String,
    dimension: Int,
    maxVectors: Int,
    selectionPolicyVersion: String,
    selection: VectorSubsetSelection,
    configuredWindows: Set[String],
    retry: RetryPolicy
)

object SubsetBuildSettings:
  def fromConfig(c: ScholarChainConfig, outputDir: Option[Path] = None): SubsetBuildSettings =
    val v = c.vectorSubset
    SubsetBuildSettings(
      Paths.get(v.sourceRunDir),
      v.sourceManifestSha256,
      Paths.get(c.embeddingOutput.factFileRoot),
      Paths.get(c.load.outputRoot),
      Paths.get(v.knownAnswerQueriesPath),
      Paths.get(v.outputRoot),
      outputDir,
      c.storage.targets.ragBucket,
      c.storage.s3Vectors.indexes,
      c.embedding.embeddingModelVersion,
      c.embedding.dimension,
      v.maxVectors,
      v.selectionPolicyVersion,
      v.selection,
      c.spark.windows.map(_.windowId).toSet,
      c.storage.retry
    )

/** Result of a build: where the snapshot is, its manifest hash, and the JSON build report. */
final case class SubsetBuildResult(
    outputDir: Path,
    snapshotDir: Path,
    manifestSha256: String,
    report: ujson.Obj
)

/** Builds a vector-subset-v1 snapshot from the accepted Phase 8 local embedding stores (step 3a).
  *
  * Inputs, each pinned before use: the embedding run manifest (its SHA-256 must equal the
  * configured one), the fact-files manifest it names (SHA-256) and its researcher-profile file
  * (SHA-256 and size), the Phase 7 load-files manifest of the same graph run and its
  * ResearcherMetrics files (SHA-256, size, and row count), the local vector indexes (layout,
  * dimension, counts equal the manifest, vector SHA-256 on every read), and the known-answer query
  * file (its graph run must be the manifest's).
  *
  * Selection: [[SubsetSelection]] (vector-subset-selection-v1); all sizes come from settings.
  * Conversion: every selected v1 record is converted with
  * `VectorMetadataV2Contract.convertAll(records, ragBucket)` (one batch: a wrong bucket or a mix of
  * buckets is refused) and re-validated as v2 for its index; vector keys are unchanged; every text
  * object is read back by its textKey with its hash verified. Output: a new folder holding
  * `snapshot/` (the vector-subset-v1 directory), `selection-record.jsonl` (one line per selected
  * vector with the rule that selected it), and `subset-build-report.json`. It is written under a
  * temporary sibling and moved into place; an existing folder is refused. Nothing is deleted.
  */
object VectorSubsetBuilder:
  val SnapshotDirName: String = "snapshot"
  val SelectionRecordFile: String = "selection-record.jsonl"
  val BuildReportFile: String = "subset-build-report.json"
  val KnownAnswerSchema: String = "known-answer-queries-v1"
  private val TempPrefix = ".sctmp-"

  /** The ResearcherMetrics load column of each rankable metric. */
  val MetricColumns: Map[CollaborationMetric, String] = Map(
    CollaborationMetric.PUBLICATION_COUNT -> "publicationCount",
    CollaborationMetric.DISTINCT_COAUTHOR_COUNT -> "distinctCoauthorCount",
    CollaborationMetric.TOTAL_COAUTHOR_OCCURRENCES -> "totalCoauthorOccurrences",
    CollaborationMetric.AVERAGE_COAUTHORS_PER_PAPER -> "averageCoauthorsPerPaper",
    CollaborationMetric.MAXIMUM_COAUTHORS_ON_ONE_PAPER -> "maximumCoauthorsOnOnePaper",
    CollaborationMetric.WEIGHTED_DEGREE -> "weightedDegree",
    CollaborationMetric.COMPONENT_SIZE -> "componentSize",
    CollaborationMetric.COMMUNITY_SIZE -> "communitySize",
    CollaborationMetric.APPROXIMATE_BETWEENNESS -> "approximateBetweenness",
    CollaborationMetric.CROSS_COMMUNITY_DEGREE -> "crossCommunityDegree",
    CollaborationMetric.PARTICIPATION_COEFFICIENT -> "participationCoefficient",
    CollaborationMetric.CORENESS -> "coreness"
  )

  private final class BuildError(msg: String) extends RuntimeException(msg)
  private def fail(msg: String): Nothing = throw BuildError(msg)
  private def need[A](e: Either[String, A]): A = e.fold(fail, identity)

  // ---- source vector indexes ---------------------------------------------------------------------

  /** One Phase 8 local index (local-vectors-v1): key index, metadata offsets, entity ordinals. */
  private final class SourceIndex(
      val index: String,
      val documentType: VectorDocumentType,
      val dir: Path,
      val dim: Int,
      val keys: Array[String],
      val metaOffset: Array[Long],
      val metaLength: Array[Int],
      val vectorSha: Array[Array[Byte]],
      val byEntity: java.util.HashMap[String, Integer]
  ):
    def has(entityId: String): Boolean = byEntity.containsKey(entityId)
    def entityIds: Iterable[String] = byEntity.keySet.asScala

  private def openIndex(
      runDir: Path,
      index: String,
      documentType: VectorDocumentType,
      dim: Int,
      expectedCount: Long
  ): SourceIndex =
    val dir = runDir.resolve("vectors").resolve(index)
    val descriptor = ujson.read(Files.readString(dir.resolve("index.json")))
    if descriptor("layout").str != LocalVectorBackend.Layout || descriptor("index").str != index ||
      descriptor("dimension").num.toInt != dim ||
      descriptor("metadataContract").str != VectorMetadataContract.Version
    then fail(s"$dir/index.json does not describe a $dim-dimension local-vectors-v1 v1 index")
    val keys = mutable.ArrayBuffer.empty[String]
    val offs = mutable.ArrayBuffer.empty[Long]
    val lens = mutable.ArrayBuffer.empty[Int]
    val shas = mutable.ArrayBuffer.empty[Array[Byte]]
    Using.resource(Files.newBufferedReader(dir.resolve("keys.tsv"), StandardCharsets.UTF_8)) { r =>
      var line = r.readLine()
      while line != null do
        line.split('\t') match
          case Array(k, off, len, sha) if sha.length == 64 =>
            keys += k
            offs += off.toLong
            lens += len.toInt
            shas += HexFormat.of().parseHex(sha)
          case _ => fail(s"$index: malformed key index line ${keys.size}")
        line = r.readLine()
    }
    if keys.size.toLong != expectedCount then
      fail(s"$index: ${keys.size} vectors, the embedding manifest says $expectedCount")
    val byEntity = new java.util.HashMap[String, Integer](keys.size * 2)
    Using.resource(Files.newBufferedReader(dir.resolve("metadata.jsonl"), StandardCharsets.UTF_8)) {
      r =>
        var i = 0
        var line = r.readLine()
        while line != null && i < keys.size do
          val o = ujson.read(line)
          if o("key").str != keys(i) then fail(s"$index: metadata line $i names another key")
          val e = o("metadata")("entityId").str
          if byEntity.put(e, i) != null then fail(s"$index: entity $e has more than one vector")
          i += 1
          line = r.readLine()
        if i != keys.size then fail(s"$index: metadata has $i lines for ${keys.size} keys")
    }
    SourceIndex(
      index,
      documentType,
      dir,
      dim,
      keys.toArray,
      offs.toArray,
      lens.toArray,
      shas.toArray,
      byEntity
    )

  private def readAt(ch: FileChannel, position: Long, length: Int): Array[Byte] =
    val buf = ByteBuffer.allocate(length)
    while buf.hasRemaining do
      if ch.read(buf, position + buf.position()) < 0 then fail("unexpected end of file")
    buf.array()

  /** The v1 records of `entityIds` (each must have a vector), vector SHA-256 verified. */
  private def readRecords(ix: SourceIndex, entityIds: Vector[String]): Vector[VectorRecord] =
    Using.resource(FileChannel.open(ix.dir.resolve("vectors.f32"), StandardOpenOption.READ)) {
      vec =>
        Using.resource(
          FileChannel.open(ix.dir.resolve("metadata.jsonl"), StandardOpenOption.READ)
        ) { meta =>
          entityIds.map { e =>
            val o: Int = Option(ix.byEntity.get(e)).map(_.intValue).getOrElse(fail(s"no $e"))
            val bytes = readAt(vec, o.toLong * ix.dim * 4, ix.dim * 4)
            if !java.util.Arrays.equals(Digests.sha256(bytes), ix.vectorSha(o)) then
              fail(s"${ix.index}: vector $o differs from its recorded SHA-256")
            val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val data = Vector.tabulate(ix.dim)(fb.get)
            val line = new String(
              readAt(meta, ix.metaOffset(o), ix.metaLength(o)),
              StandardCharsets.UTF_8
            )
            val obj = ujson.read(line)
            if obj("key").str != ix.keys(o) then fail(s"${ix.index}: metadata of $o mismatched")
            val pairs = obj("metadata").obj.collect { case (k, ujson.Str(v)) => k -> v }.toMap
            val md: VectorMetadata =
              need(VectorMetadataCodec.fromMap(pairs).left.map(m => s"${ix.index} $e: $m"))
            if md.entityId != e then fail(s"${ix.index}: vector $o is not entity $e")
            VectorRecord(ix.keys(o), data, md)
          }
        }
    }

  // ---- other inputs ------------------------------------------------------------------------------

  private def findEmbeddingManifest(runDir: Path, sha: String): (Path, EmbeddingRunManifest) =
    val manifests = runDir.resolve("manifests")
    val candidates =
      if !Files.isDirectory(manifests) then Vector.empty
      else
        Using
          .resource(Files.list(manifests))(_.iterator.asScala.toVector)
          .filter(_.getFileName.toString.startsWith("attempt="))
          .map(_.resolve("embedding-run-manifest.json"))
          .filter(Files.isRegularFile(_))
          .sortBy(_.toString)
    val found = candidates.find(p => Digests.fileSha256Hex(p)._1 == sha).getOrElse {
      fail(s"no embedding-run-manifest.json under $manifests has the configured SHA-256 $sha")
    }
    val m = need(
      Wire
        .decode[EmbeddingRunManifest](Files.readString(found, StandardCharsets.UTF_8))
        .left
        .map(es => s"$found: " + es.map(_.message).mkString("; "))
    )
    (found, m)

  private def fileMatches(p: Path, sha: String, bytes: Long): Unit =
    if !Files.isRegularFile(p) then fail(s"$p is missing")
    val (s, b) = Digests.fileSha256Hex(p)
    if s != sha || b != bytes then fail(s"$p differs from its manifest entry (SHA-256 or size)")

  private def knownAnswerEntities(
      path: Path,
      graphRunId: String
  ): Map[VectorDocumentType, Vector[String]] =
    val o = ujson.read(Files.readString(path, StandardCharsets.UTF_8))
    if o("schemaVersion").str != KnownAnswerSchema then fail(s"$path is not $KnownAnswerSchema")
    if o("graphRunId").str != graphRunId then
      fail(s"$path names graph run ${o("graphRunId").str}, not $graphRunId")
    o("queries").arr.toVector
      .map { q =>
        val dt = VectorDocumentType
          .fromWireName(q("documentType").str)
          .getOrElse(fail(s"$path: unknown documentType ${q("documentType").str}"))
        dt -> q("expectedEntityId").str
      }
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.distinct)
      .toMap

  /** Streams the ResearcherMetrics load files: metric rows of researchers with a profile vector,
    * and community sizes, for the selection windows only.
    */
  private def readMetrics(
      loadRoot: Path,
      manifest: LoadFilesManifest,
      windows: Set[String],
      metrics: Vector[CollaborationMetric],
      hasProfile: String => Boolean
  ): (Vector[MetricRow], Vector[CommunitySize], Long) =
    val entries = manifest.files.filter(_.element == "ResearcherMetrics").sortBy(_.path)
    if entries.isEmpty then fail("the load-files manifest lists no ResearcherMetrics file")
    val rows = Vector.newBuilder[MetricRow]
    val sizes = mutable.LinkedHashMap.empty[(String, String), Long]
    var total = 0L
    entries.foreach { e =>
      val p = loadRoot.resolve(e.path).normalize
      fileMatches(p, e.sha256, e.bytes)
      var n = 0L
      Using.resource(Files.newBufferedReader(p, StandardCharsets.UTF_8)) { r =>
        val header = need(Rfc4180.parse(r.readLine()).map(_.head)).map(_.takeWhile(_ != ':'))
        def col(name: String): Int =
          header.indexOf(name) match
            case -1 => fail(s"$p has no column $name")
            case i  => i
        val (cR, cW, cC, cS, cT) =
          (
            col("researcherId"),
            col("windowId"),
            col("communityId"),
            col("communitySize"),
            col("maximumTeamWorkIds")
          )
        val mCols = metrics.map(m => m -> col(MetricColumns(m)))
        var line = r.readLine()
        while line != null do
          n += 1
          val f = need(Rfc4180.parse(line).flatMap {
            case Vector(fields) if fields.size == header.size => Right(fields)
            case _ => Left(s"$p line $n is not one record of ${header.size} fields")
          })
          val w = f(cW)
          if windows.contains(w) then
            val k = (w, f(cC))
            val size = f(cS).toLong
            sizes.get(k) match
              case Some(s) if s != size => fail(s"community ${f(cC)} has two sizes in window $w")
              case _                    => sizes(k) = size
            if hasProfile(f(cR)) then
              val values = mCols.flatMap((m, i) => f(i).toDoubleOption.map(m -> _)).toMap
              val works = ujson.read(f(cT)).arr.toVector.map(_.str)
              rows += MetricRow(f(cR), w, values, works)
          line = r.readLine()
      }
      if n != e.rowCount then fail(s"$p has $n rows, the manifest says ${e.rowCount}")
      total += n
    }
    (rows.result(), sizes.toVector.map { case ((w, c), s) => CommunitySize(c, w, s) }, total)

  /** Representative work IDs of `researchers` from the researcher-profile fact file. */
  private def representativeWorks(
      factFile: Path,
      researchers: Set[String]
  ): Map[String, Vector[String]] =
    val out = mutable.HashMap.empty[String, Vector[String]]
    val marker = "\"entityId\":\""
    Using.resource(Files.newBufferedReader(factFile, StandardCharsets.UTF_8)) { r =>
      var line = r.readLine()
      while line != null do
        val at = line.indexOf(marker)
        if at >= 0 then
          val start = at + marker.length
          val id = line.substring(start, line.indexOf('"', start))
          if researchers.contains(id) then
            val o = ujson.read(line)
            if o("entityId").str != id then fail(s"$factFile: entityId mismatch for $id")
            out(id) = o("fact")("representativeWorkIds").arr.toVector.map(_.str)
        line = r.readLine()
    }
    out.toMap

  // ---- the build ---------------------------------------------------------------------------------

  /** Runs the build. `now` stamps `createdAt` (a measurement only). */
  def build(
      s: SubsetBuildSettings,
      now: () => Instant = () => Instant.now()
  ): Either[String, SubsetBuildResult] =
    try Right(run(s, now))
    catch
      case e: BuildError => Left(e.getMessage)
      case NonFatal(e)   => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")

  private def heapMb(): Long =
    val rt = Runtime.getRuntime
    (rt.totalMemory - rt.freeMemory) / (1024 * 1024)

  private def run(s: SubsetBuildSettings, now: () => Instant): SubsetBuildResult =
    val t0 = System.nanoTime()
    val heap = mutable.LinkedHashMap.empty[String, Long]
    val sel = s.selection
    // ---- settings ----
    val bucket = s.ragBucket.getOrElse(
      fail(
        "storage.ragBucket is not set (SCHOLARCHAIN_RAG_BUCKET); the v1-to-v2 conversion needs it"
      )
    )
    val unknownWindows = sel.windowIds.filterNot(s.configuredWindows.contains)
    if unknownWindows.nonEmpty then
      fail(s"selection windows are not configured windows: ${unknownWindows.mkString(", ")}")
    val unsupported = sel.researcherRankMetrics.filterNot(MetricColumns.contains)
    if unsupported.nonEmpty then fail(s"rank metrics without a load column: $unsupported")
    need(VectorSubsetContract.checkCap(0, s.maxVectors).left.map(_.message))
    if sel.maxResearchers + sel.maxCommunities > s.maxVectors then
      fail("maxResearchers + maxCommunities exceed maxVectors")
    // ---- embedding manifest, fact files, load files ----
    val (manifestPath, em) = findEmbeddingManifest(s.sourceRunDir, s.sourceManifestSha256)
    if em.status != EmbeddingRunStatus.COMPLETED then fail(s"$manifestPath: status ${em.status}")
    if em.embeddingModelVersion != s.embeddingModelVersion || em.dimension != s.dimension then
      fail(
        s"model version mismatch: the source vectors are ${em.embeddingModelVersion}, the " +
          s"configured model version is ${s.embeddingModelVersion}"
      )
    val graphHex = need(S3Layout.runHex(em.graphRunId).left.map(_.map(_.message).mkString))
    val factManifestPath =
      s.factFileRoot.resolve(s"run=$graphHex").resolve("fact-files-manifest.json")
    if Digests.fileSha256Hex(factManifestPath)._1 != em.factFilesManifestSha256 then
      fail(s"$factManifestPath differs from the embedding manifest's factFilesManifestSha256")
    val fm = need(
      Wire
        .decode[FactFilesManifest](Files.readString(factManifestPath))
        .left
        .map(_.map(_.message).mkString("; "))
    )
    if fm.graphRunId != em.graphRunId then fail("fact files name another graph run")
    val profileEntry = fm.files
      .find(_.documentType == VectorDocumentType.RESEARCHER_PROFILE)
      .getOrElse(fail("the fact-files manifest has no researcher-profile file"))
    val profileFile = s.factFileRoot.resolve(profileEntry.path).normalize
    fileMatches(profileFile, profileEntry.sha256, profileEntry.bytes)
    val loadManifestPath = s.loadRoot.resolve(s"run=$graphHex").resolve("load-files-manifest.json")
    val loadManifestSha = Digests.fileSha256Hex(loadManifestPath)._1
    val lm = need(
      Wire
        .decode[LoadFilesManifest](Files.readString(loadManifestPath))
        .left
        .map(_.map(_.message).mkString("; "))
    )
    if lm.graphRunId != em.graphRunId then fail("load files name another graph run")
    val knownAnswerSha = Digests.fileSha256Hex(s.knownAnswerQueriesPath)._1
    val forced = knownAnswerEntities(s.knownAnswerQueriesPath, em.graphRunId)
    heap("inputsChecked") = heapMb()
    // ---- source indexes ----
    val docTypes = SnapshotExpectations(
      s.embeddingModelVersion,
      s.dimension,
      s.indexes,
      Set(bucket)
    ).documentTypes
    val sources: Map[VectorDocumentType, SourceIndex] = docTypes.toVector.map { (index, dt) =>
      val count = em.inputCounts
        .find(c => c.index == index && c.documentType == dt)
        .getOrElse(fail(s"the embedding manifest has no count for $index"))
        .documents
      dt -> openIndex(s.sourceRunDir, index, dt, s.dimension, count)
    }.toMap
    heap("indexesOpened") = heapMb()
    def src(dt: VectorDocumentType) = sources(dt)
    def forcedOf(dt: VectorDocumentType) = forced.getOrElse(dt, Vector.empty)
    // ---- selection ----
    val profiles = src(VectorDocumentType.RESEARCHER_PROFILE)
    val (rows, sizes, metricRows) = readMetrics(
      s.loadRoot,
      lm,
      sel.windowIds.toSet,
      sel.researcherRankMetrics,
      profiles.has
    )
    heap("metricsRead") = heapMb()
    val paths = SubsetSelection.allOf(
      VectorDocumentType.COLLABORATION_PATH,
      src(VectorDocumentType.COLLABORATION_PATH).entityIds
    )
    val topics = SubsetSelection.allOf(
      VectorDocumentType.TOPIC_INSTITUTION_SUMMARY,
      src(VectorDocumentType.TOPIC_INSTITUTION_SUMMARY).entityIds
    )
    for dt <- Vector(
        VectorDocumentType.COLLABORATION_PATH,
        VectorDocumentType.TOPIC_INSTITUTION_SUMMARY
      )
    do
      val missing = forcedOf(dt).filterNot(src(dt).has)
      if missing.nonEmpty then
        fail(s"known-answer ${dt.wireName} entities without a vector: $missing")
    val (researchers, researcherStats) = need(
      SubsetSelection.researchers(
        forcedOf(VectorDocumentType.RESEARCHER_PROFILE),
        profiles.has,
        rows,
        sel.windowIds,
        sel.researcherRankMetrics,
        sel.researchersPerList,
        sel.maxResearchers
      )
    )
    val (communities, communityStats) = need(
      SubsetSelection.communities(
        forcedOf(VectorDocumentType.COLLABORATION_COMMUNITY),
        src(VectorDocumentType.COLLABORATION_COMMUNITY).has,
        sizes,
        sel.windowIds,
        sel.maxCommunities
      )
    )
    val order = researchers.map(_.entityId)
    val chosen = order.toSet
    val mrWorks = rows
      .filter(r => chosen.contains(r.researcherId))
      .groupMapReduce(_.researcherId)(_.maxTeamWorkIds)(_ ++ _)
    val repWorks = representativeWorks(profileFile, chosen)
    heap("worksRead") = heapMb()
    val budget = s.maxVectors - paths.size - topics.size - researchers.size - communities.size
    val (works, workStats) = need(
      SubsetSelection.works(
        forcedOf(VectorDocumentType.PAPER_ABSTRACT),
        src(VectorDocumentType.PAPER_ABSTRACT).has,
        order,
        mrWorks,
        repWorks,
        budget
      )
    )
    val selected = paths ++ topics ++ researchers ++ communities ++ works
    need(VectorSubsetContract.checkCap(selected.size.toLong, s.maxVectors).left.map(_.message))
    // ---- records and conversion ----
    val byType = selected.groupBy(_.documentType)
    val v1: Vector[(String, VectorDocumentType, Vector[VectorRecord])] =
      docTypes.toVector.sortBy(_._1).map { (index, dt) =>
        val ids = byType.getOrElse(dt, Vector.empty).map(_.entityId).sorted
        (index, dt, readRecords(src(dt), ids))
      }
    val flat = v1.flatMap(_._3)
    val converted = need(
      VectorMetadataV2Contract
        .convertAll(flat.map(_.metadata), bucket)
        .left
        .map(es => "v1-to-v2 conversion refused: " + es.take(20).map(_.message).mkString("; "))
    )
    val v2ByKey = flat.zip(converted).map((r, m) => r.key -> VectorRecordV2(r.key, r.data, m)).toMap
    val v2: Vector[(String, VectorDocumentType, Vector[VectorRecordV2])] = v1.map {
      (index, dt, rs) =>
        val out = rs.map(r => v2ByKey(r.key))
        out.foreach { r =>
          val errors =
            VectorMetadataV2Contract.validateRecord(r.key, r.metadata, s.dimension, Set(bucket)) ++
              VectorMetadataV2Contract.validateTextKey(
                r.metadata.textKey,
                Some(index),
                r.metadata.textHash,
                Set(bucket)
              )
          if errors.nonEmpty then fail(s"$index ${r.key}: ${errors.map(_.message).mkString("; ")}")
          if r.metadata.embeddingModelVersion != s.embeddingModelVersion then
            fail(s"$index ${r.key}: model version mismatch")
        }
        (index, dt, out)
    }
    heap("recordsConverted") = heapMb()
    // ---- texts ----
    val texts = need(
      TextStore.local(
        s.sourceRunDir.resolve("objects").resolve(TextStore.LocalRagDir),
        Set(bucket),
        s.retry
      )
    )
    val textKeys = v2.flatMap(_._3).map(r => r.metadata.textKey -> r.metadata.textHash).distinct
    textKeys.foreach((k, h) => need(texts.read(k, h).map(_ => ())))
    // ---- write ----
    val settings = sel.canonicalSettings(s.maxVectors, s.selectionPolicyVersion) ++ Map(
      "knownAnswerQueriesSha256" -> knownAnswerSha,
      "loadFilesManifestSha256" -> loadManifestSha
    )
    val selectionHash = VectorSubsetContract.selectionConfigHash(settings)
    val outDir =
      s.outputDir.getOrElse(s.outputRoot.resolve(s"run=$graphHex")).toAbsolutePath.normalize
    if Files.exists(outDir) then fail(s"$outDir exists; the builder writes a fresh output folder")
    Files.createDirectories(outDir.getParent)
    val tmp = outDir.resolveSibling(s"$TempPrefix${UUID.randomUUID()}")
    Files.createDirectory(tmp)
    val createdAt = now().toString
    val (manifest, manifestSha) = need(
      VectorSubsetSnapshot.write(
        tmp.resolve(SnapshotDirName),
        VectorSubsetSnapshot.Header(
          em.embeddingRunId,
          s.sourceManifestSha256,
          em.graphRunId,
          s.embeddingModelVersion,
          s.dimension,
          s.selectionPolicyVersion,
          selectionHash,
          s.maxVectors,
          createdAt
        ),
        v2
      )
    )
    val reasonOf = selected.map(e => (e.documentType, e.entityId) -> e.reason).toMap
    val selectionLines = v2.flatMap { (index, dt, rs) =>
      rs.map(r =>
        ujson.write(
          ujson.Obj(
            "index" -> index,
            "documentType" -> dt.wireName,
            "entityId" -> r.metadata.entityId,
            "key" -> r.key,
            "textKey" -> r.metadata.textKey,
            "reason" -> reasonOf((dt, r.metadata.entityId))
          )
        ) + "\n"
      )
    }
    val selectionBytes = selectionLines.mkString.getBytes(StandardCharsets.UTF_8)
    Files.write(tmp.resolve(SelectionRecordFile), selectionBytes, StandardOpenOption.CREATE_NEW)
    def stats(xs: Vector[ListStat]) =
      ujson.Arr.from(
        xs.map(x =>
          ujson.Obj(
            "list" -> x.list,
            "eligible" -> x.eligible,
            "listed" -> x.listed,
            "added" -> x.added
          )
        )
      )
    val wallMs = (System.nanoTime() - t0) / 1000000
    val report = ujson.Obj(
      "schemaVersion" -> "vector-subset-build-report-v1",
      "graphRunId" -> em.graphRunId,
      "sourceEmbeddingRunId" -> em.embeddingRunId,
      "sourceEmbeddingManifest" -> manifestPath.toString,
      "sourceEmbeddingManifestSha256" -> s.sourceManifestSha256,
      "factFilesManifestSha256" -> em.factFilesManifestSha256,
      "loadFilesManifestSha256" -> loadManifestSha,
      "knownAnswerQueriesSha256" -> knownAnswerSha,
      "selectionPolicyVersion" -> s.selectionPolicyVersion,
      "selectionSettings" -> ujson.Obj.from(
        settings.toVector.sortBy(_._1).map((k, v) => k -> ujson.Str(v))
      ),
      "selectionConfigHash" -> selectionHash,
      "manifestSha256" -> manifestSha,
      "selectionRecordSha256" -> Digests.sha256Hex(selectionBytes),
      "totalVectors" -> manifest.totalVectors.toDouble,
      "maxVectors" -> s.maxVectors,
      "indexes" -> ujson.Arr.from(
        manifest.indexes.map(ix =>
          ujson.Obj(
            "index" -> ix.index,
            "count" -> ix.count.toDouble,
            "vectorsBytes" -> ix.vectorsFile.bytes.toDouble,
            "metadataBytes" -> ix.metadataFile.bytes.toDouble
          )
        )
      ),
      "researcherLists" -> stats(researcherStats),
      "communityLists" -> stats(communityStats),
      "workPasses" -> stats(workStats),
      "workBudget" -> budget,
      "metricRowsRead" -> metricRows.toDouble,
      "textObjectsVerified" -> textKeys.size,
      "heapUsedMbByStage" -> ujson.Obj.from(
        heap.toVector.map((k, v) => k -> ujson.Num(v.toDouble))
      ),
      "maxHeapMb" -> (Runtime.getRuntime.maxMemory / (1024 * 1024)).toDouble,
      "wallTimeMs" -> wallMs.toDouble,
      "createdAt" -> createdAt
    )
    Files.writeString(
      tmp.resolve(BuildReportFile),
      ujson.write(report, indent = 2) + "\n",
      StandardOpenOption.CREATE_NEW
    )
    Files.move(tmp, outDir, StandardCopyOption.ATOMIC_MOVE)
    SubsetBuildResult(outDir, outDir.resolve(SnapshotDirName), manifestSha, report)

/** Probes of a built snapshot: for each known-answer query, the stored vector of its expected
  * entity is used as the query vector on its index (no embedding call), and the top-K matches are
  * reported with cosine scores.
  */
object VectorSubsetProbe:
  def probe(
      store: InProcessVectorStore,
      knownAnswers: Vector[(String, VectorDocumentType, String)],
      indexOf: VectorDocumentType => String,
      topK: Int
  ): Either[String, ujson.Arr] =
    knownAnswers
      .foldLeft[Either[String, Vector[ujson.Obj]]](Right(Vector.empty)) {
        case (acc, (id, dt, entity)) =>
          acc.flatMap { done =>
            val index = indexOf(dt)
            store.snapshot.indexes
              .get(index)
              .flatMap(ix =>
                ix.metadata.indexWhere(_.entityId == entity) match
                  case -1 => None
                  case i  => Some(ix.row(i))
              )
              .toRight(s"$id: entity $entity is not in the snapshot")
              .flatMap(q => store.queryVectorsV2(index, q, topK, Map.empty))
              .map { hits =>
                done :+ ujson.Obj(
                  "query" -> id,
                  "index" -> index,
                  "expectedEntityId" -> entity,
                  "rankOfExpected" -> (hits.indexWhere(_.metadata.entityId == entity) + 1),
                  "top" -> ujson.Arr.from(
                    hits.map(h =>
                      ujson.Obj(
                        "entityId" -> h.metadata.entityId,
                        "score" -> h.score,
                        "key" -> h.key,
                        "textKey" -> h.textKey
                      )
                    )
                  )
                )
              }
          }
      }
      .map(ujson.Arr.from(_))

/** `VectorSubsetMain`: builds the subset from configuration, then reloads the snapshot through the
  * in-process store (every check) and probes it with the known-answer entities' stored vectors.
  *
  * {{{
  * SCHOLARCHAIN_ENVIRONMENT=local SCHOLARCHAIN_RAG_BUCKET=<bucket> \
  *   sbt "storage/runMain scholarchain.storage.vector.VectorSubsetMain [--output-dir <dir>]"
  * }}}
  *
  * Makes no network call. Prints the build report (with the probes) as JSON.
  */
object VectorSubsetMain:
  def main(args: Array[String]): Unit =
    val usage = "usage: VectorSubsetMain [--output-dir <new dir>]"
    val outputDir = args.toVector match
      case Vector()                      => None
      case Vector("--output-dir", value) => Some(Paths.get(value))
      case _                             => throw IllegalArgumentException(usage)
    val config = ConfigLoader.loadOrThrow(sys.env, Paths.get("").toAbsolutePath)
    val settings = SubsetBuildSettings.fromConfig(config, outputDir)
    val result = VectorSubsetBuilder.build(settings) match
      case Left(e)  => throw IllegalStateException(s"subset build refused: $e")
      case Right(r) => r
    val expect = InProcessVectorStore.expectations(config)
    val loadStart = System.nanoTime()
    val store = VectorSubsetSnapshot
      .readLocal(result.snapshotDir, expect)
      .map(InProcessVectorStore.of(_, expect, config.retrieval.vectorLimit))
      .fold(e => throw IllegalStateException(s"snapshot reload refused: $e"), identity)
    val loadMs = (System.nanoTime() - loadStart) / 1000000
    val ka = ujson
      .read(Files.readString(settings.knownAnswerQueriesPath))("queries")
      .arr
      .toVector
      .map(q =>
        (
          q("id").str,
          VectorDocumentType.fromWireName(q("documentType").str).get,
          q("expectedEntityId").str
        )
      )
    val docIndex = expect.documentTypes.map(_.swap)
    val probes = VectorSubsetProbe
      .probe(store, ka, docIndex, 5)
      .fold(e => throw IllegalStateException(s"probe failed: $e"), identity)
    val out = ujson.Obj.from(
      result.report.value ++ Seq(
        "outputDir" -> ujson.Str(result.outputDir.toString),
        "snapshotDir" -> ujson.Str(result.snapshotDir.toString),
        "inProcessLoadMs" -> ujson.Num(loadMs.toDouble),
        "inProcessVectors" -> ujson.Num(store.snapshot.totalVectors.toDouble),
        "probes" -> probes
      )
    )
    println(ujson.write(out, indent = 2))
