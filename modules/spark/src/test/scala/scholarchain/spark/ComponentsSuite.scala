package scholarchain.spark

import org.apache.spark.sql.Row
import org.apache.spark.sql.types.*

import scholarchain.core.ids.ComponentId
import scholarchain.core.model.*

import GraphFixture.*
import FixtureRun.{counter, lbl, table}

/** Job 4: the large-star/small-star algorithm on known graphs (against a driver-side union-find on
  * tiny test graphs), and connected components of the fixture per window.
  */
class ComponentsSuite extends SparkSuite:
  private def spark = SparkTestSession.spark

  private def run(
      vertices: Seq[String],
      edges: Seq[(String, String)],
      cap: Int = 50,
      interval: Int = 2
  ) =
    val v = spark.createDataFrame(
      spark.sparkContext.parallelize(vertices.map(Row(_)), 2),
      StructType(Seq(StructField("id", StringType, nullable = false)))
    )
    val e = spark.createDataFrame(
      spark.sparkContext.parallelize(edges.map((a, b) => Row(a, b)), 2),
      StructType(Seq(StructField("src", StringType), StructField("dst", StringType)))
    )
    val r = ConnectedComponents.run(v, e, cap, checkpointInterval = interval)
    (r.labels.collect().map(x => x.getString(0) -> x.getString(1)).toMap, r)

  /** Driver-side union-find reference (test graphs only). */
  private def reference(vertices: Seq[String], edges: Seq[(String, String)]): Map[String, String] =
    val parent = scala.collection.mutable.Map(vertices.map(v => v -> v)*)
    def find(x: String): String = if parent(x) == x then x
    else
      val r = find(parent(x))
      parent(x) = r
      r
    edges.foreach { (a, b) =>
      val (ra, rb) = (find(a), find(b))
      if ra != rb then if ra < rb then parent(rb) = ra else parent(ra) = rb
    }
    vertices.map(v => v -> find(v)).toMap

  test("a 40-vertex path is one component labelled by its smallest vertex") {
    val vs = (0 until 40).map(i => f"v$i%02d")
    // Edges listed in a scrambled direction and order, with a duplicate and a self-loop.
    val es = vs.sliding(2).map(p => (p(1), p(0))).toVector.reverse ++ Vector(
      ("v05", "v06"),
      ("v07", "v07")
    )
    val (labels, r) = run(vs, es)
    assert(r.converged)
    assertEquals(labels, vs.map(_ -> "v00").toMap)
  }

  test("disjoint parts, an isolated vertex, and seeded random graphs match union-find") {
    val (labels, r) =
      run(Seq("a", "b", "c", "d", "e", "z"), Seq(("b", "a"), ("c", "b"), ("e", "d")))
    assert(r.converged)
    assertEquals(
      labels,
      Map("a" -> "a", "b" -> "a", "c" -> "a", "d" -> "d", "e" -> "d", "z" -> "z")
    )
    val rnd = new scala.util.Random(20261116L)
    for _ <- 1 to 3 do
      val vs = (0 until 60).map(i => f"n$i%03d")
      val es = Vector.fill(45)((vs(rnd.nextInt(60)), vs(rnd.nextInt(60))))
      val (got, res) = run(vs, es)
      assert(res.converged)
      assertEquals(got, reference(vs, es))
  }

  test("every round cuts the lineage: the labels plan stays small however many rounds ran") {
    val vs = (0 until 64).map(i => f"q$i%02d")
    // No reliable checkpoint is due within the run (interval far above the round count).
    val (labels, r) = run(vs, vs.sliding(2).map(p => (p(1), p(0))).toVector, interval = 1000)
    assert(r.converged)
    assert(r.iterations >= 3, s"expected several rounds, got ${r.iterations}")
    assertEquals(labels.values.toSet, Set("q00"))
    // Without per-round checkpoints the plan embeds every earlier round (about 16 copies per
    // round) and grows into thousands of nodes; cut, it is a join over materialized data.
    val nodes = r.labels.queryExecution.logical.collect { case p => p }.size
    assert(nodes < 30, s"labels plan has $nodes nodes")
  }

  test("reaching the iteration cap is reported as not converged") {
    val vs = (0 until 64).map(i => f"p$i%02d")
    val (_, r) = run(vs, vs.sliding(2).map(p => (p(0), p(1))).toVector, cap = 1)
    assertEquals(r.iterations, 1)
    assert(!r.converged)
  }

  private def groups(windowId: String): Set[Set[String]] =
    table("metrics/type=researcher")
      .map(RecordRows.researcherMetrics)
      .filter(_.windowId == windowId)
      .groupBy(_.componentId)
      .values
      .map(_.map(m => lbl(m.researcherId)).toSet)
      .toSet

  private def summary(windowId: String): ComponentSummary =
    table("metrics/type=component-summary")
      .map(RecordRows.componentSummary)
      .find(_.windowId == windowId)
      .get

  private def hist(counts: Long*): Vector[SizeBucket] =
    SizeBuckets.bounds.zip(counts).map { case ((lo, hi), c) => SizeBucket(lo, hi, c) }

  test("all-years components: the two dense groups joined by the bridge, the rest separate") {
    assertEquals(
      groups("all-years"),
      Set(
        Set("A1", "A2", "A3", "B", "C1", "C2", "C3"),
        Set("D1", "D"),
        Set("S"),
        Set("U", "U2"),
        Set("X", "X1", "X2"),
        Set("O", "O1"),
        Set("O2", "O3"),
        Set("L", "L1")
      )
    )
    val s = summary("all-years")
    assertEquals(s.researcherCount, 21L)
    assertEquals(s.componentCount, 8L)
    assertEquals(s.largestComponentSize, 7L)
    assertEqualsDouble(s.largestComponentFraction, 7.0 / 21.0, 1e-12)
    assertEquals(s.singletonCount, 1L)
    assertEquals(s.sizeHistogram, hist(1, 5, 1, 1, 0, 0, 0, 0))
    assert(s.converged)
    val bigIds = Seq("A1", "A2", "A3", "B", "C1", "C2", "C3").map(idOfLabel)
    assertEquals(
      s.largestComponentId,
      ComponentId.of(AllYears.window, "graph-v1", bigIds.min).toOption
    )
  }

  test("dated-window components, sizes, and largest-component membership") {
    assertEquals(groups("w2000"), Set(Set("A1", "A2", "A3", "B"), Set("D1", "D"), Set("S")))
    val s2000 = summary("w2000")
    assertEquals(
      (
        s2000.researcherCount,
        s2000.componentCount,
        s2000.largestComponentSize,
        s2000.singletonCount
      ),
      (7L, 3L, 4L, 1L)
    )
    assertEquals(s2000.sizeHistogram, hist(1, 1, 1, 0, 0, 0, 0, 0))
    assertEquals(
      groups("w2010"),
      Set(
        Set("B", "C1", "C2", "C3"),
        Set("D1", "D"),
        Set("U", "U2"),
        Set("X", "X1", "X2"),
        Set("O", "O1"),
        Set("O2", "O3"),
        Set("L", "L1")
      )
    )
    val s2010 = summary("w2010")
    assertEquals(
      (
        s2010.researcherCount,
        s2010.componentCount,
        s2010.largestComponentSize,
        s2010.singletonCount
      ),
      (17L, 7L, 4L, 0L)
    )
    assertEqualsDouble(s2010.largestComponentFraction, 4.0 / 17.0, 1e-12)
    val metrics = table("metrics/type=researcher").map(RecordRows.researcherMetrics)
    val inLargest = metrics
      .filter(m => m.windowId == "w2010" && m.inLargestComponent)
      .map(m => lbl(m.researcherId))
      .toSet
    assertEquals(inLargest, Set("B", "C1", "C2", "C3"))
    val sol = metrics.find(m => m.windowId == "all-years" && lbl(m.researcherId) == "S").get
    assertEquals((sol.componentSize, sol.inLargestComponent), (1L, false))
    assertEquals(counter("components.all-years"), 8L)
    assertEquals(counter("singletonComponents.w2010"), 0L)
  }

  test("every invariant of the fixture run passes") {
    assertEquals(FixtureRun.result.ledger.failedInvariants, Vector.empty)
  }
