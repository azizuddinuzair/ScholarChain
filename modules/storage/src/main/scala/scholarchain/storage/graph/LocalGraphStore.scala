package scholarchain.storage.graph

import java.io.{BufferedInputStream, InputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.{DigestInputStream, MessageDigest}
import java.util.HexFormat

import scala.collection.mutable
import scala.util.control.NonFatal
import scala.util.hashing.MurmurHash3

import scholarchain.core.config.NeptuneSettings
import scholarchain.core.ids.NameKey
import scholarchain.core.model.{LoadTarget, PathStatus}
import scholarchain.core.storage.{
  LoadFilesManifest,
  NeptuneLabel,
  NeptuneLoadContract,
  NeptuneRelType,
  NeptuneType,
  NeptuneValue,
  Rfc4180,
  S3Layout,
  StorageContractVersions
}
import scholarchain.core.wire.Wire
import scholarchain.storage.Digests

/** What a [[LocalGraphStore]] load read and verified.
  *
  * @param nodeCounts
  *   distinct node IDs loaded per label (every label of the manifest, zero included).
  * @param relationshipCounts
  *   distinct relationship IDs loaded per type.
  * @param storedRecordBytes
  *   bytes of raw CSV records kept for the read templates (the compact representation).
  */
final case class LocalGraphLoadReport(
    graphRunId: String,
    manifestSha256: String,
    nodeCounts: Map[String, Long],
    relationshipCounts: Map[String, Long],
    nodes: Long,
    relationships: Long,
    manifestNodes: Long,
    manifestRelationships: Long,
    filesVerified: Int,
    bytesRead: Long,
    storedRecordBytes: Long,
    windowIds: Vector[String],
    loadMillis: Long
):
  def toJson: ujson.Obj = ujson.Obj(
    "graphRunId" -> graphRunId,
    "manifestSha256" -> manifestSha256,
    "nodeCounts" -> ujson.Obj.from(
      nodeCounts.toVector.sorted.map((k, v) => k -> ujson.Num(v.toDouble))
    ),
    "relationshipCounts" -> ujson.Obj.from(
      relationshipCounts.toVector.sorted.map((k, v) => k -> ujson.Num(v.toDouble))
    ),
    "nodes" -> nodes.toDouble,
    "relationships" -> relationships.toDouble,
    "manifestNodes" -> manifestNodes.toDouble,
    "manifestRelationships" -> manifestRelationships.toDouble,
    "filesVerified" -> filesVerified,
    "bytesRead" -> bytesRead.toDouble,
    "storedRecordBytes" -> storedRecordBytes.toDouble,
    "windowIds" -> ujson.Arr.from(windowIds.map(ujson.Str(_))),
    "loadMillis" -> loadMillis.toDouble
  )

/** Read-only graph backend held in memory, loaded from the Phase 7 neptune-load-v2 files (the same
  * CSV files Neptune bulk-loads, so every ID matches) and answering the same template set (T1 to
  * T9) with the same validation ([[GraphTemplates]]), limits, ordering, and T5 tie-break as
  * [[InMemoryGraphStore]] (the Neptune fake) and [[NeptuneGraphStore]].
  *
  * Compact representation: each node and relationship that a template returns is kept as its raw
  * CSV record in a few large byte arrays and parsed (typed by the file header, as the fake does)
  * only when returned. Lookups use sorted ID arrays (binary search); researchers are numbered in ID
  * order, so ID tie-breaks are integer comparisons. Per window, coauthor adjacency is a compressed
  * sparse row array sorted by joint publication count descending, then coauthor ID. The T7 rankings
  * keep the top [[GraphTemplates.HardMaxLimit]] rows per metric and window; communities map to
  * their members sorted by researcher ID. AUTHORED, PUBLISHED_IN, and HAS_TOPIC are verified and
  * counted but not kept (no template reads them).
  *
  * A load is refused (Left) when a file's size or SHA-256 differs from the load-files manifest, a
  * file's row count differs, a header differs from neptune-load-v2, a value fails its column type,
  * a Researcher `nameKeys` String is not a valid `;`-joined name-key list (core
  * `NameKey.decodeList`), a relationship endpoint is missing or has the wrong label, an ID repeats,
  * or the distinct node and relationship counts differ from the manifest totals. The store never
  * writes anything.
  *
  * Timeouts: T5 checks the configured query timeout while it searches and returns Left when it is
  * exceeded; every other template is a bounded lookup.
  */
final class LocalGraphStore private (
    settings: NeptuneSettings,
    val report: LocalGraphLoadReport,
    researchers: LocalGraphStore.NodeTable,
    metricsTable: LocalGraphStore.NodeTable,
    works: LocalGraphStore.NodeTable,
    institutionTable: LocalGraphStore.NodeTable,
    coauthorEdges: LocalGraphStore.Arena,
    affiliationEdges: LocalGraphStore.Arena,
    windowIndex: Map[String, Int],
    adjacency: Array[LocalGraphStore.Csr],
    nameIndex: java.util.HashMap[String, Array[Int]],
    metricsWindow: Array[Byte],
    metricsResearcher: Array[Int],
    communities: java.util.HashMap[String, Array[Int]],
    rankings: Map[(RankMetric, Int), Array[Int]],
    affiliations: Map[Int, Array[Int]],
    graphRunIds: Vector[String]
) extends GraphStore
    with LocalGraphStoreLike:
  import LocalGraphStore.*

  private val templates = GraphTemplates(settings)

  /** Window IDs present in the load files, sorted. */
  def windowIds: Vector[String] = report.windowIds

  /** Researcher IDs that have at least one AFFILIATED_WITH relationship, by ID (diagnostics). */
  def researchersWithInstitutions(limit: Int): Vector[String] =
    affiliations.keys.toVector.sorted.take(math.max(0, limit)).map(researchers.ids(_))

  def startBulkLoad(request: BulkLoadRequest): Either[String, String] =
    Left("the local graph backend is read-only: it is loaded from the load files at start")

  def bulkLoadStatus(loadId: String): Either[String, BulkLoadStatus] =
    Left("the local graph backend runs no load jobs")

  def researcherGraphRunIds(limit: Int): Either[String, Set[String]] =
    templates
      .researcherGraphRunIds(limit)
      .map(q => graphRunIds.take(q.param("limit").num.toInt).toSet)

  private def researcherNode(pos: Int): Either[String, GraphNode] = researchers.node(pos)

  def researcherById(researcherId: String): Either[String, Option[GraphNode]] =
    for
      q <- templates.researcherById(researcherId)
      n <- optional(researchers.find(q.param("researcherId").str))(researcherNode)
    yield n

  def researchersByNameKey(nameKey: String, limit: Int): Either[String, Vector[GraphNode]] =
    for
      q <- templates.researchersByNameKey(nameKey, limit)
      positions = Option(nameIndex.get(q.param("nameKey").str)).getOrElse(Array.emptyIntArray)
      nodes <- all(positions.take(q.param("limit").num.toInt).toVector)(researcherNode)
    yield nodes

  def metrics(researcherId: String, windowId: String): Either[String, Option[GraphNode]] =
    for
      q <- templates.metricsByResearcherAndWindow(researcherId, windowId)
      n <- optional(metricsTable.find(q.param("metricsNodeId").str))(metricsTable.node)
    yield n

  private def coauthorEdge(rec: Int): Either[String, GraphRel] =
    relAt(coauthorEdges, rec, NeptuneRelType.COAUTHORED_WITH)

  def coauthors(
      researcherId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[CoauthorHit]] =
    templates.coauthorsInWindow(researcherId, windowId, limit).flatMap { q =>
      val r = researchers.find(q.param("researcherId").str)
      windowIndex.get(q.param("windowId").str) match
        case Some(w) if r >= 0 =>
          val csr = adjacency(w)
          val from = csr.offsets(r)
          val to = math.min(csr.offsets(r + 1), from + q.param("limit").num.toInt)
          all((from until to).toVector)(k =>
            for
              c <- researcherNode(csr.neighbours(k))
              e <- coauthorEdge(csr.edges(k))
            yield CoauthorHit(c, e)
          )
        case _ => Right(Vector.empty)
    }

  def shortestPath(
      sourceId: String,
      targetId: String,
      windowId: String,
      maxDepth: Int
  ): Either[String, CoauthorPath] =
    templates.pathRequest(sourceId, targetId, windowId, maxDepth).flatMap { req =>
      val deadline = System.nanoTime() + settings.queryTimeoutMs * 1_000_000L
      val notConnected = CoauthorPath(
        req.sourceId,
        req.targetId,
        req.windowId,
        req.maxDepth,
        PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH,
        Vector.empty,
        Vector.empty,
        0,
        tieBreakExhaustive = true
      )
      val s = researchers.find(req.sourceId)
      val t = researchers.find(req.targetId)
      windowIndex.get(req.windowId) match
        case Some(w) if s >= 0 && t >= 0 =>
          bfs(adjacency(w), s, t, req, deadline).flatMap {
            case None                    => Right(notConnected)
            case Some((positions, seen)) =>
              val csr = adjacency(w)
              val hops = positions.zip(positions.tail).map { (a, b) =>
                var k = csr.offsets(a)
                while k < csr.offsets(a + 1) && csr.neighbours(k) != b do k += 1
                coauthorEdge(csr.edges(k))
              }
              all(hops)(identity).map(edges =>
                CoauthorPath(
                  req.sourceId,
                  req.targetId,
                  req.windowId,
                  req.maxDepth,
                  PathStatus.CONNECTED,
                  positions.map(researchers.ids(_)),
                  edges,
                  seen.toInt,
                  tieBreakExhaustive = seen < req.candidateCap
                )
              )
          }
        case _ => Right(notConnected)
    }

  /** Bounded breadth-first search with the smallest-ID parent rule (researcher positions are in ID
    * order) and the number of shortest paths, capped at the candidate cap. Some((path positions,
    * shortest paths seen)) when the target is reached within `maxDepth`.
    */
  private def bfs(
      csr: Csr,
      s: Int,
      t: Int,
      req: PathRequest,
      deadline: Long
  ): Either[String, Option[(Vector[Int], Long)]] =
    val n = researchers.size
    val cap = req.candidateCap.toLong
    val dist = Array.fill(n)(-1)
    val parent = new Array[Int](n)
    val sigma = new Array[Long](n)
    dist(s) = 0
    sigma(s) = 1L
    var frontier = Array(s)
    var depth = 0
    var timedOut = false
    while frontier.nonEmpty && dist(t) < 0 && depth < req.maxDepth && !timedOut do
      depth += 1
      val next = IntBuf()
      var i = 0
      while i < frontier.length && !timedOut do
        val u = frontier(i)
        if System.nanoTime() > deadline then timedOut = true
        var k = csr.offsets(u)
        val end = csr.offsets(u + 1)
        while k < end do
          val v = csr.neighbours(k)
          if dist(v) < 0 then
            dist(v) = depth
            parent(v) = u
            sigma(v) = math.min(cap, sigma(u))
            next += v
          else if dist(v) == depth then
            if u < parent(v) then parent(v) = u
            sigma(v) = math.min(cap, sigma(v) + sigma(u))
          k += 1
        i += 1
      frontier = next.result()
      java.util.Arrays.sort(frontier)
    if timedOut then
      Left(
        GraphError(
          TemplateId.T5_SHORTEST_PATH.toString,
          GraphErrorClass.TIMEOUT,
          s"the search exceeded the query timeout of ${settings.queryTimeoutMs} ms"
        ).render
      )
    else if dist(t) < 0 then Right(None)
    else
      val path = mutable.ArrayBuffer(t)
      while path.last != s do path += parent(path.last)
      Right(Some((path.reverse.toVector, sigma(t))))

  private def withMetrics(rec: Int): Either[String, ResearcherWithMetrics] =
    for
      r <- researcherNode(metricsResearcher(rec))
      m <- metricsTable.nodeAtRecord(rec)
    yield ResearcherWithMetrics(r, m)

  def communityMembers(
      communityId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[ResearcherWithMetrics]] =
    templates.communityMembers(communityId, windowId, limit).flatMap { q =>
      val members =
        Option(communities.get(q.param("communityId").str)).getOrElse(Array.emptyIntArray)
      windowIndex.get(q.param("windowId").str) match
        case None    => Right(Vector.empty)
        case Some(w) =>
          all(
            members.iterator
              .filter(rec => metricsWindow(rec) == w)
              .take(q.param("limit").num.toInt)
              .toVector
          )(withMetrics)
    }

  def topResearchers(
      metric: RankMetric,
      windowId: String,
      limit: Int
  ): Either[String, Vector[RankedResearcher]] =
    templates.topResearchers(metric, windowId, limit).flatMap { q =>
      val ranked = windowIndex
        .get(q.param("windowId").str)
        .flatMap(w => rankings.get((metric, w)))
        .getOrElse(Array.emptyIntArray)
        .take(q.param("limit").num.toInt)
        .toVector
      all(ranked.zipWithIndex) { (rec, i) =>
        withMetrics(rec).flatMap(rm =>
          rm.metrics.properties
            .get(metric.property)
            .toRight(s"T7: ${rm.metrics.id} has no ${metric.property}")
            .map(v => RankedResearcher(i + 1, v, rm.researcher, rm.metrics))
        )
      }
    }

  def workById(workId: String): Either[String, Option[GraphNode]] =
    for
      q <- templates.workById(workId)
      n <- optional(works.find(q.param("workId").str))(works.node)
    yield n

  def institutions(researcherId: String, limit: Int): Either[String, Vector[InstitutionHit]] =
    templates.institutionsOfResearcher(researcherId, limit).flatMap { q =>
      val r = researchers.find(q.param("researcherId").str)
      val recs =
        if r < 0 then Array.emptyIntArray else affiliations.getOrElse(r, Array.emptyIntArray)
      all(recs.take(q.param("limit").num.toInt).toVector) { rec =>
        relAt(affiliationEdges, rec, NeptuneRelType.AFFILIATED_WITH).flatMap(e =>
          optional(institutionTable.find(e.endId))(institutionTable.node).flatMap(
            _.map(InstitutionHit(_, e)).toRight(s"T9: institution ${e.endId} missing")
          )
        )
      }
    }

object LocalGraphStore:
  private val Hex = HexFormat.of()

  // ---- compact building blocks -------------------------------------------------------------------

  /** A growable Int array. */
  private[graph] final class IntBuf(initial: Int = 16):
    private var a = new Array[Int](math.max(1, initial))
    private var n = 0
    def size: Int = n
    def +=(x: Int): Unit =
      if n == a.length then a = java.util.Arrays.copyOf(a, a.length * 2)
      a(n) = x
      n += 1
    def apply(i: Int): Int = a(i)
    def result(): Array[Int] = java.util.Arrays.copyOf(a, n)

  /** Raw records in a few large byte arrays: record `i` is `length(i)` bytes at `offset(i)` of
    * chunk `chunk(i)`. Records never span chunks.
    */
  private[graph] final class Arena(
      chunks: Array[Array[Byte]],
      chunk: Array[Int],
      offset: Array[Int],
      length: Array[Int]
  ):
    def size: Int = length.length
    def text(i: Int): String =
      String(chunks(chunk(i)), offset(i), length(i), StandardCharsets.UTF_8)
    def bytes: Long = chunks.iterator.map(_.length.toLong).sum

  private final class ArenaBuilder:
    private val MaxChunk = 1 << 25
    private val chunks = mutable.ArrayBuffer.empty[Array[Byte]]
    private var current = new Array[Byte](1 << 12)
    private var pos = 0
    private val chunk = IntBuf()
    private val offset = IntBuf()
    private val length = IntBuf()
    chunks += current

    def size: Int = length.size

    def add(src: Array[Byte], len: Int): Int =
      if pos + len > current.length then
        chunks(chunks.size - 1) = java.util.Arrays.copyOf(current, pos)
        current = new Array[Byte](math.max(len, math.min(MaxChunk, current.length * 2)))
        pos = 0
        chunks += current
      System.arraycopy(src, 0, current, pos, len)
      chunk += chunks.size - 1
      offset += pos
      length += len
      pos += len
      length.size - 1

    def freeze(): Arena =
      chunks(chunks.size - 1) = java.util.Arrays.copyOf(current, pos)
      Arena(chunks.toArray, chunk.result(), offset.result(), length.result())

  /** Compressed sparse row adjacency of one window: the coauthors of researcher position `r` are
    * `neighbours(offsets(r) until offsets(r + 1))` with their edge records in `edges`.
    */
  private[graph] final case class Csr(
      offsets: Array[Int],
      neighbours: Array[Int],
      edges: Array[Int]
  )

  /** Typed columns of a file header (after the fixed columns). */
  private type Columns = Vector[(String, NeptuneType)]

  /** One node label: IDs sorted ascending; `records(pos)` is the arena record of `ids(pos)`. */
  private[graph] final class NodeTable(
      val label: NeptuneLabel,
      val ids: Array[String],
      records: Array[Int],
      arena: Arena,
      columns: Columns
  ):
    def size: Int = ids.length

    /** Position of `id` in ID order, or -1. */
    def find(id: String): Int =
      val i = java.util.Arrays.binarySearch(ids.asInstanceOf[Array[AnyRef]], id)
      if i >= 0 then i else -1

    def node(pos: Int): Either[String, GraphNode] = nodeAtRecord(records(pos))

    def nodeAtRecord(rec: Int): Either[String, GraphNode] =
      parseRecord(arena.text(rec)).flatMap { fields =>
        typed(columns, fields.drop(2)).map(props => GraphNode(fields(0), fields(1), props))
      }

  private def relAt(arena: Arena, rec: Int, t: NeptuneRelType): Either[String, GraphRel] =
    parseRecord(arena.text(rec)).flatMap { fields =>
      typed(RelColumns(t), fields.drop(4)).map(props =>
        GraphRel(fields(0), fields(3), fields(1), fields(2), props)
      )
    }

  private def parseRecord(text: String): Either[String, Vector[String]] =
    Rfc4180.parse(text).flatMap {
      case Vector(fields) => Right(fields)
      case other          => Left(s"expected one CSV record, found ${other.size}")
    }

  private def columnsOf(headers: Vector[String]): Columns =
    headers.map(h => GraphValues.parseHeader(h).fold(e => throw IllegalStateException(e), identity))

  /** Property columns of every label and relationship type (neptune-load-v2), parsed once. */
  private val NodeColumns: Map[NeptuneLabel, Columns] =
    NeptuneLabel.values.map(l => l -> columnsOf(NeptuneLoadContract.nodeHeader(l).drop(2))).toMap
  private val RelColumns: Map[NeptuneRelType, Columns] =
    NeptuneRelType.values.map(t => t -> columnsOf(NeptuneLoadContract.relHeader(t).drop(4))).toMap

  /** A growable Double array. */
  private final class DoubleBuf:
    private var a = new Array[Double](16)
    private var n = 0
    def +=(x: Double): Unit =
      if n == a.length then a = java.util.Arrays.copyOf(a, a.length * 2)
      a(n) = x
      n += 1
    def result(): Array[Double] = java.util.Arrays.copyOf(a, n)

  /** Typed properties of one record (absent values dropped), as the fake parses them. */
  private def typed(
      columns: Columns,
      values: Vector[String]
  ): Either[String, Map[String, NeptuneValue]] =
    if values.size != columns.size then
      Left(s"${values.size} property fields, header has ${columns.size}")
    else
      var out = Map.empty[String, NeptuneValue]
      var error: Option[String] = None
      var i = 0
      while error.isEmpty && i < columns.size do
        val (name, tpe) = columns(i)
        GraphValues.fromCsv(tpe, values(i)) match
          case Left(e)        => error = Some(s"$name: $e")
          case Right(Some(v)) => out = out.updated(name, v)
          case Right(None)    => ()
        i += 1
      error.toLeft(out)

  private def optional[A](pos: Int)(f: Int => Either[String, A]): Either[String, Option[A]] =
    if pos < 0 then Right(None) else f(pos).map(Some(_))

  private def all[X, A](xs: Vector[X])(f: X => Either[String, A]): Either[String, Vector[A]] =
    val out = Vector.newBuilder[A]
    var error: Option[String] = None
    val it = xs.iterator
    while error.isEmpty && it.hasNext do
      f(it.next()) match
        case Left(e)  => error = Some(e)
        case Right(a) => out += a
    error.toLeft(out.result())

  // ---- streaming record reader -----------------------------------------------------------------

  /** Splits a UTF-8 CSV stream into raw records: a record ends at LF outside quotes (a CR right
    * before it is dropped); quote state toggles on every `"`, which is exact for RFC 4180 because a
    * doubled quote toggles twice. Each record is then parsed strictly by [[Rfc4180.parse]].
    */
  private final class RecordReader(in: InputStream):
    private val buf = new Array[Byte](1 << 16)
    private var len = 0
    private var p = 0
    var record: Array[Byte] = new Array[Byte](1024)
    var recordLength: Int = 0

    private def append(b: Byte): Unit =
      if recordLength == record.length then
        record = java.util.Arrays.copyOf(record, record.length * 2)
      record(recordLength) = b
      recordLength += 1

    /** Reads the next record; false at end of input with nothing read. */
    def next(): Boolean =
      recordLength = 0
      var inQuotes = false
      var any = false
      var done = false
      var eof = false
      var terminated = false
      while !done do
        if p == len then
          len = in.read(buf)
          p = 0
          if len <= 0 then
            len = 0
            eof = true
            done = true
        if !done then
          val b = buf(p)
          p += 1
          any = true
          if b == '"' then inQuotes = !inQuotes
          if b == '\n' && !inQuotes then
            terminated = true
            done = true
          else append(b)
      if terminated && recordLength > 0 && record(recordLength - 1) == '\r' then recordLength -= 1
      any && !(eof && recordLength == 0 && !terminated)

    def text: String = String(record, 0, recordLength, StandardCharsets.UTF_8)

  // ---- loading -----------------------------------------------------------------------------------

  /** A failed load: the reason and at most [[GraphStore.MaxErrorSamples]] samples. */
  private final class LoadFailure(message: String) extends RuntimeException(message)

  private final class Errors:
    var count = 0L
    val samples: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
    def add(msg: String): Unit =
      count += 1
      if samples.size < GraphStore.MaxErrorSamples then samples += msg
    def failIfAny(where: String): Unit =
      if count > 0 then
        throw LoadFailure(s"$where: $count error(s); first: ${samples.mkString(" | ")}")

  /** The load-files directory of a graph run under the load output root. */
  def runDirectory(loadOutputRoot: Path, graphRunId: String): Either[String, Path] =
    S3Layout
      .runHex(graphRunId)
      .left
      .map(_.map(_.message).mkString("; "))
      .map(hex => loadOutputRoot.resolve(s"run=$hex"))

  /** Loads the neptune-load-v2 files of `graphRunId` from `<loadOutputRoot>/run=<hex>/` as listed
    * by its load-files-manifest.json (verified against `expectedManifestSha256` when given).
    * Refused (Left) on any check failure listed in the class documentation.
    */
  def load(
      loadOutputRoot: Path,
      graphRunId: String,
      settings: NeptuneSettings,
      expectedManifestSha256: Option[String]
  ): Either[String, LocalGraphStore] =
    try
      val _ = GraphTemplates(settings) // the same bounds the templates enforce
      Right(Loader(loadOutputRoot, graphRunId, settings, expectedManifestSha256).run())
    catch
      case e: LoadFailure => Left(e.getMessage)
      case NonFatal(e)    =>
        Left(s"local graph load failed: ${e.getClass.getSimpleName}: ${e.getMessage}")

  private final class NodeBuilder(val label: NeptuneLabel):
    val arena = ArenaBuilder()
    val ids: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty

  /** A growable Long array. */
  private final class LongBuf:
    private var a = new Array[Long](16)
    private var n = 0
    def +=(x: Long): Unit =
      if n == a.length then a = java.util.Arrays.copyOf(a, a.length * 2)
      a(n) = x
      n += 1
    def result(): Array[Long] = java.util.Arrays.copyOf(a, n)

  private final class Loader(
      root: Path,
      graphRunId: String,
      settings: NeptuneSettings,
      expectedSha: Option[String]
  ):
    private val started = System.nanoTime()
    private val errors = Errors()
    private var bytesRead = 0L
    private var filesVerified = 0

    private def fail(msg: String): Nothing = throw LoadFailure(msg)

    // node builders, label-specific extracted fields (indexed by arena record)
    private val nodeBuilders: Map[NeptuneLabel, NodeBuilder] =
      NeptuneLabel.values.map(l => l -> NodeBuilder(l)).toMap
    private val researcherNameKeys = mutable.ArrayBuffer.empty[Vector[String]]
    private val researcherRunIds = mutable.TreeSet.empty[String]
    private val windowIds = mutable.TreeSet.empty[String]
    private val metricsWindowId = mutable.ArrayBuffer.empty[String]
    private val metricsCommunity = mutable.ArrayBuffer.empty[String]
    private val metricValues: Map[RankMetric, DoubleBuf] =
      RankMetric.values.map(m => m -> DoubleBuf()).toMap

    def run(): LocalGraphStore =
      val runDir = runDirectory(root, graphRunId).fold(fail, identity).toAbsolutePath.normalize
      val manifestPath = runDir.resolve("load-files-manifest.json")
      if !Files.isRegularFile(manifestPath) then fail(s"$manifestPath does not exist")
      val manifestSha = Digests.fileSha256Hex(manifestPath)._1
      expectedSha.foreach(e =>
        if e != manifestSha then
          fail(s"$manifestPath has SHA-256 $manifestSha, expected $e (another load-files manifest)")
      )
      val manifest = Wire
        .decode[LoadFilesManifest](Files.readString(manifestPath))
        .fold(es => fail(s"$manifestPath: ${es.map(_.message).mkString("; ")}"), identity)
      if manifest.graphRunId != graphRunId then
        fail(s"$manifestPath names graph run ${manifest.graphRunId}, not $graphRunId")
      val graphFiles = manifest.files.filter(_.target == LoadTarget.NEPTUNE).sortBy(_.path)
      val nodeEntries = graphFiles.filter(f => NeptuneLabel.values.exists(_.toString == f.element))
      val relEntries = graphFiles.filter(f => NeptuneRelType.values.exists(_.toString == f.element))
      val realRoot = root.toAbsolutePath.normalize
      def fileOf(path: String): Path =
        val p = realRoot.resolve(path).normalize
        if !p.startsWith(runDir) then fail(s"manifest path $path leaves $runDir")
        if !Files.isRegularFile(p) then fail(s"$p does not exist")
        p

      // ---- nodes ----
      nodeEntries.foreach { f =>
        val label = NeptuneLabel.valueOf(f.element)
        readFile(
          fileOf(f.path),
          f.sha256,
          f.bytes,
          f.rowCount,
          NeptuneLoadContract.nodeHeader(label)
        ) { (raw, len, fields) =>
          addNode(label, raw, len, fields)
        }
      }
      val tables = NeptuneLabel.values.map(l => l -> finishNodes(nodeBuilders(l))).toMap
      checkGlobalNodeIds(tables)
      val researchers = tables(NeptuneLabel.Researcher)
      val metrics = tables(NeptuneLabel.ResearcherMetrics)

      // ---- relationships ----
      // Windows come from metrics nodes and coauthor edges; provisional slots, sorted at the end.
      val windowSlots = mutable.LinkedHashMap.empty[String, Int]
      def slot(w: String): Int = windowSlots.getOrElseUpdate(w, windowSlots.size)
      windowIds.foreach(slot)
      val relIdHashes = LongBuf()
      val relCounts = mutable.Map.empty[String, Long].withDefaultValue(0L)
      val coauthorArena = ArenaBuilder()
      val coStart = IntBuf()
      val coEnd = IntBuf()
      val coWindow = IntBuf()
      val coJoint = IntBuf()
      val affArena = ArenaBuilder()
      val affStart = IntBuf()
      val affEnd = IntBuf()
      // Researcher position of each metrics record, from HAS_METRICS (-1: no researcher joins it).
      val metricsResearcherByRec = Array.fill(metrics.size)(-1)

      def endpoint(t: NeptuneRelType, which: String, id: String, label: NeptuneLabel): Int =
        val pos = tables(label).find(id)
        if pos < 0 then
          val elsewhere = tables.values.exists(_.find(id) >= 0)
          errors.add(
            if elsewhere then s"$t $which $id is not a ${label} node"
            else s"$t $which $id: start or end node is missing"
          )
        pos

      relEntries.foreach { f =>
        val t = NeptuneRelType.valueOf(f.element)
        readFile(fileOf(f.path), f.sha256, f.bytes, f.rowCount, NeptuneLoadContract.relHeader(t)) {
          (raw, len, fields) =>
            if fields(3) != t.toString then
              errors.add(s"${f.path}: :TYPE ${fields(3)} in a $t file")
            else if fields(0).isEmpty then errors.add(s"${f.path}: empty :ID")
            else
              val s = endpoint(t, ":START_ID", fields(1), t.start)
              val e = endpoint(t, ":END_ID", fields(2), t.end)
              val props = typed(RelColumns(t), fields.drop(4))
              props match
                case Left(err)                    => errors.add(s"${f.path} ${fields(0)}: $err")
                case Right(p) if s >= 0 && e >= 0 =>
                  relIdHashes += idHash(fields(0))
                  relCounts(t.toString) += 1
                  t match
                    case NeptuneRelType.COAUTHORED_WITH =>
                      if s == e then errors.add(s"${fields(0)}: self coauthorship")
                      val w = p.get("windowId").collect { case NeptuneValue.Str(x) => x }
                      w.filter(_.nonEmpty).map(slot) match
                        case None     => errors.add(s"${fields(0)}: no windowId")
                        case Some(wi) =>
                          val joint = p.get("jointPublicationCount").collect {
                            case NeptuneValue.LongV(x) if x >= 0 && x <= Int.MaxValue => x.toInt
                          }
                          joint match
                            case None =>
                              errors.add(s"${fields(0)}: jointPublicationCount out of range")
                            case Some(j) =>
                              coauthorArena.add(raw, len)
                              coStart += s
                              coEnd += e
                              coWindow += wi
                              coJoint += j
                    case NeptuneRelType.AFFILIATED_WITH =>
                      affArena.add(raw, len)
                      affStart += s
                      affEnd += e
                    case NeptuneRelType.HAS_METRICS =>
                      val rec = metrics.recordOf(e)
                      if metricsResearcherByRec(rec) >= 0 && metricsResearcherByRec(rec) != s then
                        errors.add(s"${fields(2)} has metrics edges from two researchers")
                      metricsResearcherByRec(rec) = s
                    case _ => ()
                case Right(_) => ()
        }
      }

      // ---- distinct relationship IDs and counts ----
      val hashes = relIdHashes.result()
      java.util.Arrays.sort(hashes)
      var dups = 0
      var i = 1
      while i < hashes.length do
        if hashes(i) == hashes(i - 1) then dups += 1
        i += 1
      if dups > 0 then
        fail(s"$dups relationship ID(s) repeat (64-bit ID hash; a repeat refuses the load)")
      val nodeCounts = NeptuneLabel.values.map(l => l.toString -> tables(l).size.toLong).toMap
      val relationshipCounts =
        NeptuneRelType.values.map(t => t.toString -> relCounts(t.toString)).toMap
      val manifestNodes = nodeEntries.map(_.rowCount).sum
      val manifestRels = relEntries.map(_.rowCount).sum
      val perElement = graphFiles.groupMapReduce(_.element)(_.rowCount)(_ + _)
      val mismatches = perElement.toVector.sorted.collect {
        case (el, n) if nodeCounts.getOrElse(el, relationshipCounts.getOrElse(el, -1L)) != n =>
          s"$el: loaded ${nodeCounts.getOrElse(el, relationshipCounts.getOrElse(el, -1L))}, manifest $n"
      }
      val nodes = nodeCounts.values.sum
      val rels = relationshipCounts.values.sum
      if mismatches.nonEmpty || nodes != manifestNodes || rels != manifestRels then
        fail(
          s"load counts differ from the load-files manifest: nodes $nodes vs $manifestNodes, " +
            s"relationships $rels vs $manifestRels; ${mismatches.mkString("; ")}"
        )

      // ---- read indexes ----
      val coauthors = coauthorArena.freeze()
      val windowsVector = windowSlots.keys.toVector.sorted
      if windowsVector.size > Byte.MaxValue then
        fail(s"${windowsVector.size} windows (at most 127)")
      val windowIndex = windowsVector.zipWithIndex.toMap
      val remap = new Array[Int](windowSlots.size)
      windowSlots.foreach((w, provisional) => remap(provisional) = windowIndex(w))
      val adjacency = buildAdjacency(
        researchers.size,
        windowsVector.size,
        coStart.result(),
        coEnd.result(),
        coWindow.result().map(remap(_)),
        coJoint.result()
      )
      val nameIdx = buildNameIndex(researchers)
      val metricsWindowArr = metricsWindowId.iterator.map(w => windowIndex(w).toByte).toArray
      metricsWindowId.clear()
      val communities = buildCommunities(researchers, metricsResearcherByRec)
      val rankings = buildRankings(windowsVector.size, metricsWindowArr, metricsResearcherByRec)
      val affiliations = affArena.freeze()
      val aff = buildAffiliations(
        affiliations,
        affStart.result(),
        affEnd.result(),
        tables(NeptuneLabel.Institution)
      )
      val report = LocalGraphLoadReport(
        graphRunId,
        manifestSha,
        nodeCounts,
        relationshipCounts,
        nodes,
        rels,
        manifestNodes,
        manifestRels,
        filesVerified,
        bytesRead,
        tables.values.map(_.arenaBytes).sum + coauthors.bytes + affiliations.bytes,
        windowsVector,
        (System.nanoTime() - started) / 1_000_000L
      )
      LocalGraphStore(
        settings,
        report,
        researchers.table,
        metrics.table,
        tables(NeptuneLabel.Work).table,
        tables(NeptuneLabel.Institution).table,
        coauthors,
        affiliations,
        windowIndex,
        adjacency,
        nameIdx,
        metricsWindowArr,
        metricsResearcherByRec,
        communities,
        rankings,
        aff,
        researcherRunIds.toVector
      )

    /** Streams one file: verifies size, SHA-256, header, and row count; `row` gets the raw record
      * and its fields for every data record.
      */
    private def readFile(
        path: Path,
        sha256: String,
        bytes: Long,
        rowCount: Long,
        expectedHeader: Vector[String]
    )(row: (Array[Byte], Int, Vector[String]) => Unit): Unit =
      val md = MessageDigest.getInstance("SHA-256")
      val counting = CountingStream(Files.newInputStream(path))
      val in = DigestInputStream(BufferedInputStream(counting, 1 << 16), md)
      var rows = 0L
      try
        val reader = RecordReader(in)
        if !reader.next() then fail(s"$path: no header")
        val header = parseRecord(reader.text).fold(e => fail(s"$path header: $e"), identity)
        if header != expectedHeader then
          fail(
            s"$path: header ${header.mkString(",")} differs from ${StorageContractVersions.NeptuneLoad}"
          )
        while reader.next() do
          rows += 1
          parseRecord(reader.text) match
            case Left(e) => errors.add(s"$path record $rows: $e")
            case Right(fields) if fields.size != header.size =>
              errors.add(s"$path record $rows: ${fields.size} fields, header has ${header.size}")
            case Right(fields) => row(reader.record, reader.recordLength, fields)
      finally in.close()
      val sha = Hex.formatHex(md.digest())
      bytesRead += counting.count
      if counting.count != bytes then fail(s"$path: ${counting.count} bytes, manifest $bytes")
      if sha != sha256 then fail(s"$path: SHA-256 $sha, manifest $sha256")
      if rows != rowCount then fail(s"$path: $rows rows, manifest $rowCount")
      errors.failIfAny(path.toString)
      filesVerified += 1

    private def addNode(
        label: NeptuneLabel,
        raw: Array[Byte],
        len: Int,
        fields: Vector[String]
    ): Unit =
      val b = nodeBuilders(label)
      if fields(1) != label.toString then
        errors.add(s"${fields(0)}: :LABEL ${fields(1)} in a $label file")
      else if fields(0).isEmpty then errors.add(s"$label: empty :ID")
      else
        typed(NodeColumns(label), fields.drop(2)) match
          case Left(e)      => errors.add(s"${fields(0)}: $e")
          case Right(props) =>
            b.arena.add(raw, len)
            b.ids += fields(0)
            label match
              case NeptuneLabel.Researcher =>
                // neptune-load-v2: one ';'-joined String, decoded by core NameKey.decodeList.
                researcherNameKeys += (props.get("nameKeys") match
                  case Some(NeptuneValue.Str(x)) =>
                    NameKey.decodeList(x) match
                      case Right(keys) => keys
                      case Left(e)     =>
                        errors.add(s"${fields(0)}: nameKeys: $e")
                        Vector.empty
                  case _ => Vector.empty)
                props.get("graphRunId").collect { case NeptuneValue.Str(x) =>
                  researcherRunIds += x
                }
              case NeptuneLabel.ResearcherMetrics =>
                val w =
                  props.get("windowId").collect { case NeptuneValue.Str(x) => x }.getOrElse("")
                if w.isEmpty then errors.add(s"${fields(0)}: no windowId")
                windowIds += w
                metricsWindowId += w
                metricsCommunity += props
                  .get("communityId")
                  .collect { case NeptuneValue.Str(x) => x }
                  .orNull
                RankMetric.values.foreach { m =>
                  metricValues(m) += props
                    .get(m.property)
                    .flatMap(GraphValues.numeric)
                    .getOrElse(Double.NaN)
                }
              case _ => ()

    private final class Finished(val table: NodeTable, val arenaBytes: Long, posToRec: Array[Int]):
      def find(id: String): Int = table.find(id)
      def size: Int = table.size
      def recordOf(pos: Int): Int = posToRec(pos)

    private def finishNodes(b: NodeBuilder): Finished =
      val arena = b.arena.freeze()
      val ids = b.ids.toArray
      b.ids.clear()
      val order = (0 until ids.length).toArray
      val boxed = order.map(Integer.valueOf)
      java.util.Arrays
        .sort(boxed, (x: Integer, y: Integer) => ids(x.intValue).compareTo(ids(y.intValue)))
      val posToRec = boxed.map(_.intValue)
      val sorted = posToRec.map(ids(_))
      var i = 1
      while i < sorted.length do
        if sorted(i) == sorted(i - 1) then errors.add(s"${b.label} node ID ${sorted(i)} repeats")
        i += 1
      errors.failIfAny(s"${b.label} nodes")
      Finished(
        NodeTable(b.label, sorted, posToRec, arena, NodeColumns(b.label)),
        arena.bytes,
        posToRec
      )

    private def checkGlobalNodeIds(tables: Map[NeptuneLabel, Finished]): Unit =
      val labels = NeptuneLabel.values.toVector
      for
        (a, ia) <- labels.zipWithIndex
        b <- labels.drop(ia + 1)
      do
        val (small, large) =
          if tables(a).size <= tables(b).size then (tables(a), tables(b))
          else (tables(b), tables(a))
        small.table.ids.foreach(id =>
          if large.find(id) >= 0 then errors.add(s"node ID $id has two labels")
        )
      errors.failIfAny("node IDs")

    private def buildAdjacency(
        n: Int,
        windows: Int,
        start: Array[Int],
        end: Array[Int],
        window: Array[Int],
        joint: Array[Int]
    ): Array[Csr] =
      Array.tabulate(windows) { w =>
        val degree = new Array[Int](n + 1)
        var e = 0
        while e < start.length do
          if window(e) == w then
            degree(start(e)) += 1
            degree(end(e)) += 1
          e += 1
        val offsets = new Array[Int](n + 1)
        var r = 0
        while r < n do
          offsets(r + 1) = offsets(r) + degree(r)
          r += 1
        val fill = java.util.Arrays.copyOf(offsets, n)
        val neighbours = new Array[Int](offsets(n))
        val edges = new Array[Int](offsets(n))
        e = 0
        while e < start.length do
          if window(e) == w then
            val (a, b) = (start(e), end(e))
            neighbours(fill(a)) = b
            edges(fill(a)) = e
            fill(a) += 1
            neighbours(fill(b)) = a
            edges(fill(b)) = e
            fill(b) += 1
          e += 1
        // T4 order: joint publication count descending, then coauthor ID (position) ascending.
        r = 0
        while r < n do
          val from = offsets(r)
          val to = offsets(r + 1)
          if to - from > 1 then
            val idx = (from until to).toArray.map(Integer.valueOf)
            java.util.Arrays.sort(
              idx,
              (x: Integer, y: Integer) =>
                val c = Integer.compare(joint(edges(y.intValue)), joint(edges(x.intValue)))
                if c != 0 then c
                else
                  val c2 = Integer.compare(neighbours(x.intValue), neighbours(y.intValue))
                  if c2 != 0 then c2 else Integer.compare(edges(x.intValue), edges(y.intValue))
            )
            val nb = idx.map(k => neighbours(k.intValue))
            val ed = idx.map(k => edges(k.intValue))
            System.arraycopy(nb, 0, neighbours, from, nb.length)
            System.arraycopy(ed, 0, edges, from, ed.length)
          r += 1
        Csr(offsets, neighbours, edges)
      }

    private def buildNameIndex(researchers: Finished): java.util.HashMap[String, Array[Int]] =
      val byKey = java.util.HashMap[String, IntBuf]()
      // Positions ascend, so every list is in researcher ID order.
      var pos = 0
      while pos < researchers.size do
        researcherNameKeys(researchers.recordOf(pos)).distinct.foreach { k =>
          var buf = byKey.get(k)
          if buf == null then
            buf = IntBuf(1)
            byKey.put(k, buf)
          buf += pos
        }
        pos += 1
      researcherNameKeys.clear()
      val out = java.util.HashMap[String, Array[Int]](byKey.size * 2)
      byKey.forEach((k, v) => out.put(k, v.result()))
      out

    private def buildCommunities(
        researchers: Finished,
        researcherOf: Array[Int]
    ): java.util.HashMap[String, Array[Int]] =
      val byCommunity = java.util.HashMap[String, IntBuf]()
      var rec = 0
      while rec < researcherOf.length do
        val c = metricsCommunity(rec)
        if c != null && researcherOf(rec) >= 0 then
          var buf = byCommunity.get(c)
          if buf == null then
            buf = IntBuf(2)
            byCommunity.put(c, buf)
          buf += rec
        rec += 1
      metricsCommunity.clear()
      val out = java.util.HashMap[String, Array[Int]](byCommunity.size * 2)
      byCommunity.forEach { (c, buf) =>
        val recs = buf.result().map(Integer.valueOf)
        java.util.Arrays.sort(
          recs,
          (x: Integer, y: Integer) =>
            Integer.compare(researcherOf(x.intValue), researcherOf(y.intValue))
        )
        out.put(c, recs.map(_.intValue))
      }
      out

    private def buildRankings(
        windows: Int,
        windowOf: Array[Byte],
        researcherOf: Array[Int]
    ): Map[(RankMetric, Int), Array[Int]] =
      val keep = GraphTemplates.HardMaxLimit
      val valuesOf = metricValues.map((m, b) => m -> b.result())
      val out = for
        m <- RankMetric.values.toVector
        values = valuesOf(m)
        w <- 0 until windows
      yield
        val recs = (0 until researcherOf.length).iterator
          .filter(r => windowOf(r) == w && researcherOf(r) >= 0 && !values(r).isNaN)
          .map(Integer.valueOf)
          .toArray
        java.util.Arrays.sort(
          recs,
          (x: Integer, y: Integer) =>
            val c = java.lang.Double.compare(-values(x.intValue), -values(y.intValue))
            if c != 0 then c
            else Integer.compare(researcherOf(x.intValue), researcherOf(y.intValue))
        )
        (m, w) -> recs.take(keep).map(_.intValue)
      out.toMap

    private def buildAffiliations(
        arena: Arena,
        start: Array[Int],
        end: Array[Int],
        institutions: Finished
    ): Map[Int, Array[Int]] =
      (0 until start.length).toVector
        .groupBy(start(_))
        .map { (r, recs) =>
          r -> recs
            .sortBy(rec =>
              (
                institutions.table.ids(end(rec)),
                parseRecord(arena.text(rec)).map(_(0)).getOrElse("")
              )
            )
            .toArray
        }

  /** A 64-bit hash of an ID (two 32-bit MurmurHash3 values), for the distinct-ID check. */
  private def idHash(id: String): Long =
    (MurmurHash3.stringHash(id, 0x5c4a1d).toLong << 32) | (MurmurHash3
      .stringHash(id, 0x2b9e77)
      .toLong & 0xffffffffL)

  private final class CountingStream(in: InputStream) extends java.io.FilterInputStream(in):
    var count = 0L
    override def read(): Int =
      val b = super.read()
      if b >= 0 then count += 1
      b
    override def read(b: Array[Byte], off: Int, len: Int): Int =
      val n = super.read(b, off, len)
      if n > 0 then count += n
      n

  /** Used heap bytes after a full collection request (diagnostics for load reports). */
  def heapUsedAfterGc(): Long =
    val rt = Runtime.getRuntime
    System.gc()
    Thread.sleep(200)
    System.gc()
    rt.totalMemory() - rt.freeMemory()
