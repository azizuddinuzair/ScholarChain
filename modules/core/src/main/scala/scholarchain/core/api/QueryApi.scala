package scholarchain.core.api

import scala.util.Try
import scala.util.control.NonFatal

import upickle.default.ReadWriter

import scholarchain.core.config.{ConfigRanges, RetrievalConfig}
import scholarchain.core.model.CollaborationMetric
import scholarchain.core.runtime.{AnswerResponse, QueryOperation, QueryPlan, QueryRequestHash}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators.Checks
import scholarchain.core.wire.{SchemaVersions, WireContract}

/** How a `POST /v1/query` asks to run: `sync` (answer within `api.synchronousDeadlineMs`, else 202)
  * or `async` (always 202 with a job).
  */
enum RequestMode(val wireName: String):
  case SYNC extends RequestMode("sync")
  case ASYNC extends RequestMode("async")

object RequestMode:
  def fromWireName(s: String): Option[RequestMode] = values.find(_.wireName == s)

  given ReadWriter[RequestMode] = upickle.default
    .readwriter[String]
    .bimap[RequestMode](
      _.wireName,
      s => fromWireName(s).getOrElse(throw IllegalArgumentException("mode must be sync or async"))
    )

/** How a response was produced: `synchronous` (in the request) or `asynchronous` (by the worker).
  */
enum ResponseMode(val wireName: String):
  case SYNCHRONOUS extends ResponseMode("synchronous")
  case ASYNCHRONOUS extends ResponseMode("asynchronous")

object ResponseMode:
  def fromWireName(s: String): Option[ResponseMode] = values.find(_.wireName == s)

  given ReadWriter[ResponseMode] = upickle.default
    .readwriter[String]
    .bimap[ResponseMode](
      _.wireName,
      s =>
        fromWireName(s).getOrElse(
          throw IllegalArgumentException("mode must be synchronous or asynchronous")
        )
    )

/** The `constraints` object of `POST /v1/query`. Years are inclusive; `venues` is always an
  * unsupported constraint (no venue filter exists; see [[QueryRequest.checkSupported]]).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryConstraints(
    yearFrom: Option[Int],
    yearTo: Option[Int],
    topics: Vector[String],
    institutions: Vector[String],
    venues: Vector[String]
) derives ReadWriter

object QueryConstraints:
  val empty: QueryConstraints =
    QueryConstraints(None, None, Vector.empty, Vector.empty, Vector.empty)

/** The `analysis` object of `POST /v1/query` (mapped onto query-plan-v3 by the planner). */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryAnalysis(
    rankingMetric: Option[CollaborationMetric],
    includeTeamSize: Boolean,
    includeBridgeMetrics: Boolean,
    includeCommunities: Boolean,
    includePaths: Boolean,
    secondaryOrderings: Vector[CollaborationMetric]
) derives ReadWriter

object QueryAnalysis:
  val empty: QueryAnalysis = QueryAnalysis(None, false, false, false, false, Vector.empty)

/** The `retrieval` object of `POST /v1/query`: per-request limits, each at most the configured one
  * (a larger value is UNSUPPORTED_CONSTRAINT, 422).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryRetrieval(
    graphLimit: Option[Int],
    vectorLimit: Option[Int],
    maxPathDepth: Option[Int]
) derives ReadWriter

object QueryRetrieval:
  val empty: QueryRetrieval = QueryRetrieval(None, None, None)

/** The `output` object of `POST /v1/query`. Each flag defaults to true when absent. */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryOutput(
    includeEvidence: Boolean,
    includeScores: Boolean,
    includeUncertainty: Boolean
) derives ReadWriter

object QueryOutput:
  val default: QueryOutput = QueryOutput(true, true, true)

