package scholarchain.storage.vector

import java.io.BufferedReader
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.{ByteBuffer, ByteOrder}
import java.util.HexFormat

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.util.Using

import scholarchain.core.config.{RetryPolicy, S3VectorsSettings}
import scholarchain.core.storage.VectorMetadataContract
import scholarchain.storage.{Digests, Retrier}

/** A file-backed [[VectorBackend]] holding each index as S3 Vectors will hold it (key, float32
  * data, s3-vectors-metadata-v1 metadata), so the Phase 8b PutVectors upload copies it one to one.
  *
  * Layout of index `<name>` under `root` (layout `local-vectors-v1`):
  *   - `<name>/index.json`: layout version, index name, dimension, and element type, written with
  *     the first vector. A directory whose descriptor names another dimension is refused.
  *   - `<name>/vectors.f32`: the vectors, `dimension` little-endian float32 values each, in ordinal
  *     order (ordinal = line number in the key index).
  *   - `<name>/metadata.jsonl`: one JSON object per vector, in ordinal order:
  *     `{"key":..,"metadata":{..}}` with the metadata keys sorted.
  *   - `<name>/keys.tsv`: the key index, one line per vector: `<key> TAB <metadata byte offset> TAB
  *     <metadata byte length> TAB <SHA-256 of the vector's bytes>`. A complete line is the commit
  *     point of its vector: vectors and metadata are written and flushed first, the key line last.
  *     Bytes past the last complete key line (an interrupted append) are uncommitted; the next
  *     append truncates them before writing and counts them in [[uncommittedBytesDiscarded]].
  *     Committed bytes are never rewritten or removed.
  *
  * Semantics under [[CheckedVectorStore]] are those of the in-memory fake: a key never changes
  * content (identical re-put Unchanged, different content Conflict, detected before any write);
  * queries are exact cosine top-K (distance `1 - cos`, ties by key) with equality filters. The
  * backend itself also refuses to append a key that already holds different content. Reads verify
  * each vector's SHA-256 against the key index. One process writes a root at a time.
  *
  * @param dimensions
  *   configured index name -> dimension (in AWS, Terraform creates the indexes; here the
  *   configuration names them).
  */
