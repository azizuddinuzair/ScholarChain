package scholarchain.spark

import java.nio.charset.StandardCharsets

import scala.util.Using

import org.apache.hadoop.fs.Path
import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.storage.StorageLevel

import scholarchain.core.ids.GraphRunId
import org.apache.spark.sql.functions.col

import scholarchain.core.model.{GraphRunManifest, LoadManifest}
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Pipeline stages, in run order. Each stage needs the stages before it. */
enum Stage(val id: String):
  /** Job 1: identity and authorship. */
  case Identity extends Stage("identity")

  /** Job 2: coauthor graph per window. */
  case Coauthor extends Stage("coauthor")

  /** Job 3: breadth and team size. */
  case Breadth extends Stage("breadth")

  /** Job 4: connected components. */
  case Components extends Stage("components")

  /** Job 5: benchmark paths and the distance estimate (all-years window). */
  case Paths extends Stage("paths")

  /** Job 6: label-propagation communities per window. */
  case Communities extends Stage("communities")

  /** Job 7: participation coefficient and cross-community degree per window. */
  case Bridges extends Stage("bridges")

  /** Job 8: coreness per window. */
  case Coreness extends Stage("coreness")

  /** Job 9: temporal trend table and per-researcher deltas. */
  case Temporal extends Stage("temporal")

  /** Job 10: semantic-context facts. */
  case Facts extends Stage("facts")

  /** Job 11: load manifests (every table is already written as partitioned Parquet). */
  case Export extends Stage("export")

object Stage:
  /** Parses a comma-separated stage list. Every listed stage needs all stages before it. */
  def parse(spec: String): Either[String, Vector[Stage]] =
    val ids = spec.split(",").map(_.trim).filter(_.nonEmpty).toVector
    val unknown = ids.filterNot(id => values.exists(_.id == id))
    if ids.isEmpty then Left("no stage listed")
    else if unknown.nonEmpty then
      Left(s"unknown stage(s) ${unknown.mkString(", ")}; known: ${values.map(_.id).mkString(", ")}")
    else
      val chosen = values.filter(s => ids.contains(s.id)).toVector
      val last = chosen.map(_.ordinal).max
      val missing = values.take(last + 1).filterNot(chosen.contains)
      if missing.nonEmpty then
        Left(
          s"stage(s) ${missing.map(_.id).mkString(", ")} must also run (each stage needs the earlier ones)"
        )
      else Right(chosen)

/** Result of a pipeline run (DataFrames are returned for tests and later stages). */
final case class PipelineResult(
    graphRunId: String,
    runDir: String,
    ledger: RunLedger,
    manifest: GraphRunManifest,
    identity: Option[IdentityResult],
    coauthor: Option[CoauthorResult],
    breadth: Option[DataFrame],
    components: Option[ComponentsOutput],
    metrics: Option[DataFrame],
    paths: Option[PathsOutput] = None,
    communities: Option[CommunitiesOutput] = None,
    bridges: Option[DataFrame] = None,
    cores: Option[DataFrame] = None,
    temporal: Option[TemporalOutput] = None,
    facts: Option[FactsOutput] = None,
    loadManifests: Vector[LoadManifest] = Vector.empty
)

/** Runs the graph jobs in order, writes their tables under `<outputRoot>/run=<graph run hex>/`, and
  * writes the graph run manifest (`graph-run-manifest.json`) last.
  */
