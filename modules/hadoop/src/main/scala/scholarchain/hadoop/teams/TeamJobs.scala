package scholarchain.hadoop.teams

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import upickle.default.{write, ReadWriter}

import scholarchain.core.ids.CanonicalPair
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.exact.{Records, RecordTags}

/** Coauthor pair expansion. Pure and deterministic. */
object PairExpansion:
  /** Number of unordered pairs of `n` authors: `n * (n - 1) / 2` (0 for n < 2). */
  def pairCount(n: Long): Long = if n < 2 then 0L else n * (n - 1) / 2

  /** Row-major index of the position pair `(i, j)`, `0 <= i < j < n`, among the `n * (n - 1) / 2`
    * pairs of a team of `n`: row `i` holds the `n - 1 - i` pairs `(i, i + 1) .. (i, n - 1)`, so the
    * pairs of [[pairs]] arrive with indexes 0, 1, 2, ... in order.
    */
  def pairIndex(n: Long, i: Long, j: Long): Long =
    require(0 <= i && i < j && j < n, s"pair ($i, $j) of a team of $n")
    i * (2 * n - i - 1) / 2 + (j - i - 1)

  /** Whether a team of `n` authors is expanded in chunks (D69): its pair count exceeds the per-work
    * bound `maxPairsPerBlock` (`pipeline.maxPairExpansionPerWork`). Such a team is still expanded
    * in full; its pairs are split into [[blockCount]] blocks of consecutive row-major pair indexes,
    * each sent to its own reduce group, so no single reduce call receives more than
    * `maxPairsPerBlock` pairs.
    */
  def chunked(n: Long, maxPairsPerBlock: Long): Boolean = pairCount(n) > maxPairsPerBlock

  /** The block of the pair with row-major index `index`: `index / maxPairsPerBlock`. */
  def blockOf(index: Long, maxPairsPerBlock: Long): Long =
    require(maxPairsPerBlock >= 1, s"maxPairsPerBlock $maxPairsPerBlock < 1")
    index / maxPairsPerBlock

  /** Number of blocks of a team of `n`: `ceil(pairCount(n) / maxPairsPerBlock)`. */
  def blockCount(n: Long, maxPairsPerBlock: Long): Long =
    require(maxPairsPerBlock >= 1, s"maxPairsPerBlock $maxPairsPerBlock < 1")
    val total = pairCount(n)
    total / maxPairsPerBlock + (if total % maxPairsPerBlock == 0 then 0 else 1)

  /** Number of pairs in block `block` of a team of `n` (`maxPairsPerBlock` for every block but the
    * last; 0 for a block that does not exist).
    */
  def blockSize(n: Long, maxPairsPerBlock: Long, block: Long): Long =
    val start = block * maxPairsPerBlock
    val total = pairCount(n)
    if block < 0 || start >= total then 0L else math.min(maxPairsPerBlock, total - start)

  /** Every unordered pair of author positions `(i, j)`, `i < j`, of a team, as
    * MentionPairCandidates in canonical mention order (`mentionA < mentionB`), each carrying the
    * work ID, year, team size, both author positions, and the team's provenance (with the pair
    * schema version). Lazy, so a large team is never materialized at once. A team of n positions
    * yields exactly `n * (n - 1) / 2` pairs.
    */
  def pairs(team: MentionTeam): Iterator[MentionPairCandidate] =
    val n = team.mentionIds.size
    val provenance = team.provenance.copy(schemaVersion = SchemaVersions.MentionPairCandidate)
    for
      i <- Iterator.range(0, n)
      j <- Iterator.range(i + 1, n)
    yield
      val (mi, mj) = (team.mentionIds(i), team.mentionIds(j))
      val ((a, pa), (b, pb)) =
        CanonicalPair.of(mi, mj) match
          case Right((x, _)) if x == mi => ((mi, i), (mj, j))
          case Right(_)                 => ((mj, j), (mi, i))
          case Left(e) => throw new IllegalArgumentException(s"team ${team.workId}: ${e.message}")
      MentionPairCandidate(
        SchemaVersions.MentionPairCandidate,
        team.workId,
        team.year,
        n,
        a,
        pa,
        b,
        pb,
        provenance
      )

  /** The team of one work, built from its author-paper records (any order). Positions must be
    * exactly 0..n-1, each with team size n.
    */
  def team(papers: Vector[AuthorPaperRecord]): Either[String, MentionTeam] =
    val sorted = papers.sortBy(_.authorPosition)
    val n = sorted.size
    if n == 0 then Left("no author mentions")
    else if sorted.map(_.authorPosition) != (0 until n).toVector then
      Left(s"author positions ${sorted.map(_.authorPosition).mkString(",")} are not 0..${n - 1}")
    else if sorted.exists(_.teamSize != n) then
      Left(s"team sizes ${sorted.map(_.teamSize).distinct.mkString(",")} differ from $n mentions")
    else
      val first = sorted.head
      Right(
        MentionTeam(
          SchemaVersions.MentionTeam,
          first.workId,
          first.year,
          sorted.map(_.mentionId),
          n,
          first.provenance.copy(schemaVersion = SchemaVersions.MentionTeam)
        )
      )

  /** Author-paper records of one work record (one per author position). */
  def authorPapers(w: WorkRecord): Vector[AuthorPaperRecord] =
    val provenance = w.provenance.copy(schemaVersion = SchemaVersions.AuthorPaper)
    w.authors.map { m =>
      AuthorPaperRecord(
        SchemaVersions.AuthorPaper,
        m.mentionId,
        w.workId,
        m.position,
        m.rawName,
        m.normalizedName,
        w.year,
        w.teamSize,
        m.orcid,
        m.sourceAuthorId,
        m.affiliationRaw,
        provenance
      )
    }

