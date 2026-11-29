package scholarchain.rag.runtime.retrieval

import java.time.Instant

import scholarchain.core.runtime.AbstentionReason
import scholarchain.storage.graph.{GraphError, GraphErrorClass}

/** One failed runtime stage (Phase 14 retrieval repair): the stage name, its typed error class, and
  * whether repeating the same request may succeed. It never holds a raw store message, row value,
  * host name, or exception text: only constants (stage names, error class names, template IDs).
  *
  * @param stage
  *   the stage that failed: `CollaborationMetricsAgent`, `PathFinderAgent`,
  *   `CommunityAnalystAgent`, `SemanticContextAgent`, `ResearcherResolverAgent`,
  *   `EvidenceBuilderAgent`, or `RetrievalCoordinator` (a failure inside the coordinator itself).
  * @param errorClass
  *   a [[GraphErrorClass]] name for store reads, or [[StageFailure.InternalClass]] for a failure in
  *   ScholarChain's own code after the reads.
  * @param template
  *   the graph template ID of the failed read, when the store reported one (a constant name).
  * @param stageLatencyMs
  *   the latency of every retrieval stage that ran, including the failed one (ms).
  */
final case class StageFailure(
    stage: String,
    errorClass: String,
    retryable: Boolean,
    template: Option[String],
    stageLatencyMs: Map[String, Long] = Map.empty
):
  /** RETRIEVAL_STAGE_UNAVAILABLE when retryable, RETRIEVAL_STAGE_FAILED otherwise. */
  def reason: AbstentionReason =
    if retryable then AbstentionReason.RETRIEVAL_STAGE_UNAVAILABLE
    else AbstentionReason.RETRIEVAL_STAGE_FAILED

  /** The uncertainty note of the abstaining answer: stage name and error class only. */
  def note: String =
    s"a retrieval stage failed ($stage, $errorClass, " +
      (if retryable then "retryable" else "not retryable") +
      "), so no evidence was used and the query is not answered"

  /** The operator issue (WorkflowResult.issues): constants only, never a store message. */
  def issue: String =
    s"retrieval stage failed: stage=$stage errorClass=$errorClass retryable=$retryable" +
      template.fold("")(t => s" template=$t")

object StageFailure:
  /** The error class of a failure in ScholarChain's own code (not a store read). */
  val InternalClass: String = "INTERNAL"

  /** Stage names recorded by the coordinator and the workflow. */
  val Metrics: String = "CollaborationMetricsAgent"
  val Paths: String = "PathFinderAgent"
  val Communities: String = "CommunityAnalystAgent"
  val Semantic: String = "SemanticContextAgent"
  val Resolver: String = "ResearcherResolverAgent"
  val EvidenceBuilder: String = "EvidenceBuilderAgent"
  val Coordinator: String = "RetrievalCoordinator"

  private val SafeTemplate = "[A-Za-z0-9_:\\-]{1,64}".r

  /** The typed failure of a store port message: the class from `classify`, and the template ID when
    * the message is a rendered [[GraphError]]. The message itself is never kept.
    */
  def fromStore(
      stage: String,
      message: String,
      classify: String => GraphErrorClass
  ): StageFailure =
    val cls = classify(message)
    val template =
      GraphError.parse(message).map(_.template).filter(t => SafeTemplate.matches(t))
    StageFailure(stage, cls.toString, cls.retryable, template)

  /** A failure in ScholarChain's own code (not retryable). */
  def internal(stage: String): StageFailure = StageFailure(stage, InternalClass, false, None)

  /** Default classification of a semantic stage message (the vector and text ports return untyped
    * strings): a failure that persisted through the adapter's retries is UNAVAILABLE, a timeout is
    * TIMEOUT, a rendered graph error keeps its class, and anything else is STORE_FAILURE.
    */
  def classifySemantic(message: String): GraphErrorClass =
    val m = Option(message).getOrElse("")
    GraphError.parse(m).map(_.errorClass).getOrElse {
      if m.contains("failed after retries") then GraphErrorClass.UNAVAILABLE
      else if m.contains("timed out") then GraphErrorClass.TIMEOUT
      else GraphErrorClass.STORE_FAILURE
    }

/** A stage failure as logged: the run's trace ID (when it has one), the query ID, and the failure.
  */
final case class StageFailureEvent(
    traceId: Option[String],
    queryId: String,
    failure: StageFailure
):
  /** One JSON log line: constants and validated identifiers only. */
  def toJson(at: Instant): String =
    ujson.write(
      ujson.Obj(
        "ts" -> at.toString,
        "level" -> "WARN",
        "component" -> "rag",
        "event" -> "retrieval-stage-failed",
        "traceId" -> traceId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "queryId" -> queryId,
        "stage" -> failure.stage,
        "errorClass" -> failure.errorClass,
        "retryable" -> failure.retryable,
        "template" -> failure.template.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "abstentionReason" -> failure.reason.toString
      )
    )

/** How the runtime types and logs stage failures. The defaults classify rendered graph errors
  * ([[GraphError.classify]]) and write one JSON line per failed stage to standard error; a caller
  * that wraps the graph store in its own guard (the services) passes a classifier that also knows
  * the wrapper's messages, and may pass its own log.
  */
final case class StageFailurePolicy(
    classifyGraph: String => GraphErrorClass,
    classifySemantic: String => GraphErrorClass,
    log: StageFailureEvent => Unit
)

object StageFailurePolicy:
  def stderrLog(now: () => Instant): StageFailureEvent => Unit =
    e =>
      val line = e.toJson(now())
      System.err.synchronized(System.err.println(line))

  val default: StageFailurePolicy =
    StageFailurePolicy(
      GraphError.classify,
      StageFailure.classifySemantic,
      stderrLog(() => Instant.now())
    )
