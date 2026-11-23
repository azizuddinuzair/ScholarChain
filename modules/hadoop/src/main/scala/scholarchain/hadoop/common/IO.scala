package scholarchain.hadoop.common

import org.apache.hadoop.io.{NullWritable, Text}
import org.apache.hadoop.mapreduce.{Partitioner, TaskInputOutputContext}
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs

import scholarchain.core.ids.TextHash
import scholarchain.core.model.{RejectReason, RejectRecord, SourceType}
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Explicit partition strategy of every job: the reducer is `fnv1a32(UTF-8 key bytes) mod
  * numReduceTasks` (unsigned). FNV-1a is fixed and platform-independent, so a key always goes to
  * the same reducer for the same reducer count, on every JVM and host.
  */
class StableKeyPartitioner extends Partitioner[Text, Text]:
  override def getPartition(key: Text, value: Text, numPartitions: Int): Int =
    StableKeyPartitioner.partition(key.getBytes, key.getLength, numPartitions)

object StableKeyPartitioner:
  def fnv1a32(bytes: Array[Byte], length: Int): Int =
    var h = 0x811c9dc5
    var i = 0
    while i < length do
      h = (h ^ (bytes(i) & 0xff)) * 0x01000193
      i += 1
    h

  def partition(bytes: Array[Byte], length: Int, numPartitions: Int): Int =
    if numPartitions <= 1 then 0
    else Integer.remainderUnsigned(fnv1a32(bytes, length), numPartitions)

  def partition(key: String, numPartitions: Int): Int =
    val b = key.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    partition(b, b.length, numPartitions)

/** Named outputs of one task. Each output is a directory under the job output directory, written as
  * compressed JSON Lines (one record per line, no key) through `LazyOutputFormat`, so an output
  * with no records creates no files. Directory names carry the record schema version (for example
  * `works/work-v2`).
  */
final class Outputs(context: TaskInputOutputContext[?, ?, ?, ?]):
  private val mos =
    new MultipleOutputs[Any, Any](context.asInstanceOf[TaskInputOutputContext[?, ?, Any, Any]])
  private val text = new Text()

  def write(output: String, line: String): Unit =
    text.set(line)
    mos.write(NullWritable.get, text, s"$output/part")

  def close(): Unit = mos.close()

/** Output directory names (relative to a job output directory). */
object OutputNames:
  val Rejects: String = s"rejects/${SchemaVersions.Reject}"
  val Works: String = s"works/${SchemaVersions.Work}"
  val Venues: String = s"venues/${SchemaVersions.Venue}"
  val Profiles: String = s"profiles/${SchemaVersions.SourceAuthorProfile}"
  val Topics: String = s"topics/${SchemaVersions.Topic}"
  val Institutions: String = s"institutions/${SchemaVersions.Institution}"
  val WorkTexts: String = s"work-texts/${SchemaVersions.WorkText}"
  val AuthorPapers: String = s"author-papers/${SchemaVersions.AuthorPaper}"
  val Teams: String = s"teams/${SchemaVersions.MentionTeam}"
  val Pairs: String = s"pairs/${SchemaVersions.MentionPairCandidate}"
  val Candidates: String = s"candidates/${SchemaVersions.MatchCandidate}"
  val ExactIndex: String = s"index/${InternalFormats.ExactIndex}"
  val Blocks: String = s"blocks/${InternalFormats.Block}"
  val Oversize: String = s"oversize-blocks/${InternalFormats.OversizeBlock}"
  val Groups: String = s"block-groups/${InternalFormats.BlockGroup}"
  val Unblocked: String = s"unblocked/${InternalFormats.Unblocked}"
  val OversizeTeams: String = s"oversize-teams/${InternalFormats.OversizeTeam}"

  /** No longer written since D69 (every team is expanded, large ones in chunks); the name stays so
    * that readers of runs made before D69 still compile, and an absent output reads as empty.
    */
  val UnexpandedTeams: String = s"unexpanded-teams/${InternalFormats.UnexpandedTeam}"
  val RawRefs: String = s"raw-refs/${InternalFormats.RawRef}"

/** Versions of the hadoop-internal intermediate formats (read only by later jobs of this module and
  * by the run summary; never by Spark).
  */
