package scholarchain.hadoop.common

import java.io.{DataInput, DataOutput}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileStatus, FileSystem, Path}
import org.apache.hadoop.io.{IOUtils, LongWritable, Text, Writable}
import org.apache.hadoop.io.compress.CompressionCodecFactory
import org.apache.hadoop.mapreduce.{
  InputFormat,
  InputSplit,
  JobContext,
  RecordReader,
  TaskAttemptContext
}
import org.apache.hadoop.mapreduce.lib.input.{FileSplit, LineRecordReader}

import scholarchain.core.model.SourceType

/** How a tagged input is read.
  *   - LINES: one record per line (JSON Lines). A line is never split across mappers: Hadoop's line
  *     reader skips the partial first line of a split and reads past the split end to finish the
  *     last line.
  *   - WHOLE_FILE: one record per file (for example one ORCID XML record per file); never split.
  */
enum InputMode:
  case LINES, WHOLE_FILE

/** One input of a job. `tag` tells the mapper what the records are; `dataset` and `snapshot` are
  * written into provenance and rejects. `optional` inputs may be absent (an upstream output with no
  * records creates no directory).
  */
final case class InputSpec(
    tag: String,
    path: String,
    mode: InputMode,
    dataset: Option[SourceType],
    snapshot: String,
    suffix: Option[String] = None,
    optional: Boolean = false
)

object TaggedInputs:
  private val P = "scholarchain.tagged."

  def set(conf: Configuration, specs: Seq[InputSpec]): Unit =
    conf.setInt(P + "count", specs.size)
    specs.zipWithIndex.foreach { (s, i) =>
      conf.set(s"$P$i.tag", s.tag)
      conf.set(s"$P$i.path", s.path)
      conf.set(s"$P$i.mode", s.mode.toString)
      conf.set(s"$P$i.dataset", s.dataset.fold("")(_.toString))
      conf.set(s"$P$i.snapshot", s.snapshot)
      conf.set(s"$P$i.suffix", s.suffix.getOrElse(""))
      conf.setBoolean(s"$P$i.optional", s.optional)
    }

  def get(conf: Configuration): Vector[InputSpec] =
    (0 until conf.getInt(P + "count", 0)).toVector.map { i =>
      InputSpec(
        conf.get(s"$P$i.tag"),
        conf.get(s"$P$i.path"),
        InputMode.valueOf(conf.get(s"$P$i.mode")),
        Option(conf.get(s"$P$i.dataset")).filter(_.nonEmpty).map(SourceType.valueOf),
        conf.get(s"$P$i.snapshot"),
        Option(conf.get(s"$P$i.suffix")).filter(_.nonEmpty),
        conf.getBoolean(s"$P$i.optional", false)
      )
    }

  /** Data files under `path` (or `path` itself), sorted by path, skipping hidden and `_` files. */
  def listFiles(conf: Configuration, spec: InputSpec): Vector[FileStatus] =
    val root = new Path(spec.path)
    val fs = root.getFileSystem(conf)
    if !fs.exists(root) then
      if spec.optional then Vector.empty
      else throw new java.io.FileNotFoundException(s"input ${spec.tag} not found: ${spec.path}")
    else
      def visible(p: Path) = !p.getName.startsWith("_") && !p.getName.startsWith(".")
      def walk(st: FileStatus): Vector[FileStatus] =
        if st.isDirectory then
          fs.listStatus(st.getPath)
            .toVector
            .filter(s => visible(s.getPath))
            .sortBy(_.getPath.toString)
            .flatMap(walk)
        else Vector(st)
      walk(fs.getFileStatus(root))
        .filter(st => spec.suffix.forall(sfx => st.getPath.getName.endsWith(sfx)))
        .sortBy(_.getPath.toString)

