package scholarchain.entityresolutionllm.runner

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}

import scala.collection.mutable

import scholarchain.core.model.{
  AuthorMention,
  MatchEntityKind,
  SourceAuthorProfile,
  SourceType,
  Venue,
  WorkRecord
}
import scholarchain.core.wire.Wire
import scholarchain.entityresolution.scoring.{PairDecision, ScoringPolicy, ScoringRules}
import scholarchain.entityresolutionllm.io.HadoopSnappyText

/** Writes the human review queue: the labeller file, the hidden mapping file, and the manifest.
  *
  * Allocation: [[ResearcherShare]] of the rows go to researcher pairs and the rest to work pairs;
  * rows a kind cannot fill go to the other kind. Within a kind, [[ReviewSampling.allocate]] spreads
  * the rows over strata. The files are created new; an existing queue is replaced only through
  * [[RunParams.replaceReviewQueueOf]], which must name the ER run ID its manifest records. None of
  * them contains an evaluation label.
  */
object ReviewFiles:

  val QueueFile = "review-queue.csv"
  val MappingFile = "review-queue-system-decisions.csv"
  val ManifestFile = "review-queue-manifest.json"

  val ResearcherShare = 0.6

  def all(dir: Path): Vector[Path] =
    Vector(QueueFile, MappingFile, ManifestFile).map(dir.resolve)

  /** The ER run ID recorded in the manifest of the review queue in `dir`, when all three queue
    * files exist and the manifest is readable; otherwise why not.
    */
  def existingQueueRunId(dir: Path): Either[String, String] =
    val missing = all(dir).filterNot(Files.isRegularFile(_))
    if missing.nonEmpty then Left(s"missing ${missing.map(_.getFileName).mkString(", ")}")
    else
      scala.util
        .Try(ujson.read(Files.readString(dir.resolve(ManifestFile)))("erRunId").str)
        .toOption
        .filter(_.nonEmpty)
        .toRight(s"$ManifestFile has no readable erRunId")

  /** Rows per kind: the researcher share, then each kind's spare rows go to the other kind. */
  def kindBudgets(size: Int, researcherPop: Long, workPop: Long): (Int, Int) =
    val r0 = math.round(size * ResearcherShare).toInt
    val w0 = size - r0
    val w1 = math.min(w0.toLong, workPop).toInt
    val r1 = math.min((r0 + (w0 - w1)).toLong, researcherPop).toInt
    val w2 = math.min((w1 + (size - r1 - w1)).toLong, workPop).toInt
    (r1, w2)

  /** The record index for the sampled pairs (one scan of the J01 and J02 records). */
  def index(inputs: DecisionRunner.Inputs, ds: Seq[PairDecision]): RecordIndex =
    val need = ReviewQueue.needs(ds)
    val mentions = mutable.Map.empty[String, (WorkRecord, AuthorMention)]
    val byRef = mutable.Map.empty[(SourceType, String), WorkRecord]
    val byId = mutable.Map.empty[String, Vector[WorkRecord]]
    def decodeOrFail[T](what: String, l: String)(using c: scholarchain.core.wire.WireContract[T]) =
      Wire
        .decode[T](l)
        .fold(
          e => throw new DecisionRunner.RunFailure(s"$what: ${e.map(_.message).mkString("; ")}"),
          identity
        )
    for dir <- Vector(inputs.j01Works, inputs.j02Works); l <- HadoopSnappyText.allLines(dir) do
      val w = decodeOrFail[WorkRecord](s"work record in $dir", l)
      w.authors.foreach(a => if need.mentions(a.mentionId) then mentions(a.mentionId) = (w, a))
      val ref = (w.source, w.sourceRecordId)
      if need.workRefs(ref) then byRef(ref) = w
      if need.workIds(w.workId) then byId(w.workId) = byId.getOrElse(w.workId, Vector.empty) :+ w
    val profiles = HadoopSnappyText
      .allLines(inputs.j02Profiles)
      .map(l => decodeOrFail[SourceAuthorProfile]("profile", l))
      .filter(p => need.profiles(p.profileId))
      .map(p => p.profileId -> p)
      .toMap
    val venues = HadoopSnappyText
      .allLines(inputs.j01Venues)
      .map(l => decodeOrFail[Venue]("venue", l))
      .map(v => v.venueId -> v.name)
      .toMap
    RecordIndex(mentions.toMap, profiles, byRef.toMap, byId.toMap, venues)

  private def fmt(d: Double): String = java.math.BigDecimal.valueOf(d).toPlainString

  def write(
      dir: Path,
      params: RunParams,
      policy: ScoringPolicy,
      erRunId: String,
      inputRunId: String,
      inputs: DecisionRunner.Inputs,
      reservoir: StratifiedReservoir[(String, PairDecision)]
  ): ReviewQueueSummary =
    val pops = reservoir.populations
    def popOf(k: MatchEntityKind) = pops.filter(_._1.kind == k).values.sum
    val (rb, wb) =
      kindBudgets(params.reviewSize, popOf(MatchEntityKind.RESEARCHER), popOf(MatchEntityKind.WORK))
    val quotas =
      ReviewSampling.allocate(pops.filter(_._1.kind == MatchEntityKind.RESEARCHER), rb) ++
        ReviewSampling.allocate(pops.filter(_._1.kind == MatchEntityKind.WORK), wb)
    val selected = quotas.toVector
      .sortBy(_._1.name)
      .flatMap((s, q) => reservoir.take(s, q))
      .sortBy(x => ReviewSampling.displayKey(params.reviewSeed, x.pairId))
    val ix = index(inputs, selected.map(_.item._2))
    var notFound = 0
    val queueRows = Vector.newBuilder[Vector[String]]
    val mappingRows = Vector.newBuilder[Vector[String]]
    selected.zipWithIndex.foreach { (x, i) =>
      val row = i + 1
      val (stage, d) = x.item
      val q = ReviewQueue.queueRow(row, d, ix)
      val (l, r) = ReviewQueue.views(d, ix)
      if !l.found then notFound += 1
      if !r.found then notFound += 1
      queueRows += q
      val pop = pops(x.stratum)
      val n = quotas(x.stratum)
      mappingRows += Vector(
        row.toString,
        x.pairId,
        d.entityKind.toString,
        d.sourceKind.toString,
        d.sourceId,
        d.targetKind.toString,
        d.targetId,
        stage,
        x.stratum.name,
        x.stratum.weight.toString,
        pop.toString,
        n.toString,
        fmt(n.toDouble / pop.toDouble),
        d.path.toString,
        d.outcome.toString,
        d.score.fold("")(fmt),
        fmt(d.confidence),
        d.llmEligible.toString,
        d.rulesFired.mkString("|"),
        d.reasonCodes.mkString("|"),
        d.featureSetVersion,
        ujson.Obj.from(d.features.toVector.sortBy(_._1).map((k, v) => k -> ujson.Num(v))).render(),
        d.policyVersion,
        d.scoringRulesVersion,
        erRunId,
        inputRunId
      )
    }
    val strata = quotas.toVector.sortBy(_._1.name).map((s, q) => (s, pops(s), q))
    val manifest = ujson.Obj(
      "format" -> "er-review-queue-manifest-v1",
      "note" -> ("Do not open this file or " + MappingFile + " while labelling: they reveal the " +
        "system decisions. Labelling instructions: labeling-guide.md."),
      "erRunId" -> erRunId,
      "inputRunId" -> inputRunId,
      "rows" -> selected.size,
      "requestedRows" -> params.reviewSize,
      "seed" -> params.reviewSeed.toString,
      "priority" -> ("first 15 hex digits of StableHash.hash(\"scholarchain:er-review-queue\", " +
        "Seq(seed, candidatePairId)); per stratum the smallest priorities are taken"),
      "rowOrder" -> "StableHash.hash(\"scholarchain:er-review-queue-order\", Seq(seed, candidatePairId))",
      "candidatePairId" -> ("er-pair:<StableHash.hash(\"scholarchain:er-candidate-pair\", " +
        "Seq(entityKind, sourceKind, sourceId, targetKind, targetId, n) ++ records)>, records = " +
        "the pair's source records as DATASET:sourceRecordId, distinct and sorted, n their number"),
      "policyVersion" -> policy.policyVersion,
      "scoringRulesVersion" -> ScoringRules.Version,
      "thresholds" -> ujson.Obj(
        "accept" -> policy.acceptThreshold,
        "reject" -> policy.rejectThreshold,
        "llmBandMin" -> policy.llmBandMin,
        "llmBandMax" -> policy.llmBandMax
      ),
      "bandMargin" -> ReviewSampling.Margin,
      "bandWeights" -> ujson.Obj.from(
        ScoreBand.values.toVector.map(b => b.toString -> ujson.Num(b.weight))
      ),
      "minPerStratum" -> ReviewSampling.MinPerStratum,
      "kindBudgets" -> ujson.Obj("RESEARCHER" -> rb, "WORK" -> wb),
      "recordsNotFound" -> notFound,
      "strata" -> ujson.Arr.from(strata.map { (s, pop, q) =>
        ujson.Obj(
          "stratum" -> s.name,
          "weight" -> s.weight,
          "population" -> pop.toDouble,
          "sampled" -> q
        )
      }),
      "files" -> ujson.Arr(QueueFile, MappingFile, ManifestFile),
      "replacesErRunId" -> params.replaceReviewQueueOf.fold[ujson.Value](ujson.Null)(ujson.Str(_))
    )
    Files.createDirectories(dir)
    val files = Vector(
      QueueFile -> ReviewQueue.render(ReviewQueue.QueueHeader, queueRows.result()),
      MappingFile -> ReviewQueue.render(ReviewQueue.MappingHeader, mappingRows.result()),
      ManifestFile -> (manifest.render(indent = 2) + "\n")
    ).map { (name, text) =>
      val p = dir.resolve(name)
      if params.replaceReviewQueueOf.isEmpty then
        Files.writeString(p, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)
      else
        // Replacement (the caller checked the replaced queue's run ID): written beside the
        // target, then moved over it atomically.
        val tmp = dir.resolve(s".$name.tmp")
        Files.writeString(
          tmp,
          text,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING
        )
        Files.move(
          tmp,
          p,
          java.nio.file.StandardCopyOption.REPLACE_EXISTING,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE
        )
      p
    }
    ReviewQueueSummary(selected.size, strata, notFound, files)
