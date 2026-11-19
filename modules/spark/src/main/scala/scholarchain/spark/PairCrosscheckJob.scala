package scholarchain.spark

import java.nio.charset.StandardCharsets

import scala.util.Using

import org.apache.hadoop.fs.{ChecksumFileSystem, FileSystem, Path}
import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions.*

import scholarchain.core.model.NamedWindow
import scholarchain.core.wire.SchemaVersions

/** Result of the read-only J08 pair cross-check. Every count is a plain number so the report can be
  * read without Spark; `json` is exactly the text written to `pair-crosscheck.json`.
  */
final case class PairCrosscheckResult(
    graphRunId: String,
    hadoopRunId: String,
    outFile: String,
    counts: Vector[(String, Long)],
    examples: Vector[(String, Vector[String])],
    largestTeam: Vector[(String, String)],
    agreement: Boolean,
    json: String
):
  def count(name: String): Long =
    counts.find(_._1 == name).map(_._2).getOrElse(throw new NoSuchElementException(name))

/** Phase 8 stage `pair-crosscheck` (course rubric: Hadoop coauthor-pair preparation for large
  * teams). A READ-ONLY comparison, explicitly allowed by the human for this purpose: the Phase 6
  * rule that coauthor edges are BUILT only from the J07 publication teams is unchanged, and nothing
  * here feeds any graph table.
  *
  * Inputs: the accepted graph run (its ID from `graph-run-manifest.json`); its `resolves-to`
  * (mention-resolution-v1), all-years `coauthor-support` (coauthor-edge-support-v1) and all-years
  * `coauthor` (coauthor-edge-v3) tables, each verified file by file against
  * `load-manifests/s3.json` before reading ([[LoadFilesJob.openSource]]); and the J08
  * `mention-pair-candidate-v1` output of the Hadoop run the graph run manifest records
  * (`inputRuns.hadoop`), located under the configured Hadoop output root. Every J08 row must carry
  * the J08 schema version and that Hadoop run ID, and the row count must equal the record count in
  * the Hadoop run's `run-outputs.json`.
  *
  * Method: each J08 mention is mapped to its researcher through `resolves-to`; pairs with an
  * unresolved mention are counted and set aside; pairs whose two mentions resolve to one researcher
  * (self-pairs) are counted and dropped; the order is canonicalized (`researcherA < researcherB`,
  * the core `CanonicalPair` rule); pairs of works whose year lies outside the all-years window
  * (yearless works, which the graph assigns to no window) are counted and set aside; the rest is
  * reduced to distinct (researcher pair, work) keys and compared with the all-years support rows.
  * Per researcher pair, the number of distinct J08 works is compared with the all-years edge's
  * `jointPublicationCount`. The largest J08 team is checked key by key.
  *
  * Output: `<root>/run=<graph run hex>/pair-crosscheck.json` (module-internal format
  * `pair-crosscheck-v1`), refused when it exists. No clock, host, or absolute path is written.
  *
  * Driver memory: counts and at most 5 examples per disagreement (sorted, so the file is
  * deterministic). No table content is collected.
  */
