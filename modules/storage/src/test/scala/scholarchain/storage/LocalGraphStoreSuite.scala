package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scholarchain.core.model.PathStatus
import scholarchain.core.storage.{NeptuneLabel, NeptuneRelType, NeptuneValue}
import scholarchain.storage.LocalGraphFixtures.*
import scholarchain.storage.PhaseSixGraph.{communityId, edgeId, id, lbl, workId}
import scholarchain.storage.graph.*

/** The local graph backend: hand-checked values on the Phase 6 fixture and the diamond tie graph,
  * parity with the Neptune fake (and the live adapter over the stub client) on every template call,
  * the same validation and limits, the query timeout, and load refusals.
  */
class LocalGraphStoreSuite extends munit.FunSuite:
  private lazy val files = phaseSix(Fixtures.GraphRunId)
  private lazy val g = local(files)
  private lazy val fakeGraph = fake(files)
  private lazy val dia = local(diamond(Fixtures.GraphRunId))

  private def ok[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)

  private val windows = PhaseSixGraph.Windows.map(_._1)
  private lazy val researcherIds = PhaseSixGraph.researchers.values.map(_._1).toVector.sorted

  test("the fixture loads with counts equal to its manifest; the backend is read-only") {
    val r = g.report
    assertEquals(r.nodeCounts(NeptuneLabel.Researcher.toString), 21L)
    assertEquals(r.nodeCounts(NeptuneLabel.Work.toString), 14L)
    assertEquals(r.nodeCounts(NeptuneLabel.Institution.toString), 2L)
    assertEquals(r.relationshipCounts(NeptuneRelType.COAUTHORED_WITH.toString), 19L + 7 + 13)
    assertEquals(r.relationshipCounts(NeptuneRelType.AFFILIATED_WITH.toString), 3L)
    assertEquals((r.nodes, r.relationships), (r.manifestNodes, r.manifestRelationships))
    assertEquals(r.filesVerified, files.size)
    assertEquals(r.windowIds, Vector("all-years", "w2000", "w2010"))
    assertEquals(fakeGraph.nodeCount.toLong, r.nodes)
    assertEquals(fakeGraph.relationshipCount.toLong, r.relationships)
    assert(g.startBulkLoad(BulkLoadRequest(null, Vector.empty)).isLeft)
    assert(g.bulkLoadStatus("x").isLeft)
  }

  test("hand-checked values: degrees, coauthor order, path, community, ranking, work") {
    // Degree C_r of B in all-years is 5 (A1, A2, A3, C1, C2).
    assertEquals(
      ok(g.metrics(id("B"), "all-years")).flatMap(_.long("distinctCoauthorCount")),
      Some(5L)
    )
    assertEquals(
      ok(g.coauthors(id("C1"), "all-years", 10)).map(h => lbl(h.coauthor.id)),
      Vector("C2", "C3", "B")
    )
    val p = ok(g.shortestPath(id("C3"), id("A2"), "all-years", 4))
    assertEquals(p.researcherIds.map(lbl), Vector("C3", "C2", "B", "A2"))
    assertEquals(p.edges.map(_.id).head, edgeId("all-years", "C3", "C2"))
    assertEquals((p.shortestPathsSeen, p.tieBreakExhaustive), (2, true))
    assertEquals(
      ok(g.communityMembers(communityId("all-years", "C2"), "all-years", 10)).map(m =>
        lbl(m.researcher.id)
      ),
      Vector("C2", "C1", "C3", "B")
    )
    assertEquals(
      ok(g.topResearchers(RankMetric.DISTINCT_COAUTHORS, "all-years", 3)).map(r =>
        (r.rank, lbl(r.researcher.id), r.value)
      ),
      Vector(
        (1, "B", NeptuneValue.LongV(5)),
        (2, "C2", NeptuneValue.LongV(3)),
        (3, "C1", NeptuneValue.LongV(3))
      )
    )
    assertEquals(ok(g.workById(workId(4))).flatMap(_.str("title")), Some("Fixture work 4"))
    assertEquals(
      ok(g.researchersByNameKey("xi xu", 10)).map(n => lbl(n.id)),
      Vector("X2", "X1", "X")
    )
    assertEquals(
      ok(g.institutions(id("A1"), 10)).map(h => (h.institution.id, h.institution.str("name"))),
      Vector((I100, Some("Alpha Institute")), (I200, Some("Beta University")))
    )
    assertEquals(ok(g.institutions(id("B"), 10)), Vector.empty)
  }

  test("parity with the Neptune fake: T1, T3, T4, T9 for every researcher and window") {
    researcherIds.foreach { r =>
      assertEquals(ok(g.researcherById(r)), ok(fakeGraph.researcherById(r)), r)
      assertEquals(ok(g.institutions(r, 100)), ok(fakeGraph.institutions(r, 100)), r)
      assertEquals(ok(g.institutions(r, 1)), ok(fakeGraph.institutions(r, 1)), r)
      windows.foreach { w =>
        assertEquals(ok(g.metrics(r, w)), ok(fakeGraph.metrics(r, w)), s"$r $w")
        Vector(1, 2, 100).foreach { lim =>
          assertEquals(
            ok(g.coauthors(r, w, lim)),
            ok(fakeGraph.coauthors(r, w, lim)),
            s"$r $w $lim"
          )
        }
      }
    }
    assertEquals(ok(g.researcherById("openalex:A999")), None)
    assertEquals(ok(g.metrics(id("A1"), "w1900")), ok(fakeGraph.metrics(id("A1"), "w1900")))
  }

  test("parity with the Neptune fake: T5 for every ordered pair, window, and depth 1 to 6") {
    for
      s <- researcherIds
      t <- researcherIds
      if s != t
      w <- windows :+ "w1900"
      d <- 1 to 6
    do
      assertEquals(
        ok(g.shortestPath(s, t, w, d)),
        ok(fakeGraph.shortestPath(s, t, w, d)),
        s"$s $t $w $d"
      )
  }

  test("parity with the Neptune fake: T2, T6, T7, T8, and the graph-run guard") {
    val keys = PhaseSixGraph.researchers.values
      .flatMap(_._2)
      .map(scholarchain.core.ids.NameKey.normalize)
      .toSet
    (keys + "nobody here").foreach { k =>
      Vector(1, 2, 100).foreach(lim =>
        assertEquals(
          ok(g.researchersByNameKey(k, lim)),
          ok(fakeGraph.researchersByNameKey(k, lim)),
          s"$k $lim"
        )
      )
    }
    PhaseSixGraph.communities.foreach { (w, cs) =>
      cs.keys.foreach { lab =>
        val c = communityId(w, lab)
        windows.foreach(w2 =>
          Vector(1, 3, 100).foreach(lim =>
            assertEquals(
              ok(g.communityMembers(c, w2, lim)),
              ok(fakeGraph.communityMembers(c, w2, lim)),
              s"$c $w2"
            )
          )
        )
      }
    }
    for
      m <- RankMetric.values.toVector
      w <- windows
      lim <- Vector(1, 3, 100)
    do
      assertEquals(
        ok(g.topResearchers(m, w, lim)),
        ok(fakeGraph.topResearchers(m, w, lim)),
        s"$m $w $lim"
      )
    (1 to 15).foreach(n =>
      assertEquals(ok(g.workById(workId(n))), ok(fakeGraph.workById(workId(n))), workId(n))
    )
    assertEquals(ok(g.researcherGraphRunIds(10)), ok(fakeGraph.researcherGraphRunIds(10)))
  }

  test("the new T7 metrics rank by T_r, A_r, and cross-community degree (empty when unset)") {
    // T_r in all-years: A1, A2, A3 = 2 + 2 + 1 (W01 and W02 with each other, W02 with B) = 5; B =
    // 5 (one each with A1, A2, A3, C1, C2); then C2, C1 = 4. Ties by ID: A1 < B < A3 < A2.
    val tr = ok(g.topResearchers(RankMetric.TOTAL_COAUTHOR_OCCURRENCES, "all-years", 4))
    assertEquals(
      tr.map(r => (lbl(r.researcher.id), r.value)),
      Vector(
        ("A1", NeptuneValue.LongV(5)),
        ("B", NeptuneValue.LongV(5)),
        ("A3", NeptuneValue.LongV(5)),
        ("A2", NeptuneValue.LongV(5))
      )
    )
    val ar = ok(g.topResearchers(RankMetric.AVERAGE_COAUTHORS_PER_PAPER, "w2000", 1))
    // B in w2000: one paper (W02) with 3 coauthors.
    assertEquals(
      ar.map(r => (lbl(r.researcher.id), r.value)),
      Vector(("B", NeptuneValue.DoubleV(3.0)))
    )
    assertEquals(
      ok(g.topResearchers(RankMetric.CROSS_COMMUNITY_DEGREE, "all-years", 5)),
      Vector.empty
    )
    assertEquals(
      scholarchain.core.runtime.QueryPlan.RankableMetrics.toVector
        .map(RankMetric.of)
        .count(_.isDefined),
      9
    )
  }

  test("the live adapter (stub client over the same fake) returns the local results for T1 to T9") {
    val client = FixtureNeptuneClient(fakeGraph)
    val (retrier, _) = Fixtures.recordingRetrier()
    val live = NeptuneGraphStore(client, GraphTemplates(Fixtures.storage.neptune), retrier, None)
    assertEquals(ok(live.researcherById(id("D"))), ok(g.researcherById(id("D"))))
    assertEquals(
      ok(live.researchersByNameKey("oz ode", 3)),
      ok(g.researchersByNameKey("oz ode", 3))
    )
    assertEquals(ok(live.metrics(id("B"), "w2010")), ok(g.metrics(id("B"), "w2010")))
    assertEquals(
      ok(live.coauthors(id("B"), "all-years", 4)),
      ok(g.coauthors(id("B"), "all-years", 4))
    )
    assertEquals(
      ok(live.shortestPath(id("C3"), id("A2"), "all-years", 6)),
      ok(g.shortestPath(id("C3"), id("A2"), "all-years", 6))
    )
    val c = communityId("w2010", "C2")
    assertEquals(ok(live.communityMembers(c, "w2010", 10)), ok(g.communityMembers(c, "w2010", 10)))
    RankMetric.values.foreach(m =>
      assertEquals(
        ok(live.topResearchers(m, "w2010", 4)),
        ok(g.topResearchers(m, "w2010", 4)),
        m.toString
      )
    )
    assertEquals(ok(live.workById(workId(9))), ok(g.workById(workId(9))))
    assertEquals(ok(live.institutions(id("A1"), 10)), ok(g.institutions(id("A1"), 10)))
    assertEquals(ok(live.institutions(id("A1"), 1)), ok(g.institutions(id("A1"), 1)))
  }

  test("diamond: four tied shortest paths, smallest-ID parent rule, exhaustive below the cap") {
    val p = ok(dia.shortestPath(did("S"), did("T"), "all-years", 2))
    assertEquals(p.status, PathStatus.CONNECTED)
    assertEquals(p.researcherIds, Vector(did("S"), did("A"), did("T")))
    assertEquals(p.edges.map(_.id), Vector(diamondEdge("S", "A"), diamondEdge("A", "T")))
    assertEquals((p.shortestPathsSeen, p.tieBreakExhaustive), (4, true))
    // Reverse direction: T's parent chain picks A again (smallest neighbour one level closer).
    assertEquals(
      ok(dia.shortestPath(did("T"), did("S"), "all-years", 2)).researcherIds,
      Vector(did("T"), did("A"), did("S"))
    )
    val fakeDia = fake(diamond(Fixtures.GraphRunId))
    assertEquals(p, ok(fakeDia.shortestPath(did("S"), did("T"), "all-years", 2)))
  }

  test(
    "diamond: candidate cap reached (cap 3 < 4 paths) keeps the hop count, flags the tie-break"
  ) {
    val capped = Fixtures.storage.neptune.copy(maxResultLimit = 3)
    val small = local(diamond(Fixtures.GraphRunId), capped)
    val p = ok(small.shortestPath(did("S"), did("T"), "all-years", 2))
    assertEquals((p.hopCount, p.shortestPathsSeen, p.tieBreakExhaustive), (Some(2), 3, false))
    assertEquals(
      p,
      ok(
        fake(diamond(Fixtures.GraphRunId), capped).shortestPath(did("S"), did("T"), "all-years", 2)
      )
    )
    // The count limit also bounds T4 at 3.
    assert(small.coauthors(did("S"), "all-years", 4).isLeft)
  }

  test("diamond: depth limits, components, and T4 order and limits") {
    assertEquals(
      ok(dia.shortestPath(did("S"), did("T"), "all-years", 1)).status,
      PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH
    )
    assertEquals(
      ok(dia.shortestPath(did("S"), did("H"), "all-years", 3)).status,
      PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH
    )
    assertEquals(
      ok(dia.shortestPath(did("S"), did("H"), "all-years", 4)).researcherIds,
      Vector("S", "A", "T", "G", "H").map(did)
    )
    assertEquals(
      ok(dia.shortestPath(did("S"), did("Z2"), "all-years", 6)).status,
      PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH
    )
    assertEquals(
      ok(dia.shortestPath(did("S"), did("T"), "w2000", 6)).status,
      PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH
    )
    assertEquals(
      ok(dia.shortestPath(did("S"), "openalex:A5555", "all-years", 6)).status,
      PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH
    )
    def order(lim: Int) = ok(dia.coauthors(did("S"), "all-years", lim)).map(h =>
      (DiamondLabels.find(did(_) == h.coauthor.id).get, h.edge.long("jointPublicationCount").get)
    )
    assertEquals(order(10), Vector(("B", 3L), ("C", 3L), ("D", 2L), ("A", 1L)))
    assertEquals(order(2), Vector(("B", 3L), ("C", 3L)))
    assertEquals(ok(dia.coauthors(did("T"), "all-years", 10)).size, 5)
  }

  test("every template rejects invalid input before reading, like the fake and the live adapter") {
    assert(g.researcherById("Robert'); DROP").isLeft)
    assert(g.researchersByNameKey("Wei Wang 0001", 10).isLeft)
    assert(g.researchersByNameKey("wei wang", 0).isLeft)
    assert(g.researchersByNameKey("wei wang", 101).isLeft)
    assert(g.coauthors(id("C1"), "All Years", 10).isLeft)
    assert(g.shortestPath(id("C1"), id("C1"), "all-years", 3).isLeft)
    assert(g.shortestPath(id("C1"), id("C2"), "all-years", 7).isLeft)
    assert(g.shortestPath(id("C1"), id("C2"), "all-years", 0).isLeft)
    assert(g.communityMembers("sc:community:xyz", "all-years", 10).isLeft)
    assert(g.topResearchers(RankMetric.DISTINCT_COAUTHORS, "all-years", 101).isLeft)
    assert(g.topResearchers(null, "all-years", 5).isLeft)
    assert(g.workById("not a work").isLeft)
    assert(g.institutions("x", 10).isLeft)
    assert(g.institutions(id("A1"), 0).isLeft)
    assert(g.institutions(id("A1"), 101).isLeft)
  }

  test("T5 returns Left when the search exceeds the configured query timeout") {
    val expired =
      local(diamond(Fixtures.GraphRunId), Fixtures.storage.neptune.copy(queryTimeoutMs = -1))
    val r = expired.shortestPath(did("S"), did("H"), "all-years", 6)
    assert(r.left.exists(_.contains("query timeout")), r.toString)
  }

  // ---- load refusals ---------------------------------------------------------------------------

  private def tempRun(
      fs: Vector[(String, String)],
      rows: Map[String, Long] = Map.empty
  ): (Path, String) =
    val root = Files.createTempDirectory("local-graph-refusal")
    (root, writeRun(root, Fixtures.GraphRunId, fs, rows))

  private def load(root: Path, sha: Option[String] = None) =
    LocalGraphStore.load(root, Fixtures.GraphRunId, Fixtures.storage.neptune, sha)

  private def refused(e: Either[String, LocalGraphStore], fragment: String): Unit =
    e match
      case Right(_) => fail(s"load was accepted; expected a refusal containing '$fragment'")
      case Left(m)  => assert(m.contains(fragment), m)

  test("refused: a manifest SHA-256 other than the expected one, a missing manifest, another run") {
    val (root, sha) = tempRun(diamond(Fixtures.GraphRunId))
    assert(load(root, Some(sha)).isRight)
    refused(load(root, Some("0" * 64)), "expected")
    refused(
      LocalGraphStore.load(root, Fixtures.OtherRunId, Fixtures.storage.neptune, None),
      "does not exist"
    )
  }

  test("refused: a file whose bytes no longer match the manifest SHA-256") {
    val (root, _) = tempRun(diamond(Fixtures.GraphRunId))
    val f = root.resolve(s"run=${Fixtures.GraphHex}/neptune/nodes/Researcher/part-00000.csv")
    val text = Files.readString(f).replace("Dia S", "Dia X")
    Files.writeString(f, text)
    refused(load(root), "SHA-256")
  }

  test("refused: a row count that differs from the manifest") {
    val fs = diamond(Fixtures.GraphRunId)
    val (root, _) = tempRun(fs, Map("neptune/nodes/Researcher/part-00000.csv" -> 11L))
    refused(load(root), "rows, manifest 11")
  }

  test("refused: a relationship whose end node is missing (as Neptune fails the load)") {
    val fs = diamond(Fixtures.GraphRunId).map { (p, t) =>
      if p.contains("Researcher") then
        p -> t.linesIterator.filterNot(_.startsWith(did("H") + ",")).mkString("", "\n", "\n")
      else p -> t
    }
    refused(load(tempRun(fs)._1), "missing")
  }

  test("refused: a repeated relationship ID, so distinct counts would differ from the manifest") {
    val fs = diamond(Fixtures.GraphRunId).map { (p, t) =>
      if p.contains("COAUTHORED_WITH") then p -> (t + t.linesIterator.toVector(1) + "\n")
      else p -> t
    }
    refused(load(tempRun(fs)._1), "repeat")
  }

  test("refused: a repeated node ID, and a header other than neptune-load-v1") {
    val dupNode = diamond(Fixtures.GraphRunId).map { (p, t) =>
      if p.contains("Researcher") then p -> (t + t.linesIterator.toVector(1) + "\n") else p -> t
    }
    refused(load(tempRun(dupNode)._1), "repeats")
    val badHeader = diamond(Fixtures.GraphRunId).map { (p, t) =>
      if p.contains("Researcher") then p -> t.replaceFirst("displayName:String", "displayName:Int")
      else p -> t
    }
    refused(load(tempRun(badHeader)._1), "header")
  }

  test("refused: a value that fails its column type") {
    val fs = diamond(Fixtures.GraphRunId).map { (p, t) =>
      if p.contains("COAUTHORED_WITH") then p -> t.replaceFirst(",all-years,1,", ",all-years,one,")
      else p -> t
    }
    refused(load(tempRun(fs)._1), "not a valid")
  }

  test("a quoted field may span lines (RFC 4180); the record reader keeps it in one record") {
    val fs = diamond(Fixtures.GraphRunId).map { (p, t) =>
      if p.contains("Researcher") then
        p -> t
          .replace("\"[\"\"Dia S\"\"]\"", "\"[\"\"Dia\\nS\"\"]\"")
          .replace(",Dia S,", ",\"Dia\nS\",")
      else p -> t
    }
    // Ten records in eleven lines: the manifest counts records.
    val (root, _) = tempRun(fs, Map("neptune/nodes/Researcher/part-00000.csv" -> 10L))
    val store = load(root).fold(m => fail(m), identity)
    assertEquals(ok(store.researcherById(did("S"))).flatMap(_.str("displayName")), Some("Dia\nS"))
    val text = Files.readString(
      root.resolve(s"run=${Fixtures.GraphHex}/neptune/nodes/Researcher/part-00000.csv"),
      StandardCharsets.UTF_8
    )
    assert(text.contains("\"Dia\nS\""))
  }

  test("the heap bound requires an explicit -Xmx within the configured size") {
    def bound(s: String) =
      scholarchain.core.config.LocalGraphConfig(scholarchain.core.config.HeapSize.parse(s).get)
    val threeG = bound("3g")
    // No explicit maximum: refused, whatever the JVM would pick by default.
    assert(HeapBound.check(threeG, Seq("-Xms1g")).isLeft)
    assert(HeapBound.check(threeG, Seq.empty).isLeft)
    // Above the bound: refused, by one byte or more.
    assert(HeapBound.check(threeG, Seq("-Xmx4g")).isLeft)
    assert(HeapBound.check(threeG, Seq("-Xmx3073m")).isLeft)
    assert(HeapBound.check(threeG, Seq(s"-Xmx${(3L << 30) + 1}")).isLeft)
    // At or below the bound: the explicit value is returned (not Runtime.maxMemory()).
    assertEquals(HeapBound.check(threeG, Seq("-Xmx3g")), Right(3L << 30))
    assertEquals(HeapBound.check(threeG, Seq("-Xms512m", "-Xmx3072m")), Right(3L << 30))
    assertEquals(HeapBound.check(threeG, Seq("-Xmx512m")), Right(512L << 20))
    // The last explicit maximum wins, as in the JVM, in either form.
    assert(HeapBound.check(threeG, Seq("-Xmx1g", "-Xmx4g")).isLeft)
    assertEquals(HeapBound.check(threeG, Seq("-Xmx4g", "-Xmx2g")), Right(2L << 30))
    assert(HeapBound.check(threeG, Seq("-Xmx1g", "-XX:MaxHeapSize=4g")).isLeft)
    assertEquals(HeapBound.check(threeG, Seq("-XX:MaxHeapSize=1g")), Right(1L << 30))
    // A malformed explicit value is refused.
    assert(HeapBound.check(threeG, Seq("-Xmx3 g")).isLeft)
    assert(HeapBound.check(threeG, Seq("-Xmx")).isLeft)
    // A lower configured bound is honoured.
    assert(HeapBound.check(bound("1g"), Seq("-Xmx2g")).isLeft)
    assertEquals(HeapBound.check(bound("1g"), Seq("-Xmx1g")), Right(1L << 30))
    // The refusal names the configured bound and its -Xmx option.
    val msg = HeapBound.check(threeG, Seq("-Xmx4g")).swap.toOption.get
    assert(msg.contains("localGraph.maxHeap = 3g") && msg.contains("-Xmx3g"), msg)
  }
