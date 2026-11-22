package scholarchain.rag.runtime.answer

import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.runtime.{
  AbstentionReason,
  AnswerDraft,
  Assertion,
  ClaimType,
  DraftClaim,
  QueryEvidence,
  QueryEvidenceBundle,
  QueryEvidenceType,
  QueryPlan
}
import scholarchain.core.wire.Wire
import scholarchain.rag.runtime.evidence.EvidenceRenderer
import scholarchain.rag.runtime.llm.{GuardedLlm, LlmFailure, LlmMessage, LlmRequest, LlmRole}
import scholarchain.rag.runtime.plan.WindowResolver
import scholarchain.rag.runtime.prompt.{DataBlock, Prompts, VersionedText}
import scholarchain.rag.runtime.retrieval.{SecondaryOrdering, SemanticContextAgent}

/** What answer synthesis receives: the bundle (the only evidence), the secondary orderings that
  * survived into the bundle, and the uncertainty notes (ScholarChain text). The question is passed
  * only as delimited data.
  *
  * Synthesis sees only [[evidence]]: the bundle without the identity items of names that did not
  * resolve ([[ClaimVerificationAgent.withheldFromSynthesis]]), so the candidates of an AMBIGUOUS
  * name are never presented as resolvable identities (repair 01, H1); they reach the answer only
  * through the deterministic candidate list.
  */
final case class SynthesisInput(
    queryId: String,
    question: Option[String],
    plan: QueryPlan,
    bundle: QueryEvidenceBundle,
    orderings: Vector[SecondaryOrdering],
    notes: Vector[String]
):
  def graphEvidence: Vector[QueryEvidence] =
    bundle.graphEvidence.filterNot(ClaimVerificationAgent.withheldFromSynthesis)
  def semanticEvidence: Vector[QueryEvidence] =
    bundle.semanticEvidence.filterNot(ClaimVerificationAgent.withheldFromSynthesis)
  def evidence: Vector[QueryEvidence] = graphEvidence ++ semanticEvidence

/** Result of answer synthesis. `claims` are proposals only; each is verified before it can reach an
  * answer. `missingEvidenceCount` counts the draft's missingEvidence statements, which are model
  * prose and are never shown (only ScholarChain notes state missing evidence).
  */
enum SynthesisOutcome:
  case Drafted(claims: Vector[DraftClaim], missingEvidenceCount: Int, calls: Int)
  case Abstained(reason: AbstentionReason, issues: Vector[String], calls: Int)

/** A synthesis stage: the LLM [[AnswerSynthesisAgent]], or the dry-run [[DeterministicDraft]]. */
trait AnswerSynthesizer:
  /** The version recorded under `promptVersions.synthesis`. */
  def promptVersion: String

  /** The model recorded under `modelVersions.synthesis` (None: no model was used). */
  def modelVersion: Option[String]

  /** True when the stage calls an LLM. */
  def usesLlm: Boolean

  def draft(input: SynthesisInput): SynthesisOutcome

/** Synthesis settings (from configuration). */
final case class SynthesisSettings(
    windows: WindowResolver,
    maxOutputTokens: Int,
    temperature: Option[Double],
    malformedOutputRetries: Int
)

object SynthesisSettings:
  def from(config: ScholarChainConfig): SynthesisSettings =
    SynthesisSettings(
      WindowResolver(config.spark.windows, config.spark.allYearsWindowId),
      config.llm.maxOutputTokens.synthesis,
      config.llm.temperatureOption,
      config.llm.malformedOutputRetries
    )

