package scholarchain.storage

import scala.collection.mutable

import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.http.SdkHttpResponse
import software.amazon.awssdk.services.neptunedata.model.NeptunedataException

import scholarchain.core.config.NeptuneSettings
import scholarchain.core.ids.*
import scholarchain.core.model.TimeWindow
import scholarchain.core.storage.*
import scholarchain.storage.graph.*

/** A small hand-checkable graph in neptune-load-v2 form for the GraphStore contract (Phase 14
  * retrieval repair, step 2). Window W = `y2015-2026` (the window-ID form of the real load):
  * {{{
  *     P (Pia Park) --3-- Q (Quinn Qi)
  *       |                  |
  *       1                  1
  *       |                  |
  *     R (Rae Roe)  --1--  S (Pia Park, a second researcher with the same name)
  *
  *     U (Uli Ute): no edge in W; one edge P--U in window W2 = y1900-2004.
  * }}}
  * IDs in order P < Q < R < S < U. Expected answers (hand-checked):
  *   - T2 "pia park": P, S (ambiguous name). Q's `nameKeys` holds two keys `;`-joined.
  *   - T4 P in W: Q (joint 3), R (joint 1).
  *   - T5 P -> S in W: two 2-hop paths (via Q and via R); the smallest-ID parent rule picks P, Q,
  *     S; 2 shortest paths seen. P -> U in W: not connected.
  *   - Metrics in W (publications, distinct coauthors, weighted degree, max team): P (4, 2, 4, 2),
  *     Q (3, 2, 4, 2), R (2, 2, 2, 1), S (2, 2, 2, 1). Communities: C1 = {P, Q}, C2 = {R, S}.
  *   - T7 WEIGHTED_DEGREE top 3: P (4), Q (4), R (2); PUBLICATIONS top 3: P, Q, R (R before S on
  *     the tie, by ID); DISTINCT_COAUTHORS top 3: P, Q, R (all 2, by ID).
  *   - T8 W01; T9 P: institution I9.
  */