/** A work whose author team is larger than `giantTeamThreshold` (hadoop-internal
  * `oversize-team-v1`). Since D69 every team is expanded in full (a team over the per-work pair
  * bound is expanded in chunks), so J07 always writes `expanded = true`; the field stays for the
  * format.
  */
final case class OversizeTeamRecord(
    workId: String,
    sourceRecordId: String,
    teamSize: Int,
    pairCount: Long,
    expanded: Boolean
) derives ReadWriter

/** J07 map output keys `<work id>\t<author class>\t<source record id>\t<author position, 7
  * digits>`. Partitioning and grouping use the work ID only (secondary sort, as J08): one reduce
  * call per work ID, with its rows sorted by author class, then source record ID (UTF-8 byte
  * order), then author position. The author class ([[authorClass]]) puts every source record that
  * has authors before every source record without authors, so the record the reducer keeps is the
  * smallest source record ID among the records with authors (Phase 4 review Q4).
  */
object TeamKeys:
  /** `A` for a source record with authors, `N` for one without; `"A" < "N"` in byte order. */
  def authorClass(hasAuthors: Boolean): String = if hasAuthors then "A" else "N"

  def key(workId: String, hasAuthors: Boolean, sourceRecordId: String, position: Int): String =
    s"$workId\t${authorClass(hasAuthors)}\t$sourceRecordId\t${PairKeys.pad(position)}"

  /** Key of a source record's raw-ref row: an empty position field, so in byte order it sorts
    * before every row of the same source record (`"" < "0000000"`), within the same author class.
    */
  def rawKey(workId: String, hasAuthors: Boolean, sourceRecordId: String): String =
    s"$workId\t${authorClass(hasAuthors)}\t$sourceRecordId\t"

/** J07 mapper: one DBLP WorkRecord -> its author-paper records (value `A\t<source record
  * id>\t<json>`), or a no-author marker (`N\t<source record id>\t<work json>`), keyed by
  * [[TeamKeys]]. The whole team (every author-paper record and the MentionTeam built from them) is
  * validated here before anything is emitted, so a work either reaches the reducer complete or is
  * rejected here. A J01 raw-ref line (`raw-ref-v2`, input tag [[TeamTags.RawRefs]]) becomes a row
  * `R\t<source record id>\t<RawText.encode>` keyed by [[TeamKeys.rawKey]] in the author class the
  * line names, so it sorts just before its record's rows and the reducer's rejects carry the raw
  * XML record's excerpt and hash. An unreadable raw-ref line is counted (`UNREADABLE_RAW_REFS`) and
  * skipped: the rejects of that work then carry no raw hash.
  */
