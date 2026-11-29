package scholarchain.services.resilience

import java.time.{Duration, Instant}
import java.util.concurrent.ExecutorService

import scholarchain.core.api.{ApiErrorCode, ApiProblem}
import scholarchain.core.config.{LlmBudgetConfig, LlmProvider}
import scholarchain.core.runtime.{LlmOperation, LlmSpendLedgerLine}
import scholarchain.core.storage.{VectorMetadata, VectorMetadataV2}
import scholarchain.rag.runtime.llm.{LlmClient, LlmFailure, LlmRequest, LlmResponse}
import scholarchain.rag.runtime.retrieval.StageFailure
import scholarchain.storage.WriteReport
import scholarchain.storage.graph.*
import scholarchain.storage.vector.*

/** The graph port as the services use it: every template call runs on a bounded pool with the
  * template timeout (`retrieval.graphTimeoutMs`) behind the graph circuit breaker. Read-only: the
  * bulk-load operations are refused. A call refused by the open breaker, a timeout, and a full pool
  * return Left with [[GuardedGraphStore.CircuitOpen]], [[GuardedGraphStore.TimedOut]], and
  * [[GuardedGraphStore.PoolFull]] (routes map them to 503, 504, and 503).
  */
final class GuardedGraphStore(
    inner: GraphStore,
    breaker: CircuitBreaker,
    pool: ExecutorService,
    timeoutMs: Long
) extends GraphStore:
  import GuardedGraphStore.*

  private def guard[A](op: => Either[String, A]): Either[String, A] =
    if !breaker.tryAcquire() then Left(CircuitOpen)
    else
      Timed.call(pool, timeoutMs)(op) match
        case Right(Right(a)) =>
          breaker.onSuccess()
          Right(a)
        case Right(Left(e)) =>
          breaker.onFailure()
          Left(e)
        case Left(CallFailure.TimedOut) =>
          breaker.onFailure()
          Left(TimedOut)
        case Left(CallFailure.Rejected) =>
          breaker.release()
          Left(PoolFull)
        case Left(CallFailure.Threw(c)) =>
          breaker.onFailure()
          Left(s"graph call failed ($c)")

  def researcherGraphRunIds(limit: Int): Either[String, Set[String]] =
    guard(inner.researcherGraphRunIds(limit))
  def startBulkLoad(request: BulkLoadRequest): Either[String, String] = Left(ReadOnly)
  def bulkLoadStatus(loadId: String): Either[String, BulkLoadStatus] = Left(ReadOnly)
  def researcherById(researcherId: String): Either[String, Option[GraphNode]] =
    guard(inner.researcherById(researcherId))
  def researchersByNameKey(nameKey: String, limit: Int): Either[String, Vector[GraphNode]] =
    guard(inner.researchersByNameKey(nameKey, limit))
  def metrics(researcherId: String, windowId: String): Either[String, Option[GraphNode]] =
    guard(inner.metrics(researcherId, windowId))
  def coauthors(
      researcherId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[CoauthorHit]] =
    guard(inner.coauthors(researcherId, windowId, limit))
  def shortestPath(
      sourceId: String,
      targetId: String,
      windowId: String,
      maxDepth: Int
  ): Either[String, CoauthorPath] =
    guard(inner.shortestPath(sourceId, targetId, windowId, maxDepth))
  def communityMembers(
      communityId: String,
      windowId: String,
      limit: Int
  ): Either[String, Vector[ResearcherWithMetrics]] =
    guard(inner.communityMembers(communityId, windowId, limit))
  def topResearchers(
      metric: RankMetric,
      windowId: String,
      limit: Int
  ): Either[String, Vector[RankedResearcher]] =
    guard(inner.topResearchers(metric, windowId, limit))
  def workById(workId: String): Either[String, Option[GraphNode]] =
    guard(inner.workById(workId))
  def institutions(researcherId: String, limit: Int): Either[String, Vector[InstitutionHit]] =
    guard(inner.institutions(researcherId, limit))

object GuardedGraphStore:
  val CircuitOpen: String = "graph circuit breaker is open"
  val TimedOut: String = "graph template call timed out"
  val PoolFull: String = "graph call pool is full"
  val ReadOnly: String = "the services use the graph read-only"

  /** The typed error class of a guarded graph port message (Phase 14 retrieval repair): the guard's
    * own messages are a TIMEOUT (template timeout) or UNAVAILABLE (open breaker, full pool, both
    * retryable); a rendered storage `GraphError` keeps its class; anything else, including a call
    * that threw, is STORE_FAILURE. Only the class is kept, never the message.
    */
  def errorClass(e: String): GraphErrorClass =
    if e == TimedOut then GraphErrorClass.TIMEOUT
    else if e == CircuitOpen || e == PoolFull then GraphErrorClass.UNAVAILABLE
    else GraphError.classify(e)

  /** The API problem of a graph port failure message. */
  def problem(e: String): ApiProblem =
    if e == CircuitOpen then ApiProblem(ApiErrorCode.CIRCUIT_OPEN, "the graph circuit is open")
    else if e == TimedOut then
      ApiProblem(ApiErrorCode.DOWNSTREAM_TIMEOUT, "a graph template call timed out")
    else if e == PoolFull then ApiProblem(ApiErrorCode.NOT_READY, "the graph call pool is full")
    else ApiProblem(ApiErrorCode.DOWNSTREAM_FAILURE, "a graph template call failed")

/** The vector port with a timeout on every read (`api.timeouts.vectorMs`). Writes pass through
  * unchanged (the services never write vectors).
  */
