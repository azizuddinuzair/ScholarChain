package scholarchain.spark

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

/** Result of a coreness run.
  *
  * @param cores
  *   (`id`, `coreness`) for every input vertex (0 for a vertex without edges).
  * @param iterations
  *   iterations run.
  * @param converged
  *   true when an iteration lowered no estimate; false when the cap was reached first (estimates
  *   are then upper bounds of the coreness, and the caller records a failed invariant).
  * @param changes
  *   vertices whose estimate dropped, per iteration.
  * @param retained
  *   the cut that `cores` reads from; the caller calls [[release]] after materializing `cores`.
  */
final case class CorenessResult(
    cores: DataFrame,
    iterations: Int,
    converged: Boolean,
    changes: Vector[Long],
    retained: Vector[Cut] = Vector.empty
):
  def release(): Unit = retained.foreach(_.release())

/** k-core decomposition (coreness of every vertex) by the iterative neighbour h-index (Montresor,
  * De Pellegrini, and Miorandi, "Distributed k-Core Decomposition", 2013; Lü et al., "The H-index
  * of a network node and its relation to degree and coreness", 2016).
  *
  * Each vertex starts with its degree (distinct neighbours). In each iteration, synchronously,
  * `core(v) = min(core(v), h(v))`, where `h(v)` is the h-index of the current estimates of v's
  * neighbours: the largest h such that at least h neighbours have an estimate >= h. Estimates never
  * increase; at a fixed point every estimate equals the coreness. Checkpointing as in
  * [[LabelPropagation]].
  */
object Coreness:

  /** @param vertices
    *   string column `id` (distinct).
    * @param edges
    *   `src`, `dst` (each undirected edge once, no self-loops).
    */
  def run(
      vertices: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      checkpointInterval: Int
  ): CorenessResult =
    require(maxIterations >= 1, "maxIterations must be >= 1")
    require(checkpointInterval >= 1, "checkpointInterval must be >= 1")
    val adjacencyCut = Cut.local(
      edges
        .select(col("src").as("id"), col("dst").as("nbr"))
        .union(edges.select(col("dst").as("id"), col("src").as("nbr")))
        .distinct()
    )
    val adjacency = adjacencyCut.df
    val degree = adjacency.groupBy("id").agg(count(lit(1)).cast("int").as("deg"))
    var coresCut = Cut.local(
      vertices
        .select("id")
        .join(degree, Seq("id"), "left")
        .select(col("id"), coalesce(col("deg"), lit(0)).as("coreness"))
    )
    var iterations = 0
    var converged = false
    val changes = Vector.newBuilder[Long]
    while !converged && iterations < maxIterations do
      iterations += 1
      val cores = coresCut.df.select("id", "coreness")
      val sortedNeighbourCores = adjacency
        .join(cores.select(col("id").as("nbr"), col("coreness").as("nc")), "nbr")
        .groupBy("id")
        .agg(sort_array(collect_list(col("nc")), asc = false).as("nc"))
      // h-index of a descending array: the number of 1-based positions i with nc[i] >= i.
      val hIndex = size(
        filter(sequence(lit(1), size(col("nc"))), i => element_at(col("nc"), i) >= i)
      )
      val stepped = cores
        .join(sortedNeighbourCores, Seq("id"), "left")
        .select(
          col("id"),
          when(col("nc").isNull, col("coreness"))
            .otherwise(least(col("coreness"), hIndex))
            .as("next"),
          col("coreness").as("previous")
        )
        .select(
          col("id"),
          col("next").as("coreness"),
          (col("next") < col("previous")).as("changed")
        )
      val next = Cut.step(stepped, iterations, checkpointInterval)
      val changed = next.df.where(col("changed")).count()
      changes += changed
      converged = changed == 0L
      coresCut.release()
      coresCut = next
    adjacencyCut.release()
    CorenessResult(
      coresCut.df.select("id", "coreness"),
      iterations,
      converged,
      changes.result(),
      Vector(coresCut)
    )
