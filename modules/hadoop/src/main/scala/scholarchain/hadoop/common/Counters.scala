package scholarchain.hadoop.common

import org.apache.hadoop.mapreduce.TaskInputOutputContext

/** Hadoop counter names. Every job registers the ten required counters of group [[Group]] at task
  * setup (with value 0), so they appear in every job's counter block even when nothing happened.
  * Job-specific detail counters use group [[DetailGroup]].
  */
object Counters:
  val Group = "scholarchain"
  val DetailGroup = "scholarchain.detail"

  /** Records read by the job's mappers (one per input record, line, file, or index group). */
  val Input = "INPUT_RECORDS"

  /** Records written to the job's primary outputs. */
  val Accepted = "ACCEPTED_RECORDS"

  /** Records written to the job's versioned reject output. */
  val Rejected = "REJECTED_RECORDS"

  /** Duplicate source records, duplicate block members, or duplicate candidate pairs. */
  val Duplicate = "DUPLICATE_RECORDS"

  /** Exact-identifier conflicts, or entity records read with conflicting content. */
  val Conflict = "CONFLICT_RECORDS"

  /** Blocks not emitted because they stayed larger than the bounded block size. */
  val OversizeBlock = "OVERSIZE_BLOCKS"

  /** Works with more authors than `pipeline.giantTeamThreshold`. */
  val OversizeTeam = "OVERSIZE_AUTHOR_TEAMS"

  /** Pair records emitted (coauthor pairs in J08, candidate pairs in J04 and J06). */
  val EmittedPair = "EMITTED_PAIRS"

  /** Records for which no key could be computed (blocking key, exact identifier, or work ID). */
  val MissingKey = "MISSING_KEY_RECORDS"

  /** Records that failed `core` contract validation (encoding or decoding). */
  val SchemaFailure = "SCHEMA_FAILURE_RECORDS"

  val Required: Vector[String] = Vector(
    Input,
    Accepted,
    Rejected,
    Duplicate,
    Conflict,
    OversizeBlock,
    OversizeTeam,
    EmittedPair,
    MissingKey,
    SchemaFailure
  )

/** Counter access for one task. Created in `setup`; it holds no state of its own. */
final class TaskCounters(context: TaskInputOutputContext[?, ?, ?, ?]):
  Counters.Required.foreach(n => context.getCounter(Counters.Group, n).increment(0L))

  def inc(name: String, by: Long = 1L): Unit =
    context.getCounter(Counters.Group, name).increment(by)

  def detail(name: String, by: Long = 1L): Unit =
    context.getCounter(Counters.DetailGroup, name).increment(by)
