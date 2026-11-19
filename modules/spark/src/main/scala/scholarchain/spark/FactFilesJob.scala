package scholarchain.spark

import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scala.util.Using
import scala.util.control.NonFatal

import org.apache.hadoop.fs.{ChecksumFileSystem, FileSystem, Path}
import org.apache.spark.rdd.{OrderedRDDFunctions, PairRDDFunctions, RDD}
import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.functions.*
import org.apache.spark.storage.StorageLevel

import scholarchain.core.model.*
import scholarchain.core.semantic.*
import scholarchain.core.storage.VectorDocumentType
import scholarchain.core.validation.ValidationError
import scholarchain.core.wire.{SchemaVersions, Wire}

/** One encoded fact-file line: `id` is the entity ID (the sort key); `error` is null when the row
  * encoded under fact-file-v1, else the reason (and `line` is null).
  */
final case class FactLine(id: String, line: String, error: String)

/** One written fact file. */
final case class FactFileStats(documentType: VectorDocumentType, entry: FactFileEntry)

final case class FactFilesResult(
    graphRunId: String,
    selectedWindowId: String,
    outRunDir: String,
    manifest: FactFilesManifest,
    manifestSha256: String,
    files: Vector[FactFileStats],
    /** Informational counts (rows without a joined venue name, and similar). */
    counters: Vector[(String, Long)]
):
  def rowsOf(t: VectorDocumentType): Long =
    files.find(_.documentType == t).fold(0L)(_.entry.rowCount)

/** Phase 8 stage `fact-files`: exports one fact-file-v1 JSONL file per semantic document type from
  * an existing, accepted graph run, plus `fact-files-manifest.json` (fact-files-manifest-v1).
  *
  * Selection (Phase 8 work order and repair 01, ruling H1): researcher-profile, one row per
  * all-years researcher fact; collaboration-community, one per all-years community fact;
  * paper-abstract, one per all-years work fact (works without an author team have no work fact);
  * collaboration-path, one per path fact; topic-institution-summary, one per institution node and
  * one per topic node, carrying the all-years window ID.
  *
  * Joins (ruling H2), only here and only with tables of the SAME graph run, by Spark stable IDs:
  * researcher identity fields from `researcher`; paper author display names (the first
  * [[FactFileContract.MaxAuthorNames]] of `authorResearcherIds`, in that order) from `researcher`;
  * venue display names from `venue`; path hops from `path-evidence`. Every table read (fact tables
  * and joined tables) is verified first, file by file, for size and SHA-256 against the run's
  * `load-manifests/s3.json`, and its row count against the manifest ([[LoadFilesJob.openSource]]).
  * The graph run ID comes from `graph-run-manifest.json`; the all-years window ID comes from
  * configuration (`spark.allYearsWindowId`) and must be a window of the graph run manifest that
  * covers every other window of it.
  *
  * Checks, all before anything is written (a violation throws and writes nothing): every row
  * encodes under the core fact-file-v1 validator (which also checks the copied fields against the
  * embedded record); entity IDs are unique per file; every selected source row yields exactly one
  * row (a researcher fact without a researcher node, a path fact without its path evidence, or an
  * author without a display name is a contract failure, never a silent drop).
  *
  * Output, under `<fact-file root>/run=<graph run hex>/` ([[FactFilesLayout]]): one file per
  * document type, UTF-8, one compact JSON object per line, rows sorted by `entityId` (ascending
  * `String` order, which equals Spark's binary string order for the ASCII stable-ID alphabet), and
  * `fact-files-manifest.json`, written last. The output carries no clock, host, or path, so a
  * re-export of the same run is byte-identical.
  *
  * Writes: the run directory and its staging directory (`.staging-run=<hex>`) must not exist, and
  * the run directory must not lie inside (or contain) the graph run directory. Spark writes sorted
  * part files into staging; each file is then assembled by streaming the part files in partition
  * order into the final file (hashing on the way), and the staging directory, which holds only this
  * invocation's files, is removed. No pre-existing path is deleted or overwritten.
  *
  * Driver memory: counts, at most 5 example errors per check, and file listings. No table content
  * is collected; files are streamed.
  */