class PublicationTeamMapper extends BaseMapper[LongWritable, Text]:
  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val (spec, split) = taggedInput(context)
    if spec.tag == TeamTags.RawRefs then
      value.toString.split("\t", -1) match
        case Array(workId, srid, raw, cls)
            if workId.nonEmpty && srid.nonEmpty && RawText.decode(raw).isDefined &&
              (cls == TeamKeys.authorClass(true) || cls == TeamKeys.authorClass(false)) =>
          counters.detail("RAW_REF_RECORDS")
          emit(
            context,
            TeamKeys.rawKey(workId, cls == TeamKeys.authorClass(true), srid),
            s"R\t$srid\t$raw"
          )
        case _ => counters.detail("UNREADABLE_RAW_REFS")
    else mapWork(key, value, context, spec, split)

  private def mapWork(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context,
      spec: InputSpec,
      split: TaggedSplit
  ): Unit =
    counters.inc(Counters.Input)
    Records
      .decode[WorkRecord](value.toString, spec, split, key.get, settings, counters, out)
      .foreach { w =>
        def reject(detail: String) =
          counters.inc(Counters.SchemaFailure)
          Rejects.emit(
            out,
            counters,
            Rejects.withRaw(
              settings.stageId,
              w.source,
              Some(w.sourceRecordId),
              Some(split.fileName),
              Some(key.get),
              RejectReason.CONTRACT_VALIDATION_FAILED,
              detail,
              // The work line is derived (it carries the run ID): no excerpt, no raw hash.
              RawText.Absent,
              settings.runId,
              w.provenance.sources.head.snapshot
            )
          )
        if w.sourceRecordId.exists(c => c == '\t' || c == '\n' || c == '\r') then
          reject("source record ID contains a tab or line break (J07 key field)")
        else if w.authors.isEmpty then
          emit(
            context,
            TeamKeys.key(w.workId, false, w.sourceRecordId, 0),
            s"N\t${w.sourceRecordId}\t${value.toString}"
          )
        else
          val papers = PairExpansion.authorPapers(w)
          val encoded = papers.map(Wire.encode(_))
          val team = PairExpansion
            .team(papers)
            .flatMap(t => Wire.encode(t).left.map(_.map(_.message).mkString("; ")))
          val paperErrors = encoded.collect { case Left(e) => e.map(_.message).mkString("; ") }
          if paperErrors.nonEmpty then reject("AuthorPaperRecord: " + paperErrors.head)
          else if team.isLeft then reject("MentionTeam: " + team.left.toOption.get)
          else
            papers.zip(encoded).foreach { (p, json) =>
              emit(
                context,
                TeamKeys.key(w.workId, true, w.sourceRecordId, p.authorPosition),
                s"A\t${w.sourceRecordId}\t${json.toOption.get}"
              )
            }
      }

/** J07 reducer: per work ID, streams the rows (sorted by author class, source record ID, then
  * author position; secondary sort, [[TeamKeys]]). The work record kept is the one with the
  * smallest source record ID among the records that have authors (Q3 ruling: when DBLP records
  * share a DOI, the smallest DBLP key is kept; Phase 4 review Q4: among those with authors, so a
  * smaller key without authors never costs the work its team): its author-paper records are written
  * as they arrive, and one MentionTeam is written at the end. Every other source record with the
  * same work ID, with or without authors, is one DUPLICATE_RECORD reject (built from its first row;
  * its other rows are skipped, never buffered). Only when no record of the work ID has authors is
  * the smallest one rejected as NO_AUTHORS (and the others as duplicates). Each reject carries the
  * excerpt and `rawHash` of its source record's raw XML record, from the raw-ref row that sorts
  * just before that record's rows; without one (raw refs not given as input) the reject carries
  * neither, counted in `REJECTS_WITHOUT_RAW_TEXT`, and never a hash of derived JSON. Teams larger
  * than `giantTeamThreshold` are counted and listed.
  *
  * Memory: only the kept team's mention IDs (one string per author, for the MentionTeam) are held.
  * A team's size is bounded by the DBLP per-record byte limit (`pipeline.dblp.maxRecordBytes`),
  * since every author is an `<author>` element of one record. Rows of duplicate records are never
  * held. The mapper validated the team, so a row out of sequence is an internal invariant failure.
  */