object ParityGraph:
  val Policy = "graph-v1"
  val W = "y2015-2026"
  val WWindow: TimeWindow = TimeWindow(2015, 2026)
  val W2 = "y1900-2004"
  val W2Window: TimeWindow = TimeWindow(1900, 2004)

  val P = "openalex:A101"
  val Q = "openalex:A102"
  val R = "openalex:A103"
  val S = "openalex:A104"
  val U = "openalex:A105"
  val Missing = "openalex:A999"

  val Work1 = "dblp:conf/px/W01"
  val Work2 = "dblp:conf/px/W02"
  val Inst = "openalex:I9"

  val QNames: Vector[String] = Vector("Quinn Qi", "Quinn Q. Qi")
  def keysOf(names: Vector[String]): String = NameKey.encodeList(NameKey.keysOf(names)).toOption.get

  private def s(v: String): Option[NeptuneValue] = Some(NeptuneValue.Str(v))
  private def l(v: Long): Option[NeptuneValue] = Some(NeptuneValue.LongV(v))
  private def i(v: Int): Option[NeptuneValue] = Some(NeptuneValue.IntV(v))
  private def d(v: Double): Option[NeptuneValue] = Some(NeptuneValue.DoubleV(v))
  private def b(v: Boolean): Option[NeptuneValue] = Some(NeptuneValue.BoolV(v))

  def window(w: String): TimeWindow = if w == W then WWindow else W2Window
  def edgeId(w: String, a: String, c: String): String =
    CoauthorEdgeId.of(a, c, window(w), Policy).toOption.get
  def communityId(w: String, rep: String): String =
    CommunityId.of(window(w), Policy, rep).toOption.get
  def metricsId(r: String, w: String): String = ResearcherMetricsNodeId.of(r, w).toOption.get
  def hasMetricsId(r: String, w: String): String =
    NeptuneRelationshipId.of("HAS_METRICS", r, metricsId(r, w), None).toOption.get
  val AffiliationId: String =
    NeptuneRelationshipId.of("AFFILIATED_WITH", P, Inst, None).toOption.get

  val C1: String = communityId(W, P)
  val C2: String = communityId(W, R)
  val C3: String = communityId(W2, P)

  /** One node or relationship with its typed values (None = absent, as an empty CSV field). */
  final case class N(label: NeptuneLabel, id: String, values: Map[String, Option[NeptuneValue]])
  final case class E(
      t: NeptuneRelType,
      id: String,
      start: String,
      end: String,
      values: Map[String, Option[NeptuneValue]]
  )

  def researcher(id: String, names: Vector[String], keys: String): N = N(
    NeptuneLabel.Researcher,
    id,
    Map(
      "displayName" -> s(names.head),
      "dblpPersonNames" -> s(NeptuneLoadContract.jsonStrings(names)),
      "nameKeys" -> s(keys),
      "externalIds" -> s("[]"),
      "mergeStatus" -> s("UNMERGED"),
      "identityStatus" -> s("ACCEPTED"),
      "identityConfidence" -> d(if id == Q then 0.875 else 1.0),
      "graphRunId" -> s(Fixtures.GraphRunId)
    )
  )

  val researchers: Vector[N] = Vector(
    researcher(P, Vector("Pia Park"), keysOf(Vector("Pia Park"))),
    researcher(Q, QNames, keysOf(QNames)),
    researcher(R, Vector("Rae Roe"), keysOf(Vector("Rae Roe"))),
    researcher(S, Vector("Pia Park"), keysOf(Vector("Pia Park"))),
    researcher(U, Vector("Uli Ute"), keysOf(Vector("Uli Ute")))
  )

  /** (researcher, window, publications, distinct, weighted degree, max team, community). */
  val metricRows: Vector[(String, String, Long, Long, Long, Long, String)] = Vector(
    (P, W, 4L, 2L, 4L, 2L, C1),
    (Q, W, 3L, 2L, 4L, 2L, C1),
    (R, W, 2L, 2L, 2L, 1L, C2),
    (S, W, 2L, 2L, 2L, 1L, C2),
    (P, W2, 1L, 1L, 1L, 1L, C3),
    (U, W2, 1L, 1L, 1L, 1L, C3)
  )

  val metrics: Vector[N] = metricRows.map { (r, w, pubs, distinct, wd, team, c) =>
    N(
      NeptuneLabel.ResearcherMetrics,
      metricsId(r, w),
      Map(
        "researcherId" -> s(r),
        "windowId" -> s(w),
        "windowStartYear" -> i(window(w).startYear),
        "windowEndYear" -> i(window(w).endYear),
        "publicationCount" -> l(pubs),
        "distinctCoauthorCount" -> l(distinct),
        "totalCoauthorOccurrences" -> l(wd),
        "averageCoauthorsPerPaper" -> d(1.5),
        "maximumCoauthorsOnOnePaper" -> l(team),
        "maximumTeamWorkIds" -> s(NeptuneLoadContract.jsonStrings(Vector(Work2))),
        "maximumTeamWorkCount" -> l(1L),
        "weightedDegree" -> l(wd),
        "componentId" -> s(ComponentId.of(window(w), Policy, P).toOption.get),
        "componentSize" -> l(4L),
        "inLargestComponent" -> b(w == W),
        "communityId" -> s(c),
        "communitySize" -> l(2L),
        "crossCommunityDegree" -> l(1L),
        "coreness" -> i(1),
        "graphRunId" -> s(Fixtures.GraphRunId)
      )
    )
  }

  val works: Vector[N] = Vector(
    N(
      NeptuneLabel.Work,
      Work1,
      Map("title" -> s("Parity work one"), "year" -> i(2020), "dblpKey" -> s("conf/px/W01"))
    ),
    N(
      NeptuneLabel.Work,
      Work2,
      Map("title" -> s("Parity work two"), "year" -> i(2021), "dblpKey" -> s("conf/px/W02"))
    )
  )

  val institutions: Vector[N] = Vector(
    N(
      NeptuneLabel.Institution,
      Inst,
      Map("name" -> s("Parity Institute"), "countryCode" -> s("NL"))
    )
  )

  /** (window, a, b, joint) with a < b. */
  val pairs: Vector[(String, String, String, Long)] = Vector(
    (W, P, Q, 3L),
    (W, P, R, 1L),
    (W, Q, S, 1L),
    (W, R, S, 1L),
    (W2, P, U, 1L)
  )

  val coauthorEdges: Vector[E] = pairs.map { (w, a, c, joint) =>
    E(
      NeptuneRelType.COAUTHORED_WITH,
      edgeId(w, a, c),
      a,
      c,
      Map(
        "windowId" -> s(w),
        "jointPublicationCount" -> l(joint),
        "firstCollaborationYear" -> i(2020),
        "lastCollaborationYear" -> i(2021),
        "representativeWorkIds" -> s(NeptuneLoadContract.jsonStrings(Vector(Work1))),
        "supportRowCount" -> l(joint)
      )
    )
  }

  val hasMetrics: Vector[E] = metricRows.map { (r, w, _, _, _, _, _) =>
    E(NeptuneRelType.HAS_METRICS, hasMetricsId(r, w), r, metricsId(r, w), Map("windowId" -> s(w)))
  }

  val affiliations: Vector[E] =
    Vector(E(NeptuneRelType.AFFILIATED_WITH, AffiliationId, P, Inst, Map.empty))

  private def nodeLine(n: N): String =
    NeptuneLoadContract
      .line(
        NeptuneNodeRow(
          n.label,
          n.id,
          NeptuneLoadContract.nodeColumns(n.label).map(c => n.values.getOrElse(c.name, None))
        )
      )
      .fold(es => throw IllegalStateException(es.mkString), identity)

  private def relLine(e: E): String =
    NeptuneLoadContract
      .line(
        NeptuneRelRow(
          e.t,
          e.id,
          e.start,
          e.end,
          NeptuneLoadContract.relColumns(e.t).map(c => e.values.getOrElse(c.name, None))
        )
      )
      .fold(es => throw IllegalStateException(es.mkString), identity)

  private def file(header: String, lines: Seq[String]) = (header +: lines).mkString("", "\n", "\n")

  /** neptune-load-v2 files of the graph: relative path -> CSV text. */
  val files: Vector[(String, String)] = Vector(
    "neptune/nodes/Researcher/part-00000.csv" ->
      file(NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Researcher), researchers.map(nodeLine)),
    "neptune/nodes/ResearcherMetrics/part-00000.csv" ->
      file(
        NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.ResearcherMetrics),
        metrics.map(nodeLine)
      ),
    "neptune/nodes/Work/part-00000.csv" ->
      file(NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Work), works.map(nodeLine)),
    "neptune/nodes/Institution/part-00000.csv" ->
      file(
        NeptuneLoadContract.nodeHeaderLine(NeptuneLabel.Institution),
        institutions.map(nodeLine)
      ),
    "neptune/edges/COAUTHORED_WITH/part-00000.csv" ->
      file(
        NeptuneLoadContract.relHeaderLine(NeptuneRelType.COAUTHORED_WITH),
        coauthorEdges.map(relLine)
      ),
    "neptune/edges/HAS_METRICS/part-00000.csv" ->
      file(NeptuneLoadContract.relHeaderLine(NeptuneRelType.HAS_METRICS), hasMetrics.map(relLine)),
    "neptune/edges/AFFILIATED_WITH/part-00000.csv" ->
      file(
        NeptuneLoadContract.relHeaderLine(NeptuneRelType.AFFILIATED_WITH),
        affiliations.map(relLine)
      )
  )

  // ---- the recorded Neptune responses ----------------------------------------------------------

  private val nodeById: Map[String, N] =
    (researchers ++ metrics ++ works ++ institutions).map(n => n.id -> n).toMap
  private val edgeById: Map[String, E] = (coauthorEdges ++ affiliations).map(e => e.id -> e).toMap

  /** A property value as Neptune's openCypher HTTPS endpoint returns it (numbers as JSON numbers,
    * booleans as JSON booleans).
    */
  private def json(v: NeptuneValue): ujson.Value = v match
    case NeptuneValue.Str(x)     => ujson.Str(x)
    case NeptuneValue.IntV(x)    => ujson.Num(x.toDouble)
    case NeptuneValue.LongV(x)   => ujson.Num(x.toDouble)
    case NeptuneValue.DoubleV(x) => ujson.Num(x)
    case NeptuneValue.BoolV(x)   => ujson.Bool(x)

  def props(values: Map[String, Option[NeptuneValue]]): ujson.Obj =
    ujson.Obj.from(values.toVector.sortBy(_._1).collect { case (k, Some(v)) => k -> json(v) })

  private def nodeRow(id: String) = ujson.Obj("nodeId" -> id, "props" -> props(nodeById(id).values))
  private def withMetrics(r: String, w: String) =
    ujson.Obj(
      "nodeId" -> r,
      "props" -> props(nodeById(r).values),
      "metricsId" -> metricsId(r, w),
      "metricsProps" -> props(nodeById(metricsId(r, w)).values)
    )
  private def edgeCols(e: E): Seq[(String, ujson.Value)] = Seq(
    "edgeId" -> ujson.Str(e.id),
    "startId" -> ujson.Str(e.start),
    "endId" -> ujson.Str(e.end),
    "edgeProps" -> props(e.values)
  )

  private def coauthorRow(r: String, w: String, c: String): ujson.Obj =
    val (a, z) = if r < c then (r, c) else (c, r)
    val e = edgeById(edgeId(w, a, z))
    ujson.Obj.from(
      Seq("coauthorId" -> ujson.Str(c), "coauthorProps" -> props(nodeById(c).values)) ++ edgeCols(e)
    )

  /** The recorded rows of one openCypher call (before Neptune's LIMIT): hand-listed per template
    * and key parameters, in the order Neptune returns them.
    */
  def recordedRows(template: String, p: ujson.Value): Option[Vector[ujson.Value]] =
    def str(k: String) = p.obj.get(k).flatMap(_.strOpt).getOrElse("")
    template match
      case "GUARD_RESEARCHER_GRAPH_RUN_IDS" =>
        Some(Vector(ujson.Obj("graphRunId" -> Fixtures.GraphRunId)))
      case "T1_RESEARCHER_BY_ID" =>
        Some(
          nodeById
            .get(str("researcherId"))
            .filter(_.label == NeptuneLabel.Researcher)
            .toVector
            .map(n => nodeRow(n.id))
        )
      case "T2_RESEARCHERS_BY_NAME_KEY" =>
        val k = str("nameKey")
        Some(
          (if k == "pia park" then Vector(P, S)
           else if NameKey.decodeList(keysOf(QNames)).toOption.get.contains(k) then Vector(Q)
           else if k == "rae roe" then Vector(R)
           else Vector.empty) .map(nodeRow)
        )
      case "T3_METRICS_BY_RESEARCHER_AND_WINDOW" =>
        Some(
          nodeById
            .get(str("metricsNodeId"))
            .filter(_.label == NeptuneLabel.ResearcherMetrics)
            .toVector
            .map(n => nodeRow(n.id))
        )
      case "T4_COAUTHORS_IN_WINDOW" =>
        (str("researcherId"), str("windowId")) match
          case (P, W)  => Some(Vector(coauthorRow(P, W, Q), coauthorRow(P, W, R)))
          case (Q, W)  => Some(Vector(coauthorRow(Q, W, P), coauthorRow(Q, W, S)))
          case (P, W2) => Some(Vector(coauthorRow(P, W2, U)))
          case _       => Some(Vector.empty)
      case "T5_PATH_EDGES" =>
        // Returned in reverse request order: the adapter must order edges by the path.
        Some(
          p("edgeIds").arr.toVector.reverse
            .flatMap(x => edgeById.get(x.str))
            .map(e => ujson.Obj.from(edgeCols(e)))
        )
      case "T6_COMMUNITY_MEMBERS" =>
        (str("communityId"), str("windowId")) match
          case (C1, W) => Some(Vector(withMetrics(P, W), withMetrics(Q, W)))
          case (C2, W) => Some(Vector(withMetrics(R, W), withMetrics(S, W)))
          case _       => Some(Vector.empty)
      case t if t.startsWith("T7_TOP_RESEARCHERS:") =>
        val metric = RankMetric.valueOf(t.stripPrefix("T7_TOP_RESEARCHERS:"))
        val order: Vector[String] =
          if str("windowId") != W then Vector.empty
          else
            metric match
              case RankMetric.WEIGHTED_DEGREE | RankMetric.PUBLICATIONS |
                  RankMetric.DISTINCT_COAUTHORS | RankMetric.MAX_TEAM_SIZE |
                  RankMetric.TOTAL_COAUTHOR_OCCURRENCES | RankMetric.CROSS_COMMUNITY_DEGREE |
                  RankMetric.CORENESS | RankMetric.AVERAGE_COAUTHORS_PER_PAPER =>
                Vector(P, Q, R, S)
              case RankMetric.PARTICIPATION_COEFFICIENT => Vector.empty
        Some(order.map { r =>
          val row = withMetrics(r, W)
          row("value") = props(nodeById(metricsId(r, W)).values)(metric.property)
          row
        })
      case "T8_WORK_BY_ID" =>
        Some(
          nodeById
            .get(str("workId"))
            .filter(_.label == NeptuneLabel.Work)
            .toVector
            .map(n => nodeRow(n.id))
        )
      case "T9_INSTITUTIONS_OF_RESEARCHER" =>
        if str("researcherId") == P then
          val e = edgeById(AffiliationId)
          Some(
            Vector(
              ujson.Obj.from(
                Seq(
                  "institutionId" -> ujson.Str(Inst),
                  "institutionProps" -> props(nodeById(Inst).values)
                ) ++ edgeCols(e)
              )
            )
          )
        else Some(Vector.empty)
      case _ => None

  /** The recorded Gremlin paths of one T5 level, as alternating vertex and edge IDs. Returned in
    * reverse tie-break order (the adapter must not depend on response order).
    */
  def recordedPaths(src: String, tgt: String, w: String, depth: Int): Vector[Vector[String]] =
    (src, tgt, w, depth) match
      case (P, S, W, 2) =>
        Vector(
          Vector(P, edgeId(W, P, R), R, edgeId(W, R, S), S),
          Vector(P, edgeId(W, P, Q), Q, edgeId(W, Q, S), S)
        )
      case (P, Q, W, 1) => Vector(Vector(P, edgeId(W, P, Q), Q))
      case (Q, P, W, 1) => Vector(Vector(Q, edgeId(W, P, Q), P))
      case _            => Vector.empty

  // ---- template identification -----------------------------------------------------------------

  private val byText: Map[String, String] =
    GraphTemplates.CypherTexts.map((t, q) => q -> t.toString) ++
      GraphTemplates.TopResearcherTexts.map((m, q) => q -> s"T7_TOP_RESEARCHERS:$m")

  /** The allowlist name of a query text (T7 texts carry their metric). */
  def templateOf(text: String): Option[String] = byText.get(text)

  private val GremlinT5 =
    ("g\\.with\\('evaluationTimeout', ([0-9]+)L\\)\\.V\\('([A-Za-z0-9:._\\-]+)'\\)" +
      "\\.hasLabel\\('Researcher'\\)\\.repeat\\(bothE\\('COAUTHORED_WITH'\\)" +
      "\\.has\\('windowId', '([a-z0-9\\-]+)'\\)\\.otherV\\(\\)\\.hasLabel\\('Researcher'\\)" +
      "\\.simplePath\\(\\)\\)\\.times\\(([0-9]+)\\)\\.hasId\\('([A-Za-z0-9:._\\-]+)'\\)" +
      "\\.path\\(\\)\\.by\\(T\\.id\\)\\.limit\\(([0-9]+)\\)").r

  /** (evaluation timeout, source, window, depth, target, limit) of a T5 text. */
  def parseT5(text: String): Option[(Long, String, String, Int, String, Int)] = text match
    case GremlinT5(t, src, w, d, tgt, c) => Some((t.toLong, src, w, d.toInt, tgt, c.toInt))
    case _                               => None

  // ---- stores ----------------------------------------------------------------------------------

  def local(settings: NeptuneSettings = Fixtures.storage.neptune): LocalGraphStore =
    LocalGraphFixtures.local(files, settings)

  def inMemory(settings: NeptuneSettings = Fixtures.storage.neptune): InMemoryGraphStore =
    LocalGraphFixtures.fake(files, settings)

