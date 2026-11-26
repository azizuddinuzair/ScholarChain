package scholarchain.storage

import java.nio.charset.StandardCharsets

import scala.collection.mutable

import scholarchain.core.ids.*
import scholarchain.core.model.TimeWindow
import scholarchain.core.storage.*
import scholarchain.storage.graph.*
import scholarchain.storage.objectstore.*

/** The Phase 6 fixture graph (modules/spark GraphFixture), rebuilt with the core stable-ID
  * functions and written as neptune-load-v2 CSV, so the graph templates are tested on the same
  * researchers, works, windows, and hand-checked values (PathsSuite, CommunitySuite,
  * IdentitySuite):
  * {{{
  * W01 2001 A1 A2 A3      W02 2009 A1 A2 A3 B    W03 2010 C1 C2 C3     W04 2012 B C1 C2
  * W05 2005 D1 D          W06 2015 D1 D          W07 2015 D1 D (self-pair dropped)
  * W08 2003 S             W09 ---- A3 C3 (yearless) W10 2011 U U2      W11 2016 X X1 X2
  * W12 2017 O O1          W13 2017 O2 O3          W14 2018 L L1
  * }}}
  * ID order: C2 < C1 < A1 < S < X2 < X1 < O < C3 < B < O3 < X < D < L < U < O1 < A3 < O2 < D1 < U2
  * < L1 < A2.
  */
