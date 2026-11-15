package scholarchain.hadoop.exact

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import upickle.default.{read, write, ReadWriter}

import scholarchain.core.model.*
import scholarchain.core.wire.{WireContract, Wire}
import scholarchain.entityresolution.blocking.{BlockSplitter, BlockingKey}
import scholarchain.hadoop.common.*

/** Input tags for jobs that read normalized works and source author profiles. */
object RecordTags:
  val Works = "works"
  val Profiles = "profiles"

/** One exact-identifier index entry group (hadoop-internal `exact-index-v1`): every entity that
  * carries the exact identifier `key`, sorted by member ID.
  */
final case class ExactIndexRecord(key: String, entries: Vector[EntityRef]) derives ReadWriter

/** Decoding of normalized records read back from earlier outputs (validated by `core`). */
object Records:
  /** Decodes and validates one line; on failure counts a schema failure and writes a reject (with
    * no excerpt and no raw hash: the line is derived data, not raw source text).
    */
  def decode[T](
      line: String,
      spec: InputSpec,
      split: TaggedSplit,
      offset: Long,
      settings: TaskSettings,
      counters: TaskCounters,
      out: Outputs
  )(using c: WireContract[T]): Option[T] =
    Wire.decode[T](line) match
      case Right(v)     => Some(v)
      case Left(errors) =>
        counters.inc(Counters.SchemaFailure)
        // Name the record's own source when the line still parses; else the input's dataset.
        val (dataset, snapshot, recordKey) =
          try
            val src = ujson.read(line)("provenance")("sources")(0)
            (
              SourceType.valueOf(src("dataset").str),
              src("snapshot").str,
              Some(src("sourceRecordId").str)
            )
          catch
            case scala.util.control.NonFatal(_) =>
              (spec.dataset.getOrElse(SourceType.DBLP), spec.snapshot, None)
        Rejects.emit(
          out,
          counters,
          Rejects.withRaw(
            settings.stageId,
            dataset,
            recordKey,
            Some(split.fileName),
            Some(offset),
            RejectReason.CONTRACT_VALIDATION_FAILED,
            s"${c.recordType}: " + errors.map(_.message).mkString("; "),
            // A derived line (it carries the run ID) is not raw source text: no excerpt, no hash.
            RawText.Absent,
            settings.runId,
            snapshot
          )
        )
        None

  /** Block members of one input line: a work and its mentions, or a profile. */
  def members(
      line: String,
      spec: InputSpec,
      split: TaggedSplit,
      offset: Long,
      settings: TaskSettings,
      counters: TaskCounters,
      out: Outputs
  ): Option[Either[(WorkRecord, EntityRef, Vector[EntityRef]), EntityRef]] =
    spec.tag match
      case RecordTags.Works =>
        decode[WorkRecord](line, spec, split, offset, settings, counters, out).map { w =>
          val (workRef, mentions) = EntityRefs.fromWork(w, settings.giantTeamThreshold)
          Left((w, workRef, mentions))
        }
      case RecordTags.Profiles =>
        decode[SourceAuthorProfile](line, spec, split, offset, settings, counters, out)
          .map(p => Right(EntityRefs.fromProfile(p)))
      case other => throw new IllegalStateException(s"unknown input tag $other")

/** J03 mapper: emits `(rendered exact-identifier key, entity)` for every exact identifier of every
  * work (DOI, arXiv, OpenAlex work), mention, and profile (ORCID, OpenAlex author). Keys come from
  * `BlockingKeys` only.
  */
class ExactIndexMapper extends BaseMapper[LongWritable, Text]:
  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val (spec, split) = taggedInput(context)
    counters.inc(Counters.Input)
    val policy = settings.policy
    // An exact key that BlockingKey.parse cannot read back would stop the reducer: it is rejected
    // here, with the entity's own source record, and the entity's other keys are still emitted.
    def index(ref: EntityRef): Int =
      val keys = ref.keys(policy)
      if keys.identifierErrors.nonEmpty then
        counters.detail("INVALID_IDENTIFIERS_SKIPPED", keys.identifierErrors.size.toLong)
      keys.exactIdKeys.count { k =>
        val rendered = k.render
        BlockingKey.parse(rendered) match
          case Right(_) =>
            emit(context, rendered, ref.json)
            true
          case Left(e) =>
            InternalRejects
              .entityKey(settings, counters, out, ref, rendered, e.message, split, key.get)
            false
      }
    Records.members(value.toString, spec, split, key.get, settings, counters, out).foreach {
      case Left((_, workRef, mentions)) =>
        if index(workRef) == 0 then counters.inc(Counters.MissingKey)
        val withIds = mentions.map(index).count(_ > 0)
        counters.detail("MENTIONS_WITH_EXACT_ID", withIds.toLong)
        counters.detail("MENTIONS_WITHOUT_EXACT_ID", (mentions.size - withIds).toLong)
      case Right(profile) =>
        if index(profile) == 0 then counters.inc(Counters.MissingKey)
    }

