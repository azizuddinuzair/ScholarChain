package scholarchain.hadoop.sources

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}

import scholarchain.core.model.*
import scholarchain.hadoop.common.*

/** Input tags of J02 (one normalizer each). */
object SourceTags:
  val OpenAlexWorks = "openalex-works"
  val OpenAlexAuthors = "openalex-authors"
  val CrossrefWorks = "crossref-works"
  val Orcid = "orcid"

/** J02 mapper: one source record (a JSON line, or one ORCID XML file) -> normalized records keyed
  * by identity: `W\t<dataset>\t<source id>` (works), `P\t<profile id>`, `T\t<topic id>`,
  * `I\t<institution id>`, `X\t<work text id>`. Values are
  * `<input file>\t<offset>\t<RawText.encode of the raw source record>\t<json>`.
  */
class SourceNormalizeMapper extends BaseMapper[LongWritable, Text]:
  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val (spec, split) = taggedInput(context)
    val dataset = spec.dataset.getOrElse(
      throw new IllegalStateException(s"input ${spec.tag} has no dataset")
    )
    val ctx = NormContext(
      settings.stageId,
      settings.runId,
      dataset,
      spec.snapshot,
      settings.erPolicyVersion
    )
    val offset = key.get
    val raw = if spec.mode == InputMode.WHOLE_FILE then None else Some(value.toString)
    if raw.exists(_.trim.isEmpty) then counters.detail("BLANK_LINES_SKIPPED")
    else
      counters.inc(Counters.Input)
      counters.detail(s"INPUT_${spec.tag}")
      val fileKey = split.fileName.stripSuffix(".xml")
      val normalize: () => Either[SourceReject, Normalized] = spec.tag match
        case SourceTags.OpenAlexWorks   => () => OpenAlexWorks.normalize(raw.get, ctx)
        case SourceTags.OpenAlexAuthors => () => OpenAlexAuthors.normalize(raw.get, ctx)
        case SourceTags.CrossrefWorks   => () => CrossrefWorks.normalize(raw.get, ctx)
        case SourceTags.Orcid => () => OrcidRecords.normalize(value.copyBytes(), fileKey, ctx)
        case other            => throw new IllegalStateException(s"unknown J02 input $other")
      // One bad source record never stops the job: an exception from a normalizer (an input the
      // normalizer did not anticipate) becomes a CONTRACT_VALIDATION_FAILED reject. Deep nesting is
      // rejected by the parsers (NestingLimits, review Q1); a stack overflow that still escapes a
      // normalizer is a reject too, not a task failure.
      val result =
        try normalize()
        catch
          case _: StackOverflowError =>
            counters.detail("NORMALIZER_EXCEPTIONS")
            Left(
              SourceReject(
                RejectReason.CONTRACT_VALIDATION_FAILED,
                s"normalizer failed on this record: ${NestingLimits.TooDeep} (StackOverflowError)",
                None,
                schemaFailure = true
              )
            )
          case scala.util.control.NonFatal(e) =>
            counters.detail("NORMALIZER_EXCEPTIONS")
            Left(
              SourceReject(
                RejectReason.CONTRACT_VALIDATION_FAILED,
                s"normalizer failed on this record: $e",
                None,
                schemaFailure = true
              )
            )
      result match
        case Right(n) =>
          // The raw source record's excerpt and hash travel with every record read from it, so a
          // duplicate-record reject in the reducer hashes the raw source text, never derived JSON.
          val rawText = RawText.of(
            raw.getOrElse(new String(value.copyBytes(), java.nio.charset.StandardCharsets.UTF_8))
          )
          val prefix = s"${split.fileName}\t$offset\t${rawText.encode}\t"
          n.notes.foreach(counters.detail(_))
          n.works.foreach((w, j) =>
            emit(context, s"W\t${w.source}\t${w.sourceRecordId}", prefix + j)
          )
          n.profiles.foreach((p, j) => emit(context, s"P\t${p.profileId}", prefix + j))
          n.topics.foreach((t, j) => emit(context, s"T\t${t.topicId}", prefix + j))
          n.institutions.foreach((i, j) => emit(context, s"I\t${i.institutionId}", prefix + j))
          n.workTexts.foreach((t, j) => emit(context, s"X\t${t.workTextId}", prefix + j))
        case Left(r) =>
          if r.schemaFailure then counters.inc(Counters.SchemaFailure)
          if r.missingKey then counters.inc(Counters.MissingKey)
          val text =
            raw.getOrElse(new String(value.copyBytes(), java.nio.charset.StandardCharsets.UTF_8))
          Rejects.emit(
            out,
            counters,
            Rejects.record(
              settings.stageId,
              dataset,
              r.sourceRecordKey.orElse(if spec.mode == InputMode.WHOLE_FILE then Some(fileKey)
              else None),
              Some(split.fileName),
              Some(offset),
              r.reason,
              r.detail,
              Some(text),
              settings.runId,
              spec.snapshot
            )
          )