object PhaseSixGraph:
  val IdentityVersion = "sc-id-v1"
  val Policy = "graph-v1"
  val AllYears: (String, TimeWindow) = "all-years" -> TimeWindow(1000, 9999)
  val W2000: (String, TimeWindow) = "w2000" -> TimeWindow(2000, 2009)
  val W2010: (String, TimeWindow) = "w2010" -> TimeWindow(2010, 2019)
  val Windows: Vector[(String, TimeWindow)] = Vector(AllYears, W2000, W2010)

  private def sc(name: String): String =
    ResearcherId
      .scholarChainIdentity(IdentityVersion, CanonicalResearcherId.AnchorPrefix + name)
      .toOption
      .get

  /** label -> (researcher ID, DBLP person names, mergeStatus, identityStatus). */
  val researchers: Map[String, (String, Vector[String], String, String)] = Map(
    "A1" -> ("orcid:0000-0002-1825-0097", Vector("Ann One"), "UNMERGED", "ACCEPTED"),
    "A2" -> (sc("Ann Two"), Vector("Ann Two"), "UNMERGED", "ACCEPTED"),
    "A3" -> (sc("Ann Three"), Vector("Ann Three"), "UNMERGED", "ACCEPTED"),
    "B" -> (sc("Bo Bridge"), Vector("Bo Bridge"), "UNMERGED", "ACCEPTED"),
    "C1" -> ("orcid:0000-0001-5109-3700", Vector("Cy One"), "UNMERGED", "ACCEPTED"),
    "C2" -> ("openalex:A123", Vector("Cy Two"), "UNMERGED", "ACCEPTED"),
    "C3" -> (sc("Cy Three"), Vector("Cy Three"), "UNMERGED", "ACCEPTED"),
    "D1" -> (sc("Di One"), Vector("Di One"), "UNMERGED", "ACCEPTED"),
    "D" -> (sc("Dan Dee"), Vector("Dan Dee", "Dan Dee 0001"), "MERGED", "ACCEPTED"),
    "S" -> (sc("Sol Solo"), Vector("Sol Solo"), "UNMERGED", "ACCEPTED"),
    "U" -> (sc("Uma Un"), Vector("Uma Un"), "UNMERGED", "UNRESOLVED"),
    "U2" -> (sc("Uma Un 0002"), Vector("Uma Un 0002"), "UNMERGED", "UNRESOLVED"),
    "X" -> (sc("Xi Xu"), Vector("Xi Xu"), "REJECTED_CONFLICT", "CONFLICT"),
    "X1" -> (sc("Xi Xu 0001"), Vector("Xi Xu 0001"), "REJECTED_CONFLICT", "ACCEPTED"),
    "X2" -> (sc("Xi Xu 0002"), Vector("Xi Xu 0002"), "REJECTED_CONFLICT", "CONFLICT"),
    "O" -> (sc("Oz Ode"), Vector("Oz Ode"), "REJECTED_OVERSIZE", "ACCEPTED"),
    "O1" -> (sc("Oz Ode 0001"), Vector("Oz Ode 0001"), "REJECTED_OVERSIZE", "ACCEPTED"),
    "O2" -> (sc("Oz Ode 0002"), Vector("Oz Ode 0002"), "REJECTED_OVERSIZE", "ACCEPTED"),
    "O3" -> (sc("Oz Ode 0003"), Vector("Oz Ode 0003"), "REJECTED_OVERSIZE", "ACCEPTED"),
    "L" -> (sc("Lu Lam"), Vector("Lu Lam"), "UNMERGED", "UNRESOLVED"),
    "L1" -> (sc("Lu Lam 0001"), Vector("Lu Lam 0001"), "UNMERGED", "UNRESOLVED")
  )

  def id(label: String): String = researchers(label)._1
  lazy val labelOf: Map[String, String] = researchers.map((l, r) => r._1 -> l)
  def lbl(id: String): String = labelOf(id)

  /** Work number -> (year, author labels; D appears once per work after the merge). */
  val works: Vector[(Int, Option[Int], Vector[String])] = Vector(
    (1, Some(2001), Vector("A1", "A2", "A3")),
    (2, Some(2009), Vector("A1", "A2", "A3", "B")),
    (3, Some(2010), Vector("C1", "C2", "C3")),
    (4, Some(2012), Vector("B", "C1", "C2")),
    (5, Some(2005), Vector("D1", "D")),
    (6, Some(2015), Vector("D1", "D")),
    (7, Some(2015), Vector("D1", "D")),
    (8, Some(2003), Vector("S")),
    (9, None, Vector("A3", "C3")),
    (10, Some(2011), Vector("U", "U2")),
    (11, Some(2016), Vector("X", "X1", "X2")),
    (12, Some(2017), Vector("O", "O1")),
    (13, Some(2017), Vector("O2", "O3")),
    (14, Some(2018), Vector("L", "L1"))
  )
  def workId(n: Int): String = f"dblp:conf/fx/W$n%02d"

  /** Hand-checked communities (CommunitySuite): window -> label researcher -> members. */
  val communities: Map[String, Map[String, Set[String]]] = Map(
    "all-years" -> Map(
      "A1" -> Set("A1", "A2", "A3"),
      "C2" -> Set("B", "C1", "C2", "C3"),
      "D" -> Set("D", "D1"),
      "S" -> Set("S"),
      "U" -> Set("U", "U2"),
      "X2" -> Set("X", "X1", "X2"),
      "O" -> Set("O", "O1"),
      "O3" -> Set("O2", "O3"),
      "L" -> Set("L", "L1")
    ),
    "w2000" -> Map("A1" -> Set("A1", "A2", "A3", "B"), "D" -> Set("D", "D1"), "S" -> Set("S")),
    "w2010" -> Map(
      "C2" -> Set("B", "C1", "C2", "C3"),
      "D" -> Set("D", "D1"),
      "U" -> Set("U", "U2"),
      "X2" -> Set("X", "X1", "X2"),
      "O" -> Set("O", "O1"),
      "O3" -> Set("O2", "O3"),
      "L" -> Set("L", "L1")
    )
  )

  def window(windowId: String): TimeWindow = Windows.find(_._1 == windowId).get._2

  def communityId(windowId: String, labelResearcher: String): String =
    CommunityId.of(window(windowId), Policy, id(labelResearcher)).toOption.get

  def edgeId(windowId: String, a: String, b: String): String =
    CoauthorEdgeId.of(id(a), id(b), window(windowId), Policy).toOption.get

  private def worksIn(w: TimeWindow) =
    works.collect {
      case (n, Some(y), authors) if y >= w.startYear && y <= w.endYear => (n, y, authors)
    }

  /** Coauthor edges of a window: canonical pair -> works (number, year). */
  def edges(windowId: String): Map[(String, String), Vector[(Int, Int)]] =
    val out = mutable.Map.empty[(String, String), Vector[(Int, Int)]]
    worksIn(window(windowId)).foreach { (n, y, authors) =>
      for
        a <- authors
        b <- authors
        if id(a) < id(b)
      do out((a, b)) = out.getOrElse((a, b), Vector.empty) :+ (n, y)
    }
    out.toMap

  private def s(v: String): Option[NeptuneValue] = Some(NeptuneValue.Str(v))
  private def l(v: Long): Option[NeptuneValue] = Some(NeptuneValue.LongV(v))
  private def i(v: Int): Option[NeptuneValue] = Some(NeptuneValue.IntV(v))
  private def d(v: Double): Option[NeptuneValue] = Some(NeptuneValue.DoubleV(v))

  private def nodeRow(
      label: NeptuneLabel,
      nodeId: String,
      values: Map[String, Option[NeptuneValue]]
  ) =
    NeptuneNodeRow(
      label,
      nodeId,
      NeptuneLoadContract.nodeColumns(label).map(c => values.getOrElse(c.name, None))
    )

  private def relRow(
      t: NeptuneRelType,
      relId: String,
      a: String,
      b: String,
      values: Map[String, Option[NeptuneValue]]
  ) =
    NeptuneRelRow(
      t,
      relId,
      a,
      b,
      NeptuneLoadContract.relColumns(t).map(c => values.getOrElse(c.name, None))
    )

  private def lineOf(row: NeptuneNodeRow): String =
    NeptuneLoadContract.line(row).fold(es => throw IllegalStateException(es.mkString), identity)
  private def lineOf(row: NeptuneRelRow): String =
    NeptuneLoadContract.line(row).fold(es => throw IllegalStateException(es.mkString), identity)

  /** neptune-load-v2 files of the fixture: relative path under `run=<hex>/` -> CSV text. */
  def files(graphRunId: String): Vector[(String, String)] =
    val researcherLines =
      researchers.toVector.sortBy(_._2._1).map { case (_, (rid, names, ms, is)) =>
        lineOf(
          nodeRow(
            NeptuneLabel.Researcher,
            rid,
            Map(
              "displayName" -> s(names.head),
              "dblpPersonNames" -> s(NeptuneLoadContract.jsonStrings(names)),
              "nameKeys" -> NameKey.encodeList(NameKey.keysOf(names)).toOption.flatMap(s),
              "externalIds" -> s("[]"),
              "mergeStatus" -> s(ms),
              "identityStatus" -> s(is),
              "identityConfidence" -> d(if ms == "MERGED" then 0.95 else 1.0),
              "graphRunId" -> s(graphRunId)
            )
          )
        )
      }
    val workLines = works.map { (n, year, _) =>
      lineOf(
        nodeRow(
          NeptuneLabel.Work,
          workId(n),
          Map(
            "title" -> s(s"Fixture work $n"),
            "year" -> year.flatMap(i),
            "venueId" -> s("dblp-venue:conf/fx"),
            "dblpKey" -> s(f"conf/fx/W$n%02d")
          )
        )
      )
    }
    val metricLines = Vector.newBuilder[String]
    val hasMetrics = Vector.newBuilder[String]
    val coauthorLines = Vector.newBuilder[String]
    Windows.foreach { (wid, w) =>
      val es = edges(wid)
      es.toVector.sortBy(_._1).foreach { case ((a, b), ws) =>
        val years = ws.map(_._2)
        val reps = ws.sortBy((n, y) => (-y, workId(n))).take(2).map((n, _) => workId(n))
        coauthorLines += lineOf(
          relRow(
            NeptuneRelType.COAUTHORED_WITH,
            edgeId(wid, a, b),
            id(a),
            id(b),
            Map(
              "windowId" -> s(wid),
              "jointPublicationCount" -> l(ws.size.toLong),
              "firstCollaborationYear" -> i(years.min),
              "lastCollaborationYear" -> i(years.max),
              "representativeWorkIds" -> s(NeptuneLoadContract.jsonStrings(reps)),
              "supportRowCount" -> l(ws.size.toLong)
            )
          )
        )
      }
      val active = worksIn(w).flatMap(_._3).distinct
      active.sortBy(id).foreach { r =>
        val myWorks = worksIn(w).filter(_._3.contains(r))
        val partners = es.toVector.collect {
          case ((a, b), ws) if a == r => (b, ws.size.toLong)
          case ((a, b), ws) if b == r => (a, ws.size.toLong)
        }
        val maxTeam = myWorks.map(_._3.size - 1).max
        val community = communities(wid).collectFirst {
          case (lab, ms) if ms(r) => communityId(wid, lab)
        }
        val nodeId = ResearcherMetricsNodeId.of(id(r), wid).toOption.get
        metricLines += lineOf(
          nodeRow(
            NeptuneLabel.ResearcherMetrics,
            nodeId,
            Map(
              "researcherId" -> s(id(r)),
              "windowId" -> s(wid),
              "windowStartYear" -> i(w.startYear),
              "windowEndYear" -> i(w.endYear),
              "publicationCount" -> l(myWorks.size.toLong),
              "distinctCoauthorCount" -> l(partners.size.toLong),
              "totalCoauthorOccurrences" -> l(partners.map(_._2).sum),
              "averageCoauthorsPerPaper" -> d(
                myWorks.map(_._3.size - 1).sum.toDouble / myWorks.size
              ),
              "maximumCoauthorsOnOnePaper" -> l(maxTeam.toLong),
              "maximumTeamWorkIds" -> s(
                NeptuneLoadContract
                  .jsonStrings(myWorks.filter(_._3.size - 1 == maxTeam).map(x => workId(x._1)))
              ),
              "maximumTeamWorkCount" -> l(myWorks.count(_._3.size - 1 == maxTeam).toLong),
              "weightedDegree" -> l(partners.map(_._2).sum),
              "componentId" -> s(ComponentId.of(w, Policy, id(r)).toOption.get),
              "componentSize" -> l(1L),
              "inLargestComponent" -> Some(NeptuneValue.BoolV(false)),
              "communityId" -> community.flatMap(s),
              "graphRunId" -> s(graphRunId)
            )
          )
        )
        hasMetrics += lineOf(
          relRow(
            NeptuneRelType.HAS_METRICS,
            NeptuneRelationshipId.of("HAS_METRICS", id(r), nodeId, None).toOption.get,
            id(r),
            nodeId,
            Map("windowId" -> s(wid))
          )
        )
      }
    }
    def file(header: String, lines: Vector[String]) = (header +: lines).mkString("", "\n", "\n")
    Vector(
      "neptune/nodes/Researcher/part-00000.csv" ->
        file(NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Researcher), researcherLines),
      "neptune/nodes/Work/part-00000.csv" ->
        file(NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Work), workLines),
      "neptune/nodes/ResearcherMetrics/part-00000.csv" ->
        file(
          NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.ResearcherMetrics),
          metricLines.result()
        ),
      "neptune/edges/COAUTHORED_WITH/part-00000.csv" ->
        file(
          NeptuneLoadContract.relHeaderLine(NeptuneRelType.COAUTHORED_WITH),
          coauthorLines.result()
        ),
      "neptune/edges/HAS_METRICS/part-00000.csv" ->
        file(NeptuneLoadContract.relHeaderLine(NeptuneRelType.HAS_METRICS), hasMetrics.result())
    )

  /** Writes the fixture files into an object store under the run's load-file keys. */
  def upload(objects: ObjectStore, graphRunId: String): Unit =
    val hex = graphRunId.stripPrefix("sc:run:")
    val prov = ObjectProvenance(graphRunId, StorageContractVersions.NeptuneLoad, "spark:load-files")
    files(graphRunId).foreach { (path, text) =>
      val key = S3Layout.loadFileKey(s"run=$hex/$path").toOption.get
      objects.put(key, text.getBytes(StandardCharsets.UTF_8), prov) match
        case PutResult.Written(_) | PutResult.Unchanged(_) => ()
        case other => throw IllegalStateException(other.toString)
    }

  /** A fake graph loaded with the fixture (node job, then a dependent relationship job). */
  def loadedFake(): InMemoryGraphStore =
    val (objects, _) = ObjectStore.inMemory(Fixtures.storage.retry)
    upload(objects, Fixtures.GraphRunId)
    val g = InMemoryGraphStore(objects, Fixtures.storage.neptune)
    val n = S3Layout.neptuneNodesPrefix(Fixtures.GraphRunId).toOption.get
    val e = S3Layout.neptuneEdgesPrefix(Fixtures.GraphRunId).toOption.get
    val nj = g.startBulkLoad(BulkLoadRequest(n, Vector.empty)).toOption.get
    val ej = g.startBulkLoad(BulkLoadRequest(e, Vector(nj))).toOption.get
    Vector(nj, ej).foreach { j =>
      val st = g.bulkLoadStatus(j).toOption.get
      if st.state != BulkLoadState.COMPLETED then throw IllegalStateException(st.toString)
    }
    g
