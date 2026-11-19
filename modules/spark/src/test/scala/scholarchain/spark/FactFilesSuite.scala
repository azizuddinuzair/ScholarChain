package scholarchain.spark

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.functions.{array, col, lit, when}

import scholarchain.core.model.*
import scholarchain.core.semantic.*
import scholarchain.core.storage.VectorDocumentType
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Phase 8 stage `fact-files` on the Phase 6 fixture run: one fact-file-v1 JSONL file per document
  * type plus `fact-files-manifest.json`. Counts are hand-checked against the fixture (see
  * [[GraphFixture]]); every value is compared with the source Parquet rows it was copied from.
  */
class FactFilesSuite extends SparkSuite:
  private def spark = SparkTestSession.spark
  private val Partitions = 2
  private def allYears: String = FixtureRun.settings.spark.allYearsWindowId

  private lazy val rootA: Path = Files.createTempDirectory("scholarchain-facts-a")
  private lazy val result: FactFilesResult =
    FactFilesJob.run(spark, FixtureRun.result.runDir, rootA.toString, allYears, Partitions)
  private def outRun: Path = local(result.outRunDir)

  private def local(p: String): Path =
    if p.startsWith("file:") then Paths.get(URI.create(p)) else Paths.get(p)

  private def read(p: Path): String = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)

  private def sha(p: Path): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(Files.readAllBytes(p))
      .map(b => f"${b & 0xff}%02x")
      .mkString

  private def filesUnder(dir: Path): Vector[Path] =
    if !Files.exists(dir) then Vector.empty
    else
      Files.walk(dir).iterator().asScala.filter(Files.isRegularFile(_)).toVector.sortBy(_.toString)

  private def linesOf(run: Path, t: VectorDocumentType): Vector[String] =
    val text = read(run.resolve(FactFilesLayout.fileName(t)))
    if text.isEmpty then Vector.empty
    else
      assert(text.endsWith("\n"), s"${t.wireName}: the last line must end in LF")
      text.stripSuffix("\n").split("\n", -1).toVector

  private def decodeAll[A](run: Path, t: VectorDocumentType)(using
      c: scholarchain.core.wire.WireContract[A]
  ): Vector[A] =
    linesOf(run, t).map(l => Wire.decode[A](l).fold(e => fail(s"${t.wireName}: $e"), identity))

  private def str(r: org.apache.spark.sql.Row, f: String): String = r.getAs[String](f)

  private def allYearsRows(relative: String) =
    FixtureRun.table(relative).filter(r => str(r, "windowId") == allYears)

  private lazy val researcherNodes: Map[String, CanonicalResearcher] =
    FixtureRun
      .table("nodes/type=researcher")
      .map(RecordRows.researcher)
      .map(r => r.researcherId -> r)
      .toMap

  private def researcherNodeRow(id: String): org.apache.spark.sql.Row =
    FixtureRun.table("nodes/type=researcher").find(str(_, "researcherId") == id).get

  // ---- counts, layout, manifest ----------------------------------------------------------------

  test("counts per document type: the hand-checked fixture selection, equal to the source rows") {
    val r = result
    // 22 DBLP names, "Dan Dee 0001" merged into "Dan Dee": 21 researchers (the 21 labels of
    // GraphFixture.label), each with a dated work.
    assertEquals(r.rowsOf(VectorDocumentType.RESEARCHER_PROFILE), 21L)
    assertEquals(GraphFixture.label.size, 21)
    // 14 teams; W09 has no year, so no all-years work fact (ruling H1 selection).
    assertEquals(r.rowsOf(VectorDocumentType.PAPER_ABSTRACT), 13L)
    assertEquals(
      r.rowsOf(VectorDocumentType.RESEARCHER_PROFILE),
      allYearsRows("semantic-summaries/type=researcher-fact").size.toLong
    )
    assertEquals(
      r.rowsOf(VectorDocumentType.COLLABORATION_COMMUNITY),
      allYearsRows("semantic-summaries/type=community-fact").size.toLong
    )
    assert(r.rowsOf(VectorDocumentType.COLLABORATION_COMMUNITY) > 0)
    assertEquals(
      r.rowsOf(VectorDocumentType.PAPER_ABSTRACT),
      allYearsRows("semantic-summaries/type=work-fact").size.toLong
    )
    assertEquals(
      r.rowsOf(VectorDocumentType.COLLABORATION_PATH),
      FixtureRun.table("semantic-summaries/type=path-fact").size.toLong
    )
    assert(r.rowsOf(VectorDocumentType.COLLABORATION_PATH) > 0)
    // One topic (openalex:T1) and the institution nodes.
    assertEquals(
      r.rowsOf(VectorDocumentType.TOPIC_INSTITUTION_SUMMARY),
      (FixtureRun.table("nodes/type=institution").size + 1).toLong
    )
    assertEquals(FixtureRun.table("nodes/type=topic").size, 1)
    VectorDocumentType.values.foreach(t =>
      assertEquals(linesOf(outRun, t).size.toLong, r.rowsOf(t), t.wireName)
    )
    assertEquals(r.selectedWindowId, allYears)
  }

  test("layout: run=<graph run hex>/<type>.jsonl and the manifest; rows sorted by entityId") {
    val hex = FixtureRun.result.graphRunId.stripPrefix("sc:run:")
    assertEquals(outRun.getFileName.toString, s"run=$hex")
    assertEquals(
      filesUnder(rootA).map(p => rootA.relativize(p).toString.replace('\\', '/')),
      (VectorDocumentType.values.map(t => FactFilesLayout.filePath(result.graphRunId, t)) :+
        FactFilesLayout.manifestPath(result.graphRunId)).toVector.sorted
    )
    VectorDocumentType.values.foreach { t =>
      val ids = linesOf(outRun, t).map(l => ujson.read(l)("entityId").str)
      assertEquals(ids, ids.sorted, s"${t.wireName} sorted")
      assertEquals(ids.distinct, ids, s"${t.wireName} unique")
    }
  }

  test("manifest: valid fact-files-manifest-v1; files, sizes, SHA-256; sources as in s3.json") {
    val m = Wire
      .decode[FactFilesManifest](read(outRun.resolve(FactFilesLayout.ManifestFileName)))
      .fold(e => fail(s"manifest invalid: $e"), identity)
    assertEquals(m, result.manifest)
    assertEquals(m.graphRunId, FixtureRun.result.graphRunId)
    assertEquals(m.selectedWindowId, allYears)
    assertEquals(m.fieldSources, FactFileContract.RequiredFieldSources)
    assertEquals(m.files.map(_.documentType), VectorDocumentType.values.toVector)
    m.files.foreach { f =>
      val p = rootA.resolve(f.path)
      assertEquals(Files.size(p), f.bytes, f.path)
      assertEquals(sha(p), f.sha256, f.path)
      assertEquals(linesOf(outRun, f.documentType).size.toLong, f.rowCount)
    }
    assertEquals(sha(outRun.resolve(FactFilesLayout.ManifestFileName)), result.manifestSha256)
    val s3 = Wire
      .decode[LoadManifest](
        read(local(FixtureRun.result.runDir).resolve("load-manifests/s3.json"))
      )
      .fold(e => fail(s"s3.json: $e"), identity)
    val expectedNames = Vector(
      "researcher-fact",
      "researcher",
      "community-fact",
      "venue",
      "work-fact",
      "path-fact",
      "path-evidence",
      "institution",
      "topic"
    )
    assertEquals(m.sourceTables.map(_.tableName), expectedNames)
    m.sourceTables.foreach { t =>
      val listed = s3.tables.find(_.tableName == t.tableName).get
      assertEquals(t.path, listed.path)
      assertEquals(t.schemaVersion, listed.schemaVersion)
      assertEquals(t.rowCount, listed.rowCount)
      assertEquals(t.files, listed.files)
    }
  }

  // ---- values equal the source rows ------------------------------------------------------------

  test("researcher-profile: fact equals the all-years source row; identity equals the node") {
    val src = allYearsRows("semantic-summaries/type=researcher-fact")
      .map(RecordRows.researcherFact)
      .map(f => f.researcherId -> f)
      .toMap
    val rows = decodeAll[ResearcherFactRow](outRun, VectorDocumentType.RESEARCHER_PROFILE)
    assertEquals(rows.map(_.entityId).toSet, src.keySet)
    rows.foreach { r =>
      assertEquals(r.fact, src(r.entityId))
      assertEquals(r.windowId, allYears)
      val node = researcherNodeRow(r.entityId)
      assertEquals(r.identity.mergeStatus.toString, str(node, "mergeStatus"))
      assertEquals(r.identity.identityStatus, researcherNodes(r.entityId).identityStatus)
      assertEquals(r.identity.mergeClusterSize, node.getAs[Int]("mergeClusterSize"))
      assertEquals(r.identity.identityConfidence, researcherNodes(r.entityId).identityConfidence)
      assertEquals(r.provenance, r.fact.provenance.copy(schemaVersion = SchemaVersions.FactFile))
    }
    // Hand check: "Dan Dee" and "Dan Dee 0001" merged into one researcher (cluster of 2).
    val d = rows.find(_.entityId == GraphFixture.idOfLabel("D")).get
    assertEquals(d.identity.mergeStatus, MergeStatus.MERGED)
    assertEquals(d.identity.mergeClusterSize, 2)
    // Some fixture identities are not fully resolved (UNRESOLVED or CONFLICT chains), so the
    // identity-uncertainty facts reach the profile.
    assert(rows.exists(!_.identity.fullyResolved), "expected an identity that is not resolved")
  }

  test("collaboration-community: fact equals the source row; venue names from the venue node") {
    val src = allYearsRows("semantic-summaries/type=community-fact")
      .map(RecordRows.communityFact)
      .map(f => f.communityId -> f)
      .toMap
    val venueName =
      FixtureRun.table("nodes/type=venue").map(RecordRows.venue).map(v => v.venueId -> v.name).toMap
    val rows = decodeAll[CommunityFactRow](outRun, VectorDocumentType.COLLABORATION_COMMUNITY)
    assertEquals(rows.map(_.entityId).toSet, src.keySet)
    rows.foreach { r =>
      assertEquals(r.fact, src(r.entityId))
      assertEquals(
        r.venueNames,
        r.fact.topVenues.map(_.id).distinct.flatMap(id => venueName.get(id).map(VenueName(id, _)))
      )
    }
    assert(rows.exists(_.venueNames.exists(_.name == "FX")), "the fixture venue FX is named")
  }

  test("paper-abstract: fact equals the source row; author names in order; venue name") {
    val src = allYearsRows("semantic-summaries/type=work-fact")
      .map(RecordRows.workFact)
      .map(f => f.workId -> f)
      .toMap
    val rows = decodeAll[WorkFactRow](outRun, VectorDocumentType.PAPER_ABSTRACT)
    assertEquals(rows.map(_.entityId).toSet, src.keySet)
    assert(!rows.exists(_.entityId == GraphFixture.workId(9)), "yearless W09 has no row")
    rows.foreach { r =>
      assertEquals(r.fact, src(r.entityId))
      assertEquals(r.authorCount, r.fact.teamSize)
      assertEquals(
        r.authors,
        r.fact.authorResearcherIds.map(id => AuthorName(id, researcherNodes(id).displayName))
      )
      assertEquals(
        r.venueName,
        r.fact.venueId.filter(_ == GraphFixture.venue.venueId).map(_ => GraphFixture.venue.name)
      )
    }
    // Hand check: W02 (Ann One, Ann Two, Ann Three, Bo Bridge), 4 authors.
    val w2 = rows.find(_.entityId == GraphFixture.workId(2)).get
    assertEquals(w2.authorCount, 4)
    assertEquals(w2.authors.size, 4)
  }

  test("collaboration-path: fact equals the source row; hops equal the path evidence") {
    val src = FixtureRun.table("semantic-summaries/type=path-fact").map(RecordRows.pathFact)
    val evidence = FixtureRun
      .table("path-evidence")
      .map(RecordRows.pathEvidence)
      .map(e => e.pathEvidenceId -> e)
      .toMap
    val rows = decodeAll[PathFactRow](outRun, VectorDocumentType.COLLABORATION_PATH)
    assertEquals(rows.map(_.fact).toSet, src.toSet)
    rows.foreach(r => assertEquals(r.hops, evidence(r.entityId).hops))
    // Hand check: the explicit pair C3 / A2 is three hops apart (C3 - C2 - B - A2).
    val pair = GraphFixture.explicitPathPair
    val connected = rows.find(r =>
      Set(r.fact.sourceResearcherId, r.fact.targetResearcherId) == Set(pair.a, pair.b)
    )
    assertEquals(connected.map(_.hops.size), Some(3))
    // S / D are in different components: no hops.
    val dis = GraphFixture.explicitDisconnectedPair
    val apart =
      rows.find(r => Set(r.fact.sourceResearcherId, r.fact.targetResearcherId) == Set(dis.a, dis.b))
    assertEquals(apart.map(_.hops), Some(Vector.empty))
  }

  test("topic-institution-summary: institution and topic records unchanged, all-years window") {
    val rows =
      decodeAll[TopicInstitutionFactRow](outRun, VectorDocumentType.TOPIC_INSTITUTION_SUMMARY)
    val inst = FixtureRun.table("nodes/type=institution").map(RecordRows.institution)
    val topics = FixtureRun.table("nodes/type=topic").map(RecordRows.topic)
    assertEquals(rows.flatMap(_.institution).toSet, inst.toSet)
    assertEquals(rows.flatMap(_.topic).toSet, topics.toSet)
    assert(rows.forall(_.windowId == allYears))
    assert(rows.exists(_.entityId == GraphFixture.TopicId))
  }

  // ---- determinism and refusals ----------------------------------------------------------------

  test("a re-export of the same run into a new root is byte-identical") {
    val rootB = Files.createTempDirectory("scholarchain-facts-b")
    val b = FactFilesJob.run(spark, FixtureRun.result.runDir, rootB.toString, allYears, 3)
    val runB = local(b.outRunDir)
    val a = filesUnder(outRun).map(p => outRun.relativize(p).toString -> Files.readAllBytes(p))
    val bb = filesUnder(runB).map(p => runB.relativize(p).toString -> Files.readAllBytes(p))
    assertEquals(a.map(_._1), bb.map(_._1))
    a.zip(bb).foreach { case ((n, x), (_, y)) => assert(x.sameElements(y), s"$n differs") }
    assertEquals(b.manifestSha256, result.manifestSha256)
  }

  test("an existing output root is refused and left unchanged") {
    val before = filesUnder(rootA).map(p => p -> sha(p))
    val e = intercept[IllegalStateException](
      FactFilesJob.run(spark, FixtureRun.result.runDir, rootA.toString, allYears, Partitions)
    )
    assert(e.getMessage.contains("already exists"), e.getMessage)
    assertEquals(filesUnder(rootA).map(p => p -> sha(p)), before)
  }

  test("an unknown all-years window is refused before anything is written") {
    val root = Files.createTempDirectory("scholarchain-facts-window")
    val e = intercept[IllegalStateException](
      FactFilesJob.run(spark, FixtureRun.result.runDir, root.toString, "nope", Partitions)
    )
    assert(e.getMessage.contains("not a window"), e.getMessage)
    assertEquals(filesUnder(root), Vector.empty)
  }

  test("H2: a joined table (venue) whose file differs from s3.json is refused before reading") {
    val runDir = local(FixtureRun.result.runDir)
    val copyParent = Files.createTempDirectory("scholarchain-facts-tamper")
    val copy = copyParent.resolve(runDir.getFileName.toString)
    filesUnder(runDir).foreach { p =>
      val dst = copy.resolve(runDir.relativize(p).toString)
      Files.createDirectories(dst.getParent)
      Files.copy(p, dst)
    }
    val venueFile = filesUnder(copy.resolve("nodes/type=venue"))
      .find(_.getFileName.toString.endsWith(".parquet"))
      .get
    Files.write(venueFile, Array[Byte](0), StandardOpenOption.APPEND)
    val root = Files.createTempDirectory("scholarchain-facts-tamper-out")
    val e = intercept[IllegalStateException](
      FactFilesJob.run(spark, copy.toString, root.toString, allYears, Partitions)
    )
    assert(e.getMessage.contains("type=venue"), e.getMessage)
    assert(e.getMessage.contains("bytes"), e.getMessage)
    assertEquals(filesUnder(root), Vector.empty)
  }

  // ---- H2 author cap and missing joins (synthetic source tables) -------------------------------

  private val bigTeam: Vector[String] =
    (1 to 30).toVector.map(i => GraphFixture.scId(f"Big Team $i%02d"))

  private def withBigTeam(authorIds: Vector[String], extraResearchers: Vector[String]): SourceRun =
    val src = LoadFilesJob.openSource(spark, FixtureRun.result.runDir, FactFilesJob.requiredTables)
    val nodes = src.tables("researcher")
    val template = nodes.limit(1)
    val extra = extraResearchers
      .map(id =>
        template
          .withColumn("researcherId", lit(id))
          .withColumn("displayName", lit(s"Name of $id"))
      )
      .reduce(_ union _)
    val target = col("workId") === lit(GraphFixture.workId(3)) && col("windowId") === lit(allYears)
    val works = src
      .tables("work-fact")
      .withColumn(
        "authorResearcherIds",
        when(target, array(authorIds.map(lit)*)).otherwise(col("authorResearcherIds"))
      )
      .withColumn("teamSize", when(target, lit(authorIds.size)).otherwise(col("teamSize")))
    src.copy(tables = src.tables + ("researcher" -> nodes.union(extra)) + ("work-fact" -> works))

  test("H2: paper rows carry the first 25 author names in order plus the full author count") {
    val root = Files.createTempDirectory("scholarchain-facts-bigteam")
    val r =
      FactFilesJob.writeFactFiles(spark, withBigTeam(bigTeam, bigTeam), root.toString, allYears, 2)
    val rows = decodeAll[WorkFactRow](local(r.outRunDir), VectorDocumentType.PAPER_ABSTRACT)
    val w3 = rows.find(_.entityId == GraphFixture.workId(3)).get
    assertEquals(w3.authorCount, 30)
    assertEquals(w3.fact.authorResearcherIds, bigTeam)
    assertEquals(w3.authors.map(_.researcherId), bigTeam.take(FactFileContract.MaxAuthorNames))
    assertEquals(w3.authors.map(_.displayName), bigTeam.take(25).map(id => s"Name of $id"))
  }

  test("an author without a researcher node is a contract failure: nothing is written") {
    val root = Files.createTempDirectory("scholarchain-facts-unnamed")
    val e = intercept[IllegalStateException](
      FactFilesJob.writeFactFiles(
        spark,
        withBigTeam(bigTeam.take(3), bigTeam.take(2)),
        root.toString,
        allYears,
        2
      )
    )
    assert(e.getMessage.contains("without a researcher node"), e.getMessage)
    assert(e.getMessage.contains(bigTeam(2)), e.getMessage)
    assertEquals(filesUnder(root), Vector.empty)
  }

  // ---- command line ----------------------------------------------------------------------------

  test("command line: fact-files and pair-crosscheck run alone and need --graph-run-dir") {
    val f = GraphPipelineMain.parse(Seq("--stages", "fact-files", "--graph-run-dir", "g/run=x"))
    assertEquals(f.map(_.standalone), Right(Some("fact-files" -> "g/run=x")))
    assertEquals(f.map(_.loadFilesFrom), Right(None))
    val p = GraphPipelineMain.parse(
      Seq("--stages", "pair-crosscheck", "--graph-run-dir", "d", "--crosscheck-root", "c")
    )
    assertEquals(p.map(_.standalone), Right(Some("pair-crosscheck" -> "d")))
    assertEquals(p.map(_.crosscheckRoot), Right("c"))
    assertEquals(
      GraphPipelineMain
        .parse(Seq("--stages", "pair-crosscheck", "--graph-run-dir", "d"))
        .map(_.crosscheckRoot),
      Right(GraphPipelineMain.DefaultCrosscheckRoot)
    )
    assert(GraphPipelineMain.parse(Seq("--stages", "fact-files")).isLeft)
    assert(
      GraphPipelineMain
        .parse(Seq("--stages", "fact-files,load-files", "--graph-run-dir", "d"))
        .isLeft
    )
    assert(
      GraphPipelineMain
        .parse(Seq("--stages", "fact-files", "--graph-run-dir", "d", "--crosscheck-root", "c"))
        .isLeft
    )
  }
