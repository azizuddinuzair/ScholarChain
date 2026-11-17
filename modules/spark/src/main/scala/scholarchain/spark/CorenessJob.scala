package scholarchain.spark

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

/** Job 8: coreness (k-core index) per researcher and window by the iterative neighbour h-index
  * ([[Coreness]]), run once per window on that window's coauthor edges (unweighted, distinct
  * coauthors). A researcher without coauthors in the window has coreness 0.
  *
  * Output: `windowId`, `researcherId`, `coreness` for every researcher with a work in the window.
  */
object CorenessJob:

  def run(
      coauthor: CoauthorResult,
      breadth: DataFrame,
      settings: GraphSettings,
      ledger: RunLedger
  ): DataFrame =
    val cfg = settings.spark
    val perWindow = settings.windows.map(WindowSpec.of).map { w =>
      val vertices =
        breadth.where(col("windowId") === lit(w.windowId)).select(col("researcherId").as("id"))
      val edges = coauthor.edges
        .where(col("windowId") === lit(w.windowId))
        .select(col("researcherA").as("src"), col("researcherB").as("dst"))
      val r = Coreness.run(vertices, edges, cfg.iterations.kCore, cfg.checkpointInterval)
      ledger.count(s"corenessIterations.${w.windowId}", r.iterations.toLong)
      r.changes.zipWithIndex
        .foreach((n, i) => ledger.count(f"corenessChanges.${w.windowId}.iteration${i + 1}%03d", n))
      ledger.invariant(
        s"corenessConverged.${w.windowId}",
        r.converged,
        s"coreness ${if r.converged then "converged" else "did NOT converge"} after " +
          s"${r.iterations} iterations (cap ${cfg.iterations.kCore}); estimates are upper bounds " +
          "when not converged"
      )
      (
        r.cores
          .select(lit(w.windowId).as("windowId"), col("id").as("researcherId"), col("coreness")),
        r
      )
    }
    val cores = GraphColumns.materialize(perWindow.map(_._1).reduce(_ union _))
    // Each window's final estimate table is now copied into `cores`: release its blocks.
    perWindow.foreach(_._2.release())
    val stats = cores
      .groupBy("windowId")
      .agg(max("coreness").as("maxCore"))
      .collect()
      .map(r => r.getString(0) -> r.getInt(1).toLong)
      .toMap
    settings.windows
      .map(WindowSpec.of)
      .foreach(w => ledger.count(s"maxCoreness.${w.windowId}", stats.getOrElse(w.windowId, 0L)))
    cores
