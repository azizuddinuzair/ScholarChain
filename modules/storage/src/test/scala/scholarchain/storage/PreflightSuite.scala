package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scholarchain.core.model.{LoadFile, LoadManifest, LoadTable, LoadTarget}
import scholarchain.core.storage.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.Fixtures.*
import scholarchain.storage.preflight.*

/** The real-data preflight on a load run built from the Phase 6 fixture: 0 violations on correct
  * files, and each check firing on a file that breaks it.
  */
class PreflightSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](
    _ => Files.createTempDirectory("sc-preflight"),
    d => Files.walk(d).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))
  )

  private val runDir = s"run=$GraphHex"

  /** Support rows of the fixture: one row (edge ID) per supporting work of each COAUTHORED_WITH. */
  private def supportEdgeIds: Vector[String] =
    PhaseSixGraph.Windows.flatMap { (wid, _) =>
      PhaseSixGraph.edges(wid).toVector.sortBy(_._1).flatMap { case ((a, b), ws) =>
        Vector.fill(ws.size)(PhaseSixGraph.edgeId(wid, a, b))
      }
    }

  /** Writes a load run and a graph run under `root`; returns (load run dir, graph run dir). */
  private def build(
      root: Path,
      edit: Vector[(String, String)] => Vector[(String, String)] = identity,
      support: Vector[String] = supportEdgeIds,
      afterManifest: Path => Unit = _ => ()
  ): (Path, Path) =
    val load = root.resolve("load").resolve(runDir)
    val elc =
      (1 to 3).map(i => DynamoContract.itemLine(linkItem(i).toItem)).mkString("", "\n", "\n")
    val files = edit(
      PhaseSixGraph.files(GraphRunId) :+ (LoadFilesLayout.EntityLinkCacheFile -> elc)
    )
    val entries = files.map { (path, text) =>
      val p = load.resolve(path)
      Files.createDirectories(p.getParent)
      Files.writeString(p, text)
      val bytes = text.getBytes(StandardCharsets.UTF_8)
      val isElc = path == LoadFilesLayout.EntityLinkCacheFile
      LoadFileEntry(
        s"$runDir/$path",
        if isElc then LoadTarget.DYNAMODB else LoadTarget.NEPTUNE,
        if isElc then DynamoTable.ENTITY_LINK_CACHE.logicalName else path.split("/")(2),
        if isElc then text.count(_ == '\n').toLong else text.count(_ == '\n').toLong - 1,
        bytes.length.toLong,
        Digests.sha256Hex(bytes)
      )
    }
    val manifest = LoadFilesManifest(
      SchemaVersions.LoadFilesManifest,
      GraphRunId,
      StorageContractVersions.all,
      entries
    )
    Files.writeString(
      load.resolve(LoadFilesLayout.ManifestFile),
      Wire.encode(manifest).fold(es => fail(es.mkString), identity)
    )
    afterManifest(load)
    // Graph run: graph-run-manifest.json (only graphRunId is read) and the support table.
    val graph = root.resolve("graph").resolve(runDir)
    val table = s"$runDir/edges/type=coauthor-support"
    val (first, second) = support.splitAt(support.size / 2)
    val parts = Vector(first, second).zipWithIndex.map { (rows, i) =>
      val rel = s"$table/window=all/part-0000$i.snappy.parquet"
      val p = root.resolve("graph").resolve(rel)
      Files.createDirectories(p.getParent)
      TinyParquet.write(
        p,
        rows.map(Some(_)),
        TinyParquet.Options(codec = 1, dictionary = i == 0, valuesPerPage = 7)
      )
      val (sha, bytes) = Digests.fileSha256Hex(p)
      LoadFile(rel, sha, bytes)
    }
    Files.writeString(
      graph.resolve("graph-run-manifest.json"),
      ujson.write(ujson.Obj("graphRunId" -> GraphRunId))
    )
    val s3 = LoadManifest(
      SchemaVersions.LoadManifest,
      GraphRunId,
      LoadTarget.S3,
      Vector(
        LoadTable(
          "coauthor-support",
          table,
          SchemaVersions.CoauthorEdgeSupport,
          Vector("window"),
          support.size.toLong,
          parts
        )
      )
    )
    Files.createDirectories(graph.resolve("load-manifests"))
    Files.writeString(
      graph.resolve("load-manifests/s3.json"),
      Wire.encode(s3).fold(es => fail(es.mkString), identity)
    )
    (load, graph)

  private def run(dirs: (Path, Path)): PreflightReport =
    Preflight.run(dirs._1, dirs._2).fold(e => fail(e), identity)

  private def kinds(r: PreflightReport): Set[String] = r.violations.byKind.map(_._1).toSet

  private def editFile(path: String)(f: String => String)(files: Vector[(String, String)]) =
    files.map((p, t) => if p == path then p -> f(t) else p -> t)

  private val Researchers = "neptune/nodes/Researcher/part-00000.csv"
  private val Coauthors = "neptune/edges/COAUTHORED_WITH/part-00000.csv"

  tmp.test("correct load files pass with 0 violations, and the counts are reported") { dir =>
    val r = run(build(dir))
    assertEquals(r.violations.byKind, Vector.empty)
    assertEquals(
      r.nodeCount,
      21L + 14 + r.files.filter(_.element == "ResearcherMetrics").map(_.rows).sum
    )
    assertEquals(r.files.find(_.element == "COAUTHORED_WITH").map(_.rows), Some(39L))
    assertEquals((r.supportRows, r.supportFiles), (supportEdgeIds.size.toLong, 2))
    assertEquals(r.coauthoredWithChecked, 39L)
    assertEquals(r.researchersByMergeStatus("REJECTED_OVERSIZE"), 4L)
    assertEquals(r.researchersByIdentityStatus("UNRESOLVED"), 4L)
    assertEquals(r.entityLinkCacheRows, 3L)
    assert(r.neptuneLoadBytes > 0 && r.totalLoadBytes > r.neptuneLoadBytes)
  }

  tmp.test(
    "a supportRowCount that differs from the support table, and support rows of no edge, are violations"
  ) { dir =>
    val missingOne = supportEdgeIds.drop(1)
    val r = run(build(dir, support = missingOne :+ ("sc:coauthor-edge:" + "f" * 64)))
    assertEquals(r.violations.byKind.toMap.get("supportRowCountMismatch"), Some(1L))
    assertEquals(r.violations.byKind.toMap.get("supportRowsWithoutEdge"), Some(1L))
  }

  tmp.test("a relationship whose end is not a node of the right label is dangling") { dir =>
    val removed = PhaseSixGraph.id("A2")
    val r = run(
      build(
        dir,
        editFile(Researchers)(t =>
          t.linesIterator.filterNot(_.startsWith(removed + ",")).mkString("", "\n", "\n")
        )
      )
    )
    assert(kinds(r)("danglingEnd") || kinds(r)("danglingStart"), r.violations.byKind.toString)
    assert(
      r.violations.samplesOf("danglingEnd").exists(_.contains(removed)) || r.violations
        .samplesOf("danglingStart")
        .exists(_.contains(removed))
    )
  }

  tmp.test(
    "duplicate node IDs, a Researcher without mergeStatus, and an unknown representative work"
  ) { dir =>
    val d = PhaseSixGraph.id("D")
    val withDup = editFile(Researchers) { t =>
      val lines = t.linesIterator.toVector
      (lines :+ lines(1)).mkString("", "\n", "\n")
    }
    val noStatus = editFile(Researchers)(t => t.replace(",MERGED,", ",,"))
    val badRep = editFile(Coauthors)(t => t.replaceFirst("dblp:conf/fx/W0", "dblp:conf/fx/X0"))
    val r = run(build(dir, withDup andThen noStatus andThen badRep))
    val k = r.violations.byKind.toMap
    assertEquals(k.get("duplicateNodeId"), Some(1L))
    assertEquals(k.get("researcherWithoutMergeStatus"), Some(1L))
    assert(r.violations.samplesOf("researcherWithoutMergeStatus").contains(d))
    assert(k.contains("requiredFieldMissing"))
    assertEquals(k.get("representativeWorkNotANode"), Some(1L))
  }

  tmp.test("a file changed after the manifest was written, and an unlisted file, are violations") {
    dir =>
      val r = run(
        build(
          dir,
          afterManifest = load => {
            Files.writeString(
              load.resolve("neptune/nodes/Work/part-00000.csv"),
              Files
                .readString(load.resolve("neptune/nodes/Work/part-00000.csv"))
                .replace("Fixture work 4", "Fixture work 4!")
            )
            Files.writeString(load.resolve("neptune/edges/extra.csv"), "x\n")
          }
        )
      )
      val k = r.violations.byKind.toMap
      assertEquals(k.get("sha256Mismatch"), Some(1L))
      assertEquals(k.get("bytesMismatch"), Some(1L))
      assertEquals(k.get("unlistedFile"), Some(1L))
  }

  tmp.test("a CR, a multi-line record, and a wrong header are violations") { dir =>
    val r = run(
      build(
        dir,
        editFile("neptune/nodes/Work/part-00000.csv") { t =>
          val lines = t.linesIterator.toVector
          (lines.head.replace("title:String", "title:Int") +: lines.tail
            .updated(0, lines(1) + "\r")
            .updated(1, lines(2).replace("Fixture work 2", "\"Fixture\nwork 2\"")))
            .mkString("", "\n", "\n")
        }
      )
    )
    val k = kinds(r)
    assert(
      k("headerMismatch") && k("carriageReturn") && k("multiLineRecord"),
      r.violations.byKind.toString
    )
  }

  tmp.test(
    "a support table file that differs from s3.json is not read: the preflight refuses to run"
  ) { dir =>
    val (load, graph) = build(dir)
    val part = Files
      .walk(dir.resolve("graph"))
      .filter(_.toString.endsWith("part-00001.snappy.parquet"))
      .findFirst
      .get
    Files.write(part, Files.readAllBytes(part) ++ Array[Byte](0))
    val r = Preflight.run(load, graph)
    assert(r.left.exists(_.contains("differs from s3.json")), r.toString)
  }

  tmp.test("the run directories must name the manifest's graph run") { dir =>
    val (load, graph) = build(dir)
    Files.writeString(
      graph.resolve("graph-run-manifest.json"),
      ujson.write(ujson.Obj("graphRunId" -> OtherRunId))
    )
    assert(Preflight.run(load, graph).left.exists(_.contains(OtherRunId)))
    assert(Preflight.run(load, graph.getParent).isLeft)
  }