/** Optional structured fields of `POST /v1/query` (the typed part of the Phase 9 structured
  * request): explicit allowlisted operations, researchers by name or ID, an exact configured
  * window, comparison windows, and `k`. When they name operations, no planner LLM is called.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryStructured(
    operations: Vector[QueryOperation],
    researcherNames: Vector[String],
    researcherIds: Vector[String],
    windowId: Option[String],
    comparisonWindowIds: Vector[String],
    k: Option[Int]
) derives ReadWriter

object QueryStructured:
  val empty: QueryStructured =
    QueryStructured(Vector.empty, Vector.empty, Vector.empty, None, Vector.empty, None)

/** The `POST /v1/query` body (query-request-v1). The canonical form ([[QueryRequest.toJson]]) has
  * every key; a client body may omit any key ([[QueryRequest.parse]] fills the defaults) but may
  * not add unknown keys or use the wrong types.
  *
  * @param question
  *   free text (at most [[QueryRequest.MaxQuestionChars]] characters); data only, never
  *   instructions.
  * @param mode
  *   `sync` (default) or `async`.
  * @param dryRun
  *   true: no LLM call at all (structured plans only, no synthesis), as the Phase 9 `--dry-run`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryRequest(
    schemaVersion: String,
    question: Option[String],
    mode: RequestMode,
    dryRun: Boolean,
    constraints: QueryConstraints,
    analysis: QueryAnalysis,
    retrieval: QueryRetrieval,
    output: QueryOutput,
    structured: QueryStructured
) derives ReadWriter:
  /** True when any field besides the question, mode, dryRun, and output was given. */
  def hasStructuredFields: Boolean =
    constraints != QueryConstraints.empty || analysis != QueryAnalysis.empty ||
      structured != QueryStructured.empty

/** Configured limits a request is checked against ([[QueryRequest.checkSupported]]). */
final case class QueryLimits(
    graphLimit: Int,
    vectorLimit: Int,
    maxPathDepth: Int,
    maxSecondaryOrderings: Int
)

object QueryLimits:
  def from(r: RetrievalConfig): QueryLimits =
    QueryLimits(r.graphLimit, r.vectorLimit, r.maxPathDepth, r.maxSecondaryOrderings)

