package scholarchain.storage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scholarchain.core.ids.*
import scholarchain.core.model.{LoadTarget, TimeWindow}
import scholarchain.core.storage.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.storage.graph.*
import scholarchain.storage.objectstore.*

/** Load-file fixtures for the local graph backend and the Neptune fake (the same files feed both).
  *
  *   - [[phaseSix]]: the Phase 6 fixture graph ([[PhaseSixGraph]]) plus two institutions: A1 (Ann
  *     One, an ORCID researcher) is affiliated with I200 and I100; C2 (Cy Two) with I100.
  *   - [[diamond]]: a hand-checkable tie graph in window `all-years` (IDs in this order: S < A < B
  *     < C < D < T < G < H < Z1 < Z2):
  *     {{{
  *         A (joint 1)
  *        /           \
  *     S -- B (joint 3) -- T -- G -- H        Z1 -- Z2  (another component)
  *       \- C (joint 3) -/
  *        \ D (joint 2) /
  *     }}}
  *     Four shortest S-T paths (via A, B, C, D, each 2 hops); the smallest-ID parent rule picks S,
  *     A, T. S's coauthors by joint count then ID: B, C, D, A. H is 4 hops from S.
  */
object LocalGraphFixtures:
  private def s(v: String): Option[NeptuneValue] = Some(NeptuneValue.Str(v))
  private def l(v: Long): Option[NeptuneValue] = Some(NeptuneValue.LongV(v))
  private def i(v: Int): Option[NeptuneValue] = Some(NeptuneValue.IntV(v))
  private def d(v: Double): Option[NeptuneValue] = Some(NeptuneValue.DoubleV(v))

  private def nodeLine(label: NeptuneLabel, id: String, values: Map[String, Option[NeptuneValue]]) =
    NeptuneLoadContract
      .line(
        NeptuneNodeRow(
          label,
          id,
          NeptuneLoadContract.nodeColumns(label).map(c => values.getOrElse(c.name, None))
        )
      )
      .fold(es => throw IllegalStateException(es.mkString), identity)

  private def relLine(
      t: NeptuneRelType,
      id: String,
      a: String,
      b: String,
      values: Map[String, Option[NeptuneValue]]
  ) =
    NeptuneLoadContract
      .line(
        NeptuneRelRow(
          t,
          id,
          a,
          b,
          NeptuneLoadContract.relColumns(t).map(c => values.getOrElse(c.name, None))
        )
      )
      .fold(es => throw IllegalStateException(es.mkString), identity)

  private def file(header: String, lines: Seq[String]) = (header +: lines).mkString("", "\n", "\n")

  // ---- Phase 6 graph plus institutions -----------------------------------------------------------

  val I100 = "openalex:I100"
  val I200 = "openalex:I200"

  def affiliationId(r: String, inst: String): String =
    NeptuneRelationshipId.of("AFFILIATED_WITH", r, inst, None).toOption.get

  def phaseSix(graphRunId: String): Vector[(String, String)] =
    val institutions = Vector(
      nodeLine(
        NeptuneLabel.Institution,
        I100,
        Map("name" -> s("Alpha Institute"), "countryCode" -> s("NL"))
      ),
      nodeLine(
        NeptuneLabel.Institution,
        I200,
        Map("name" -> s("Beta University"), "countryCode" -> s("DE"))
      )
    )
    val pairs = Vector(
      PhaseSixGraph.id("A1") -> I200,
      PhaseSixGraph.id("A1") -> I100,
      PhaseSixGraph.id("C2") -> I100
    )
    val affiliations = pairs.map((r, inst) =>
      relLine(NeptuneRelType.AFFILIATED_WITH, affiliationId(r, inst), r, inst, Map.empty)
    )
    PhaseSixGraph.files(graphRunId) ++ Vector(
      "neptune/nodes/Institution/part-00000.csv" ->
        file(NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Institution), institutions),
      "neptune/edges/AFFILIATED_WITH/part-00000.csv" ->
        file(NeptuneLoadContract.relHeaderLine(NeptuneRelType.AFFILIATED_WITH), affiliations)
    )

  // ---- diamond tie graph -------------------------------------------------------------------------

  val DiamondLabels: Vector[String] = Vector("S", "A", "B", "C", "D", "T", "G", "H", "Z1", "Z2")

  /** openalex:A1 ... openalex:A9, then openalex:A91 for Z2 (string order matches the labels). */
  def did(label: String): String =
    val n = DiamondLabels.indexOf(label)
    if n < 9 then s"openalex:A${n + 1}" else "openalex:A91"

  val AllYears: TimeWindow = TimeWindow(1000, 9999)

  def diamondEdge(a: String, b: String): String =
    CoauthorEdgeId.of(did(a), did(b), AllYears, PhaseSixGraph.Policy).toOption.get

  /** Coauthor pairs (smaller label first in ID order) with their joint publication counts. */
  val DiamondPairs: Vector[(String, String, Long)] = Vector(
    ("S", "A", 1L),
    ("S", "B", 3L),
    ("S", "C", 3L),
    ("S", "D", 2L),
    ("A", "T", 1L),
    ("B", "T", 1L),
    ("C", "T", 1L),
    ("D", "T", 1L),
    ("T", "G", 1L),
    ("G", "H", 1L),
    ("Z1", "Z2", 1L)
  )

  /** `nameKeys` replaces the stored `nameKeys` String of the named diamond labels (used by the
    * name-key list tests; every other researcher keeps the key of its name).
    */
  def diamond(
      graphRunId: String,
      nameKeys: Map[String, String] = Map.empty
  ): Vector[(String, String)] =
    val researchers = DiamondLabels.map { lab =>
      val name = s"Dia $lab"
      val storedKeys = nameKeys
        .get(lab)
        .orElse(NameKey.encodeList(NameKey.keysOf(Vector(name))).toOption)
      nodeLine(
        NeptuneLabel.Researcher,
        did(lab),
        Map(
          "displayName" -> s(name),
          "dblpPersonNames" -> s(NeptuneLoadContract.jsonStrings(Vector(name))),
          "nameKeys" -> storedKeys.flatMap(s),
          "externalIds" -> s("[]"),
          "mergeStatus" -> s("UNMERGED"),
          "identityStatus" -> s("ACCEPTED"),
          "identityConfidence" -> d(1.0),
          "graphRunId" -> s(graphRunId)
        )
      )
    }
    val edges = DiamondPairs.map { (a, b, joint) =>
      relLine(
        NeptuneRelType.COAUTHORED_WITH,
        diamondEdge(a, b),
        did(a),
        did(b),
        Map(
          "windowId" -> s("all-years"),
          "jointPublicationCount" -> l(joint),
          "firstCollaborationYear" -> i(2020),
          "lastCollaborationYear" -> i(2020),
          "representativeWorkIds" -> s("[]"),
          "supportRowCount" -> l(joint)
        )
      )
    }
    Vector(
      "neptune/nodes/Researcher/part-00000.csv" ->
        file(NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Researcher), researchers),
      "neptune/edges/COAUTHORED_WITH/part-00000.csv" ->
        file(NeptuneLoadContract.relHeaderLine(NeptuneRelType.COAUTHORED_WITH), edges)
    )

  // ---- writing load files ------------------------------------------------------------------------

  /** Writes `files` under `<root>/run=<hex>/` with a load-files manifest (row counts, sizes,
    * SHA-256s); `rowCountOverride` replaces the manifest row count of named files. Returns the
    * manifest SHA-256.
    */
  def writeRun(
      root: Path,
      graphRunId: String,
      files: Vector[(String, String)],
      rowCountOverride: Map[String, Long] = Map.empty
  ): String =
    val hex = graphRunId.stripPrefix("sc:run:")
    val entries = files.map { (path, text) =>
      val bytes = text.getBytes(StandardCharsets.UTF_8)
      val p = root.resolve(s"run=$hex").resolve(path)
      Files.createDirectories(p.getParent)
      Files.write(p, bytes)
      val element = path.split("/")(2)
      LoadFileEntry(
        s"run=$hex/$path",
        LoadTarget.NEPTUNE,
        element,
        rowCountOverride.getOrElse(path, text.count(_ == '\n').toLong - 1),
        bytes.length.toLong,
        Digests.sha256Hex(bytes)
      )
    }
    val manifest = LoadFilesManifest(
      SchemaVersions.LoadFilesManifest,
      graphRunId,
      StorageContractVersions.all,
      entries
    )
    val json = Wire.encode(manifest).fold(es => throw IllegalStateException(es.mkString), identity)
    val path = root.resolve(s"run=$hex").resolve("load-files-manifest.json")
    Files.writeString(path, json)
    Digests.fileSha256Hex(path)._1

  /** The local backend over `files` written to a fresh temporary root. */
  def local(
      files: Vector[(String, String)],
      settings: scholarchain.core.config.NeptuneSettings = Fixtures.storage.neptune
  ): LocalGraphStore =
    val root = Files.createTempDirectory("local-graph")
    writeRun(root, Fixtures.GraphRunId, files)
    LocalGraphStore
      .load(root, Fixtures.GraphRunId, settings, None)
      .fold(e => throw IllegalStateException(e), identity)

  /** The Neptune fake loaded with the same files (node job, then a dependent relationship job). */
  def fake(
      files: Vector[(String, String)],
      settings: scholarchain.core.config.NeptuneSettings = Fixtures.storage.neptune
  ): InMemoryGraphStore =
    val (objects, _) = ObjectStore.inMemory(Fixtures.storage.retry)
    val hex = Fixtures.GraphHex
    val prov =
      ObjectProvenance(Fixtures.GraphRunId, StorageContractVersions.NeptuneLoad, "spark:load-files")
    files.foreach { (path, text) =>
      val key = S3Layout.loadFileKey(s"run=$hex/$path").toOption.get
      objects.put(key, text.getBytes(StandardCharsets.UTF_8), prov) match
        case PutResult.Written(_) | PutResult.Unchanged(_) => ()
        case other => throw IllegalStateException(other.toString)
    }
    val g = InMemoryGraphStore(objects, settings)
    val n = S3Layout.neptuneNodesPrefix(Fixtures.GraphRunId).toOption.get
    val e = S3Layout.neptuneEdgesPrefix(Fixtures.GraphRunId).toOption.get
    val nj = g.startBulkLoad(BulkLoadRequest(n, Vector.empty)).toOption.get
    val ej = g.startBulkLoad(BulkLoadRequest(e, Vector(nj))).toOption.get
    Vector(nj, ej).foreach { j =>
      val st = g.bulkLoadStatus(j).toOption.get
      if st.state != BulkLoadState.COMPLETED then throw IllegalStateException(st.toString)
    }
    g
