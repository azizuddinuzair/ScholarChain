package scholarchain.rag.runtime.workflow

import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{QueryOperation, QueryRequestHash, QuestionHash}
import scholarchain.rag.runtime.plan.{AnalysisShape, RequestConstraints, StructuredRequest}

/** The question file of [[QueryMain]] (query-requests-v1): one JSON object
  * `{"schemaVersion": "query-requests-v1", "requests": [...]}`, each request the structured shape
  * of [[StructuredRequest]]. Strict: unknown keys and wrong types are refused; absent optional keys
  * mean "not given". At most [[MaxRequests]] requests, with distinct query IDs. Values are data
  * only: the file never selects code, and every request still goes through the planner's
  * validation.
  */
object QueryRequestFile:
  val SchemaVersion: String = "query-requests-v1"
  val MaxRequests: Int = 200
  val MaxFileChars: Int = 2000000

  private val RequestKeys = Set(
    "queryId",
    "question",
    "operations",
    "researcherNames",
    "researcherIds",
    "windowId",
    "comparisonWindowIds",
    "k",
    "maxDepth",
    "graphLimit",
    "constraints",
    "analysis"
  )
  private val ConstraintKeys = Set("yearFrom", "yearTo", "topics", "institutions", "venues")
  private val AnalysisKeys = Set(
    "rankingMetric",
    "includeTeamSize",
    "includeBridgeMetrics",
    "includeCommunities",
    "includePaths",
    "secondaryOrderings"
  )

  private type R[A] = Either[String, A]

  private def obj(
      v: ujson.Value,
      where: String,
      keys: Set[String]
  ): R[collection.Map[String, ujson.Value]] =
    v match
      case o: ujson.Obj =>
        val unknown = o.value.keys.filterNot(keys.contains).toVector.sorted
        if unknown.nonEmpty then Left(s"$where: unknown keys ${unknown.mkString(", ")}")
        else Right(o.value)
      case _ => Left(s"$where must be an object")

  private def optStr(
      m: collection.Map[String, ujson.Value],
      k: String,
      where: String
  ): R[Option[String]] =
    m.get(k) match
      case None | Some(ujson.Null) => Right(None)
      case Some(ujson.Str(s))      => Right(Some(s))
      case _                       => Left(s"$where.$k must be a string")

  private def optInt(
      m: collection.Map[String, ujson.Value],
      k: String,
      where: String
  ): R[Option[Int]] =
    m.get(k) match
      case None | Some(ujson.Null)                         => Right(None)
      case Some(ujson.Num(n)) if n.isWhole && n.abs <= 1e9 => Right(Some(n.toInt))
      case _                                               => Left(s"$where.$k must be an integer")

  private def bool(m: collection.Map[String, ujson.Value], k: String, where: String): R[Boolean] =
    m.get(k) match
      case None | Some(ujson.Null) => Right(false)
      case Some(ujson.Bool(b))     => Right(b)
      case _                       => Left(s"$where.$k must be a boolean")

  private def strs(
      m: collection.Map[String, ujson.Value],
      k: String,
      where: String
  ): R[Vector[String]] =
    m.get(k) match
      case None | Some(ujson.Null) => Right(Vector.empty)
      case Some(ujson.Arr(xs))     =>
        val v = xs.toVector
        if v.forall(_.strOpt.isDefined) then Right(v.map(_.str))
        else Left(s"$where.$k must be a list of strings")
      case _ => Left(s"$where.$k must be a list of strings")

  private def enums[A](
      m: collection.Map[String, ujson.Value],
      k: String,
      where: String,
      of: String => Option[A]
  ): R[Vector[A]] =
    strs(m, k, where).flatMap { xs =>
      val parsed = xs.map(x => x -> of(x))
      parsed.collectFirst { case (x, None) => x } match
        case Some(bad) => Left(s"$where.$k: '$bad' is not allowed")
        case None      => Right(parsed.flatMap(_._2))
    }

  private def metric(s: String): Option[CollaborationMetric] =
    Try(CollaborationMetric.valueOf(s)).toOption

  private def operation(s: String): Option[QueryOperation] = Try(QueryOperation.valueOf(s)).toOption

  private def request(v: ujson.Value, i: Int): R[StructuredRequest] =
    val w = s"requests[$i]"
    for
      m <- obj(v, w, RequestKeys)
      queryId <- optStr(m, "queryId", w).flatMap(_.toRight(s"$w.queryId is required"))
      question <- optStr(m, "question", w)
      ops <- enums(m, "operations", w, operation)
      names <- strs(m, "researcherNames", w)
      ids <- strs(m, "researcherIds", w)
      windowId <- optStr(m, "windowId", w)
      comparison <- strs(m, "comparisonWindowIds", w)
      k <- optInt(m, "k", w)
      depth <- optInt(m, "maxDepth", w)
      graphLimit <- optInt(m, "graphLimit", w)
      constraints <- m.get("constraints") match
        case None | Some(ujson.Null) => Right(RequestConstraints.empty)
        case Some(c)                 =>
          val cw = s"$w.constraints"
          for
            cm <- obj(c, cw, ConstraintKeys)
            yf <- optInt(cm, "yearFrom", cw)
            yt <- optInt(cm, "yearTo", cw)
            t <- strs(cm, "topics", cw)
            in <- strs(cm, "institutions", cw)
            ve <- strs(cm, "venues", cw)
          yield RequestConstraints(yf, yt, t, in, ve)
      analysis <- m.get("analysis") match
        case None | Some(ujson.Null) => Right(AnalysisShape.empty)
        case Some(a)                 =>
          val aw = s"$w.analysis"
          for
            am <- obj(a, aw, AnalysisKeys)
            rm <- optStr(am, "rankingMetric", aw)
            rankingMetric <- rm match
              case None    => Right(None)
              case Some(s) =>
                metric(s).map(Some(_)).toRight(s"$aw.rankingMetric: '$s' is not allowed")
            team <- bool(am, "includeTeamSize", aw)
            bridge <- bool(am, "includeBridgeMetrics", aw)
            comms <- bool(am, "includeCommunities", aw)
            paths <- bool(am, "includePaths", aw)
            orderings <- enums(am, "secondaryOrderings", aw, metric)
          yield AnalysisShape(rankingMetric, team, bridge, comms, paths, orderings)
    yield StructuredRequest(
      queryId,
      question,
      ops,
      names,
      ids,
      windowId,
      comparison,
      k,
      depth,
      graphLimit,
      constraints,
      analysis
    )

  // ---- writing (the inverse of `request`) -----------------------------------------------------

  private def jStr(s: String): ujson.Value = if s == null then ujson.Null else ujson.Str(s)
  private def jOptStr(o: Option[String]): ujson.Value =
    if o == null then ujson.Null else o.fold[ujson.Value](ujson.Null)(jStr)
  private def jOptInt(o: Option[Int]): ujson.Value =
    if o == null then ujson.Null else o.fold[ujson.Value](ujson.Null)(n => ujson.Num(n.toDouble))
  private def jArr[A](xs: Vector[A])(f: A => ujson.Value): ujson.Value =
    if xs == null then ujson.Null
    else ujson.Arr.from(xs.map(x => if x == null then ujson.Null else f(x)))
  private def jStrs(xs: Vector[String]): ujson.Value = jArr(xs)(ujson.Str(_))

  /** One request in the full query-requests-v1 form: every key present, absent optional values as
    * null, absent lists as `[]`, absent booleans as false, enums by name. It is the inverse of
    * [[parse]] (`parse` of a file holding `toJson(r)` gives back `r`), so the same structured
    * request always gives the same JSON, whichever way it arrived (question file or, in Phase 10,
    * the REST body mapped onto [[StructuredRequest]]). Only strings, integers, booleans, null,
    * arrays, and objects are written (the canonical-JSON rule of `QueryRequestHash`). JVM nulls
    * from programmatic callers are written as JSON null, never thrown on.
    */
  def toJson(r: StructuredRequest): ujson.Value =
    if r == null then ujson.Null
    else
      val c = r.constraints
      val a = r.analysis
      ujson.Obj(
        "queryId" -> jStr(r.queryId),
        "question" -> jOptStr(r.question),
        "operations" -> jArr(r.operations)(o => ujson.Str(o.toString)),
        "researcherNames" -> jStrs(r.researcherNames),
        "researcherIds" -> jStrs(r.researcherIds),
        "windowId" -> jOptStr(r.windowId),
        "comparisonWindowIds" -> jStrs(r.comparisonWindowIds),
        "k" -> jOptInt(r.k),
        "maxDepth" -> jOptInt(r.maxDepth),
        "graphLimit" -> jOptInt(r.graphLimit),
        "constraints" -> (
          if c == null then ujson.Null
          else
            ujson.Obj(
              "yearFrom" -> jOptInt(c.yearFrom),
              "yearTo" -> jOptInt(c.yearTo),
              "topics" -> jStrs(c.topics),
              "institutions" -> jStrs(c.institutions),
              "venues" -> jStrs(c.venues)
            )
        ),
        "analysis" -> (
          if a == null then ujson.Null
          else
            ujson.Obj(
              "rankingMetric" -> (
                if a.rankingMetric == null then ujson.Null
                else a.rankingMetric.fold[ujson.Value](ujson.Null)(m => ujson.Str(m.toString))
              ),
              "includeTeamSize" -> a.includeTeamSize,
              "includeBridgeMetrics" -> a.includeBridgeMetrics,
              "includeCommunities" -> a.includeCommunities,
              "includePaths" -> a.includePaths,
              "secondaryOrderings" -> jArr(a.secondaryOrderings)(m => ujson.Str(m.toString))
            )
        )
      )

  /** The audit request hash of a structured request: core `QueryRequestHash` of [[toJson]]. */
  def requestHash(r: StructuredRequest): String = QueryRequestHash.of(toJson(r))

  /** The audit raw-question hash: core `QuestionHash` of the exact question, when there is one. */
  def questionHash(r: StructuredRequest): Option[String] =
    if r == null || r.question == null then None
    else r.question.filter(_ != null).map(QuestionHash.of)

  def parse(text: String): Either[String, Vector[StructuredRequest]] =
    if text == null || text.length > MaxFileChars then
      Left(s"the question file must be at most $MaxFileChars characters")
    else
      val json =
        try Right(ujson.read(text))
        catch
          case NonFatal(e) => Left(s"the question file is not JSON: ${e.getClass.getSimpleName}")
      for
        j <- json
        top <- obj(j, "question file", Set("schemaVersion", "requests"))
        _ <- top.get("schemaVersion") match
          case Some(ujson.Str(SchemaVersion)) => Right(())
          case _                              => Left(s"schemaVersion must be $SchemaVersion")
        items <- top.get("requests") match
          case Some(ujson.Arr(xs)) => Right(xs.toVector)
          case _                   => Left("requests must be a list")
        _ <- Either.cond(
          items.nonEmpty && items.size <= MaxRequests,
          (),
          s"requests must hold 1 to $MaxRequests entries"
        )
        reqs <- items.zipWithIndex.foldLeft[R[Vector[StructuredRequest]]](Right(Vector.empty)) {
          case (acc, (v, i)) => acc.flatMap(rs => request(v, i).map(rs :+ _))
        }
        _ <- Either.cond(
          reqs.map(_.queryId).distinct.size == reqs.size,
          (),
          "query IDs must be distinct"
        )
      yield reqs
