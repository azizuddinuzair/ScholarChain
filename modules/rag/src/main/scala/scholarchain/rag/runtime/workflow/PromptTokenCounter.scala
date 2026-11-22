package scholarchain.rag.runtime.workflow

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}

import scholarchain.rag.runtime.answer.AnswerSynthesisAgent
import scholarchain.rag.runtime.llm.{GuardedLlm, LlmMessage, LlmRequest, LlmRole}
import scholarchain.rag.runtime.prompt.DataBlock

/** One token count of a prompt that a live run would send.
  *
  * @param stage
  *   `synthesis` (a real bundle), `synthesis-system` (the synthesis instructions with an empty data
  *   message), or `planner-system` (the planner instructions with one fixed sample question).
  * @param countedInputTokens
  *   the provider's count (POST /v1/messages/count_tokens), or None when the count failed.
  * @param charsPer35Estimate
  *   `ceil(promptChars / 3.5)`: the fallback estimate, reported only as a labelled fallback.
  */
final case class PromptCount(
    queryId: Option[String],
    stage: String,
    promptChars: Long,
    countedInputTokens: Option[Long],
    charsPer35Estimate: Long,
    bundleEstimatedTokens: Option[Long],
    failure: Option[String]
):
  def toJson: ujson.Value = ujson.Obj(
    "queryId" -> queryId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "stage" -> stage,
    "promptChars" -> promptChars.toDouble,
    "countedInputTokens" -> countedInputTokens.fold[ujson.Value](ujson.Null)(n =>
      ujson.Num(n.toDouble)
    ),
    "charsPer35Estimate" -> charsPer35Estimate.toDouble,
    "bundleEstimatedTokens" -> bundleEstimatedTokens.fold[ujson.Value](ujson.Null)(n =>
      ujson.Num(n.toDouble)
    ),
    "failure" -> failure.fold[ujson.Value](ujson.Null)(ujson.Str(_))
  )

/** Step 5 estimate support: counts the input tokens of the prompts a live run would send, using
  * ONLY the provider's free token-counting endpoint through [[GuardedLlm.countTokens]] (one
  * COUNT_TOKENS ledger line at $0 per count; the call cap counts MESSAGES requests only). It never
  * sends a MESSAGES request: the synthesis request is built with [[AnswerSynthesisAgent.request]]
  * from the exact [[WorkflowResult.synthesisInput]] of a dry-run query, and only counted.
  *
  * Each count is appended as one JSON line to `out`. A failed count is recorded with its redacted
  * reason; after `maxFailures` failures no further count is attempted (for example a rejected key).
  */
final class PromptTokenCounter(
    guard: GuardedLlm,
    synthesis: AnswerSynthesisAgent,
    plannerSystemText: String,
    out: Path,
    maxFailures: Int = 2
):
  private var failures = 0
  private var counts = Vector.empty[PromptCount]

  def all: Vector[PromptCount] = counts

  private def estimate35(chars: Long): Long = math.ceil(chars.toDouble / 3.5).toLong

  private def write(c: PromptCount): Unit =
    Option(out.getParent).foreach(Files.createDirectories(_))
    Files.writeString(
      out,
      ujson.write(c.toJson) + "\n",
      StandardCharsets.UTF_8,
      StandardOpenOption.CREATE,
      StandardOpenOption.APPEND
    )
    counts :+= c

  private def count(
      queryId: Option[String],
      stage: String,
      request: LlmRequest,
      bundleTokens: Option[Long]
  ): PromptCount =
    val chars = request.promptChars
    val c =
      if failures >= maxFailures then
        PromptCount(
          queryId,
          stage,
          chars,
          None,
          estimate35(chars),
          bundleTokens,
          Some("not counted: earlier count failures")
        )
      else
        guard.countTokens(request) match
          case Right(n) =>
            PromptCount(queryId, stage, chars, Some(n), estimate35(chars), bundleTokens, None)
          case Left(f) =>
            failures += 1
            PromptCount(
              queryId,
              stage,
              chars,
              None,
              estimate35(chars),
              bundleTokens,
              Some(f.message)
            )
    write(c)
    c

  /** The two fixed prompts: the synthesis instructions with an empty data message, and the planner
    * instructions with one fixed sample question (a live structured run never calls the planner;
    * the count is reported for completeness).
    */
  def countPrompts(): Vector[PromptCount] =
    val synth = LlmRequest(
      "synthesis-system",
      None,
      synthesis.systemText,
      Vector(LlmMessage(LlmRole.USER, "<notes_data>\n[]\n</notes_data>")),
      1,
      None
    )
    val planner = LlmRequest(
      "planner-system",
      None,
      plannerSystemText,
      Vector(
        LlmMessage(
          LlmRole.USER,
          DataBlock.wrap(
            "question_data",
            "Which researchers have the most distinct coauthors since 2015?"
          )
        )
      ),
      1,
      None
    )
    Vector(count(None, synth.stage, synth, None), count(None, planner.stage, planner, None))

  /** Counts the synthesis prompt of one dry-run result, when synthesis ran (None otherwise). */
  def countResult(r: WorkflowResult): Option[PromptCount] =
    r.synthesisInput.map { in =>
      val req = synthesis.request(in, retry = false)
      count(Some(in.queryId), "synthesis", req, Some(in.bundle.estimatedTokens.toLong))
    }
