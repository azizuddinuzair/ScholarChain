package scholarchain.storage.graph

import scholarchain.core.model.PathStatus
import scholarchain.core.storage.{NeptuneLabel, NeptuneLoadContract, NeptuneRelType, NeptuneType}
import scholarchain.core.storage.NeptuneValue

/** One node returned by a read template: its `:ID`, label, and the properties that are set (an
  * absent property is not in the map, as in Neptune). Values are typed by the current neptune-load
  * contract column types (`StorageContractVersions.NeptuneLoad`), so the fake and the live adapter
  * return equal values for equal data.
  */
final case class GraphNode(id: String, label: String, properties: Map[String, NeptuneValue]):
  def str(name: String): Option[String] = properties.get(name).collect { case NeptuneValue.Str(s) =>
    s
  }

  def long(name: String): Option[Long] = properties.get(name).collect {
    case NeptuneValue.LongV(l) => l
    case NeptuneValue.IntV(i)  => i.toLong
  }

  def double(name: String): Option[Double] = properties.get(name).collect {
    case NeptuneValue.DoubleV(d) => d
  }

  def strings(name: String): Vector[String] = properties.get(name) match
    case Some(NeptuneValue.Str(s)) => Vector(s)
    case _                         => Vector.empty

  /** The name keys of a Researcher, decoded from the stored `nameKeys` String (neptune-load-v2: one
    * `;`-joined String, core `NameKey.decodeList`). The property itself stays the stored
    * `NeptuneValue.Str`. Empty when absent or not a valid name-key list.
    */
  def nameKeys: Vector[String] = str("nameKeys").flatMap(NameKeyList.decode).getOrElse(Vector.empty)

/** Name-key list semantics of neptune-load-v2 on the read side. The encoding itself is core's
  * (`NameKey.encodeList` / `NameKey.decodeList`); this object only delegates to it and states the
  * exact delimited match that template T2 evaluates in Neptune.
  */
object NameKeyList:
  import scholarchain.core.ids.NameKey

  def decode(stored: String): Option[Vector[String]] = NameKey.decodeList(stored).toOption

  /** The three pattern parameters of T2 for key `k`: `k;` (prefix), `;k` (suffix), `;k;` (infix).
    */
  def patterns(key: String): (String, String, String) =
    val d = NameKey.ListDelimiter
    (key + d, d + key, d + key + d)

  /** Exact delimited match, the same rule as the T2 text: `s == k`, or `s` starts with `k;`, or
    * ends with `;k`, or contains `;k;`. A key that is only a prefix, suffix, or substring of a
    * stored key does not match.
    */
  def containsExact(stored: String, key: String): Boolean =
    if stored == null || key == null || key.isEmpty then false
    else
      val (prefix, suffix, infix) = patterns(key)
      stored == key || stored.startsWith(prefix) || stored.endsWith(suffix) ||
      stored.contains(infix)

/** One relationship returned by a read template. */
final case class GraphRel(
    id: String,
    relType: String,
    startId: String,
    endId: String,
    properties: Map[String, NeptuneValue]
):
  def str(name: String): Option[String] = properties.get(name).collect { case NeptuneValue.Str(s) =>
    s
  }

  def long(name: String): Option[Long] = properties.get(name).collect {
    case NeptuneValue.LongV(l) => l
    case NeptuneValue.IntV(i)  => i.toLong
  }

/** T4 result row: one coauthor (with its identity status properties) and the window's edge. */
final case class CoauthorHit(coauthor: GraphNode, edge: GraphRel)

/** T6 result row: a researcher and its metrics node of the window. */
final case class ResearcherWithMetrics(researcher: GraphNode, metrics: GraphNode)

/** T7 result row: 1-based rank, the metric value, the researcher, and its metrics node. */
final case class RankedResearcher(
    rank: Int,
    value: NeptuneValue,
    researcher: GraphNode,
    metrics: GraphNode
)

/** T5 result: a bounded shortest coauthorship path in one window.
  *
  * @param researcherIds
  *   source first, target last; empty when not connected within `maxDepth`.
  * @param edges
  *   the COAUTHORED_WITH relationship of each hop, in path order.
  * @param shortestPathsSeen
  *   shortest paths examined for the tie-break (at most the candidate cap).
  * @param tieBreakExhaustive
  *   true when every shortest path was examined (fewer than the cap), so the returned path is the
  *   one the smallest-ID parent rule selects; false when the cap was reached (the hop count is
  *   still exact).
  */