/** AnswerSynthesisAgent (synthesis-v4): the LLM receives the bundle as delimited DATA and returns
  * an answer-draft-v1 object. Only [[SynthesisInput.evidence]] is rendered (no identity item of an
  * unresolved name).
  *
  *   - System text: the versioned prompt, the configured windows, and the output schema; nothing
  *     retrieved or user-supplied is ever placed there.
  *   - User message: the question, the plan summary, the rendered bundle ([[EvidenceRenderer]]),
  *     the secondary orderings, and the notes, each in its own escaped data block ([[DataBlock]]),
  *     so no retrieved text can close a block or pose as an instruction line.
  *   - Output: strict decoding of [[AnswerDraft]] (unknown keys, missing keys, and non-canonical
  *     values fail) plus its validator. One outer Markdown code fence is tolerated and removed;
  *     nothing else is repaired. Invalid output is retried `malformedOutputRetries` times (1) with
  *     a fixed rejection sentence, then the stage abstains (INVALID_LLM_OUTPUT; LLM_CAP_REACHED
  *     when a cap refused the call; LLM_PROVIDER_ERROR, without a retry, when the provider request
  *     failed). Repair 05: a rejected reply whose stop reason is `max_tokens` is truncation; its
  *     one retry (the same retry, no extra call) asks for a shorter draft
  *     ([[AnswerSynthesisAgent.ShorterDraftSentence]]), and when the last rejected reply was
  *     truncated the stage abstains with SYNTHESIS_TRUNCATED instead of INVALID_LLM_OUTPUT.
  */
final class AnswerSynthesisAgent(
    settings: SynthesisSettings,
    llm: GuardedLlm,
    prompt: VersionedText,
    schema: VersionedText
) extends AnswerSynthesizer:
  def promptVersion: String = prompt.version
  def modelVersion: Option[String] = Some(llm.model)
  def usesLlm: Boolean = true

  /** The system text: instructions and configuration only. */
  val systemText: String =
    prompt.text + "\nConfigured window IDs (id: start-end):\n" +
      settings.windows.describe.map("- " + _).mkString("\n") +
      s"\n\nOutput schema (${schema.version}):\n" + schema.text

  /** The user message: every block is data. */
  def userText(in: SynthesisInput): String =
    val plan = ujson.Obj(
      "operations" -> ujson.Arr.from(in.plan.operations.map(o => ujson.Str(o.toString))),
      "windowId" -> in.plan.windowId,
      "comparisonWindowIds" -> ujson.Arr.from(in.plan.comparisonWindowIds.map(ujson.Str(_))),
      "metric" -> in.plan.metric.fold[ujson.Value](ujson.Null)(m => ujson.Str(m.toString)),
      "secondaryOrderings" -> ujson.Arr.from(
        in.plan.secondaryOrderings.map(m => ujson.Str(m.toString))
      ),
      "includeTeamSize" -> in.plan.includeTeamSize,
      "includeBridgeMetrics" -> in.plan.includeBridgeMetrics,
      "includeCommunities" -> in.plan.includeCommunities,
      "includePaths" -> in.plan.includePaths,
      "topicText" -> in.plan.topicText.fold[ujson.Value](ujson.Null)(ujson.Str(_))
    )
    val orderings = in.orderings.map(o =>
      DataBlock.json(
        ujson.Obj(
          "metric" -> o.metric.toString,
          "property" -> o.property,
          "windowId" -> o.windowId,
          "positions" -> ujson.Arr.from(
            o.positions.map(p =>
              ujson.Obj(
                "researcherId" -> p.researcherId,
                "value" -> p.value.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
                "evidenceId" -> p.evidenceId
              )
            )
          )
        )
      )
    )
    Vector(
      in.question.map(q => DataBlock.wrap("question_data", q)),
      Some(s"<plan_data>\n${DataBlock.json(plan)}\n</plan_data>"),
      Some(EvidenceRenderer.render(in.graphEvidence, in.semanticEvidence)),
      Some(("<secondary_orderings>" +: orderings :+ "</secondary_orderings>").mkString("\n")),
      Some(
        s"<notes_data>\n${DataBlock.json(ujson.Arr.from(in.notes.map(ujson.Str(_))))}\n</notes_data>"
      )
    ).flatten.mkString("\n")

  def request(in: SynthesisInput, retry: Boolean, truncated: Boolean = false): LlmRequest =
    val base = userText(in)
    val content =
      if !retry then base
      else if truncated then base + "\n\n" + AnswerSynthesisAgent.ShorterDraftSentence
      else
        base + "\n\nYour previous output was rejected: it did not satisfy the " +
          s"${schema.version} schema. Return only one valid JSON object."
    LlmRequest(
      "synthesis",
      Some(in.queryId),
      systemText,
      Vector(LlmMessage(LlmRole.USER, content)),
      settings.maxOutputTokens,
      settings.temperature
    )

  private def parse(text: String): Either[String, AnswerDraft] =
    Wire
      .decode[AnswerDraft](AnswerSynthesisAgent.stripFence(text))
      .left
      .map(es => s"${schema.version}: " + es.map(_.message).mkString("; "))

  def draft(in: SynthesisInput): SynthesisOutcome =
    val attempts = 1 + math.max(0, settings.malformedOutputRetries)
    var calls = 0
    var issues = Vector.empty[String]
    var result: Option[SynthesisOutcome] = None
    // Repair 05: whether the last rejected reply stopped at max_tokens (SYNTHESIS_TRUNCATED).
    var lastTruncated = false
    while result.isEmpty && calls < attempts do
      val r = llm.call(request(in, calls > 0, lastTruncated))(parse)
      calls += 1
      r match
        case Right(d) =>
          result = Some(SynthesisOutcome.Drafted(d.claims, d.missingEvidence.size, calls))
        case Left(f @ LlmFailure.Malformed(w, _)) =>
          issues :+= w
          lastTruncated = f.truncated
        case Left(f @ LlmFailure.RefusedByCap(_)) =>
          result = Some(
            SynthesisOutcome.Abstained(AbstentionReason.LLM_CAP_REACHED, issues :+ f.message, calls)
          )
        // A provider error is not an output failure, and it is not retried.
        case Left(f @ (_: LlmFailure.Transient | _: LlmFailure.Permanent)) =>
          result = Some(
            SynthesisOutcome.Abstained(
              AbstentionReason.LLM_PROVIDER_ERROR,
              issues :+ f.message,
              calls
            )
          )
        case Left(f) =>
          result = Some(
            SynthesisOutcome.Abstained(
              AbstentionReason.INVALID_LLM_OUTPUT,
              issues :+ f.message,
              calls
            )
          )
    val exhausted =
      if lastTruncated then AbstentionReason.SYNTHESIS_TRUNCATED
      else AbstentionReason.INVALID_LLM_OUTPUT
    result.getOrElse(SynthesisOutcome.Abstained(exhausted, issues, calls))