/** J03 reducer: one index record per exact-identifier key shared by at least two entities. A key
  * group larger than `maxSplitInputSize` is not buffered: it becomes an oversize marker. A key that
  * `BlockingKey.parse` cannot read becomes a reject (`InternalRejects.group`), never a job failure.
  */
class ExactIndexReducer extends BaseReducer:
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val k = key.toString
    val limit = settings.blocking.maxSplitInputSize
    val it = values.iterator()
    val buffered = Vector.newBuilder[String]
    var count = 0
    while it.hasNext do
      val v = it.next().toString
      count += 1
      if count <= limit then buffered += v
    BlockingKey.parse(k) match
      case Left(e) =>
        InternalRejects.group(
          settings,
          counters,
          out,
          k,
          buffered.result(),
          count,
          s"exact key cannot be read back (${e.message})"
        )
      case Right(bk) =>
        if BlockSplitter.tooLargeToSplit(count, settings.policy) then
          counters.inc(Counters.OversizeBlock)
          out.write(
            OutputNames.Oversize,
            OversizeOutput.json(BlockSplitter.tooLargeMarker(bk, count), k)
          )
        else
          val refs = buffered.result().map(EntityRef.parse)
          val distinct = refs.distinctBy(_.id).sortBy(_.id)
          counters.inc(Counters.Duplicate, (refs.size - distinct.size).toLong)
          // Records of one dataset sharing a work identifier are duplicates within that source.
          if distinct.forall(_.work.isDefined) then
            val perDataset = distinct.groupBy(_.source.dataset).values.map(_.size - 1).sum
            counters.inc(Counters.Duplicate, perDataset.toLong)
          if distinct.size >= 2 then
            out.write(OutputNames.ExactIndex, write(ExactIndexRecord(k, distinct)))
            counters.inc(Counters.Accepted)
          else counters.detail("SINGLETON_KEYS")

/** Oversize-block marker output (hadoop-internal `oversize-block-v1`). */
object OversizeOutput:
  def json(o: scholarchain.entityresolution.blocking.OversizeBlock, primaryKey: String): String =
    ujson.write(
      ujson.Obj(
        "format" -> InternalFormats.OversizeBlock,
        "key" -> o.key.render,
        "primaryKey" -> primaryKey,
        "memberCount" -> o.memberCount,
        "reason" -> o.reason.toString,
        "appliedFallbacks" -> ujson.Arr.from(o.appliedFallbacks.map(t => ujson.Str(t.toString)))
      )
    )

/** Candidate pairs from one key group, planned by `BlockSplitter` and scored by `MatchFeatures`. */
object PairEmitter:
  /** Emits `(idA\tidB, blockingKey\tcandidate json)` for every pair of a planned group, writes
    * oversize markers, and counts schema failures. Returns the planning error when
    * `BlockSplitter.plan` refuses the group (nothing is emitted then); the caller rejects it.
    */
  def emitPairs(
      primaryKey: String,
      key: BlockingKey,
      members: Vector[EntityRef],
      settings: TaskSettings,
      counters: TaskCounters,
      out: Outputs,
      emit: (String, String) => Unit
  ): Option[String] =
    BlockSplitter.plan(key, members, settings.policy)(_.id, _.refinementMap) match
      case Left(e)     => Some(s"cannot plan $primaryKey: ${e.message}")
      case Right(plan) =>
        plan.oversize.foreach { o =>
          counters.inc(Counters.OversizeBlock)
          out.write(OutputNames.Oversize, OversizeOutput.json(o, primaryKey))
        }
        val byId = members.map(m => m.id -> m).toMap
        BlockSplitter.candidatePairs(plan)(_.id).foreach { p =>
          Candidates.build(
            byId(p.idA),
            byId(p.idB),
            p.blockingKey,
            settings.runId,
            settings.erPolicyVersion
          ) match
            case Right(b) =>
              emit(s"${p.idA}\t${p.idB}", s"${p.blockingKey.render}\t${b.json}")
            case Left(errors) =>
              counters.inc(Counters.SchemaFailure)
              counters.detail("CANDIDATE_VALIDATION_FAILED")
              Rejects.emit(
                out,
                counters,
                Rejects.record(
                  settings.stageId,
                  byId(p.idA).source.dataset,
                  Some(s"${p.idA} ${p.idB}"),
                  None,
                  None,
                  RejectReason.CONTRACT_VALIDATION_FAILED,
                  "MatchCandidate: " + errors.map(_.message).mkString("; "),
                  None,
                  settings.runId,
                  byId(p.idA).source.snapshot
                )
              )
        }
        None

  /** Reads one intermediate line (J04 index group, J06 block) and emits its candidate pairs. An
    * unreadable line, a key that `BlockingKey.parse` cannot read back, or a group that
    * `BlockSplitter.plan` refuses becomes a reject (`InternalRejects.line`); no job stops on it.
    */
  def fromLine[R](
      line: String,
      parse: String => R,
      format: String,
      keyOf: R => String,
      primaryKeyOf: R => String,
      membersOf: R => Vector[EntityRef],
      split: TaggedSplit,
      offset: Long,
      settings: TaskSettings,
      counters: TaskCounters,
      out: Outputs,
      emit: (String, String) => Unit
  ): Unit =
    val parsed =
      try Right(parse(line))
      catch case scala.util.control.NonFatal(e) => Left(e.toString)
    def reject(first: Option[EntityRef], problem: String) =
      InternalRejects.line(settings, counters, out, split, offset, first, problem, line)
    parsed match
      case Left(err) => reject(None, s"unreadable $format record: $err")
      case Right(r)  =>
        val members = membersOf(r)
        BlockingKey.parse(keyOf(r)) match
          case Left(e) =>
            reject(
              members.headOption,
              s"key '${keyOf(r)}' cannot be read back (${e.message}); ${members.size} members " +
                "get no candidates from it"
            )
          case Right(bk) =>
            emitPairs(primaryKeyOf(r), bk, members, settings, counters, out, emit)
              .foreach(err => reject(members.headOption, err))

