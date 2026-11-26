package scholarchain.storage.preflight

import java.io.{InputStream, InputStreamReader, Reader}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.{DigestInputStream, MessageDigest}
import java.util.HexFormat

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.model.{LoadManifest, LoadTarget, MatchOutcome, MergeStatus}
import scholarchain.core.storage.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.graph.GraphValues
import scholarchain.storage.load.ManifestFile

/** Violations by kind: exact counts and up to [[Violations.MaxSamples]] samples per kind. */
final class Violations:
  private val counts = mutable.LinkedHashMap.empty[String, Long]
  private val samples = mutable.LinkedHashMap.empty[String, Vector[String]]

  def add(kind: String, sample: => String): Unit =
    counts(kind) = counts.getOrElse(kind, 0L) + 1
    val s = samples.getOrElse(kind, Vector.empty)
    if s.size < Violations.MaxSamples then samples(kind) = s :+ sample

  def total: Long = counts.values.sum
  def byKind: Vector[(String, Long)] = counts.toVector
  def samplesOf(kind: String): Vector[String] = samples.getOrElse(kind, Vector.empty)

  def toJson: ujson.Obj = ujson.Obj.from(counts.toVector.map { (k, n) =>
    k -> ujson.Obj(
      "count" -> n.toDouble,
      "samples" -> ujson.Arr.from(samplesOf(k).map(ujson.Str(_)))
    )
  })

object Violations:
  val MaxSamples: Int = 10

/** Counts of one load file. */
final case class FileStats(
    path: String,
    element: String,
    rows: Long,
    bytes: Long,
    propertyValues: Long
)

/** Result of the real-data preflight of one load-files run directory. */
final case class PreflightReport(
    graphRunId: String,
    manifestSha256: String,
    files: Vector[FileStats],
    nodeCount: Long,
    relationshipCount: Long,
    propertyValueCount: Long,
    researchersByMergeStatus: Map[String, Long],
    researchersByIdentityStatus: Map[String, Long],
    entityLinkCacheRows: Long,
    supportRows: Long,
    supportFiles: Int,
    coauthoredWithChecked: Long,
    representativeWorkIdsChecked: Long,
    neptuneLoadBytes: Long,
    totalLoadBytes: Long,
    violations: Violations,
    wallTimeMs: Long
):
  def toJson: ujson.Obj = ujson.Obj(
    "graphRunId" -> graphRunId,
    "manifestSha256" -> manifestSha256,
    "files" -> ujson.Arr.from(
      files.map(f =>
        ujson.Obj(
          "path" -> f.path,
          "element" -> f.element,
          "rows" -> f.rows.toDouble,
          "bytes" -> f.bytes.toDouble,
          "propertyValues" -> f.propertyValues.toDouble
        )
      )
    ),
    "neptune" -> ujson.Obj(
      "nodes" -> nodeCount.toDouble,
      "relationships" -> relationshipCount.toDouble,
      "elements" -> (nodeCount + relationshipCount).toDouble,
      "propertyValues" -> propertyValueCount.toDouble,
      "loadBytes" -> neptuneLoadBytes.toDouble
    ),
    "researchersByMergeStatus" -> ujson.Obj.from(
      researchersByMergeStatus.toVector.sorted.map((k, v) => k -> ujson.Num(v.toDouble))
    ),
    "researchersByIdentityStatus" -> ujson.Obj.from(
      researchersByIdentityStatus.toVector.sorted.map((k, v) => k -> ujson.Num(v.toDouble))
    ),
    "entityLinkCacheRows" -> entityLinkCacheRows.toDouble,
    "coauthorSupport" -> ujson.Obj(
      "supportRows" -> supportRows.toDouble,
      "supportFiles" -> supportFiles,
      "coauthoredWithChecked" -> coauthoredWithChecked.toDouble,
      "representativeWorkIdsChecked" -> representativeWorkIdsChecked.toDouble
    ),
    "totalLoadBytes" -> totalLoadBytes.toDouble,
    "violationCount" -> violations.total.toDouble,
    "violations" -> violations.toJson,
    "wallTimeMs" -> wallTimeMs.toDouble
  )

