package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration

import scholarchain.core.config.{BlockingConfig, CompressionCodecName, ReducerConfig}
import scholarchain.core.config.ScholarChainConfig
import scholarchain.entityresolution.blocking.BlockingPolicy

/** The pipeline stages (J01 to J09). `reducerName` is the job name used in
  * `pipeline.reducers.overrides`; `stageId` is the token written into reject records and counter
  * files, and the job's output directory name.
  */
enum Stage(val stageId: String, val reducerName: String):
  case J01 extends Stage("J01-dblp-extract", "dblp-extract")
  case J02 extends Stage("J02-source-normalize", "source-normalize")
  case J03 extends Stage("J03-exact-index", "exact-index")
  case J04 extends Stage("J04-exact-join", "exact-join")
  case J05 extends Stage("J05-blocking", "blocking")
  case J06 extends Stage("J06-candidates", "candidates")
  case J07 extends Stage("J07-teams", "teams")
  case J08 extends Stage("J08-pairs", "pairs")
  case J09 extends Stage("J09-graph-export", "export")

object Stage:
  val reducerNames: Set[String] = values.map(_.reducerName).toSet

/** Immutable pipeline settings, built once by the driver from the loaded configuration and the run
  * ID, and copied into every job's Hadoop `Configuration`. Tasks read them back in `setup` with
  * [[TaskSettings.read]]; nothing is shared between tasks through mutable state.
  *
  * @param maxRecordBytes
  *   largest DBLP record, in bytes, the XML record reader buffers; a larger record is rejected with
  *   RECORD_TOO_LARGE. From configuration `pipeline.dblp.maxRecordBytes` (ruling 7).
  */
final case class PipelineSettings(
    runId: String,
    erPolicyVersion: String,
    blocking: BlockingConfig,
    giantTeamThreshold: Int,
    maxPairExpansionPerWork: Long,
    dblpRecordTypes: Vector[String],
    codec: CompressionCodecName,
    reducers: ReducerConfig,
    maxRecordBytes: Int
):
  /** The bounded blocking policy, built only through the `entityResolution` constructors. */
  def blockingPolicy: Either[String, BlockingPolicy] =
    Settings.blockingPolicy(erPolicyVersion, blocking)

object PipelineSettings:
  /** Per-record byte limit for a DBLP reader used outside any pipeline job (a bare Hadoop
    * configuration without `scholarchain.stageId`, as in reader tests), and for tests that build
    * settings by hand. Pipeline jobs never use it (review H5): [[fromConfig]] takes the limit from
    * configuration `pipeline.dblp.maxRecordBytes`, every job configuration carries it, and a job
    * configuration or task without it fails (`DblpInput.maxRecordBytes`, `TaskSettings.read`).
    * Equal to that key's PROVISIONAL default in `config/scholarchain.conf` (16 MiB); a hadoop test
    * fails if the two drift apart.
    */
  val DefaultMaxRecordBytes: Int = 16 * 1024 * 1024

  def fromConfig(config: ScholarChainConfig, runId: String): Either[String, PipelineSettings] =
    val p = config.pipeline
    val unknown = p.reducers.overrides.keySet -- Stage.reducerNames
    val s = PipelineSettings(
      runId,
      config.entityResolution.policyVersion,
      config.entityResolution.blocking,
      p.giantTeamThreshold,
      p.maxPairExpansionPerWork,
      p.dblpRecordTypes,
      p.intermediateCompressionCodec,
      p.reducers,
      p.dblpMaxRecordBytes
    )
    if unknown.nonEmpty then
      Left(
        s"pipeline.reducers.overrides names unknown jobs: ${unknown.toVector.sorted.mkString(", ")}" +
          s" (known: ${Stage.reducerNames.toVector.sorted.mkString(", ")})"
      )
    else s.blockingPolicy.map(_ => s)

