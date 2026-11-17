package scholarchain.spark

import scholarchain.core.config.{ScholarChainConfig, SparkConfig}
import scholarchain.core.ids.TextHash
import scholarchain.core.model.{NamedWindow, TimeWindow}

/** Everything the graph jobs read from configuration. Built from [[ScholarChainConfig]] by
  * [[GraphSettings.from]]; tests build it directly with fixture values. Nothing here is hardcoded:
  * every value comes from `config/` (domain-engineer).
  *
  * @param configVersion
  *   configuration layout version (an input of the config hash).
  * @param identityVersion
  *   version segment of `sc:researcher:<version>:<hash>` researcher IDs.
  * @param erPolicyVersion
  *   the entity-resolution policy version the ER run must have been produced with.
  * @param spark
  *   the `spark` section of the configuration.
  */
final case class GraphSettings(
    configVersion: String,
    identityVersion: String,
    erPolicyVersion: String,
    spark: SparkConfig
):
  def policyVersion: String = spark.graphPolicyVersion
  def windows: Vector[NamedWindow] = spark.windows

  /** `sha256:` hash of every configuration value that shapes the graph. Locations (input paths,
    * output root, checkpoint directory) and pure performance settings (partition count, checkpoint
    * interval) are excluded: they do not change the logical output, so a rerun into another root or
    * with another partition count keeps its graph run ID.
    */
  def configHash: String =
    val s = spark
    val windows = s.windows.map(w => s"${w.windowId}=${w.window.startYear}-${w.window.endYear}")
    val entries = Vector(
      "configVersion" -> configVersion,
      "identity.researcherIdentityVersion" -> identityVersion,
      "entityResolution.policyVersion" -> erPolicyVersion,
      "spark.graphPolicyVersion" -> s.graphPolicyVersion,
      "spark.windows" -> windows.mkString(","),
      "spark.allYearsWindowId" -> s.allYearsWindowId,
      "spark.maxMergeClusterSize" -> s.maxMergeClusterSize.toString,
      "spark.representativeWorkCap" -> s.representativeWorkCap.toString,
      "spark.maxTeamWorkCap" -> s.maxTeamWorkCap.toString,
      "spark.temporalDeltaTopK" -> s.temporalDeltaTopK.toString,
      "spark.iterations.connectedComponents" -> s.iterations.connectedComponents.toString,
      "spark.iterations.labelPropagation" -> s.iterations.labelPropagation.toString,
      "spark.iterations.kCore" -> s.iterations.kCore.toString,
      "spark.paths.maxDepth" -> s.paths.maxDepth.toString,
      "spark.paths.maxSources" -> s.paths.maxSources.toString,
      "spark.benchmark.topK" -> s.benchmark.topK.toString,
      "spark.benchmark.randomPairs" -> s.benchmark.randomPairs.toString,
      "spark.benchmark.seed" -> s.benchmark.seed.toString,
      "spark.benchmark.explicitPairs" ->
        s.benchmark.explicitPairs.map(p => s"${p.a}|${p.b}").mkString(","),
      "spark.distance.sampleSize" -> s.distance.sampleSize.toString,
      "spark.distance.seed" -> s.distance.seed.toString,
      "spark.distance.depthCap" -> s.distance.depthCap.toString
    )
    TextHash.of(entries.map((k, v) => s"$k=$v").mkString("\n"))

  /** The algorithm parameters recorded in the graph run manifest. */
  def parameters: Map[String, String] =
    val s = spark
    Map(
      "maxMergeClusterSize" -> s.maxMergeClusterSize.toString,
      "representativeWorkCap" -> s.representativeWorkCap.toString,
      "maxTeamWorkCap" -> s.maxTeamWorkCap.toString,
      "temporalDeltaTopK" -> s.temporalDeltaTopK.toString,
      "partitions" -> s.partitions.toString,
      "checkpointInterval" -> s.checkpointInterval.toString,
      "iterations.connectedComponents" -> s.iterations.connectedComponents.toString,
      "iterations.labelPropagation" -> s.iterations.labelPropagation.toString,
      "iterations.kCore" -> s.iterations.kCore.toString,
      "paths.maxDepth" -> s.paths.maxDepth.toString,
      "paths.maxSources" -> s.paths.maxSources.toString,
      "benchmark.topK" -> s.benchmark.topK.toString,
      "benchmark.randomPairs" -> s.benchmark.randomPairs.toString,
      "benchmark.seed" -> s.benchmark.seed.toString,
      "distance.sampleSize" -> s.distance.sampleSize.toString,
      "distance.seed" -> s.distance.seed.toString,
      "distance.depthCap" -> s.distance.depthCap.toString,
      "identityVersion" -> identityVersion,
      "componentAlgorithm" -> "large-star/small-star",
      "communityAlgorithm" ->
        "synchronous weighted label propagation, self-vote = max incident weight, smallest-label ties",
      "bridgeMeasure" -> "participation coefficient over label-propagation communities",
      "corenessAlgorithm" -> "iterative neighbour h-index",
      "pathAlgorithm" -> "multi-source bounded BFS, unweighted hops, smallest-ID parent",
      "factListCap" -> s.representativeWorkCap.toString
    )

object GraphSettings:
  def from(c: ScholarChainConfig): GraphSettings =
    GraphSettings(
      configVersion = c.configVersion,
      identityVersion = c.identity.researcherIdentityVersion,
      erPolicyVersion = c.entityResolution.policyVersion,
      spark = c.spark
    )

/** Per-run values every graph record needs for its provenance. */
final case class RunContext(
    graphRunId: String,
    dblpSnapshot: String,
    policyVersion: String
)

/** A window as plain values (serializable, used in closures and literal columns). */
final case class WindowSpec(windowId: String, startYear: Int, endYear: Int):
  def timeWindow: TimeWindow = TimeWindow(startYear, endYear)

object WindowSpec:
  def of(w: NamedWindow): WindowSpec = WindowSpec(w.windowId, w.window.startYear, w.window.endYear)
