package scholarchain.spark

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scala.util.Using
import scala.util.control.NonFatal

import org.apache.hadoop.fs.{ChecksumFileSystem, FileSystem, Path}
import org.apache.spark.rdd.{OrderedRDDFunctions, PairRDDFunctions, RDD}
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.storage.StorageLevel

import scholarchain.core.model.{GraphRunManifest, LoadManifest, LoadTable, LoadTarget}
import scholarchain.core.storage.*
import scholarchain.core.wire.{SchemaVersions, Wire}

/** One encoded output line. `id` is the sort key and the element ID (node `:ID`, relationship
  * `:ID`, or the DynamoDB key); `start` and `end` are set for relationships only. `replaced` counts
  * the string property values whose CR or LF characters were replaced by spaces (Phase 7 repair 01,
  * ruling H3). `error` is null when the source row encoded cleanly, else the reason (no line).
  */
final case class EncodedLine(
    id: String,
    start: String,
    end: String,
    line: String,
    replaced: Int,
    error: String
)

/** Per written element (Neptune label or relationship type, or the EntityLinkCache table). */
final case class ElementStats(
    element: String,
    target: LoadTarget,
    directory: String,
    rows: Long,
    bytes: Long,
    files: Int,
    replacedValues: Long
)

final case class LoadFilesResult(
    graphRunId: String,
    outRunDir: String,
    manifest: LoadFilesManifest,
    manifestSha256: String,
    elements: Vector[ElementStats]
):
  def rowsOf(element: String): Long = elements.find(_.element == element).fold(0L)(_.rows)
  def nodeCount: Long =
    elements.filter(e => NeptuneLabel.values.exists(_.toString == e.element)).map(_.rows).sum
  def relationshipCount: Long =
    elements.filter(e => NeptuneRelType.values.exists(_.toString == e.element)).map(_.rows).sum

/** The source tables of one accepted graph run, located and verified through its manifests.
  *
  * @param manifest
  *   the run's `graph-run-manifest.json` (set by [[LoadFilesJob.openSource]]).
  * @param loadTables
  *   the `load-manifests/s3.json` entry of every opened table (path, schema version, row count, and
  *   the files whose sizes and SHA-256 were verified before reading).
  */
final case class SourceRun(
    graphRunId: String,
    graphRunDir: String,
    tables: Map[String, DataFrame],
    manifest: Option[GraphRunManifest] = None,
    loadTables: Map[String, LoadTable] = Map.empty
)

/** Phase 7 stage `load-files`: exports Neptune bulk-load CSV and the EntityLinkCache JSONL from an
  * existing, accepted graph run, plus `load-files-manifest.json`.
  *
  * Inputs (never guessed): the graph run ID comes from the run's `graph-run-manifest.json` (ruling
  * H4: never recomputed from the current configuration); table paths, schema versions, files,
  * sizes, SHA-256s, and row counts come from `load-manifests/s3.json`, and every one is checked
  * before a row is read. A run with a failed invariant is refused.
  *
  * Output, under `<load output root>/run=<graph run hex>/` ([[LoadFilesLayout]]): `neptune/nodes/
  * <Label>/part-NNNNN.csv`, `neptune/edges/<TYPE>/part-NNNNN.csv` (the core contract version
  * `StorageContractVersions.NeptuneLoad`, neptune-load-v2: RFC 4180, UTF-8, LF, a header in every
  * part file, rows sorted by `:ID`; openCypher header types are scalar only, no array type, and
  * `Researcher.nameKeys` is one `nameKeys:String` value holding the keys joined by `;`, built by
  * `NeptuneLoadContract.researcherNode` with `NameKey.encodeList`),
  * `dynamodb/EntityLinkCache.jsonl` (dynamodb-items-v1, sorted by mentionId then researcherId), and
  * `load-files-manifest.json` (load-files-manifest-v1), written last.
  *
  * String properties (ruling H3): every CR and every LF in a Neptune CSV string property value is
  * replaced by one space before the line is written, so every CSV record is one physical line.
  * Commas, double quotes, and non-ASCII stay (RFC 4180 quoting). The affected values are counted
  * per element.
  *
  * Checks, all before anything is written (a violation throws and writes nothing): every source row
  * encodes under the core contract; node IDs are unique per label and across labels; relationship
  * IDs are unique per type and across types; every relationship's start and end ID is a node of the
  * contract's start and end label; EntityLinkCache keys are unique. Row-count equalities with the
  * source tables are checked after writing (they are also covered by the per-row checks).
  *
  * Writes: the run directory must not exist, and must not lie inside the graph run directory (or
  * contain it). Spark writes into a staging directory beside it (`.staging-run=<hex>`, which must
  * not exist either); the part files are then renamed into the run directory, and the staging
  * directory, which then holds only Spark's marker and checksum files from this invocation, is
  * removed. No pre-existing path is deleted or overwritten.
  *
  * Driver memory: the driver holds counts, at most 5 example errors per check, and file listings;
  * files are hashed by streaming. No table content is collected.
  */