final class TimedVectorStore(inner: VectorStore, pool: ExecutorService, timeoutMs: Long)
    extends VectorStore:
  private def timed[A](op: => Either[String, A]): Either[String, A] =
    Timed.call(pool, timeoutMs)(op) match
      case Right(r)                   => r
      case Left(CallFailure.TimedOut) => Left(TimedVectorStore.TimedOut)
      case Left(CallFailure.Rejected) => Left(TimedVectorStore.PoolFull)
      case Left(CallFailure.Threw(c)) => Left(s"vector call failed ($c)")

  def putVectors(index: String, records: Vector[VectorRecord]): WriteReport =
    inner.putVectors(index, records)
  def queryVectors(
      index: String,
      query: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Either[String, Vector[VectorMatch]] = timed(inner.queryVectors(index, query, topK, filter))
  def getVectors(index: String, keys: Vector[String]): Either[String, Vector[VectorRecord]] =
    timed(inner.getVectors(index, keys))
  def getMetadata(
      index: String,
      keys: Vector[String]
  ): Either[String, Map[String, VectorMetadata]] = timed(inner.getMetadata(index, keys))
  def putVectorsV2(index: String, records: Vector[VectorRecordV2]): WriteReport =
    inner.putVectorsV2(index, records)
  def queryVectorsV2(
      index: String,
      query: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Either[String, Vector[VectorMatchV2]] = timed(inner.queryVectorsV2(index, query, topK, filter))
  def getVectorsV2(index: String, keys: Vector[String]): Either[String, Vector[VectorRecordV2]] =
    timed(inner.getVectorsV2(index, keys))
  def getMetadataV2(
      index: String,
      keys: Vector[String]
  ): Either[String, Map[String, VectorMetadataV2]] = timed(inner.getMetadataV2(index, keys))

object TimedVectorStore:
  val TimedOut: String = "vector query timed out"
  val PoolFull: String = "vector call pool is full"

  /** The typed error class of a semantic-stage message (Phase 14 retrieval repair): this wrapper's
    * timeout is TIMEOUT and its full pool UNAVAILABLE; any other message is classified by the rag
    * default ([[StageFailure.classifySemantic]]). Only the class is kept, never the message.
    */
  def errorClass(e: String): GraphErrorClass =
    if e == TimedOut then GraphErrorClass.TIMEOUT
    else if e == PoolFull then GraphErrorClass.UNAVAILABLE
    else StageFailure.classifySemantic(e)

/** The LLM transport behind the LLM circuit breaker. An open breaker refuses the request before it
  * is sent (a TRANSIENT failure with no usage, recorded on the spend ledger by the guard); a
  * transient or permanent provider failure counts against the breaker, any response for it. The
  * request timeout is the adapter's (`llm.requestTimeoutMs`).
  */
final class BreakerLlmClient(inner: LlmClient, breaker: CircuitBreaker) extends LlmClient:
  def provider: LlmProvider = inner.provider
  def model: String = inner.model

  def send(request: LlmRequest): Either[LlmFailure, LlmResponse] =
    if !breaker.tryAcquire() then Left(LlmFailure.Transient(BreakerLlmClient.CircuitOpen))
    else
      val r = inner.send(request)
      r match
        case Left(LlmFailure.Transient(_, _)) | Left(LlmFailure.Permanent(_, _)) =>
          breaker.onFailure()
        case Left(_)  => breaker.release()
        case Right(_) => breaker.onSuccess()
      r

  def countTokens(request: LlmRequest): Either[LlmFailure, Long] = inner.countTokens(request)

object BreakerLlmClient:
  val CircuitOpen: String = "the LLM circuit breaker is open; the request was not sent"

/** The hourly LLM budget of one service process (`api.llmBudget`), checked before a query that may
  * call the LLM: a query is refused with 429 LLM_BUDGET_EXCEEDED when the budget allows no call,
  * when the run caps stopped the guard, or when the LLM requests sent in the last hour (from the
  * spend ledger) reached `maxCallsPerHour` or cost at least `maxDollarsPerHour`.
  */
final class LlmBudget(
    cfg: LlmBudgetConfig,
    ledgerLines: () => Vector[LlmSpendLedgerLine],
    stoppedReason: () => Option[String],
    now: () => Instant = () => Instant.now()
):
  private def refused(msg: String) = Some(ApiProblem(ApiErrorCode.LLM_BUDGET_EXCEEDED, msg))

  /** The calls and dollars of the last hour. */
  def lastHour: (Long, Double) =
    val since = now().minus(Duration.ofHours(1))
    val recent = ledgerLines().filter(l =>
      l.operation == LlmOperation.MESSAGES && LlmSpendLedgerLine.sent(l) &&
        scala.util.Try(Instant.parse(l.time)).toOption.exists(t => !t.isBefore(since))
    )
    (recent.size.toLong, recent.map(_.costUsd).sum)

  def check(): Option[ApiProblem] =
    if cfg.maxCallsPerHour == 0 then
      refused("this deployment allows no LLM call; send a dryRun request")
    else if stoppedReason().isDefined then
      refused("the LLM run cap of this service process is reached")
    else
      val (calls, dollars) = lastHour
      if calls >= cfg.maxCallsPerHour then
        refused(s"the hourly LLM budget of ${cfg.maxCallsPerHour} calls is used")
      else if dollars >= cfg.maxDollarsPerHour then refused("the hourly LLM dollar budget is used")
      else None
