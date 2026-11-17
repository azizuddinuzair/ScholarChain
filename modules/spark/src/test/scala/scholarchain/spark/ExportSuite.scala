package scholarchain.spark

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*

import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Job 11 on the fixture: the load manifests for Neptune, DynamoDB, S3 Vectors, and S3 (tables,
  * paths, schema versions, partition columns, row counts, file SHA-256s) and the run manifest's
  * stage list and invariants.
  */
class ExportSuite extends SparkSuite:
  private def runDir = Paths.get(FixtureRun.result.runDir)
  private def outputRoot: Path = runDir.getParent

  private def manifest(target: LoadTarget): LoadManifest =
    val text = new String(
      Files.readAllBytes(runDir.resolve(s"${ExportJob.ManifestDir}/${ExportJob.fileName(target)}")),
      StandardCharsets.UTF_8
    )
    Wire.decode[LoadManifest](text).fold(e => fail(s"$target manifest invalid: $e"), identity)

  private val allTables = Set(
    "researcher",
    "work",
    "venue",
    "topic",
    "institution",
    "authored",
    "resolves-to",
    "coauthor",
    "coauthor-support",
    "component-summary",
    "path-evidence",
    "distance-estimate",
    "community",
    "community-link",
    "researcher-metrics",
    "temporal-trend",
    "researcher-temporal-delta",
    "researcher-fact",
    "community-fact",
    "path-fact",
    "work-fact"
  )

  test("four valid load manifests; S3 lists every table, the others their store's tables") {
    val manifests = LoadTarget.values.toVector.map(manifest)
    assert(manifests.forall(_.graphRunId == FixtureRun.result.graphRunId))
    assertEquals(manifest(LoadTarget.S3).tables.map(_.tableName).toSet, allTables)
    assertEquals(
      manifest(LoadTarget.S3_VECTORS).tables.map(_.tableName).toSet,
      Set("researcher-fact", "community-fact", "path-fact", "work-fact")
    )
    assertEquals(
      manifest(LoadTarget.NEPTUNE).tables.map(_.tableName).toSet,
      ExportJob.tablesFor(LoadTarget.NEPTUNE)
    )
    assertEquals(
      manifest(LoadTarget.DYNAMODB).tables.map(_.tableName).toSet,
      ExportJob.tablesFor(LoadTarget.DYNAMODB)
    )
    assertEquals(manifests, FixtureRun.result.loadManifests)
  }

  test("every listed file exists under the output root with the listed size and SHA-256") {
    val s3 = manifest(LoadTarget.S3)
    val runSegment = runDir.getFileName.toString
    s3.tables.foreach { t =>
      assert(t.path.startsWith(s"$runSegment/"), t.path)
      assert(t.files.nonEmpty, t.tableName)
      t.files.foreach { f =>
        val p = outputRoot.resolve(f.path)
        val bytes = Files.readAllBytes(p)
        val hex =
          MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
        assertEquals((f.sha256, f.bytes), (hex, bytes.length.toLong), f.path)
        assert(p.getFileName.toString.endsWith(".parquet"), f.path)
      }
      // Every Parquet data file of the table is listed (no file missed).
      val onDisk = Files
        .walk(outputRoot.resolve(t.path))
        .iterator()
        .asScala
        .filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(".parquet"))
        .map(p => outputRoot.relativize(p).toString)
        .toSet
      assertEquals(t.files.map(_.path).toSet, onDisk, t.tableName)
    }
  }

  test("row counts, schema versions, and partition columns match the written tables") {
    val s3 = manifest(LoadTarget.S3).tables.map(t => t.tableName -> t).toMap
    assertEquals(s3("researcher").rowCount, 21L)
    assertEquals(s3("researcher").partitionColumns, Vector.empty)
    assertEquals(s3("researcher-metrics").rowCount, 45L)
    assertEquals(s3("researcher-metrics").partitionColumns, Vector("window"))
    assertEquals(s3("researcher-metrics").schemaVersion, SchemaVersions.ResearcherMetrics)
    assertEquals(s3("coauthor").rowCount, 39L)
    assertEquals(s3("community").rowCount, 19L)
    assertEquals(s3("work-fact").rowCount, 26L)
    assertEquals(s3("researcher-temporal-delta").partitionColumns, Vector.empty)
    s3.values.foreach(t =>
      assertEquals(
        t.rowCount,
        SparkTestSession.spark.read.parquet(outputRoot.resolve(t.path).toString).count(),
        t.tableName
      )
    )
  }

  test("the run manifest lists all eleven stages, the parameters, and only passing invariants") {
    val m = FixtureRun.result.manifest
    assertEquals(
      m.parameters("stages"),
      "identity,coauthor,breadth,components,paths,communities,bridges,coreness,temporal,facts,export"
    )
    assertEquals(m.parameters("factListCap"), "2")
    val names = m.invariants.map(_.name).toSet
    for n <- Seq(
        "communitiesConverged.all-years",
        "corenessConverged.w2010",
        "pathHopsHaveEdges",
        "coauthorEdgesPointToResearchers",
        "communityLinksPointToCommunities",
        "loadManifestTablesWritten",
        "authoredPointsToWork"
      )
    do assert(names(n), n)
    assertEquals(m.invariants.filterNot(_.passed), Vector.empty)
    assertEquals(m.counters("rows.path-fact"), FixtureRun.result.paths.get.evidence.size.toLong)
  }
