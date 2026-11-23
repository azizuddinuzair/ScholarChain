package scholarchain.hadoop.pipeline

import java.io.{BufferedReader, InputStreamReader}
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scala.collection.mutable

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileStatus, Path}
import org.apache.hadoop.io.compress.CompressionCodecFactory

import scholarchain.hadoop.common.*

/** Reads job outputs back for the run report and the determinism digests (local reporting only; no
  * record is changed).
  */
object OutputFiles:
  /** Data files (`part-*`) under `dir`, recursively, sorted by path. */
  def partFiles(conf: Configuration, dir: Path): Vector[FileStatus] =
    val fs = dir.getFileSystem(conf)
    if !fs.exists(dir) then Vector.empty
    else
      def walk(st: FileStatus): Vector[FileStatus] =
        if st.isDirectory then
          fs.listStatus(st.getPath)
            .toVector
            .filterNot(s => s.getPath.getName.startsWith("_") || s.getPath.getName.startsWith("."))
            .sortBy(_.getPath.toString)
            .flatMap(walk)
        else if st.getPath.getName.startsWith("part-") then Vector(st)
        else Vector.empty
      walk(fs.getFileStatus(dir))

  /** Lines of one (possibly compressed) file. */
  def lines(conf: Configuration, file: Path)(f: String => Unit): Unit =
    val fs = file.getFileSystem(conf)
    val codec = new CompressionCodecFactory(conf).getCodec(file)
    val raw = fs.open(file)
    val in = if codec == null then raw else codec.createInputStream(raw)
    val reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))
    try
      var line = reader.readLine()
      while line != null do
        f(line)
        line = reader.readLine()
    finally reader.close()

  /** Every output directory (the parent directories of part files) under `root`, relative. */
  def outputDirs(conf: Configuration, root: Path): Vector[String] =
    // Qualify the root (a relative root resolves against the working directory) so that it
    // prefixes the qualified part-file paths the file system lists.
    val qualified = root.getFileSystem(conf).makeQualified(root)
    val prefix = qualified.toUri.getPath.stripSuffix("/") + "/"
    partFiles(conf, qualified)
      .map(_.getPath.getParent.toUri.getPath.stripPrefix(prefix))
      .distinct
      .sorted

/** Per-output determinism digests. An output is `<stage>/<name>/<schema version>` (for example
  * `J09-graph-export/pairs/mention-pair-candidate-v1`), including any partition subdirectories
  * (`year=2014`). For each output: its partition count, record count, and the SHA-256 over the
  * per-record SHA-256 digests in sorted order, where each record's digest covers its partition
  * subdirectory and its UTF-8 bytes. The digest does not depend on record order, part files, or
  * reducer assignment, and holds only 32 bytes per record in memory. Two runs with the same inputs
  * produce equivalent logical output when every digest matches.
  */