/** Real-data preflight of the Phase 7 load files (streaming, no AWS, writes nothing).
  *
  * Checks, each counted as a violation kind when it fails:
  *   - the run directory names the manifest's graph run, the manifest is valid
  *     (load-files-manifest-v1), the graph run directory's `graph-run-manifest.json` names the same
  *     run (H4), every listed file exists, and no unlisted file is present;
  *   - every file's row count, size, and SHA-256 equal its manifest entry;
  *   - every CSV file has exactly the neptune-load-v2 header of its label or type (openCypher
  *     scalar types only, no array type), every Researcher `nameKeys` value is a valid `;`-joined
  *     name-key list (core `NameKey.decodeList`), one record per physical line with LF terminators
  *     (no CR, H3), the label or type of its directory, required fields present, and values of the
  *     column types;
  *   - every node ID is unique per label (and across labels), every relationship ID unique, and
  *     every relationship's start and end ID is a node of the type's start and end label;
  *   - every Researcher has `mergeStatus` and `identityStatus` with valid values and the run's
  *     `graphRunId`;
  *   - every COAUTHORED_WITH `supportRowCount` equals the number of rows for that edge in the
  *     accepted run's coauthor-edge-support table (read from its Parquet files after their SHA-256
  *     and sizes are checked against the run's S3 load manifest), every support row's edge is a
  *     COAUTHORED_WITH relationship, and every representative work ID is a Work node;
  *   - every EntityLinkCache line is a valid dynamodb-items-v1 item of the run.
  */