object AnswerSynthesisAgent:
  /** The retry sentence after a reply that stopped at its output token limit (repair 05). */
  val ShorterDraftSentence: String =
    "Your previous output was cut off at the output token limit before the JSON object was " +
      "complete. Write a shorter draft: at most 4 claims, each one short sentence, and only the " +
      "assertions each claim needs. Return only one valid JSON object."

  /** The synthesizer over the packaged prompt and schema. */
  def create(settings: SynthesisSettings, llm: GuardedLlm): Either[String, AnswerSynthesisAgent] =
    for
      p <- Prompts.synthesis
      s <- Prompts.answerDraftSchema
    yield AnswerSynthesisAgent(settings, llm, p, s)

  private val Fence = "(?s)\\A```(?:json)?\\s*\\n(.*)\\n\\s*```\\z".r

  /** Removes one outer Markdown code fence (```json ... ```), if the whole text is one. */
  def stripFence(text: String): String =
    val t = Option(text).getOrElse("").trim
    t match
      case Fence(inner) => inner.trim
      case _            => t

/** The dry-run synthesizer (deterministic-draft-v2): no model. Each bundle item becomes one claim
  * that restates selected stored values of that item with one assertion per value, so every claim
  * goes through the same verifier as LLM claims. v2 (repair 01 behaviour, versioned in repair 02,
  * H8): identity items of names that did not resolve become no claim. The version is recorded under
  * `promptVersions.synthesis` of every dry-run answer and audit.
  */
