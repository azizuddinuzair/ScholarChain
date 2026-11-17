package scholarchain.spark

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scala.util.Using

import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.spark.sql.SparkSession

import scholarchain.core.model.{LoadFile, LoadManifest, LoadTable, LoadTarget}
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Job 11 (export): load manifests for Neptune, DynamoDB, S3 Vectors, and S3. Every graph table is
  * already written as partitioned Parquet by the stage that produced it (layout in
  * [[GraphLayout]]); this job lists, per store, the tables its Phase 7 loader reads, with schema
  * version, partition columns, row count (read back from the written Parquet), and every data file
  * with its SHA-256 and size. Paths are relative to the graph output root (they start with
  * `run=<hex>/`). Format conversion and loading are Phase 7.
  *
  * Files are hashed by streaming them through the driver (constant memory); no table content is
  * collected.
  */
object ExportJob:
  val ManifestDir = "load-manifests"

  /** Which written tables each store's loader reads (by table name). S3 gets every table. */
  val tablesFor: Map[LoadTarget, Set[String]] = Map(
    LoadTarget.NEPTUNE -> Set(
      "researcher",
      "work",
      "venue",
      "topic",
      "institution",
      "authored",
      "resolves-to",
      "coauthor",
      "community",
      "community-link",
      "researcher-metrics"
    ),
    LoadTarget.DYNAMODB -> Set(
      "researcher-metrics",
      "component-summary",
      "community",
      "distance-estimate",
      "temporal-trend",
      "researcher-temporal-delta",
      "path-evidence",
      "coauthor-support"
    ),
    LoadTarget.S3_VECTORS -> Set("researcher-fact", "community-fact", "path-fact", "work-fact")
  )

  def fileName(target: LoadTarget): String = s"${target.toString.toLowerCase}.json"

  /** Writes `<runDir>/load-manifests/<target>.json` for every target; returns the manifests. */
  def run(
      spark: SparkSession,
      layout: GraphLayout,
      graphRunId: String,
      ledger: RunLedger
  ): Vector[LoadManifest] =
    val runPath = new Path(layout.runDir)
    val fs = runPath.getFileSystem(spark.sparkContext.hadoopConfiguration)
    val runSegment = runPath.getName
    val tables = ledger.tables.map { t =>
      val root = fs.makeQualified(new Path(runPath, t.path))
      val found = dataFiles(fs, root)
      // An empty partitioned table has no data file (and no readable schema): 0 rows.
      val rows = if found.isEmpty then 0L else spark.read.parquet(root.toString).count()
      val files = found.map { (p, bytes) =>
        val relative = root.toUri.relativize(p.toUri).getPath
        LoadFile(s"$runSegment/${t.path}/$relative", sha256(fs, p), bytes)
      }
      LoadTable(
        t.tableName,
        s"$runSegment/${t.path}",
        t.schemaVersion,
        t.partitionColumns,
        rows,
        files
      )
    }
    val byName = tables.map(t => t.tableName -> t).toMap
    tables.foreach(t => ledger.count(s"rows.${t.tableName}", t.rowCount))
    val manifests = LoadTarget.values.toVector.map { target =>
      val wanted = tablesFor.get(target)
      LoadManifest(
        schemaVersion = SchemaVersions.LoadManifest,
        graphRunId = graphRunId,
        target = target,
        tables = tables.filter(t => wanted.forall(_(t.tableName)))
      )
    }
    val missing = tablesFor.values.flatten.toSet.filterNot(byName.contains)
    ledger.invariant(
      "loadManifestTablesWritten",
      missing.isEmpty,
      if missing.isEmpty then s"${tables.size} tables listed"
      else
        s"tables named by a load manifest but not written: ${missing.toVector.sorted.mkString(", ")}"
    )
    manifests.foreach { m =>
      val json = Wire.encode(m) match
        case Right(j)     => j
        case Left(errors) =>
          throw new IllegalStateException(
            s"load manifest ${m.target} is invalid: ${errors.mkString("; ")}"
          )
      Using.resource(fs.create(new Path(runPath, s"$ManifestDir/${fileName(m.target)}"), false)) {
        out =>
          out.write(json.getBytes(StandardCharsets.UTF_8))
      }
    }
    manifests

  /** Data files under `root` (recursive), excluding hidden and marker files, sorted by path. */
  private def dataFiles(fs: FileSystem, root: Path): Vector[(Path, Long)] =
    val it = fs.listFiles(root, true)
    val out = Vector.newBuilder[(Path, Long)]
    while it.hasNext do
      val s = it.next()
      val name = s.getPath.getName
      val hiddenDir = root.toUri
        .relativize(s.getPath.toUri)
        .getPath
        .split('/')
        .exists(seg => seg.startsWith("_") || seg.startsWith("."))
      if s.isFile && !hiddenDir && !name.startsWith("_") && !name.startsWith(".") then
        out += (s.getPath -> s.getLen)
    out.result().sortBy(_._1.toString)

  private def sha256(fs: FileSystem, p: Path): String =
    val digest = MessageDigest.getInstance("SHA-256")
    Using.resource(fs.open(p)) { in =>
      val buf = new Array[Byte](1 << 16)
      var n = in.read(buf)
      while n >= 0 do
        if n > 0 then digest.update(buf, 0, n)
        n = in.read(buf)
    }
    digest.digest().map(b => f"${b & 0xff}%02x").mkString
