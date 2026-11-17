package scholarchain.spark

import scala.collection.immutable.SortedSet

import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.ids.PathEvidenceId
import scholarchain.core.model.*
import scholarchain.core.wire.SchemaVersions

/** Outputs of job 5.
  *
  * @param evidence
  *   the benchmark path evidence as core records (bounded by the benchmark pair rule and
  *   `paths.maxSources`), kept on the driver for the path facts of job 10.
  * @param evidenceTable
  *   the same records as path-evidence-v1 rows (flattened window columns).
  * @param distance
  *   distance-estimate-v1 rows (flattened window columns): one for the largest all-years component,
  *   none when the window has no researcher.
  */
final case class PathsOutput(
    evidence: Vector[PathEvidence],
    evidenceTable: DataFrame,
    distance: DataFrame
)

/** Job 5: bounded shortest paths and a sampled distance estimate on the all-years window.
  *
  * Benchmark pairs (canonical order, source = the smaller ID): every pair among the top
  * `benchmark.topK` researchers by all-years distinct coauthors (ties: smallest ID); `randomPairs`
  * pairs formed from the first 2 x `randomPairs` all-years researchers in seeded order (SHA-256 of
  * `"<seed>:<id>"`, then ID), paired consecutively; and the configured explicit pairs whose two
  * researchers exist in the window. A pair chosen by several rules lists every rule. At most
  * `paths.maxSources` distinct sources are searched: pairs are admitted in the order explicit,
  * top-K, random (then by IDs) while their source fits, and the rest are counted as dropped.
  *
  * Search: one multi-source bounded BFS ([[BoundedBfs]]) over the undirected all-years coauthor
  * edges, unweighted hops, depth <= `paths.maxDepth`, smallest-ID parent. A target not reached is
  * NOT_CONNECTED_WITHIN_MAX_DEPTH (explicitly recorded; it may be connected farther away). A
  * reached target's path is read back from the BFS tree by a distributed walk (at most `maxDepth`
  * broadcast joins); only the bounded paths reach the driver. Each hop carries the all-years edge's
  * weight, years, and representative works.
  *
  * Distance estimate: BFS from `distance.sampleSize` sources of the largest all-years component,
  * chosen in seeded order (SHA-256 of `"<seed>:<id>"`, then ID), truncated at `distance.depthCap`
  * hops. The histogram counts (source, target) pairs by distance; the average path length and the
  * 90th-percentile effective diameter are over reached pairs only, so they are lower bounds when
  * pairs remain unreached at the cap (`truncated`). It is a sample of sources, not all pairs.
  */