object QueryRequest:
  given WireContract[QueryRequest] =
    WireContract("QueryRequest", SchemaVersions.QueryRequest, false, validate)

  /** Longest question, in characters (the Phase 9 structured-request bound). */
  val MaxQuestionChars: Int = 2000

  /** Most entries in each constraint list. */
  val MaxConstraintItems: Int = 10

  /** Hard bound of `retrieval.vectorLimit` (the S3 Vectors top-K limit). */
  val MaxVectorLimit: Int = ConfigRanges.S3VectorsMaxTopK.end

  /** A request with only a question (sync, not a dry run, default output). */
  def question(text: String): QueryRequest =
    QueryRequest(
      SchemaVersions.QueryRequest,
      Some(text),
      RequestMode.SYNC,
      false,
      QueryConstraints.empty,
      QueryAnalysis.empty,
      QueryRetrieval.empty,
      QueryOutput.default,
      QueryStructured.empty
    )

  /** The canonical JSON: every key present, absent optional values as null, enums by name. */
  def toJson(r: QueryRequest): ujson.Value = upickle.default.writeJs(r)

  /** The request hash used for idempotency and the audit: core `QueryRequestHash` of the canonical
    * JSON. Two bodies that differ only in whitespace, key order, or omitted defaults hash equally.
    */
  def requestHash(r: QueryRequest): String = QueryRequestHash.of(toJson(r))

  // ---- lenient body reader -------------------------------------------------------------------

  private type R[A] = Either[String, A]

  private val TopKeys = Set(
    "schemaVersion",
    "question",
    "mode",
    "dryRun",
    "constraints",
    "analysis",
    "retrieval",
    "output",
    "structured"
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
  private val RetrievalKeys = Set("graphLimit", "vectorLimit", "maxPathDepth")
  private val OutputKeys = Set("includeEvidence", "includeScores", "includeUncertainty")
  private val StructuredKeys = Set(
    "operations",
    "researcherNames",
    "researcherIds",
    "windowId",
    "comparisonWindowIds",
    "k"
  )

  /** Key names safe to name in an error message (no request value is ever echoed otherwise). */
  private val SafeKeyName = "[A-Za-z][A-Za-z0-9_]{0,63}".r

  private def obj(
      v: ujson.Value,
      where: String,
      keys: Set[String]
  ): R[collection.Map[String, ujson.Value]] =
    v match
      case o: ujson.Obj =>
        val unknown = o.value.keys.filterNot(keys.contains).toVector.sorted
        if unknown.isEmpty then Right(o.value)
        else
          val named = unknown.filter(SafeKeyName.matches).take(5)
          val list = if named.isEmpty then "" else named.mkString(" (", ", ", ")")
          Left(s"$where: unknown keys$list")
      case _ => Left(s"$where must be an object")

  private def section(
      m: collection.Map[String, ujson.Value],
      key: String,
      keys: Set[String]
  ): R[Option[collection.Map[String, ujson.Value]]] =
    m.get(key) match
      case None | Some(ujson.Null) => Right(None)
      case Some(v)                 => obj(v, key, keys).map(Some(_))

  private def optStr(
      m: collection.Map[String, ujson.Value],
      k: String,
      w: String
  ): R[Option[String]] =
    m.get(k) match
      case None | Some(ujson.Null) => Right(None)
      case Some(ujson.Str(s))      => Right(Some(s))
      case _                       => Left(s"$w$k must be a string")

  private def optInt(m: collection.Map[String, ujson.Value], k: String, w: String): R[Option[Int]] =
    m.get(k) match
      case None | Some(ujson.Null)                         => Right(None)
      case Some(ujson.Num(n)) if n.isWhole && n.abs <= 1e9 => Right(Some(n.toInt))
      case _                                               => Left(s"$w$k must be an integer")

  private def bool(
      m: collection.Map[String, ujson.Value],
      k: String,
      w: String,
      default: Boolean
  ): R[Boolean] =
    m.get(k) match
      case None | Some(ujson.Null) => Right(default)
      case Some(ujson.Bool(b))     => Right(b)
      case _                       => Left(s"$w$k must be a boolean")

  private def strs(
      m: collection.Map[String, ujson.Value],
      k: String,
      w: String
  ): R[Vector[String]] =
    m.get(k) match
      case None | Some(ujson.Null)                              => Right(Vector.empty)
      case Some(ujson.Arr(xs)) if xs.forall(_.strOpt.isDefined) => Right(xs.toVector.map(_.str))
      case _ => Left(s"$w$k must be a list of strings")

  private def enums[A](
      m: collection.Map[String, ujson.Value],
      k: String,
      w: String,
      of: String => Option[A]
  ): R[Vector[A]] =
    strs(m, k, w).flatMap { xs =>
      val parsed = xs.map(of)
      if parsed.contains(None) then Left(s"$w$k holds a value that is not allowed")
      else Right(parsed.flatten)
    }

  private def metric(s: String): Option[CollaborationMetric] =
    Try(CollaborationMetric.valueOf(s)).toOption

  private def operation(s: String): Option[QueryOperation] = Try(QueryOperation.valueOf(s)).toOption

  private def read(v: ujson.Value): R[QueryRequest] =
    for
      m <- obj(v, "request", TopKeys)
      schema <- optStr(m, "schemaVersion", "")
      question <- optStr(m, "question", "")
      modeName <- optStr(m, "mode", "")
      mode <- modeName match
        case None    => Right(RequestMode.SYNC)
        case Some(s) => RequestMode.fromWireName(s).toRight("mode must be sync or async")
      dryRun <- bool(m, "dryRun", "", false)
      cm <- section(m, "constraints", ConstraintKeys)
      constraints <- cm match
        case None    => Right(QueryConstraints.empty)
        case Some(c) =>
          for
            yf <- optInt(c, "yearFrom", "constraints.")
            yt <- optInt(c, "yearTo", "constraints.")
            t <- strs(c, "topics", "constraints.")
            in <- strs(c, "institutions", "constraints.")
            ve <- strs(c, "venues", "constraints.")
          yield QueryConstraints(yf, yt, t, in, ve)
      am <- section(m, "analysis", AnalysisKeys)
      analysis <- am match
        case None    => Right(QueryAnalysis.empty)
        case Some(a) =>
          for
            rm <- optStr(a, "rankingMetric", "analysis.")
            rankingMetric <- rm match
              case None    => Right(None)
              case Some(s) =>
                metric(s).map(Some(_)).toRight("analysis.rankingMetric is not a known metric")
            team <- bool(a, "includeTeamSize", "analysis.", false)
            bridge <- bool(a, "includeBridgeMetrics", "analysis.", false)
            comms <- bool(a, "includeCommunities", "analysis.", false)
            paths <- bool(a, "includePaths", "analysis.", false)
            orderings <- enums(a, "secondaryOrderings", "analysis.", metric)
          yield QueryAnalysis(rankingMetric, team, bridge, comms, paths, orderings)
      rm <- section(m, "retrieval", RetrievalKeys)
      retrieval <- rm match
        case None    => Right(QueryRetrieval.empty)
        case Some(r) =>
          for
            g <- optInt(r, "graphLimit", "retrieval.")
            vl <- optInt(r, "vectorLimit", "retrieval.")
            d <- optInt(r, "maxPathDepth", "retrieval.")
          yield QueryRetrieval(g, vl, d)
      om <- section(m, "output", OutputKeys)
      output <- om match
        case None    => Right(QueryOutput.default)
        case Some(o) =>
          for
            e <- bool(o, "includeEvidence", "output.", true)
            s <- bool(o, "includeScores", "output.", true)
            u <- bool(o, "includeUncertainty", "output.", true)
          yield QueryOutput(e, s, u)
      sm <- section(m, "structured", StructuredKeys)
      structured <- sm match
        case None    => Right(QueryStructured.empty)
        case Some(s) =>
          for
            ops <- enums(s, "operations", "structured.", operation)
            names <- strs(s, "researcherNames", "structured.")
            ids <- strs(s, "researcherIds", "structured.")
            window <- optStr(s, "windowId", "structured.")
            comparison <- strs(s, "comparisonWindowIds", "structured.")
            k <- optInt(s, "k", "structured.")
          yield QueryStructured(ops, names, ids, window, comparison, k)
    yield QueryRequest(
      schema.getOrElse(SchemaVersions.QueryRequest),
      question,
      mode,
      dryRun,
      constraints,
      analysis,
      retrieval,
      output,
      structured
    )

  /** Reads a client body: a JSON object whose keys are all known (absent keys take their defaults:
    * no question, `sync`, not a dry run, empty constraints and analysis, no retrieval limits, every
    * output flag true, no structured fields; `schemaVersion` defaults to query-request-v1), with
    * the right types, that passes [[validate]]. Not JSON is MALFORMED_REQUEST; anything else wrong
    * is INVALID_FIELD. Messages never echo request values.
    */
  def parse(body: String): Either[ApiProblem, QueryRequest] =
    val json =
      try Right(ujson.read(body))
      catch
        case NonFatal(_) => Left(ApiProblem(ApiErrorCode.MALFORMED_REQUEST, "the body is not JSON"))
    json.flatMap {
      case o: ujson.Obj =>
        read(o) match
          case Left(m)  => Left(ApiProblem(ApiErrorCode.INVALID_FIELD, ApiError.bounded(m)))
          case Right(r) =>
            val errors = validate(r)
            if errors.isEmpty then Right(r)
            else Left(ApiProblem.fromValidation(ApiErrorCode.INVALID_FIELD, errors))
      case _ => Left(ApiProblem(ApiErrorCode.MALFORMED_REQUEST, "the body must be a JSON object"))
    }

  /** Structural validation (400 class). Reasons never contain request values. */
  def validate(r: QueryRequest): Vector[ValidationError] =
    val c = Checks("QueryRequest")
    c.schema(r.schemaVersion, SchemaVersions.QueryRequest)
    if r.question == null || r.mode == null || r.constraints == null || r.analysis == null ||
      r.retrieval == null || r.output == null || r.structured == null
    then
      c.add(BlankField("a field is JVM null"))
      return c.result
    r.question.foreach { q =>
      c.require(
        q != null && q.trim.nonEmpty && q.length <= MaxQuestionChars,
        "question",
        s"must be 1 to $MaxQuestionChars characters and not blank"
      )
      c.require(
        q == null || !q.exists(ch => ch.isControl && ch != '\n' && ch != '\t'),
        "question",
        "must not contain control characters other than newline and tab"
      )
    }
    constraintRules(c, r.constraints)
    analysisRules(c, r.analysis)
    retrievalRules(c, r.retrieval)
    structuredRules(c, r.structured)
    c.require(
      r.question.isDefined || r.hasStructuredFields,
      "question",
      "a request needs a question or structured fields (constraints, analysis, or structured)"
    )
    c.result

  private def constraintRules(c: Checks, k: QueryConstraints): Unit =
    if k.yearFrom == null || k.yearTo == null || k.topics == null || k.institutions == null ||
      k.venues == null
    then c.add(BlankField("constraints"))
    else
      def year(f: String, y: Option[Int]): Unit =
        y.foreach(v => c.require(v >= 1000 && v <= 9999, f, "must be a year in [1000, 9999]"))
      year("constraints.yearFrom", k.yearFrom)
      year("constraints.yearTo", k.yearTo)
      for f <- k.yearFrom; t <- k.yearTo if f > t do
        c.add(InvalidTimeWindow("constraints.yearFrom", f, t))
      Vector("topics" -> k.topics, "institutions" -> k.institutions, "venues" -> k.venues).foreach {
        (name, xs) =>
          c.require(
            xs.size <= MaxConstraintItems,
            s"constraints.$name",
            s"at most $MaxConstraintItems entries"
          )
          xs.zipWithIndex.foreach { (x, i) =>
            c.require(
              x != null && QueryPlan.ConstraintTextForm.matches(x) && x == x.trim,
              s"constraints.$name[$i]",
              s"must be a short constraint text (at most ${QueryPlan.MaxTextChars} characters of " +
                "letters, digits, spaces, and . , ' - & / + # :)"
            )
          }
          c.require(xs.distinct.size == xs.size, s"constraints.$name", "must be distinct")
      }

  private def analysisRules(c: Checks, a: QueryAnalysis): Unit =
    if a.rankingMetric == null || a.secondaryOrderings == null || a.secondaryOrderings.contains(
        null
      )
    then c.add(BlankField("analysis"))
    else
      c.require(
        a.secondaryOrderings.distinct.size == a.secondaryOrderings.size,
        "analysis.secondaryOrderings",
        "must be distinct"
      )
      c.require(
        a.secondaryOrderings.size <= QueryPlan.MaxSecondaryOrderingsBound,
        "analysis.secondaryOrderings",
        s"at most ${QueryPlan.MaxSecondaryOrderingsBound} metrics"
      )

  private def retrievalRules(c: Checks, r: QueryRetrieval): Unit =
    if r.graphLimit == null || r.vectorLimit == null || r.maxPathDepth == null then
      c.add(BlankField("retrieval"))
    else
      def in(f: String, v: Option[Int], max: Int): Unit =
        v.foreach(x => c.require(x >= 1 && x <= max, s"retrieval.$f", s"must be in [1, $max]"))
      in("graphLimit", r.graphLimit, QueryPlan.MaxK)
      in("vectorLimit", r.vectorLimit, MaxVectorLimit)
      in("maxPathDepth", r.maxPathDepth, QueryPlan.MaxPathDepth)

  private def structuredRules(c: Checks, s: QueryStructured): Unit =
    if s.operations == null || s.researcherNames == null || s.researcherIds == null ||
      s.windowId == null || s.comparisonWindowIds == null || s.k == null ||
      s.operations.contains(null)
    then c.add(BlankField("structured"))
    else
      c.require(
        s.operations.size <= QueryPlan.MaxOperations,
        "structured.operations",
        s"at most ${QueryPlan.MaxOperations} operations"
      )
      c.require(
        s.operations.distinct.size == s.operations.size,
        "structured.operations",
        "must be distinct"
      )
      s.researcherNames.zipWithIndex.foreach { (n, i) =>
        c.require(
          n != null && QueryPlan.NameForm.matches(n) && n == n.trim,
          s"structured.researcherNames[$i]",
          "must be a person name (letters, digits, spaces, '.', ',', '\\'', '-'; at most " +
            s"${QueryPlan.MaxTextChars} characters)"
        )
      }
      s.researcherIds.zipWithIndex.foreach((id, i) =>
        c.researcherId(s"structured.researcherIds[$i]", id)
      )
      c.require(
        s.researcherNames.size + s.researcherIds.size <= QueryPlan.MaxResearchers,
        "structured.researcherNames",
        s"names plus IDs must be at most ${QueryPlan.MaxResearchers}"
      )
      s.windowId.foreach(c.windowId("structured.windowId", _))
      s.comparisonWindowIds.zipWithIndex.foreach((w, i) =>
        c.windowId(s"structured.comparisonWindowIds[$i]", w)
      )
      c.require(
        s.comparisonWindowIds.distinct.size == s.comparisonWindowIds.size,
        "structured.comparisonWindowIds",
        "must be distinct"
      )
      s.k.foreach(k =>
        c.require(
          k >= 1 && k <= QueryPlan.MaxK,
          "structured.k",
          s"must be in [1, ${QueryPlan.MaxK}]"
        )
      )

  /** Configuration-aware checks (422 class): each is an UNSUPPORTED_CONSTRAINT problem. A valid
    * request may still ask for something this deployment cannot do: a venue filter (none exists), a
    * retrieval limit above the configured one, a ranking metric outside the rankable allowlist, or
    * more secondary orderings (or a non-allowlisted one) than configured.
    */
  def checkSupported(r: QueryRequest, limits: QueryLimits): Vector[ApiProblem] =
    def problem(msg: String) = ApiProblem(ApiErrorCode.UNSUPPORTED_CONSTRAINT, msg)
    val rt = r.retrieval
    val a = r.analysis
    Vector(
      Option.when(r.constraints.venues.nonEmpty)(
        problem("constraints.venues: no venue filter exists in this deployment")
      ),
      rt.graphLimit
        .filter(_ > limits.graphLimit)
        .map(_ => problem(s"retrieval.graphLimit: at most ${limits.graphLimit} is supported")),
      rt.vectorLimit
        .filter(_ > limits.vectorLimit)
        .map(_ => problem(s"retrieval.vectorLimit: at most ${limits.vectorLimit} is supported")),
      rt.maxPathDepth
        .filter(_ > limits.maxPathDepth)
        .map(_ => problem(s"retrieval.maxPathDepth: at most ${limits.maxPathDepth} is supported")),
      a.rankingMetric
        .filterNot(QueryPlan.RankableMetrics.contains)
        .map(_ => problem("analysis.rankingMetric: the metric is not a rankable metric")),
      Option.when(a.secondaryOrderings.size > limits.maxSecondaryOrderings)(
        problem(
          s"analysis.secondaryOrderings: at most ${limits.maxSecondaryOrderings} are supported"
        )
      ),
      Option.when(
        a.secondaryOrderings.exists(m => !QueryPlan.SecondaryOrderingMetrics.contains(m))
      )(
        problem("analysis.secondaryOrderings: a metric is not an allowlisted ordering metric")
      )
    ).flatten

/** Links of a query answer (course spec: `links.evidence`, `links.explain`). */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryLinks(evidence: String, explain: String) derives ReadWriter

object QueryLinks:
  def of(queryId: String): QueryLinks =
    QueryLinks(ApiPaths.queryEvidence(queryId), ApiPaths.explain(queryId))

/** The 202 response of an asynchronous `POST /v1/query` (query-accepted-v1): the query and job IDs,
  * the job's state at acceptance (QUEUED), and the job status path.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryAccepted(
    schemaVersion: String,
    queryId: String,
    mode: ResponseMode,
    jobId: String,
    status: JobState,
    statusUrl: String
) derives ReadWriter

object QueryAccepted:
  given WireContract[QueryAccepted] =
    WireContract("QueryAccepted", SchemaVersions.QueryAccepted, false, validate)

  def of(queryId: String, jobId: String): QueryAccepted =
    QueryAccepted(
      SchemaVersions.QueryAccepted,
      queryId,
      ResponseMode.ASYNCHRONOUS,
      jobId,
      JobState.QUEUED,
      ApiPaths.job(jobId)
    )

  def validate(r: QueryAccepted): Vector[ValidationError] =
    val c = Checks("QueryAccepted")
    c.schema(r.schemaVersion, SchemaVersions.QueryAccepted)
    c.matches("queryId", r.queryId, "query ID", ApiIds.Form)
    c.matches("jobId", r.jobId, "job ID", ApiIds.Form)
    c.require(r.mode == ResponseMode.ASYNCHRONOUS, "mode", "must be asynchronous")
    c.require(r.status == JobState.QUEUED, "status", "an accepted job is QUEUED")
    if r.jobId != null then
      c.require(r.statusUrl == ApiPaths.job(r.jobId), "statusUrl", "must be the job's status path")
    c.result

/** The answer of a query (query-answer-v1): the 200 response of a synchronous `POST /v1/query`, and
  * of `GET /v1/jobs/{jobId}/result` for a SUCCEEDED job. The answer is the verified answer-response
  * (only verified and labelled claim texts reach `answerText`).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryAnswer(
    schemaVersion: String,
    queryId: String,
    mode: ResponseMode,
    answer: AnswerResponse,
    links: QueryLinks
) derives ReadWriter

object QueryAnswer:
  given WireContract[QueryAnswer] =
    WireContract("QueryAnswer", SchemaVersions.QueryAnswer, false, validate)

  def of(answer: AnswerResponse, mode: ResponseMode): QueryAnswer =
    QueryAnswer(
      SchemaVersions.QueryAnswer,
      answer.queryId,
      mode,
      answer,
      QueryLinks.of(answer.queryId)
    )

  def validate(r: QueryAnswer): Vector[ValidationError] =
    val c = Checks("QueryAnswer")
    c.schema(r.schemaVersion, SchemaVersions.QueryAnswer)
    c.matches("queryId", r.queryId, "query ID", ApiIds.Form)
    if r.mode == null then c.add(BlankField("mode"))
    if r.answer == null || r.links == null then
      c.add(BlankField("answer/links"))
      return c.result
    AnswerResponse.validate(r.answer).foreach(e => c.add(InvalidField("answer", e.message)))
    c.require(r.answer.queryId == r.queryId, "answer.queryId", "must be the response's queryId")
    if r.queryId != null then
      c.require(
        r.links == QueryLinks.of(r.queryId),
        "links",
        "must be the query's evidence and explain paths"
      )
    c.result
