package scholarchain.spark

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.functions.{col, lit, when}

import scholarchain.core.ids.NameKey
import scholarchain.core.model.*
import scholarchain.core.storage.*
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Phase 7 stage `load-files` on the Phase 6 fixture run: Neptune openCypher CSV, the
  * EntityLinkCache JSONL, and `load-files-manifest.json`. Every CSV file is parsed back with the
  * strict RFC 4180 parser; counts, IDs, and endpoints are checked against the fixture's Parquet
  * tables; hostile titles exercise quoting and the CR/LF replacement of ruling H3.
  */
class LoadFilesSuite extends SparkSuite:
  private def spark = SparkTestSession.spark
  private val Partitions = 2

  private lazy val loadRoot: Path = Files.createTempDirectory("scholarchain-load-files")
  private lazy val result: LoadFilesResult =
    LoadFilesJob.run(spark, FixtureRun.result.runDir, loadRoot.toString, Partitions)
  private def outRun: Path = local(result.outRunDir)
  private def hex = FixtureRun.result.graphRunId.stripPrefix("sc:run:")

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

  /** Parsed records (header first) of every part file of one element directory, per file. */
  private def csvFiles(run: Path, dir: String): Vector[(Path, Vector[Vector[String]])] =
    filesUnder(run.resolve(dir)).map { f =>
      f -> Rfc4180.parse(read(f)).fold(e => fail(s"$f does not parse as RFC 4180: $e"), identity)
    }

  /** Data records of one element as header-name -> value maps. */
  private def records(run: Path, dir: String): Vector[Map[String, String]] =
    csvFiles(run, dir).flatMap { (_, recs) =>
      val header = recs.head
      recs.tail.map(r => header.zip(r).toMap)
    }

  private def nodes(run: Path, label: NeptuneLabel) = records(run, LoadFilesLayout.nodeDir(label))
  private def rels(run: Path, t: NeptuneRelType) = records(run, LoadFilesLayout.edgeDir(t))

  private def manifest: LoadFilesManifest =
    Wire
      .decode[LoadFilesManifest](read(outRun.resolve(LoadFilesLayout.ManifestFile)))
      .fold(e => fail(s"manifest invalid: $e"), identity)

  private def str(r: org.apache.spark.sql.Row, f: String): String = r.getAs[String](f)

  // ---- pure ------------------------------------------------------------------------------------

  test("H3: every CR and LF in a string property becomes one space; other values are untouched") {
    val (out, n) = LoadFilesJob.replaceLineBreaks(
      Vector(
        Some(NeptuneValue.Str("a\nb")),
        Some(NeptuneValue.Str("c\r\nd")),
        Some(NeptuneValue.Str("e, \"f\" é")),
        None,
        Some(NeptuneValue.LongV(3L)),
        Some(NeptuneValue.Str("x;y\rz"))
      )
    )
    assertEquals(n, 3)
    assertEquals(
      out,
      Vector(
        Some(NeptuneValue.Str("a b")),
        Some(NeptuneValue.Str("c  d")),
        Some(NeptuneValue.Str("e, \"f\" é")),
        None,
        Some(NeptuneValue.LongV(3L)),
        Some(NeptuneValue.Str("x;y z"))
      )
    )
  }

  test("R1/R2: every header the job writes is openCypher-scalar: no array type, no '[]'") {
    val written = filesUnder(outRun.resolve("neptune")).filter(_.toString.endsWith(".csv"))
    val expectedFiles = NeptuneLabel.values.size + NeptuneRelType.values.size
    assert(written.size >= expectedFiles, s"${written.size} part files")
    val system = Set(":ID", ":LABEL", ":START_ID", ":END_ID", ":TYPE")
    written.foreach { f =>
      val headerLine = read(f).takeWhile(_ != '\n')
      assert(!headerLine.contains("[]"), s"$f header has an array type: $headerLine")
      val header =
        Rfc4180.parse(headerLine + "\n").fold(e => fail(s"$f: $e"), identity).head
      header.filterNot(system).foreach { h =>
        val tpe = h.substring(h.lastIndexOf(':') + 1)
        assert(h.lastIndexOf(':') > 0, s"$f: column '$h' has no type")
        assert(
          NeptuneLoadContract.OpenCypherScalarTypes.contains(tpe),
          s"$f: column '$h' has type '$tpe', not one of the openCypher scalar types"
        )
      }
    }
    // The Researcher header carries nameKeys as a single String column.
    val researcherHeaders = csvFiles(outRun, LoadFilesLayout.nodeDir(NeptuneLabel.Researcher))
      .map(_._2.head)
    assert(researcherHeaders.nonEmpty)
    researcherHeaders.foreach { h =>
      assert(h.contains("nameKeys:String"), h.toString)
      assert(!h.exists(_.startsWith("nameKeys:String[")), h.toString)
    }
  }

  test("command line: load-files runs alone, needs --graph-run-dir, and no code version") {
    val ok = GraphPipelineMain.parse(Seq("--stages", "load-files", "--graph-run-dir", "g/run=x"))
    assertEquals(ok.map(_.loadFilesFrom), Right(Some("g/run=x")))
    assertEquals(ok.map(_.stages), Right(Vector.empty))
    assert(GraphPipelineMain.parse(Seq("--stages", "load-files")).isLeft)
    assert(
      GraphPipelineMain
        .parse(
          Seq("--stages", "identity,load-files", "--graph-run-dir", "d", "--code-version", "c")
        )
        .isLeft
    )
    assert(GraphPipelineMain.parse(Seq("--code-version", "c", "--graph-run-dir", "d")).isLeft)
    assertEquals(
      GraphPipelineMain.parse(Seq("--code-version", "c")).map(_.loadFilesFrom),
      Right(None)
    )
  }

  // ---- layout and manifest ---------------------------------------------------------------------

  test("layout under <root>/run=<graph run hex>/, every file listed with rows, bytes, SHA-256") {
    assertEquals(outRun, loadRoot.resolve(s"run=$hex"))
    val m = manifest
    assertEquals(m.graphRunId, FixtureRun.result.graphRunId)
    assertEquals(m.contractVersions, StorageContractVersions.all)
    assertEquals(m, result.manifest)
    assertEquals(sha(outRun.resolve(LoadFilesLayout.ManifestFile)), result.manifestSha256)
    m.files.foreach { f =>
      val p = loadRoot.resolve(f.path)
      assertEquals((f.bytes, f.sha256), (Files.size(p), sha(p)), f.path)
      val lines = read(p).count(_ == '\n').toLong
      val expectedRows = if f.target == LoadTarget.NEPTUNE then lines - 1 else lines
      assertEquals(f.rowCount, expectedRows, f.path)
    }
    // Nothing else on disk: no hidden, checksum, marker, or staging files.
    val onDisk = filesUnder(loadRoot).map(p => loadRoot.relativize(p).toString).toSet
    assertEquals(onDisk, m.files.map(_.path).toSet + s"run=$hex/${LoadFilesLayout.ManifestFile}")
    assertEquals(
      Files.list(loadRoot).iterator().asScala.map(_.getFileName.toString).toSet,
      Set(s"run=$hex")
    )
    // One directory per label and type, part files named part-NNNNN.csv.
    NeptuneLabel.values.foreach(l => assert(m.files.exists(_.element == l.toString), l.toString))
    NeptuneRelType.values.foreach(t => assert(m.files.exists(_.element == t.toString), t.toString))
    m.files.filter(_.target == LoadTarget.NEPTUNE).foreach { f =>
      assert(
        f.path.matches(s"run=$hex/neptune/(nodes|edges)/${f.element}/part-[0-9]{5}\\.csv"),
        f.path
      )
    }
    assertEquals(
      m.files.filter(_.target == LoadTarget.DYNAMODB).map(f => (f.path, f.element)),
      Vector((s"run=$hex/${LoadFilesLayout.EntityLinkCacheFile}", "EntityLinkCache"))
    )
  }

  test("every CSV line parses back (RFC 4180) to the same values; a header in every part file") {
    val dirs = NeptuneLabel.values.toVector.map(l =>
      (LoadFilesLayout.nodeDir(l), NeptuneLoadContract.nodeHeader(l))
    ) ++
      NeptuneRelType.values.toVector.map(t =>
        (LoadFilesLayout.edgeDir(t), NeptuneLoadContract.relHeader(t))
      )
    dirs.foreach { (dir, header) =>
      val files = csvFiles(outRun, dir)
      assert(files.nonEmpty, dir)
      files.foreach { (f, recs) =>
        val text = read(f)
        assert(!text.contains('\r'), s"$f contains CR")
        assert(text.endsWith("\n"), f.toString)
        assertEquals(recs.head, header, f.toString)
        val physical = text.split("\n", -1).toVector.dropRight(1)
        assertEquals(recs.size, physical.size, s"$f: one record per physical line")
        recs.zip(physical).foreach { (r, line) =>
          assertEquals(r.size, header.size, s"$f: $line")
          assertEquals(Rfc4180.formatRecord(r), line, f.toString)
        }
        val ids = recs.tail.map(_.head)
        assertEquals(ids, ids.sorted, s"$f rows are sorted by :ID")
      }
    }
  }

  // ---- counts, IDs, endpoints ------------------------------------------------------------------

  test("node and relationship counts match the source tables") {
    val researchers = FixtureRun.table("nodes/type=researcher")
    val works = FixtureRun.table("nodes/type=work")
    val metrics = FixtureRun.table("metrics/type=researcher")
    val expected = Map(
      "Researcher" -> researchers.size.toLong,
      "Work" -> works.size.toLong,
      "Venue" -> FixtureRun.table("nodes/type=venue").size.toLong,
      "Topic" -> FixtureRun.table("nodes/type=topic").size.toLong,
      "Institution" -> FixtureRun.table("nodes/type=institution").size.toLong,
      "ResearcherMetrics" -> metrics.size.toLong,
      "AUTHORED" -> FixtureRun.table("edges/type=authored").size.toLong,
      "COAUTHORED_WITH" -> FixtureRun.table("edges/type=coauthor").size.toLong,
      "HAS_METRICS" -> metrics.size.toLong,
      "PUBLISHED_IN" -> works.count(r => r.getAs[String]("venueId") != null).toLong,
      "HAS_TOPIC" -> works.map(r => RecordRows.work(r).topicIds.distinct.size.toLong).sum,
      "AFFILIATED_WITH" -> researchers
        .map(r => RecordRows.researcher(r).institutionIds.distinct.size.toLong)
        .sum
    )
    // The fixture's hand-checked sizes (ExportSuite), and every type present.
    assertEquals(expected("Researcher"), 21L)
    assertEquals(expected("ResearcherMetrics"), 45L)
    assertEquals(expected("COAUTHORED_WITH"), 39L)
    assert(
      expected("HAS_TOPIC") >= 1L && expected("AFFILIATED_WITH") >= 1L && expected(
        "PUBLISHED_IN"
      ) >= 1L
    )
    expected.foreach { (element, n) =>
      assertEquals(result.rowsOf(element), n, element)
      val parsed = element match
        case l if NeptuneLabel.values.exists(_.toString == l) =>
          nodes(outRun, NeptuneLabel.valueOf(l)).size
        case t => rels(outRun, NeptuneRelType.valueOf(t)).size
      assertEquals(parsed.toLong, n, element)
    }
    assertEquals(result.nodeCount, NeptuneLabel.values.map(l => expected(l.toString)).sum)
    assertEquals(result.relationshipCount, NeptuneRelType.values.map(t => expected(t.toString)).sum)
  }

  test("every relationship's start and end ID is a node of its start and end label") {
    val ids = NeptuneLabel.values.map(l => l -> nodes(outRun, l).map(_(":ID")).toSet).toMap
    NeptuneRelType.values.foreach { t =>
      val rs = rels(outRun, t)
      assert(rs.nonEmpty, t.toString)
      rs.foreach { r =>
        assert(ids(t.start)(r(":START_ID")), s"$t start ${r(":START_ID")}")
        assert(ids(t.end)(r(":END_ID")), s"$t end ${r(":END_ID")}")
        assertEquals(r(":TYPE"), t.toString)
      }
    }
    // Node IDs are unique per label and across labels; relationship IDs likewise.
    val allNodeIds = NeptuneLabel.values.toVector.flatMap(l => nodes(outRun, l).map(_(":ID")))
    assertEquals(allNodeIds.distinct.size, allNodeIds.size)
    val allRelIds = NeptuneRelType.values.toVector.flatMap(t => rels(outRun, t).map(_(":ID")))
    assertEquals(allRelIds.distinct.size, allRelIds.size)
  }

  test("Neptune IDs are Spark's IDs; COAUTHORED_WITH carries the edge's support count and works") {
    assertEquals(
      nodes(outRun, NeptuneLabel.Researcher).map(_(":ID")).toSet,
      FixtureRun.table("nodes/type=researcher").map(str(_, "researcherId")).toSet
    )
    assertEquals(
      nodes(outRun, NeptuneLabel.Work).map(_(":ID")).toSet,
      FixtureRun.table("nodes/type=work").map(str(_, "workId")).toSet
    )
    val edges = FixtureRun
      .table("edges/type=coauthor")
      .map(RecordRows.coauthorEdge)
      .map(e => e.edgeId -> e)
      .toMap
    val written = rels(outRun, NeptuneRelType.COAUTHORED_WITH)
    assertEquals(written.map(_(":ID")).toSet, edges.keySet)
    written.foreach { r =>
      val e = edges(r(":ID"))
      assertEquals(r(":START_ID"), e.researcherA)
      assertEquals(r(":END_ID"), e.researcherB)
      assertEquals(r("windowId:String"), e.windowId)
      assertEquals(r("jointPublicationCount:Long"), e.jointPublicationCount.toString)
      assertEquals(r("supportRowCount:Long"), e.supportRowCount.toString)
      assertEquals(r("firstCollaborationYear:Int"), e.firstCollaborationYear.toString)
      assertEquals(r("lastCollaborationYear:Int"), e.lastCollaborationYear.toString)
      assertEquals(
        upickle.default.read[Vector[String]](r("representativeWorkIds:String")),
        e.representativeWorkIds
      )
    }
    val metricsIds = nodes(outRun, NeptuneLabel.ResearcherMetrics).map(r =>
      (r("researcherId:String"), r("windowId:String"))
    )
    assertEquals(
      metricsIds.toSet,
      FixtureRun
        .table("metrics/type=researcher")
        .map(r => (str(r, "researcherId"), str(r, "windowId")))
        .toSet
    )
  }

  test(
    "Researcher: nameKeys is one ';'-joined String that decodes back to the keys; statuses present"
  ) {
    val rs = nodes(outRun, NeptuneLabel.Researcher)
    rs.foreach { r =>
      val keys = r("nameKeys:String")
      assert(keys.nonEmpty, r(":ID"))
      val names = upickle.default.read[Vector[String]](r("dblpPersonNames:String"))
      val expectedKeys = NameKey.keysOf(names)
      // R5 round trip: the written value decodes to the keys, and the keys re-encode to it.
      assertEquals(NameKey.decodeList(keys), Right(expectedKeys), r(":ID"))
      assertEquals(NameKey.encodeList(expectedKeys), Right(keys), r(":ID"))
      assert(r("mergeStatus:String").nonEmpty && r("identityStatus:String").nonEmpty, r(":ID"))
      assertEquals(r("graphRunId:String"), FixtureRun.result.graphRunId)
    }
    // "Dan Dee" and "Dan Dee 0001" merged into one researcher with the single key "dan dee".
    val d = rs.find(_(":ID") == GraphFixture.researcherIdOf("Dan Dee")).get
    assertEquals(d("nameKeys:String"), "dan dee")
    assertEquals(d("mergeStatus:String"), "MERGED")
    assert(rs.exists(_("mergeStatus:String") == "UNMERGED"))
    assert(rs.exists(_("mergeStatus:String").startsWith("REJECTED_")))
  }

  test("R5: a multi-key Researcher row is written as one ';'-joined String that round-trips") {
    // The fixture's researchers each have one name key, so take one and give it several names.
    val base = FixtureRun
      .table("nodes/type=researcher")
      .map(RecordRows.researcher)
      .minBy(_.researcherId)
    val names = Vector("Josiah Carberry", "J. Carberry", "Jöns, \"Jo\" Ångström")
    val expectedKeys = NameKey.keysOf(names)
    assert(expectedKeys.size == 3, expectedKeys.toString)
    val row = NeptuneLoadContract
      .researcherNode(base.copy(dblpPersonNames = names))
      .fold(e => fail(s"researcherNode: $e"), identity)
    val enc = LoadFilesJob.encodeNode(row)
    assert(enc.error == null, enc.error)
    val header = NeptuneLoadContract.nodeHeader(NeptuneLabel.Researcher)
    val fields = Rfc4180.parse(enc.line + "\n").fold(e => fail(e.toString), identity).head
    val r = header.zip(fields).toMap
    val written = r("nameKeys:String")
    assertEquals(written, expectedKeys.mkString(NeptuneLoadContract.NameKeysDelimiter))
    assertEquals(written.count(_ == ';'), 2)
    assertEquals(NameKey.decodeList(written), Right(expectedKeys))
    assertEquals(NameKey.encodeList(expectedKeys), Right(written))
    // No researcher name produces a key holding the delimiter, so the encoding is unambiguous.
    assert(expectedKeys.forall(k => !k.contains(NeptuneLoadContract.NameKeysDelimiter)))
  }

  test("EntityLinkCache holds exactly the non-UNMERGED mentions, sorted, as valid DynamoDB items") {
    val lines = read(outRun.resolve(LoadFilesLayout.EntityLinkCacheFile))
      .split("\n")
      .toVector
      .filter(_.nonEmpty)
    val items = lines.map(l =>
      DynamoContract
        .parseItemLine(l)
        .flatMap(EntityLinkCacheItem.fromItem)
        .fold(e => fail(s"invalid item $l: $e"), identity)
    )
    val resolutions = FixtureRun.table("edges/type=resolves-to").map(RecordRows.mentionResolution)
    val expected = resolutions.filter(_.mergeStatus != MergeStatus.UNMERGED)
    assert(expected.nonEmpty && expected.size < resolutions.size, "fixture has both kinds")
    assertEquals(
      items.map(i => (i.mentionId, i.researcherId)).toSet,
      expected.map(m => (m.mentionId, m.researcherId)).toSet
    )
    assertEquals(items.size, expected.size)
    assert(items.forall(_.mergeStatus != MergeStatus.UNMERGED))
    assert(items.forall(_.graphRunId == FixtureRun.result.graphRunId))
    assertEquals(items.map(_.mentionId), items.map(_.mentionId).sorted)
    assertEquals(result.rowsOf("EntityLinkCache"), expected.size.toLong)
  }

  // ---- write guards ----------------------------------------------------------------------------

  test("an existing run directory is never overwritten; output inside the graph run is refused") {
    val before = filesUnder(outRun).map(p => p -> sha(p))
    val again = intercept[IllegalStateException](
      LoadFilesJob.run(spark, FixtureRun.result.runDir, loadRoot.toString, Partitions)
    )
    assert(again.getMessage.contains("already exists"), again.getMessage)
    assertEquals(filesUnder(outRun).map(p => p -> sha(p)), before)

    val graphRun = local(FixtureRun.result.runDir)
    val inside = intercept[IllegalStateException](
      LoadFilesJob.run(spark, FixtureRun.result.runDir, graphRun.toString, Partitions)
    )
    assert(inside.getMessage.contains("must not lie inside"), inside.getMessage)
    assert(!Files.exists(graphRun.resolve(s"run=$hex")))
  }

  test("the source run is verified against its manifests before any row is read") {
    val copy = Files.createTempDirectory("scholarchain-load-src").resolve(s"run=$hex")
    val graphRun = local(FixtureRun.result.runDir)
    filesUnder(graphRun).foreach { p =>
      val dst = copy.resolve(graphRun.relativize(p).toString)
      Files.createDirectories(dst.getParent)
      Files.copy(p, dst)
    }
    // Tamper with one listed researcher Parquet file: its SHA-256 no longer matches.
    val victim =
      filesUnder(copy.resolve("nodes/type=researcher")).find(_.toString.endsWith(".parquet")).get
    Files.write(victim, Files.readAllBytes(victim) ++ Array[Byte](0))
    val e = intercept[IllegalStateException](LoadFilesJob.openSource(spark, copy.toString))
    assert(
      e.getMessage.contains("bytes, the manifest") || e.getMessage.contains("SHA-256"),
      e.getMessage
    )
  }

  // ---- hostile values ----------------------------------------------------------------------------

  private val hostile: Vector[(String, String)] = Vector(
    "Commas, in, a title" -> "Commas, in, a title",
    "He said \"hi\", twice" -> "He said \"hi\", twice",
    "Line one\nLine two" -> "Line one Line two",
    "CRLF\r\nend\rx" -> "CRLF  end x",
    "Ünïcödé 日本語 — “curly” ‘quotes’ ß" -> "Ünïcödé 日本語 — “curly” ‘quotes’ ß",
    " leading and trailing " -> " leading and trailing ",
    "back\\slash \\\"q\\\"" -> "back\\slash \\\"q\\\""
  )

  private def withTitles(src: SourceRun, titles: Map[String, String]): SourceRun =
    val works = src.tables("work")
    val titled = titles.foldLeft(col("title")) { case (acc, (id, t)) =>
      when(col("workId") === lit(id), lit(t)).otherwise(acc)
    }
    src.copy(tables = src.tables + ("work" -> works.withColumn("title", titled)))

  test("hostile titles: quoting is RFC 4180, CR and LF become spaces (counted), the rest is kept") {
    val src = LoadFilesJob.openSource(spark, FixtureRun.result.runDir)
    val ids = FixtureRun.table("nodes/type=work").map(str(_, "workId")).sorted.take(hostile.size)
    val root = Files.createTempDirectory("scholarchain-load-hostile")
    val r = LoadFilesJob.writeLoadFiles(
      spark,
      withTitles(src, ids.zip(hostile.map(_._1)).toMap),
      root.toString,
      Partitions
    )
    val run = local(r.outRunDir)
    val byId = nodes(run, NeptuneLabel.Work).map(w => w(":ID") -> w("title:String")).toMap
    ids.zip(hostile.map(_._2)).foreach((id, expected) => assertEquals(byId(id), expected, id))
    assertEquals(r.elements.find(_.element == "Work").get.replacedValues, 2L)
    assertEquals(r.elements.filterNot(_.element == "Work").map(_.replacedValues).sum, 0L)
    val text =
      filesUnder(run.resolve(LoadFilesLayout.nodeDir(NeptuneLabel.Work))).map(read).mkString
    assert(text.contains("\"He said \"\"hi\"\", twice\""), "embedded quotes are doubled")
    assert(text.contains("\"Commas, in, a title\""))
    assert(text.contains("\" leading and trailing \""))
    assert(!text.contains('\r'))
    assertEquals(r.rowsOf("Work"), byId.size.toLong)
  }

  test("a row that fails the contract stops the export before anything is written") {
    val src = LoadFilesJob.openSource(spark, FixtureRun.result.runDir)
    val id = FixtureRun.table("nodes/type=work").map(str(_, "workId")).min
    val root = Files.createTempDirectory("scholarchain-load-bad")
    val e = intercept[IllegalStateException](
      LoadFilesJob.writeLoadFiles(
        spark,
        withTitles(src, Map(id -> "\r\n")),
        root.toString,
        Partitions
      )
    )
    assert(e.getMessage.contains("Work: rows failing the contract: 1"), e.getMessage)
    assert(e.getMessage.contains("nothing was written"), e.getMessage)
    assertEquals(Files.list(root).count(), 0L)
  }

  test("a relationship whose end node does not exist stops the export (no dangling edges)") {
    val src = LoadFilesJob.openSource(spark, FixtureRun.result.runDir)
    val works = src.tables("work")
    val first = FixtureRun.table("nodes/type=work").map(str(_, "workId")).min
    val bad = src.copy(tables =
      src.tables + ("work" -> works.withColumn(
        "venueId",
        when(col("workId") === lit(first), lit("dblp-venue:conf/missing")).otherwise(col("venueId"))
      ))
    )
    val root = Files.createTempDirectory("scholarchain-load-dangling")
    val e = intercept[IllegalStateException](
      LoadFilesJob.writeLoadFiles(spark, bad, root.toString, Partitions)
    )
    assert(e.getMessage.contains("PUBLISHED_IN: end IDs without a Venue node: 1"), e.getMessage)
    assert(e.getMessage.contains("dblp-venue:conf/missing"), e.getMessage)
    assertEquals(Files.list(root).count(), 0L)
  }