final case class CoauthorPath(
    sourceId: String,
    targetId: String,
    windowId: String,
    maxDepth: Int,
    status: PathStatus,
    researcherIds: Vector[String],
    edges: Vector[GraphRel],
    shortestPathsSeen: Int,
    tieBreakExhaustive: Boolean
):
  def hopCount: Option[Int] = Option.when(status == PathStatus.CONNECTED)(edges.size)

/** T9 result row: one institution of a researcher and the AFFILIATED_WITH relationship. */
final case class InstitutionHit(institution: GraphNode, edge: GraphRel)

/** The metrics T7 may rank by: a fixed allowlist, each mapped to one ResearcherMetrics property (a
  * compile-time constant, never caller text). `MAX_TEAM_SIZE` ranks by `maximumCoauthorsOnOnePaper`
  * (team size = that value + 1, so the order is the same). Phase 9 adds T_r, A_r, and the
  * cross-community degree, so every metric of `QueryPlan.RankableMetrics` has a T7 text.
  */
enum RankMetric(val property: String):
  case DISTINCT_COAUTHORS extends RankMetric("distinctCoauthorCount")
  case WEIGHTED_DEGREE extends RankMetric("weightedDegree")
  case PUBLICATIONS extends RankMetric("publicationCount")
  case MAX_TEAM_SIZE extends RankMetric("maximumCoauthorsOnOnePaper")
  case PARTICIPATION_COEFFICIENT extends RankMetric("participationCoefficient")
  case CORENESS extends RankMetric("coreness")
  case TOTAL_COAUTHOR_OCCURRENCES extends RankMetric("totalCoauthorOccurrences")
  case AVERAGE_COAUTHORS_PER_PAPER extends RankMetric("averageCoauthorsPerPaper")
  case CROSS_COMMUNITY_DEGREE extends RankMetric("crossCommunityDegree")

object RankMetric:
  import scholarchain.core.model.CollaborationMetric as CM

  /** The T7 metric of a core collaboration metric; None for metrics T7 does not rank by (edge,
    * path, component, and community sizes, and betweenness).
    */
  def of(metric: CM): Option[RankMetric] = metric match
    case CM.PUBLICATION_COUNT              => Some(PUBLICATIONS)
    case CM.DISTINCT_COAUTHOR_COUNT        => Some(DISTINCT_COAUTHORS)
    case CM.TOTAL_COAUTHOR_OCCURRENCES     => Some(TOTAL_COAUTHOR_OCCURRENCES)
    case CM.AVERAGE_COAUTHORS_PER_PAPER    => Some(AVERAGE_COAUTHORS_PER_PAPER)
    case CM.MAXIMUM_COAUTHORS_ON_ONE_PAPER => Some(MAX_TEAM_SIZE)
    case CM.WEIGHTED_DEGREE                => Some(WEIGHTED_DEGREE)
    case CM.PARTICIPATION_COEFFICIENT      => Some(PARTICIPATION_COEFFICIENT)
    case CM.CROSS_COMMUNITY_DEGREE         => Some(CROSS_COMMUNITY_DEGREE)
    case CM.CORENESS                       => Some(CORENESS)
    case _                                 => None

/** Typed property values from CSV text (the fake's load path) and from JSON (Neptune responses),
  * both normalized by the current neptune-load contract column types (scalar types only).
  */