class PublicationTeamReducer extends BaseReducer:
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val workId = key.toString.takeWhile(_ != '\t')
    // The raw XML record of the source record whose rows are arriving (its raw-ref row sorts
    // first); a reject without one carries no excerpt and no raw hash, never a derived-JSON hash.
    var rawSrid: String = null
    var rawText: RawText = RawText.Absent
    def reject(srid: String, json: String, reason: RejectReason, detail: String) =
      val src = ujson.read(json)("provenance")("sources")(0)
      val raw =
        if srid == rawSrid then rawText
        else
          counters.detail("REJECTS_WITHOUT_RAW_TEXT")
          RawText.Absent
      Rejects.emit(
        out,
        counters,
        Rejects.withRaw(
          settings.stageId,
          SourceType.valueOf(src("dataset").str),
          Some(srid),
          None,
          None,
          reason,
          detail,
          raw,
          settings.runId,
          src("snapshot").str
        )
      )
    val it = values.iterator()
    var kept: String = null
    var keptHasAuthors = false
    var lastDuplicate: String = null
    var first: AuthorPaperRecord = null
    var next = 0
    val mentionIds = Vector.newBuilder[String]
    while it.hasNext do
      val Array(kind, srid, json) = it.next().toString.split("\t", 3): @unchecked
      if kind == "R" then
        rawSrid = srid
        rawText = RawText.decode(json).getOrElse(RawText.Absent)
      else
        if kept == null then
          kept = srid
          keptHasAuthors = kind == "A"
          if !keptHasAuthors then
            reject(srid, json, RejectReason.NO_AUTHORS, s"work $workId lists no authors")
        if srid == kept then
          if kind == "A" then
            val p = Wire.decode[AuthorPaperRecord](json) match
              case Right(v) => v
              case Left(e)  =>
                throw new IllegalStateException(
                  s"work $workId: author-paper record failed validation after J07 map: " +
                    e.map(_.message).mkString("; ")
                )
            if p.authorPosition == next - 1 then counters.inc(Counters.Duplicate) // repeated input
            else if p.authorPosition != next then
              throw new IllegalStateException(
                s"work $workId: author position ${p.authorPosition} arrived, expected $next"
              )
            else
              if first == null then first = p
              out.write(OutputNames.AuthorPapers, json)
              mentionIds += p.mentionId
              next += 1
        else if srid != lastDuplicate then
          lastDuplicate = srid
          counters.inc(Counters.Duplicate)
          reject(
            srid,
            json,
            RejectReason.DUPLICATE_RECORD,
            s"work ID $workId already has a team from source record $kept"
          )
    if keptHasAuthors then
      val ids = mentionIds.result()
      val team = MentionTeam(
        SchemaVersions.MentionTeam,
        first.workId,
        first.year,
        ids,
        ids.size,
        first.provenance.copy(schemaVersion = SchemaVersions.MentionTeam)
      )
      if first.teamSize != ids.size then
        throw new IllegalStateException(
          s"work $workId: ${ids.size} author positions, team size ${first.teamSize}"
        )
      val json = Wire.encode(team) match
        case Right(j) => j
        case Left(e)  =>
          throw new IllegalStateException(
            s"work $workId: team failed validation after J07 map: " +
              e.map(_.message).mkString("; ")
          )
      out.write(OutputNames.Teams, json)
      counters.inc(Counters.Accepted)
      counters.detail("AUTHOR_PAPER_RECORDS", ids.size.toLong)
      if team.teamSize > settings.giantTeamThreshold then
        counters.inc(Counters.OversizeTeam)
        val pairs = PairExpansion.pairCount(team.teamSize.toLong)
        out.write(
          OutputNames.OversizeTeams,
          write(
            OversizeTeamRecord(
              workId,
              kept,
              team.teamSize,
              pairs,
              // D69: every team is expanded in full (chunked above maxPairExpansionPerWork).
              true
            )
          )
        )

/** J08 mapper: one MentionTeam -> all of its `n * (n - 1) / 2` coauthor pairs, with value
  * `<n>\t<low position>\t<high position>\t<pair json>`. Every team is expanded in full, never
  * truncated (D69). A team with at most `maxPairExpansionPerWork` pairs is keyed by
  * [[PairKeys.key]] (`<work id>\t<low position>\t<high position>`: one reduce group per work). A
  * larger team is chunked: its pairs, in row-major order, are cut into blocks of
  * `maxPairExpansionPerWork` consecutive pairs ([[PairExpansion.blockOf]]) and keyed by
  * [[PairKeys.chunkKey]] (`<work id>\t#<block>\t<low>\t<high>`: one reduce group per block, each
  * partitioned on its own, so the blocks go to different reducers). Chunked teams are counted in
  * `CHUNKED_TEAMS`. Pairs are generated lazily, so the mapper never holds a team's pairs.
  */
