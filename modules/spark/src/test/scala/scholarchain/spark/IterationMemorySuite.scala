package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.types.*

/** Phase 6 step 4 inspection: iterative loops must not keep every iteration's local checkpoint in
  * executor block storage. Before the fix each iteration's `localCheckpoint` stayed persisted until
  * driver GC ran the ContextCleaner, so a run kept (iterations + loop-invariant tables) persisted
  * RDDs per window. After a run, only the cut that the result reads from may remain, and
  * `release()` frees that too.
  *
  * Graph: the path a - b - c - d - e - f (unit weights). Hand-worked iteration counts:
  *   - coreness: degrees 1,2,2,2,2,1; iteration 1 lowers b and e to 1 (neighbour h-index of [2,1]
  *     is 1), iteration 2 lowers c and d, iteration 3 changes nothing: 3 iterations, all 1.
  *   - BFS from a: depths 1..5 reach b..f, depth 6 finds an empty frontier: 6 expansions.
  *   - label propagation: iteration 1 alone changes b..f (each takes the smallest of the tied
  *     labels), so at least 2 iterations; components: at least 2 rounds (the last one unchanged).
  */
class IterationMemorySuite extends SparkSuite:
  private def spark = SparkTestSession.spark

  private val path = Seq("a", "b", "c", "d", "e", "f")
  private val pathEdges = path.zip(path.tail)

  private def vertices: DataFrame =
    spark.createDataFrame(
      spark.sparkContext.parallelize(path.map(Row(_)), 2),
      StructType(Seq(StructField("id", StringType, nullable = false)))
    )

  private def weightedEdges: DataFrame =
    spark.createDataFrame(
      spark.sparkContext.parallelize(pathEdges.map((a, b) => Row(a, b, 1L)), 2),
      StructType(
        Seq(
          StructField("src", StringType, nullable = false),
          StructField("dst", StringType, nullable = false),
          StructField("weight", LongType, nullable = false)
        )
      )
    )

  private def edges: DataFrame = weightedEdges.select("src", "dst")

  private def adjacency: DataFrame =
    spark.createDataFrame(
      spark.sparkContext.parallelize(pathEdges.flatMap((a, b) => Seq(Row(a, b), Row(b, a))), 2),
      StructType(
        Seq(
          StructField("id", StringType, nullable = false),
          StructField("nbr", StringType, nullable = false)
        )
      )
    )

  private def persisted: Set[Int] = spark.sparkContext.getPersistentRDDs.keySet.toSet

  /** Runs `body` and checks that afterwards at most one new persisted RDD remains, that it belongs
    * to the result's retained cut, and that `release()` frees it.
    */
  private def assertBounded[R](body: => R)(retained: R => Vector[Cut], release: R => Unit): R =
    val before = persisted
    val r = body
    val leftover = persisted -- before
    val retainedIds = retained(r).flatMap(_.persistedRddIds).toSet
    assert(
      leftover.size <= 1,
      s"expected at most the result's cut to stay persisted, found ${leftover.size}: $leftover"
    )
    assert(leftover.subsetOf(retainedIds), s"leftover $leftover not in retained $retainedIds")
    release(r)
    assertEquals(persisted -- before, Set.empty[Int])
    r

  test("label propagation releases every earlier iteration and its loop-invariant tables") {
    for interval <- Seq(100, 2) do
      val r = assertBounded(LabelPropagation.run(vertices, weightedEdges, 20, interval))(
        _.retained,
        _.release()
      )
      assert(r.converged)
      assert(r.iterations >= 2, s"iterations ${r.iterations}")
  }

  test("label propagation result is still readable before release") {
    val r = LabelPropagation.run(vertices, weightedEdges, 20, 100)
    // Reading the labels after the loop released earlier iterations must not fail.
    assertEquals(r.labels.count(), 6L)
    r.release()
  }

  test("connected components releases every earlier round") {
    val before = persisted
    val r = ConnectedComponents.run(vertices, edges, 50, 100)
    assert(r.converged)
    assert(r.iterations >= 2, s"iterations ${r.iterations}")
    assert((persisted -- before).size <= 1, s"leftover ${persisted -- before}")
    // The lazy labels still read the retained final edge set.
    assertEquals(r.labels.collect().map(_.getString(1)).toSet, Set("a"))
    r.release()
    assertEquals(persisted -- before, Set.empty[Int])
  }

  test("coreness releases every earlier iteration and its adjacency") {
    val r = assertBounded(Coreness.run(vertices, edges, 100, 100))(_.retained, _.release())
    assertEquals(r.iterations, 3)
    assertEquals(r.changes, Vector(2L, 2L, 0L))
    // Released inside assertBounded; a fresh run checks the values.
    val again = Coreness.run(vertices, edges, 100, 100)
    assertEquals(
      again.cores.collect().map(x => x.getString(0) -> x.getInt(1)).toMap.values.toSet,
      Set(1)
    )
    again.release()
  }

  test("bounded BFS releases every earlier frontier and visited set") {
    val sources = spark.createDataFrame(
      spark.sparkContext.parallelize(Seq(Row("a")), 1),
      StructType(Seq(StructField("source", StringType, nullable = false)))
    )
    val before = persisted
    val r = BoundedBfs.run(adjacency, sources, 10, 100)
    assertEquals(r.depthRun, 6)
    assert(r.exhausted)
    assert((persisted -- before).size <= 1, s"leftover ${persisted -- before}")
    assertEquals(
      r.visited.collect().map(x => x.getString(1) -> x.getInt(2)).toMap,
      path.zipWithIndex.toMap
    )
    r.release()
    assertEquals(persisted -- before, Set.empty[Int])
  }
