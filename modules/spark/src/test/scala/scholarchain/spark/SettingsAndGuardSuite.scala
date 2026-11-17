package scholarchain.spark

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.zip.{GZIPInputStream, GZIPOutputStream}

import scala.util.Using

import scholarchain.core.config.{ConfigKeys, ConfigLoader}
import scholarchain.core.model.MergeStatus
import scholarchain.core.wire.Wire

/** Configuration wiring (no hardcoded graph parameter), stage and argument parsing, and the input
  * guards: wrong match-decision schema, wrong ER policy, and an existing run directory all fail.
  */
class SettingsAndGuardSuite extends SparkSuite:
  private val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("build.sbt")))
      .get

  test("GraphSettings come from the spark section of the versioned configuration") {
    val env = Map(ConfigKeys.ConfigFileEnvVar -> "config/local-placeholders.conf")
    val config =
      ConfigLoader.load(env, repoRoot).fold(e => fail(e.map(_.message).mkString("; ")), identity)
    val s = GraphSettings.from(config)
    assertEquals(s.spark, config.spark)
    assertEquals(s.identityVersion, config.identity.researcherIdentityVersion)
    assertEquals(s.erPolicyVersion, config.entityResolution.policyVersion)
    assertEquals(s.policyVersion, config.spark.graphPolicyVersion)
    assert(s.configHash.matches("sha256:[0-9a-f]{64}"))
  }

  test("the config hash ignores locations and performance settings, not graph parameters") {
    val base = FixtureRun.settings
    val moved = base.copy(spark =
      base.spark.copy(
        outputRoot = "elsewhere",
        checkpointDir = "x",
        partitions = 99,
        checkpointInterval = 7
      )
    )
    assertEquals(moved.configHash, base.configHash)
    val capped = base.copy(spark = base.spark.copy(maxMergeClusterSize = 4))
    assertNotEquals(capped.configHash, base.configHash)
    val windowed = base.copy(spark = base.spark.copy(windows = base.spark.windows.take(2)))
    assertNotEquals(windowed.configHash, base.configHash)
  }

  test(
    "maxMergeClusterSize is read from configuration: at cap 4 the Oz Ode cluster falls to H1"
  ) {
    // Same fixture with cap 4 (no other change): the oversize guard no longer applies, so the next
    // guard that applies decides. Oz Ode 0001, 0002, and 0003 carry different homonym numbers, so
    // the cluster is REJECTED_HOMONYM (Phase 6 repair 01, ruling H1) and its 4 names stay separate.
    val root = GraphFixture.write(Files.createTempDirectory("scholarchain-graph-cap4"))
    val base = GraphFixture.settings(
      GraphFixture.sparkConfig(root, SparkTestSession.checkpointRoot.toString)
    )
    val s = base.copy(spark = base.spark.copy(maxMergeClusterSize = 4))
    val spark = SparkTestSession.spark
    val in = GraphInputs.load(spark, s.spark.inputs.erRunDir, s.spark.inputs.hadoopOutputRoot, s)
    val r = GraphPipeline.run(spark, in, s, s.spark.outputRoot, Vector(Stage.Identity), "cap-4")
    val oz = spark.read
      .parquet(s"${r.runDir}/nodes/type=researcher")
      .collect()
      .map(RecordRows.researcher)
      .filter(_.dblpPersonNames.exists(_.startsWith("Oz Ode")))
    assertEquals(oz.length, 4)
    assert(oz.forall(_.mergeStatus == MergeStatus.REJECTED_HOMONYM), oz.map(_.mergeStatus))
    assert(oz.forall(_.mergeClusterSize == 4))
    assertEquals(
      oz.flatMap(_.dblpPersonNames).toVector.sorted,
      Vector("Oz Ode", "Oz Ode 0001", "Oz Ode 0002", "Oz Ode 0003")
    )
    assertEquals(r.ledger.counter("mergeClusters.REJECTED_OVERSIZE"), 0L)
    assertEquals(r.ledger.counter("mergeClusters.REJECTED_HOMONYM"), 1L)
  }

  test("an ER run with another match-decision schema or ER policy is refused") {
    val spark = SparkTestSession.spark
    val s = FixtureRun.settings
    val wrongSchema = GraphFixture.write(
      Files.createTempDirectory("scholarchain-graph-v3"),
      matchDecisionSchema = "match-decision-v3"
    )
    val e1 = intercept[IllegalStateException](
      GraphInputs.load(
        spark,
        wrongSchema.resolve("er").toString,
        wrongSchema.resolve("hadoop").toString,
        s
      )
    )
    assert(e1.getMessage.contains("match-decision-v3"), e1.getMessage)
    val wrongPolicy =
      GraphFixture.write(Files.createTempDirectory("scholarchain-graph-er0"), erPolicy = "er-v0")
    val e2 = intercept[IllegalStateException](
      GraphInputs.load(
        spark,
        wrongPolicy.resolve("er").toString,
        wrongPolicy.resolve("hadoop").toString,
        s
      )
    )
    assert(e2.getMessage.contains("er-v0"), e2.getMessage)
  }

  test("a decision row with a null entity kind or a null outcome is refused (null-safe guard)") {
    val spark = SparkTestSession.spark
    val s = FixtureRun.settings
    val valid = Wire
      .encode(GraphFixture.decisionRecord(GraphFixture.researcherDecisions.head))
      .fold(e => fail(e.toString), identity)
    for field <- Seq("entityKind", "decision") do
      val root = GraphFixture.write(Files.createTempDirectory(s"scholarchain-graph-null-$field"))
      val obj = ujson.read(valid).obj
      obj.remove(field)
      val file = root.resolve(s"er/${GraphInputs.ErOutputs.Researcher}/accepted.jsonl.gz")
      val existing =
        Using.resource(new GZIPInputStream(Files.newInputStream(file)))(in =>
          new String(in.readAllBytes(), StandardCharsets.UTF_8)
        )
      Using.resource(new GZIPOutputStream(Files.newOutputStream(file)))(out =>
        out.write((existing + ujson.write(obj) + "\n").getBytes(StandardCharsets.UTF_8))
      )
      val e = intercept[IllegalStateException](
        GraphInputs.load(spark, root.resolve("er").toString, root.resolve("hadoop").toString, s)
      )
      assert(
        e.getMessage.contains("1 decisions have another entity kind"),
        s"$field: ${e.getMessage}"
      )
  }

  test("an existing graph run directory is never overwritten") {
    val first = FixtureRun.result
    val spark = SparkTestSession.spark
    val s = FixtureRun.settings
    val in = GraphInputs.load(spark, s.spark.inputs.erRunDir, s.spark.inputs.hadoopOutputRoot, s)
    val e = intercept[IllegalStateException](
      GraphPipeline.run(spark, in, s, s.spark.outputRoot, Stage.values.toVector, "again")
    )
    assert(e.getMessage.contains("already exists"), e.getMessage)
    assert(Files.isRegularFile(Paths.get(s"${first.runDir}/${GraphPipeline.ManifestFile}")))
  }

  test("stage lists must include every earlier stage; arguments are validated") {
    assertEquals(Stage.parse("identity,coauthor"), Right(Vector(Stage.Identity, Stage.Coauthor)))
    assert(Stage.parse("coauthor").isLeft)
    assert(Stage.parse("identity,paths").isLeft)
    assertEquals(
      GraphPipelineMain.parse(Seq("--code-version", "abc")).map(_.stages),
      Right(Stage.values.toVector)
    )
    assert(GraphPipelineMain.parse(Seq("--stages", "identity")).isLeft)
    assert(GraphPipelineMain.parse(Seq("--code-version", "a", "--bogus", "x")).isLeft)
    assertEquals(
      GraphPipelineMain
        .parse(Seq("--code-version", "a", "--master", "local[2]", "--config", "c.conf"))
        .map(a => (a.master, a.configFile)),
      Right((Some("local[2]"), Some("c.conf")))
    )
  }
