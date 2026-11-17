package scholarchain.spark

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.StringType

/** Result of a multi-source bounded breadth-first search.
  *
  * @param visited
  *   (`source`, `node`, `dist`, `parent`): every node reached from each source within the depth
  *   bound, with its hop distance and its BFS-tree parent (null for the source itself, `dist` 0).
  * @param depthRun
  *   frontier expansions run (<= the depth bound).
  * @param exhausted
  *   true when the search stopped because every frontier was empty before the bound: each source's
  *   whole component was reached, so nothing is truncated.
  * @param retained
  *   the cut that `visited` reads from; the caller calls [[release]] when it no longer reads
  *   `visited` (or anything lazily derived from it).
  */
final case class BfsResult(
    visited: DataFrame,
    depthRun: Int,
    exhausted: Boolean,
    retained: Vector[Cut] = Vector.empty
):
  def release(): Unit = retained.foreach(_.release())

/** Bounded BFS by iterative frontier joins over an undirected adjacency, from many sources at once.
  * Hops are unweighted. A node first reached at depth d gets the smallest ID among its neighbours
  * at depth d - 1 as parent, so the BFS tree, and every path read from it, is deterministic.
  *
  * The visited set holds at most (sources x reached nodes) rows and stays distributed; each
  * expansion is cut from its lineage (local checkpoint, reliable every `checkpointInterval`).
  */
object BoundedBfs:

  /** @param adjacency
    *   (`id`, `nbr`): both directions of every undirected edge.
    * @param sources
    *   one string column `source` (distinct).
    */
  def run(
      adjacency: DataFrame,
      sources: DataFrame,
      maxDepth: Int,
      checkpointInterval: Int
  ): BfsResult =
    require(maxDepth >= 1, "maxDepth must be >= 1")
    require(checkpointInterval >= 1, "checkpointInterval must be >= 1")
    var visitedCut = Cut.local(
      sources
        .select(
          col("source"),
          col("source").as("node"),
          lit(0).as("dist"),
          lit(null).cast(StringType).as("parent")
        )
    )
    var frontierCut = visitedCut
    var depth = 0
    var exhausted = false
    while !exhausted && depth < maxDepth do
      depth += 1
      val visited = visitedCut.df
      val reached = frontierCut.df
        .select(col("source"), col("node").as("parent"))
        .join(adjacency, col("parent") === col("id"))
        .select(col("source"), col("nbr").as("node"), col("parent"))
        .join(visited.select("source", "node"), Seq("source", "node"), "left_anti")
        .groupBy("source", "node")
        .agg(min("parent").as("parent"))
        .select(col("source"), col("node"), lit(depth).as("dist"), col("parent"))
      val next = Cut.step(reached, depth, checkpointInterval)
      if next.df.isEmpty then
        exhausted = true
        next.release()
      else
        val grown = Cut.step(visited.union(next.df), depth, checkpointInterval)
        // The previous visited set and frontier are no longer read: release their blocks (the
        // first frontier is the initial visited set itself).
        frontierCut.releaseExcept(visitedCut)
        visitedCut.release()
        visitedCut = grown
        frontierCut = next
    // A search that used the whole depth may still have stopped exactly at the edge of every
    // component; one more probe tells (it is not added to the visited set).
    if !exhausted then
      exhausted = frontierCut.df
        .select(col("source"), col("node").as("parent"))
        .join(adjacency, col("parent") === col("id"))
        .select(col("source"), col("nbr").as("node"))
        .join(visitedCut.df.select("source", "node"), Seq("source", "node"), "left_anti")
        .isEmpty
    frontierCut.releaseExcept(visitedCut)
    BfsResult(visitedCut.df, depth, exhausted, Vector(visitedCut))