/** One request as the recorded-response client saw it (the operation's HTTPS path and JSON body).
  */
final case class SeenRequest(method: String, path: String, body: ujson.Value):
  def cypherText: Option[String] =
    body.objOpt.flatMap(o => o.get("query").orElse(o.get("openCypherQuery"))).flatMap(_.strOpt)
  def cypherParams: ujson.Value =
    body.objOpt
      .flatMap(_.get("parameters"))
      .flatMap(_.strOpt)
      .map(ujson.read(_))
      .getOrElse(ujson.Obj())
  def gremlinText: Option[String] =
    body.objOpt.flatMap(o => o.get("gremlin").orElse(o.get("gremlinQuery"))).flatMap(_.strOpt)

/** One recorded Neptune HTTPS response: status, JSON body, and the error code Neptune sends with an
  * error status (the `code` field and `x-amzn-ErrorType` header). `failWith` raises a client-side
  * SDK failure instead (an API call timeout, a connection failure).
  */
final case class RecordedResponse(
    status: Int,
    body: String,
    errorCode: Option[String] = None,
    failWith: Option[() => Throwable] = None
)

object RecordedResponse:
  def ok(body: ujson.Value): RecordedResponse = RecordedResponse(200, ujson.write(body))

  /** A Neptune error response (`code`, `requestId`, `detailedMessage`). */
  def error(status: Int, code: String, detail: String): RecordedResponse =
    RecordedResponse(
      status,
      ujson.write(ujson.Obj("code" -> code, "requestId" -> "req-1", "detailedMessage" -> detail)),
      Some(code)
    )

  /** A client-side SDK failure (no HTTP response). */
  def raise(e: => Throwable): RecordedResponse = RecordedResponse(0, "", None, Some(() => e))

