package scholarchain.entityresolutionllm.runner

import scholarchain.core.model.{MatchEntityKind, MatchOutcome, MatchPath}

/** Plain-text run summary tables (printed by the runner). */
object Report:

  private val Outcomes = MatchOutcome.values.toVector
  private val Paths = MatchPath.values.toVector

  private def pad(s: String, n: Int) = s + " " * math.max(0, n - s.length)
  private def lpad(s: String, n: Int) = " " * math.max(0, n - s.length) + s

  def table(c: RunCounts, kind: MatchEntityKind): String =
    val mine = RunCounts(c.byKey.filter(_._1._2 == kind), Map.empty, Map.empty, 0, 0)
    val cell = mine.by(e => (e._3, e._4))
    val header =
      pad("match path", 28) + Outcomes.map(o => lpad(o.toString, 12)).mkString + lpad("total", 12)
    val rows = Paths.map { p =>
      val vs = Outcomes.map(o => cell.getOrElse((p, o), 0L))
      pad(p.toString, 28) + vs.map(v => lpad(v.toString, 12)).mkString + lpad(vs.sum.toString, 12)
    }
    val totals = Outcomes.map(o => mine.by(_._4).getOrElse(o, 0L))
    val stages = mine.by(_._1).toVector.sorted.map((s, n) => s"$s=$n").mkString(", ")
    (Vector(
      s"$kind pairs (by input stage: $stages; LLM-eligible: ${c.llmEligible.getOrElse(kind, 0L)})",
      header
    ) ++
      rows :+ (pad("total", 28) + totals.map(v => lpad(v.toString, 12)).mkString +
        lpad(totals.sum.toString, 12))).mkString("\n")

  def summary(s: RunSummary): String =
    val c = s.counts
    val queue = s.reviewQueue.fold("review queue: not requested") { q =>
      val strata = q.strata
        .map((st, pop, n) => f"  ${st.name}%-58s population=$pop%-9d sampled=$n")
        .mkString("\n")
      s"review queue: ${q.rows} rows, records not found: ${q.recordsNotFound}\n$strata\nfiles: " +
        q.files.mkString(", ")
    }
    Vector(
      s"ER run: ${s.erRunId}",
      s"input run: ${s.inputRunId}",
      s"output: ${s.outDir}",
      s"input candidates: ${c.inputRecords.toVector.sorted.map((k, v) => s"$k=$v").mkString(", ")}",
      s"J06 pairs already decided from J04 (skipped): ${c.overlapSkipped}; feature mismatches: ${c.overlapFeatureMismatches}",
      s"decisions written: ${c.total}; LLM calls: 0",
      table(c, MatchEntityKind.RESEARCHER),
      table(c, MatchEntityKind.WORK),
      queue
    ).mkString("\n")
