package scholarchain.hadoop

import org.apache.hadoop.fs.{Path => HPath}

import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.entityresolution.features.MatchFeatures
import scholarchain.hadoop.common.*
import scholarchain.hadoop.pipeline.*

/** J01 to J09 on the committed DBLP and enrichment samples, run twice into different output roots:
  * the run IDs are equal and every output digest matches (deterministic output); a third run into
  * the first root is refused (no output of an earlier invocation is reused, ruling 10).
  */
class PipelineSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(20, "min")

  private val args = LocalArgs
    .parse(
      Vector(
        "--attempt" -> "1",
        "--code-version" -> "test",
        "--dblp" -> "2026-11-01=samples/dblp/dblp-2026-11-01-sample.xml",
        "--dtd" -> "samples/dblp/dblp.dtd",
        "--openalex-works" -> "2026-10-14=samples/openalex/works-snapshot-2026-10-14-head.jsonl",
        "--openalex-works" -> "api-2026-11-13=samples/openalex/works-linked-dblp.jsonl",
        "--openalex-authors" -> "api-2026-11-13=samples/openalex/authors-linked-dblp.jsonl",
        "--crossref-works" -> "api-2026-11-13=samples/crossref/works-linked-dblp.jsonl",
        "--orcid" -> "2026-10-13=samples/orcid"
      ).flatMap((k, v) => Vector(k, v))
    )
    .toOption
    .get

  private def run(outputRoot: java.nio.file.Path, reducers: String): LocalRunResult =
    LocalBoundedPipeline.run(
      args,
      Map(
        "SCHOLARCHAIN_PIPELINE_LOCAL_OUTPUT_ROOT" -> TestSupport.repoRoot
          .relativize(outputRoot)
          .toString,
        "SCHOLARCHAIN_PIPELINE_DEFAULT_REDUCERS" -> reducers
      ),
      TestSupport.repoRoot,
      _ => ()
    )

  private lazy val rootA = TestSupport.workDir("pipeline-a")
  private lazy val first = run(rootA, "2")
  // Reducer counts are part of the configuration hash (so of the run ID); reducer independence
  // of the output is covered by JobsIntegrationSuite.
  private lazy val second = run(TestSupport.workDir("pipeline-b"), "2")

  test("run IDs are content-derived and the output path holds the run ID and the DBLP snapshot") {
    assertEquals(first.manifest.runId, second.manifest.runId)
    assert(first.runRoot.toString.contains("snapshot=dblp-2026-11-01"))
    assert(first.runRoot.toString.endsWith("run=" + first.manifest.runId.stripPrefix("sc:run:")))
    assertEquals(first.manifest.inputSnapshots("orcid:samples/orcid"), "2026-10-13")
    assertEquals(first.manifest.policyVersions("matchFeatures"), MatchFeatures.FeatureSetVersion)
    assert(Wire.encode(first.manifest).isRight)
  }

  test("two runs with the same inputs produce the same records in every output") {
    val conf = Pipeline.localConfiguration(TestSupport.workDir("digest-tmp").toString)
    val da = OutputDigest.digests(conf, first.runRoot)
    val db = OutputDigest.digests(conf, second.runRoot)
    assertEquals(OutputDigest.mismatches(da, db), Vector.empty)
    // A run root given relative to the working directory names the same outputs.
    val relative = new HPath(
      TestSupport.repoRoot.relativize(java.nio.file.Paths.get(first.runRoot.toUri.getPath)).toString
    )
    assertEquals(OutputDigest.digests(conf, relative), da)
    assert(da.forall(_.dir.startsWith("J0")), da.map(_.dir).toString)
    val outputs = da.map(_.dir).toSet
    Vector(
      "J01-dblp-extract/works/work-v2",
      "J01-dblp-extract/rejects/reject-v1",
      "J02-source-normalize/works/work-v2",
      "J02-source-normalize/profiles/source-author-profile-v1",
      "J02-source-normalize/rejects/reject-v1",
      "J03-exact-index/index/exact-index-v1",
      "J04-exact-join/candidates/match-candidate-v4",
      "J05-blocking/blocks/block-v1",
      "J06-candidates/candidates/match-candidate-v4",
      "J07-teams/teams/mention-team-v1",
      "J07-teams/author-papers/author-paper-v1",
      "J08-pairs/pairs/mention-pair-candidate-v1",
      "J09-graph-export/works/work-v2",
      "J09-graph-export/pairs/mention-pair-candidate-v1",
      "J09-graph-export/profiles/source-author-profile-v1"
    ).foreach(o => assert(outputs.contains(o), s"missing output $o in ${outputs.toVector.sorted}"))
  }

  test("counters: every job reports the required counters; pairs equal the sum of n*(n-1)/2") {
    first.jobs.foreach(j =>
      Counters.Required.foreach(n =>
        assert(j.counters(Counters.Group).contains(n), s"${j.stage} $n")
      )
    )
    val j01 = first.jobs.find(_.stage == Stage.J01).get
    assertEquals(j01.counter(Counters.Input), 120L)
    // The sample's one `data` record (397 authors) is not a retained record type.
    assertEquals(j01.counter("REJECT_UNSUPPORTED_RECORD_TYPE", Counters.DetailGroup), 1L)
    val conf = Pipeline.localConfiguration(TestSupport.workDir("count-tmp").toString)
    var expected = 0L
    OutputFiles
      .partFiles(conf, new HPath(RunLayout.stageDir(first.runRoot, Stage.J07), OutputNames.Teams))
      .foreach { f =>
        OutputFiles.lines(conf, f.getPath) { l =>
          val n = Wire.decode[MentionTeam](l).toOption.get.teamSize.toLong
          expected += n * (n - 1) / 2
        }
      }
    assert(expected > 0)
    assertEquals(first.jobs.find(_.stage == Stage.J08).get.counter(Counters.EmittedPair), expected)
    val j02 = first.jobs.find(_.stage == Stage.J02).get
    assertEquals(j02.counter(Counters.Rejected), 1L, "the locked ORCID sample record")
    val j04 = first.jobs.find(_.stage == Stage.J04).get
    assert(j04.counter(Counters.Accepted) > 0L, "DBLP, OpenAlex, and Crossref share DOIs")
  }

  test("exported records validate against core and carry provenance with the run ID") {
    val conf = Pipeline.localConfiguration(TestSupport.workDir("export-tmp").toString)
    val exportDir = RunLayout.stageDir(first.runRoot, Stage.J09)
    val pairs = Vector.newBuilder[MentionPairCandidate]
    OutputFiles.partFiles(conf, new HPath(exportDir, "pairs")).foreach { f =>
      assert(f.getPath.getParent.getName.startsWith("year="))
      OutputFiles.lines(conf, f.getPath)(l =>
        pairs += Wire.decode[MentionPairCandidate](l).toOption.get
      )
    }
    val ps = pairs.result()
    assert(ps.nonEmpty)
    ps.foreach { p =>
      assertEquals(p.provenance.runId, first.manifest.runId)
      assertEquals(p.provenance.sources.map(_.snapshot), Vector("2026-11-01"))
    }
  }

  // Repair 04 step 4c: J07 reads J01's raw refs, so every J07 reject carries the hash and excerpt
  // of its raw XML record; no reject in the run carries text that holds the run ID.
  test("rejects carry raw source text only: J07 gets J01's raw refs; no excerpt holds the run ID") {
    val conf = Pipeline.localConfiguration(TestSupport.workDir("raw-tmp").toString)
    val hex = first.manifest.runId.stripPrefix("sc:run:")
    def rejectsOf(s: Stage) =
      val out = Vector.newBuilder[RejectRecord]
      OutputFiles
        .partFiles(conf, new HPath(RunLayout.stageDir(first.runRoot, s), OutputNames.Rejects))
        .foreach(f =>
          OutputFiles.lines(conf, f.getPath)(l => out += Wire.decode[RejectRecord](l).toOption.get)
        )
      out.result()
    val all = Stage.values.toVector.flatMap(rejectsOf)
    assert(all.nonEmpty)
    all.foreach { r =>
      assert(!r.excerpt.exists(_.contains(hex)), r.toString)
      // A raw hash always comes with the raw text's excerpt (both from RawText.of).
      if r.rawHash.isDefined then assert(r.excerpt.isDefined, r.toString)
    }
    val j07 = first.jobs.find(_.stage == Stage.J07).get
    val j07Rejects = rejectsOf(Stage.J07)
    assert(j07Rejects.nonEmpty, "the sample has works without authors")
    j07Rejects.foreach { r =>
      assert(r.rawHash.isDefined, r.toString)
      assert(r.excerpt.exists(_.startsWith("<")), r.toString)
    }
    assertEquals(j07.counter("REJECTS_WITHOUT_RAW_TEXT", Counters.DetailGroup), 0L)
    val j01Works = first.jobs
      .find(_.stage == Stage.J01)
      .get
      .outputs
      .find(_.dir == s"${Stage.J01.stageId}/${OutputNames.Works}")
      .get
      .records
    assertEquals(j07.counter("RAW_REF_RECORDS", Counters.DetailGroup), j01Works)
  }

  // Repair 04, ruling 10 (review m3): output of an earlier invocation is never reused or reported.
  test("a rerun into the same output root is refused; nothing is reused or overwritten") {
    val conf = Pipeline.localConfiguration(TestSupport.workDir("rerun-tmp").toString)
    val before = OutputDigest.digests(conf, first.runRoot)
    val e = intercept[IllegalStateException](run(rootA, "2"))
    assert(e.getMessage.contains("earlier invocation"), e.getMessage)
    assertEquals(OutputDigest.digests(conf, first.runRoot), before)
  }

  test("Pipeline.run refuses a run root holding any stage output of an earlier invocation") {
    val root = TestSupport.workDir("stale-stage")
    val runRoot = new HPath(root.resolve("run").toString)
    val conf = Pipeline.localConfiguration(root.resolve("_tmp").toString)
    val fs = runRoot.getFileSystem(conf)
    // A complete-looking J05 output from an earlier invocation (with _SUCCESS).
    val stale = RunLayout.stageDir(runRoot, Stage.J05)
    fs.mkdirs(stale)
    fs.create(new HPath(stale, "_SUCCESS")).close()
    val e = intercept[IllegalStateException](
      Pipeline.run(
        conf,
        TestSupport.settings(),
        PipelineInputs(
          SnapshotInput("2026-11-01", "x"),
          "d",
          Vector.empty,
          Vector.empty,
          Vector.empty,
          Vector.empty
        ),
        runRoot,
        _ => ()
      )
    )
    assert(e.getMessage.contains("J05-blocking"), e.getMessage)
    // No job ran: J01 wrote nothing.
    assert(!fs.exists(RunLayout.stageDir(runRoot, Stage.J01)))
  }

  test("JobSupport.run refuses an existing output directory even when it holds _SUCCESS") {
    val root = TestSupport.workDir("stale-job")
    val conf = Pipeline.localConfiguration(root.resolve("_tmp").toString)
    val dir = new HPath(root.resolve("J07").toString)
    val fs = dir.getFileSystem(conf)
    fs.mkdirs(dir)
    fs.create(new HPath(dir, "_SUCCESS")).close()
    fs.create(new HPath(dir, "_counters.json")).close()
    val job = scholarchain.hadoop.teams.PublicationTeamJob.configure(
      conf,
      TestSupport.settings(),
      Vector.empty,
      dir
    )
    val e = intercept[IllegalStateException](JobSupport.run(job, Stage.J07, dir))
    assert(e.getMessage.contains("never reused"), e.getMessage)
  }

  test("the run output manifest lists every job's outputs with content digests (ruling 10)") {
    val conf = Pipeline.localConfiguration(TestSupport.workDir("manifest-tmp").toString)
    def manifest(r: LocalRunResult) =
      ujson.read(
        java.nio.file.Files.readString(
          java.nio.file.Paths.get(new HPath(r.runRoot, Pipeline.OutputManifestFile).toUri.getPath)
        )
      )
    val m = manifest(first)
    assertEquals(m("format").str, Pipeline.OutputManifestFormat)
    assertEquals(m("runId").str, first.manifest.runId)
    assertEquals(m("jobs").arr.map(_("stage").str).toVector, Stage.values.toVector.map(_.stageId))
    val listed = m("jobs").arr.flatMap(_("outputs").arr).map { o =>
      OutputDigest.Digest(
        o("output").str,
        o("partitions").num.toInt,
        o("records").num.toLong,
        o("sha256").str
      )
    }
    // The digests computed right after each job equal a fresh read of the outputs on disk.
    assertEquals(listed.toVector, OutputDigest.digests(conf, first.runRoot))
    assertEquals(first.jobs.flatMap(_.outputs), listed.toVector)
    // Same code, same inputs: identical manifest files in both output roots.
    assertEquals(manifest(second), m)
    assert(first.report.exists(_.startsWith("run output manifest: ")), first.report.take(8))
    assert(first.jobs.forall(!_.skipped))
  }

  test("the run ID covers a digest of the compiled code, not only the --code-version label") {
    val conf = Pipeline.localConfiguration(TestSupport.workDir("attempt-tmp").toString)
    val config = scholarchain.core.config.ConfigLoader
      .load(Map("SCHOLARCHAIN_CONFIG_FILE" -> LocalArgs.DefaultConfigFile), TestSupport.repoRoot)
      .toOption
      .get
    val inputs = PipelineInputs(
      SnapshotInput("2026-11-01", "x"),
      "d",
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty
    )
    val code = "sha256:" + "1" * 64
    def m(codeDigest: String, attempt: Int) =
      Pipeline.manifest(config, inputs, "h", "test", codeDigest, attempt, identity).toOption.get
    // A new attempt number gives a new run ID and a new output path.
    assertNotEquals(m(code, 1).runId, m(code, 2).runId)
    assertNotEquals(
      RunLayout.runRoot("o", "s", m(code, 1).runId),
      RunLayout.runRoot("o", "s", m(code, 2).runId)
    )
    // Changed code with the same free-text label gives a new run ID.
    assertNotEquals(m(code, 1).runId, m("sha256:" + "2" * 64, 1).runId)
    assertEquals(m(code, 1).parameters("code.sha256"), code)
    // The pipeline records the digest of the code it ran.
    assertEquals(first.manifest.parameters("code.sha256"), CodeDigest.of())
    assert(CodeDigest.of().matches("sha256:[0-9a-f]{64}"))
    assertEquals(CodeDigest.of(), CodeDigest.of())
    assert(conf != null)
  }

  test("pipeline.dblp.maxRecordBytes and pipeline.local.maxTasks come from configuration") {
    def config(env: Map[String, String]) = scholarchain.core.config.ConfigLoader
      .load(
        env + ("SCHOLARCHAIN_CONFIG_FILE" -> LocalArgs.DefaultConfigFile),
        TestSupport.repoRoot
      )
      .toOption
      .get
    val default = config(Map.empty)
    val changed = config(
      Map(
        "SCHOLARCHAIN_PIPELINE_DBLP_MAX_RECORD_BYTES" -> "4096",
        "SCHOLARCHAIN_PIPELINE_LOCAL_MAX_TASKS" -> "3"
      )
    )
    assertEquals(
      PipelineSettings.fromConfig(changed, TestSupport.runId).toOption.get.maxRecordBytes,
      4096
    )
    assertEquals(
      PipelineSettings.fromConfig(default, TestSupport.runId).toOption.get.maxRecordBytes,
      default.pipeline.dblpMaxRecordBytes
    )
    assertNotEquals(Pipeline.configHash(default), Pipeline.configHash(changed))
    val local = Pipeline.localConfiguration("t", Some(changed.pipeline.local.maxTasks))
    assertEquals(local.getInt("mapreduce.local.map.tasks.maximum", -1), 3)
    assertEquals(local.getInt("mapreduce.local.reduce.tasks.maximum", -1), 3)
    // Job configurations carry the configured record limit to the DBLP reader.
    val jobConf = new org.apache.hadoop.conf.Configuration()
    Settings.write(
      jobConf,
      PipelineSettings.fromConfig(changed, TestSupport.runId).toOption.get,
      Stage.J01
    )
    assertEquals(scholarchain.hadoop.dblp.DblpInput.maxRecordBytes(jobConf), 4096)
    assertEquals(first.manifest.parameters("dblp.maxRecordBytes"), "16777216")
  }

  // Review H5: a job configuration without the record limit fails loudly; nothing falls back to a
  // copy of the configuration default. The test-only constant cannot drift from that default.
  test("a job configuration or task without pipeline.dblp.maxRecordBytes fails loudly (H5)") {
    val jobConf = new org.apache.hadoop.conf.Configuration(false)
    Settings.write(jobConf, TestSupport.settings(), Stage.J01)
    assertEquals(TaskSettings.read(jobConf).maxRecordBytes, PipelineSettings.DefaultMaxRecordBytes)
    jobConf.unset(Settings.DblpMaxRecordBytes)
    val task = intercept[IllegalStateException](TaskSettings.read(jobConf))
    assert(task.getMessage.contains(Settings.DblpMaxRecordBytes), task.getMessage)
    val reader = intercept[IllegalStateException](
      scholarchain.hadoop.dblp.DblpInput.maxRecordBytes(jobConf)
    )
    assert(reader.getMessage.contains(Settings.DblpMaxRecordBytes), reader.getMessage)
    jobConf.set(Settings.DblpMaxRecordBytes, "16.5")
    intercept[IllegalStateException](TaskSettings.read(jobConf))
    val default = scholarchain.core.config.ConfigLoader
      .load(Map("SCHOLARCHAIN_CONFIG_FILE" -> LocalArgs.DefaultConfigFile), TestSupport.repoRoot)
      .toOption
      .get
    assertEquals(PipelineSettings.DefaultMaxRecordBytes, default.pipeline.dblpMaxRecordBytes)
  }

  // D68: the cluster driver (Tool / ToolRunner) in local mode, from file:// URIs, on the same samples.
  private def driverArgs(outputRoot: java.nio.file.Path, extra: Vector[String] = Vector.empty) =
    (Vector(
      "--input-root",
      TestSupport.repoRoot.resolve("datasets").toUri.toString,
      "--output-root",
      outputRoot.toUri.toString,
      "--attempt",
      "1",
      "--code-version",
      "test",
      "--dblp",
      "2026-11-01=samples/dblp/dblp-2026-11-01-sample.xml",
      "--dtd",
      "samples/dblp/dblp.dtd",
      "--openalex-works",
      "2026-10-14=samples/openalex/works-snapshot-2026-10-14-head.jsonl",
      "--openalex-works",
      "api-2026-11-13=samples/openalex/works-linked-dblp.jsonl",
      "--openalex-authors",
      "api-2026-11-13=samples/openalex/authors-linked-dblp.jsonl",
      "--crossref-works",
      "api-2026-11-13=samples/crossref/works-linked-dblp.jsonl",
      "--orcid",
      "2026-10-13=samples/orcid"
    ) ++ extra).toArray

  private val driverEnv = Map("SCHOLARCHAIN_PIPELINE_DEFAULT_REDUCERS" -> "2")

  private def runDriver(outputRoot: java.nio.file.Path, args: Array[String]) =
    val conf = Pipeline.localConfiguration(outputRoot.resolve("_hadoop-tmp").toString, Some(2))
    val driver = new PipelineDriver(driverEnv, TestSupport.repoRoot, _ => ())
    val code = org.apache.hadoop.util.ToolRunner.run(conf, driver, args)
    (code, driver)

  test("the cluster driver runs J01-J09 from URIs with the same run ID, counters, and records") {
    val outRoot = TestSupport.workDir("driver")
    val (code, driver) = runDriver(outRoot, driverArgs(outRoot))
    assertEquals(code, 0)
    val d = driver.lastResult.get
    // Same manifest inputs (named relative to the input root), config, code, and attempt: the
    // driver's run ID equals the local pipeline's, and the path holds it and the DBLP snapshot.
    assertEquals(d.manifest.runId, first.manifest.runId)
    assertEquals(d.manifest.inputSnapshots, first.manifest.inputSnapshots)
    assert(d.runRoot.toString.startsWith("file:"), d.runRoot.toString)
    assert(d.runRoot.toString.contains("snapshot=dblp-2026-11-01"), d.runRoot.toString)
    assert(d.runRoot.toString.endsWith("run=" + d.manifest.runId.stripPrefix("sc:run:")))
    assertEquals(d.jobs.map(_.stage), Stage.values.toVector)
    // Counters (scholarchain and scholarchain.detail groups) and record counts match job by job.
    d.jobs.zip(first.jobs).foreach { (dj, lj) =>
      Vector(Counters.Group, Counters.DetailGroup)
        .foreach(g => assertEquals(dj.counters.get(g), lj.counters.get(g), s"${dj.stage} $g"))
      assertEquals(
        dj.outputs.map(o => o.dir -> o.records),
        lj.outputs.map(o => o.dir -> o.records),
        dj.stage.toString
      )
    }
    // Same run ID, so even the content digests and the run output manifest are identical.
    assertEquals(d.jobs.flatMap(_.outputs), first.jobs.flatMap(_.outputs))
    def readText(p: HPath) =
      java.nio.file.Files.readString(java.nio.file.Paths.get(p.toUri.getPath))
    assertEquals(
      readText(new HPath(d.runRoot, Pipeline.OutputManifestFile)),
      readText(new HPath(first.runRoot, Pipeline.OutputManifestFile))
    )
    Stage.values.foreach { s =>
      assert(
        java.nio.file.Files.exists(
          java.nio.file.Paths.get(
            new HPath(RunLayout.stageDir(d.runRoot, s), "_counters.json").toUri.getPath
          )
        ),
        s"$s _counters.json"
      )
    }
    assert(d.report.exists(_.startsWith("run output manifest: ")), d.report.take(8))
    // Fail-if-exists: a second run into the same output root is refused, nothing is overwritten.
    val conf = Pipeline.localConfiguration(TestSupport.workDir("driver-tmp").toString)
    val before = OutputDigest.digests(conf, d.runRoot)
    val e = intercept[IllegalStateException](runDriver(outRoot, driverArgs(outRoot)))
    assert(e.getMessage.contains("earlier invocation"), e.getMessage)
    assertEquals(OutputDigest.digests(conf, d.runRoot), before)
  }

  test("the cluster driver refuses bad arguments (exit 2) and missing inputs, writing nothing") {
    val outRoot = TestSupport.workDir("driver-bad")
    // No --output-root: usage error, exit 2.
    val noOut = driverArgs(outRoot).toVector
    val i = noOut.indexOf("--output-root")
    val (code, driver) = runDriver(outRoot, (noOut.take(i) ++ noOut.drop(i + 2)).toArray)
    assertEquals(code, 2)
    assertEquals(driver.lastResult, None)
    assert(
      DriverArgs.parse(noOut.take(i) ++ noOut.drop(i + 2)).left.exists(_.contains("--output-root"))
    )
    assert(DriverArgs.parse(Vector("--input-root", "x")).isLeft)
    // A missing input fails before any output is written.
    val missing = driverArgs(outRoot).map(a =>
      if a == "samples/dblp/dblp.dtd" then "samples/dblp/no-such.dtd" else a
    )
    val e = intercept[IllegalArgumentException](runDriver(outRoot, missing))
    assert(e.getMessage.contains("input not found"), e.getMessage)
    assert(!java.nio.file.Files.exists(outRoot.resolve("snapshot=dblp-2026-11-01")))
    // An absolute URI input is used as given.
    val abs = TestSupport.repoRoot.resolve("datasets/samples/dblp/dblp.dtd").toUri.toString
    val conf = Pipeline.localConfiguration(TestSupport.workDir("driver-res").toString)
    assertEquals(
      PipelineDriver.resolve(conf, new HPath("file:///nonexistent-root"), abs).toUri.getPath,
      TestSupport.repoRoot.resolve("datasets/samples/dblp/dblp.dtd").toString
    )
  }

  test("candidates carry the feature-set version; missing coauthor input is absent, not 0.0") {
    val conf = Pipeline.localConfiguration(TestSupport.workDir("cand-tmp").toString)
    val candidates = Vector(Stage.J04, Stage.J06).flatMap { s =>
      val out = Vector.newBuilder[MatchCandidate]
      OutputFiles
        .partFiles(conf, new HPath(RunLayout.stageDir(first.runRoot, s), OutputNames.Candidates))
        .foreach(f =>
          OutputFiles.lines(conf, f.getPath)(l =>
            out += Wire.decode[MatchCandidate](l).toOption.get
          )
        )
      out.result()
    }
    assert(candidates.nonEmpty)
    // match-candidate-v4: the feature set has its own field; no model shaped a candidate.
    candidates.foreach { c =>
      assertEquals(c.featureSetVersion, MatchFeatures.FeatureSetVersion)
      assertEquals(c.provenance.modelVersion, None)
      assertEquals(c.provenance.promptVersion, None)
    }
    // The score is the primary similarity feature when present, and None only when it is absent.
    candidates.foreach { c =>
      val primary =
        if c.entityKind == MatchEntityKind.WORK then "title_jaro_winkler" else "name_jaro_winkler"
      assertEquals(c.score, c.features.get(primary), c.toString)
    }
    // A source author profile has no coauthors: its candidates never claim zero shared coauthors.
    val withProfile = candidates.filter(c =>
      c.sourceKind == MatchRefKind.SOURCE_AUTHOR_PROFILE ||
        c.targetKind == MatchRefKind.SOURCE_AUTHOR_PROFILE
    )
    assert(withProfile.nonEmpty)
    withProfile.foreach { c =>
      assert(!c.features.contains("shared_coauthor_count"), c.features.toString)
      assert(!c.features.contains("coauthor_jaccard"), c.features.toString)
    }
  }