object GraphPipeline:
  val ManifestFile = "graph-run-manifest.json"

  def graphRunId(inputs: GraphInputs, settings: GraphSettings): String =
    GraphRunId
      .of(inputs.inputRuns, settings.configHash, settings.policyVersion)
      .fold(e => throw new IllegalStateException(s"graph run ID: $e"), identity)

  def run(
      spark: SparkSession,
      inputs: GraphInputs,
      settings: GraphSettings,
      outputRoot: String,
      stages: Vector[Stage],
      codeVersion: String
  ): PipelineResult =
    val runId = graphRunId(inputs, settings)
    val runDir = s"${outputRoot.stripSuffix("/")}/run=${runId.stripPrefix("sc:run:")}"
    val runPath = new Path(runDir)
    val fs = runPath.getFileSystem(spark.sparkContext.hadoopConfiguration)
    if fs.exists(runPath) then
      throw new IllegalStateException(
        s"Graph run directory $runDir already exists. Graph outputs are never overwritten: a " +
          "human must move or remove it, or change the inputs or configuration."
      )
    val ctx = RunContext(runId, inputs.dblpSnapshot, settings.policyVersion)
    val layout = GraphLayout(runDir)
    val ledger = new RunLedger
    val listener = new StageMetricsListener
    spark.sparkContext.addSparkListener(listener)
    try
      val in = persistInputs(inputs)
      checkInputCounts(in, ledger)
      val has = stages.toSet

      val identity = Option.when(has(Stage.Identity)) {
        val r = IdentityJob.run(spark, in, settings, ctx, ledger)
        layout.write(
          ledger,
          r.researchers,
          "researcher",
          layout.node("researcher"),
          SchemaVersions.CanonicalResearcher,
          windowed = false
        )
        layout.write(
          ledger,
          r.works,
          "work",
          layout.node("work"),
          SchemaVersions.Work,
          windowed = false
        )
        layout.write(
          ledger,
          r.venues,
          "venue",
          layout.node("venue"),
          SchemaVersions.Venue,
          windowed = false
        )
        layout.write(
          ledger,
          r.topics,
          "topic",
          layout.node("topic"),
          SchemaVersions.Topic,
          windowed = false
        )
        layout.write(
          ledger,
          r.institutions,
          "institution",
          layout.node("institution"),
          SchemaVersions.Institution,
          windowed = false
        )
        layout.write(
          ledger,
          r.authored,
          "authored",
          layout.edge("authored"),
          SchemaVersions.Authorship,
          windowed = false
        )
        layout.write(
          ledger,
          r.resolutions,
          "resolves-to",
          layout.edge("resolves-to"),
          SchemaVersions.MentionResolution,
          windowed = false
        )
        r
      }
      val coauthor = identity.filter(_ => has(Stage.Coauthor)).map { id =>
        val r = CoauthorGraphJob.run(spark, in, id, settings, ctx, ledger)
        layout.write(
          ledger,
          r.edges,
          "coauthor",
          layout.edge("coauthor"),
          SchemaVersions.CoauthorEdge,
          windowed = true
        )
        layout.write(
          ledger,
          r.support,
          "coauthor-support",
          layout.edge("coauthor-support"),
          SchemaVersions.CoauthorEdgeSupport,
          windowed = true
        )
        r
      }
      val breadth = coauthor
        .filter(_ => has(Stage.Breadth))
        .map(c => BreadthJob.run(spark, c, settings, ledger))
      val components = for
        c <- coauthor
        b <- breadth
        if has(Stage.Components)
      yield
        val r = ComponentsJob.run(spark, c, b, settings, ctx, ledger)
        layout.write(
          ledger,
          r.summaries,
          "component-summary",
          layout.metric("component-summary"),
          SchemaVersions.ComponentSummary,
          windowed = true
        )
        r
      val paths = for
        c <- coauthor
        b <- breadth
        comp <- components
        if has(Stage.Paths)
      yield
        val r = PathsJob.run(spark, c, b, comp, settings, ctx, ledger)
        layout.write(
          ledger,
          r.evidenceTable,
          "path-evidence",
          layout.pathEvidence,
          SchemaVersions.PathEvidence,
          windowed = true
        )
        layout.write(
          ledger,
          r.distance,
          "distance-estimate",
          layout.metric("distance-estimate"),
          SchemaVersions.DistanceEstimate,
          windowed = true
        )
        r
      val communities = for
        c <- coauthor
        b <- breadth
        comp <- components
        _ <- paths
        if has(Stage.Communities)
      yield
        val r = CommunitiesJob.run(spark, c, b, comp, settings, ctx, ledger)
        layout.write(
          ledger,
          r.communities,
          "community",
          layout.metric("community"),
          SchemaVersions.Community,
          windowed = true
        )
        layout.write(
          ledger,
          r.links,
          "community-link",
          layout.edge("community-link"),
          SchemaVersions.CommunityLink,
          windowed = true
        )
        r
      val bridges = for
        c <- coauthor
        comm <- communities
        if has(Stage.Bridges)
      yield BridgesJob.run(c, comm, settings, ledger)
      val cores = for
        c <- coauthor
        b <- breadth
        _ <- bridges
        if has(Stage.Coreness)
      yield CorenessJob.run(c, b, settings, ledger)

      // The researcher metrics table, written once with every measure the run computed (fields of
      // stages that did not run are null).
      val metrics = for
        b <- breadth
        comp <- components
      yield
        val m = GraphColumns.materialize(
          MetricsTable.assemble(
            b,
            comp.membership,
            ctx,
            communities.map(_.membership),
            bridges,
            cores
          )
        )
        layout.write(
          ledger,
          m,
          "researcher-metrics",
          layout.metric("researcher"),
          SchemaVersions.ResearcherMetrics,
          windowed = true
        )
        m

      val temporal = for
        id <- identity
        c <- coauthor
        comp <- components
        comm <- communities
        m <- metrics
        _ <- cores
        if has(Stage.Temporal)
      yield
        val r = TemporalJob.run(spark, id, c, comp, comm, m, settings, ctx, ledger)
        layout.write(
          ledger,
          r.trend,
          "temporal-trend",
          layout.metric("temporal-trend"),
          SchemaVersions.TemporalTrend,
          windowed = true
        )
        r.deltas.foreach(d =>
          layout.write(
            ledger,
            d,
            "researcher-temporal-delta",
            layout.metric("researcher-temporal-delta"),
            SchemaVersions.ResearcherTemporalDelta,
            windowed = false
          )
        )
        r
      val facts = for
        id <- identity
        c <- coauthor
        m <- metrics
        comm <- communities
        p <- paths
        _ <- temporal
        if has(Stage.Facts)
      yield
        val r = FactsJob.run(spark, id, c, m, comm, p, settings, ctx, ledger)
        Vector(
          (r.researchers, "researcher-fact", SchemaVersions.ResearcherFact),
          (r.communities, "community-fact", SchemaVersions.CommunityFact),
          (r.paths, "path-fact", SchemaVersions.PathFact),
          (r.works, "work-fact", SchemaVersions.WorkFact)
        ).foreach((df, name, version) =>
          layout.write(ledger, df, name, layout.semantic(name), version, windowed = true)
        )
        r
      for
        id <- identity
        c <- coauthor
        m <- metrics
      do checkIntegrity(id, c, m, communities, ledger)
      val loadManifests =
        if facts.isDefined && has(Stage.Export) then ExportJob.run(spark, layout, runId, ledger)
        else Vector.empty

      val manifest = GraphRunManifest(
        schemaVersion = SchemaVersions.GraphRunManifest,
        graphRunId = runId,
        graphPolicyVersion = settings.policyVersion,
        codeVersion = codeVersion,
        configHash = settings.configHash,
        inputRuns = inputs.inputRuns,
        inputSchemaVersions = inputs.inputSchemaVersions,
        inputPolicyVersions = inputs.erPolicyVersions +
          (GraphRunManifest.EntityResolutionPolicy -> settings.erPolicyVersion),
        windows = settings.windows,
        parameters = settings.parameters + ("stages" -> stages.map(_.id).mkString(",")),
        counters = ledger.counters,
        invariants = ledger.invariants,
        stageMetrics = listener.collected
      )
      val json = Wire.encode(manifest) match
        case Right(j)     => j
        case Left(errors) =>
          throw new IllegalStateException(
            s"graph run manifest is invalid: ${errors.mkString("; ")}"
          )
      Using.resource(fs.create(new Path(runPath, ManifestFile), false)) { out =>
        out.write(json.getBytes(StandardCharsets.UTF_8))
      }
      PipelineResult(
        runId,
        runDir,
        ledger,
        manifest,
        identity,
        coauthor,
        breadth,
        components,
        metrics,
        paths,
        communities,
        bridges,
        cores,
        temporal,
        facts,
        loadManifests
      )
    finally spark.sparkContext.removeSparkListener(listener)

  /** Hard integrity invariants over the written graph (anti-join counts only): every coauthor edge
    * and every metrics row points to existing Researcher nodes, every support row to an existing
    * Work, and every community link to existing communities of its window.
    */
  private def checkIntegrity(
      identity: IdentityResult,
      coauthor: CoauthorResult,
      metrics: DataFrame,
      communities: Option[CommunitiesOutput],
      ledger: RunLedger
  ): Unit =
    val researchers = identity.researchers.select("researcherId")
    val ends = coauthor.edges
      .select(col("researcherA").as("researcherId"))
      .union(coauthor.edges.select(col("researcherB").as("researcherId")))
    ledger.zero(
      "coauthorEdgesPointToResearchers",
      ends.join(researchers, Seq("researcherId"), "left_anti").count(),
      "coauthor edge endpoints without a Researcher node"
    )
    ledger.zero(
      "coauthorSupportPointsToWorks",
      coauthor.support
        .select("workId")
        .join(identity.works.select("workId"), Seq("workId"), "left_anti")
        .count(),
      "coauthor support rows without a Work node"
    )
    ledger.zero(
      "metricsPointToResearchers",
      metrics.select("researcherId").join(researchers, Seq("researcherId"), "left_anti").count(),
      "researcher metrics rows without a Researcher node"
    )
    communities.foreach { comm =>
      val known = comm.communities.select(col("windowId"), col("communityId"))
      val linkEnds = comm.links
        .select(col("windowId"), col("communityA").as("communityId"))
        .union(comm.links.select(col("windowId"), col("communityB").as("communityId")))
      ledger.zero(
        "communityLinksPointToCommunities",
        linkEnds.join(known, Seq("windowId", "communityId"), "left_anti").count(),
        "community link ends without a community record in the window"
      )
    }

  /** Inputs read more than once are cached after the first parse of their JSON Lines. */
  private def persistInputs(in: GraphInputs): GraphInputs =
    def p(df: DataFrame) = df.persist(StorageLevel.MEMORY_AND_DISK)
    in.copy(
      works = p(in.works),
      sourceWorks = p(in.sourceWorks),
      authorPapers = p(in.authorPapers),
      teams = p(in.teams),
      venues = p(in.venues),
      profiles = p(in.profiles),
      topics = p(in.topics),
      institutions = p(in.institutions)
    )

  /** Rows read per Hadoop output must equal the record count Hadoop's run-outputs.json lists. */
  private def checkInputCounts(in: GraphInputs, ledger: RunLedger): Unit =
    import GraphInputs.HadoopOutputs.*
    val tables = Vector(
      Works -> in.works,
      SourceWorks -> in.sourceWorks,
      AuthorPapers -> in.authorPapers,
      Teams -> in.teams,
      Venues -> in.venues,
      Profiles -> in.profiles,
      Topics -> in.topics,
      Institutions -> in.institutions
    )
    val mismatches = tables.flatMap { (path, df) =>
      val n = df.count()
      ledger.count(s"input.$path", n)
      in.hadoopOutputCounts.get(path) match
        case Some(expected) if expected != n =>
          Some(s"$path read $n, run-outputs.json lists $expected")
        case Some(_) => None
        case None    => Some(s"$path is not listed in run-outputs.json")
    }
    ledger.invariant(
      "inputCountsMatchHadoopRunOutputs",
      mismatches.isEmpty,
      if mismatches.isEmpty then s"${tables.size} Hadoop inputs match run-outputs.json"
      else mismatches.mkString("; ")
    )