object OutputDigest:
  type Digest = OutputContentDigest
  val Digest: OutputContentDigest.type = OutputContentDigest

  /** The output a data directory belongs to: its first three path segments. */
  def outputOf(rel: String): String = rel.split('/').take(3).mkString("/")

  private def hex(bytes: Array[Byte]): String =
    val digits = "0123456789abcdef"
    val sb = new StringBuilder(bytes.length * 2)
    bytes.foreach { b =>
      sb.append(digits.charAt((b >>> 4) & 0x0f))
      sb.append(digits.charAt(b & 0x0f))
    }
    sb.toString

  /** Digests of every output under `runRoot` whose name `include` accepts (for example the outputs
    * of one stage, `J03-exact-index/...`); only the accepted outputs are read.
    */
  def digests(
      conf: Configuration,
      runRoot: Path,
      include: String => Boolean = _ => true
  ): Vector[Digest] =
    OutputFiles
      .outputDirs(conf, runRoot)
      .groupBy(outputOf)
      .toVector
      .filter((output, _) => include(output))
      .sortBy(_._1)
      .map { (output, dirs) =>
        val hashes = scala.collection.mutable.ArrayBuffer.empty[Array[Byte]]
        val md = MessageDigest.getInstance("SHA-256")
        dirs.sorted.foreach { rel =>
          val dir = new Path(runRoot, rel)
          val partition = rel.stripPrefix(output).stripPrefix("/")
          val files = dir
            .getFileSystem(conf)
            .listStatus(dir)
            .toVector
            .filter(_.getPath.getName.startsWith("part-"))
          files.sortBy(_.getPath.toString).foreach { f =>
            OutputFiles.lines(conf, f.getPath) { l =>
              hashes += md.digest((partition + "\n" + l).getBytes(StandardCharsets.UTF_8))
            }
          }
        }
        val sorted = hashes.toArray
        java.util.Arrays.sort(
          sorted,
          (a: Array[Byte], b: Array[Byte]) => java.util.Arrays.compareUnsigned(a, b)
        )
        sorted.foreach(h => md.update(h))
        Digest(output, dirs.size, sorted.length.toLong, hex(md.digest()))
      }

  private def left(s: String, n: Int) = s.padTo(n, ' ')
  private def right(s: String, n: Int) = s.reverse.padTo(n, ' ').reverse

  def render(ds: Vector[Digest]): Vector[String] =
    ds.map(d =>
      s"${left(d.dir, 62)} ${right(d.partitions.toString, 4)} ${right(d.records.toString, 9)} ${d.sha256}"
    )

  /** Outputs whose digest differs between two runs, or that exist in one run only. */
  def mismatches(a: Vector[Digest], b: Vector[Digest]): Vector[String] =
    val da = a.map(d => d.dir -> d).toMap
    val db = b.map(d => d.dir -> d).toMap
    (da.keySet ++ db.keySet).toVector.sorted.filter(d => da.get(d) != db.get(d))

  /** Usage: `OutputDigest <run root A> [<run root B>]`. With two roots, compares every digest and
    * fails if any output differs or exists in one run only.
    */
  def main(args: Array[String]): Unit =
    val conf = Pipeline.localConfiguration("target/hadoop-tmp")
    args.toVector match
      case Vector(a)    => render(digests(conf, new Path(a))).foreach(println)
      case Vector(a, b) =>
        val da = digests(conf, new Path(a)).map(d => d.dir -> d).toMap
        val db = digests(conf, new Path(b)).map(d => d.dir -> d).toMap
        val dirs = (da.keySet ++ db.keySet).toVector.sorted
        val mismatches = OutputDigest.mismatches(da.values.toVector, db.values.toVector)
        dirs.foreach { d =>
          val status = if mismatches.contains(d) then "DIFFERENT" else "match"
          val x = da.get(d).orElse(db.get(d)).get
          println(s"${status.padTo(9, ' ')} ${render(Vector(x)).head}")
        }
        println(
          s"outputs compared: ${dirs.size}, matching: ${dirs.size - mismatches.size}, different: ${mismatches.size}"
        )
        if mismatches.nonEmpty then throw new IllegalStateException("outputs differ between runs")
      case _ =>
        throw new IllegalArgumentException("usage: OutputDigest <run root A> [<run root B>]")

/** The run report printed after a pipeline run: counters per job, reject counts with examples, team
  * and pair extremes, the largest blocking group, output paths, and digests.
  */