object Preflight:
  private val hex = HexFormat.of()

  /** A stream that counts bytes and digests them. */
  private final class Counted(in: InputStream, md: MessageDigest) extends DigestInputStream(in, md):
    var bytes = 0L
    override def read(): Int =
      val b = super.read()
      if b >= 0 then bytes += 1
      b
    override def read(buf: Array[Byte], off: Int, len: Int): Int =
      val n = super.read(buf, off, len)
      if n > 0 then bytes += n
      n

  /** Reads LF-terminated lines, keeping any CR (so a CR can be detected). */
  private final class LfLines(reader: Reader):
    private val buf = new Array[Char](64 * 1024)
    private var len = 0
    private var pos = 0
    private var eof = false

    def next(): Option[String] =
      val sb = new java.lang.StringBuilder
      var done = false
      var any = false
      while !done do
        if pos >= len then
          if eof then done = true
          else
            len = reader.read(buf)
            pos = 0
            if len < 0 then
              len = 0
              eof = true
        else
          any = true
          val start = pos
          while pos < len && buf(pos) != '\n' do pos += 1
          sb.append(buf, start, pos - start)
          if pos < len then
            pos += 1
            done = true
      Option.when(any)(sb.toString)

  private def quoteCount(s: String): Int =
    var n = 0
    var i = 0
    while i < s.length do
      if s.charAt(i) == '"' then n += 1
      i += 1
    n

  def run(
      loadRunDir: Path,
      graphRunDir: Path,
      clock: () => Long = () => System.currentTimeMillis()
  ): Either[String, PreflightReport] =
    val started = clock()
    val v = Violations()
    val fp = Fingerprinter()
    val root = loadRunDir.toAbsolutePath.normalize
    val loadRoot = root.getParent
    for
      mf <- ManifestFile.read(root.resolve(LoadFilesLayout.ManifestFile))
      runDir <- LoadFilesLayout
        .runDir(mf.manifest.graphRunId)
        .left
        .map(_.map(_.message).mkString("; "))
      _ <-
        if root.getFileName.toString == runDir then Right(())
        else Left(s"$root is not the run directory $runDir of the manifest's graph run")
      graphDir = graphRunDir.toAbsolutePath.normalize
      _ <-
        if graphDir.getFileName.toString == runDir then Right(())
        else Left(s"$graphDir is not the graph run directory $runDir")
      _ <- graphRunIdOf(graphDir).flatMap(id =>
        if id == mf.manifest.graphRunId then Right(())
        else Left(s"graph-run-manifest.json names $id, the load manifest ${mf.manifest.graphRunId}")
      )
      supportTable <- supportCounts(graphDir, mf.manifest.graphRunId, fp, v)
    yield
      val support = supportTable.counts
      val m = mf.manifest
      // Listed versus present files.
      val listed = m.files.map(_.path).toSet
      val present = Files
        .walk(root)
        .iterator
        .asScala
        .filter(Files.isRegularFile(_))
        .map(p => loadRoot.relativize(p).toString.replace('\\', '/'))
        .filter(_ != s"$runDir/${LoadFilesLayout.ManifestFile}")
        .toSet
      (present -- listed).toVector.sorted.foreach(p => v.add("unlistedFile", p))
      (listed -- present).toVector.sorted.foreach(p => v.add("missingFile", p))

      val nodes = FingerprintMap(1 << 20)
      val rels = FingerprintMap(1 << 21)
      val labels = NeptuneLabel.values
      val types = NeptuneRelType.values
      val byMerge = mutable.TreeMap.empty[String, Long]
      val byIdentity = mutable.TreeMap.empty[String, Long]
      val stats = Vector.newBuilder[FileStats]
      var coauthorChecked = 0L
      var repChecked = 0L
      var elcRows = 0L

      val existing = m.files.filter(f => present(f.path))
      val nodeFiles = existing.filter(f =>
        f.target == LoadTarget.NEPTUNE && labels.exists(_.toString == f.element)
      )
      val relFiles = existing.filter(f =>
        f.target == LoadTarget.NEPTUNE && types.exists(_.toString == f.element)
      )
      val otherFiles = existing.filterNot(f => nodeFiles.contains(f) || relFiles.contains(f))

      def withFile(e: LoadFileEntry)(body: LfLines => (Long, Long)): Unit =
        val md = MessageDigest.getInstance("SHA-256")
        val in = Counted(Files.newInputStream(loadRoot.resolve(e.path)), md)
        val (rows, props) =
          try body(LfLines(InputStreamReader(in, StandardCharsets.UTF_8)))
          finally in.close()
        val sha = hex.formatHex(md.digest())
        if sha != e.sha256 then v.add("sha256Mismatch", e.path)
        if in.bytes != e.bytes then v.add("bytesMismatch", s"${e.path}: ${in.bytes} != ${e.bytes}")
        if rows != e.rowCount then v.add("rowCountMismatch", s"${e.path}: $rows != ${e.rowCount}")
        stats += FileStats(e.path, e.element, rows, in.bytes, props)

      /** Streams one CSV file; `record` gets each data record's fields and returns its property
        * values count.
        */
      def csv(e: LoadFileEntry, header: Vector[String])(
          record: (Vector[String], String) => Long
      ): Unit =
        withFile(e) { lines =>
          var line = 0L
          var rows = 0L
          var props = 0L
          var first = true
          var next = lines.next()
          while next.isDefined do
            line += 1
            var text = next.get
            val where = s"${e.path}:$line"
            if text.indexOf('\r') >= 0 then v.add("carriageReturn", where)
            // A quoted field spanning lines would make the quote count odd (never expected, H3).
            while quoteCount(text) % 2 == 1 && { next = lines.next(); next.isDefined } do
              v.add("multiLineRecord", where)
              line += 1
              text = text + "\n" + next.get
            Rfc4180.parse(text) match
              case Left(err)                 => v.add("csvParse", s"$where: $err")
              case Right(rs) if rs.size != 1 =>
                v.add("csvParse", s"$where: ${rs.size} records on one line")
              case Right(rs) =>
                val fields = rs.head
                if first then
                  if fields != header then v.add("headerMismatch", e.path)
                else if fields.size != header.size then
                  v.add("fieldCount", s"$where: ${fields.size} fields, header has ${header.size}")
                else
                  rows += 1
                  props += record(fields, where)
            first = false
            next = lines.next()
          if first then v.add("headerMissing", e.path)
          (rows, props)
        }

      def typedValues(
          cols: Vector[NeptuneColumn],
          values: Vector[String],
          where: String
      ): (Long, Map[String, String]) =
        var n = 0L
        cols.zip(values).foreach { (c, text) =>
          if text.isEmpty then
            if c.required then v.add("requiredFieldMissing", s"$where ${c.name}")
          else
            n += 1
            GraphValues.fromCsv(c.tpe, text) match
              case Left(err) => v.add("valueType", s"$where ${c.name}: $err")
              case Right(_)  => ()
        }
        (n, cols.map(_.name).zip(values).toMap)

      nodeFiles.foreach { e =>
        val label = labels.find(_.toString == e.element).get
        val cols = NeptuneLoadContract.nodeColumns(label)
        csv(e, NeptuneLoadContract.nodeHeader(label)) { (f, where) =>
          val id = f(0)
          if f(1) != label.toString then v.add("labelMismatch", where)
          if id.isEmpty then v.add("emptyId", where)
          else
            nodes.put(fp(id), label.ordinal) match
              case Some(l) if l == label.ordinal => v.add("duplicateNodeId", s"$label $id")
              case Some(l) => v.add("nodeIdInTwoLabels", s"$id: ${labels(l)} and $label")
              case None    => ()
          val (n, byName) = typedValues(cols, f.drop(2), where)
          if label == NeptuneLabel.Researcher || label == NeptuneLabel.ResearcherMetrics then
            if byName("graphRunId") != m.graphRunId then v.add("graphRunIdMismatch", s"$label $id")
          if label == NeptuneLabel.Researcher then
            val ms = byName("mergeStatus")
            val is = byName("identityStatus")
            if ms.isEmpty then v.add("researcherWithoutMergeStatus", id)
            else if !MergeStatus.values.exists(_.toString == ms) then
              v.add("invalidMergeStatus", s"$id: $ms")
            if is.isEmpty then v.add("researcherWithoutIdentityStatus", id)
            else if !MatchOutcome.values.exists(_.toString == is) then
              v.add("invalidIdentityStatus", s"$id: $is")
            val nk = byName("nameKeys")
            if nk.nonEmpty then
              scholarchain.core.ids.NameKey.decodeList(nk) match
                case Left(err) => v.add("invalidNameKeys", s"$id: $err")
                case Right(_)  => ()
            val mk = if ms.isEmpty then "(missing)" else ms
            val ik = if is.isEmpty then "(missing)" else is
            byMerge(mk) = byMerge.getOrElse(mk, 0L) + 1
            byIdentity(ik) = byIdentity.getOrElse(ik, 0L) + 1
          n + 2
        }
      }

      val workOrdinal = NeptuneLabel.Work.ordinal
      relFiles.foreach { e =>
        val t = types.find(_.toString == e.element).get
        val cols = NeptuneLoadContract.relColumns(t)
        csv(e, NeptuneLoadContract.relHeader(t)) { (f, where) =>
          val (id, start, end) = (f(0), f(1), f(2))
          if f(3) != t.toString then v.add("typeMismatch", where)
          if id.isEmpty then v.add("emptyId", where)
          else if rels.put(fp(id), t.ordinal).isDefined then
            v.add("duplicateRelationshipId", s"$t $id")
          if !nodes.get(fp(start)).contains(t.start.ordinal) then
            v.add("danglingStart", s"$t $id start $start (expected ${t.start})")
          if !nodes.get(fp(end)).contains(t.end.ordinal) then
            v.add("danglingEnd", s"$t $id end $end (expected ${t.end})")
          val (n, byName) = typedValues(cols, f.drop(4), where)
          if t == NeptuneRelType.COAUTHORED_WITH then
            coauthorChecked += 1
            if start >= end then v.add("nonCanonicalPair", s"$id: $start >= $end")
            val expected = byName("supportRowCount").toLongOption
            val key = fp(id)
            support.get(key) match
              case None =>
                v.add(
                  "supportRowCountMismatch",
                  s"$id: no support rows, file says ${expected.getOrElse("?")}"
                )
              case Some(c) if c < 0 =>
                v.add("supportRowCountMismatch", s"$id: support rows matched twice")
              case Some(c) =>
                if !expected.contains(c.toLong) then
                  v.add(
                    "supportRowCountMismatch",
                    s"$id: support table $c, file ${expected.getOrElse("?")}"
                  )
                support.put(key, -1)
            val joint = byName("jointPublicationCount").toLongOption.getOrElse(0L)
            try
              val reps = ujson.read(byName("representativeWorkIds")).arr.map(_.str).toVector
              if reps.isEmpty then v.add("noRepresentativeWork", id)
              if reps.size > joint then
                v.add("tooManyRepresentativeWorks", s"$id: ${reps.size} > $joint")
              reps.foreach { w =>
                repChecked += 1
                if !nodes.get(fp(w)).contains(workOrdinal) then
                  v.add("representativeWorkNotANode", s"$id: $w")
              }
            catch
              case NonFatal(err) => v.add("representativeWorkIdsJson", s"$id: ${err.getMessage}")
          n + 4
        }
      }
      var unmatched = 0L
      support.foreachValue(c => if c >= 0 then unmatched += 1)
      if unmatched > 0 then
        v.add(
          "supportRowsWithoutEdge",
          s"$unmatched support-table edge IDs have no COAUTHORED_WITH relationship"
        )

      otherFiles.foreach { e =>
        if e.target == LoadTarget.DYNAMODB && e.element == DynamoTable.ENTITY_LINK_CACHE.logicalName
        then
          withFile(e) { lines =>
            var rows = 0L
            var line = 0L
            var next = lines.next()
            while next.isDefined do
              line += 1
              val text = next.get
              if text.nonEmpty then
                rows += 1
                DynamoContract.parseItemLine(text).flatMap(EntityLinkCacheItem.fromItem) match
                  case Left(es) =>
                    v.add(
                      "invalidEntityLinkCacheItem",
                      s"${e.path}:$line ${es.map(_.message).mkString("; ")}"
                    )
                  case Right(item) =>
                    if item.graphRunId != m.graphRunId then
                      v.add("graphRunIdMismatch", s"${e.path}:$line")
                    if item.mergeStatus == MergeStatus.UNMERGED then
                      v.add("unmergedInEntityLinkCache", s"${e.path}:$line")
              next = lines.next()
            elcRows += rows
            (rows, 0L)
          }
        else v.add("unknownLoadFile", e.path)
      }

      val all = stats.result()
      val labelNames = labels.map(_.toString).toSet
      val typeNames = types.map(_.toString).toSet
      val nodeStats = all.filter(f => labelNames(f.element))
      val relStats = all.filter(f => typeNames(f.element))
      PreflightReport(
        m.graphRunId,
        mf.sha256,
        all,
        nodeStats.map(_.rows).sum,
        relStats.map(_.rows).sum,
        (nodeStats ++ relStats).map(_.propertyValues).sum,
        byMerge.toMap,
        byIdentity.toMap,
        elcRows,
        supportTable.rows,
        supportTable.files,
        coauthorChecked,
        repChecked,
        (nodeStats ++ relStats).map(_.bytes).sum,
        all.map(_.bytes).sum + mf.bytes,
        v,
        clock() - started
      )

  /** Support rows per edge (by fingerprint), total rows, and files read. */
  private final case class SupportTable(counts: FingerprintMap, rows: Long, files: Int)

  private def graphRunIdOf(graphDir: Path): Either[String, String] =
    try
      val j = ujson.read(Files.readString(graphDir.resolve("graph-run-manifest.json")))
      j.obj.get("graphRunId").flatMap(_.strOpt).toRight("graph-run-manifest.json has no graphRunId")
    catch case NonFatal(e) => Left(s"graph-run-manifest.json: ${e.getMessage}")

  /** Support rows per edge ID (by fingerprint) from the run's coauthor-edge-support table, after
    * each Parquet file's size and SHA-256 are checked against `load-manifests/s3.json`.
    */
  private def supportCounts(
      graphDir: Path,
      graphRunId: String,
      fp: Fingerprinter,
      v: Violations
  ): Either[String, SupportTable] =
    val s3Manifest = graphDir.resolve("load-manifests").resolve("s3.json")
    val graphRoot = graphDir.getParent
    for
      text <-
        try Right(Files.readString(s3Manifest))
        catch case NonFatal(e) => Left(s"$s3Manifest: ${e.getMessage}")
      lm <- Wire
        .decode[LoadManifest](text)
        .left
        .map(es => s"$s3Manifest: ${es.map(_.message).mkString("; ")}")
      _ <-
        if lm.graphRunId == graphRunId then Right(())
        else Left(s"$s3Manifest names ${lm.graphRunId}")
      table <- lm.tables
        .find(_.schemaVersion == SchemaVersions.CoauthorEdgeSupport)
        .toRight(s"$s3Manifest lists no ${SchemaVersions.CoauthorEdgeSupport} table")
      counts <-
        val counts = FingerprintMap(1 << 21)
        var rows = 0L
        val errors = table.files.flatMap { f =>
          val p = graphRoot.resolve(f.path).normalize
          if !p.startsWith(graphRoot) || !Files.isRegularFile(p) then Some(s"${f.path} is missing")
          else
            val md = MessageDigest.getInstance("SHA-256")
            val in = Counted(Files.newInputStream(p), md)
            try in.transferTo(java.io.OutputStream.nullOutputStream())
            finally in.close()
            if hex.formatHex(md.digest()) != f.sha256 || in.bytes != f.bytes then
              Some(s"${f.path} differs from s3.json (SHA-256 or size); not read")
            else
              ParquetStrings.readColumn(p, "edgeId") {
                case Some(id) =>
                  rows += 1
                  val k = fp(id)
                  counts.put(k, counts.get(k).getOrElse(0) + 1)
                case None =>
                  rows += 1
                  v.add("supportRowWithoutEdgeId", f.path)
              } match
                case Left(e)  => Some(e)
                case Right(_) => None
        }
        if errors.nonEmpty then Left(errors.mkString("; "))
        else if rows != table.rowCount then
          Left(s"support table: read $rows rows, s3.json says ${table.rowCount}")
        else Right(SupportTable(counts, rows, table.files.size))
    yield counts

/** `--preflight <load run dir> --graph-run-dir <graph run dir>`: prints the JSON report; fails
  * (non-zero exit through an exception) when there is any violation.
  */
object PreflightMain:
  def main(args: Array[String]): Unit =
    def arg(name: String): Option[String] =
      args.sliding(2).collectFirst { case Array(`name`, value) => value }
    val usage = "usage: PreflightMain --preflight <load run dir> --graph-run-dir <graph run dir>"
    val known = Set("--preflight", "--graph-run-dir")
    if args.length != 4 || !args.grouped(2).forall(a => known(a(0))) then
      throw IllegalArgumentException(usage)
    val (load, graph) = (arg("--preflight"), arg("--graph-run-dir")) match
      case (Some(l), Some(g)) => (Paths.get(l), Paths.get(g))
      case _                  => throw IllegalArgumentException(usage)
    Preflight.run(load, graph) match
      case Left(e)  => throw IllegalStateException(s"preflight could not run: $e")
      case Right(r) =>
        println(ujson.write(r.toJson, indent = 2))
        if r.violations.total > 0 then
          throw IllegalStateException(s"preflight found ${r.violations.total} violation(s)")