/** Keeps, per candidate pair, the value with the smallest blocking key (the `BlockSplitter` rule).
  * Shared by the J04 and J06 combiners and reducers; min is associative, so the combiner may run
  * any number of times.
  */
object PairDedup:
  def best(values: Vector[String]): Option[(String, String)] =
    values
      .map(_.split("\t", 2))
      .collect { case Array(k, json) => (k, json) }
      .minOption

class PairDedupCombiner extends Reducer[Text, Text, Text, Text]:
  private val v = new Text()
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, Text, Text]#Context
  ): Unit =
    val all =
      scala.jdk.CollectionConverters.IterableHasAsScala(values).asScala.map(_.toString).toVector
    PairDedup.best(all).foreach { (k, json) =>
      v.set(s"$k\t$json")
      context.write(key, v)
    }

/** J04 and J06 reducer: one MatchCandidate per pair. */
class CandidateReducer extends BaseReducer:
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val all = strings(values)
    PairDedup.best(all).foreach { (_, json) =>
      if all.size > 1 then counters.detail("PAIR_FOUND_IN_SEVERAL_BLOCKS", all.size - 1L)
      val features = ujson.read(json)("features").obj
      if features.get("id_any_conflict").exists(_.num == 1.0) then counters.inc(Counters.Conflict)
      out.write(OutputNames.Candidates, json)
      counters.inc(Counters.Accepted)
      counters.inc(Counters.EmittedPair)
    }

/** J04 mapper: one exact-index group -> candidate pairs (planned by `BlockSplitter`, so an exact
  * group larger than `maxBlockSize` becomes an oversize marker instead of a quadratic expansion).
  */
class ExactJoinMapper extends BaseMapper[LongWritable, Text]:
  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val (_, split) = taggedInput(context)
    counters.inc(Counters.Input)
    PairEmitter.fromLine[ExactIndexRecord](
      value.toString,
      read[ExactIndexRecord](_),
      InternalFormats.ExactIndex,
      _.key,
      _.key,
      _.entries,
      split,
      key.get,
      settings,
      counters,
      out,
      emit(context, _, _)
    )

object ExactIdentifierIndexJob:
  def configure(
      base: Configuration,
      settings: PipelineSettings,
      inputs: Seq[InputSpec],
      outputDir: Path
  ): Job =
    val job = JobSupport.newJob(
      base,
      settings,
      Stage.J03,
      classOf[TaggedInputFormat],
      classOf[ExactIndexMapper],
      classOf[ExactIndexReducer],
      outputDir
    )
    TaggedInputs.set(job.getConfiguration, inputs)
    job

object ExactIdentifierJoinJob:
  def configure(
      base: Configuration,
      settings: PipelineSettings,
      inputs: Seq[InputSpec],
      outputDir: Path
  ): Job =
    val job = JobSupport.newJob(
      base,
      settings,
      Stage.J04,
      classOf[TaggedInputFormat],
      classOf[ExactJoinMapper],
      classOf[CandidateReducer],
      outputDir
    )
    job.setCombinerClass(classOf[PairDedupCombiner])
    TaggedInputs.set(job.getConfiguration, inputs)
    job
