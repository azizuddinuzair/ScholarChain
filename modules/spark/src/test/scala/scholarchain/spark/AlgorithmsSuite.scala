package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.types.*

import scholarchain.core.model.{DistanceCount, PathSelection}

/** Jobs 5 to 8 algorithms on small known graphs: label propagation, coreness (neighbour h-index),
  * bounded multi-source BFS, the benchmark pair admission rule, and the distance statistics. Every
  * expected value is worked out by hand in the test's comment.
  */
class AlgorithmsSuite extends SparkSuite:
  private def spark = SparkTestSession.spark

  private def vertices(ids: Seq[String]): DataFrame =
    spark.createDataFrame(
      spark.sparkContext.parallelize(ids.map(Row(_)), 2),
      StructType(Seq(StructField("id", StringType, nullable = false)))
    )

  private def weighted(edges: Seq[(String, String, Long)]): DataFrame =
    spark.createDataFrame(
      spark.sparkContext.parallelize(edges.map((a, b, w) => Row(a, b, w)), 2),
      StructType(
        Seq(
          StructField("src", StringType, nullable = false),
          StructField("dst", StringType, nullable = false),
          StructField("weight", LongType, nullable = false)
        )
      )
    )

  private def adjacency(edges: Seq[(String, String)]): DataFrame =
    spark.createDataFrame(
      spark.sparkContext.parallelize(edges.flatMap((a, b) => Seq(Row(a, b), Row(b, a))), 2),
      StructType(
        Seq(
          StructField("id", StringType, nullable = false),
          StructField("nbr", StringType, nullable = false)
        )
      )
    )

  private def labels(r: LabelPropagationResult): Map[String, String] =
    r.labels.collect().map(x => x.getString(0) -> x.getString(1)).toMap

  // ---- Label propagation ------------------------------------------------------------------------

  test("label propagation: a weighted pair settles on its smaller ID in one iteration") {
    // Plain synchronous LPA would swap a and b forever. With the self-vote (weight 3 = the largest
    // incident weight) each side sees a tie {own: 3, other: 3} and takes the smaller label "a".
    val r = LabelPropagation.run(vertices(Seq("a", "b", "z")), weighted(Seq(("b", "a", 3L))), 10, 2)
    assert(r.converged)
    assertEquals(r.iterations, 2)
    assertEquals(r.changes, Vector(1L, 0L))
    assertEquals(labels(r), Map("a" -> "a", "b" -> "a", "z" -> "z"))
  }

  test("label propagation: two heavy triangles joined by a light bridge stay two communities") {
    // Iteration 1: a, b, c each see {a, b, c} at weight 5 (c also sees x at 1) -> "a"; x, y, z ->
    // "x". Iteration 2: c sees a at 15 against x at 1, x likewise: no change.
    val edges = Seq(
      ("a", "b", 5L),
      ("a", "c", 5L),
      ("b", "c", 5L),
      ("x", "y", 5L),
      ("x", "z", 5L),
      ("y", "z", 5L),
      ("c", "x", 1L)
    )
    val r =
      LabelPropagation.run(vertices(Seq("a", "b", "c", "x", "y", "z")), weighted(edges), 10, 1)
    assert(r.converged)
    assertEquals(r.changes, Vector(4L, 0L))
    assertEquals(
      labels(r),
      Map("a" -> "a", "b" -> "a", "c" -> "a", "x" -> "x", "y" -> "x", "z" -> "x")
    )
  }

  test("label propagation: the heavier side wins a vote; reaching the cap is not converged") {
    // Edges x-y 3, m-x 2, m-y 2, m-a 1. Iteration 1: m sees {m: 2 (self), a: 1, x: 2, y: 2} ->
    // tie -> "m"; x sees {x: 3, y: 3, m: 2} -> "x"; y -> "x"; a sees {a: 1, m: 1} -> "a".
    // Iteration 2: m sees {m: 2, a: 1, x: 2 + 2} -> "x" (weight beats the smaller ID "a"); a sees
    // {a: 1, m: 1} -> "a". Iteration 3: m sees {x: 6, a: 1}; a sees {a: 1, x: 1} -> "a". Stable.
    val edges = Seq(("x", "y", 3L), ("m", "x", 2L), ("m", "y", 2L), ("m", "a", 1L))
    val r = LabelPropagation.run(vertices(Seq("a", "m", "x", "y")), weighted(edges), 10, 3)
    assert(r.converged)
    assertEquals(r.changes, Vector(1L, 1L, 0L))
    assertEquals(labels(r), Map("a" -> "a", "m" -> "x", "x" -> "x", "y" -> "x"))
    val capped = LabelPropagation.run(vertices(Seq("a", "b")), weighted(Seq(("a", "b", 1L))), 1, 1)
    assertEquals(capped.iterations, 1)
    assert(!capped.converged)
    assertEquals(capped.changes, Vector(1L))
  }

  // ---- Coreness ---------------------------------------------------------------------------------

  test("coreness: a 4-clique with a tail and an isolated vertex, by neighbour h-index") {
    // Degrees a3 b3 c3 d4 e2 f1 g0. Iteration 1: d: h([3,3,3,2]) = 3; e: h([4,1]) = 1. Iteration 2:
    // no change. Cores: clique 3, tail 1, isolated 0.
    val edges = Seq(("a", "b"), ("a", "c"), ("a", "d"), ("b", "c"), ("b", "d"), ("c", "d"))
      .map((x, y) => (x, y, 1L)) ++ Seq(("d", "e", 1L), ("e", "f", 1L))
    val r = Coreness.run(vertices(Seq("a", "b", "c", "d", "e", "f", "g")), weighted(edges), 10, 2)
    assert(r.converged)
    assertEquals(r.changes, Vector(2L, 0L))
    assertEquals(
      r.cores.collect().map(x => x.getString(0) -> x.getInt(1)).toMap,
      Map("a" -> 3, "b" -> 3, "c" -> 3, "d" -> 3, "e" -> 1, "f" -> 1, "g" -> 0)
    )
    val capped =
      Coreness.run(vertices(Seq("a", "b", "c", "d", "e", "f", "g")), weighted(edges), 1, 1)
    assert(!capped.converged)
    assertEquals(capped.iterations, 1)
  }

  test("coreness of a star is 1 everywhere: the hub drops from its degree 5 to 1") {
    // Hub h with 5 leaves: degree 5, leaves 1. Iteration 1: h = min(5, h([1,1,1,1,1])) = 1.
    val edges = (1 to 5).map(i => ("h", s"l$i", 1L))
    val r = Coreness.run(vertices("h" +: (1 to 5).map(i => s"l$i")), weighted(edges), 10, 2)
    assertEquals(r.cores.collect().map(_.getInt(1)).toSet, Set(1))
    assertEquals(r.changes, Vector(1L, 0L))
  }

  // ---- Bounded BFS ------------------------------------------------------------------------------

  private val bfsEdges = Seq(
    ("v0", "v1"),
    ("v1", "v2"),
    ("v2", "v3"),
    ("v3", "v4"),
    ("s", "b"),
    ("s", "a"),
    ("b", "t"),
    ("a", "t")
  )

  private def bfs(depth: Int) =
    val sources = spark.createDataFrame(
      spark.sparkContext.parallelize(Seq(Row("v0"), Row("s")), 1),
      StructType(Seq(StructField("source", StringType, nullable = false)))
    )
    val r = BoundedBfs.run(adjacency(bfsEdges), sources, depth, 2)
    val visited = r.visited
      .collect()
      .map(x => (x.getString(0), x.getString(1)) -> (x.getInt(2), Option(x.getString(3))))
      .toMap
    (r, visited)

  test("bounded BFS: distances, smallest-ID parents, and the depth bound") {
    val (r, visited) = bfs(2)
    assertEquals(
      visited,
      Map(
        ("v0", "v0") -> (0, None),
        ("v0", "v1") -> (1, Some("v0")),
        ("v0", "v2") -> (2, Some("v1")),
        ("s", "s") -> (0, None),
        ("s", "a") -> (1, Some("s")),
        ("s", "b") -> (1, Some("s")),
        // t is reached from a and from b at depth 1: the smaller ID "a" is its parent.
        ("s", "t") -> (2, Some("a"))
      )
    )
    // v3 is beyond the bound: not visited, and the search is not exhausted.
    assert(!r.exhausted)
    assertEquals(r.depthRun, 2)
  }

  test("bounded BFS: a bound beyond every component exhausts the frontier") {
    val (r, visited) = bfs(10)
    assert(r.exhausted)
    assertEquals(visited(("v0", "v4")), (4, Some("v3")))
    assertEquals(visited.keySet.count(_._1 == "v0"), 5)
    assertEquals(visited.keySet.count(_._1 == "s"), 4)
    // Exactly at the edge: depth 4 reaches v4 and nothing remains, so the probe says exhausted.
    val (atEdge, _) = bfs(4)
    assert(atEdge.exhausted)
  }

  // ---- Benchmark pair admission and distance statistics -----------------------------------------

  test("benchmark pairs: rules merge, canonical order, self-pairs dropped, source cap applied") {
    val (admitted, dropped) = PathsJob.admit(
      topK = Seq(("b", "a"), ("e", "e")),
      random = Seq(("c", "d"), ("a", "b")),
      explicit = Seq(("a", "b"), ("x", "y")),
      maxSources = 2
    )
    // (a, b) is chosen by all three rules; explicit pairs come first, then top-K, then random.
    assertEquals(
      admitted,
      Vector(
        PathsJob.BenchmarkPair(
          "a",
          "b",
          Set(PathSelection.TOP_K, PathSelection.RANDOM, PathSelection.EXPLICIT)
        ),
        PathsJob.BenchmarkPair("x", "y", Set(PathSelection.EXPLICIT))
      )
    )
    // (c, d) would add a third source.
    assertEquals(dropped, 1)
  }

  test("distance statistics: mean over reached pairs and the 90th-percentile effective diameter") {
    // 4 pairs at 1, 5 at 2, 1 at 3: mean (4 + 10 + 3) / 10 = 1.7; cumulative 4, 9, 10 -> 9 >= 90%
    // of 10 at distance 2.
    val (mean, p90) =
      PathsJob.statistics(Vector(DistanceCount(1, 4), DistanceCount(2, 5), DistanceCount(3, 1)))
    assertEqualsDouble(mean.get, 1.7, 1e-12)
    assertEquals(p90, Some(2))
    // 1 at 1, 9 at 4: 10% at 1, so the 90% point is 4.
    assertEquals(PathsJob.statistics(Vector(DistanceCount(1, 1), DistanceCount(4, 9)))._2, Some(4))
    assertEquals(PathsJob.statistics(Vector.empty), (None, None))
  }