object LoadFilesJob:
  val StageId: String = "load-files"

  /** Target data rows per part file (the file count is also capped by `spark.partitions`). A fixed
    * layout choice: it changes how rows are split into files, never their content or order.
    */
  val RowsPerFileTarget: Long = 250000L

  private val MaxExamples = 5

  /** Source graph table read by each element. */
  def sourceTable(label: NeptuneLabel): String = label match
    case NeptuneLabel.Researcher        => "researcher"
    case NeptuneLabel.Work              => "work"
    case NeptuneLabel.Venue             => "venue"
    case NeptuneLabel.Topic             => "topic"
    case NeptuneLabel.Institution       => "institution"
    case NeptuneLabel.ResearcherMetrics => "researcher-metrics"

  def sourceTable(t: NeptuneRelType): String = t match
    case NeptuneRelType.AUTHORED        => "authored"
    case NeptuneRelType.COAUTHORED_WITH => "coauthor"
    case NeptuneRelType.HAS_METRICS     => "researcher-metrics"
    case NeptuneRelType.PUBLISHED_IN    => "work"
    case NeptuneRelType.HAS_TOPIC       => "work"
    case NeptuneRelType.AFFILIATED_WITH => "researcher"

  val EntityLinkCacheSource: String = "resolves-to"

  /** Source tables and the schema version each must carry in the graph run's S3 load manifest. */
  val requiredTables: Map[String, String] = Map(
    "researcher" -> SchemaVersions.CanonicalResearcher,
    "work" -> SchemaVersions.Work,
    "venue" -> SchemaVersions.Venue,
    "topic" -> SchemaVersions.Topic,
    "institution" -> SchemaVersions.Institution,
    "authored" -> SchemaVersions.Authorship,
    "coauthor" -> SchemaVersions.CoauthorEdge,
    "researcher-metrics" -> SchemaVersions.ResearcherMetrics,
    EntityLinkCacheSource -> SchemaVersions.MentionResolution
  )

  // ---- pure encoding (executors) ----------------------------------------------------------------

  private def hasLineBreak(s: String): Boolean =
    s != null && (s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0)

  private def noBreaks(s: String): String = s.replace('\r', ' ').replace('\n', ' ')

  /** Ruling H3: each CR and each LF of a string property value becomes one space. Returns the
    * values and the number of values changed.
    */
  def replaceLineBreaks(values: Vector[Option[NeptuneValue]]): (Vector[Option[NeptuneValue]], Int) =
    var changed = 0
    val out = values.map {
      case Some(NeptuneValue.Str(s)) if hasLineBreak(s) =>
        changed += 1
        Some(NeptuneValue.Str(noBreaks(s)))
      case other => other
    }
    (out, changed)

  private def message(what: String, errors: Vector[scholarchain.core.validation.ValidationError]) =
    s"$what: ${errors.map(_.message).mkString("; ")}"

  private def finishLine(line: String, what: String): Either[String, String] =
    if hasLineBreak(line) then Left(s"$what: encoded line contains CR or LF") else Right(line)

  def encodeNode(row: NeptuneNodeRow): EncodedLine =
    val (values, replaced) = replaceLineBreaks(row.values)
    val what = s"${row.label} ${row.id}"
    NeptuneLoadContract
      .line(row.copy(values = values))
      .left
      .map(message(what, _))
      .flatMap(
        finishLine(_, what)
      ) match
      case Right(line) => EncodedLine(row.id, null, null, line, replaced, null)
      case Left(err)   => EncodedLine(row.id, null, null, null, replaced, err)

  def encodeRel(row: NeptuneRelRow): EncodedLine =
    val (values, replaced) = replaceLineBreaks(row.values)
    val what = s"${row.relType} ${row.id}"
    NeptuneLoadContract
      .line(row.copy(values = values))
      .left
      .map(message(what, _))
      .flatMap(
        finishLine(_, what)
      ) match
      case Right(line) => EncodedLine(row.id, row.startId, row.endId, line, replaced, null)
      case Left(err)   => EncodedLine(row.id, row.startId, row.endId, null, replaced, err)

  private def failed(what: String, err: String): EncodedLine =
    EncodedLine(null, null, null, null, 0, s"$what: $err")

  private def keyOf(r: Row, field: String): String =
    try String.valueOf(r.getAs[String](field))
    catch case NonFatal(_) => "?"

  /** Node lines of one source row (exactly one per row). */
  def nodeLines(label: NeptuneLabel, r: Row): Vector[EncodedLine] =
    try
      val built = label match
        case NeptuneLabel.Researcher => NeptuneLoadContract.researcherNode(RecordRows.researcher(r))
        case NeptuneLabel.Work       => NeptuneLoadContract.workNode(RecordRows.work(r))
        case NeptuneLabel.Venue      => NeptuneLoadContract.venueNode(RecordRows.venue(r))
        case NeptuneLabel.Topic      => NeptuneLoadContract.topicNode(RecordRows.topic(r))
        case NeptuneLabel.Institution =>
          NeptuneLoadContract.institutionNode(RecordRows.institution(r))
        case NeptuneLabel.ResearcherMetrics =>
          NeptuneLoadContract.researcherMetricsNode(RecordRows.researcherMetrics(r))
      built match
        case Right(row)   => Vector(encodeNode(row))
        case Left(errors) =>
          Vector(failed(s"$label from ${sourceTable(label)}", message("row", errors)))
    catch
      case NonFatal(e) => Vector(failed(s"$label from ${sourceTable(label)}", String.valueOf(e)))

  /** Relationship lines of one source row (0, 1, or several per row, by type). */
  def relLines(t: NeptuneRelType, r: Row): Vector[EncodedLine] =
    try
      val built
          : Vector[Either[Vector[scholarchain.core.validation.ValidationError], NeptuneRelRow]] =
        t match
          case NeptuneRelType.AUTHORED =>
            Vector(NeptuneLoadContract.authored(RecordRows.authorship(r)))
          case NeptuneRelType.COAUTHORED_WITH =>
            Vector(NeptuneLoadContract.coauthoredWith(RecordRows.coauthorEdge(r)))
          case NeptuneRelType.HAS_METRICS =>
            Vector(NeptuneLoadContract.hasMetrics(RecordRows.researcherMetrics(r)))
          case NeptuneRelType.PUBLISHED_IN =>
            NeptuneLoadContract.publishedIn(RecordRows.work(r)).toVector
          case NeptuneRelType.HAS_TOPIC       => NeptuneLoadContract.hasTopic(RecordRows.work(r))
          case NeptuneRelType.AFFILIATED_WITH =>
            NeptuneLoadContract.affiliatedWith(RecordRows.researcher(r))
      built.map {
        case Right(row)   => encodeRel(row)
        case Left(errors) => failed(s"$t from ${sourceTable(t)}", message("row", errors))
      }
    catch case NonFatal(e) => Vector(failed(s"$t from ${sourceTable(t)}", String.valueOf(e)))

  /** Sort key of an EntityLinkCache line: mentionId, then researcherId (NUL never occurs in IDs).
    */
  def entityLinkKey(mentionId: String, researcherId: String): String =
    s"$mentionId\u0000$researcherId"

  /** The EntityLinkCache line of one mention-resolution row; empty for UNMERGED mentions. */
  def entityLinkLines(r: Row): Vector[EncodedLine] =
    try
      val m = RecordRows.mentionResolution(r)
      if !EntityLinkCacheItem.include(m) then Vector.empty
      else
        EntityLinkCacheItem.from(m).flatMap(EntityLinkCacheItem.encode) match
          case Right(item) =>
            val line = DynamoContract.itemLine(item)
            Vector(
              EncodedLine(entityLinkKey(m.mentionId, m.researcherId), null, null, line, 0, null)
            )
          case Left(errors) =>
            Vector(failed(s"EntityLinkCache ${m.mentionId}", message("row", errors)))
    catch
      case NonFatal(e) =>
        Vector(failed(s"EntityLinkCache ${keyOf(r, "mentionId")}", String.valueOf(e)))

  // ---- source run ------------------------------------------------------------------------------

  private def readText(fs: FileSystem, p: Path): String =
    Using.resource(fs.open(p))(in => new String(in.readAllBytes(), StandardCharsets.UTF_8))

  def sha256(fs: FileSystem, p: Path): String =
    val digest = MessageDigest.getInstance("SHA-256")
    Using.resource(fs.open(p)) { in =>
      val buf = new Array[Byte](1 << 16)
      var n = in.read(buf)
      while n >= 0 do
        if n > 0 then digest.update(buf, 0, n)
        n = in.read(buf)
    }
    digest.digest().map(b => f"${b & 0xff}%02x").mkString

  /** Bytes, newline count, and SHA-256 of one file, streamed. */
  private def scan(fs: FileSystem, p: Path): (Long, Long, String) =
    val digest = MessageDigest.getInstance("SHA-256")
    var bytes = 0L
    var newlines = 0L
    Using.resource(fs.open(p)) { in =>
      val buf = new Array[Byte](1 << 16)
      var n = in.read(buf)
      while n >= 0 do
        if n > 0 then
          digest.update(buf, 0, n)
          bytes += n
          var i = 0
          while i < n do
            if buf(i) == '\n' then newlines += 1
            i += 1
        n = in.read(buf)
    }
    (bytes, newlines, digest.digest().map(b => f"${b & 0xff}%02x").mkString)

  private def fail(msg: String): Nothing = throw new IllegalStateException(msg)

  private def isDir(fs: FileSystem, p: Path): Boolean =
    fs.exists(p) && fs.getFileStatus(p).isDirectory

  private def isFile(fs: FileSystem, p: Path): Boolean = fs.exists(p) && fs.getFileStatus(p).isFile

  /** Opens and verifies an accepted graph run: graph run ID from `graph-run-manifest.json` (H4),
    * tables from `load-manifests/s3.json`, every listed file checked for size and SHA-256, every
    * table's row count checked against the manifest. Only the tables in `required` (table name ->
    * schema version the caller reads) are opened; the default is the Phase 7 load-file set. The
    * Phase 8 stages ([[FactFilesJob]], [[PairCrosscheckJob]]) pass their own sets.
    */
  def openSource(
      spark: SparkSession,
      graphRunDir: String,
      required: Map[String, String] = requiredTables
  ): SourceRun =
    val runPath0 = new Path(graphRunDir)
    val fs = runPath0.getFileSystem(spark.sparkContext.hadoopConfiguration)
    val runPath = fs.makeQualified(runPath0)
    if !isDir(fs, runPath) then fail(s"graph run directory $runPath does not exist")
    val manifestPath = new Path(runPath, GraphPipeline.ManifestFile)
    if !isFile(fs, manifestPath) then fail(s"$manifestPath is missing (not a completed graph run)")
    val gm = Wire
      .decode[GraphRunManifest](readText(fs, manifestPath))
      .fold(e => fail(s"$manifestPath is invalid: ${e.map(_.message).mkString("; ")}"), identity)
    val graphRunId = gm.graphRunId
    val hex = S3Layout.runHex(graphRunId).fold(e => fail(s"graph run ID: ${e.mkString}"), identity)
    if runPath.getName != s"run=$hex" then
      fail(s"graph run directory ${runPath.getName} does not match the manifest's run=$hex")
    val failedInvariants = gm.invariants.filterNot(_.passed)
    if failedInvariants.nonEmpty then
      fail(
        s"graph run $graphRunId has failed invariants (${failedInvariants.map(_.name).mkString(", ")}); " +
          "only accepted runs are exported"
      )
    val s3Path = new Path(runPath, s"${ExportJob.ManifestDir}/${ExportJob.fileName(LoadTarget.S3)}")
    val lm = Wire
      .decode[LoadManifest](readText(fs, s3Path))
      .fold(e => fail(s"$s3Path is invalid: ${e.map(_.message).mkString("; ")}"), identity)
    if lm.target != LoadTarget.S3 then fail(s"$s3Path is not the S3 load manifest")
    if lm.graphRunId != graphRunId then
      fail(s"$s3Path names graph run ${lm.graphRunId}, the run manifest $graphRunId")
    val outputRoot = runPath.getParent
    val byName = lm.tables.groupBy(_.tableName)
    val tables = required.toVector.sortBy(_._1).map { (name, version) =>
      val t: LoadTable = byName.get(name) match
        case Some(Vector(one)) => one
        case Some(_)           => fail(s"$s3Path lists table $name more than once")
        case None              => fail(s"$s3Path does not list table $name")
      if t.schemaVersion != version then
        fail(s"table $name has schema ${t.schemaVersion}; this stage reads $version")
      if !t.path.startsWith(s"run=$hex/") then
        fail(s"table $name path ${t.path} is not under run=$hex/")
      val tablePath = new Path(outputRoot, t.path)
      val files = t.files.map { f =>
        if !f.path.startsWith(t.path + "/") then fail(s"file ${f.path} is not under ${t.path}")
        val p = new Path(outputRoot, f.path)
        if !isFile(fs, p) then fail(s"listed file $p is missing")
        val len = fs.getFileStatus(p).getLen
        if len != f.bytes then fail(s"listed file $p has $len bytes, the manifest ${f.bytes}")
        val digest = sha256(fs, p)
        if digest != f.sha256 then
          fail(s"listed file $p has SHA-256 $digest, the manifest ${f.sha256}")
        p.toString
      }
      val df =
        if files.isEmpty then spark.emptyDataFrame
        else spark.read.option("basePath", tablePath.toString).parquet(files*)
      val n = if files.isEmpty then 0L else df.count()
      if n != t.rowCount then fail(s"table $name has $n rows, the manifest ${t.rowCount}")
      (name, df, t)
    }
    SourceRun(
      graphRunId,
      runPath.toString,
      tables.map((n, df, _) => n -> df).toMap,
      Some(gm),
      tables.map((n, _, t) => n -> t).toMap
    )

  // ---- export ----------------------------------------------------------------------------------

  private final case class Planned(
      element: String,
      target: LoadTarget,
      directory: String,
      header: Option[String],
      lines: RDD[EncodedLine]
  )

  private def rowsOf(src: SourceRun, table: String): RDD[Row] =
    src.tables.getOrElse(table, fail(s"source table $table was not opened")).rdd

  private def checkZero(
      violations: scala.collection.mutable.ArrayBuffer[String],
      what: String,
      n: Long,
      examples: => Seq[String]
  ): Unit =
    if n != 0 then violations += s"$what: $n (examples: ${examples.mkString(" | ")})"

  private def rawFs(fs: FileSystem): FileSystem = fs match
    case c: ChecksumFileSystem => c.getRawFileSystem
    case other                 => other

  private def within(child: String, parent: String): Boolean =
    val c = child.stripSuffix("/")
    val p = parent.stripSuffix("/")
    c == p || c.startsWith(p + "/")

  /** Runs the stage: verifies the source run, checks every invariant, writes the files and the
    * manifest. `loadOutputRoot` is `scholarchain.load.outputRoot`; `partitions` caps the part files
    * per element (`spark.partitions`).
    */
  def run(
      spark: SparkSession,
      graphRunDir: String,
      loadOutputRoot: String,
      partitions: Int
  ): LoadFilesResult =
    val src = openSource(spark, graphRunDir)
    writeLoadFiles(spark, src, loadOutputRoot, partitions)

  /** Writes the load files of an opened source run (see [[run]]). */
  def writeLoadFiles(
      spark: SparkSession,
      src: SourceRun,
      loadOutputRoot: String,
      partitions: Int
  ): LoadFilesResult =
    require(partitions >= 1, "partitions must be >= 1")
    val conf = spark.sparkContext.hadoopConfiguration
    val root0 = new Path(loadOutputRoot)
    val fs = root0.getFileSystem(conf)
    val raw = rawFs(fs)
    val root = fs.makeQualified(root0)
    val runSegment = LoadFilesLayout.runDir(src.graphRunId).fold(e => fail(e.mkString), identity)
    val outRun = new Path(root, runSegment)
    val staging = new Path(root, s".staging-$runSegment")
    val graphRun = fs.makeQualified(new Path(src.graphRunDir)).toString
    if within(outRun.toString, graphRun) || within(graphRun, outRun.toString) then
      fail(
        s"load output $outRun must not lie inside (or contain) the graph run directory $graphRun"
      )
    if fs.exists(outRun) then
      fail(
        s"Load-file directory $outRun already exists. Load files are never overwritten: a human " +
          "must move or remove it."
      )
    if fs.exists(staging) then
      fail(s"Staging directory $staging exists (an earlier run stopped). A human must remove it.")

    val nodes = NeptuneLabel.values.toVector.map { label =>
      val lines = rowsOf(src, sourceTable(label)).flatMap(r => nodeLines(label, r))
      Planned(
        label.toString,
        LoadTarget.NEPTUNE,
        LoadFilesLayout.nodeDir(label),
        Some(NeptuneLoadContract.nodeHeaderLine(label)),
        lines.persist(StorageLevel.DISK_ONLY)
      )
    }
    val rels = NeptuneRelType.values.toVector.map { t =>
      val lines = rowsOf(src, sourceTable(t)).flatMap(r => relLines(t, r))
      Planned(
        t.toString,
        LoadTarget.NEPTUNE,
        LoadFilesLayout.edgeDir(t),
        Some(NeptuneLoadContract.relHeaderLine(t)),
        lines.persist(StorageLevel.DISK_ONLY)
      )
    }
    val elc = Planned(
      EntityLinkCacheItem.Table.logicalName,
      LoadTarget.DYNAMODB,
      LoadFilesLayout.EntityLinkCacheFile,
      None,
      rowsOf(src, EntityLinkCacheSource).flatMap(entityLinkLines).persist(StorageLevel.DISK_ONLY)
    )
    val planned = nodes ++ rels :+ elc
    try
      // ---- checks (nothing written yet) ----
      val violations = scala.collection.mutable.ArrayBuffer.empty[String]
      final case class Tally(rows: Long, errors: Long, replaced: Long)
      val tallies = planned.map { p =>
        val (rows, errors, replaced) = p.lines
          .map(e => (1L, if e.error != null then 1L else 0L, e.replaced.toLong))
          .fold((0L, 0L, 0L))((a, b) => (a._1 + b._1, a._2 + b._2, a._3 + b._3))
        checkZero(
          violations,
          s"${p.element}: rows failing the contract",
          errors,
          p.lines.filter(_.error != null).map(_.error).take(MaxExamples).toSeq
        )
        p.element -> Tally(rows, errors, replaced)
      }.toMap
      planned.foreach { p =>
        val ids = p.lines.filter(_.error == null).map(_.id)
        val dup = tallies(p.element).rows - tallies(p.element).errors - ids.distinct().count()
        checkZero(
          violations,
          s"${p.element}: duplicate IDs",
          dup,
          new PairRDDFunctions[String, Long](ids.map(i => (i, 1L)))
            .reduceByKey(_ + _)
            .filter(_._2 > 1)
            .map(_._1)
            .take(MaxExamples)
            .toSeq
        )
      }
      def allIds(ps: Vector[Planned]): RDD[String] =
        spark.sparkContext.union(ps.map(_.lines.filter(_.error == null).map(_.id)))
      val nodeTotal = nodes.map(p => tallies(p.element).rows - tallies(p.element).errors).sum
      checkZero(
        violations,
        "node IDs shared across labels",
        nodeTotal - allIds(nodes).distinct().count(),
        Seq.empty
      )
      val relTotal = rels.map(p => tallies(p.element).rows - tallies(p.element).errors).sum
      checkZero(
        violations,
        "relationship IDs shared across types",
        relTotal - allIds(rels).distinct().count(),
        Seq.empty
      )
      val nodeIds = nodes.map(p => p.element -> p.lines.filter(_.error == null).map(_.id)).toMap
      NeptuneRelType.values.foreach { t =>
        val p = rels.find(_.element == t.toString).get
        val ok = p.lines.filter(_.error == null)
        Vector("start" -> (t.start, ok.map(_.start)), "end" -> (t.end, ok.map(_.end))).foreach {
          case (side, (label, ends)) =>
            val missing = ends.distinct().subtract(nodeIds(label.toString))
            checkZero(
              violations,
              s"$t: $side IDs without a ${label} node",
              missing.count(),
              missing.take(MaxExamples).toSeq
            )
        }
      }
      if violations.nonEmpty then
        fail(
          s"load-file export of ${src.graphRunId} refused; nothing was written:\n  - " +
            violations.mkString("\n  - ")
        )

      // ---- write: Spark into staging, then rename into the run directory ----
      val stats = planned.zipWithIndex.map { (p, i) =>
        val rows = tallies(p.element).rows
        val n =
          if p.header.isEmpty then 1
          else
            math
              .max(
                1L,
                math.min(partitions.toLong, (rows + RowsPerFileTarget - 1) / RowsPerFileTarget)
              )
              .toInt
        val stagedDir = new Path(staging, f"e$i%02d")
        val header = p.header
        new OrderedRDDFunctions[String, String, (String, String)](p.lines.map(e => (e.id, e.line)))
          .sortByKey(ascending = true, numPartitions = n)
          .mapPartitions(it => header.iterator ++ it.map(_._2))
          .saveAsTextFile(stagedDir.toString)
        val parts = raw
          .listStatus(stagedDir)
          .toVector
          .map(_.getPath)
          .filter(_.getName.startsWith("part-"))
          .sortBy(_.getName)
        p -> parts
      }
      if fs.exists(outRun) then fail(s"Load-file directory $outRun appeared during the run")
      if !raw.mkdirs(outRun) then fail(s"cannot create $outRun")
      val entries = stats.flatMap { (p, parts) =>
        val targets: Vector[(Option[Path], Path)] = p.header match
          case Some(h) =>
            val dir = new Path(outRun, p.directory)
            if !raw.mkdirs(dir) then fail(s"cannot create $dir")
            if parts.isEmpty then
              // No Spark part file (an empty source): one header-only part file.
              val dst = new Path(dir, "part-00000.csv")
              Using.resource(raw.create(dst, false))(
                _.write((h + Rfc4180.RecordTerminator).getBytes(StandardCharsets.UTF_8))
              )
              Vector(None -> dst)
            else parts.zipWithIndex.map((src, k) => Some(src) -> new Path(dir, f"part-$k%05d.csv"))
          case None =>
            val dst = new Path(outRun, p.directory)
            if !raw.mkdirs(dst.getParent) then fail(s"cannot create ${dst.getParent}")
            parts match
              case Vector(one) => Vector(Some(one) -> dst)
              case Vector()    =>
                Using.resource(raw.create(dst, false))(_ => ())
                Vector(None -> dst)
              case more => fail(s"${p.element}: expected one part file, found ${more.size}")
        targets.map { (from, dst) =>
          from.foreach { s =>
            if raw.exists(dst) then fail(s"$dst exists")
            if !raw.rename(s, dst) then fail(s"cannot move $s to $dst")
          }
          val (bytes, newlines, digest) = scan(raw, dst)
          val dataRows = if p.header.isDefined then newlines - 1 else newlines
          val rel = root.toUri.relativize(dst.toUri).getPath
          if !rel.startsWith(s"$runSegment/") then fail(s"$dst is not under $outRun")
          LoadFileEntry(rel, p.target, p.element, dataRows, bytes, digest)
        }
      }
      fs.delete(staging, true)

      val manifest = LoadFilesManifest(
        schemaVersion = SchemaVersions.LoadFilesManifest,
        graphRunId = src.graphRunId,
        contractVersions = StorageContractVersions.all,
        files = entries.sortBy(_.path)
      )
      val json = Wire
        .encode(manifest)
        .fold(
          e => fail(s"load-files manifest is invalid: ${e.map(_.message).mkString("; ")}"),
          identity
        )
      val manifestPath = new Path(outRun, LoadFilesLayout.ManifestFile)
      Using.resource(raw.create(manifestPath, false))(
        _.write(json.getBytes(StandardCharsets.UTF_8))
      )

      val elementStats = planned.map { p =>
        val es = entries.filter(_.element == p.element)
        ElementStats(
          p.element,
          p.target,
          p.directory,
          es.map(_.rowCount).sum,
          es.map(_.bytes).sum,
          es.size,
          tallies(p.element).replaced
        )
      }
      // Written rows equal encoded rows (every encoded row is written exactly once).
      val mismatched = elementStats.filter(e => e.rows != tallies(e.element).rows)
      if mismatched.nonEmpty then
        fail(
          s"written row counts differ from encoded rows: ${mismatched.map(_.element).mkString(", ")}"
        )
      LoadFilesResult(
        src.graphRunId,
        outRun.toString,
        manifest,
        sha256(raw, manifestPath),
        elementStats
      )
    finally planned.foreach(_.lines.unpersist(blocking = false))
