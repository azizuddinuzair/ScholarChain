package scholarchain.hadoop.dblp

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, Text}
import org.apache.hadoop.mapreduce.{Mapper, Reducer}

import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.entityresolution.titles.Titles
import scholarchain.hadoop.common.*
import scholarchain.hadoop.teams.TeamKeys

/** J01 mapper: one complete DBLP record -> a WorkRecord (key `W\t<dblp key>`, value
  * `<input>\t<offset>\t<work id>\t<RawText.encode of the raw XML record>\t<work json>`) and, when
  * the work names a venue, a venue sighting (key `V\t<venue id>`); malformed, truncated, oversize,
  * and unsupported records go to the reject output.
  */
class DblpExtractMapper extends BaseMapper[LongWritable, DblpRecordWritable]:
  private var parser: DblpRecordParser = null
  private var ctx: ExtractContext = null

  override protected def init(
      context: Mapper[LongWritable, DblpRecordWritable, Text, Text]#Context
  ): Unit =
    val conf = context.getConfiguration
    val dtdPath = new Path(conf.get(Settings.DblpDtdPath))
    val in = dtdPath.getFileSystem(conf).open(dtdPath)
    val dtd =
      try in.readAllBytes()
      finally in.close()
    parser = new DblpRecordParser(DtdEntities.load(dtd))
    ctx = ExtractContext(
      settings.stageId,
      settings.runId,
      conf.get(Settings.DblpSnapshot),
      settings.dblpRecordTypes,
      settings.erPolicyVersion
    )

  override def map(
      key: LongWritable,
      value: DblpRecordWritable,
      context: Mapper[LongWritable, DblpRecordWritable, Text, Text]#Context
  ): Unit =
    counters.inc(Counters.Input)
    counters.detail(s"RECORD_TYPE_${value.recordType}")
    if value.truncated then counters.detail("TRUNCATED_RECORDS")
    val (outcome, raw) = DblpExtract.extractRaw(value, parser, ctx)
    outcome match
      case ExtractOutcome.Accepted(work, json, venue, notes) =>
        notes.foreach(counters.detail(_))
        // The raw record's excerpt and hash travel with the work, so a duplicate-record reject in
        // the reducer hashes the raw XML record, never the derived JSON (which holds the run ID).
        emit(
          context,
          s"W\t${work.sourceRecordId}",
          s"${value.inputName}\t${value.offset}\t${work.workId}\t${RawText.of(raw).encode}\t$json"
        )
        venue.foreach(v => emit(context, s"V\t${v.venueId}", s"1\t${v.dblpKey}\t${v.name}"))
      case ExtractOutcome.Rejected(reject, schemaFailure, missingKey) =>
        if schemaFailure then counters.inc(Counters.SchemaFailure)
        if missingKey then counters.inc(Counters.MissingKey)
        Rejects.emit(out, counters, reject)

/** Venue sightings for one venue ID: per venue name, the number of works and the smallest DBLP key.
  * Values are `count\tminKey\tname`.
  */
object VenueTally:
  def merge(values: Iterable[String]): Vector[(String, Long, String)] =
    values
      .map(_.split("\t", 3))
      .collect { case Array(c, k, n) => (n, c.toLong, k) }
      .groupBy(_._1)
      .toVector
      .map { (name, xs) => (name, xs.map(_._2).sum, xs.map(_._3).min) }
      .sortBy(_._1)

/** J01 combiner: pre-aggregates venue sightings (count per name, smallest key); passes works
  * through unchanged. Running it zero, one, or several times gives the same reducer result.
  */
class DblpExtractCombiner extends Reducer[Text, Text, Text, Text]:
  private val v = new Text()
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, Text, Text]#Context
  ): Unit =
    val all = values.asScala.iterator.map(_.toString).toVector
    if key.toString.startsWith("V\t") then
      VenueTally.merge(all).foreach { (name, count, minKey) =>
        v.set(s"$count\t$minKey\t$name")
        context.write(key, v)
      }
    else
      all.foreach { s =>
        v.set(s)
        context.write(key, v)
      }

/** J01 reducer: per DBLP key, keeps the first record in input order (and writes its raw-ref line,
  * `raw-refs/raw-ref-v2`, for J07) and rejects later copies as DUPLICATE_RECORD, each with the
  * excerpt and hash of its own raw XML record; per venue ID, writes one Venue named by its most
  * frequent name (ties: the lexicographically smallest).
  */