final class LocalVectorBackend(val root: Path, dimensions: Map[String, Int]) extends VectorBackend:
  import LocalVectorBackend.*

  private val absRoot = root.toAbsolutePath.normalize
  private val loaded = mutable.Map.empty[String, IndexFiles]
  private var discarded = 0L

  /** Bytes of interrupted appends truncated so far (uncommitted data only). */
  def uncommittedBytesDiscarded: Long = synchronized(discarded)

  /** Committed vectors of `index`. */
  def size(index: String): Int = synchronized(files(index).map(_.count).getOrElse(0))

  /** Committed keys of `index`, in ordinal order (no data read). */
  def keys(index: String): Vector[String] =
    synchronized(files(index).map(_.keys.toVector).getOrElse(Vector.empty))

  /** True when `key` is committed in `index` (no data read). */
  def contains(index: String, key: String): Boolean =
    synchronized(files(index).exists(_.ordinals.contains(key)))

  private final class IndexFiles(val name: String, val dim: Int):
    val dir: Path = absRoot.resolve(name)
    val vectorsFile: Path = dir.resolve("vectors.f32")
    val metadataFile: Path = dir.resolve("metadata.jsonl")
    val keysFile: Path = dir.resolve("keys.tsv")
    val descriptorFile: Path = dir.resolve("index.json")
    val keys = ArrayBuffer.empty[String]
    val ordinals = mutable.HashMap.empty[String, Int]
    val metaOffset = ArrayBuffer.empty[Long]
    val metaLength = ArrayBuffer.empty[Int]
    val vectorSha = ArrayBuffer.empty[Array[Byte]]
    var committedKeyBytes = 0L
    var committedMetaBytes = 0L
    var tailChecked = false

    def count: Int = keys.size
    def vectorBytes: Int = dim * 4

    def load(): Unit =
      if Files.isDirectory(dir) then
        if Files.isRegularFile(descriptorFile) then
          val d = ujson.read(Files.readString(descriptorFile, StandardCharsets.UTF_8))
          val onDisk = d("dimension").num.toInt
          if d("layout").str != Layout || d("index").str != name then
            throw IllegalStateException(s"$descriptorFile does not describe index $name")
          if onDisk != dim then
            throw IllegalStateException(
              s"index $name on disk has dimension $onDisk, configured dimension is $dim"
            )
        if Files.isRegularFile(keysFile) then
          val bytes = Files.readAllBytes(keysFile)
          var start = 0
          var i = 0
          while i < bytes.length do
            if bytes(i) == '\n' then
              val line = new String(bytes, start, i - start, StandardCharsets.UTF_8)
              line.split('\t') match
                case Array(k, off, len, sha) if sha.length == 64 =>
                  if ordinals.contains(k) then
                    throw IllegalStateException(s"index $name: key index repeats a key")
                  ordinals(k) = keys.size
                  keys += k
                  metaOffset += off.toLong
                  metaLength += len.toInt
                  vectorSha += HexFormat.of().parseHex(sha)
                case _ =>
                  throw IllegalStateException(s"index $name: malformed key index line ${keys.size}")
              start = i + 1
            i += 1
          committedKeyBytes = start.toLong
          committedMetaBytes =
            if keys.isEmpty then 0L else metaOffset.last + metaLength.last + 1L
          val vecSize = if Files.exists(vectorsFile) then Files.size(vectorsFile) else 0L
          val metaSize = if Files.exists(metadataFile) then Files.size(metadataFile) else 0L
          if vecSize < count.toLong * vectorBytes || metaSize < committedMetaBytes then
            throw IllegalStateException(
              s"index $name: committed vectors or metadata are missing (the store is damaged)"
            )

    /** Truncates bytes past the commit point (an interrupted append) before the first write. */
    def truncateUncommitted(): Unit =
      if !tailChecked then
        def cut(p: Path, keep: Long): Unit =
          if Files.exists(p) && Files.size(p) > keep then
            Using.resource(FileChannel.open(p, StandardOpenOption.WRITE)) { ch =>
              discarded += ch.size() - keep
              ch.truncate(keep)
              ch.force(true)
            }
        cut(keysFile, committedKeyBytes)
        cut(vectorsFile, count.toLong * vectorBytes)
        cut(metadataFile, committedMetaBytes)
        tailChecked = true

  private def files(index: String): Option[IndexFiles] =
    loaded.get(index).orElse {
      dimensions.get(index).map { d =>
        val f = IndexFiles(index, d)
        f.load()
        loaded(index) = f
        f
      }
    }

  private def configured(index: String): IndexFiles =
    files(index).getOrElse(throw IllegalArgumentException(s"index $index is not configured"))

  def dimension(index: String): Option[Int] = synchronized(files(index).map(_.dim))

  private def readAt(ch: FileChannel, position: Long, length: Int): ByteBuffer =
    val buf = ByteBuffer.allocate(length)
    while buf.hasRemaining do
      val n = ch.read(buf, position + buf.position())
      if n < 0 then throw IllegalStateException("unexpected end of file")
    buf.flip()
    buf

  private def parseMetadata(f: IndexFiles, ord: Int, line: String): Map[String, String] =
    val o = ujson.read(line).obj
    if o("key").str != f.keys(ord) then
      throw IllegalStateException(s"index ${f.name}: metadata line $ord names another key")
    o("metadata").obj.collect { case (k, ujson.Str(v)) => k -> v }.toMap

  private def readMetadata(f: IndexFiles, ch: FileChannel, ord: Int): Map[String, String] =
    val buf = readAt(ch, f.metaOffset(ord), f.metaLength(ord))
    parseMetadata(f, ord, StandardCharsets.UTF_8.decode(buf).toString)

  private def readVector(f: IndexFiles, ch: FileChannel, ord: Int): Vector[Float] =
    val buf = readAt(ch, ord.toLong * f.vectorBytes, f.vectorBytes)
    if !java.util.Arrays.equals(Digests.sha256(buf.array()), f.vectorSha(ord)) then
      throw IllegalStateException(s"index ${f.name}: vector $ord differs from its recorded SHA-256")
    val fb = buf.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    Vector.tabulate(f.dim)(fb.get)

  private def withRead[A](p: Path)(body: FileChannel => A): A =
    Using.resource(FileChannel.open(p, StandardOpenOption.READ))(body)

  def get(index: String, keys: Vector[String]): Vector[RawVector] = synchronized {
    val f = configured(index)
    val ords = keys.flatMap(f.ordinals.get)
    if ords.isEmpty then Vector.empty
    else
      withRead(f.metadataFile) { meta =>
        withRead(f.vectorsFile) { vec =>
          ords.map(o => RawVector(f.keys(o), readVector(f, vec, o), readMetadata(f, meta, o)))
        }
      }
  }

  override def getMetadata(
      index: String,
      keys: Vector[String]
  ): Vector[(String, Map[String, String])] = synchronized {
    val f = configured(index)
    val ords = keys.flatMap(f.ordinals.get)
    if ords.isEmpty then Vector.empty
    else withRead(f.metadataFile)(meta => ords.map(o => f.keys(o) -> readMetadata(f, meta, o)))
  }

  private def metadataLine(key: String, m: Map[String, String]): String =
    ujson.write(
      ujson.Obj(
        "key" -> ujson.Str(key),
        "metadata" -> ujson.Obj.from(m.toVector.sortBy(_._1).map((k, v) => k -> ujson.Str(v)))
      )
    )

  private def writeAll(ch: FileChannel, position: Long, bytes: Array[Byte]): Unit =
    val buf = ByteBuffer.wrap(bytes)
    while buf.hasRemaining do ch.write(buf, position + buf.position())

  def put(index: String, vectors: Vector[RawVector]): Unit = synchronized {
    val f = configured(index)
    val fresh = vectors.filter { v =>
      if v.data.size != f.dim then
        throw IllegalArgumentException(s"vector ${v.key}: dimension must be ${f.dim}")
      f.ordinals.get(v.key) match
        case None    => true
        case Some(_) =>
          val stored = get(index, Vector(v.key)).head
          if stored != v then
            throw IllegalStateException(
              s"vector ${v.key}: the key already holds a different vector; never overwritten"
            )
          false
    }
    if fresh.map(_.key).distinct.size != fresh.size then
      throw IllegalArgumentException("duplicate keys in one put")
    if fresh.nonEmpty then
      Files.createDirectories(f.dir)
      if !Files.exists(f.descriptorFile) then
        Files.writeString(
          f.descriptorFile,
          ujson.write(
            ujson.Obj(
              "layout" -> Layout,
              "index" -> index,
              "dimension" -> f.dim,
              "dtype" -> "float32-le",
              "metadataContract" -> VectorMetadataContract.Version
            )
          ) + "\n",
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE
        )
      f.truncateUncommitted()
      val vecBytes = ByteBuffer.allocate(fresh.size * f.vectorBytes).order(ByteOrder.LITTLE_ENDIAN)
      fresh.foreach(v => v.data.foreach(x => vecBytes.putFloat(x)))
      val metaOut = new java.io.ByteArrayOutputStream()
      val keyOut = new StringBuilder
      val newOffsets = ArrayBuffer.empty[(Long, Int, Array[Byte])]
      var metaPos = f.committedMetaBytes
      fresh.zipWithIndex.foreach { (v, i) =>
        val line = metadataLine(v.key, v.metadata).getBytes(StandardCharsets.UTF_8)
        metaOut.write(line)
        metaOut.write('\n')
        val sha = Digests.sha256(
          java.util.Arrays.copyOfRange(vecBytes.array(), i * f.vectorBytes, (i + 1) * f.vectorBytes)
        )
        newOffsets += ((metaPos, line.length, sha))
        keyOut
          .append(v.key)
          .append('\t')
          .append(metaPos)
          .append('\t')
          .append(line.length)
          .append('\t')
          .append(HexFormat.of().formatHex(sha))
          .append('\n')
        metaPos += line.length + 1L
      }
      val opts = Array(StandardOpenOption.CREATE, StandardOpenOption.WRITE)
      Using.resource(FileChannel.open(f.vectorsFile, opts*)) { ch =>
        writeAll(ch, f.count.toLong * f.vectorBytes, vecBytes.array())
        ch.force(false)
      }
      Using.resource(FileChannel.open(f.metadataFile, opts*)) { ch =>
        writeAll(ch, f.committedMetaBytes, metaOut.toByteArray)
        ch.force(false)
      }
      val keyBytes = keyOut.toString.getBytes(StandardCharsets.UTF_8)
      Using.resource(FileChannel.open(f.keysFile, opts*)) { ch =>
        writeAll(ch, f.committedKeyBytes, keyBytes)
        ch.force(false)
      }
      fresh.zip(newOffsets).foreach { case (v, (off, len, sha)) =>
        f.ordinals(v.key) = f.keys.size
        f.keys += v.key
        f.metaOffset += off
        f.metaLength += len
        f.vectorSha += sha
      }
      f.committedKeyBytes += keyBytes.length
      f.committedMetaBytes = metaPos
  }

  def query(
      index: String,
      vector: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Vector[(RawVector, Double)] = synchronized {
    val f = configured(index)
    if vector.size != f.dim then throw IllegalArgumentException(s"query dimension must be ${f.dim}")
    val unknown = filter.keySet -- VectorMetadataContract.FilterableKeys.toSet
    if unknown.nonEmpty then throw IllegalArgumentException("filter keys must be filterable")
    if f.count == 0 || topK < 1 then Vector.empty
    else
      val q = vector.toArray
      val qNorm = math.sqrt(q.map(x => x.toDouble * x).sum)
      // Worst candidate at the head: largest distance, then largest key.
      val worstFirst: Ordering[(Double, Int)] =
        Ordering.by[(Double, Int), (Double, String)](c => (c._1, f.keys(c._2)))
      val heap = mutable.PriorityQueue.empty[(Double, Int)](using worstFirst)
      val metaReader: Option[BufferedReader] =
        Option.when(filter.nonEmpty)(
          Files.newBufferedReader(f.metadataFile, StandardCharsets.UTF_8)
        )
      try
        withRead(f.vectorsFile) { ch =>
          val perChunk = math.max(1, ChunkBytes / f.vectorBytes)
          val buf =
            ByteBuffer.allocateDirect(perChunk * f.vectorBytes).order(ByteOrder.LITTLE_ENDIAN)
          var ord = 0
          while ord < f.count do
            val n = math.min(perChunk, f.count - ord)
            buf.clear()
            buf.limit(n * f.vectorBytes)
            while buf.hasRemaining do
              if ch.read(buf, ord.toLong * f.vectorBytes + buf.position()) < 0 then
                throw IllegalStateException("unexpected end of vectors file")
            var j = 0
            while j < n do
              val o = ord + j
              val keep = metaReader.forall { r =>
                val m = parseMetadata(f, o, r.readLine())
                filter.forall((k, v) => m.get(k).contains(v))
              }
              if keep then
                val base = j * f.vectorBytes
                var dot = 0.0
                var nb = 0.0
                var i = 0
                while i < f.dim do
                  val x = buf.getFloat(base + i * 4).toDouble
                  dot += q(i) * x
                  nb += x * x
                  i += 1
                val d =
                  if qNorm == 0.0 || nb == 0.0 then 1.0 else 1.0 - dot / (qNorm * math.sqrt(nb))
                val cand = (d, o)
                if heap.size < topK then heap.enqueue(cand)
                else if worstFirst.lt(cand, heap.head) then
                  heap.dequeue()
                  heap.enqueue(cand)
              j += 1
            ord += n
        }
      finally metaReader.foreach(_.close())
      val best = heap.toVector.sorted(using worstFirst)
      withRead(f.metadataFile) { meta =>
        withRead(f.vectorsFile) { vec =>
          best.map((d, o) =>
            (RawVector(f.keys(o), readVector(f, vec, o), readMetadata(f, meta, o)), d)
          )
        }
      }
  }

object LocalVectorBackend:
  /** Version of the on-disk layout described in [[LocalVectorBackend]]. */
  val Layout: String = "local-vectors-v1"

  private val ChunkBytes: Int = 8 * 1024 * 1024

  /** The [[VectorStore]] semantics over a local root: every configured index with `dimension`, the
    * configured batch size, top-K bound, and retry policy.
    */
  def store(
      root: Path,
      settings: S3VectorsSettings,
      dimension: Int,
      retry: RetryPolicy
  ): (CheckedVectorStore, LocalVectorBackend) =
    val names = settings.indexes.all
    val backend = LocalVectorBackend(root, names.map(_ -> dimension).toMap)
    (
      CheckedVectorStore(
        backend,
        Retrier.system(retry),
        names.toSet,
        settings.batchSize,
        settings.maxTopK
      ),
      backend
    )
