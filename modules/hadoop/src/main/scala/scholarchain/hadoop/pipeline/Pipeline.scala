package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path

import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.ids.TextHash
import scholarchain.core.model.{RunInputs, RunManifest, SourceType}
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.entityresolution.features.MatchFeatures
import scholarchain.hadoop.blocking.{BlockingKeyJob, CandidateJoinJob}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.exact.{ExactIdentifierIndexJob, ExactIdentifierJoinJob, RecordTags}
import scholarchain.hadoop.graphexport.{ExportTags, GraphCandidateExportJob}
import scholarchain.hadoop.sources.{SourceNormalizeJob, SourceTags}
import scholarchain.hadoop.teams.{CoauthorPairExpansionJob, PublicationTeamJob, TeamTags}

/** A raw input with its dataset snapshot label. */
final case class SnapshotInput(snapshot: String, path: String)

/** The raw inputs of one run (paths already resolved). */
final case class PipelineInputs(
    dblp: SnapshotInput,
    dtdPath: String,
    openAlexWorks: Vector[SnapshotInput],
    openAlexAuthors: Vector[SnapshotInput],
    crossrefWorks: Vector[SnapshotInput],
    orcid: Vector[SnapshotInput]
):
  /** Input name -> snapshot label, for the run manifest. */
  def snapshots(display: String => String): Map[String, String] =
    (Vector("dblp" -> dblp) ++
      openAlexWorks.map(SourceTags.OpenAlexWorks -> _) ++
      openAlexAuthors.map(SourceTags.OpenAlexAuthors -> _) ++
      crossrefWorks.map(SourceTags.CrossrefWorks -> _) ++
      orcid.map(SourceTags.Orcid -> _))
      .map((tag, in) => s"$tag:${display(in.path)}" -> in.snapshot)
      .toMap

/** Output layout of one run:
  * `<outputRoot>/snapshot=dblp-<dblp snapshot>/run=<64 hex of the run ID>/<stage id>/<output>/`.
  * The run ID hashes every input snapshot, the configuration hash, the code version, and the
  * attempt number, so the path identifies the run and all its dataset snapshots. Phase 12 S3
  * template:
  * `s3://{curated_bucket}/hadoop/snapshot=dblp-<snapshot>/run=<hex>/<stage id>/<output>/`.
  */
object RunLayout:
  def runRoot(outputRoot: String, dblpSnapshot: String, runId: String): Path =
    new Path(
      new Path(outputRoot, s"snapshot=dblp-$dblpSnapshot"),
      s"run=${runId.stripPrefix("sc:run:")}"
    )

  def stageDir(runRoot: Path, stage: Stage): Path = new Path(runRoot, stage.stageId)