/** Hadoop configuration keys for the settings and per-job values. */
object Settings:
  private val P = "scholarchain."
  val RunId: String = P + "runId"
  val StageId: String = P + "stageId"
  val ErPolicyVersion: String = P + "er.policyVersion"
  val MaxBlockSize: String = P + "er.blocking.maxBlockSize"
  val MaxSplitInputSize: String = P + "er.blocking.maxSplitInputSize"
  val ResearcherFallbackOrder: String = P + "er.blocking.researcherFallbackOrder"
  val WorkFallbackOrder: String = P + "er.blocking.workFallbackOrder"
  val TitlePrefixTokens: String = P + "er.blocking.titlePrefixTokens"
  val MaxCoauthorSegments: String = P + "er.blocking.maxCoauthorSegments"
  val GiantTeamThreshold: String = P + "pipeline.giantTeamThreshold"
  val MaxPairExpansionPerWork: String = P + "pipeline.maxPairExpansionPerWork"
  val DblpRecordTypes: String = P + "pipeline.dblp.recordTypes"
  val DblpMaxRecordBytes: String = P + "pipeline.dblp.maxRecordBytes"
  val DblpDtdPath: String = P + "pipeline.dblp.dtdPath"
  val DblpSnapshot: String = P + "pipeline.dblp.snapshot"

  def write(conf: Configuration, s: PipelineSettings, stage: Stage): Unit =
    conf.set(RunId, s.runId)
    conf.set(StageId, stage.stageId)
    conf.set(ErPolicyVersion, s.erPolicyVersion)
    conf.setInt(MaxBlockSize, s.blocking.maxBlockSize)
    conf.setInt(MaxSplitInputSize, s.blocking.maxSplitInputSize)
    conf.set(ResearcherFallbackOrder, s.blocking.researcherFallbackOrder.mkString(","))
    conf.set(WorkFallbackOrder, s.blocking.workFallbackOrder.mkString(","))
    conf.setInt(TitlePrefixTokens, s.blocking.titlePrefixTokens)
    conf.setInt(MaxCoauthorSegments, s.blocking.maxCoauthorSegments)
    conf.setInt(GiantTeamThreshold, s.giantTeamThreshold)
    conf.setLong(MaxPairExpansionPerWork, s.maxPairExpansionPerWork)
    conf.set(DblpRecordTypes, s.dblpRecordTypes.mkString(","))
    conf.setInt(DblpMaxRecordBytes, s.maxRecordBytes)

  def blockingPolicy(policyVersion: String, b: BlockingConfig): Either[String, BlockingPolicy] =
    for
      r <- BlockingPolicy
        .parseOrder("researcherFallbackOrder", b.researcherFallbackOrder.mkString(","))
        .left
        .map(_.message)
      w <- BlockingPolicy
        .parseOrder("workFallbackOrder", b.workFallbackOrder.mkString(","))
        .left
        .map(_.message)
      p <- BlockingPolicy
        .of(
          policyVersion,
          b.maxBlockSize,
          b.maxSplitInputSize,
          r,
          w,
          b.titlePrefixTokens,
          b.maxCoauthorSegments
        )
        .left
        .map(_.map(_.message).mkString("; "))
    yield p

/** Settings as read by one task in `setup`. Immutable. */
final case class TaskSettings(
    runId: String,
    stageId: String,
    erPolicyVersion: String,
    blocking: BlockingConfig,
    giantTeamThreshold: Int,
    maxPairExpansionPerWork: Long,
    dblpRecordTypes: Set[String],
    maxRecordBytes: Int
):
  lazy val policy: BlockingPolicy =
    Settings.blockingPolicy(erPolicyVersion, blocking) match
      case Right(p) => p
      case Left(e)  => throw new IllegalStateException(s"invalid blocking policy in job conf: $e")

object TaskSettings:
  private def list(s: String): Vector[String] = s.split(',').toVector.map(_.trim).filter(_.nonEmpty)

  private def required(conf: Configuration, key: String): String =
    Option(conf.get(key)).getOrElse(throw new IllegalStateException(s"job conf lacks $key"))

  def read(conf: Configuration): TaskSettings =
    TaskSettings(
      required(conf, Settings.RunId),
      required(conf, Settings.StageId),
      required(conf, Settings.ErPolicyVersion),
      BlockingConfig(
        conf.getInt(Settings.MaxBlockSize, -1),
        conf.getInt(Settings.MaxSplitInputSize, -1),
        list(conf.get(Settings.ResearcherFallbackOrder, "")),
        list(conf.get(Settings.WorkFallbackOrder, "")),
        conf.getInt(Settings.TitlePrefixTokens, -1),
        conf.getInt(Settings.MaxCoauthorSegments, -1)
      ),
      conf.getInt(Settings.GiantTeamThreshold, -1),
      conf.getLong(Settings.MaxPairExpansionPerWork, -1L),
      list(conf.get(Settings.DblpRecordTypes, "")).toSet,
      // Review H5: no fallback. A job configuration without the record limit fails at task setup,
      // like every other required key, instead of silently using a copy of the config default.
      wholeInt(conf, Settings.DblpMaxRecordBytes)
    )

  private def wholeInt(conf: Configuration, key: String): Int =
    val text = required(conf, key)
    text.toIntOption.getOrElse(
      throw new IllegalStateException(s"job conf $key is not a whole number: '$text'")
    )