object InternalFormats:
  val ExactIndex = "exact-index-v1"
  val Block = "block-v1"
  val OversizeBlock = "oversize-block-v1"
  val BlockGroup = "block-group-v1"
  val Unblocked = "unblocked-v1"
  val OversizeTeam = "oversize-team-v1"
  val UnexpandedTeam = "unexpanded-team-v1"

  /** J01 -> J07: one line per kept DBLP work, `<work id>\t<source record id>\t<RawText.encode>\t<A
    * or N>` (the raw XML record's excerpt and hash, and J07's author class: `A` when the work has
    * authors), so J07 rejects carry the raw source record's hash. v2 added the author class (Phase
    * 4 review Q4); v1 lines are not read.
    */
  val RawRef = "raw-ref-v2"

/** What a reject carries of the raw source record it rejects: the bounded excerpt and the
  * `TextHash` of the complete raw record text (`core` RejectRecord `excerpt` and `rawHash`). Both
  * come only from raw source text, never from derived JSON, so they never contain the run ID and
  * the same input gives the same value on every attempt.
  */
final case class RawText(excerpt: Option[String], hash: Option[String]):
  /** One tab- and newline-free field for shuffle values and internal files:
    * `<hash or empty>,<Base64 of the UTF-8 excerpt, or empty>`.
    */
  def encode: String =
    hash.getOrElse("") + "," + excerpt.fold("")(e =>
      java.util.Base64.getEncoder
        .encodeToString(e.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    )

object RawText:
  /** Nothing of the raw record (hadoop-internal data, whose lines are derived and carry the run
    * ID).
    */
  val Absent: RawText = RawText(None, None)

  /** The excerpt (bounded as `RejectRecord.MaxExcerptLength`) and hash of raw source record text.
    */
  def of(raw: String): RawText =
    RawText(
      Some(Rejects.fitChars(raw, RejectRecord.MaxExcerptLength)).filter(_.nonEmpty),
      Some(TextHash.of(raw))
    )

  /** A fragment of source text (not a complete record): an excerpt, no hash. */
  def fragment(text: String): RawText =
    RawText(Some(Rejects.fitChars(text, RejectRecord.MaxExcerptLength)).filter(_.nonEmpty), None)

  /** Reads [[RawText.encode]]; `None` when the field is not in that form. */
  def decode(s: String): Option[RawText] =
    val comma = s.indexOf(',')
    if comma < 0 then None
    else
      val h = s.substring(0, comma)
      val e = s.substring(comma + 1)
      val hash =
        if h.isEmpty then Some(None)
        else if scholarchain.core.ids.IdFormats.TextHashForm.matches(h) then Some(Some(h))
        else None
      val excerpt =
        if e.isEmpty then Some(None)
        else
          try
            Some(
              Some(
                new String(
                  java.util.Base64.getDecoder.decode(e),
                  java.nio.charset.StandardCharsets.UTF_8
                )
              )
            )
          catch case _: IllegalArgumentException => None
      for h <- hash; x <- excerpt yield RawText(x, h)

/** Builds validated reject-v1 records. */
object Rejects:
  /** First `n` code points of `s` (never splits a surrogate pair). */
  def takeCodePoints(s: String, n: Int): String =
    if s.codePointCount(0, s.length) <= n then s
    else s.substring(0, s.offsetByCodePoints(0, n))

  private val Grapheme = "\\X".r

  /** The longest prefix of `s` that is at most `max` UTF-16 chars long (the unit `core` counts in
    * `RejectRecord.MaxDetailLength` and `MaxExcerptLength`) and ends on an extended grapheme
    * cluster boundary (JDK `\X`), so a surrogate pair, a base letter and its combining marks, or an
    * emoji sequence (ZWJ sequence, emoji with skin-tone modifier, flag) is never cut. When the
    * first cluster alone is longer than `max`, the cut falls on a code point boundary instead
    * (never inside a surrogate pair).
    *
    * `java.text.BreakIterator.getCharacterInstance` is not used: on JDK 17 it splits ZWJ sequences,
    * skin-tone pairs and flags (Phase 4 repair 04 step 6a probe), while `\X` keeps them.
    */
  def fitChars(s: String, max: Int): String =
    if s.length <= max then s
    else
      // A boundary at `max` depends only on the code points before it and the whole code point
      // starting at `max`. The head must hold that whole code point: if it ended on a lone high
      // surrogate, `\X` would see a false boundary before it and cut inside the cluster.
      val head = s.substring(0, s.offsetByCodePoints(max, 1))
      var cut = 0
      val it = Grapheme.findAllMatchIn(head)
      var done = false
      while !done && it.hasNext do
        val m = it.next()
        if m.end <= max then cut = m.end else done = true
      if cut > 0 then s.substring(0, cut)
      else
        val c = if Character.isLowSurrogate(s.charAt(max)) then max - 1 else max
        s.substring(0, math.max(0, c))

  private def bounded(s: String, max: Int): String =
    val clean = s.replaceAll("\\s+", " ").trim
    if clean.length <= max then clean
    else fitChars(clean, max - 3) + "..."

  /** A reject of a raw source record. `raw` is the raw source record text (a DBLP XML record as
    * decoded, a source JSON line, an ORCID file): its excerpt and `TextHash` go into the reject
    * (`RawText.of`). Never pass derived JSON here (it carries the run ID); use [[withRaw]] with
    * `RawText.Absent` or the source record's carried `RawText` instead.
    */
  def record(
      stageId: String,
      sourceType: SourceType,
      sourceRecordKey: Option[String],
      inputName: Option[String],
      byteOffset: Option[Long],
      reason: RejectReason,
      detail: String,
      raw: Option[String],
      runId: String,
      snapshot: String
  ): RejectRecord =
    withRaw(
      stageId,
      sourceType,
      sourceRecordKey,
      inputName,
      byteOffset,
      reason,
      detail,
      raw.fold(RawText.Absent)(RawText.of),
      runId,
      snapshot
    )

  /** A reject whose excerpt and raw hash are given as a [[RawText]]: the raw source record's (for
    * example carried through a shuffle from the job that read it), a fragment of source text
    * without a hash, or `RawText.Absent` for hadoop-internal data, which has no raw source text.
    */
  def withRaw(
      stageId: String,
      sourceType: SourceType,
      sourceRecordKey: Option[String],
      inputName: Option[String],
      byteOffset: Option[Long],
      reason: RejectReason,
      detail: String,
      raw: RawText,
      runId: String,
      snapshot: String
  ): RejectRecord =
    val key = sourceRecordKey.map(_.trim).filter(_.nonEmpty)
    val d = bounded(if detail.trim.isEmpty then reason.toString else detail, 512)
    RejectRecord(
      SchemaVersions.Reject,
      stageId,
      sourceType,
      key,
      inputName.map(_.trim).filter(_.nonEmpty),
      byteOffset,
      reason,
      d,
      raw.excerpt.map(r => fitChars(r, RejectRecord.MaxExcerptLength)).filter(_.nonEmpty),
      raw.hash,
      runId,
      snapshot
    )

  /** Encodes a reject. Input data never makes a reject invalid: the detail and excerpt are bounded
    * by [[record]]. If a reject still fails validation (for example a blank snapshot label), it is
    * encoded once more without its excerpt and with the validation errors as its detail; only when
    * that also fails (a programming error, such as a malformed run ID) does the task fail.
    */
  def json(r: RejectRecord): String = encode(r)._1

  /** The reject's JSON, and whether the fallback encoding (see [[json]]) was needed. */
  def encode(r: RejectRecord): (String, Boolean) =
    Wire.encode(r) match
      case Right(s)     => (s, false)
      case Left(errors) =>
        val why = "reject record failed validation: " + errors.map(_.message).mkString("; ")
        val fallback = r.copy(
          sourceRecordKey = r.sourceRecordKey.map(_.trim).filter(_.nonEmpty),
          detail = bounded(why, RejectRecord.MaxDetailLength),
          excerpt = None,
          snapshot = if r.snapshot == null || r.snapshot.trim.isEmpty then "unknown" else r.snapshot
        )
        Wire.encode(fallback) match
          case Right(s) => (s, true)
          case Left(_)  => throw new IllegalStateException(why)

  /** Writes a reject and counts it (REJECTED_RECORDS plus a per-reason detail counter, and
    * `REJECTS_FALLBACK_ENCODED` when the fallback encoding was needed).
    */
  def emit(out: Outputs, counters: TaskCounters, r: RejectRecord): Unit =
    val (s, fellBack) = encode(r)
    out.write(OutputNames.Rejects, s)
    counters.inc(Counters.Rejected)
    counters.detail(s"REJECT_${r.reasonCode}")
    if fellBack then counters.detail("REJECTS_FALLBACK_ENCODED")

/** Rejects for hadoop-internal data (J03 to J06) that a job cannot read: a blocking key that
  * `BlockingKey.parse` cannot read back, a group `BlockSplitter.plan` refuses, or an unreadable
  * intermediate line. No job stops on such data: each case becomes a `CONTRACT_VALIDATION_FAILED`
  * reject with a detail counter. The reject names the source record of the entity concerned when it
  * can be read; otherwise it names dataset DBLP and snapshot `run` (the intermediate data of this
  * run). Intermediate lines are derived data that carry the run ID and are not raw source text, so
  * these rejects carry no excerpt and no raw hash (`RawText.Absent`); the input name and offset
  * locate the line in this run's intermediate output.
  */
object InternalRejects:
  private def entity(json: String): Option[EntityRef] =
    try Some(EntityRef.parse(json))
    catch case scala.util.control.NonFatal(_) => None

  /** One entity whose blocking key cannot be read back (J03, J05 mappers): the entity gets no
    * candidates from that key. Counted in `UNPARSEABLE_BLOCKING_KEYS`.
    */
  def entityKey(
      settings: TaskSettings,
      counters: TaskCounters,
      out: Outputs,
      ref: EntityRef,
      key: String,
      problem: String,
      split: TaggedSplit,
      offset: Long
  ): Unit =
    counters.detail("UNPARSEABLE_BLOCKING_KEYS")
    Rejects.emit(
      out,
      counters,
      Rejects.withRaw(
        settings.stageId,
        ref.source.dataset,
        Some(ref.source.sourceRecordId),
        Some(split.fileName),
        Some(offset),
        RejectReason.CONTRACT_VALIDATION_FAILED,
        s"${ref.id}: blocking key '$key' cannot be read back ($problem); the entity gets no " +
          "candidates from this key",
        RawText.Absent,
        settings.runId,
        ref.source.snapshot
      )
    )

  /** One key group (J03, J05 reducers) whose key cannot be parsed or whose plan fails: its members
    * get no candidates from the key. Counted in `UNREADABLE_KEY_GROUPS` and
    * `UNREADABLE_KEY_GROUP_MEMBERS` (all members, including any not buffered).
    */
  def group(
      settings: TaskSettings,
      counters: TaskCounters,
      out: Outputs,
      key: String,
      buffered: Vector[String],
      memberCount: Int,
      problem: String
  ): Unit =
    val refs = buffered.flatMap(entity)
    counters.detail("UNREADABLE_KEY_GROUPS")
    counters.detail("UNREADABLE_KEY_GROUP_MEMBERS", memberCount.toLong)
    Rejects.emit(
      out,
      counters,
      Rejects.withRaw(
        settings.stageId,
        refs.headOption.map(_.source.dataset).getOrElse(SourceType.DBLP),
        Some(key),
        None,
        None,
        RejectReason.CONTRACT_VALIDATION_FAILED,
        s"key group '$key': $problem; $memberCount members get no candidates from this key: " +
          refs.map(_.id).distinct.sorted.take(20).mkString(", "),
        RawText.Absent,
        settings.runId,
        refs.headOption.map(_.source.snapshot).getOrElse("run")
      )
    )

  /** One intermediate line (J04, J06 mappers) that cannot be read or planned. Counted in
    * `SCHEMA_FAILURE_RECORDS` and `UNREADABLE_INTERNAL_RECORDS`.
    */
  def line(
      settings: TaskSettings,
      counters: TaskCounters,
      out: Outputs,
      split: TaggedSplit,
      offset: Long,
      first: Option[EntityRef],
      problem: String,
      line: String
  ): Unit =
    counters.inc(Counters.SchemaFailure)
    counters.detail("UNREADABLE_INTERNAL_RECORDS")
    Rejects.emit(
      out,
      counters,
      Rejects.withRaw(
        settings.stageId,
        first.map(_.source.dataset).getOrElse(SourceType.DBLP),
        None,
        Some(split.fileName),
        Some(offset),
        RejectReason.CONTRACT_VALIDATION_FAILED,
        problem,
        RawText.Absent,
        settings.runId,
        first.map(_.source.snapshot).getOrElse("run")
      )
    )