/** A split of one tagged input file. */
class TaggedSplit(
    var specIndex: Int,
    var path: String,
    var start: Long,
    var length: Long
) extends InputSplit
    with Writable:
  def this() = this(-1, "", 0L, 0L)
  override def getLength: Long = length
  override def getLocations: Array[String] = Array.empty
  override def write(out: DataOutput): Unit =
    out.writeInt(specIndex)
    Text.writeString(out, path)
    out.writeLong(start)
    out.writeLong(length)
  override def readFields(in: DataInput): Unit =
    specIndex = in.readInt()
    path = Text.readString(in)
    start = in.readLong()
    length = in.readLong()
  def fileName: String = new Path(path).getName

/** Input format over the tagged inputs in the job configuration. Splits are computed in sorted file
  * order, so the split list is deterministic. Uncompressed LINES files are split at
  * `mapreduce.input.fileinputformat.split.maxsize` (default: one split per file); compressed files
  * and WHOLE_FILE inputs are never split.
  */
class TaggedInputFormat extends InputFormat[LongWritable, Text]:
  override def getSplits(context: JobContext): java.util.List[InputSplit] =
    val conf = context.getConfiguration
    val codecs = new CompressionCodecFactory(conf)
    val maxSplit = conf.getLong("mapreduce.input.fileinputformat.split.maxsize", Long.MaxValue)
    val splits = TaggedInputs.get(conf).zipWithIndex.flatMap { (spec, i) =>
      TaggedInputs.listFiles(conf, spec).flatMap { st =>
        val len = st.getLen
        val p = st.getPath.toString
        val whole =
          spec.mode == InputMode.WHOLE_FILE || codecs.getCodec(st.getPath) != null || len == 0
        if whole then Vector(new TaggedSplit(i, p, 0L, len))
        else
          val size = math.max(1L, maxSplit)
          (0L until len by size).toVector
            .map(s => new TaggedSplit(i, p, s, math.min(size, len - s)))
      }
    }
    new java.util.ArrayList[InputSplit](splits.map(s => s: InputSplit).asJava)

  override def createRecordReader(
      split: InputSplit,
      context: TaskAttemptContext
  ): RecordReader[LongWritable, Text] = new TaggedRecordReader

/** Reads one tagged split: lines through Hadoop's `LineRecordReader`, or one whole file. */
class TaggedRecordReader extends RecordReader[LongWritable, Text]:
  private var lines: LineRecordReader = null
  private var wholeKey: LongWritable = null
  private var wholeValue: Text = null
  private var wholeDone = false
  private var wholePath: Path = null
  private var conf: Configuration = null

  override def initialize(split: InputSplit, context: TaskAttemptContext): Unit =
    val ts = split.asInstanceOf[TaggedSplit]
    conf = context.getConfiguration
    val spec = TaggedInputs.get(conf)(ts.specIndex)
    val path = new Path(ts.path)
    spec.mode match
      case InputMode.LINES =>
        lines = new LineRecordReader()
        lines.initialize(new FileSplit(path, ts.start, ts.length, Array.empty[String]), context)
      case InputMode.WHOLE_FILE =>
        wholePath = path

  override def nextKeyValue(): Boolean =
    if lines != null then lines.nextKeyValue()
    else if wholeDone then false
    else
      wholeDone = true
      val fs: FileSystem = wholePath.getFileSystem(conf)
      val codec = new CompressionCodecFactory(conf).getCodec(wholePath)
      val raw = fs.open(wholePath)
      val in = if codec == null then raw else codec.createInputStream(raw)
      try
        val bytes = in.readAllBytes()
        wholeKey = new LongWritable(0L)
        wholeValue = new Text()
        wholeValue.set(bytes)
        true
      finally IOUtils.closeStream(in)

  override def getCurrentKey: LongWritable =
    if lines != null then lines.getCurrentKey else wholeKey

  override def getCurrentValue: Text =
    if lines != null then lines.getCurrentValue else wholeValue

  override def getProgress: Float =
    if lines != null then lines.getProgress else if wholeDone then 1.0f else 0.0f

  override def close(): Unit = if lines != null then lines.close()