object Pipeline:
  val PipelineName = "scholarchain-hadoop-phase4"
  val PipelineVersion = "hadoop-pipeline-v1"

  /** `sha256:` hash of the configuration values the pipeline reads (local input and output roots
    * excluded: they are locations, not content, so a rerun into another root keeps its run ID).
    */
  def configHash(c: ScholarChainConfig): String =
    val b = c.entityResolution.blocking
    val p = c.pipeline
    val entries = Vector(
      "configVersion" -> c.configVersion,
      "entityResolution.policyVersion" -> c.entityResolution.policyVersion,
      "entityResolution.blocking.maxBlockSize" -> b.maxBlockSize.toString,
      "entityResolution.blocking.maxSplitInputSize" -> b.maxSplitInputSize.toString,
      "entityResolution.blocking.researcherFallbackOrder" -> b.researcherFallbackOrder.mkString(
        ","
      ),
      "entityResolution.blocking.workFallbackOrder" -> b.workFallbackOrder.mkString(","),
      "entityResolution.blocking.titlePrefixTokens" -> b.titlePrefixTokens.toString,
      "entityResolution.blocking.maxCoauthorSegments" -> b.maxCoauthorSegments.toString,
      "pipeline.giantTeamThreshold" -> p.giantTeamThreshold.toString,
      "pipeline.maxPairExpansionPerWork" -> p.maxPairExpansionPerWork.toString,
      "pipeline.reducers.default" -> p.reducers.default.toString,
      "pipeline.reducers.overrides" ->
        p.reducers.overrides.toVector.sorted.map((k, v) => s"$k=$v").mkString(","),
      "pipeline.intermediateCompressionCodec" -> p.intermediateCompressionCodec.configName,
      "pipeline.dblp.recordTypes" -> p.dblpRecordTypes.mkString(","),
      "pipeline.dblp.maxRecordBytes" -> p.dblpMaxRecordBytes.toString,
      "pipeline.local.maxTasks" -> p.local.maxTasks.toString
    )
    TextHash.of(entries.map((k, v) => s"$k=$v").mkString("\n"))

  /** The run manifest. The run ID covers the free-text `codeVersion` label and `codeDigest`
    * ([[CodeDigest]], the content of the compiled `core`, `entityResolution`, and `hadoop` code),
    * so changed code always gets a new run ID (ruling 10).
    */
  def manifest(
      config: ScholarChainConfig,
      inputs: PipelineInputs,
      dtdSha256: String,
      codeVersion: String,
      codeDigest: String,
      attempt: Int,
      display: String => String
  ): Either[String, RunManifest] =
    val runInputs = RunInputs(
      SchemaVersions.RunManifest,
      PipelineName,
      codeVersion,
      configHash(config),
      inputs.snapshots(display),
      Map(
        "entityResolution" -> config.entityResolution.policyVersion,
        "matchFeatures" -> MatchFeatures.FeatureSetVersion,
        "hadoopPipeline" -> PipelineVersion
      ),
      Map(
        "dblp.dtd" -> display(inputs.dtdPath),
        "dblp.dtd.sha256" -> dtdSha256,
        "dblp.maxRecordBytes" -> config.pipeline.dblpMaxRecordBytes.toString,
        "code.sha256" -> codeDigest
      )
    )
    RunManifest.create(runInputs, attempt).left.map(_.message)

  /** Hadoop configuration for the local job runner (no cluster, local file system).
    *
    * @param maxTasks
    *   the local runner's concurrent map and reduce task maximum, from configuration
    *   `pipeline.local.maxTasks` (ruling 4). None leaves Hadoop's own local-runner defaults (used
    *   by callers that only read outputs, and by tests).
    */
  def localConfiguration(tmpDir: String, maxTasks: Option[Int] = None): Configuration =
    val conf = new Configuration()
    conf.set("mapreduce.framework.name", "local")
    conf.set("fs.defaultFS", "file:///")
    conf.set("hadoop.tmp.dir", tmpDir)
    maxTasks.foreach { n =>
      conf.setInt("mapreduce.local.map.tasks.maximum", n)
      conf.setInt("mapreduce.local.reduce.tasks.maximum", n)
    }
    conf

  def sha256(conf: Configuration, path: String): String =
    val p = new Path(path)
    val in = p.getFileSystem(conf).open(p)
    try
      val digest = java.security.MessageDigest.getInstance("SHA-256")
      digest.update(in.readAllBytes())
      digest.digest().map(b => "%02x".formatLocal(java.util.Locale.ROOT, b & 0xff)).mkString
    finally in.close()

  /** Writes the run manifest into a new run root. A run root that already exists belongs to an
    * earlier invocation: it is refused (ruling 10), never reused or overwritten.
    */
  def writeManifest(conf: Configuration, runRoot: Path, m: RunManifest): Unit =
    val json = Wire.encode(m) match
      case Right(j) => j
      case Left(e)  => throw new IllegalStateException(e.map(_.message).mkString("; "))
    val fs = runRoot.getFileSystem(conf)
    if fs.exists(runRoot) then
      throw new IllegalStateException(
        s"$runRoot already exists from an earlier invocation. Output is never reused or " +
          "overwritten (ruling 10); rerun with a new --attempt number."
      )
    fs.mkdirs(runRoot)
    val o = fs.create(new Path(runRoot, ManifestFile), false)
    try o.write(json.getBytes(StandardCharsets.UTF_8))
    finally o.close()

  val ManifestFile = "run-manifest.json"
  val OutputManifestFile = "run-outputs.json"
  val OutputManifestFormat = "run-outputs-v1"

  /** The run output manifest (hadoop-internal `run-outputs-v1`, ruling 10): the run ID and, for
    * every job run in this invocation in order, its stage, its `scholarchain` and
    * `scholarchain.detail` counters, and the content digest of each of its outputs. It holds no
    * path, time, or host, so two runs of the same code on the same inputs write identical files.
    */
  def outputManifest(runId: String, jobs: Vector[JobResult]): String =
    def counters(j: JobResult) = ujson.Obj.from(
      Vector(Counters.Group, Counters.DetailGroup).map { g =>
        g -> ujson.Obj.from(
          j.counters
            .getOrElse(g, Map.empty)
            .toVector
            .sorted
            .map((n, v) => n -> ujson.Num(v.toDouble))
        )
      }
    )
    ujson.write(
      ujson.Obj(
        "format" -> OutputManifestFormat,
        "runId" -> runId,
        "jobs" -> ujson.Arr.from(jobs.map { j =>
          ujson.Obj(
            "stage" -> j.stage.stageId,
            "counters" -> counters(j),
            "outputs" -> ujson.Arr.from(j.outputs.map { d =>
              ujson.Obj(
                "output" -> d.dir,
                "partitions" -> d.partitions,
                "records" -> ujson.Num(d.records.toDouble),
                "sha256" -> d.sha256
              )
            })
          )
        })
      ),
      indent = 2
    )

  /** One complete run, shared by [[LocalBoundedPipeline]] and the cluster [[PipelineDriver]]:
    * builds the run manifest (run ID from the input snapshots, configuration hash, code digest, and
    * attempt), derives the run root `<outputRoot>/snapshot=dblp-<snapshot>/run=<hex>/`, writes
    * `run-manifest.json` there (refusing a run root that already exists, ruling 10), and runs J01
    * to J09 ([[run]]), which writes each job's `_counters.json` and the run output manifest
    * `run-outputs.json`. All IO goes through the Hadoop FileSystem of each path (`file://`,
    * `hdfs://`, `s3://`). The result's `report` is empty; callers add their own.
    *
    * @param display
    *   the name of an input path in the manifest (for example its path relative to the input root,
    *   so the run ID does not depend on where the inputs are stored)
    */
  def execute(
      conf: Configuration,
      config: ScholarChainConfig,
      inputs: PipelineInputs,
      display: String => String,
      outputRoot: String,
      codeVersion: String,
      attempt: Int,
      log: String => Unit
  ): LocalRunResult =
    val codeDigest = CodeDigest.of()
    val m = manifest(
      config,
      inputs,
      sha256(conf, inputs.dtdPath),
      codeVersion,
      codeDigest,
      attempt,
      display
    ) match
      case Right(v) => v
      case Left(e)  => throw new IllegalStateException(e)
    val settings = PipelineSettings.fromConfig(config, m.runId) match
      case Right(s) => s
      case Left(e)  => throw new IllegalStateException(e)
    val runRoot = RunLayout.runRoot(outputRoot, inputs.dblp.snapshot, m.runId)
    // Refuses a run root of an earlier invocation (ruling 10).
    writeManifest(conf, runRoot, m)
    log(s"run ID: ${m.runId}")
    log(s"code digest: $codeDigest")
    log(s"run root: $runRoot")
    val jobs = run(conf, settings, inputs, runRoot, log)
    LocalRunResult(m, runRoot, settings, jobs, Vector.empty)

  private def out(runRoot: Path, stage: Stage, output: String): String =
    new Path(RunLayout.stageDir(runRoot, stage), output).toString

  /** Runs J01 to J09 in order, every one in this invocation. Before any job starts it refuses a run
    * root holding any stage directory or run output manifest of an earlier invocation (ruling 10:
    * no output is reused). After each job it computes the content digest of each of that job's
    * outputs; at the end it writes the run output manifest ([[outputManifest]],
    * `run-outputs.json`).
    */
  def run(
      base: Configuration,
      settings: PipelineSettings,
      inputs: PipelineInputs,
      runRoot: Path,
      log: String => Unit
  ): Vector[JobResult] =
    val fs = runRoot.getFileSystem(base)
    val earlier =
      (Stage.values.toVector.map(RunLayout.stageDir(runRoot, _)) :+
        new Path(runRoot, OutputManifestFile)).filter(fs.exists)
    if earlier.nonEmpty then
      throw new IllegalStateException(
        s"$runRoot holds output of an earlier invocation (${earlier.map(_.getName).mkString(", ")}). " +
          "Output is never reused or overwritten (ruling 10); rerun with a new --attempt number."
      )
    def internal(tag: String, stage: Stage, output: String) =
      InputSpec(tag, out(runRoot, stage, output), InputMode.LINES, None, "run", optional = true)
    def raw(
        tag: String,
        ds: SourceType,
        in: SnapshotInput,
        mode: InputMode,
        suffix: Option[String]
    ) =
      InputSpec(tag, in.path, mode, Some(ds), in.snapshot, suffix)

    val sourceSpecs =
      inputs.openAlexWorks.map(
        raw(SourceTags.OpenAlexWorks, SourceType.OPENALEX, _, InputMode.LINES, None)
      ) ++
        inputs.openAlexAuthors.map(
          raw(SourceTags.OpenAlexAuthors, SourceType.OPENALEX, _, InputMode.LINES, None)
        ) ++
        inputs.crossrefWorks.map(
          raw(SourceTags.CrossrefWorks, SourceType.CROSSREF, _, InputMode.LINES, None)
        ) ++
        inputs.orcid.map(
          raw(SourceTags.Orcid, SourceType.ORCID, _, InputMode.WHOLE_FILE, Some(".xml"))
        )
    val normalized = Vector(
      internal(RecordTags.Works, Stage.J01, OutputNames.Works),
      internal(RecordTags.Works, Stage.J02, OutputNames.Works),
      internal(RecordTags.Profiles, Stage.J02, OutputNames.Profiles)
    )
    val jobs: Vector[(Stage, Path => org.apache.hadoop.mapreduce.Job)] = Vector(
      Stage.J01 -> (dir =>
        DblpExtractJob
          .configure(base, settings, inputs.dblp.path, inputs.dtdPath, inputs.dblp.snapshot, dir)
      ),
      Stage.J02 -> (dir => SourceNormalizeJob.configure(base, settings, sourceSpecs, dir)),
      Stage.J03 -> (dir => ExactIdentifierIndexJob.configure(base, settings, normalized, dir)),
      Stage.J04 -> (dir =>
        ExactIdentifierJoinJob.configure(
          base,
          settings,
          Vector(internal("index", Stage.J03, OutputNames.ExactIndex)),
          dir
        )
      ),
      Stage.J05 -> (dir => BlockingKeyJob.configure(base, settings, normalized, dir)),
      Stage.J06 -> (dir =>
        CandidateJoinJob
          .configure(base, settings, Vector(internal("blocks", Stage.J05, OutputNames.Blocks)), dir)
      ),
      Stage.J07 -> (dir =>
        PublicationTeamJob.configure(
          base,
          settings,
          Vector(
            internal(TeamTags.Works, Stage.J01, OutputNames.Works),
            internal(TeamTags.RawRefs, Stage.J01, OutputNames.RawRefs)
          ),
          dir
        )
      ),
      Stage.J08 -> (dir =>
        CoauthorPairExpansionJob.configure(
          base,
          settings,
          Vector(internal(TeamTags.Teams, Stage.J07, OutputNames.Teams)),
          dir
        )
      ),
      Stage.J09 -> (dir =>
        GraphCandidateExportJob.configure(
          base,
          settings,
          Vector(
            internal(ExportTags.Work, Stage.J01, OutputNames.Works),
            internal(ExportTags.Work, Stage.J02, OutputNames.Works),
            internal(ExportTags.Venue, Stage.J01, OutputNames.Venues),
            internal(ExportTags.AuthorPaper, Stage.J07, OutputNames.AuthorPapers),
            internal(ExportTags.MentionTeam, Stage.J07, OutputNames.Teams),
            internal(ExportTags.MentionPair, Stage.J08, OutputNames.Pairs),
            internal(ExportTags.Profile, Stage.J02, OutputNames.Profiles),
            internal(ExportTags.Topic, Stage.J02, OutputNames.Topics),
            internal(ExportTags.Institution, Stage.J02, OutputNames.Institutions),
            internal(ExportTags.WorkText, Stage.J02, OutputNames.WorkTexts)
          ),
          dir
        )
      )
    )
    val results = jobs.map { (stage, make) =>
      val dir = RunLayout.stageDir(runRoot, stage)
      val started = System.nanoTime()
      val ran = JobSupport.run(make(dir), stage, dir)
      val digests = OutputDigest.digests(base, runRoot, _.startsWith(stage.stageId + "/"))
      val secs = (System.nanoTime() - started) / 1000000000L
      log(s"${stage.stageId}: done in ${secs}s (${digests.size} outputs digested)")
      ran.copy(outputs = digests)
    }
    val o = fs.create(new Path(runRoot, OutputManifestFile), false)
    try o.write(outputManifest(settings.runId, results).getBytes(StandardCharsets.UTF_8))
    finally o.close()
    results