object DeterministicDraft extends AnswerSynthesizer:
  val Version: String = "deterministic-draft-v2"
  def promptVersion: String = Version
  def modelVersion: Option[String] = None
  def usesLlm: Boolean = false

  private val MaxValueChars = 120
  private val MaxTextChars = AnswerDraft.MaxClaimTextChars
  private val MaxAssertions = AnswerDraft.MaxAssertionsPerClaim

  private val MetricFields = Vector(
    "rank",
    "rankMetric",
    "rankValue",
    "publicationCount",
    "distinctCoauthorCount",
    "totalCoauthorOccurrences",
    "averageCoauthorsPerPaper",
    "maximumCoauthorsOnOnePaper",
    "weightedDegree",
    "participationCoefficient",
    "crossCommunityDegree",
    "coreness",
    "communityId",
    "componentId",
    "componentSize"
  )
  private val EdgeFields = Vector(
    "jointPublicationCount",
    "firstCollaborationYear",
    "lastCollaborationYear",
    "coauthorRank"
  )
  private val CommunityFields = Vector("communitySize", "memberSampleCount")
  private val WorkFields = Vector("year", "doi", "venueId")
  private val IdentityResolved =
    Vector(
      "researcherId",
      "resolutionStatus",
      "mergeStatus",
      "identityStatus",
      "matchBasis",
      "reasonCodes",
      "institutionCount",
      "institutionIds"
    )

  private def usable(v: String): Boolean =
    v.nonEmpty && v.length <= MaxValueChars && !v.exists(_.isControl)

  /** `prefix` then `name=value` pairs (as many as fit), one assertion per pair. */
  private def restate(
      e: QueryEvidence,
      claimType: ClaimType,
      prefix: String,
      prefixAssertions: Vector[Assertion],
      fieldNames: Vector[String]
  ): Option[DraftClaim] =
    val pairs = fieldNames.flatMap(f => e.fields.get(f).filter(usable).map(f -> _))
    var text = prefix
    var assertions = prefixAssertions
    pairs.foreach { (f, v) =>
      val part = (if text == prefix then ": " else "; ") + s"$f=$v"
      if text.length + part.length + 1 <= MaxTextChars && assertions.size < MaxAssertions then
        text += part
        assertions :+= Assertion(f, v, e.evidenceId)
    }
    Option.when(text.length + 1 <= MaxTextChars && assertions.nonEmpty)(
      DraftClaim(text + ".", Vector(e.evidenceId), claimType, assertions)
    )

  private def windowPart(e: QueryEvidence): (String, Vector[Assertion]) =
    e.graph.flatMap(_.windowId) match
      case Some(w) => (s" in window $w", Vector(Assertion("windowId", w, e.evidenceId)))
      case None    => ("", Vector.empty)

  private def subject(e: QueryEvidence): (String, Vector[Assertion]) =
    val s = e.subjectIds.head
    (s, Vector(Assertion("subjectId", s, e.evidenceId)))

  def claimFor(e: QueryEvidence): Option[DraftClaim] =
    val (w, wa) = windowPart(e)
    e.evidenceType match
      case QueryEvidenceType.METRIC_RECORD =>
        val (s, sa) = subject(e)
        restate(e, ClaimType.METRIC, s"Researcher $s$w", sa ++ wa, MetricFields)
      case QueryEvidenceType.COAUTHOR_EDGE =>
        val (a, b) = (e.subjectIds(0), e.subjectIds(1))
        restate(
          e,
          ClaimType.COAUTHORSHIP,
          s"Researchers $a and $b are coauthors$w",
          Vector(
            Assertion("subjectId", a, e.evidenceId),
            Assertion("subjectId", b, e.evidenceId)
          ) ++ wa,
          EdgeFields
        )
      case QueryEvidenceType.PATH =>
        e.fields.get("pathResearcherIds").filter(_.length <= 900).flatMap { ids =>
          restate(
            e,
            ClaimType.PATH,
            s"Shortest coauthorship path$w: " + e.subjectIds.mkString(" -> "),
            Vector(Assertion("pathResearcherIds", ids, e.evidenceId)) ++ wa,
            Vector("hopCount", "maxDepth")
          )
        }
      case QueryEvidenceType.COMMUNITY_RECORD =>
        val (s, sa) = subject(e)
        restate(e, ClaimType.COMMUNITY, s"Community $s$w", sa ++ wa, CommunityFields)
      case QueryEvidenceType.WORK =>
        val (s, sa) = subject(e)
        restate(e, ClaimType.TEAM_SIZE, s"Work $s", sa, WorkFields)
      case QueryEvidenceType.IDENTITY_RESOLUTION =>
        // Identity items of unresolved names never become claims (repair 01, H1): their
        // candidates are listed only by the deterministic candidate list of the response.
        if e.subjectIds.size == 1 && !ClaimVerificationAgent.withheldFromSynthesis(e) then
          val (s, sa) = subject(e)
          restate(e, ClaimType.IDENTITY, s"Identity of researcher $s", sa, IdentityResolved)
        else None
      case QueryEvidenceType.SEMANTIC_CONTEXT =>
        val (s, sa) = subject(e)
        val label = e.fields.getOrElse("contextLabel", SemanticContextAgent.GeneralLabel)
        val topic = e.fields.get("retrievalMode").contains(SemanticContextAgent.TopicMode)
        e.semantic.map(_.windowId).flatMap { describes =>
          restate(
            e,
            if topic then ClaimType.TOPIC_ASSOCIATION else ClaimType.EXPLANATION,
            s"Semantic context ($label) describes entity $s, window $describes",
            sa :+ Assertion("windowId", describes, e.evidenceId),
            Vector("documentType")
          )
        }

  def draft(input: SynthesisInput): SynthesisOutcome =
    SynthesisOutcome.Drafted(input.evidence.flatMap(claimFor), 0, 0)