object RunReport:
  private val TaskCounterNames = Vector(
    "MAP_INPUT_RECORDS",
    "MAP_OUTPUT_RECORDS",
    "COMBINE_INPUT_RECORDS",
    "COMBINE_OUTPUT_RECORDS",
    "REDUCE_INPUT_GROUPS",
    "REDUCE_INPUT_RECORDS"
  )

  def counterBlock(r: JobResult, reducers: Int): Vector[String] =
    val required = Counters.Required.map(n => s"    ${n.padTo(28, ' ')} ${r.counter(n)}")
    val detail =
      r.counters.getOrElse(Counters.DetailGroup, Map.empty).toVector.sorted.map { (n, v) =>
        s"    detail.${n.padTo(40, ' ')} $v"
      }
    val task = TaskCounterNames.map(n =>
      s"    task.${n.padTo(40, ' ')} ${r.counter(n, "org.apache.hadoop.mapreduce.TaskCounter")}"
    )
    Vector(s"  [${r.stage.stageId}] reducers=$reducers (run in this invocation)") ++
      required ++ detail ++ task

  final case class Extremes(
      maxTeamSize: Int,
      maxTeamWork: String,
      largestExpansion: Long,
      largestExpansionWork: String,
      largestGroup: Int,
      largestGroupKey: String,
      largestBlock: Int,
      largestBlockKey: String
  )

  /** Largest team, largest pair expansion (every team is expanded in full since D69, so it is the
    * pair count of the largest team), largest blocking group, and largest emitted block.
    */
  def extremes(conf: Configuration, runRoot: Path): Extremes =
    var maxTeam = 0
    var maxTeamWork = "-"
    var largest = 0L
    var largestWork = "-"
    OutputFiles
      .partFiles(conf, new Path(RunLayout.stageDir(runRoot, Stage.J07), OutputNames.Teams))
      .foreach { f =>
        OutputFiles.lines(conf, f.getPath) { line =>
          val o = ujson.read(line)
          val n = o("teamSize").num.toInt
          val w = o("workId").str
          if n > maxTeam || (n == maxTeam && w < maxTeamWork) then
            maxTeam = n
            maxTeamWork = w
          val pairs = scholarchain.hadoop.teams.PairExpansion.pairCount(n.toLong)
          if pairs > largest || (pairs == largest && w < largestWork) then
            largest = pairs
            largestWork = w
        }
      }
    var group = 0
    var groupKey = "-"
    OutputFiles
      .partFiles(conf, new Path(RunLayout.stageDir(runRoot, Stage.J05), OutputNames.Groups))
      .foreach { f =>
        OutputFiles.lines(conf, f.getPath) { line =>
          val o = ujson.read(line)
          val n = o("members").num.toInt
          val k = o("primaryKey").str
          if n > group || (n == group && k < groupKey) then
            group = n
            groupKey = k
        }
      }
    var block = 0
    var blockKey = "-"
    OutputFiles
      .partFiles(conf, new Path(RunLayout.stageDir(runRoot, Stage.J05), OutputNames.Blocks))
      .foreach { f =>
        OutputFiles.lines(conf, f.getPath) { line =>
          val o = ujson.read(line)
          val n = o("members").arr.size
          val k = o("key").str
          if n > block || (n == block && k < blockKey) then
            block = n
            blockKey = k
        }
      }
    Extremes(maxTeam, maxTeamWork, largest, largestWork, group, groupKey, block, blockKey)

  /** Reject counts by stage and reason, with up to `examples` examples each (smallest lines). */
  def rejects(conf: Configuration, runRoot: Path, examples: Int): Vector[String] =
    Stage.values.toVector.flatMap { stage =>
      val counts = mutable.TreeMap.empty[String, Long]
      val samples = mutable.TreeMap.empty[String, Vector[String]]
      OutputFiles
        .partFiles(conf, new Path(RunLayout.stageDir(runRoot, stage), OutputNames.Rejects))
        .foreach { f =>
          OutputFiles.lines(conf, f.getPath) { line =>
            val reason = ujson.read(line)("reasonCode").str
            counts(reason) = counts.getOrElse(reason, 0L) + 1
            samples(reason) =
              (samples.getOrElse(reason, Vector.empty) :+ line).sorted.take(examples)
          }
        }
      if counts.isEmpty then Vector(s"  [${stage.stageId}] no rejects")
      else
        counts.toVector.flatMap { (reason, n) =>
          s"  [${stage.stageId}] $reason: $n" +: samples(reason).map { l =>
            val o = ujson.read(l)
            def opt(k: String) = o.obj
              .get(k)
              .filter(_ != ujson.Null)
              .map(_.toString.stripPrefix("\"").stripSuffix("\""))
              .getOrElse("-")
            s"      e.g. key=${opt("sourceRecordKey")} input=${opt("inputName")} offset=${opt("byteOffset")} detail=${opt("detail")}"
          }
        }
    }
