package scholarchain.entityresolution.adjudication

import scholarchain.core.config.LlmAdjudicationConfig
import scholarchain.core.ids.{IdFormats, StableHash}
import scholarchain.core.model.{MatchEntityKind, MatchOutcome, MatchPath}
import scholarchain.entityresolution.scoring.{PairDecision, ReasonCodes, Rules, ScoringPolicy}

/** The adjudication cache key: input hash, prompt version, model digest, and policy version.
  *
  * The key never contains, and is never derived from, any evaluation label: the input hash covers
  * only the rendered INPUT JSON ([[AdjudicationPrompt.render]]). [[id]] is a stable file-safe name
  * for the cache entry: `StableHash.hash("scholarchain:er-adjudication-cache", Seq(inputHash,
  * promptVersion, modelDigest, policyVersion))`.
  */
final case class AdjudicationCacheKey private (
    inputHash: String,
    promptVersion: String,
    modelDigest: String,
    policyVersion: String
):
  def id: String =
    StableHash.hash(
      "scholarchain:er-adjudication-cache",
      Seq(inputHash, promptVersion, modelDigest, policyVersion)
    )

object AdjudicationCacheKey:
  private val Version = IdFormats.IdentityVersion.r
  private val Digest = "[0-9a-f]{64}".r

  def of(
      inputHash: String,
      promptVersion: String,
      modelDigest: String,
      policyVersion: String
  ): Either[Vector[String], AdjudicationCacheKey] =
    val errors = Vector(
      Option.when(!IdFormats.TextHashForm.matches(inputHash))("inputHash must be sha256:<64 hex>"),
      Option.when(!Version.matches(promptVersion))("promptVersion must be a version token"),
      Option.when(!Digest.matches(modelDigest))("modelDigest must be 64 lower-case hex digits"),
      Option.when(!Version.matches(policyVersion))("policyVersion must be a version token")
    ).flatten
    if errors.nonEmpty then Left(errors)
    else Right(AdjudicationCacheKey(inputHash, promptVersion, modelDigest, policyVersion))

/** One adjudication request: everything an adapter needs to call the pinned model, and everything
  * the validator needs to check the answer. Built only by [[AdjudicationRequest.build]].
  *
  * @param model
  *   the configured model tag.
  * @param modelDigest
  *   the pinned model digest; an adapter verifies the served digest before any call.
  * @param responseSchema
  *   [[ResponseSchema.Json]], sent as the output format.
  */
final case class AdjudicationRequest private (
    entityKind: MatchEntityKind,
    leftId: String,
    rightId: String,
    prompt: AdjudicationPrompt.RenderedPrompt,
    cacheKey: AdjudicationCacheKey,
    model: String,
    modelDigest: String,
    promptVersion: String,
    policyVersion: String,
    responseSchema: String
):
  def expectation: ResponseSchema.Expectation =
    ResponseSchema.Expectation(entityKind, leftId, rightId, prompt.fieldNames.toSet)

  /** `<model>@<digest>`, recorded as the decision's model version. */
  def modelVersion: String = s"$model@$modelDigest"

object AdjudicationRequest:

  /** Builds the request for an LLM-eligible decision. Refused unless the decision is UNRESOLVED, on
    * the PROBABILISTIC path, inside the LLM band ([[PairDecision.llmEligible]]), and the input
    * describes exactly the decision's pair.
    */
  def build(
      decision: PairDecision,
      input: AdjudicationInput,
      llm: LlmAdjudicationConfig
  ): Either[Vector[String], AdjudicationRequest] =
    val pairErrors = Vector(
      Option.when(
        !(decision.llmEligible && decision.outcome == MatchOutcome.UNRESOLVED &&
          decision.path == MatchPath.PROBABILISTIC)
      )("the decision is not in the LLM adjudication band"),
      Option.when(input.entityKind != decision.entityKind)("the input entity kind differs"),
      Option.when(input.leftId != decision.sourceId || input.rightId != decision.targetId)(
        "the input IDs are not the decision's pair"
      )
    ).flatten
    if pairErrors.nonEmpty then Left(pairErrors)
    else
      val budget =
        AdjudicationPrompt.Budget(llm.promptFieldTokenBudget, llm.numCtx, llm.numPredict)
      for
        prompt <- AdjudicationPrompt.render(input, budget).left.map(Vector(_))
        key <- AdjudicationCacheKey.of(
          prompt.inputHash,
          AdjudicationPrompt.PromptVersion,
          llm.modelDigest,
          decision.policyVersion
        )
      yield AdjudicationRequest(
        input.entityKind,
        input.leftId,
        input.rightId,
        prompt,
        key,
        llm.model,
        llm.modelDigest,
        AdjudicationPrompt.PromptVersion,
        decision.policyVersion,
        ResponseSchema.Json
      )

/** Why an adapter returned no response. */
enum UnavailableReason:
  /** The endpoint, or an address it resolves to, is not a loopback address. */
  case ENDPOINT_REFUSED

  /** The served model digest is not the pinned digest. */
  case DIGEST_MISMATCH

  case TIMEOUT
  case TRANSPORT_ERROR
  case HTTP_STATUS

  /** The run's adjudication budget (`maxAdjudicationsPerRun`) is used up. */
  case BUDGET_EXHAUSTED

/** What an adapter returns: the raw response text, uninterpreted, or why there is none. */
enum AdjudicationReply:
  case Responded(rawResponse: String, servedModelDigest: String)
  case Unavailable(reason: UnavailableReason)

