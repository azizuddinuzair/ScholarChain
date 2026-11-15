package scholarchain.hadoop.graphexport

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}

import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, WireContract}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.exact.Records

/** Input tags of J09 and the Spark-ready directory and partition column of each record type.
  * MatchCandidate records are not exported: Phase 5 entity resolution reads them from the J04 and
  * J06 outputs, and Spark consumes resolved links, not candidates.
  */
object ExportTags:
  val Work = "work"
  val Venue = "venue"
  val AuthorPaper = "author-paper"
  val MentionTeam = "mention-team"
  val MentionPair = "mention-pair"
  val Profile = "profile"
  val Topic = "topic"
  val Institution = "institution"
  val WorkText = "work-text"

  private def year(y: Option[Int]): String = s"year=${y.fold("unknown")(_.toString)}"

  /** Export placement of one validated record: (directory relative to the job output, sort ID).
    * Directories use Hive-style partition columns (`year=`, `source=`), which Spark's file sources
    * discover.
    */
  def placement(tag: String, line: String, spec: InputSpec, split: TaggedSplit, offset: Long)(
      decode: [T] => (String, WireContract[T]) => Option[T]
  ): Option[(String, String)] =
    def d[T](using c: WireContract[T]): Option[T] = decode[T](line, c)
    tag match
      case Work =>
        d[WorkRecord].map(w =>
          (
            s"works/${SchemaVersions.Work}/source=${w.source}/${year(w.year)}",
            s"${w.workId}|${w.sourceRecordId}"
          )
        )
      case Venue =>
        d[scholarchain.core.model.Venue].map(v => (s"venues/${SchemaVersions.Venue}", v.venueId))
      case AuthorPaper =>
        d[AuthorPaperRecord].map(a =>
          (s"author-papers/${SchemaVersions.AuthorPaper}/${year(a.year)}", a.mentionId)
        )
      case MentionTeam =>
        d[scholarchain.core.model.MentionTeam].map(t =>
          (s"teams/${SchemaVersions.MentionTeam}/${year(t.year)}", t.workId)
        )
      case MentionPair =>
        d[MentionPairCandidate].map(p =>
          (
            s"pairs/${SchemaVersions.MentionPairCandidate}/${year(p.year)}",
            s"${p.mentionA}|${p.mentionB}"
          )
        )
      case Profile =>
        d[SourceAuthorProfile].map(p =>
          (s"profiles/${SchemaVersions.SourceAuthorProfile}/source=${p.sourceType}", p.profileId)
        )
      case Topic =>
        d[scholarchain.core.model.Topic].map(t => (s"topics/${SchemaVersions.Topic}", t.topicId))
      case Institution =>
        d[scholarchain.core.model.Institution].map(i =>
          (s"institutions/${SchemaVersions.Institution}", i.institutionId)
        )
      case WorkText =>
        d[scholarchain.core.model.WorkText].map(t =>
          (s"work-texts/${SchemaVersions.WorkText}", t.workTextId)
        )
      case other => throw new IllegalStateException(s"unknown J09 input $other")

/** J09 mapper: validates every record against its `core` contract (failures are schema-failure
  * rejects) and keys it by `<export directory>\t<sort id>`.
  */
class GraphExportMapper extends BaseMapper[LongWritable, Text]:
  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val (spec, split) = taggedInput(context)
    counters.inc(Counters.Input)
    val line = value.toString
    val decoder = [T] =>
      (l: String, c: WireContract[T]) =>
        Records.decode[T](l, spec, split, key.get, settings, counters, out)(using c)
    ExportTags.placement(spec.tag, line, spec, split, key.get)(decoder).foreach { (dir, id) =>
      emit(context, s"$dir\t$id", line)
    }

/** J09 reducer: writes each record to its partition directory, in key order (values of one key in
  * sorted order).
  */
class GraphExportReducer extends BaseReducer:
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val k = key.toString
    val dir = k.substring(0, k.indexOf('\t'))
    val all = strings(values).sorted
    if all.distinct.size < all.size then
      counters.inc(Counters.Duplicate, (all.size - all.distinct.size).toLong)
    all.distinct.foreach { line =>
      out.write(dir, line)
      counters.inc(Counters.Accepted)
      counters.detail("EXPORTED_" + dir.takeWhile(_ != '/').toUpperCase(java.util.Locale.ROOT))
    }

object GraphCandidateExportJob:
  def configure(
      base: Configuration,
      settings: PipelineSettings,
      inputs: Seq[InputSpec],
      outputDir: Path
  ): Job =
    val job = JobSupport.newJob(
      base,
      settings,
      Stage.J09,
      classOf[TaggedInputFormat],
      classOf[GraphExportMapper],
      classOf[GraphExportReducer],
      outputDir
    )
    TaggedInputs.set(job.getConfiguration, inputs)
    job
