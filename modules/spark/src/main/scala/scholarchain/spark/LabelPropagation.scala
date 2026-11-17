package scholarchain.spark

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

/** Result of a label-propagation run.
  *
  * @param labels
  *   (`id`, `label`) for every input vertex. A vertex without edges keeps its own ID as label.
  * @param iterations
  *   iterations run (the last one is the one with zero changes when `converged`).
  * @param converged
  *   true when an iteration changed no label; false when the iteration cap was reached first (the
  *   labels are then the ones of the last iteration, and the caller records a failed invariant).
  * @param changes
  *   number of vertices whose label changed, per iteration, in order.
  * @param retained
  *   the cut that `labels` reads from (the last iteration's table). The caller calls [[release]]
  *   once it has materialized `labels` elsewhere.
  */
final case class LabelPropagationResult(
    labels: DataFrame,
    iterations: Int,
    converged: Boolean,
    changes: Vector[Long],
    retained: Vector[Cut] = Vector.empty
):
  def release(): Unit = retained.foreach(_.release())

/** Synchronous label propagation weighted by `weight` (the coauthor edge's
  * `jointPublicationCount`).
  *
  * Every vertex starts with its own ID as label. In each iteration every vertex, at the same time,
  * takes the label with the largest total vote weight among
  *   - each neighbour's current label, with the weight of the edge to that neighbour, and
  *   - its own current label, with a weight equal to the largest weight of its own edges (a
  *     self-vote),
  * ties going to the smallest label (`String` order). Iteration stops at the first iteration with
  * zero changes, or at `maxIterations`.
  *
  * Why the self-vote: plain synchronous propagation (neighbour votes only) never converges on a
  * pair of researchers joined by one edge (the two swap labels every iteration), and the coauthor
  * graph has thousands of two-researcher components. With the self-vote a vertex changes label only
  * when another label at least matches its own strongest tie, and ties go to the smallest label, so
  * a pair settles on its smaller ID in one iteration. Synchronous updates can still oscillate on
  * other structures; that is reported (non-convergence), never silent.
  *
  * Checkpointing: the label table is cut from its lineage every iteration (local checkpoint), and
  * reliably checkpointed to the configured checkpoint directory every `checkpointInterval`
  * iterations. Only the per-iteration change count reaches the driver.
  */
object LabelPropagation:

  /** @param vertices
    *   string column `id` (distinct).
    * @param edges
    *   `src`, `dst` (strings, each undirected edge once, no self-loops) and `weight` (long >= 1).
    */
  def run(
      vertices: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      checkpointInterval: Int
  ): LabelPropagationResult =
    require(maxIterations >= 1, "maxIterations must be >= 1")
    require(checkpointInterval >= 1, "checkpointInterval must be >= 1")
    val adjacencyCut = Cut.local(
      edges
        .select(col("src").as("id"), col("dst").as("nbr"), col("weight").cast("long").as("w"))
        .union(edges.select(col("dst").as("id"), col("src").as("nbr"), col("weight").cast("long")))
    )
    val adjacency = adjacencyCut.df
    val selfWeightCut = Cut.local(adjacency.groupBy("id").agg(max("w").as("w")))
    val selfWeight = selfWeightCut.df
    var labelsCut = Cut.local(vertices.select(col("id"), col("id").as("label")))
    var iterations = 0
    var converged = false
    val changes = Vector.newBuilder[Long]
    while !converged && iterations < maxIterations do
      iterations += 1
      val labels = labelsCut.df.select("id", "label")
      val neighbourVotes = adjacency
        .join(labels.select(col("id").as("nbr"), col("label")), "nbr")
        .select(col("id"), col("label"), col("w"))
      val selfVotes = selfWeight.join(labels, "id").select(col("id"), col("label"), col("w"))
      // Largest total weight first, then smallest label: the minimum of (-total, label).
      val chosen = neighbourVotes
        .union(selfVotes)
        .groupBy("id", "label")
        .agg(sum("w").as("total"))
        .groupBy("id")
        .agg(min(struct((-col("total")).as("negTotal"), col("label"))).as("best"))
        .select(col("id"), col("best.label").as("newLabel"))
      val stepped = labels
        .join(chosen, Seq("id"), "left")
        .select(
          col("id"),
          coalesce(col("newLabel"), col("label")).as("label"),
          (col("newLabel").isNotNull && col("newLabel") =!= col("label")).as("changed")
        )
      val next = Cut.step(stepped, iterations, checkpointInterval)
      val changed = next.df.where(col("changed")).count()
      changes += changed
      converged = changed == 0L
      // The previous iteration's table is no longer read: release its blocks now.
      labelsCut.release()
      labelsCut = next
    adjacencyCut.release()
    selfWeightCut.release()
    LabelPropagationResult(
      labelsCut.df.select("id", "label"),
      iterations,
      converged,
      changes.result(),
      Vector(labelsCut)
    )
