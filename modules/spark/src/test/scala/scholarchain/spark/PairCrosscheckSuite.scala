package scholarchain.spark

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scholarchain.core.ids.MentionId
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Phase 8 stage `pair-crosscheck` on the Phase 6 fixture run. The shared fixture's J08 output is a
  * malformed decoy (the graph must never read it), so each test writes its own Hadoop run directory
  * with a J08 `mention-pair-candidate-v1` output derived from the fixture works, exactly as the
  * Phase 4 J08 job expands a team: every pair of author positions, mention IDs in canonical order.
  *
  * Hand-checked fixture numbers (see [[GraphFixture]]): 28 mention pairs (W01 3, W02 6, W03 3, W04
  * 3, W05 1, W06 1, W07 3, W09 1, W10 1, W11 3, W12 1, W13 1, W14 1); 1 self-pair (W07, "Dan Dee"
  * and "Dan Dee 0001" merge into D); 1 pair outside the all-years window (yearless W09); the two
  * W07 pairs D1-D collapse into one key, so 25 distinct (pair, work) keys, as many as the all-years
  * support rows; 19 researcher pairs; D1-D has 3 joint works; the largest team is W02 (4 authors, 6
  * pairs).
  */
class PairCrosscheckSuite extends SparkSuite:
  private def spark = SparkTestSession.spark
  private def allYears: String = FixtureRun.settings.spark.allYearsWindowId

  private def local(p: String): Path =
    if p.startsWith("file:") then Paths.get(URI.create(p)) else Paths.get(p)

  private def writeText(p: Path, text: String): Unit =
    Files.createDirectories(p.getParent)
    Files.write(p, text.getBytes(StandardCharsets.UTF_8))

  private def candidate(
      fw: GraphFixture.FWork,
      i: Int,
      j: Int,
      workId: String,
      runId: String
  ): MentionPairCandidate =
    val (a, pa, b, pb) =
      val mi = fw.mention(i)
      val mj = fw.mention(j)
      if mi < mj then (mi, i, mj, j) else (mj, j, mi, i)
    MentionPairCandidate(
      SchemaVersions.MentionPairCandidate,
      workId,
      fw.year,
      fw.authors.size,
      a,
      pa,
      b,
      pb,
      Provenance(
        Vector(SourceRef(SourceType.DBLP, fw.key, GraphFixture.Snapshot)),
        runId,
        Some(GraphFixture.ErPolicy),
        None,
        None,
        SchemaVersions.MentionPairCandidate
      )
    )

  /** J08 candidates of the fixture works, as the Phase 4 J08 job writes them. */
  private def fixturePairs(runId: String = GraphFixture.hadoopRunId): Vector[MentionPairCandidate] =
    GraphFixture.works.flatMap { fw =>
      for
        i <- fw.authors.indices.toVector
        j <- (i + 1) until fw.authors.size
      yield candidate(fw, i, j, fw.workId, runId)
    }

  /** A Hadoop root holding the fixture's Hadoop run with the given J08 rows; run-outputs.json
    * records `records` (default: the row count).
    */
  private def hadoopRoot(rows: Vector[MentionPairCandidate], records: Option[Long] = None): Path =
    val root = Files.createTempDirectory("scholarchain-crosscheck-hadoop")
    val hex = GraphFixture.hadoopRunId.stripPrefix("sc:run:")
    val run = root.resolve(s"snapshot=dblp-${GraphFixture.Snapshot}/run=$hex")
    writeText(
      run.resolve("run-manifest.json"),
      Wire.encode(GraphFixture.hadoopManifest).fold(e => fail(e.toString), identity)
    )
    // upickle write, not Wire.encode: the disagreement tests write rows on purpose that the core
    // validator would reject (a work ID that differs from the source record).
    val lines = rows.map(r => upickle.default.write(r) + "\n")
    val (first, second) = lines.splitAt(lines.size / 2)
    writeText(run.resolve(s"${PairCrosscheckJob.J08Output}/part-r-00000"), first.mkString)
    writeText(run.resolve(s"${PairCrosscheckJob.J08Output}/part-r-00001"), second.mkString)
    writeText(
      run.resolve("run-outputs.json"),
      ujson.write(
        ujson.Obj(
          "format" -> "run-outputs-v1",
          "runId" -> GraphFixture.hadoopRunId,
          "jobs" -> ujson.Arr(
            ujson.Obj(
              "stage" -> "J08-pairs",
              "outputs" -> ujson.Arr(
                ujson.Obj(
                  "output" -> PairCrosscheckJob.J08Output,
                  "partitions" -> 2,
                  "records" -> ujson.Num(records.getOrElse(rows.size.toLong).toDouble),
                  "sha256" -> ("a" * 64)
                )
              )
            )
          )
        )
      )
    )
    root

  private def runCheck(hadoop: Path): (PairCrosscheckResult, Path) =
    val out = Files.createTempDirectory("scholarchain-crosscheck-out")
    val r = PairCrosscheckJob.run(
      spark,
      FixtureRun.result.runDir,
      hadoop.toString,
      out.toString,
      allYears
    )
    (r, out)

  private def id(label: String): String = GraphFixture.idOfLabel(label)
  private def key(x: String, y: String, work: String): String =
    val (a, b) = if id(x) < id(y) then (id(x), id(y)) else (id(y), id(x))
    s"$a|$b|$work"

  private lazy val agreeing: (PairCrosscheckResult, Path) = runCheck(hadoopRoot(fixturePairs()))

  test("agreement on the fixture: hand-checked counts, no key or count only on one side") {
    val r = agreeing._1
    assertEquals(r.count("j08PairsRead"), 28L)
    assertEquals(r.count("j08PairsPerWorkMismatch"), 0L)
    assertEquals(r.count("pairsWithUnresolvedMention"), 0L)
    assertEquals(r.count("selfPairsDropped"), 1L)
    assertEquals(r.count("pairsOutsideWindow"), 1L)
    assertEquals(r.count("j08DistinctKeys"), 25L)
    assertEquals(r.count("sparkSupportRows"), 25L)
    assertEquals(r.count("sparkDistinctKeys"), 25L)
    assertEquals(r.count("keysOnlyInJ08"), 0L)
    assertEquals(r.count("keysOnlyInSpark"), 0L)
    assertEquals(r.count("j08ResearcherPairs"), 19L)
    assertEquals(r.count("sparkEdges"), 19L)
    assertEquals(r.count("pairsOnlyInJ08"), 0L)
    assertEquals(r.count("edgesOnlyInSpark"), 0L)
    assertEquals(r.count("edgesWithDifferentJointPublicationCount"), 0L)
    assertEquals(r.count("sparkSelfPairsDroppedCounter"), 1L)
    assert(r.agreement)
    assertEquals(r.hadoopRunId, GraphFixture.hadoopRunId)
    assertEquals(
      r.largestTeam.toMap,
      Map(
        "workId" -> GraphFixture.workId(2),
        "teamSize" -> "4",
        "j08MentionPairs" -> "6",
        "j08Keys" -> "6",
        "sparkKeys" -> "6",
        "keysOnlyInJ08" -> "0",
        "keysOnlyInSpark" -> "0"
      )
    )
    r.examples.foreach((name, xs) => assertEquals(xs, Vector.empty, name))
  }

  test("result file: run=<graph run hex>/pair-crosscheck.json with provenance; never overwritten") {
    val (r, out) = agreeing
    val hex = FixtureRun.result.graphRunId.stripPrefix("sc:run:")
    val file = out.resolve(s"run=$hex/${PairCrosscheckJob.FileName}")
    assertEquals(local(r.outFile), file)
    val text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
    assertEquals(text, r.json)
    val j = ujson.read(text)
    assertEquals(j("format").str, PairCrosscheckJob.Format)
    assertEquals(j("graphRunId").str, FixtureRun.result.graphRunId)
    assertEquals(j("hadoopRunId").str, GraphFixture.hadoopRunId)
    assertEquals(j("entityResolutionRunId").str, GraphFixture.erRunId)
    assertEquals(j("windowId").str, allYears)
    assertEquals(j("counts")("keysOnlyInJ08").num, 0.0)
    assertEquals(j("inputs")("j08")("records").num, 28.0)
    assertEquals(
      j("inputs")("graphTables").arr.map(_("tableName").str).toVector,
      Vector("coauthor", "coauthor-support", "resolves-to")
    )
    assert(j("agreement").bool)
    val e = intercept[IllegalStateException](
      PairCrosscheckJob.run(
        spark,
        FixtureRun.result.runDir,
        hadoopRoot(fixturePairs()).toString,
        out.toString,
        allYears
      )
    )
    assert(e.getMessage.contains("already exists"), e.getMessage)
    assertEquals(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), text)
  }

  test("a hand-made disagreement is caught: a key only in J08 and a key only in Spark") {
    val w1 = GraphFixture.w(1)
    val w4 = GraphFixture.w(4)
    val bogusWork = "dblp:conf/fx/W99"
    // Drop W04's Bo Bridge - Cy One pair (positions 0 and 1); add an Ann One - Ann Two pair on a
    // work that has no team.
    val rows = fixturePairs().filterNot(c =>
      c.workId == w4.workId && Set(c.positionA, c.positionB) == Set(0, 1)
    ) :+ candidate(w1, 0, 1, bogusWork, GraphFixture.hadoopRunId).copy(teamSize = 2)
    val (r, _) = runCheck(hadoopRoot(rows))
    assert(!r.agreement)
    assertEquals(r.count("keysOnlyInJ08"), 1L)
    assertEquals(r.count("keysOnlyInSpark"), 1L)
    assertEquals(r.examples.toMap.apply("keysOnlyInJ08"), Vector(key("A1", "A2", bogusWork)))
    assertEquals(r.examples.toMap.apply("keysOnlyInSpark"), Vector(key("B", "C1", w4.workId)))
    // B - C1 has no J08 work left; A1 - A2 has 3 J08 works against 2 joint publications.
    assertEquals(r.count("edgesOnlyInSpark"), 1L)
    assertEquals(r.count("edgesWithDifferentJointPublicationCount"), 1L)
    assertEquals(r.count("pairsOnlyInJ08"), 0L)
    val diff = r.examples.toMap.apply("edgesWithDifferentJointPublicationCount")
    assertEquals(diff.size, 1)
    assert(diff.head.endsWith("|j08=3|spark=2"), diff.head)
    // W04 now has 2 of its C(3, 2) = 3 pairs.
    assertEquals(r.count("j08PairsPerWorkMismatch"), 1L)
    assert(ujson.read(r.json)("agreement").bool == false)
  }

  test("an unresolved J08 mention is counted and breaks agreement (never force-mapped)") {
    val w5 = GraphFixture.w(5)
    val stray = candidate(w5, 0, 1, w5.workId, GraphFixture.hadoopRunId)
      .copy(mentionB = MentionId.of(SourceType.DBLP, "conf/fx/NOPE", 1))
    val rows = fixturePairs().filterNot(c => c.workId == w5.workId) :+ stray
    val (r, _) = runCheck(hadoopRoot(rows))
    assertEquals(r.count("pairsWithUnresolvedMention"), 1L)
    assert(!r.agreement)
  }

  test("J08 input guards: record count against run-outputs.json, schema version and run ID") {
    val countOff = intercept[IllegalStateException](
      runCheck(hadoopRoot(fixturePairs(), records = Some(27L)))
    )
    assert(countOff.getMessage.contains("run-outputs.json 27"), countOff.getMessage)
    val otherRun = "sc:run:" + "b" * 64
    val wrongRun = intercept[IllegalStateException](
      runCheck(hadoopRoot(fixturePairs().take(3) ++ fixturePairs(otherRun).drop(3)))
    )
    assert(wrongRun.getMessage.contains("25 rows do not carry"), wrongRun.getMessage)
  }

  test(
    "the graph's own run is unchanged: the coauthor tables never depend on J08 (decoy read fails)"
  ) {
    // The shared fixture's J08 output is malformed JSON; the graph run above succeeded, so the
    // Phase 6 edge-building path did not read it. The cross-check reads its own J08 output only.
    val decoy = local(FixtureRun.root.toString)
      .resolve(
        s"hadoop/snapshot=dblp-${GraphFixture.Snapshot}/run=" +
          s"${GraphFixture.hadoopRunId.stripPrefix("sc:run:")}/${PairCrosscheckJob.J08Output}/part-r-00000"
      )
    assertEquals(new String(Files.readAllBytes(decoy), StandardCharsets.UTF_8), "{not json\n")
    assertEquals(FixtureRun.result.ledger.failedInvariants, Vector.empty)
  }