/** Code-built claims for secondary orderings (ordering-claims-v2). The LLM never orders
  * researchers: each ordering becomes RANKING claims listing researcher IDs in the computed order,
  * each with its stored value, every position asserted against the METRIC_RECORD it was read from
  * (`researcherId` and the ordering property), so the verifier checks every value and the order.
  * Long orderings are split into consecutive claims that fit the claim bounds. v2 (repair 01): the
  * header holds no ranking word (`rank`, `ranked`), which the verifier treats as a rank claim.
  */
object OrderingClaims:
  val Version: String = "ordering-claims-v2"

  def build(o: SecondaryOrdering): Vector[DraftClaim] =
    val header =
      s"Secondary ordering by ${o.metric} (stored property ${o.property}, descending; ties by " +
        s"position in the primary list, then researcher ID) of the researchers of the primary " +
        s"list in window ${o.windowId}"
    val maxText = AnswerDraft.MaxClaimTextChars
    val maxAssertions = AnswerDraft.MaxAssertionsPerClaim
    val claims = Vector.newBuilder[DraftClaim]
    var text = ""
    var assertions = Vector.empty[Assertion]
    var evidence = Vector.empty[String]
    var first = true
    def start(): Unit =
      text = header + (if first then "" else " (continued)") + ": "
      assertions = Vector.empty
      evidence = Vector.empty
    def flush(): Unit =
      if evidence.nonEmpty then
        val wa = Assertion("windowId", o.windowId, evidence.head)
        claims += DraftClaim(
          text.stripSuffix("; ") + ".",
          evidence,
          ClaimType.RANKING,
          wa +: assertions
        )
        first = false
    start()
    o.positions.foreach { p =>
      val entry =
        p.value.fold(s"${p.researcherId} (no stored value)")(v => s"${p.researcherId} ($v)")
      val add = Vector(Assertion("researcherId", p.researcherId, p.evidenceId)) ++
        p.value.map(v => Assertion(o.property, v, p.evidenceId))
      val fits = text.length + entry.length + 3 <= maxText &&
        assertions.size + add.size + 1 <= maxAssertions &&
        evidence.size + 1 <= AnswerDraft.MaxEvidenceIdsPerClaim
      if !fits then
        flush()
        start()
      text += entry + "; "
      assertions ++= add
      if !evidence.contains(p.evidenceId) then evidence :+= p.evidenceId
    }
    flush()
    claims.result()