object FactFilesJob:
  val StageId: String = "fact-files"

  /** Target rows per sorted partition. A layout choice for the staging part files only: the final
    * file is their concatenation in key order, so it never changes the output bytes.
    */
  val RowsPerPartitionTarget: Long = 100000L

  private val MaxExamples = 5
  private val T = FactFileContract.Tables

  /** Tables this stage reads and the schema version each must carry in `s3.json`. */
  val requiredTables: Map[String, String] =
    FactFileContract.RequiredFieldSources.map(s => s.tableName -> s.sourceSchemaVersion).toMap

  // ---- pure row building (executors) ------------------------------------------------------------

  private def errorsText(es: Vector[ValidationError]): String = es.map(_.message).mkString("; ")

  private def rowProvenance(p: Provenance): Provenance =
    p.copy(schemaVersion = FactFileContract.Version)

  private def str(r: Row, f: String): String = r.getAs[String](f)

  private def encoded(
      id: String,
      what: String,
      built: => Either[String, Either[Vector[ValidationError], String]]
  ): FactLine =
    try
      built match
        case Left(err)          => FactLine(id, null, s"$what $id: $err")
        case Right(Left(es))    => FactLine(id, null, s"$what $id: ${errorsText(es)}")
        case Right(Right(line)) => FactLine(id, line, null)
    catch case NonFatal(e) => FactLine(id, null, s"$what $id: $e")

  private def keyOf(r: Row, f: String): String =
    try String.valueOf(r.getAs[String](f))
    catch case NonFatal(_) => "?"

  /** A researcher fact row joined with the identity columns `_mergeStatus`, `_identityStatus`,
    * `_mergeClusterSize`, `_identityConfidence` (all null when the researcher has no node).
    */
  def researcherLine(r: Row): FactLine =
    encoded(
      keyOf(r, "researcherId"),
      "researcher-profile", {
        val f = RecordRows.researcherFact(r)
        if r.isNullAt(r.fieldIndex("_mergeStatus")) then
          Left("no researcher node in the same graph run")
        else
          val identity = ResearcherIdentityFacts(
            mergeStatus = MergeStatus.valueOf(str(r, "_mergeStatus")),
            identityStatus = MatchOutcome.valueOf(str(r, "_identityStatus")),
            mergeClusterSize = r.getAs[Int]("_mergeClusterSize"),
            identityConfidence = r.getAs[Double]("_identityConfidence")
          )
          Right(
            Wire.encode(
              ResearcherFactRow(
                FactFileContract.Version,
                VectorDocumentType.RESEARCHER_PROFILE,
                f.researcherId,
                f.windowId,
                f,
                identity,
                rowProvenance(f.provenance)
              )
            )
          )
      }
    )

  /** A community fact row joined with `_venues`: (pos, venueId, name) structs of its top venues
    * that have a venue node (null when none has).
    */
  def communityLine(r: Row): FactLine =
    encoded(
      keyOf(r, "communityId"),
      "collaboration-community", {
        val f = RecordRows.communityFact(r)
        val named =
          if r.isNullAt(r.fieldIndex("_venues")) then Vector.empty
          else
            r.getSeq[Row](r.fieldIndex("_venues"))
              .toVector
              .sortBy(_.getAs[Int]("pos"))
              .map(v => VenueName(str(v, "venueId"), str(v, "name")))
              .distinctBy(_.venueId)
        Right(
          Wire.encode(
            CommunityFactRow(
              FactFileContract.Version,
              VectorDocumentType.COLLABORATION_COMMUNITY,
              f.communityId,
              f.windowId,
              f,
              named,
              rowProvenance(f.provenance)
            )
          )
        )
      }
    )

  /** A work fact row joined with `_authors` ((pos, researcherId, displayName) structs of the first
    * [[FactFileContract.MaxAuthorNames]] authors; displayName null when the researcher has no node)
    * and `_venueName` (null when the work has no venue or its venue has no node).
    */
  def workLine(r: Row): FactLine =
    encoded(
      keyOf(r, "workId"),
      "paper-abstract", {
        val f = RecordRows.workFact(r)
        val authors =
          if r.isNullAt(r.fieldIndex("_authors")) then Vector.empty
          else r.getSeq[Row](r.fieldIndex("_authors")).toVector.sortBy(_.getAs[Int]("pos"))
        val unnamed = authors.filter(a => a.isNullAt(a.fieldIndex("displayName")))
        if unnamed.nonEmpty then
          Left(
            s"author(s) without a researcher node in the same graph run: " +
              unnamed.map(str(_, "researcherId")).mkString(", ")
          )
        else
          Right(
            Wire.encode(
              WorkFactRow(
                FactFileContract.Version,
                VectorDocumentType.PAPER_ABSTRACT,
                f.workId,
                f.windowId,
                f,
                authors.map(a => AuthorName(str(a, "researcherId"), str(a, "displayName"))),
                f.teamSize,
                Option(str(r, "_venueName")),
                rowProvenance(f.provenance)
              )
            )
          )
      }
    )

  /** A path fact row joined with `_evidence` (the path-evidence row of the same ID; null when
    * missing).
    */
  def pathLine(r: Row): FactLine =
    encoded(
      keyOf(r, "pathEvidenceId"),
      "collaboration-path", {
        val f = RecordRows.pathFact(r)
        if r.isNullAt(r.fieldIndex("_evidence")) then
          Left("no path-evidence row in the same graph run")
        else
          val e = RecordRows.pathEvidence(r.getAs[Row]("_evidence"))
          if e.windowId != f.windowId then
            Left(s"path evidence window ${e.windowId} differs from the fact's ${f.windowId}")
          else
            Right(
              Wire.encode(
                PathFactRow(
                  FactFileContract.Version,
                  VectorDocumentType.COLLABORATION_PATH,
                  f.pathEvidenceId,
                  f.windowId,
                  f,
                  e.hops,
                  rowProvenance(f.provenance)
                )
              )
            )
      }
    )

  def institutionLine(r: Row, windowId: String): FactLine =
    encoded(
      keyOf(r, "institutionId"),
      "topic-institution-summary (institution)", {
        val i = RecordRows.institution(r)
        Right(
          Wire.encode(
            TopicInstitutionFactRow(
              FactFileContract.Version,
              VectorDocumentType.TOPIC_INSTITUTION_SUMMARY,
              i.institutionId,
              windowId,
              SummarySubject.INSTITUTION,
              Some(i),
              None,
              rowProvenance(i.provenance)
            )
          )
        )
      }
    )

  def topicLine(r: Row, windowId: String): FactLine =
    encoded(
      keyOf(r, "topicId"),
      "topic-institution-summary (topic)", {
        val t = RecordRows.topic(r)
        Right(
          Wire.encode(
            TopicInstitutionFactRow(
              FactFileContract.Version,
              VectorDocumentType.TOPIC_INSTITUTION_SUMMARY,
              t.topicId,
              windowId,
              SummarySubject.TOPIC,
              None,
              Some(t),
              rowProvenance(t.provenance)
            )
          )
        )
      }
    )

  // ---- planning -------------------------------------------------------------------------------

  private def fail(msg: String): Nothing = throw new IllegalStateException(msg)

  private def table(src: SourceRun, name: String): DataFrame =
    src.tables.getOrElse(name, fail(s"source table $name was not opened"))

  /** True when the opened table has no files (an empty data frame without columns). */
  private def noColumns(df: DataFrame): Boolean = df.columns.isEmpty

  /** The all-years window: configured ID, which must be a window of the graph run manifest that
    * covers every other window of it.
    */
  def selectedWindow(src: SourceRun, allYearsWindowId: String): NamedWindow =
    val gm = src.manifest.getOrElse(fail("the graph run manifest was not opened"))
    val w = gm.windows
      .find(_.windowId == allYearsWindowId)
      .getOrElse(
        fail(
          s"configured all-years window '$allYearsWindowId' is not a window of graph run " +
            s"${src.graphRunId} (${gm.windows.map(_.windowId).mkString(", ")})"
        )
      )
    val uncovered = gm.windows.filterNot(o =>
      o.window.startYear >= w.window.startYear && o.window.endYear <= w.window.endYear
    )
    if uncovered.nonEmpty then
      fail(
        s"window '$allYearsWindowId' does not cover ${uncovered.map(_.windowId).mkString(", ")}"
      )
    w

  private final case class Planned(
      documentType: VectorDocumentType,
      expectedRows: Long,
      lines: RDD[FactLine]
  )

  private def plan(
      spark: SparkSession,
      src: SourceRun,
      windowId: String
  ): (Vector[Planned], Vector[(String, Long)]) =
    val inAll = col("windowId") === lit(windowId)
    val researcher = table(src, T.Researcher)
    val venue = table(src, T.Venue)
    val venues =
      if noColumns(venue) then None
      else Some(venue.select(col("venueId").as("_vid"), col("name").as("_vname")))

    // researcher-profile
    val rf = table(src, T.ResearcherFact).where(inAll)
    val identity = researcher.select(
      col("researcherId").as("_rid"),
      col("mergeStatus").as("_mergeStatus"),
      col("identityStatus").as("_identityStatus"),
      col("mergeClusterSize").as("_mergeClusterSize"),
      col("identityConfidence").as("_identityConfidence")
    )
    val rRows = rf.join(identity, rf("researcherId") === identity("_rid"), "left")
    val researcherPlan = Planned(
      VectorDocumentType.RESEARCHER_PROFILE,
      rf.count(),
      rRows.rdd.map(researcherLine)
    )

    // collaboration-community
    val cf = table(src, T.CommunityFact).where(inAll)
    val cRows = venues match
      case None =>
        cf.withColumn(
          "_venues",
          lit(null).cast("array<struct<pos:int,venueId:string,name:string>>")
        )
      case Some(v) =>
        val named = cf
          .select(col("communityId").as("_cid"), posexplode(col("topVenues")).as(Seq("pos", "tv")))
          .join(v, col("tv.id") === v("_vid"), "inner")
          .groupBy("_cid")
          .agg(
            collect_list(struct(col("pos"), col("_vid").as("venueId"), col("_vname").as("name")))
              .as("_venues")
          )
        cf.join(named, cf("communityId") === named("_cid"), "left")
    val communityPlan = Planned(
      VectorDocumentType.COLLABORATION_COMMUNITY,
      cf.count(),
      cRows.rdd.map(communityLine)
    )

    // paper-abstract
    val wf = table(src, T.WorkFact).where(inAll)
    val names = researcher.select(col("researcherId").as("_arid"), col("displayName").as("_aname"))
    val authors = wf
      .select(
        col("workId").as("_wid"),
        posexplode(slice(col("authorResearcherIds"), 1, FactFileContract.MaxAuthorNames))
          .as(Seq("pos", "rid"))
      )
      .join(names, col("rid") === names("_arid"), "left")
      .groupBy("_wid")
      .agg(
        collect_list(
          struct(col("pos"), col("rid").as("researcherId"), col("_aname").as("displayName"))
        ).as("_authors")
      )
    val withAuthors = wf.join(authors, wf("workId") === authors("_wid"), "left")
    val wRows = venues match
      case None    => withAuthors.withColumn("_venueName", lit(null).cast("string"))
      case Some(v) =>
        withAuthors
          .join(v, withAuthors("venueId") === v("_vid"), "left")
          .withColumnRenamed("_vname", "_venueName")
    val workPlan = Planned(VectorDocumentType.PAPER_ABSTRACT, wf.count(), wRows.rdd.map(workLine))
    val worksWithUnnamedVenue = venues match
      case None    => wf.where(col("venueId").isNotNull).count()
      case Some(v) =>
        wf.where(col("venueId").isNotNull)
          .join(v, wf("venueId") === v("_vid"), "left_anti")
          .count()

    // collaboration-path: every path fact (the stage selects all of them; all are all-years)
    val pf = table(src, T.PathFact)
    val pe = table(src, T.PathEvidence)
    val evidence = pe.select(
      col("pathEvidenceId").as("_peid"),
      struct(pe.columns.map(c => col(s"`$c`"))*).as("_evidence")
    )
    val pRows = pf.join(evidence, pf("pathEvidenceId") === evidence("_peid"), "left")
    val pathPlan =
      Planned(VectorDocumentType.COLLABORATION_PATH, pf.count(), pRows.rdd.map(pathLine))
    val pathFactsOutsideWindow = pf.where(!inAll).count()

    // topic-institution-summary
    val inst = table(src, T.Institution)
    val topic = table(src, T.Topic)
    val sc = spark.sparkContext
    val instLines =
      if noColumns(inst) then sc.emptyRDD[FactLine] else inst.rdd.map(institutionLine(_, windowId))
    val topicLines =
      if noColumns(topic) then sc.emptyRDD[FactLine] else topic.rdd.map(topicLine(_, windowId))
    val tiPlan = Planned(
      VectorDocumentType.TOPIC_INSTITUTION_SUMMARY,
      (if noColumns(inst) then 0L else inst.count()) + (if noColumns(topic) then 0L
                                                        else topic.count()),
      instLines.union(topicLines)
    )

    val planned = Vector(researcherPlan, communityPlan, workPlan, pathPlan, tiPlan)
      .map(p => p.copy(lines = p.lines.persist(StorageLevel.DISK_ONLY)))
    (
      planned,
      Vector(
        "paperAbstract.worksWithVenueIdButNoVenueNode" -> worksWithUnnamedVenue,
        "collaborationPath.pathFactsOutsideSelectedWindow" -> pathFactsOutsideWindow
      )
    )

  // ---- writing --------------------------------------------------------------------------------

  private def rawFs(fs: FileSystem): FileSystem = fs match
    case c: ChecksumFileSystem => c.getRawFileSystem
    case other                 => other

  private def within(child: String, parent: String): Boolean =
    val c = child.stripSuffix("/")
    val p = parent.stripSuffix("/")
    c == p || c.startsWith(p + "/")

  private def hex(d: Array[Byte]): String = d.map(b => f"${b & 0xff}%02x").mkString

  /** Streams `parts` in order into `dst` (created new), returning bytes and SHA-256. */
  private def concatenate(fs: FileSystem, parts: Vector[Path], dst: Path): (Long, String) =
    val digest = MessageDigest.getInstance("SHA-256")
    var bytes = 0L
    Using.resource(fs.create(dst, false)) { (out: OutputStream) =>
      val buf = new Array[Byte](1 << 16)
      parts.foreach { p =>
        Using.resource(fs.open(p)) { in =>
          var n = in.read(buf)
          while n >= 0 do
            if n > 0 then
              out.write(buf, 0, n)
              digest.update(buf, 0, n)
              bytes += n
            n = in.read(buf)
        }
      }
    }
    (bytes, hex(digest.digest()))

  /** Runs the stage: verifies the source run, checks every row, writes the files and the manifest.
    * `factFileRoot` is `scholarchain.embeddingOutput.factFileRoot`; `allYearsWindowId` is
    * `scholarchain.spark.allYearsWindowId`; `partitions` caps the sorted partitions per file.
    */
  def run(
      spark: SparkSession,
      graphRunDir: String,
      factFileRoot: String,
      allYearsWindowId: String,
      partitions: Int
  ): FactFilesResult =
    val src = LoadFilesJob.openSource(spark, graphRunDir, requiredTables)
    writeFactFiles(spark, src, factFileRoot, allYearsWindowId, partitions)

  /** Writes the fact files of an opened, verified source run (see [[run]]). */
  def writeFactFiles(
      spark: SparkSession,
      src: SourceRun,
      factFileRoot: String,
      allYearsWindowId: String,
      partitions: Int
  ): FactFilesResult =
    require(partitions >= 1, "partitions must be >= 1")
    val window = selectedWindow(src, allYearsWindowId)
    val conf = spark.sparkContext.hadoopConfiguration
    val root0 = new Path(factFileRoot)
    val fs = root0.getFileSystem(conf)
    val raw = rawFs(fs)
    val root = fs.makeQualified(root0)
    val runSegment = FactFilesLayout.runDir(src.graphRunId)
    val outRun = new Path(root, runSegment)
    val staging = new Path(root, s".staging-$runSegment")
    val graphRun = fs.makeQualified(new Path(src.graphRunDir)).toString
    if within(outRun.toString, graphRun) || within(graphRun, outRun.toString) then
      fail(s"fact-file output $outRun must not lie inside (or contain) the graph run $graphRun")
    if fs.exists(outRun) then
      fail(
        s"Fact-file directory $outRun already exists. Fact files are never overwritten: a human " +
          "must move or remove it."
      )
    if fs.exists(staging) then
      fail(s"Staging directory $staging exists (an earlier run stopped). A human must remove it.")

    val (planned, counters) = plan(spark, src, window.windowId)
    try
      // ---- checks (nothing written yet) ----
      val violations = scala.collection.mutable.ArrayBuffer.empty[String]
      def check(what: String, n: Long, examples: => Seq[String]): Unit =
        if n != 0 then violations += s"$what: $n (examples: ${examples.mkString(" | ")})"
      val rowCounts = planned.map { p =>
        val (rows, errors) = p.lines
          .map(l => (1L, if l.error != null then 1L else 0L))
          .fold((0L, 0L))((a, b) => (a._1 + b._1, a._2 + b._2))
        val name = p.documentType.wireName
        check(
          s"$name: rows failing fact-file-v1",
          errors,
          p.lines.filter(_.error != null).map(_.error).take(MaxExamples).toSeq
        )
        check(
          s"$name: rows differ from the selected source rows (${p.expectedRows})",
          rows - p.expectedRows,
          Seq(s"rows=$rows")
        )
        val ids = p.lines.map(_.id)
        check(
          s"$name: duplicate entity IDs",
          rows - ids.distinct().count(),
          new PairRDDFunctions[String, Long](ids.map(i => (i, 1L)))
            .reduceByKey(_ + _)
            .filter(_._2 > 1)
            .map(_._1)
            .take(MaxExamples)
            .toSeq
        )
        p.documentType -> rows
      }.toMap
      if violations.nonEmpty then
        fail(
          s"fact-file export of ${src.graphRunId} refused; nothing was written:\n  - " +
            violations.mkString("\n  - ")
        )

      // ---- write: sorted part files into staging, then one assembled file per type ----
      val staged = planned.zipWithIndex.map { (p, i) =>
        val rows = rowCounts(p.documentType)
        val n = math
          .max(
            1L,
            math
              .min(partitions.toLong, (rows + RowsPerPartitionTarget - 1) / RowsPerPartitionTarget)
          )
          .toInt
        val dir = new Path(staging, f"t$i%02d")
        new OrderedRDDFunctions[String, String, (String, String)](p.lines.map(l => (l.id, l.line)))
          .sortByKey(ascending = true, numPartitions = n)
          .map(_._2)
          .saveAsTextFile(dir.toString)
        val parts = raw
          .listStatus(dir)
          .toVector
          .map(_.getPath)
          .filter(_.getName.startsWith("part-"))
          .sortBy(_.getName)
        p -> parts
      }
      if fs.exists(outRun) then fail(s"Fact-file directory $outRun appeared during the run")
      if !raw.mkdirs(outRun) then fail(s"cannot create $outRun")
      val stats = staged.map { (p, parts) =>
        val dst = new Path(outRun, FactFilesLayout.fileName(p.documentType))
        val (bytes, digest) = concatenate(raw, parts, dst)
        val rel = FactFilesLayout.filePath(src.graphRunId, p.documentType)
        FactFileStats(
          p.documentType,
          FactFileEntry(rel, p.documentType, rowCounts(p.documentType), bytes, digest)
        )
      }
      fs.delete(staging, true)

      val sourceTables = FactFileContract.RequiredFieldSources
        .map(_.tableName)
        .distinct
        .map { name =>
          val t = src.loadTables.getOrElse(name, fail(s"no s3.json entry for table $name"))
          FactSourceTable(t.tableName, t.path, t.schemaVersion, t.rowCount, t.files)
        }
      val manifest = FactFilesManifest(
        schemaVersion = SchemaVersions.FactFilesManifest,
        graphRunId = src.graphRunId,
        selectedWindowId = window.windowId,
        files = stats.map(_.entry),
        sourceTables = sourceTables,
        fieldSources = FactFileContract.RequiredFieldSources
      )
      val json = Wire
        .encode(manifest)
        .fold(e => fail(s"fact-files manifest is invalid: ${errorsText(e)}"), identity)
      val manifestPath = new Path(outRun, FactFilesLayout.ManifestFileName)
      Using.resource(raw.create(manifestPath, false))(
        _.write(json.getBytes(StandardCharsets.UTF_8))
      )
      FactFilesResult(
        src.graphRunId,
        window.windowId,
        outRun.toString,
        manifest,
        LoadFilesJob.sha256(raw, manifestPath),
        stats,
        counters
      )
    finally planned.foreach(_.lines.unpersist(blocking = false))
