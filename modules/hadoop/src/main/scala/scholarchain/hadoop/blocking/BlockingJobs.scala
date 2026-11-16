package scholarchain.hadoop.blocking

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import upickle.default.{read, write, ReadWriter}

import scholarchain.entityresolution.blocking.{BlockSplitter, BlockingKey, BlockingKeys}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.exact.{
  CandidateReducer,
  OversizeOutput,
  PairDedupCombiner,
  PairEmitter,
  Records
}

/** One bounded block (hadoop-internal `block-v1`): at most `maxBlockSize` members. */
final case class BlockRecord(key: String, primaryKey: String, members: Vector[EntityRef])
    derives ReadWriter

/** Size of one primary blocking group (hadoop-internal `block-group-v1`). */
final case class BlockGroupRecord(
    primaryKey: String,
    members: Int,
    blocks: Int,
    oversizeBlocks: Int,
    splits: Int
) derives ReadWriter

/** An entity without a primary blocking key (hadoop-internal `unblocked-v1`). */
final case class UnblockedRecord(id: String, entityKind: String, reason: String) derives ReadWriter

/** J05 mapper: emits `(rendered primary key, entity with refinement segments)` for every work,
  * mention, and profile. Primary keys and refinement segments come from `BlockingKeys` only. A
  * mention's keys use every coauthor on the work.
  */
class BlockingKeyMapper extends BaseMapper[LongWritable, Text]:
  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val (spec, split) = taggedInput(context)
    counters.inc(Counters.Input)
    val policy = settings.policy
    // A primary key that BlockingKey.parse cannot read back would stop the reducer: it is
    // rejected here, with the entity's own source record.
    def block(ref: EntityRef, keys: scholarchain.entityresolution.blocking.BlockingKeySet): Unit =
      keys.primary match
        case Some(pk) =>
          val (readable, refused) = ReadableKeys.partition(Vector(pk.render))
          readable.foreach(emit(context, _, ref.withRefinements(keys).json))
          refused.foreach((rendered, problem) =>
            InternalRejects
              .entityKey(settings, counters, out, ref, rendered, problem, split, key.get)
          )
        case None =>
          counters.inc(Counters.MissingKey)
          out.write(
            OutputNames.Unblocked,
            write(UnblockedRecord(ref.id, ref.entityKind.toString, "no primary blocking key"))
          )
    Records.members(value.toString, spec, split, key.get, settings, counters, out).foreach {
      case Left((w, workRef, mentions)) =>
        block(workRef, workRef.keys(policy))
        val coauthors = EntityRefs.blockingCoauthors(w)
        mentions.foreach { m =>
          val input = m.researcherBlockingInput.get.copy(coauthorRawNames = coauthors)
          block(m, BlockingKeys.researcher(input, policy))
        }
      case Right(profile) => block(profile, profile.keys(policy))
    }

/** J05 reducer: plans each primary group with `BlockSplitter.plan` (bounded blocks, fallback keys,
  * oversize markers). A group larger than `maxSplitInputSize` is not buffered beyond that size: it
  * becomes a TOO_LARGE_TO_SPLIT marker. A key that `BlockingKey.parse` cannot read, or a group the
  * plan refuses, becomes a reject (`InternalRejects.group`), never a job failure.
  */
class BlockingKeyReducer extends BaseReducer:
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val k = key.toString
    val policy = settings.policy
    val it = values.iterator()
    val buffered = Vector.newBuilder[String]
    var count = 0
    while it.hasNext do
      val v = it.next().toString
      count += 1
      if !BlockSplitter.tooLargeToSplit(count, policy) then buffered += v
    BlockingKey.parse(k) match
      case Left(e) =>
        InternalRejects.group(
          settings,
          counters,
          out,
          k,
          buffered.result(),
          count,
          s"primary key cannot be read back (${e.message})"
        )
      case Right(pk) => plan(k, pk, buffered.result(), count)

  private def plan(k: String, pk: BlockingKey, buffered: Vector[String], count: Int): Unit =
    val policy = settings.policy
    if BlockSplitter.tooLargeToSplit(count, policy) then
      counters.inc(Counters.OversizeBlock)
      out.write(
        OutputNames.Oversize,
        OversizeOutput.json(BlockSplitter.tooLargeMarker(pk, count), k)
      )
      out.write(OutputNames.Groups, write(BlockGroupRecord(k, count, 0, 1, 0)))
    else
      val refs = buffered.map(EntityRef.parse)
      val members = refs.distinctBy(_.id)
      counters.inc(Counters.Duplicate, (refs.size - members.size).toLong)
      BlockSplitter.plan(pk, members, policy)(_.id, _.refinementMap) match
        case Left(e) =>
          InternalRejects.group(
            settings,
            counters,
            out,
            k,
            buffered,
            count,
            s"BlockSplitter.plan refused the group (${e.message})"
          )
        case Right(plan) =>
          plan.blocks.foreach { b =>
            if b.members.size >= 2 then
              out.write(
                OutputNames.Blocks,
                write(BlockRecord(b.key.render, k, b.members.map(_.copy(refinements = Map.empty))))
              )
              counters.inc(Counters.Accepted)
            else counters.detail("SINGLETON_BLOCKS")
          }
          plan.oversize.foreach { o =>
            counters.inc(Counters.OversizeBlock)
            out.write(OutputNames.Oversize, OversizeOutput.json(o, k))
          }
          val c = plan.counters
          counters.detail("BLOCK_SPLITS", c.splits.toLong)
          counters.detail("OVERSIZE_MEMBER_SLOTS", c.oversizeMemberSlots.toLong)
          out.write(
            OutputNames.Groups,
            write(BlockGroupRecord(k, c.inputMembers, c.blocksEmitted, c.oversizeBlocks, c.splits))
          )

/** J06 mapper: one bounded block -> candidate pairs with `MatchFeatures` features. */
class CandidateJoinMapper extends BaseMapper[LongWritable, Text]:
  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val (_, split) = taggedInput(context)
    counters.inc(Counters.Input)
    PairEmitter.fromLine[BlockRecord](
      value.toString,
      read[BlockRecord](_),
      InternalFormats.Block,
      _.key,
      _.primaryKey,
      _.members,
      split,
      key.get,
      settings,
      counters,
      out,
      emit(context, _, _)
    )

object BlockingKeyJob:
  def configure(
      base: Configuration,
      settings: PipelineSettings,
      inputs: Seq[InputSpec],
      outputDir: Path
  ): Job =
    val job = JobSupport.newJob(
      base,
      settings,
      Stage.J05,
      classOf[TaggedInputFormat],
      classOf[BlockingKeyMapper],
      classOf[BlockingKeyReducer],
      outputDir
    )
    TaggedInputs.set(job.getConfiguration, inputs)
    job

object CandidateJoinJob:
  def configure(
      base: Configuration,
      settings: PipelineSettings,
      inputs: Seq[InputSpec],
      outputDir: Path
  ): Job =
    val job = JobSupport.newJob(
      base,
      settings,
      Stage.J06,
      classOf[TaggedInputFormat],
      classOf[CandidateJoinMapper],
      classOf[CandidateReducer],
      outputDir
    )
    job.setCombinerClass(classOf[PairDedupCombiner])
    TaggedInputs.set(job.getConfiguration, inputs)
    job