class CoauthorPairMapper extends BaseMapper[LongWritable, Text]:
  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val (spec, split) = taggedInput(context)
    counters.inc(Counters.Input)
    Records
      .decode[MentionTeam](value.toString, spec, split, key.get, settings, counters, out)
      .foreach { team =>
        val n = team.teamSize
        if n > settings.giantTeamThreshold then counters.inc(Counters.OversizeTeam)
        val cap = settings.maxPairExpansionPerWork
        val chunk = n >= 2 && PairExpansion.chunked(n.toLong, cap)
        if n < 2 then counters.detail("SINGLE_AUTHOR_TEAMS")
        else
          if chunk then counters.detail("CHUNKED_TEAMS")
          var index = 0L
          PairExpansion.pairs(team).foreach { p =>
            Wire.encode(p) match
              case Right(json) =>
                val lo = math.min(p.positionA, p.positionB)
                val hi = math.max(p.positionA, p.positionB)
                val k =
                  if chunk then
                    PairKeys.chunkKey(team.workId, PairExpansion.blockOf(index, cap), lo, hi)
                  else PairKeys.key(team.workId, lo, hi)
                index += 1
                emit(context, k, s"$n\t$lo\t$hi\t$json")
              case Left(errors) =>
                counters.inc(Counters.SchemaFailure)
                throw new IllegalStateException(
                  s"pair of ${team.workId} failed validation: " + errors
                    .map(_.message)
                    .mkString("; ")
                )
          }
      }

/** J08 map output keys `<work id>\t<low position>\t<high position>` (positions zero-padded to 7
  * digits, so byte order is numeric order), or, for a chunked team (D69),
  * `<work id>\t#<block>\t<low position>\t<high position>`. The group of a key ([[groupLength]]) is
  * its work ID, plus its `#<block>` field when it has one. Partitioning and grouping use the group
  * only (secondary sort): one reduce call per work (per block of a chunked team), with its pairs
  * arriving sorted by position pair. An unchunked key's group is exactly its work ID, as before
  * D69, so unchunked teams are partitioned exactly as before. Work IDs never contain a tab (J07
  * keys rely on the same), so the `#` field cannot be confused with a work ID.
  */
object PairKeys:
  def key(workId: String, lo: Int, hi: Int): String = s"$workId\t${pad(lo)}\t${pad(hi)}"

  /** Key of a pair in block `block` of a chunked team. */
  def chunkKey(workId: String, block: Long, lo: Int, hi: Int): String =
    s"$workId\t#$block\t${pad(lo)}\t${pad(hi)}"

  /** Length of the group prefix of a UTF-8 key: the first field, plus a tab and the second field
    * when the second field starts with `#` (a chunked team's block).
    */
  def groupLength(bytes: Array[Byte], start: Int, length: Int): Int =
    val first = firstFieldLength(bytes, start, length)
    if first + 1 < length && bytes(start + first + 1) == '#' then
      val rest = start + first + 1
      first + 1 + firstFieldLength(bytes, rest, length - first - 1)
    else first

  /** The work ID and, for a chunked team's key, its block. */
  def parseGroup(key: String): (String, Option[Long]) =
    key.split("\t", -1) match
      case Array(w, b, _, _) if b.startsWith("#") =>
        (
          w,
          Some(
            b.drop(1)
              .toLongOption
              .getOrElse(throw new IllegalStateException(s"J08 key with a bad block: $key"))
          )
        )
      case parts => (parts.head, None)

  /** Zero-padded decimal (no `String.format`, so no default-locale digits). */
  def pad(i: Int): String =
    val s = i.toString
    if s.length >= 7 then s else "0" * (7 - s.length) + s

  /** Length of the first tab-separated field of a UTF-8 key. */
  def firstFieldLength(bytes: Array[Byte], start: Int, length: Int): Int =
    var i = 0
    while i < length && bytes(start + i) != '\t' do i += 1
    i

