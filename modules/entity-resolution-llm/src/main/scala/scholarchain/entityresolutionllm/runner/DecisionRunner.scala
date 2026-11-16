package scholarchain.entityresolutionllm.runner

import java.io.{BufferedWriter, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.util.zip.{Deflater, GZIPOutputStream}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import scholarchain.core.config.{ConfigLoader, ScholarChainConfig}
import scholarchain.core.ids.TextHash
import scholarchain.core.model.{
  MatchCandidate,
  MatchEntityKind,
  MatchOutcome,
  MatchPath,
  RunInputs,
  RunManifest,
  SourceAuthorProfile,
  Venue,
  WorkRecord
}
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.entityresolution.scoring.{
  CandidatePairId,
  Decider,
  MatchDecisions,
  PairDecision,
  PairEvidence,
  ScoringPolicy,
  ScoringRules
}

/** Parameters of one decision run.
  *
  * @param runDir
  *   the Phase 4 pipeline run directory (`.../snapshot=…/run=<hex>`) holding J01, J02, J04, J06.
  * @param outRoot
  *   decision output root; must be under a `target` directory. The run writes to
  *   `<outRoot>/run=<er run hex>/` and refuses an existing directory.
  * @param codeVersion
  *   source revision of the code that runs (recorded in the run manifest).
  * @param attempt
  *   attempt number (>= 1), part of the run ID.
  * @param decidedAt
  *   ISO-8601 instant recorded in every decision (no clock is read).
  * @param reviewQueueDir
  *   when set, the directory the review queue files are written to (an existing queue is replaced
  *   only through `replaceReviewQueueOf`).
  * @param reviewSize
  *   target number of review-queue rows.
  * @param reviewSeed
  *   fixed sampling seed, recorded in the review-queue manifest.
  * @param replaceReviewQueueOf
  *   when set, an existing review queue in `reviewQueueDir` is replaced, but only if all three of
  *   its files exist and its manifest records exactly this ER run ID (so a queue is never replaced
  *   by accident or without naming which one). The new manifest records the replaced run ID. When
  *   unset, an existing review-queue file makes the run fail.
  */
final case class RunParams(
    runDir: Path,
    outRoot: Path,
    codeVersion: String,
    attempt: Int,
    decidedAt: String,
    reviewQueueDir: Option[Path],
    reviewSize: Int,
    reviewSeed: Long,
    replaceReviewQueueOf: Option[String] = None
)

/** Counts of one run, by input stage, entity kind, match path, and outcome. */
final case class RunCounts(
    byKey: Map[(String, MatchEntityKind, MatchPath, MatchOutcome), Long],
    llmEligible: Map[MatchEntityKind, Long],
    inputRecords: Map[String, Long],
    overlapSkipped: Long,
    overlapFeatureMismatches: Long
):
  def total: Long = byKey.values.sum

  def by[K](f: ((String, MatchEntityKind, MatchPath, MatchOutcome)) => K): Map[K, Long] =
    byKey.groupMapReduce(e => f(e._1))(_._2)(_ + _)

/** What a run produced. */
final case class RunSummary(
    erRunId: String,
    inputRunId: String,
    outDir: Path,
    counts: RunCounts,
    reviewQueue: Option[ReviewQueueSummary]
)

final case class ReviewQueueSummary(
    rows: Int,
    strata: Vector[(Stratum, Long, Int)],
    recordsNotFound: Int,
    files: Vector[Path]
)

/** The entity-resolution batch decision runner over the Phase 4 pipeline outputs.
  *
  * Reads the J04 exact-identifier candidates and then the J06 blocking candidates
  * (match-candidate-v4, Hadoop Snappy text). A pair that J04 already produced is decided once (from
  * J04) and skipped in J06; its J06 features are compared with J04's and mismatches are counted.
  * Every candidate is decided by the configured [[ScoringPolicy]] and written as a validated
  * match-decision-v4 record to
  * `<outRoot>/run=<hex>/match-decision-v4/<researcher|work>/<accepted|rejected|unresolved|conflict>.jsonl.gz`,
  * with `counts.json` (by outcome, by match path, and by input stage, separately for researcher and
  * work pairs), `run-manifest.json`, and `_SUCCESS`.
  *
  * This runner makes no LLM call: it has no adjudication port. UNRESOLVED pairs stay UNRESOLVED
  * (LLM adjudication of the gold pairs is Session C). It reads no evaluation label.
  *
  * The number of candidates read from each stage must equal the record count in the pipeline's
  * `run-outputs.json`, and every candidate's `provenance.runId` must be the input run's ID.
  */
object DecisionRunner:

  val Pipeline = "scholarchain-er-decisions"
  val OutputVersion: String = SchemaVersions.MatchDecision

  final class RunFailure(msg: String) extends RuntimeException(msg)

  private def fail(msg: String): Nothing = throw new RunFailure(msg)

  /** Input locations under a pipeline run directory. */
  final case class Inputs(runDir: Path):
    val j04: Path = runDir.resolve("J04-exact-join/candidates/match-candidate-v4")
    val j06: Path = runDir.resolve("J06-candidates/candidates/match-candidate-v4")
    val j01Works: Path = runDir.resolve("J01-dblp-extract/works/work-v2")
    val j01Venues: Path = runDir.resolve("J01-dblp-extract/venues/venue-v2")
    val j02Works: Path = runDir.resolve("J02-source-normalize/works/work-v2")
    val j02Profiles: Path = runDir.resolve("J02-source-normalize/profiles/source-author-profile-v1")
    val runOutputs: Path = runDir.resolve("run-outputs.json")
    val runManifest: Path = runDir.resolve("run-manifest.json")

    def stageRecords(rel: String): Long =
      val js = ujson.read(Files.readString(runOutputs))
      js("jobs").arr
        .flatMap(_("outputs").arr)
        .find(_("output").str == rel)
        .map(_("records").num.toLong)
        .getOrElse(fail(s"run-outputs.json lists no output $rel"))

  private def decode[T](what: String, line: String)(using
      c: scholarchain.core.wire.WireContract[T]
  ): T =
    Wire.decode[T](line).fold(e => fail(s"$what: ${e.map(_.message).mkString("; ")}"), identity)

  private def lines(dir: Path): Iterator[String] =
    scholarchain.entityresolutionllm.io.HadoopSnappyText.allLines(dir)

  /** The runner's configuration hash: SHA-256 of the entity-resolution configuration values. */
  def configHash(c: ScholarChainConfig): String = TextHash.of(c.entityResolution.toString)

  private final class GzWriter(p: Path):
    Files.createDirectories(p.getParent)
    private val gz = new GZIPOutputStream(
      Files.newOutputStream(p, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
      1 << 16
    ):
      `def`.setLevel(Deflater.BEST_SPEED)
    val w = new BufferedWriter(new OutputStreamWriter(gz, StandardCharsets.UTF_8), 1 << 16)
    def close(): Unit = w.close()

  def outputFile(outDir: Path, kind: MatchEntityKind, outcome: MatchOutcome): Path =
    outDir
      .resolve(OutputVersion)
      .resolve(kind.toString.toLowerCase(java.util.Locale.ROOT))
      .resolve(outcome.toString.toLowerCase(java.util.Locale.ROOT) + ".jsonl.gz")

  /** Runs the decisions (and the review queue when requested). */
  def run(params: RunParams, config: ScholarChainConfig): RunSummary =
    val policy = ScoringPolicy
      .fromConfig(config.entityResolution)
      .fold(e => fail("scoring policy: " + e.mkString("; ")), identity)
    if params.reviewSize < 1 then fail("reviewSize must be at least 1")
    if !params.outRoot.toAbsolutePath.normalize.iterator.asScala.exists(_.toString == "target") then
      fail(s"outRoot ${params.outRoot} is not under a target directory")
    val inputs = Inputs(params.runDir)
    val inputManifest =
      decode[RunManifest]("run-manifest.json", Files.readString(inputs.runManifest))
    val inputRunId = inputManifest.runId
    val manifest = RunManifest
      .create(
        RunInputs(
          SchemaVersions.RunManifest,
          Pipeline,
          params.codeVersion,
          configHash(config),
          inputManifest.inputSnapshots + ("pipeline-run" -> inputRunId),
          Map(
            "entityResolution" -> policy.policyVersion,
            "scoringRules" -> ScoringRules.Version,
            "matchDecision" -> OutputVersion,
            "thresholds" -> (s"accept=${policy.acceptThreshold};reject=${policy.rejectThreshold};" +
              s"llmBand=${policy.llmBandMin}..${policy.llmBandMax}")
          ),
          Map(
            "decidedAt" -> params.decidedAt,
            "llmCalls" -> "none",
            "reviewQueue" -> params.reviewQueueDir.fold("none")(_ => "yes"),
            "reviewSize" -> params.reviewSize.toString,
            "reviewSeed" -> params.reviewSeed.toString,
            "reviewQueueReplaces" -> params.replaceReviewQueueOf.getOrElse("none")
          )
        ),
        params.attempt
      )
      .fold(e => fail("run manifest: " + e), identity)
    val erRunId = manifest.runId
    val outDir = params.outRoot.resolve("run=" + erRunId.stripPrefix("sc:run:"))
    if Files.exists(outDir) then fail(s"$outDir already exists; use a new attempt number")
    if params.replaceReviewQueueOf.nonEmpty && params.reviewQueueDir.isEmpty then
      fail("--replace-review-queue-of needs --review-queue-dir")
    params.reviewQueueDir.foreach { d =>
      params.replaceReviewQueueOf match
        case None =>
          ReviewFiles.all(d).find(Files.exists(_)).foreach { p =>
            fail(
              s"$p already exists; the review queue is not replaced without --replace-review-queue-of"
            )
          }
        case Some(expected) =>
          ReviewFiles.existingQueueRunId(d) match
            case Left(why) => fail(s"cannot replace the review queue in $d: $why")
            case Right(found) if found != expected =>
              fail(s"the review queue in $d is of ER run $found, not $expected; not replaced")
            case Right(_) => ()
    }
    Files.createDirectories(outDir)

    val writers = mutable.Map.empty[(MatchEntityKind, MatchOutcome), GzWriter]
    def writer(k: MatchEntityKind, o: MatchOutcome) =
      writers.getOrElseUpdate((k, o), new GzWriter(outputFile(outDir, k, o)))
    val counts = mutable.Map.empty[(String, MatchEntityKind, MatchPath, MatchOutcome), Long]
    val eligible = mutable.Map.empty[MatchEntityKind, Long]
    val read = mutable.Map.empty[String, Long]
    val j04Pairs = mutable.HashMap.empty[String, Int]
    var overlapSkipped = 0L
    var overlapMismatch = 0L
    val reservoir =
      new StratifiedReservoir[(String, PairDecision)](params.reviewSeed, params.reviewSize)

    def process(stage: String, dir: Path, rel: String): Unit =
      var n = 0L
      lines(dir).foreach { line =>
        n += 1
        val c = decode[MatchCandidate](s"$stage line $n", line)
        if c.provenance.runId != inputRunId then
          fail(s"$stage line $n: candidate runId ${c.provenance.runId} is not $inputRunId")
        val ev = PairEvidence.fromCandidate(c)
        val pairId = CandidatePairId.of(ev)
        val featureHash = c.features.toVector.sorted.hashCode
        val skip = stage == "J06" && j04Pairs.get(pairId).exists { h =>
          overlapSkipped += 1
          if h != featureHash then overlapMismatch += 1
          true
        }
        if !skip then
          if stage == "J04" then
            if j04Pairs.contains(pairId) then fail(s"J04 line $n: duplicate pair $pairId")
            j04Pairs(pairId) = featureHash
          val d = Decider
            .decide(policy, ev)
            .fold(e => fail(s"$stage line $n: ${e.mkString("; ")}"), identity)
          val rec = MatchDecisions
            .toRecord(d, params.decidedAt, erRunId)
            .fold(e => fail(s"$stage line $n: ${e.map(_.message).mkString("; ")}"), identity)
          val json = Wire.encode(rec).fold(e => fail(s"$stage line $n: $e"), identity)
          val w = writer(d.entityKind, d.outcome).w
          w.write(json)
          w.write('\n')
          val key = (stage, d.entityKind, d.path, d.outcome)
          counts(key) = counts.getOrElse(key, 0L) + 1
          if d.llmEligible then eligible(d.entityKind) = eligible.getOrElse(d.entityKind, 0L) + 1
          reservoir.offer(ReviewSampling.stratum(policy, d), pairId, (stage, d))
      }
      val expected = inputs.stageRecords(rel)
      if n != expected then fail(s"$stage: read $n candidates, run-outputs.json lists $expected")
      read(stage) = n

    try
      process("J04", inputs.j04, "J04-exact-join/candidates/match-candidate-v4")
      process("J06", inputs.j06, "J06-candidates/candidates/match-candidate-v4")
    finally writers.values.foreach(_.close())

    val runCounts =
      RunCounts(counts.toMap, eligible.toMap, read.toMap, overlapSkipped, overlapMismatch)
    Files.writeString(outDir.resolve("counts.json"), countsJson(erRunId, inputRunId, runCounts))
    Files.writeString(
      outDir.resolve("run-manifest.json"),
      Wire.encode[RunManifest](manifest).fold(e => fail(s"run manifest: $e"), identity) + "\n"
    )
    val queue = params.reviewQueueDir.map { dir =>
      ReviewFiles.write(dir, params, policy, erRunId, inputRunId, inputs, reservoir)
    }
    Files.writeString(outDir.resolve("_SUCCESS"), "")
    RunSummary(erRunId, inputRunId, outDir, runCounts, queue)

  def countsJson(erRunId: String, inputRunId: String, c: RunCounts): String =
    def table[K](m: Map[K, Long], name: K => String) =
      ujson.Obj.from(m.toVector.map((k, v) => name(k) -> ujson.Num(v.toDouble)).sortBy(_._1))
    val kinds = Vector(MatchEntityKind.RESEARCHER, MatchEntityKind.WORK)
    ujson
      .Obj(
        "format" -> "er-decision-counts-v1",
        "erRunId" -> erRunId,
        "inputRunId" -> inputRunId,
        "matchDecisionSchema" -> OutputVersion,
        "total" -> c.total.toDouble,
        "inputRecords" -> table(c.inputRecords, identity),
        "j06PairsAlreadyDecidedFromJ04" -> c.overlapSkipped.toDouble,
        "j06OverlapFeatureMismatches" -> c.overlapFeatureMismatches.toDouble,
        "byEntityKind" -> ujson.Obj.from(kinds.map { k =>
          val mine = c.byKey.filter(_._1._2 == k)
          val sub = RunCounts(mine, Map.empty, Map.empty, 0, 0)
          k.toString -> ujson.Obj(
            "total" -> sub.total.toDouble,
            "byOutcome" -> table(sub.by(_._4), (o: MatchOutcome) => o.toString),
            "byMatchPath" -> table(sub.by(_._3), (p: MatchPath) => p.toString),
            "byMatchPathAndOutcome" -> table(sub.by(e => (e._3, e._4)), (p, o) => s"$p/$o"),
            "byInputStage" -> table(sub.by(_._1), identity),
            "llmEligible" -> c.llmEligible.getOrElse(k, 0L).toDouble
          )
        })
      )
      .render(indent = 2) + "\n"

  // ---- command line ---------------------------------------------------------------------------

  private val Usage =
    """usage: DecisionRunner --run-dir <pipeline run dir> --code-version <rev> --attempt <n>
      |         --decided-at <ISO-8601 instant> [--out-root target/er-decisions]
      |         [--review-queue-dir evaluation/entity-resolution] [--review-size 300]
      |         [--review-seed 20261115] [--replace-review-queue-of <ER run ID of the queue>]""".stripMargin

  def parseArgs(args: Seq[String]): Either[String, RunParams] =
    val pairs = args.grouped(2).toVector
    if args.size % 2 != 0 || pairs.exists(p => !p.head.startsWith("--")) then Left(Usage)
    else
      val m = pairs.map(p => p(0).drop(2) -> p(1)).toMap
      val known =
        Set(
          "run-dir",
          "out-root",
          "code-version",
          "attempt",
          "decided-at",
          "review-queue-dir",
          "review-size",
          "review-seed",
          "replace-review-queue-of"
        )
      val unknown = m.keySet -- known
      if unknown.nonEmpty then Left(s"unknown options: ${unknown.mkString(", ")}\n$Usage")
      else
        def req(k: String) = m.get(k).toRight(s"missing --$k\n$Usage")
        for
          runDir <- req("run-dir")
          code <- req("code-version")
          attempt <- req("attempt").flatMap(_.toIntOption.toRight("--attempt must be an integer"))
          decidedAt <- req("decided-at").flatMap { s =>
            scala.util
              .Try(java.time.Instant.parse(s))
              .toOption
              .map(_ => s)
              .toRight("--decided-at must be an ISO-8601 instant")
          }
          size <- m.get("review-size").fold(Right(300))(_.toIntOption.toRight("bad --review-size"))
          seed <- m
            .get("review-seed")
            .fold(Right(20261115L))(_.toLongOption.toRight("bad --review-seed"))
        yield RunParams(
          Paths.get(runDir),
          Paths.get(m.getOrElse("out-root", "target/er-decisions")),
          code,
          attempt,
          decidedAt,
          m.get("review-queue-dir").map(Paths.get(_)),
          size,
          seed,
          m.get("replace-review-queue-of")
        )

  def main(args: Array[String]): Unit =
    val params =
      parseArgs(args.toSeq).fold(msg => { System.err.println(msg); sys.exit(2) }, identity)
    val config = ConfigLoader.loadFromProcessEnvironment() match
      case Right(c) => c
      case Left(es) =>
        System.err.println("configuration refused:\n" + es.map("  - " + _.message).mkString("\n"))
        sys.exit(2)
    val s = run(params, config)
    println(Report.summary(s))
