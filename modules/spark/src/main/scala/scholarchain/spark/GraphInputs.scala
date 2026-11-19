package scholarchain.spark

import java.nio.charset.StandardCharsets

import scala.util.Using

import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.spark.sql.{Column, DataFrame, SparkSession}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.StructType

import scholarchain.core.model.{MatchEntityKind, MatchOutcome, RunManifest}
import scholarchain.core.wire.{SchemaVersions, Wire}

/** The Hadoop and entity-resolution outputs the graph reads, with their run metadata.
  *
  * Coauthorship input (Phase 6 human ruling, "J07 teams only"): the publication teams
  * (`J07-teams/teams/mention-team-v1`). The graph never reads the ER match candidates (J06
  * `match-candidate-v4`) or the Hadoop mention pairs (J08 `mention-pair-candidate-v1`).
  */
final case class GraphInputs(
    hadoopRunId: String,
    erRunId: String,
    dblpSnapshot: String,
    erPolicyVersions: Map[String, String],
    works: DataFrame,
    sourceWorks: DataFrame,
    authorPapers: DataFrame,
    teams: DataFrame,
    venues: DataFrame,
    profiles: DataFrame,
    topics: DataFrame,
    institutions: DataFrame,
    researcherDecisions: DataFrame,
    workDecisions: DataFrame,
    /** Record count per Hadoop output path (relative to the run directory) from run-outputs.json.
      */
    hadoopOutputCounts: Map[String, Long]
):
  def inputRuns: Map[String, String] =
    Map(GraphInputs.HadoopRole -> hadoopRunId, GraphInputs.EntityResolutionRole -> erRunId)

  /** Schema version by input name, recorded in the graph run manifest. */
  def inputSchemaVersions: Map[String, String] = Map(
    "matchDecision" -> SchemaVersions.MatchDecision,
    "work" -> SchemaVersions.Work,
    "authorPaper" -> SchemaVersions.AuthorPaper,
    "mentionTeam" -> SchemaVersions.MentionTeam,
    "venue" -> SchemaVersions.Venue,
    "sourceAuthorProfile" -> SchemaVersions.SourceAuthorProfile,
    "topic" -> SchemaVersions.Topic,
    "institution" -> SchemaVersions.Institution
  )