/** The adjudication port. Implementations (adapters with the network client, and the cache store)
  * live in `entityResolutionLlm`; this module defines only the contract. An implementation returns
  * the model's raw text for the request's rendered prompt; it never interprets the text, never
  * changes a record, and calls only the configured loopback endpoint.
  */
trait AdjudicationPort:
  def adjudicate(request: AdjudicationRequest): AdjudicationReply

/** An interpreted reply. */
enum AdjudicationOutcome:
  case Valid(response: AdjudicationResponse)
  case Invalid(violations: Vector[ResponseViolation])
  case NotAnswered(reason: UnavailableReason)

/** Interpretation of replies and abstention handling. Pure.
  *
  * Abstention handling: the LLM can only accept, reject, or abstain on the pair it was given, and
  * only for a decision in the LLM band. Each of these leaves the pair UNRESOLVED (with the policy
  * score and confidence unchanged): an ABSTAIN response; an ACCEPT or REJECT whose confidence is
  * below the policy's `llmMinConfidence`; an invalid response (any schema or pair violation); and
  * no response. Features, sources, and endpoints are never changed by a response.
  */
object Adjudication:

  /** Interprets a reply for a request: a served digest other than the pinned one counts as no
    * response; otherwise the raw text is validated against the strict schema and the pair.
    */
  def interpret(request: AdjudicationRequest, reply: AdjudicationReply): AdjudicationOutcome =
    reply match
      case AdjudicationReply.Unavailable(reason)    => AdjudicationOutcome.NotAnswered(reason)
      case AdjudicationReply.Responded(raw, digest) =>
        if digest != request.modelDigest then
          AdjudicationOutcome.NotAnswered(UnavailableReason.DIGEST_MISMATCH)
        else
          ResponseSchema.validate(request.expectation, raw) match
            case Right(r) => AdjudicationOutcome.Valid(r)
            case Left(vs) => AdjudicationOutcome.Invalid(vs)

  /** Applies an interpreted outcome to the decision it was requested for. Refused when the request
    * was not built for this decision or the decision is not in the LLM band.
    */
  def applyOutcome(
      policy: ScoringPolicy,
      decision: PairDecision,
      request: AdjudicationRequest,
      outcome: AdjudicationOutcome
  ): Either[Vector[String], PairDecision] =
    val errors = Vector(
      Option.when(
        !(decision.llmEligible && decision.outcome == MatchOutcome.UNRESOLVED &&
          decision.path == MatchPath.PROBABILISTIC)
      )("the decision is not in the LLM adjudication band"),
      Option.when(
        request.leftId != decision.sourceId || request.rightId != decision.targetId ||
          request.entityKind != decision.entityKind
      )("the request is not for this decision's pair"),
      Option.when(request.policyVersion != policy.policyVersion)(
        "the request was built under another policy version"
      ),
      Option.when(decision.policyVersion != policy.policyVersion)(
        "the decision was made under another policy version"
      )
    ).flatten
    if errors.nonEmpty then Left(errors)
    else Right(applyChecked(policy, decision, request, outcome))

  private def applyChecked(
      policy: ScoringPolicy,
      decision: PairDecision,
      request: AdjudicationRequest,
      outcome: AdjudicationOutcome
  ): PairDecision =
    def adjudicated(outcomeValue: MatchOutcome, confidence: Double, codes: Vector[String]) =
      decision.copy(
        path = MatchPath.LLM_ADJUDICATED,
        outcome = outcomeValue,
        confidence = confidence,
        rulesFired = decision.rulesFired :+ Rules.LlmAdjudication,
        reasonCodes = decision.reasonCodes ++ codes,
        llmEligible = false,
        modelVersion = Some(request.modelVersion),
        promptVersion = Some(request.promptVersion)
      )
    outcome match
      case AdjudicationOutcome.NotAnswered(reason) =>
        decision.copy(
          reasonCodes = decision.reasonCodes :+ ReasonCodes.llmUnavailable(reason.toString)
        )
      case AdjudicationOutcome.Invalid(vs) =>
        adjudicated(
          MatchOutcome.UNRESOLVED,
          decision.confidence,
          ReasonCodes.LlmResponseInvalid +: vs.map(_.code).distinct.map(ReasonCodes.llmViolation)
        )
      case AdjudicationOutcome.Valid(r) =>
        val evidence = ReasonCodes.llmReason(r.reasonCode.toString) +:
          r.citedFields.map(ReasonCodes.llmCitedField)
        r.decision match
          case LlmDecision.ABSTAIN =>
            adjudicated(
              MatchOutcome.UNRESOLVED,
              decision.confidence,
              ReasonCodes.LlmAbstain +: evidence
            )
          case d if r.confidence < policy.definition.llmMinConfidence =>
            val stated =
              if d == LlmDecision.ACCEPT then ReasonCodes.LlmAccept else ReasonCodes.LlmReject
            adjudicated(
              MatchOutcome.UNRESOLVED,
              decision.confidence,
              Vector(ReasonCodes.LlmLowConfidence, stated) ++ evidence
            )
          case LlmDecision.ACCEPT =>
            adjudicated(MatchOutcome.ACCEPTED, r.confidence, ReasonCodes.LlmAccept +: evidence)
          case LlmDecision.REJECT =>
            adjudicated(MatchOutcome.REJECTED, r.confidence, ReasonCodes.LlmReject +: evidence)