/** SHA-256 of the compiled code that produces a run's output: the class files (and other resources)
  * of the `core`, `entityResolution`, and `hadoop` code locations, each file named by its path
  * relative to its location (a directory of classes, or a jar, read entry by entry so jar
  * timestamps do not count). The location's own path does not count, so the digest does not depend
  * on where the repository is checked out. It is part of the run ID (ruling 10), so a run ID never
  * claims code that did not produce the output.
  */
object CodeDigest:
  val Anchors: Vector[Class[?]] = Vector(
    classOf[RunInputs],
    classOf[scholarchain.entityresolution.blocking.BlockingKey],
    classOf[StableKeyPartitioner]
  )

  private def hex(b: Array[Byte]): String =
    b.map(x => "%02x".formatLocal(java.util.Locale.ROOT, x & 0xff)).mkString

  def of(anchors: Seq[Class[?]] = Anchors): String =
    val md = java.security.MessageDigest.getInstance("SHA-256")
    val locations = anchors.map { c =>
      val src = Option(c.getProtectionDomain.getCodeSource).getOrElse(
        throw new IllegalStateException(s"no code location for ${c.getName}")
      )
      java.nio.file.Paths.get(src.getLocation.toURI)
    }.distinct
    def sha(bytes: Array[Byte]) = hex(
      java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    )
    locations.foreach { loc =>
      val files: Vector[(String, String)] =
        if java.nio.file.Files.isDirectory(loc) then
          val stream = java.nio.file.Files.walk(loc)
          try
            stream.iterator.asScala
              .filter(java.nio.file.Files.isRegularFile(_))
              .map(p =>
                loc.relativize(p).iterator.asScala.mkString("/") ->
                  sha(java.nio.file.Files.readAllBytes(p))
              )
              .toVector
          finally stream.close()
        else
          val jar = new java.util.jar.JarFile(loc.toFile)
          try
            jar.entries.asScala.filterNot(_.isDirectory).toVector.map { e =>
              val in = jar.getInputStream(e)
              try e.getName -> sha(in.readAllBytes())
              finally in.close()
            }
          finally jar.close()
      md.update(s"location ${files.size}\n".getBytes(StandardCharsets.UTF_8))
      files.sortBy(_._1).foreach { (name, digest) =>
        md.update(s"$name\u0000$digest\n".getBytes(StandardCharsets.UTF_8))
      }
    }
    "sha256:" + hex(md.digest())