object GraphInputs:
  val HadoopRole = "hadoop"
  val EntityResolutionRole = "entityResolution"

  /** ER run manifest key naming the Hadoop run the ER run consumed (`SparkInputsConfig`). */
  val PipelineRunKey = "pipeline-run"

  /** Hadoop output directories (relative to the Hadoop run directory) the graph reads: stage ID,
    * output name, and record schema version, as the Phase 4 pipeline writes them.
    */
  object HadoopOutputs:
    val Works = s"J01-dblp-extract/works/${SchemaVersions.Work}"
    val SourceWorks = s"J02-source-normalize/works/${SchemaVersions.Work}"
    val AuthorPapers = s"J07-teams/author-papers/${SchemaVersions.AuthorPaper}"
    val Teams = s"J07-teams/teams/${SchemaVersions.MentionTeam}"
    val Venues = s"J01-dblp-extract/venues/${SchemaVersions.Venue}"
    val Profiles = s"J02-source-normalize/profiles/${SchemaVersions.SourceAuthorProfile}"
    val Topics = s"J02-source-normalize/topics/${SchemaVersions.Topic}"
    val Institutions = s"J02-source-normalize/institutions/${SchemaVersions.Institution}"

  /** ER decision directories (relative to the ER run directory). */
  object ErOutputs:
    val Researcher = s"${SchemaVersions.MatchDecision}/researcher"
    val Work = s"${SchemaVersions.MatchDecision}/work"

  private def readText(fs: FileSystem, p: Path): String =
    Using.resource(fs.open(p))(in => new String(in.readAllBytes(), StandardCharsets.UTF_8))

  private[spark] def manifest(fs: FileSystem, p: Path): RunManifest =
    if !fs.exists(p) then throw new IllegalStateException(s"Run manifest $p does not exist.")
    Wire.decode[RunManifest](readText(fs, p)) match
      case Right(m)     => m
      case Left(errors) =>
        throw new IllegalStateException(
          s"Run manifest $p is not a valid ${SchemaVersions.RunManifest}: " + errors.mkString("; ")
        )

  /** Resolves the Hadoop run directory from the ER run manifest, checks both manifests, and reads
    * every input table. Fails (IllegalStateException) when a manifest, schema version, policy
    * version, or run ID does not match.
    */
  def load(
      spark: SparkSession,
      erRunDir: String,
      hadoopOutputRoot: String,
      settings: GraphSettings
  ): GraphInputs =
    val conf = spark.sparkContext.hadoopConfiguration
    val erDir = new Path(erRunDir)
    val fs = erDir.getFileSystem(conf)
    val er = manifest(fs, new Path(erDir, "run-manifest.json"))
    val erPolicy = er.policyVersions.get("entityResolution")
    val erSchema = er.policyVersions.get("matchDecision")
    if !erSchema.contains(SchemaVersions.MatchDecision) then
      throw new IllegalStateException(
        s"ER run ${er.runId} has match-decision schema ${erSchema.getOrElse("(none)")}; the " +
          s"graph requires ${SchemaVersions.MatchDecision}."
      )
    if !erPolicy.contains(settings.erPolicyVersion) then
      throw new IllegalStateException(
        s"ER run ${er.runId} has entity-resolution policy ${erPolicy.getOrElse("(none)")}; the " +
          s"configuration requires ${settings.erPolicyVersion}."
      )
    val hadoopRunId = er.inputSnapshots.getOrElse(
      PipelineRunKey,
      throw new IllegalStateException(s"ER run manifest lists no '$PipelineRunKey' input.")
    )
    val hadoopRunDir = locateHadoopRun(new Path(hadoopOutputRoot), hadoopRunId, conf)
    val hfs = hadoopRunDir.getFileSystem(conf)
    val hadoop = manifest(hfs, new Path(hadoopRunDir, "run-manifest.json"))
    if hadoop.runId != hadoopRunId then
      throw new IllegalStateException(
        s"Hadoop run manifest in $hadoopRunDir names run ${hadoop.runId}, not $hadoopRunId."
      )
    val dirSnapshot = hadoopRunDir.getParent.getName.stripPrefix("snapshot=dblp-")
    val dblpSnapshots = hadoop.inputSnapshots.collect { case (k, v) if k.startsWith("dblp:") => v }
    if dblpSnapshots.toSet != Set(dirSnapshot) then
      throw new IllegalStateException(
        s"Hadoop run manifest DBLP snapshot(s) ${dblpSnapshots.mkString(",")} do not match the " +
          s"run directory snapshot $dirSnapshot."
      )
    val counts = hadoopOutputCounts(hfs, new Path(hadoopRunDir, "run-outputs.json"))

    def hadoopTable(relative: String, schema: StructType, version: String): DataFrame =
      val df = readJson(spark, new Path(hadoopRunDir, relative).toString, schema)
      checkRows(df, relative, version, hadoopRunId, col("provenance.runId"))
      df

    def decisions(relative: String, kind: MatchEntityKind): DataFrame =
      val df = readJson(spark, new Path(erDir, relative).toString, Schemas.matchDecision)
      checkRows(df, relative, SchemaVersions.MatchDecision, er.runId, col("provenance.runId"))
      val outcomes = MatchOutcome.values.map(_.toString).toSeq
      // Null-safe: a row with a null entity kind, outcome, or policy counts as bad (a plain `=!=`
      // or `isin` is null, not true, on a null field, and would let the row through).
      val bad = df
        .where(
          !(col("entityKind") <=> lit(kind.toString)) ||
            !coalesce(col("decision").isin(outcomes*), lit(false)) ||
            !(col("provenance.policyVersion") <=> lit(settings.erPolicyVersion))
        )
        .count()
      if bad > 0 then
        throw new IllegalStateException(
          s"$relative: $bad decisions have another entity kind, an unknown outcome, or another " +
            s"policy version than ${settings.erPolicyVersion}."
        )
      df

    GraphInputs(
      hadoopRunId = hadoopRunId,
      erRunId = er.runId,
      dblpSnapshot = dirSnapshot,
      erPolicyVersions = er.policyVersions,
      works = hadoopTable(HadoopOutputs.Works, Schemas.work, SchemaVersions.Work),
      sourceWorks = hadoopTable(HadoopOutputs.SourceWorks, Schemas.work, SchemaVersions.Work),
      authorPapers =
        hadoopTable(HadoopOutputs.AuthorPapers, Schemas.authorPaper, SchemaVersions.AuthorPaper),
      teams = hadoopTable(HadoopOutputs.Teams, Schemas.mentionTeam, SchemaVersions.MentionTeam),
      venues = hadoopTable(HadoopOutputs.Venues, Schemas.venue, SchemaVersions.Venue),
      profiles = hadoopTable(
        HadoopOutputs.Profiles,
        Schemas.sourceAuthorProfile,
        SchemaVersions.SourceAuthorProfile
      ),
      topics = hadoopTable(HadoopOutputs.Topics, Schemas.topic, SchemaVersions.Topic),
      institutions =
        hadoopTable(HadoopOutputs.Institutions, Schemas.institution, SchemaVersions.Institution),
      researcherDecisions = decisions(ErOutputs.Researcher, MatchEntityKind.RESEARCHER),
      workDecisions = decisions(ErOutputs.Work, MatchEntityKind.WORK),
      hadoopOutputCounts = counts
    )

  /** `<root>/snapshot=dblp-<snapshot>/run=<hex>`: exactly one such directory must exist. */
  private[spark] def locateHadoopRun(
      root: Path,
      runId: String,
      conf: org.apache.hadoop.conf.Configuration
  ): Path =
    val fs = root.getFileSystem(conf)
    val hex = runId.stripPrefix("sc:run:")
    val matches = Option(fs.globStatus(new Path(root, s"snapshot=dblp-*/run=$hex")))
      .map(_.toVector.filter(_.isDirectory).map(_.getPath))
      .getOrElse(Vector.empty)
    matches match
      case Vector(one) => one
      case Vector()    =>
        throw new IllegalStateException(s"No Hadoop run directory for $runId under $root.")
      case many =>
        throw new IllegalStateException(
          s"${many.size} Hadoop run directories for $runId under $root: ${many.mkString(", ")}"
        )

  /** Record count per output path from `run-outputs.json` (empty when the file is absent). */
  private[spark] def hadoopOutputCounts(fs: FileSystem, p: Path): Map[String, Long] =
    if !fs.exists(p) then Map.empty
    else
      val json = ujson.read(readText(fs, p))
      json("jobs").arr.toVector
        .flatMap(_("outputs").arr.toVector)
        .map(o => o("output").str -> o("records").num.toLong)
        .toMap

  /** JSON Lines with an explicit schema; a malformed line fails the read (FAILFAST). Compressed
    * files (`.snappy`, `.gz`) are decoded by the Hadoop codec matching their extension.
    */
  def readJson(spark: SparkSession, path: String, schema: StructType): DataFrame =
    spark.read.schema(schema).option("mode", "FAILFAST").json(path)

  /** Every row must carry the expected schema version and input run ID. */
  private def checkRows(
      df: DataFrame,
      what: String,
      version: String,
      runId: String,
      runIdCol: Column
  ): Unit =
    val bad = df
      .where(!(col("schemaVersion") <=> lit(version)) || !(runIdCol <=> lit(runId)))
      .count()
    if bad > 0 then
      throw new IllegalStateException(
        s"$what: $bad rows do not carry schema version $version and run ID $runId."
      )
