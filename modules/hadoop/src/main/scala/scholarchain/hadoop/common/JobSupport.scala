package scholarchain.hadoop.common

import java.nio.charset.StandardCharsets

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{NullWritable, Text}
import org.apache.hadoop.io.compress.{
  BZip2Codec,
  CompressionCodec,
  DefaultCodec,
  GzipCodec,
  SnappyCodec
}
import org.apache.hadoop.mapreduce.{InputFormat, Job, Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.output.{FileOutputFormat, LazyOutputFormat, TextOutputFormat}

import scholarchain.core.config.CompressionCodecName

/** Base mapper: reads the task settings, registers the required counters, and opens the named
  * outputs in `setup`. All fields are task-local; nothing is shared between tasks.
  */
abstract class BaseMapper[KI, VI] extends Mapper[KI, VI, Text, Text]:
  protected var settings: TaskSettings = null
  protected var counters: TaskCounters = null
  protected var out: Outputs = null
  private val keyOut = new Text()
  private val valueOut = new Text()

  protected def init(context: Mapper[KI, VI, Text, Text]#Context): Unit = ()

  override def setup(context: Mapper[KI, VI, Text, Text]#Context): Unit =
    settings = TaskSettings.read(context.getConfiguration)
    counters = new TaskCounters(context)
    out = new Outputs(context)
    init(context)

  override def cleanup(context: Mapper[KI, VI, Text, Text]#Context): Unit = out.close()

  protected def emit(context: Mapper[KI, VI, Text, Text]#Context, k: String, v: String): Unit =
    keyOut.set(k)
    valueOut.set(v)
    context.write(keyOut, valueOut)

  /** The tagged input spec and split this map task reads. */
  protected def taggedInput(context: Mapper[KI, VI, Text, Text]#Context): (InputSpec, TaggedSplit) =
    val split = context.getInputSplit.asInstanceOf[TaggedSplit]
    (TaggedInputs.get(context.getConfiguration)(split.specIndex), split)

/** Base reducer writing only named outputs (no default output). */
abstract class BaseReducer extends Reducer[Text, Text, NullWritable, Text]:
  protected var settings: TaskSettings = null
  protected var counters: TaskCounters = null
  protected var out: Outputs = null

  override def setup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    settings = TaskSettings.read(context.getConfiguration)
    counters = new TaskCounters(context)
    out = new Outputs(context)

  override def cleanup(context: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out.close()

  /** The values of one group as strings (Hadoop reuses the `Text` instance while iterating). */
  protected def strings(values: java.lang.Iterable[Text]): Vector[String] =
    values.asScala.iterator.map(_.toString).toVector

/** Content digest of one job output `<stage>/<name>/<schema version>`: partition count, record
  * count, and the SHA-256 over its sorted per-record SHA-256 digests (see `pipeline.OutputDigest`).
  */
final case class OutputContentDigest(dir: String, partitions: Int, records: Long, sha256: String)

/** Result of one job run in the current invocation: its counters (group -> name -> value) and, when
  * run through `Pipeline.run`, the content digest of each of its outputs.
  *
  * @param skipped
  *   always false. Since repair 04 (ruling 10) a job never reuses output it did not produce in the
  *   current invocation ([[JobSupport.run]] refuses an existing output directory); the field is
  *   kept so that existing callers compile.
  */
final case class JobResult(
    stage: Stage,
    outputDir: String,
    counters: Map[String, Map[String, Long]],
    skipped: Boolean,
    outputs: Vector[OutputContentDigest] = Vector.empty
):
  def counter(name: String, group: String = Counters.Group): Long =
    counters.getOrElse(group, Map.empty).getOrElse(name, 0L)

object JobSupport:
  /** Counter groups saved in `_counters.json` and printed in the run summary. */
  val ReportedGroups: Vector[String] =
    Vector(Counters.Group, Counters.DetailGroup, "org.apache.hadoop.mapreduce.TaskCounter")

  def codecClass(c: CompressionCodecName): Class[? <: CompressionCodec] = c match
    case CompressionCodecName.DEFLATE => classOf[DefaultCodec]
    case CompressionCodecName.GZIP    => classOf[GzipCodec]
    case CompressionCodecName.BZIP2   => classOf[BZip2Codec]
    case CompressionCodecName.SNAPPY  => classOf[SnappyCodec]

  /** A job with the settings, compression, explicit partitioner, reducer count, and lazy named
    * outputs every ScholarChain job shares. Speculative execution is off, so no task attempt runs
    * twice concurrently.
    */
  def newJob(
      base: Configuration,
      settings: PipelineSettings,
      stage: Stage,
      inputFormat: Class[? <: InputFormat[?, ?]],
      mapper: Class[? <: Mapper[?, ?, ?, ?]],
      reducer: Class[? <: Reducer[?, ?, ?, ?]],
      outputDir: Path
  ): Job =
    val conf = new Configuration(base)
    Settings.write(conf, settings, stage)
    val codec = codecClass(settings.codec)
    conf.setBoolean("mapreduce.map.output.compress", true)
    conf.setClass("mapreduce.map.output.compress.codec", codec, classOf[CompressionCodec])
    conf.setBoolean("mapreduce.map.speculative", false)
    conf.setBoolean("mapreduce.reduce.speculative", false)
    val job =
      Job.getInstance(conf, s"scholarchain ${stage.stageId} ${settings.runId.takeRight(12)}")
    job.setJarByClass(classOf[StableKeyPartitioner])
    job.setInputFormatClass(inputFormat)
    job.setMapperClass(mapper)
    job.setReducerClass(reducer)
    job.setMapOutputKeyClass(classOf[Text])
    job.setMapOutputValueClass(classOf[Text])
    job.setOutputKeyClass(classOf[NullWritable])
    job.setOutputValueClass(classOf[Text])
    job.setPartitionerClass(classOf[StableKeyPartitioner])
    job.setNumReduceTasks(settings.reducers.forJob(stage.reducerName))
    LazyOutputFormat.setOutputFormatClass(job, classOf[TextOutputFormat[NullWritable, Text]])
    FileOutputFormat.setOutputPath(job, outputDir)
    FileOutputFormat.setCompressOutput(job, true)
    FileOutputFormat.setOutputCompressorClass(job, codec)
    job

  /** Runs a job in the current invocation. If `outputDir` already exists (complete or not), it was
    * written by an earlier invocation: the job refuses to run, because output is never reused
    * (ruling 10: nothing produced by an earlier invocation, possibly by other code, is reported or
    * read as this invocation's output) and never overwritten or deleted. Rerun with a new attempt
    * number (a new run ID, hence a new output path).
    */
  def run(job: Job, stage: Stage, outputDir: Path): JobResult =
    val conf = job.getConfiguration
    val fs = outputDir.getFileSystem(conf)
    val countersFile = new Path(outputDir, "_counters.json")
    if fs.exists(outputDir) then
      throw new IllegalStateException(
        s"${stage.stageId}: $outputDir already exists from an earlier invocation. Output is " +
          "never reused or overwritten (ruling 10); rerun with a new --attempt number."
      )
    else
      val loader = classOf[StableKeyPartitioner].getClassLoader
      val previous = Thread.currentThread.getContextClassLoader
      Thread.currentThread.setContextClassLoader(loader)
      conf.setClassLoader(loader)
      val ok =
        try job.waitForCompletion(false)
        finally Thread.currentThread.setContextClassLoader(previous)
      if !ok then
        throw new IllegalStateException(s"${stage.stageId}: Hadoop job failed (${job.getJobID})")
      val counters = ReportedGroups.flatMap { g =>
        val group = job.getCounters.getGroup(g)
        if group == null then None
        else Some(g -> group.iterator.asScala.map(c => c.getName -> c.getValue).toMap)
      }.toMap
      writeCounters(fs, countersFile, counters)
      JobResult(stage, outputDir.toString, counters, skipped = false)

  private def writeCounters(
      fs: org.apache.hadoop.fs.FileSystem,
      file: Path,
      counters: Map[String, Map[String, Long]]
  ): Unit =
    val obj = ujson.Obj.from(counters.toVector.sortBy(_._1).map { (g, cs) =>
      g -> ujson.Obj.from(cs.toVector.sortBy(_._1).map((n, v) => n -> ujson.Num(v.toDouble)))
    })
    val o = fs.create(file, false)
    try o.write(ujson.write(obj, indent = 2).getBytes(StandardCharsets.UTF_8))
    finally o.close()

  def readCounters(
      fs: org.apache.hadoop.fs.FileSystem,
      file: Path
  ): Map[String, Map[String, Long]] =
    val in = fs.open(file)
    val text =
      try new String(in.readAllBytes(), StandardCharsets.UTF_8)
      finally in.close()
    ujson.read(text).obj.toMap.map { (g, v) =>
      g -> v.obj.toMap.map((n, x) => n -> x.num.toLong)
    }
