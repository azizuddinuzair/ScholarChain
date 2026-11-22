package scholarchain.storage.vector

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.{ByteBuffer, ByteOrder}

import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.config.VectorIndexNames
import scholarchain.core.storage.{
  BucketRole,
  S3Layout,
  S3Location,
  SubsetFile,
  SubsetIndex,
  VectorDocumentType,
  VectorMetadataV2,
  VectorMetadataV2Contract,
  VectorSubsetContract,
  VectorSubsetManifest
}
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.Digests
import scholarchain.storage.objectstore.ObjectStore

/** What a loaded snapshot must agree with: the configured embedding model version and dimension,
  * the configured index names (each index's document type follows from its configured name), and
  * the bucket names no `textKey` may contain.
  */
final case class SnapshotExpectations(
    embeddingModelVersion: String,
    dimension: Int,
    indexes: VectorIndexNames,
    knownBuckets: Set[String]
):
  /** Configured index name -> its document type. */
  def documentTypes: Map[String, VectorDocumentType] = Map(
    indexes.researcherProfile -> VectorDocumentType.RESEARCHER_PROFILE,
    indexes.collaborationCommunity -> VectorDocumentType.COLLABORATION_COMMUNITY,
    indexes.paperAbstract -> VectorDocumentType.PAPER_ABSTRACT,
    indexes.collaborationPath -> VectorDocumentType.COLLABORATION_PATH,
    indexes.topicInstitutionSummary -> VectorDocumentType.TOPIC_INSTITUTION_SUMMARY
  )

/** The vectors of one index of a loaded snapshot, in file order. `vectors` is row-major
  * (`dimension` floats per row); `norms(i)` is the Euclidean norm of row `i`.
  */
final class SnapshotIndex(
    val index: String,
    val documentType: VectorDocumentType,
    val dimension: Int,
    val keys: Vector[String],
    val metadata: Vector[VectorMetadataV2],
    val vectors: Array[Float],
    val norms: Array[Double]
):
  val raw: Vector[Map[String, String]] = metadata.map(VectorMetadataCodec.toMapV2)
  val ordinals: Map[String, Int] = keys.zipWithIndex.toMap
  def count: Int = keys.size
  def row(i: Int): Vector[Float] =
    Vector.tabulate(dimension)(j => vectors(i * dimension + j))

/** A vector-subset-v1 snapshot loaded into memory, after every check passed. */
final case class VectorSubsetSnapshot(
    manifest: VectorSubsetManifest,
    manifestSha256: String,
    indexes: Map[String, SnapshotIndex]
):
  def totalVectors: Int = indexes.values.map(_.count).sum

/** Reading and writing vector-subset-v1 snapshots ([[VectorSubsetManifest]]).
  *
  * Reading checks, before anything is served:
  *   - the manifest validates (vector-subset-v1, at most 10,000 vectors);
  *   - its embedding model version and dimension equal the configured ones (a mismatch is refused:
  *     query vectors of another model are not comparable);
  *   - every index is a configured index of the stated document type;
  *   - every file's SHA-256 and size equal the manifest;
  *   - every metadata line is `{"key","metadata"}` with s3-vectors-metadata-v2 metadata whose
  *     vector key is the record's key, whose document type and model version are the index's and
  *     the configured ones, and whose `textKey` names the index and no known bucket;
  *   - keys are distinct across the snapshot, and the line and row counts equal the manifest.
  */