/** J02 reducer. Works, profiles, and work texts: the first copy in input order is kept and later
  * copies are rejected as DUPLICATE_RECORD. Topics and institutions (read from many records): one
  * record per ID, the smallest by content; differing content for one ID counts as a conflict.
  */
class SourceNormalizeReducer extends BaseReducer:
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val k = key.toString
    val parsed = strings(values)
      .map(_.split("\t", 4))
      .collect { case Array(input, offset, raw, json) =>
        val rawText = RawText
          .decode(raw)
          .getOrElse(throw new IllegalStateException(s"J02 map value for $k: bad raw field"))
        (input, offset.toLong, json, rawText)
      }
      .sortBy(x => (x._1, x._2, x._3))
    k.take(2) match
      case "W\t" => keepFirst(k, parsed, OutputNames.Works)
      case "P\t" => keepFirst(k, parsed, OutputNames.Profiles)
      case "X\t" => keepFirst(k, parsed, OutputNames.WorkTexts)
      case "T\t" => keepOne(parsed.map(_._3), OutputNames.Topics)
      case "I\t" => keepOne(parsed.map(_._3), OutputNames.Institutions)
      case _     => throw new IllegalStateException(s"unexpected J02 key $k")

  private def keepFirst(
      k: String,
      parsed: Vector[(String, Long, String, RawText)],
      output: String
  ): Unit =
    parsed.headOption.foreach { (_, _, json, _) =>
      out.write(output, json)
      counters.inc(Counters.Accepted)
    }
    parsed.drop(1).foreach { (input, offset, json, rawText) =>
      counters.inc(Counters.Duplicate)
      val src = ujson.read(json)("provenance")("sources")(0)
      Rejects.emit(
        out,
        counters,
        Rejects.withRaw(
          settings.stageId,
          SourceType.valueOf(src("dataset").str),
          Some(src("sourceRecordId").str),
          Some(input),
          Some(offset),
          RejectReason.DUPLICATE_RECORD,
          s"record ${k.replace('\t', ' ')} already read earlier in the input",
          rawText,
          settings.runId,
          src("snapshot").str
        )
      )
    }

  private def keepOne(jsons: Vector[String], output: String): Unit =
    val byContent = jsons.map { j =>
      val o = ujson.read(j).obj
      o.remove("provenance")
      (ujson.write(o), j)
    }
    val distinct = byContent.map(_._1).distinct.size
    if distinct > 1 then counters.inc(Counters.Conflict)
    if jsons.size > 1 then counters.detail("ENTITY_REPEATS_MERGED", jsons.size - 1L)
    byContent.minOption.foreach { (_, j) =>
      out.write(output, j)
      counters.inc(Counters.Accepted)
    }

/** J02 driver. */
object SourceNormalizeJob:
  def configure(
      base: Configuration,
      settings: PipelineSettings,
      inputs: Seq[InputSpec],
      outputDir: Path
  ): Job =
    val job = JobSupport.newJob(
      base,
      settings,
      Stage.J02,
      classOf[TaggedInputFormat],
      classOf[SourceNormalizeMapper],
      classOf[SourceNormalizeReducer],
      outputDir
    )
    TaggedInputs.set(job.getConfiguration, inputs)
    job
