package scholarchain.spark

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

/** Result of a connected-components run.
  *
  * @param labels
  *   (`id`, `label`) for every input vertex: `label` is the smallest vertex ID in the vertex's
  *   component (under Spark's binary string order, which equals `String.compareTo` for the ASCII
  *   stable-ID alphabet). A vertex without edges is its own label.
  * @param iterations
  *   rounds run (one round = one large-star step and one small-star step).
  * @param converged
  *   false when the iteration cap was reached with the edge set still changing. The labels are then
  *   not final (each vertex gets the smallest label it currently points to); the caller records a
  *   failed invariant.
  * @param retained
  *   the cut that `labels` reads from (the final edge set); `labels` is lazy, so the caller calls
  *   [[release]] only after it has materialized what it derives from `labels`.
  */
final case class ComponentsResult(
    labels: DataFrame,
    iterations: Int,
    converged: Boolean,
    retained: Vector[Cut] = Vector.empty
):
  def release(): Unit = retained.foreach(_.release())

/** Connected components by alternating large-star and small-star (Kiveris et al., "Connected
  * Components in MapReduce and Beyond", SoCC 2014). Every step is a distributed DataFrame
  * transformation; only the convergence test (two `isEmpty` checks) reaches the driver.
  *
  * Edges are kept oriented from the larger to the smaller vertex ID (`src > dst`). At convergence
  * every component is a star centred on its smallest vertex, so each non-root vertex has exactly
  * one edge, pointing at the root.
  *
  * Checkpointing: the edge set is checkpointed reliably (eagerly, to the SparkContext checkpoint
  * directory) every `checkpointInterval` rounds; the rounds in between are local checkpoints, so
  * every round's plan starts from materialized data and the driver never plans a geometrically
  * growing tree.
  */
object ConnectedComponents:

  /** @param vertices
    *   a DataFrame with a string column `id` (distinct).
    * @param edges
    *   a DataFrame with string columns `src` and `dst` (any orientation, duplicates and self-loops
    *   allowed; they are normalized away).
    */
  def run(
      vertices: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      checkpointInterval: Int
  ): ComponentsResult =
    require(maxIterations >= 1, "maxIterations must be >= 1")
    require(checkpointInterval >= 1, "checkpointInterval must be >= 1")
    var currentCut = Cut.local(
      edges
        .select(greatest(col("src"), col("dst")).as("src"), least(col("src"), col("dst")).as("dst"))
        .where(col("src") =!= col("dst"))
        .distinct()
    )
    var iterations = 0
    var converged = false
    while !converged && iterations < maxIterations do
      iterations += 1
      val current = currentCut.df
      val stepped = smallStar(largeStar(current))
      // Every round is cut from its lineage: one round references the previous edge set about 16
      // times (unions, joins, and the convergence test), so an uncut plan grows geometrically and
      // the driver runs out of heap planning it. Rounds between reliable checkpoints use a local
      // checkpoint (executor block storage); every checkpointInterval-th round is a reliable
      // checkpoint to the configured checkpoint directory.
      // The previous round's edge set is released once the convergence test has read it.
      val next = Cut.step(stepped, iterations, checkpointInterval)
      converged = next.df.except(current).isEmpty && current.except(next.df).isEmpty
      currentCut.release()
      currentCut = next
    val pointers = currentCut.df.groupBy("src").agg(min("dst").as("root"))
    val labels = vertices
      .select(col("id"))
      .join(pointers, col("id") === col("src"), "left")
      .select(col("id"), coalesce(col("root"), col("id")).as("label"))
    ComponentsResult(labels, iterations, converged, Vector(currentCut))

  /** Large-star: for every vertex u, connect each strictly larger neighbour v to m(u), the smallest
    * of u and its neighbours.
    */
  private def largeStar(e: DataFrame): DataFrame =
    val both = e
      .select(col("src").as("u"), col("dst").as("v"))
      .union(e.select(col("dst").as("u"), col("src").as("v")))
    val mins = both
      .groupBy("u")
      .agg(min("v").as("mv"))
      .select(col("u"), least(col("u"), col("mv")).as("m"))
    both
      .join(mins, "u")
      .where(col("v") > col("u"))
      .select(col("v").as("src"), col("m").as("dst"))
      .distinct()

  /** Small-star: for every vertex u, connect u and each smaller neighbour to m(u), the smallest of
    * u and its smaller neighbours. Self-loops are dropped.
    */
  private def smallStar(e: DataFrame): DataFrame =
    val oriented =
      e.select(greatest(col("src"), col("dst")).as("u"), least(col("src"), col("dst")).as("v"))
    val mins = oriented
      .groupBy("u")
      .agg(min("v").as("mv"))
      .select(col("u"), least(col("u"), col("mv")).as("m"))
    oriented
      .join(mins, "u")
      .select(col("v").as("src"), col("m").as("dst"))
      .union(mins.select(col("u").as("src"), col("m").as("dst")))
      .where(col("src") =!= col("dst"))
      .distinct()