object PathsJob:

  val hopSchema: StructType = StructType(
    Seq(
      StructField("fromResearcherId", StringType, nullable = false),
      StructField("toResearcherId", StringType, nullable = false),
      StructField("edgeId", StringType, nullable = false),
      StructField("jointPublicationCount", LongType, nullable = false),
      StructField("firstCollaborationYear", IntegerType, nullable = false),
      StructField("lastCollaborationYear", IntegerType, nullable = false),
      StructField(
        "representativeWorkIds",
        ArrayType(StringType, containsNull = false),
        nullable = false
      )
    )
  )

  val evidenceSchema: StructType = StructType(
    Seq(
      StructField("schemaVersion", StringType, nullable = false),
      StructField("pathEvidenceId", StringType, nullable = false),
      StructField("windowId", StringType, nullable = false),
      StructField("windowStartYear", IntegerType, nullable = false),
      StructField("windowEndYear", IntegerType, nullable = false),
      StructField("sourceResearcherId", StringType, nullable = false),
      StructField("targetResearcherId", StringType, nullable = false),
      StructField("selections", ArrayType(StringType, containsNull = false), nullable = false),
      StructField("maxDepth", IntegerType, nullable = false),
      StructField("status", StringType, nullable = false),
      StructField("hopCount", IntegerType, nullable = true),
      StructField("researcherIds", ArrayType(StringType, containsNull = false), nullable = false),
      StructField("hops", ArrayType(hopSchema, containsNull = false), nullable = false)
    )
  )

  val distanceSchema: StructType = StructType(
    Seq(
      StructField("schemaVersion", StringType, nullable = false),
      StructField("windowId", StringType, nullable = false),
      StructField("windowStartYear", IntegerType, nullable = false),
      StructField("windowEndYear", IntegerType, nullable = false),
      StructField("componentId", StringType, nullable = false),
      StructField("componentSize", LongType, nullable = false),
      StructField("requestedSources", IntegerType, nullable = false),
      StructField("sourcesUsed", IntegerType, nullable = false),
      StructField("seed", LongType, nullable = false),
      StructField("depthCap", IntegerType, nullable = false),
      StructField(
        "distanceHistogram",
        ArrayType(
          StructType(
            Seq(
              StructField("distance", IntegerType, nullable = false),
              StructField("pairCount", LongType, nullable = false)
            )
          ),
          containsNull = false
        ),
        nullable = false
      ),
      StructField("unreachedWithinCap", LongType, nullable = false),
      StructField("estimatedAveragePathLength", DoubleType, nullable = true),
      StructField("effectiveDiameter90", IntegerType, nullable = true),
      StructField("truncated", BooleanType, nullable = false)
    )
  )

  /** A benchmark pair (canonical `a < b`) and the rules that chose it. */
  final case class BenchmarkPair(a: String, b: String, selections: Set[PathSelection])

  /** Admission priority when the source cap applies: explicit, then top-K, then random. */
  private def priority(p: BenchmarkPair): Int =
    if p.selections(PathSelection.EXPLICIT) then 0
    else if p.selections(PathSelection.TOP_K) then 1
    else 2

  private def canonical(x: String, y: String): (String, String) = if x < y then (x, y) else (y, x)

  /** Merges the three rules' pairs and applies the source cap (pure; unit-tested). Returns the
    * admitted pairs in admission order and the number dropped by the cap.
    */
  def admit(
      topK: Seq[(String, String)],
      random: Seq[(String, String)],
      explicit: Seq[(String, String)],
      maxSources: Int
  ): (Vector[BenchmarkPair], Int) =
    val tagged = topK.map(_ -> PathSelection.TOP_K) ++ random.map(_ -> PathSelection.RANDOM) ++
      explicit.map(_ -> PathSelection.EXPLICIT)
    val merged = tagged
      .collect { case ((x, y), s) if x != y => canonical(x, y) -> s }
      .groupBy(_._1)
      .map((k, v) => BenchmarkPair(k._1, k._2, v.map(_._2).toSet))
      .toVector
      .sortBy(p => (priority(p), p.a, p.b))
    var sources = SortedSet.empty[String]
    val admitted = Vector.newBuilder[BenchmarkPair]
    var dropped = 0
    merged.foreach { p =>
      if sources(p.a) || sources.size < maxSources then
        sources += p.a
        admitted += p
      else dropped += 1
    }
    (admitted.result(), dropped)

  /** Distribution statistics of a distance histogram (pure; unit-tested): the mean distance over
    * reached pairs and the smallest distance covering at least 90% of them.
    */
  def statistics(histogram: Vector[DistanceCount]): (Option[Double], Option[Int]) =
    val reached = histogram.map(d => BigInt(d.pairCount)).sum
    if reached == 0 then (None, None)
    else
      val mean = histogram.map(d => BigDecimal(d.distance) * BigDecimal(d.pairCount)).sum /
        BigDecimal(reached)
      val cumulative = histogram.scanLeft(BigInt(0))(_ + _.pairCount).tail
      val p90 = histogram.zip(cumulative).collectFirst {
        case (d, cum) if cum * 10 >= reached * 9 => d.distance
      }
      (Some(mean.toDouble), p90)

  def run(
      spark: SparkSession,
      coauthor: CoauthorResult,
      breadth: DataFrame,
      components: ComponentsOutput,
      settings: GraphSettings,
      ctx: RunContext,
      ledger: RunLedger
  ): PathsOutput =
    val cfg = settings.spark
    val w = WindowSpec.of(cfg.allYearsWindow)
    val researchers =
      breadth.where(col("windowId") === lit(w.windowId)).select(col("researcherId").as("id"))
    val windowEdges = coauthor.edges.where(col("windowId") === lit(w.windowId))
    val adjacency = GraphColumns.materialize(
      windowEdges
        .select(col("researcherA").as("id"), col("researcherB").as("nbr"))
        .union(windowEdges.select(col("researcherB").as("id"), col("researcherA").as("nbr")))
    )

    // ---- Benchmark pairs (top-N collects with N from configuration) --------------------------
    val topIds = breadth
      .where(col("windowId") === lit(w.windowId))
      .orderBy(col("distinctCoauthorCount").desc, col("researcherId"))
      .limit(cfg.benchmark.topK)
      .select("researcherId")
      .collect()
      .map(_.getString(0))
      .toVector
    val topPairs = for
      i <- topIds.indices
      j <- topIds.indices
      if i < j
    yield (topIds(i), topIds(j))
    val randomIds = researchers
      .orderBy(GraphColumns.seededOrder(cfg.benchmark.seed, col("id")), col("id"))
      .limit(2 * cfg.benchmark.randomPairs)
      .collect()
      .map(_.getString(0))
      .toVector
    val randomPairs = randomIds.grouped(2).collect { case Vector(x, y) => (x, y) }.toVector
    val explicitIds = cfg.benchmark.explicitPairs.flatMap(p => Seq(p.a, p.b)).distinct
    val knownExplicit =
      if explicitIds.isEmpty then Set.empty[String]
      else
        researchers
          .where(col("id").isin(explicitIds*))
          .collect()
          .map(_.getString(0))
          .toSet
    val (explicitKnown, explicitUnknown) =
      cfg.benchmark.explicitPairs.partition(p => knownExplicit(p.a) && knownExplicit(p.b))
    ledger.count("benchmarkExplicitPairsUnknownResearcher", explicitUnknown.size.toLong)
    if explicitUnknown.nonEmpty then
      ledger.note(
        "benchmarkExplicitPairsSkipped",
        explicitUnknown.map(p => s"${p.a}|${p.b}").mkString(", ")
      )
    val (pairs, dropped) = admit(
      topPairs,
      randomPairs,
      explicitKnown.map(p => (p.a, p.b)),
      cfg.paths.maxSources
    )
    ledger.count("benchmarkPairs", pairs.size.toLong)
    ledger.count("benchmarkPairsDroppedBySourceCap", dropped.toLong)
    ledger.count("benchmarkSources", pairs.map(_.a).distinct.size.toLong)

    // ---- Bounded BFS from the benchmark sources ------------------------------------------------
    val pairSchema = StructType(
      Seq(
        StructField("source", StringType, nullable = false),
        StructField("target", StringType, nullable = false)
      )
    )
    val pairsDf = spark.createDataFrame(
      spark.sparkContext.parallelize(pairs.map(p => Row(p.a, p.b)), 1),
      pairSchema
    )
    val paths: Map[(String, String), Vector[String]] =
      if pairs.isEmpty then Map.empty
      else
        val bfs = BoundedBfs.run(
          adjacency,
          pairsDf.select("source").distinct(),
          cfg.paths.maxDepth,
          cfg.checkpointInterval
        )
        ledger.count("pathBfsDepthRun", bfs.depthRun.toLong)
        ledger.count("pathBfsVisitedRows", bfs.visited.count())
        val walked = walk(bfs.visited, pairsDf, cfg.paths.maxDepth, cfg.checkpointInterval)
        bfs.release()
        walked

    // ---- Hop evidence from the all-years edges (bounded: pairs x maxDepth rows) ---------------
    val hopKeys = paths.values.toVector
      .flatMap(_.sliding(2).collect { case Vector(x, y) =>
        canonical(x, y)
      })
      .distinct
    val hopEdges: Map[(String, String), Row] =
      if hopKeys.isEmpty then Map.empty
      else
        val keys = spark.createDataFrame(
          spark.sparkContext.parallelize(hopKeys.map((x, y) => Row(x, y)), 1),
          StructType(
            Seq(
              StructField("researcherA", StringType, nullable = false),
              StructField("researcherB", StringType, nullable = false)
            )
          )
        )
        windowEdges
          .join(broadcast(keys), Seq("researcherA", "researcherB"))
          .select(
            "researcherA",
            "researcherB",
            "edgeId",
            "jointPublicationCount",
            "firstCollaborationYear",
            "lastCollaborationYear",
            "representativeWorkIds"
          )
          .collect()
          .map(r => (r.getString(0), r.getString(1)) -> r)
          .toMap
    ledger.zero(
      "pathHopsHaveEdges",
      hopKeys.count(k => !hopEdges.contains(k)).toLong,
      "path hops without an all-years coauthor edge"
    )

    val provenance = Provenance(
      Vector(SourceRef(SourceType.DBLP, "", ctx.dblpSnapshot)),
      ctx.graphRunId,
      Some(ctx.policyVersion),
      None,
      None,
      SchemaVersions.PathEvidence
    )
    val evidence = pairs.map { p =>
      val id = PathEvidenceId
        .of(w.timeWindow, settings.policyVersion, p.a, p.b, cfg.paths.maxDepth)
        .fold(e => throw new IllegalStateException(s"path evidence ID: $e"), identity)
      val selections = PathSelection.values.filter(p.selections).toVector
      val base = PathEvidence(
        schemaVersion = SchemaVersions.PathEvidence,
        pathEvidenceId = id,
        windowId = w.windowId,
        window = w.timeWindow,
        sourceResearcherId = p.a,
        targetResearcherId = p.b,
        selections = selections,
        maxDepth = cfg.paths.maxDepth,
        status = PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH,
        hopCount = None,
        researcherIds = Vector.empty,
        hops = Vector.empty,
        provenance =
          provenance.copy(sources = Vector(SourceRef(SourceType.DBLP, id, ctx.dblpSnapshot)))
      )
      paths.get((p.a, p.b)) match
        case None       => base
        case Some(path) =>
          val hops = path
            .sliding(2)
            .collect { case Vector(x, y) =>
              val r = hopEdges(canonical(x, y))
              PathHop(
                fromResearcherId = x,
                toResearcherId = y,
                edgeId = r.getString(2),
                jointPublicationCount = r.getLong(3),
                firstCollaborationYear = r.getInt(4),
                lastCollaborationYear = r.getInt(5),
                representativeWorkIds = r.getSeq[String](6).toVector
              )
            }
            .toVector
          base.copy(
            status = PathStatus.CONNECTED,
            hopCount = Some(path.size - 1),
            researcherIds = path,
            hops = hops
          )
    }
    ledger.count("pathsConnected", evidence.count(_.status == PathStatus.CONNECTED).toLong)
    ledger.count(
      "pathsNotConnectedWithinMaxDepth",
      evidence.count(_.status == PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH).toLong
    )
    evidence.foreach(e =>
      ledger.note(
        s"path ${e.sourceResearcherId} -> ${e.targetResearcherId}",
        s"${e.status} ${e.hopCount.fold("")(n => s"$n hops ")}" +
          s"[${e.selections.mkString(",")}] ${e.researcherIds.mkString(" > ")}"
      )
    )
    val evidenceRows = evidence.map { e =>
      Row(
        e.schemaVersion,
        e.pathEvidenceId,
        e.windowId,
        e.window.startYear,
        e.window.endYear,
        e.sourceResearcherId,
        e.targetResearcherId,
        e.selections.map(_.toString),
        e.maxDepth,
        e.status.toString,
        e.hopCount.map(Int.box).orNull,
        e.researcherIds,
        e.hops.map(h =>
          Row(
            h.fromResearcherId,
            h.toResearcherId,
            h.edgeId,
            h.jointPublicationCount,
            h.firstCollaborationYear,
            h.lastCollaborationYear,
            h.representativeWorkIds
          )
        )
      )
    }
    val evidenceTable = spark
      .createDataFrame(spark.sparkContext.parallelize(evidenceRows, 1), evidenceSchema)
      .withColumn(
        "provenance",
        GraphColumns.provenance(ctx, col("pathEvidenceId"), SchemaVersions.PathEvidence)
      )

    PathsOutput(
      evidence,
      evidenceTable,
      distanceEstimate(spark, adjacency, components, w, settings, ctx, ledger)
    )

  /** Reads each reached target's path back from the BFS tree: a walk from the target along parent
    * pointers to the source, one broadcast join per hop. Returns source-to-target paths of the
    * reached pairs (bounded: benchmark pairs x (maxDepth + 1) IDs).
    */
  private def walk(
      visited: DataFrame,
      pairs: DataFrame,
      maxDepth: Int,
      checkpointInterval: Int
  ): Map[(String, String), Vector[String]] =
    val tree = visited.select(col("source"), col("node").as("cur"), col("parent").as("next"))
    var stateCut = Cut.local(
      tree
        .join(broadcast(pairs.select(col("source"), col("target").as("cur"))), Seq("source", "cur"))
        .select(
          col("source"),
          col("cur").as("target"),
          array(col("cur")).as("reversed"),
          col("next").as("cur")
        )
    )
    var step = 0
    while step < maxDepth && !stateCut.df.where(col("cur").isNotNull).isEmpty do
      step += 1
      val state = stateCut.df
      val done = state.where(col("cur").isNull)
      val active = state.where(col("cur").isNotNull)
      val stepped = tree
        .join(broadcast(active), Seq("source", "cur"))
        .select(
          col("source"),
          col("target"),
          concat(col("reversed"), array(col("cur"))).as("reversed"),
          col("next").as("cur")
        )
      val next = Cut.step(done.union(stepped), step, checkpointInterval)
      stateCut.release()
      stateCut = next
    val walked = stateCut.df
      .where(col("cur").isNull)
      .collect()
      .map(r => (r.getString(0), r.getString(1)) -> r.getSeq[String](2).toVector.reverse)
      .toMap
    stateCut.release()
    walked

  private def distanceEstimate(
      spark: SparkSession,
      adjacency: DataFrame,
      components: ComponentsOutput,
      w: WindowSpec,
      settings: GraphSettings,
      ctx: RunContext,
      ledger: RunLedger
  ): DataFrame =
    val d = settings.spark.distance
    val largest = components.membership
      .where(col("windowId") === lit(w.windowId) && col("inLargestComponent"))
      .select(col("researcherId").as("id"), col("componentId"), col("componentSize"))
    val info = largest.select("componentId", "componentSize").limit(1).collect().headOption
    val rows = info.toVector.map { head =>
      val componentId = head.getString(0)
      val componentSize = head.getLong(1)
      val sources = largest
        .orderBy(GraphColumns.seededOrder(d.seed, col("id")), col("id"))
        .limit(d.sampleSize)
        .select(col("id").as("source"))
        .collect()
        .map(_.getString(0))
        .toVector
      val sourcesDf = spark.createDataFrame(
        spark.sparkContext.parallelize(sources.map(Row(_)), 1),
        StructType(Seq(StructField("source", StringType, nullable = false)))
      )
      val bfs = BoundedBfs.run(adjacency, sourcesDf, d.depthCap, settings.spark.checkpointInterval)
      val histogram = bfs.visited
        .where(col("dist") > 0)
        .groupBy("dist")
        .agg(count(lit(1)).as("n"))
        .collect()
        .map(r => DistanceCount(r.getInt(0), r.getLong(1)))
        .toVector
        .sortBy(_.distance)
      bfs.release()
      val reached = histogram.map(_.pairCount).sum
      val unreached = sources.size.toLong * (componentSize - 1) - reached
      val (mean, p90) = statistics(histogram)
      ledger.count("distanceSourcesUsed", sources.size.toLong)
      ledger.count("distanceReachedPairs", reached)
      ledger.count("distanceUnreachedWithinCap", unreached)
      ledger.zero(
        "distanceReachedWithinComponent",
        math.max(0L, -unreached),
        "reached pairs beyond sourcesUsed x (componentSize - 1)"
      )
      ledger.note(
        "distanceEstimate",
        s"component $componentId (size $componentSize), ${sources.size} sources, cap ${d.depthCap}: " +
          s"histogram ${histogram.map(h => s"${h.distance}:${h.pairCount}").mkString(" ")}, " +
          s"mean ${mean.getOrElse("n/a")}, p90 ${p90.getOrElse("n/a")}, unreached $unreached" +
          (if unreached > 0 then " (TRUNCATED at the depth cap)" else "")
      )
      Row(
        SchemaVersions.DistanceEstimate,
        w.windowId,
        w.startYear,
        w.endYear,
        componentId,
        componentSize,
        d.sampleSize,
        sources.size,
        d.seed,
        d.depthCap,
        histogram.map(h => Row(h.distance, h.pairCount)),
        unreached,
        mean.map(Double.box).orNull,
        p90.map(Int.box).orNull,
        unreached > 0
      )
    }
    if rows.isEmpty then ledger.count("distanceSourcesUsed", 0L)
    spark
      .createDataFrame(spark.sparkContext.parallelize(rows, 1), distanceSchema)
      .withColumn(
        "provenance",
        GraphColumns.provenance(ctx, col("componentId"), SchemaVersions.DistanceEstimate)
      )