class DblpExtractReducer extends BaseReducer:
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, org.apache.hadoop.io.NullWritable, Text]#Context
  ): Unit =
    val k = key.toString
    val all = strings(values)
    if k.startsWith("W\t") then
      val parsed = all
        .map(_.split("\t", 5))
        .collect { case Array(input, offset, workId, raw, json) =>
          val rawText = RawText
            .decode(raw)
            .getOrElse(throw new IllegalStateException(s"J01 map value for $k: bad raw field"))
          (input, offset.toLong, json, workId, rawText, raw)
        }
        .sortBy(x => (x._1, x._2, x._3))
      parsed.headOption.foreach { (_, _, json, workId, _, raw) =>
        out.write(OutputNames.Works, json)
        // raw-ref-v2: the last field is J07's author class (the work has authors or not), so the
        // raw-ref row sorts with its record's rows in J07 (review Q4).
        val hasAuthors = ujson.read(json)("authors").arr.nonEmpty
        out.write(
          OutputNames.RawRefs,
          s"$workId\t${k.drop(2)}\t$raw\t${TeamKeys.authorClass(hasAuthors)}"
        )
        counters.inc(Counters.Accepted)
      }
      parsed.drop(1).foreach { (input, offset, _, _, rawText, _) =>
        counters.inc(Counters.Duplicate)
        val snapshot = context.getConfiguration.get(Settings.DblpSnapshot)
        Rejects.emit(
          out,
          counters,
          Rejects.withRaw(
            settings.stageId,
            SourceType.DBLP,
            Some(k.drop(2)),
            Some(input),
            Some(offset),
            RejectReason.DUPLICATE_RECORD,
            s"DBLP key '${k.drop(2)}' already read earlier in the input",
            rawText,
            settings.runId,
            snapshot
          )
        )
      }
    else if k.startsWith("V\t") then
      val venueId = k.drop(2)
      val tally = VenueTally.merge(all)
      if tally.nonEmpty then
        val name = tally.sortBy(t => (-t._2, t._1)).head._1
        val minKey = tally.map(_._3).min
        if tally.size > 1 then counters.detail("VENUE_NAME_VARIANTS", tally.size - 1L)
        val snapshot = context.getConfiguration.get(Settings.DblpSnapshot)
        val venue = Venue(
          SchemaVersions.Venue,
          venueId,
          name,
          Titles.normalizeVenue(name).getOrElse(name),
          Some(DblpVenues.venueType(venueId)),
          Vector.empty,
          Provenance(
            Vector(SourceRef(SourceType.DBLP, minKey, snapshot)),
            settings.runId,
            Some(settings.erPolicyVersion),
            None,
            None,
            SchemaVersions.Venue
          )
        )
        Wire.encode(venue) match
          case Right(json) =>
            out.write(OutputNames.Venues, json)
            counters.inc(Counters.Accepted)
          case Left(errors) =>
            counters.inc(Counters.SchemaFailure)
            Rejects.emit(
              out,
              counters,
              Rejects.withRaw(
                settings.stageId,
                SourceType.DBLP,
                Some(minKey),
                None,
                None,
                RejectReason.CONTRACT_VALIDATION_FAILED,
                s"venue $venueId: " + errors.map(_.message).mkString("; "),
                // The venue name is source text but not a whole record: excerpt only, no raw hash.
                RawText.fragment(name),
                settings.runId,
                snapshot
              )
            )

object DblpVenues:
  /** Venue type from the first segment of a `dblp-venue:` ID. */
  def venueType(venueId: String): String =
    venueId.stripPrefix("dblp-venue:").takeWhile(_ != '/') match
      case "journals" => "journal"
      case "conf"     => "conference"
      case other      => other

/** J01 driver. */
object DblpExtractJob:
  def configure(
      base: org.apache.hadoop.conf.Configuration,
      settings: PipelineSettings,
      dblpInput: String,
      dtdPath: String,
      snapshot: String,
      outputDir: Path
  ): org.apache.hadoop.mapreduce.Job =
    val job = JobSupport.newJob(
      base,
      settings,
      Stage.J01,
      classOf[DblpXmlInputFormat],
      classOf[DblpExtractMapper],
      classOf[DblpExtractReducer],
      outputDir
    )
    job.setCombinerClass(classOf[DblpExtractCombiner])
    job.getConfiguration.set(Settings.DblpDtdPath, dtdPath)
    job.getConfiguration.set(Settings.DblpSnapshot, snapshot)
    org.apache.hadoop.mapreduce.lib.input.FileInputFormat.addInputPath(job, new Path(dblpInput))
    job