/** Partitions J07 map output by work ID only (FNV-1a of the first key field). */
class WorkIdPartitioner extends org.apache.hadoop.mapreduce.Partitioner[Text, Text]:
  override def getPartition(key: Text, value: Text, numPartitions: Int): Int =
    StableKeyPartitioner.partition(
      key.getBytes,
      PairKeys.firstFieldLength(key.getBytes, 0, key.getLength),
      numPartitions
    )

/** Groups J07 map output by work ID only. */
class WorkIdGroupingComparator extends org.apache.hadoop.io.WritableComparator(classOf[Text], true):
  override def compare(
      b1: Array[Byte],
      s1: Int,
      l1: Int,
      b2: Array[Byte],
      s2: Int,
      l2: Int
  ): Int =
    // Serialized Text: a variable-length size prefix, then the UTF-8 bytes.
    val n1 = org.apache.hadoop.io.WritableUtils.decodeVIntSize(b1(s1))
    val n2 = org.apache.hadoop.io.WritableUtils.decodeVIntSize(b2(s2))
    val f1 = PairKeys.firstFieldLength(b1, s1 + n1, l1 - n1)
    val f2 = PairKeys.firstFieldLength(b2, s2 + n2, l2 - n2)
    org.apache.hadoop.io.WritableComparator.compareBytes(b1, s1 + n1, f1, b2, s2 + n2, f2)

  override def compare(
      a: org.apache.hadoop.io.WritableComparable[?],
      b: org.apache.hadoop.io.WritableComparable[?]
  ): Int =
    val x = a.asInstanceOf[Text]
    val y = b.asInstanceOf[Text]
    org.apache.hadoop.io.WritableComparator.compareBytes(
      x.getBytes,
      0,
      PairKeys.firstFieldLength(x.getBytes, 0, x.getLength),
      y.getBytes,
      0,
      PairKeys.firstFieldLength(y.getBytes, 0, y.getLength)
    )

/** Partitions J08 map output by key group ([[PairKeys.groupLength]]: the work ID, plus the block of
  * a chunked team), FNV-1a as every other partitioner. For an unchunked team this is exactly the
  * work-ID partition of [[WorkIdPartitioner]].
  */
class PairGroupPartitioner extends org.apache.hadoop.mapreduce.Partitioner[Text, Text]:
  override def getPartition(key: Text, value: Text, numPartitions: Int): Int =
    StableKeyPartitioner.partition(
      key.getBytes,
      PairKeys.groupLength(key.getBytes, 0, key.getLength),
      numPartitions
    )

/** Groups J08 map output by key group ([[PairKeys.groupLength]]). */
class PairGroupingComparator extends org.apache.hadoop.io.WritableComparator(classOf[Text], true):
  override def compare(
      b1: Array[Byte],
      s1: Int,
      l1: Int,
      b2: Array[Byte],
      s2: Int,
      l2: Int
  ): Int =
    val n1 = org.apache.hadoop.io.WritableUtils.decodeVIntSize(b1(s1))
    val n2 = org.apache.hadoop.io.WritableUtils.decodeVIntSize(b2(s2))
    val g1 = PairKeys.groupLength(b1, s1 + n1, l1 - n1)
    val g2 = PairKeys.groupLength(b2, s2 + n2, l2 - n2)
    org.apache.hadoop.io.WritableComparator.compareBytes(b1, s1 + n1, g1, b2, s2 + n2, g2)

  override def compare(
      a: org.apache.hadoop.io.WritableComparable[?],
      b: org.apache.hadoop.io.WritableComparable[?]
  ): Int =
    val x = a.asInstanceOf[Text]
    val y = b.asInstanceOf[Text]
    org.apache.hadoop.io.WritableComparator.compareBytes(
      x.getBytes,
      0,
      PairKeys.groupLength(x.getBytes, 0, x.getLength),
      y.getBytes,
      0,
      PairKeys.groupLength(y.getBytes, 0, y.getLength)
    )