object PairCrosscheckJob:
  val StageId: String = "pair-crosscheck"
  val Format: String = "pair-crosscheck-v1"
  val FileName: String = "pair-crosscheck.json"

  /** J08 output directory relative to the Hadoop run directory. */
  val J08Output: String = s"J08-pairs/pairs/${SchemaVersions.MentionPairCandidate}"

  val ResolvesTo = "resolves-to"
  val CoauthorSupport = "coauthor-support"
  val Coauthor = "coauthor"

  val requiredTables: Map[String, String] = Map(
    ResolvesTo -> SchemaVersions.MentionResolution,
    CoauthorSupport -> SchemaVersions.CoauthorEdgeSupport,
    Coauthor -> SchemaVersions.CoauthorEdge
  )

  private val MaxExamples = 5

  private def fail(msg: String): Nothing = throw new IllegalStateException(msg)

  private def readText(fs: FileSystem, p: Path): String =
    Using.resource(fs.open(p))(in => new String(in.readAllBytes(), StandardCharsets.UTF_8))

  private def rawFs(fs: FileSystem): FileSystem = fs match
    case c: ChecksumFileSystem => c.getRawFileSystem
    case other                 => other

  private def within(child: String, parent: String): Boolean =
    val c = child.stripSuffix("/")
    val p = parent.stripSuffix("/")
    c == p || c.startsWith(p + "/")

  /** `(records, sha256)` of one output in a Hadoop `run-outputs.json`. */
  private def runOutput(fs: FileSystem, p: Path, output: String): (Long, String) =
    if !fs.exists(p) then fail(s"$p is missing; the J08 record count cannot be verified")
    val json = ujson.read(readText(fs, p))
    json("jobs").arr.toVector
      .flatMap(_("outputs").arr.toVector)
      .filter(_("output").str == output) match
      case Vector(o) => (o("records").num.toLong, o("sha256").str)
      case Vector()  => fail(s"$p lists no output $output")
      case _         => fail(s"$p lists output $output more than once")

  private def keyString(df: DataFrame): DataFrame =
    df.select(concat_ws("|", col("ra"), col("rb"), col("workId")).as("k"))

  private def examples(df: DataFrame, column: String): Vector[String] =
    df.select(col(column))
      .orderBy(col(column))
      .limit(MaxExamples)
      .collect()
      .toVector
      .map(_.getString(0))

  /** Runs the cross-check and writes `pair-crosscheck.json`. `hadoopOutputRoot` is
    * `scholarchain.spark.inputs.hadoopOutputRoot`; `crosscheckRoot` the output root.
    */
  def run(
      spark: SparkSession,
      graphRunDir: String,
      hadoopOutputRoot: String,
      crosscheckRoot: String,
      allYearsWindowId: String
  ): PairCrosscheckResult =
    val conf = spark.sparkContext.hadoopConfiguration
    val src = LoadFilesJob.openSource(spark, graphRunDir, requiredTables)
    val gm = src.manifest.getOrElse(fail("the graph run manifest was not opened"))
    val window: NamedWindow = FactFilesJob.selectedWindow(src, allYearsWindowId)
    val hex = src.graphRunId.stripPrefix("sc:run:")

    // ---- output location (checked before any work) ----
    val root0 = new Path(crosscheckRoot)
    val ofs = root0.getFileSystem(conf)
    val root = ofs.makeQualified(root0)
    val outDir = new Path(root, s"run=$hex")
    val outFile = new Path(outDir, FileName)
    val graphRun = ofs.makeQualified(new Path(src.graphRunDir)).toString
    if within(outDir.toString, graphRun) || within(graphRun, outDir.toString) then
      fail(s"cross-check output $outDir must not lie inside (or contain) the graph run $graphRun")
    if ofs.exists(outFile) then
      fail(s"$outFile already exists. Cross-check results are never overwritten.")

    // ---- the recorded Hadoop run and its J08 output ----
    val hadoopRunId = gm.inputRuns.getOrElse(
      GraphInputs.HadoopRole,
      fail(s"graph run ${src.graphRunId} records no '${GraphInputs.HadoopRole}' input run")
    )
    val erRunId = gm.inputRuns.getOrElse(GraphInputs.EntityResolutionRole, "")
    val hadoopRunDir = GraphInputs.locateHadoopRun(new Path(hadoopOutputRoot), hadoopRunId, conf)
    val hfs = hadoopRunDir.getFileSystem(conf)
    val hm = GraphInputs.manifest(hfs, new Path(hadoopRunDir, "run-manifest.json"))
    if hm.runId != hadoopRunId then
      fail(s"Hadoop run manifest in $hadoopRunDir names run ${hm.runId}, not $hadoopRunId")
    val (expectedRecords, j08Digest) =
      runOutput(hfs, new Path(hadoopRunDir, "run-outputs.json"), J08Output)
    val j08Path = new Path(hadoopRunDir, J08Output)
    if !hfs.exists(j08Path) then fail(s"J08 output $j08Path is missing")
    val j08 = GraphInputs.readJson(spark, j08Path.toString, Schemas.mentionPairCandidate)
    val j08Records = j08.count()
    if j08Records != expectedRecords then
      fail(s"J08 output has $j08Records records, run-outputs.json $expectedRecords")
    val badRows = j08
      .where(
        !(col("schemaVersion") <=> lit(SchemaVersions.MentionPairCandidate)) ||
          !(col("provenance.runId") <=> lit(hadoopRunId)) ||
          col("workId").isNull || col("mentionA").isNull || col("mentionB").isNull
      )
      .count()
    if badRows > 0 then
      fail(
        s"J08: $badRows rows do not carry ${SchemaVersions.MentionPairCandidate}, run " +
          s"$hadoopRunId, a work ID and two mention IDs"
      )

    // ---- resolution ----
    val res = src.tables(ResolvesTo).select("mentionId", "researcherId")
    val resRows = res.count()
    val resDistinct = res.select("mentionId").distinct().count()
    if resRows != resDistinct then
      fail(s"$ResolvesTo maps ${resRows - resDistinct} mention(s) to more than one researcher")

    // J08 internal consistency: C(n, 2) pairs per work, one team size per work.
    val perWork = j08
      .groupBy("workId")
      .agg(count(lit(1)).as("n"), min("teamSize").as("t0"), max("teamSize").as("t1"))
    val pairsPerWorkMismatch = perWork
      .where(
        col("t0") =!= col("t1") ||
          col("n") =!= (col("t0").cast("long") * (col("t0").cast("long") - 1) / 2).cast("long")
      )
      .count()

    val resA = res.select(col("mentionId").as("mentionA"), col("researcherId").as("rA"))
    val resB = res.select(col("mentionId").as("mentionB"), col("researcherId").as("rB"))
    val mapped = GraphColumns.materialize(
      j08
        .select("workId", "year", "teamSize", "mentionA", "mentionB")
        .join(resA, Seq("mentionA"), "left")
        .join(resB, Seq("mentionB"), "left")
    )
    val unresolved = mapped.where(col("rA").isNull || col("rB").isNull).count()
    val resolved = mapped.where(col("rA").isNotNull && col("rB").isNotNull)
    val selfPairs = resolved.where(col("rA") === col("rB")).count()
    val canonical = resolved
      .where(col("rA") =!= col("rB"))
      .select(
        least(col("rA"), col("rB")).as("ra"),
        greatest(col("rA"), col("rB")).as("rb"),
        col("workId"),
        col("year"),
        col("teamSize")
      )
    val inWindow =
      col("year").isNotNull && col("year") >= window.window.startYear &&
        col("year") <= window.window.endYear
    val outsideWindow = canonical.where(!inWindow).count()
    val j08Keys = GraphColumns.materialize(
      canonical.where(inWindow).select("ra", "rb", "workId").distinct()
    )
    val j08KeyCount = j08Keys.count()

    // ---- Spark side (all-years window) ----
    val inAll = col("windowId") === lit(window.windowId)
    val support = src
      .tables(CoauthorSupport)
      .where(inAll)
      .select(col("researcherA").as("ra"), col("researcherB").as("rb"), col("workId"))
    val supportRows = support.count()
    val sparkKeys = GraphColumns.materialize(support.distinct())
    val sparkKeyCount = sparkKeys.count()

    val onlyJ08 = keyString(j08Keys.exceptAll(sparkKeys))
    val onlySpark = keyString(sparkKeys.exceptAll(j08Keys))
    val onlyJ08Count = onlyJ08.count()
    val onlySparkCount = onlySpark.count()

    // ---- per pair: joint publication counts ----
    val j08Pairs = j08Keys.groupBy("ra", "rb").agg(count(lit(1)).as("j08Works"))
    val edges = src
      .tables(Coauthor)
      .where(inAll)
      .select(
        col("researcherA").as("ra"),
        col("researcherB").as("rb"),
        col("jointPublicationCount").as("sparkJpc")
      )
    val joined = GraphColumns.materialize(j08Pairs.join(edges, Seq("ra", "rb"), "full_outer"))
    val j08PairCount = j08Pairs.count()
    val edgeCount = edges.count()
    val pairsOnlyJ08 = joined.where(col("sparkJpc").isNull)
    val edgesOnlySpark = joined.where(col("j08Works").isNull)
    val differing = joined
      .where(
        col("sparkJpc").isNotNull && col("j08Works").isNotNull && col("sparkJpc") =!= col(
          "j08Works"
        )
      )
    val pairText = (df: DataFrame) =>
      df.select(
        concat_ws(
          "|",
          col("ra"),
          col("rb"),
          concat(lit("j08="), coalesce(col("j08Works").cast("string"), lit("-"))),
          concat(lit("spark="), coalesce(col("sparkJpc").cast("string"), lit("-")))
        ).as("k")
      )
    val pairsOnlyJ08Count = pairsOnlyJ08.count()
    val edgesOnlySparkCount = edgesOnlySpark.count()
    val differingCount = differing.count()

    // ---- largest team ----
    val largest = j08
      .select("workId", "teamSize")
      .orderBy(col("teamSize").desc, col("workId").asc)
      .limit(1)
      .collect()
      .headOption
    val largestTeam: Vector[(String, String)] = largest match
      case None    => Vector("workId" -> "", "teamSize" -> "0")
      case Some(r) =>
        val wid = r.getString(0)
        val size = r.getInt(1)
        val jk = j08Keys.where(col("workId") === lit(wid))
        val sk = sparkKeys.where(col("workId") === lit(wid))
        Vector(
          "workId" -> wid,
          "teamSize" -> size.toString,
          "j08MentionPairs" -> j08.where(col("workId") === lit(wid)).count().toString,
          "j08Keys" -> jk.count().toString,
          "sparkKeys" -> sk.count().toString,
          "keysOnlyInJ08" -> jk.exceptAll(sk).count().toString,
          "keysOnlyInSpark" -> sk.exceptAll(jk).count().toString
        )

    val sparkSelfCounter = gm.counters.get("selfPairsDropped.allWorks")
    val counts = Vector(
      "j08PairsRead" -> j08Records,
      "j08PairsPerWorkMismatch" -> pairsPerWorkMismatch,
      "pairsWithUnresolvedMention" -> unresolved,
      "selfPairsDropped" -> selfPairs,
      "pairsOutsideWindow" -> outsideWindow,
      "j08DistinctKeys" -> j08KeyCount,
      "sparkSupportRows" -> supportRows,
      "sparkDistinctKeys" -> sparkKeyCount,
      "keysOnlyInJ08" -> onlyJ08Count,
      "keysOnlyInSpark" -> onlySparkCount,
      "j08ResearcherPairs" -> j08PairCount,
      "sparkEdges" -> edgeCount,
      "pairsOnlyInJ08" -> pairsOnlyJ08Count,
      "edgesOnlyInSpark" -> edgesOnlySparkCount,
      "edgesWithDifferentJointPublicationCount" -> differingCount
    ) ++ sparkSelfCounter.map(v => "sparkSelfPairsDroppedCounter" -> v).toVector
    val ex = Vector(
      "keysOnlyInJ08" -> examples(onlyJ08, "k"),
      "keysOnlyInSpark" -> examples(onlySpark, "k"),
      "pairsOnlyInJ08" -> examples(pairText(pairsOnlyJ08), "k"),
      "edgesOnlyInSpark" -> examples(pairText(edgesOnlySpark), "k"),
      "edgesWithDifferentJointPublicationCount" -> examples(pairText(differing), "k")
    )
    val agreement =
      onlyJ08Count == 0 && onlySparkCount == 0 && differingCount == 0 &&
        pairsOnlyJ08Count == 0 && edgesOnlySparkCount == 0 && unresolved == 0 &&
        pairsPerWorkMismatch == 0 && supportRows == sparkKeyCount &&
        sparkSelfCounter.forall(_ == selfPairs)

    val tableInfo = (name: String) =>
      val t = src.loadTables(name)
      ujson.Obj(
        "tableName" -> t.tableName,
        "path" -> t.path,
        "schemaVersion" -> t.schemaVersion,
        "rowCount" -> ujson.Num(t.rowCount.toDouble),
        "filesVerified" -> t.files.size
      )
    val doc = ujson.Obj(
      "format" -> Format,
      "graphRunId" -> src.graphRunId,
      "graphPolicyVersion" -> gm.graphPolicyVersion,
      "hadoopRunId" -> hadoopRunId,
      "entityResolutionRunId" -> erRunId,
      "windowId" -> window.windowId,
      "window" -> ujson.Obj(
        "startYear" -> window.window.startYear,
        "endYear" -> window.window.endYear
      ),
      "edgeBuildingRule" ->
        ("Coauthor edges are built only from J07 publication teams (Phase 6 ruling); J08 is read " +
          "only for this comparison and feeds no graph table."),
      "inputs" -> ujson.Obj(
        "j08" -> ujson.Obj(
          "output" -> J08Output,
          "schemaVersion" -> SchemaVersions.MentionPairCandidate,
          "records" -> ujson.Num(j08Records.toDouble),
          "runOutputsRecords" -> ujson.Num(expectedRecords.toDouble),
          "runOutputsSha256" -> j08Digest
        ),
        "graphTables" -> ujson.Arr(
          requiredTables.keys.toVector.sorted.map(tableInfo)*
        )
      ),
      "counts" -> ujson.Obj.from(counts.map((k, v) => k -> ujson.Num(v.toDouble))),
      "largestTeam" -> ujson.Obj.from(largestTeam.map((k, v) => k -> ujson.Str(v))),
      "examples" -> ujson.Obj.from(ex.map((k, v) => k -> ujson.Arr(v.map(ujson.Str(_))*))),
      "agreement" -> agreement
    )
    val json = ujson.write(doc, indent = 2) + "\n"
    val raw = rawFs(ofs)
    if !raw.mkdirs(outDir) then fail(s"cannot create $outDir")
    Using.resource(raw.create(outFile, false))(_.write(json.getBytes(StandardCharsets.UTF_8)))
    PairCrosscheckResult(
      src.graphRunId,
      hadoopRunId,
      outFile.toString,
      counts,
      ex,
      largestTeam,
      agreement,
      json
    )