object VectorSubsetSnapshot:

  // ---- reading -----------------------------------------------------------------------------------

  /** Reads a snapshot whose manifest bytes are given and whose files are read by `readFile` (path
    * relative to the snapshot directory or prefix).
    */
  def read(
      manifestBytes: Array[Byte],
      readFile: String => Either[String, Array[Byte]],
      expect: SnapshotExpectations
  ): Either[String, VectorSubsetSnapshot] =
    val manifestSha = Digests.sha256Hex(manifestBytes)
    for
      manifest <- Wire
        .decode[VectorSubsetManifest](new String(manifestBytes, StandardCharsets.UTF_8))
        .left
        .map(es => "vector subset manifest is invalid: " + es.map(_.message).mkString("; "))
      _ <- Either.cond(
        manifest.embeddingModelVersion == expect.embeddingModelVersion,
        (),
        s"model version mismatch: the snapshot holds ${manifest.embeddingModelVersion}, the " +
          s"configured embedding model version is ${expect.embeddingModelVersion}; refused"
      )
      _ <- Either.cond(
        manifest.dimension == expect.dimension,
        (),
        s"dimension mismatch: the snapshot has ${manifest.dimension}, the configured dimension " +
          s"is ${expect.dimension}; refused"
      )
      loaded <- manifest.indexes.foldLeft[Either[String, Vector[SnapshotIndex]]](
        Right(Vector.empty)
      )((acc, ix) => acc.flatMap(done => readIndex(manifest, ix, readFile, expect).map(done :+ _)))
      keys = loaded.flatMap(_.keys)
      _ <- Either.cond(
        keys.distinct.size == keys.size,
        (),
        "a vector key appears in more than one row of the snapshot"
      )
      _ <- Either.cond(
        keys.size.toLong == manifest.totalVectors && keys.size <= VectorSubsetContract.MaxVectors,
        (),
        s"the snapshot holds ${keys.size} vectors; the manifest says ${manifest.totalVectors} " +
          s"(cap ${VectorSubsetContract.MaxVectors})"
      )
    yield VectorSubsetSnapshot(manifest, manifestSha, loaded.map(i => i.index -> i).toMap)

  private def fileChecked(
      f: SubsetFile,
      readFile: String => Either[String, Array[Byte]]
  ): Either[String, Array[Byte]] =
    readFile(f.path).flatMap { bytes =>
      if bytes.length.toLong != f.bytes then
        Left(s"${f.path}: ${bytes.length} bytes, the manifest says ${f.bytes}")
      else if Digests.sha256Hex(bytes) != f.sha256 then
        Left(s"${f.path}: SHA-256 differs from the manifest")
      else Right(bytes)
    }

  private def readIndex(
      manifest: VectorSubsetManifest,
      ix: SubsetIndex,
      readFile: String => Either[String, Array[Byte]],
      expect: SnapshotExpectations
  ): Either[String, SnapshotIndex] =
    val dim = manifest.dimension
    for
      _ <- expect.documentTypes.get(ix.index) match
        case None => Left(s"index ${ix.index} is not a configured index")
        case Some(dt) if dt != ix.documentType =>
          Left(
            s"index ${ix.index} is configured for ${dt.wireName}, not ${ix.documentType.wireName}"
          )
        case Some(_) => Right(())
      vecBytes <- fileChecked(ix.vectorsFile, readFile)
      metaBytes <- fileChecked(ix.metadataFile, readFile)
      lines = new String(metaBytes, StandardCharsets.UTF_8).split('\n').toVector.filter(_.nonEmpty)
      _ <- Either.cond(
        lines.size.toLong == ix.count && vecBytes.length.toLong == ix.count * dim * 4L,
        (),
        s"index ${ix.index}: ${lines.size} metadata lines and ${vecBytes.length / (dim * 4)} " +
          s"rows; the manifest says ${ix.count}"
      )
      parsed <- lines.zipWithIndex.foldLeft[Either[String, Vector[(String, VectorMetadataV2)]]](
        Right(Vector.empty)
      ) { case (acc, (line, i)) =>
        acc.flatMap(done => parseLine(ix, i, line, dim, expect).map(done :+ _))
      }
      floats = {
        val fb = ByteBuffer.wrap(vecBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val a = new Array[Float](fb.remaining())
        fb.get(a)
        a
      }
      _ <- Either.cond(
        floats.forall(x => !x.isNaN && !x.isInfinite),
        (),
        s"index ${ix.index}: vector values must be finite"
      )
    yield
      val norms = Array.tabulate(parsed.size) { i =>
        var s = 0.0
        var j = 0
        while j < dim do
          val x = floats(i * dim + j).toDouble
          s += x * x
          j += 1
        math.sqrt(s)
      }
      SnapshotIndex(
        ix.index,
        ix.documentType,
        dim,
        parsed.map(_._1),
        parsed.map(_._2),
        floats,
        norms
      )

  private def parseLine(
      ix: SubsetIndex,
      i: Int,
      line: String,
      dim: Int,
      expect: SnapshotExpectations
  ): Either[String, (String, VectorMetadataV2)] =
    val where = s"index ${ix.index} line $i"
    Try(ujson.read(line)).toOption match
      case Some(o: ujson.Obj) if o.value.keySet == Set("key", "metadata") =>
        (o.value("key"), o.value("metadata")) match
          case (ujson.Str(key), m: ujson.Obj) =>
            val pairs = m.value.collect { case (k, ujson.Str(v)) => k -> v }.toMap
            if pairs.size != m.value.size then Left(s"$where: metadata values must be strings")
            else
              VectorMetadataCodec.fromMapV2(pairs).left.map(e => s"$where: $e").flatMap { md =>
                val errors =
                  VectorMetadataV2Contract
                    .validateRecord(key, md, dim, expect.knownBuckets)
                    .map(_.message) ++
                    VectorMetadataV2Contract
                      .validateTextKey(md.textKey, Some(ix.index), md.textHash, expect.knownBuckets)
                      .map(_.message) ++
                    Option.when(md.documentType != ix.documentType)(
                      s"documentType ${md.documentType.wireName} is not the index's"
                    ) ++
                    Option.when(md.embeddingModelVersion != expect.embeddingModelVersion)(
                      s"model version mismatch: ${md.embeddingModelVersion}, configured " +
                        expect.embeddingModelVersion
                    )
                if errors.nonEmpty then Left(s"$where: ${errors.distinct.mkString("; ")}")
                else Right(key -> md)
              }
          case _ => Left(s"$where: key must be a string and metadata an object")
      case _ => Left(s"$where: expected a JSON object with key and metadata")

  /** Reads the snapshot in directory `dir` (manifest [[VectorSubsetContract.ManifestFileName]]). */
  def readLocal(dir: Path, expect: SnapshotExpectations): Either[String, VectorSubsetSnapshot] =
    val root = dir.toAbsolutePath.normalize
    def readFile(rel: String): Either[String, Array[Byte]] =
      val p = root.resolve(rel).normalize
      if !p.startsWith(root) || p == root then Left(s"$rel resolves outside the snapshot")
      else if !Files.isRegularFile(p) then Left(s"$rel is missing from the snapshot")
      else
        try Right(Files.readAllBytes(p))
        catch case NonFatal(e) => Left(s"$rel: ${e.getMessage}")
    readFile(VectorSubsetContract.ManifestFileName).flatMap(read(_, readFile, expect))

  /** The RAG-bucket key prefix (ending in `/`) of the snapshot whose manifest is at `manifestKey`;
    * the key must end with `/` + [[VectorSubsetContract.ManifestFileName]] and pass the
    * s3-layout-v1 key rules.
    */
  def prefixOf(manifestKey: String): Either[String, String] =
    val suffix = "/" + VectorSubsetContract.ManifestFileName
    if manifestKey == null || !manifestKey.endsWith(suffix) || manifestKey == suffix then
      Left(s"the snapshot manifest key must end with $suffix")
    else
      val errors = S3Layout.validateKey(manifestKey)
      if errors.nonEmpty then Left(errors.map(_.message).mkString("; "))
      else Right(manifestKey.dropRight(VectorSubsetContract.ManifestFileName.length))

  /** Reads the snapshot whose manifest is at RAG-bucket key `manifestKey` through `objects` (the
    * bucket comes from the store's configuration); files are siblings under the same prefix. The
    * object store also verifies each object against its recorded SHA-256.
    */
  def readObjects(
      objects: ObjectStore,
      manifestKey: String,
      expect: SnapshotExpectations
  ): Either[String, VectorSubsetSnapshot] =
    prefixOf(manifestKey).flatMap { prefix =>
      def readKey(key: String): Either[String, Array[Byte]] =
        objects.get(S3Location(BucketRole.RAG, key)).flatMap {
          case None    => Left(s"$key is absent from the RAG bucket")
          case Some(o) => Right(o.byteArray)
        }
      readKey(manifestKey).flatMap(read(_, rel => readKey(prefix + rel), expect))
    }

  // ---- writing -----------------------------------------------------------------------------------

  /** Identity fields of a manifest to write; counts, files, and hashes are filled by [[write]]. */
  final case class Header(
      sourceEmbeddingRunId: String,
      sourceEmbeddingManifestSha256: String,
      graphRunId: String,
      embeddingModelVersion: String,
      dimension: Int,
      selectionPolicyVersion: String,
      selectionConfigHash: String,
      maxVectors: Int,
      createdAt: String
  )

  /** The metadata line of one record: `{"key":..,"metadata":{..}}`, metadata keys sorted. */
  def metadataLine(r: VectorRecordV2): String =
    ujson.write(
      ujson.Obj(
        "key" -> ujson.Str(r.key),
        "metadata" -> ujson.Obj.from(
          VectorMetadataCodec
            .toMapV2(r.metadata)
            .toVector
            .sortBy(_._1)
            .map((k, v) => k -> ujson.Str(v))
        )
      )
    )

  /** Writes a snapshot into the new directory `dir` (refused when it exists): per index (sorted by
    * index name) the rows in the given order, then the manifest last. Every record must be valid v2
    * with the header's dimension and model version. Returns the manifest and its SHA-256.
    */
  def write(
      dir: Path,
      header: Header,
      byIndex: Vector[(String, VectorDocumentType, Vector[VectorRecordV2])]
  ): Either[String, (VectorSubsetManifest, String)] =
    val nonEmpty = byIndex.filter(_._3.nonEmpty).sortBy(_._1)
    val total = nonEmpty.map(_._3.size.toLong).sum
    val badDim = nonEmpty.flatMap(_._3).find(r => r.data.size != header.dimension)
    VectorSubsetContract.checkCap(total, header.maxVectors).left.map(_.message).flatMap { _ =>
      if badDim.nonEmpty then
        Left(s"vector ${badDim.get.key}: dimension is not ${header.dimension}")
      else if Files.exists(dir) then Left(s"$dir exists; a snapshot is written to a new directory")
      else
        try
          Files.createDirectories(dir.toAbsolutePath.normalize.getParent)
          Files.createDirectory(dir)
          val indexes = nonEmpty.map { (index, docType, records) =>
            val idxDir = Files.createDirectory(dir.resolve(index))
            val vec = ByteBuffer
              .allocate(records.size * header.dimension * 4)
              .order(ByteOrder.LITTLE_ENDIAN)
            records.foreach(_.data.foreach(x => vec.putFloat(x)))
            val meta = records.map(metadataLine(_) + "\n").mkString.getBytes(StandardCharsets.UTF_8)
            def put(name: String, bytes: Array[Byte]): SubsetFile =
              Files.write(idxDir.resolve(name), bytes, StandardOpenOption.CREATE_NEW)
              SubsetFile(s"$index/$name", Digests.sha256Hex(bytes), bytes.length.toLong)
            SubsetIndex(
              index,
              docType,
              records.size.toLong,
              put(VectorSubsetContract.VectorsFileName, vec.array()),
              put(VectorSubsetContract.MetadataFileName, meta)
            )
          }
          val manifest = VectorSubsetManifest(
            SchemaVersions.VectorSubset,
            header.sourceEmbeddingRunId,
            header.sourceEmbeddingManifestSha256,
            header.graphRunId,
            header.embeddingModelVersion,
            header.dimension,
            VectorSubsetContract.VectorEncoding,
            VectorMetadataV2Contract.Version,
            header.selectionPolicyVersion,
            header.selectionConfigHash,
            header.maxVectors,
            total,
            indexes,
            header.createdAt
          )
          Wire.encode(manifest).left.map(_.map(_.message).mkString("; ")).map { json =>
            val bytes = json.getBytes(StandardCharsets.UTF_8)
            Files.write(
              dir.resolve(VectorSubsetContract.ManifestFileName),
              bytes,
              StandardOpenOption.CREATE_NEW
            )
            (manifest, Digests.sha256Hex(bytes))
          }
        catch case NonFatal(e) => Left(s"writing the snapshot failed: ${e.getMessage}")
    }