/** A recorded-response Neptune client: it answers each request with a recorded HTTPS response the
  * way the live [[SdkNeptuneDataClient]] would surface it, with no SDK client and no network:
  *   - 200: the body's `results` (openCypher) or `result` (Gremlin) object, sent through the SDK
  *     document conversion ([[SdkDocuments]]) that the live client applies;
  *   - an error status: the SDK service exception the SDK builds from it (status code, error code,
  *     and the store's detailed message), or a recorded client-side failure;
  *   - every failure passes through the live client's classification
  *     ([[SdkNeptuneDataClient.classified]]), so the adapter receives exactly what the live client
  *     throws.
  */
final class RecordedNeptuneClient(respond: SeenRequest => RecordedResponse)
    extends NeptuneDataClient:
  val seen: mutable.ArrayBuffer[SeenRequest] = mutable.ArrayBuffer.empty

  private def call(operation: String, path: String, body: ujson.Obj, member: String): ujson.Value =
    val req = SeenRequest("POST", path, body)
    synchronized(seen += req)
    SdkNeptuneDataClient.classified(operation) {
      val resp = respond(req)
      resp.failWith.foreach(f => throw f())
      if resp.status != 200 then throw RecordedNeptuneClient.serviceException(resp)
      val json = ujson.read(resp.body)
      val payload = json.objOpt.flatMap(_.get(member)).getOrElse(ujson.Null)
      SdkDocuments.toJson(SdkDocuments.fromJson(payload))
    }

  def openCypher(query: String, parametersJson: String, timeoutMs: Long): ujson.Value =
    call(
      "openCypher",
      "/opencypher",
      ujson.Obj("query" -> query, "parameters" -> parametersJson),
      "results"
    )

  def gremlin(query: String, timeoutMs: Long): ujson.Value =
    call("Gremlin", "/gremlin", ujson.Obj("gremlin" -> query), "result")

  def startLoaderJob(job: LoaderJobSpec): String =
    throw IllegalStateException("the contract tests never load")
  def loaderJobStatus(loadId: String): ujson.Value =
    throw IllegalStateException("the contract tests never load")
  def close(): Unit = ()