object GraphValues:
  private val typeByName: Map[String, NeptuneType] =
    NeptuneType.values.map(t => t.csvName -> t).toMap

  /** `name:Type` of a property column header. */
  def parseHeader(header: String): Either[String, (String, NeptuneType)] =
    val i = Option(header).map(_.lastIndexOf(':')).getOrElse(-1)
    if i <= 0 then Left(s"column header '$header' is not name:Type")
    else
      val (name, tpe) = (header.substring(0, i), header.substring(i + 1))
      typeByName.get(tpe).map(name -> _).toRight(s"column header '$header' has unknown type $tpe")

  /** One CSV field; an empty field is an absent property (None). */
  def fromCsv(tpe: NeptuneType, text: String): Either[String, Option[NeptuneValue]] =
    if text == null || text.isEmpty then Right(None)
    else
      val v: Option[NeptuneValue] = tpe match
        case NeptuneType.STRING => Some(NeptuneValue.Str(text))
        case NeptuneType.INT    => text.toIntOption.map(NeptuneValue.IntV(_))
        case NeptuneType.LONG   => text.toLongOption.map(NeptuneValue.LongV(_))
        case NeptuneType.DOUBLE =>
          text.toDoubleOption.filter(d => !d.isNaN && !d.isInfinite).map(NeptuneValue.DoubleV(_))
        case NeptuneType.BOOL =>
          text match
            case "true"  => Some(NeptuneValue.BoolV(true))
            case "false" => Some(NeptuneValue.BoolV(false))
            case _       => None
      v.map(Some(_)).toRight(s"'$text' is not a valid ${tpe.csvName}")

  /** Column type of a node property under the current neptune-load contract, when the label and
    * name are known.
    */
  def nodeColumnType(label: String, name: String): Option[NeptuneType] =
    NeptuneLabel.values
      .find(_.toString == label)
      .flatMap(l => NeptuneLoadContract.nodeColumns(l).find(_.name == name))
      .map(_.tpe)

  def relColumnType(relType: String, name: String): Option[NeptuneType] =
    NeptuneRelType.values
      .find(_.toString == relType)
      .flatMap(t => NeptuneLoadContract.relColumns(t).find(_.name == name))
      .map(_.tpe)

  private def whole(n: Double): Option[Long] =
    Option.when(!n.isNaN && !n.isInfinite && n == math.rint(n) && math.abs(n) < 9.0e15)(n.toLong)

  /** One JSON property value. `expected` is the contract column type; when unknown the type is
    * inferred (string, whole number as Long, other number as Double, boolean). Arrays are refused
    * (neptune-load-v2 has scalar types only).
    */
  def fromJson(
      expected: Option[NeptuneType],
      v: ujson.Value
  ): Either[String, Option[NeptuneValue]] =
    v match
      case ujson.Null => Right(None)
      case _          =>
        val out: Option[NeptuneValue] = (expected, v) match
          case (Some(NeptuneType.STRING), ujson.Str(s)) => Some(NeptuneValue.Str(s))
          case (Some(NeptuneType.INT), ujson.Num(n))    =>
            whole(n).filter(l => l.isValidInt).map(l => NeptuneValue.IntV(l.toInt))
          case (Some(NeptuneType.LONG), ujson.Num(n))   => whole(n).map(NeptuneValue.LongV(_))
          case (Some(NeptuneType.DOUBLE), ujson.Num(n)) => Some(NeptuneValue.DoubleV(n))
          case (Some(NeptuneType.BOOL), ujson.Bool(b))  => Some(NeptuneValue.BoolV(b))
          case (None, ujson.Str(s))                     => Some(NeptuneValue.Str(s))
          case (None, ujson.Bool(b))                    => Some(NeptuneValue.BoolV(b))
          case (None, ujson.Num(n))                     =>
            Some(whole(n).map(NeptuneValue.LongV(_)).getOrElse(NeptuneValue.DoubleV(n)))
          // neptune-load-v2 has no array type: an array value is refused, never coerced.
          case _ => None
        out
          .map(Some(_))
          .toRight(s"JSON value $v does not fit ${expected.fold("any type")(_.csvName)}")

  /** Typed properties of a node from a JSON object (absent and null values dropped). */
  def nodeProperties(label: String, props: ujson.Value): Either[String, Map[String, NeptuneValue]] =
    objectProperties(props, name => nodeColumnType(label, name))

  def relProperties(
      relType: String,
      props: ujson.Value
  ): Either[String, Map[String, NeptuneValue]] =
    objectProperties(props, name => relColumnType(relType, name))

  private def objectProperties(
      props: ujson.Value,
      typeOf: String => Option[NeptuneType]
  ): Either[String, Map[String, NeptuneValue]] =
    props match
      case ujson.Obj(fields) =>
        fields.foldLeft[Either[String, Map[String, NeptuneValue]]](Right(Map.empty)) {
          case (acc, (name, value)) =>
            for
              m <- acc
              v <- fromJson(typeOf(name), value).left.map(e => s"property $name: $e")
            yield v.fold(m)(x => m.updated(name, x))
        }
      case ujson.Null => Right(Map.empty)
      case other      => Left(s"properties must be a JSON object, found $other")

  /** Numeric order of a metric value (Int, Long, or Double); None for other types. */
  def numeric(v: NeptuneValue): Option[Double] = v match
    case NeptuneValue.IntV(i)    => Some(i.toDouble)
    case NeptuneValue.LongV(l)   => Some(l.toDouble)
    case NeptuneValue.DoubleV(d) => Some(d)
    case _                       => None