/** J08 reducer: per key group (a work, or one block of a chunked team), streams the pairs (sorted
  * by position pair, never buffered) and writes them. Memory per call is constant: a few counters,
  * whatever the team size. Checks (internal invariants; a mismatch fails the job):
  *   - unchunked work: the pairs are strictly increasing (so distinct) and number exactly
  *     `n * (n - 1) / 2`;
  *   - block `b` of a chunked team: the pairs carry the consecutive row-major indexes
  *     `b * cap, b * cap + 1, ...` ([[PairExpansion.pairIndex]], `cap` =
  *     `maxPairExpansionPerWork`), so they are distinct, in order, and belong to this block, and
  *     they number exactly [[PairExpansion.blockSize]]. Since the blocks partition the index range
  *     `0 until n * (n - 1) / 2`, all blocks together hold every pair exactly once.
  *
  * `TEAMS_EXPANDED` counts each team once (a chunked team in its block 0); `PAIR_BLOCKS` counts the
  * blocks of chunked teams.
  */
class CoauthorPairReducer extends BaseReducer:
  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      context: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val (workId, block) = PairKeys.parseGroup(key.toString)
    val cap = settings.maxPairExpansionPerWork
    val it = values.iterator()
    var n = -1
    var count = 0L
    var prevLo = -1
    var prevHi = -1
    while it.hasNext do
      val Array(size, lo, hi, json) = it.next().toString.split("\t", 4): @unchecked
      val (l, h) = (lo.toInt, hi.toInt)
      if n < 0 then n = size.toInt
      if !(l > prevLo || (l == prevLo && h > prevHi)) || size.toInt != n then
        throw new IllegalStateException(s"work $workId: pair ($l, $h) out of order or repeated")
      block.foreach { b =>
        val index = PairExpansion.pairIndex(n.toLong, l.toLong, h.toLong)
        if index != b * cap + count then
          throw new IllegalStateException(
            s"work $workId block $b: pair ($l, $h) has index $index, expected ${b * cap + count}"
          )
      }
      prevLo = l
      prevHi = h
      count += 1
      out.write(OutputNames.Pairs, json)
    val expected = block match
      case None    => PairExpansion.pairCount(n.toLong)
      case Some(b) =>
        if !PairExpansion.chunked(n.toLong, cap) then
          throw new IllegalStateException(s"work $workId: block $b of a team that is not chunked")
        PairExpansion.blockSize(n.toLong, cap, b)
    if count != expected then
      throw new IllegalStateException(
        s"work $workId${block.fold("")(b => s" block $b")}: $count pairs, expected $expected " +
          s"for $n authors"
      )
    counters.inc(Counters.EmittedPair, count)
    counters.inc(Counters.Accepted, count)
    block match
      case None    => counters.detail("TEAMS_EXPANDED")
      case Some(b) =>
        counters.detail("PAIR_BLOCKS")
        if b == 0 then counters.detail("TEAMS_EXPANDED")

object PublicationTeamJob:
  def configure(
      base: Configuration,
      settings: PipelineSettings,
      inputs: Seq[InputSpec],
      outputDir: Path
  ): Job =
    val job = JobSupport.newJob(
      base,
      settings,
      Stage.J07,
      classOf[TaggedInputFormat],
      classOf[PublicationTeamMapper],
      classOf[PublicationTeamReducer],
      outputDir
    )
    job.setPartitionerClass(classOf[WorkIdPartitioner])
    job.setGroupingComparatorClass(classOf[WorkIdGroupingComparator])
    TaggedInputs.set(job.getConfiguration, inputs)
    job

object CoauthorPairExpansionJob:
  def configure(
      base: Configuration,
      settings: PipelineSettings,
      inputs: Seq[InputSpec],
      outputDir: Path
  ): Job =
    val job = JobSupport.newJob(
      base,
      settings,
      Stage.J08,
      classOf[TaggedInputFormat],
      classOf[CoauthorPairMapper],
      classOf[CoauthorPairReducer],
      outputDir
    )
    job.setPartitionerClass(classOf[PairGroupPartitioner])
    job.setGroupingComparatorClass(classOf[PairGroupingComparator])
    TaggedInputs.set(job.getConfiguration, inputs)
    job

/** Input tags of J07 (works) and J08 (teams). */
object TeamTags:
  val Works: String = RecordTags.Works
  val Teams = "teams"

  /** J07 input of J01 `raw-refs/raw-ref-v1` lines (the raw XML record's excerpt and hash). */
  val RawRefs = "raw-refs"