object RecordedNeptuneClient:
  /** The service exception the SDK builds from a Neptune error response. */
  def serviceException(resp: RecordedResponse): Throwable =
    val detail =
      scala.util
        .Try(ujson.read(resp.body)("detailedMessage").str)
        .getOrElse(resp.body)
    val details = AwsErrorDetails
      .builder()
      .errorCode(resp.errorCode.orNull)
      .errorMessage(detail)
      .serviceName("neptunedata")
      .sdkHttpResponse(SdkHttpResponse.builder().statusCode(resp.status).build())
      .build()
    NeptunedataException
      .builder()
      .awsErrorDetails(details)
      .statusCode(resp.status)
      .message(detail)
      .build()

  /** The healthy responder: openCypher rows from [[ParityGraph.recordedRows]] (Neptune applies the
    * LIMIT parameter), Gremlin paths from [[ParityGraph.recordedPaths]]; anything off the allowlist
    * is a 400 MalformedQueryException.
    */
  def parity(req: SeenRequest): RecordedResponse =
    if req.path.endsWith("/opencypher") then
      val text = req.cypherText.getOrElse("")
      val p = req.cypherParams
      ParityGraph.templateOf(text).flatMap(t => ParityGraph.recordedRows(t, p)) match
        case Some(rows) =>
          val limit = p.obj.get("limit").flatMap(_.numOpt).fold(rows.size)(_.toInt)
          RecordedResponse.ok(ujson.Obj("results" -> ujson.Arr.from(rows.take(limit))))
        case None =>
          RecordedResponse.error(400, "MalformedQueryException", "query is not on the allowlist")
    else if req.path.endsWith("/gremlin") then
      ParityGraph.parseT5(req.gremlinText.getOrElse("")) match
        case Some((_, src, w, depth, tgt, cap)) =>
          val paths = ParityGraph.recordedPaths(src, tgt, w, depth).take(cap)
          RecordedResponse.ok(
            ujson.Obj(
              "requestId" -> "req-g",
              "status" -> ujson.Obj("code" -> 200),
              "result" -> ujson.Obj(
                "data" -> ujson.Arr.from(
                  paths.map(p =>
                    ujson.Obj(
                      "labels" -> ujson.Arr.from(p.map(_ => ujson.Arr())),
                      "objects" -> ujson.Arr.from(p.map(ujson.Str(_)))
                    )
                  )
                ),
                "meta" -> ujson.Obj()
              )
            )
          )
        case None =>
          RecordedResponse.error(400, "MalformedQueryException", "not the T5 Gremlin form")
    else RecordedResponse.error(400, "BadRequestException", "unknown path")

  /** The live adapter (READ) over a recorded-response client. */
  def store(
      respond: SeenRequest => RecordedResponse = parity,
      settings: NeptuneSettings = Fixtures.storage.neptune,
      retrier: Retrier = Fixtures.recordingRetrier()._1,
      nanoTime: () => Long = () => System.nanoTime()
  ): (NeptuneGraphStore, RecordedNeptuneClient) =
    val client = RecordedNeptuneClient(respond)
    (NeptuneGraphStore(client, GraphTemplates(settings), retrier, None, nanoTime), client)
