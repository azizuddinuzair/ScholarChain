package scholarchain.core

import scholarchain.core.SemanticTestData.*
import scholarchain.core.TestData.*
import scholarchain.core.config.{LlmProvider, PriceTier}
import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.ids.StableHash
import scholarchain.core.model.*
import scholarchain.core.runtime.*
import scholarchain.core.storage.{SubsetFile, SubsetIndex, VectorDocumentType, VectorSubsetManifest}
import scholarchain.core.wire.SchemaVersions

/** Valid Phase 9 runtime sample records. They mirror `runtime_fixtures()` in the independent Python
  * generator; values marked GOLDEN come from it: `python3 -I
  * modules/core/src/test/resources/golden/ids.py`.
  */
object RuntimeTestData:
  val P9Query = "qry-test-9"
  val T3 = "T3_METRICS_BY_RESEARCHER_AND_WINDOW"
  val LlmModelId = "claude-haiku-5-5"

  // GOLDEN: the RAG text object key of SemanticText (no bucket).
  val P9TextKey: String =
    "texts/researcher-profile-v1/run_id=" + Hex + "/" + SemanticTextHash.stripPrefix("sha256:") +
      ".json"
  // GOLDEN: TemplateParameterHash.of(T3, {researcherId: R1, windowId: WindowId})
  val P9ParameterHash = "sha256:b46a71c749eb4f7aafb8f5b6dca6db377e047c08d047484ca8c1273e96508c9b"
  // GOLDEN
  val P9MetricEvidenceId =
    "sc:evidence:87ab0694edb676916e6a74c716221deaf95b91cd7c1ce0f05491ab39fe86997b"
  // GOLDEN
  val P9SemanticEvidenceId =
    "sc:evidence:b68d6f6457039c86227af972df7e542cfd0be5147f85a2c9332053c2e54607fc"
  // GOLDEN
  val P9BundleId =
    "sc:evidence-bundle:82d6a2e143c550f1af9b0baeb5bbe58b2b69ab81305edc986cbc24de19bb2eab"
  // GOLDEN: selectionConfigHash({maxVectors: 10, windowIds: all-years})
  val P9SelectionHash = "sha256:fb5c3541e1fe044a5bb2551907379e6e7872e0328abf2d35d22126860c99adf9"
  // GOLDEN: SHA-256 of the compact JSON of `response`
  val P9AnswerHash = "sha256:ca76692cfcdb042d5b446923c57c104782dc73226923002b4dd07cc7a2ad4b5c"
  // GOLDEN: QueryRequestHash of query-audit-v2-requests.json "planned"
  val P9RequestHash = "sha256:a5f01f0e9470767ed31d9a5e6a6646e4fe6240453fa6ed172c7ec733a73ee9ce"
  // GOLDEN: QuestionHash of the "planned" request's question
  val P9QuestionHash = "sha256:f9dac4c22c4543ddc69f74117d2ea27090d873a21aa5fafe2f4c8637d1ba4f72"
  // GOLDEN: QueryRequestHash of query-audit-v2-requests.json "unplanned"
  val P9UnplannedRequestHash =
    "sha256:58dfb84277e38d578989fd9e4bdd48c571f4e57b890efee49077ae88bc9fdb57"
  // GOLDEN: QuestionHash of the "unplanned" request's question
  val P9UnplannedQuestionHash =
    "sha256:e7c0f9fc14d9a00030a953de8ab588f3d0a5233f6e86f89c22de92ede550fb26"
  // GOLDEN: SHA-256 of the compact JSON of `plannerAbstention`
  val P9UnplannedAnswerHash =
    "sha256:5f3040c93822904f5f5092f81bfd15f9c3526c953a6e852a261fffd74cfb6468"
  // GOLDEN: SHA-256 of the compact JSON of `providerErrorAbstention`
  val P9ProviderErrorAnswerHash =
    "sha256:747bed6e15c90ae0617869ee46b6d8b2b1fba55f9c8b8f02f4edcf3adb619145"
  // GOLDEN: SHA-256 of the compact JSON of `truncatedAbstention`
  val P9TruncatedAnswerHash =
    "sha256:677665810da1d6295d12ab56233f45a20c9d4854d4c683c24a3ba648a1df7a6b"

  def runtimeProv(
      schema: String,
      runId: String,
      policy: Option[String],
      model: Option[String]
  ): Provenance =
    Provenance(Vector(SourceRef(SourceType.DBLP, R1, Snapshot)), runId, policy, model, None, schema)

  val plan: QueryPlan = QueryPlan(
    SchemaVersions.QueryPlan,
    P9Query,
    Vector(QueryOperation.RESEARCHER_PROFILE, QueryOperation.SEMANTIC_EXPLANATION),
    Vector("Josiah Carberry"),
    Vector.empty,
    WindowId,
    Vector.empty,
    None,
    Vector.empty,
    false,
    false,
    false,
    false,
    None,
    None,
    None,
    None,
    None,
    PlanSource.MERGED,
    Some("planner-v1"),
    Some(LlmModelId)
  )

  /** The course spec's representative `/v1/query` request (docs/course-spec.md, "POST /v1/query"):
    * "Which researchers have the most distinct coauthors in distributed systems since 2015, which
    * of them participated in the largest author teams, and which are the strongest bridges between
    * collaboration communities?" with constraints yearFrom 2015, yearTo 2026, topics ["distributed
    * systems"], analysis rankingMetric DISTINCT_COAUTHOR_COUNT and all four include flags true,
    * retrieval graphLimit 100, maxPathDepth 6. As a structured query-plan-v3: one primary C_r
    * ranking of the topic candidates in y2015-2026, re-ordered by team size (M_r) and bridge
    * participation, with every analysis flag on.
    */
  val specQuestionPlan: QueryPlan = QueryPlan(
    SchemaVersions.QueryPlan,
    "qry-spec-1",
    Vector(QueryOperation.RANK_RESEARCHERS, QueryOperation.SEMANTIC_TOPIC_CANDIDATES),
    Vector.empty,
    Vector.empty,
    "y2015-2026",
    Vector.empty,
    Some(CollaborationMetric.DISTINCT_COAUTHOR_COUNT),
    Vector(
      CollaborationMetric.MAXIMUM_COAUTHORS_ON_ONE_PAPER,
      CollaborationMetric.PARTICIPATION_COEFFICIENT
    ),
    includeTeamSize = true,
    includeBridgeMetrics = true,
    includeCommunities = true,
    includePaths = true,
    Some(100),
    Some(6),
    Some("distributed systems"),
    None,
    None,
    PlanSource.STRUCTURED,
    None,
    None
  )

  /** A structured shortest-path plan (no planner involved). */
  val pathPlan: QueryPlan = plan.copy(
    operations = Vector(QueryOperation.SHORTEST_PATH),
    researcherNames = Vector("Josiah Carberry", "Wei Wang 0001"),
    windowId = "all-years",
    maxDepth = Some(6),
    planSource = PlanSource.STRUCTURED,
    plannerPromptVersion = None,
    plannerModelVersion = None
  )

  val certainCandidate: ResolutionCandidate = ResolutionCandidate(
    R1,
    "Josiah Carberry",
    MergeStatus.UNMERGED,
    MatchOutcome.ACCEPTED,
    Some(OrcidId),
    None,
    Vector(CoauthorSummary(R2, "Example Author", 2L)),
    Some(2L),
    MatchBasis.EXACT_NAME_KEY
  )

  val homonymCandidate: ResolutionCandidate = ResolutionCandidate(
    R3,
    "Josiah Carberry 0002",
    MergeStatus.REJECTED_HOMONYM,
    MatchOutcome.UNRESOLVED,
    None,
    None,
    Vector.empty,
    Some(1L),
    MatchBasis.EXACT_NAME_KEY
  )

  val ambiguous: ResolutionResult = ResolutionResult(
    SchemaVersions.ResolutionResult,
    "Josiah Carberry",
    "josiah carberry",
    ResolutionStatus.AMBIGUOUS,
    Vector(certainCandidate, homonymCandidate),
    Vector(ResolutionReason.MULTIPLE_CANDIDATES, ResolutionReason.IDENTITY_UNCERTAIN),
    GraphRunIdValue
  )

  val resolved: ResolutionResult = ambiguous.copy(
    status = ResolutionStatus.RESOLVED,
    candidates = Vector(certainCandidate),
    reasonCodes = Vector(ResolutionReason.UNIQUE_MATCH)
  )

  val notFound: ResolutionResult = ambiguous.copy(
    queryName = "Nobody Atall",
    nameKey = "nobody atall",
    status = ResolutionStatus.NOT_FOUND,
    candidates = Vector.empty,
    reasonCodes = Vector(ResolutionReason.NO_CANDIDATE)
  )

  val metricGraph: GraphEvidenceRef =
    GraphEvidenceRef(GraphRunIdValue, GraphPolicy, Some(WindowId), T3, P9ParameterHash)

  val metricFields: Map[String, String] = Map(
    "distinctCoauthorCount" -> "2",
    "publicationCount" -> "2",
    "researcherId" -> R1,
    "windowId" -> WindowId
  )

  val metricEvidence: QueryEvidence = QueryEvidence(
    SchemaVersions.QueryEvidence,
    P9MetricEvidenceId,
    QueryEvidenceType.METRIC_RECORD,
    Vector(R1),
    metricFields,
    Some(metricGraph),
    None,
    None,
    runtimeProv(SchemaVersions.QueryEvidence, GraphRunIdValue, Some(GraphPolicy), None)
  )

  val semanticRef: SemanticEvidenceRef = SemanticEvidenceRef(
    0.75,
    "researcher-profile-v1",
    SemanticVectorKey,
    P9TextKey,
    ModelVersion,
    SemanticTextHash,
    WindowId
  )

  val semanticEvidence: QueryEvidence = QueryEvidence(
    SchemaVersions.QueryEvidence,
    P9SemanticEvidenceId,
    QueryEvidenceType.SEMANTIC_CONTEXT,
    Vector(R1),
    Map.empty,
    None,
    Some(semanticRef),
    Some(SemanticText),
    runtimeProv(SchemaVersions.QueryEvidence, EmbeddingRunIdValue, None, Some(ModelVersion))
  )

  val bundle: QueryEvidenceBundle = QueryEvidenceBundle(
    SchemaVersions.QueryEvidenceBundle,
    P9BundleId,
    P9Query,
    GraphRunIdValue,
    Vector(metricEvidence),
    Vector(semanticEvidence),
    Some(EmbeddingInputType.QUERY),
    12000,
    420,
    "truncation-v1",
    Vector.empty,
    runtimeProv(SchemaVersions.QueryEvidenceBundle, GraphRunIdValue, Some(GraphPolicy), None)
  )

  val claimText = "Josiah Carberry has 2 distinct coauthors in window y2021-2025."

  val assertions: Vector[Assertion] = Vector(
    Assertion("distinctCoauthorCount", "2", P9MetricEvidenceId),
    Assertion("windowId", WindowId, P9MetricEvidenceId)
  )

  val draft: AnswerDraft = AnswerDraft(
    SchemaVersions.AnswerDraft,
    Vector(DraftClaim(claimText, Vector(P9MetricEvidenceId), ClaimType.METRIC, assertions)),
    Vector("No institution evidence exists for this researcher.")
  )

  val claim: AnswerClaim = AnswerClaim(
    SchemaVersions.AnswerClaim,
    "claim-1",
    claimText,
    ClaimType.METRIC,
    Vector(P9MetricEvidenceId),
    assertions,
    VerificationStatus.VERIFIED,
    None,
    Vector.empty
  )

  val removedClaim: AnswerClaim = AnswerClaim(
    SchemaVersions.AnswerClaim,
    "claim-2",
    "Josiah Carberry has 9 distinct coauthors.",
    ClaimType.METRIC,
    Vector(P9MetricEvidenceId),
    Vector(Assertion("distinctCoauthorCount", "9", P9MetricEvidenceId)),
    VerificationStatus.CONFLICTING,
    None,
    Vector("ASSERTION_VALUE_MISMATCH")
  )

  val response: AnswerResponse = AnswerResponse(
    SchemaVersions.AnswerResponse,
    P9Query,
    Some(WindowId),
    claimText,
    Vector(claim),
    Vector.empty,
    Vector(removedClaim),
    false,
    Vector.empty,
    Vector.empty,
    Vector("One homonym candidate is unresolved."),
    Vector.empty,
    Some(P9BundleId),
    GraphRunIdValue,
    Map("planner" -> "planner-v1", "synthesis" -> "synthesis-v1"),
    Map("llm" -> LlmModelId, "embedding" -> ModelVersion)
  )

  val audit: QueryAuditRecord = QueryAuditRecord.planned(
    P9Query,
    P9RequestHash,
    Some(P9QuestionHash),
    plan,
    Vector(R1),
    Some(P9BundleId),
    Vector(P9MetricEvidenceId, P9SemanticEvidenceId),
    Map("graphPolicyVersion" -> GraphPolicy),
    GraphRunIdValue,
    Map("planner" -> "planner-v1", "synthesis" -> "synthesis-v1"),
    Map("QueryPlan" -> "query-plan-v3", "AnswerDraft" -> "answer-draft-v1"),
    Map("llm" -> LlmModelId, "embedding" -> ModelVersion),
    Vector(StageTokens("planner", 1, 2000L, 200L), StageTokens("synthesis", 1, 12000L, 2500L)),
    Map("plan" -> 812L, "retrieve" -> 140L, "synthesize" -> 2210L, "verify" -> 3L),
    VerificationCounts(1, 0, 0, 1),
    false,
    Vector.empty,
    P9AnswerHash,
    "2026-11-19T12:00:00Z",
    Vector.empty,
    Vector(
      LlmCallOutcome("planner", LlmCallStatus.SUCCEEDED, Some("end_turn"), None),
      LlmCallOutcome("synthesis", LlmCallStatus.SUCCEEDED, Some("end_turn"), None)
    )
  )

  /** A planner abstention (planner output invalid after the retry): no plan, no retrieval. */
  val P9UnplannedQuery = "qry-test-9-abstain"

  val plannerAbstention: AnswerResponse = AnswerResponse(
    SchemaVersions.AnswerResponse,
    P9UnplannedQuery,
    None,
    "",
    Vector.empty,
    Vector.empty,
    Vector.empty,
    true,
    Vector(AbstentionReason.INVALID_LLM_OUTPUT),
    Vector.empty,
    Vector("the planner output stayed invalid after the allowed retry"),
    Vector.empty,
    None,
    GraphRunIdValue,
    Map("planner" -> "planner-v2", "synthesis" -> "not-used"),
    Map("planner" -> LlmModelId, "synthesis" -> "not-used", "embedding" -> "not-used")
  )

  val unplannedAudit: QueryAuditRecord = QueryAuditRecord.unplanned(
    P9UnplannedQuery,
    P9UnplannedRequestHash,
    Some(P9UnplannedQuestionHash),
    Map("graphPolicyVersion" -> GraphPolicy),
    GraphRunIdValue,
    Map("planner" -> "planner-v2", "synthesis" -> "not-used"),
    Map(
      "QueryPlan" -> "query-plan-v3",
      "PlanProposal" -> "plan-proposal-v2",
      "QueryAudit" -> "query-audit-v4"
    ),
    Map("planner" -> LlmModelId, "synthesis" -> "not-used", "embedding" -> "not-used"),
    Vector(StageTokens("planner", 2, 3100L, 410L)),
    Map("planner" -> 1530L),
    Vector(AbstentionReason.INVALID_LLM_OUTPUT),
    P9UnplannedAnswerHash,
    "2026-11-20T09:30:00Z",
    Vector.empty,
    Vector.fill(2)(
      LlmCallOutcome(
        "planner",
        LlmCallStatus.MALFORMED_OUTPUT,
        Some("end_turn"),
        Some("plan proposal: operation 'listVenues' is not in the allowlist")
      )
    )
  )

  val plannerLine: LlmSpendLedgerLine = LlmSpendLedgerLine(
    SchemaVersions.LlmSpendLedger,
    "p09-test-run",
    1L,
    "2026-11-19T12:00:01Z",
    LlmProvider.ANTHROPIC,
    LlmModelId,
    LlmOperation.MESSAGES,
    "planner",
    Some(P9Query),
    2000L,
    200L,
    PriceTier.STANDARD,
    0.0003,
    1L,
    0.0003,
    LlmCallStatus.SUCCEEDED,
    None
  )

  val ledgerLine: LlmSpendLedgerLine = LlmSpendLedgerLine(
    SchemaVersions.LlmSpendLedger,
    "p09-test-run",
    2L,
    "2026-11-19T12:00:05Z",
    LlmProvider.ANTHROPIC,
    LlmModelId,
    LlmOperation.MESSAGES,
    "synthesis",
    Some(P9Query),
    12000L,
    2500L,
    PriceTier.STANDARD,
    0.00245,
    2L,
    0.00275,
    LlmCallStatus.SUCCEEDED,
    None,
    Some("end_turn"),
    None
  )

  /** The redacted reason of a permanent provider failure (llm-spend-ledger-v2). */
  val http400Failure: LlmFailureDetail = LlmFailureDetail(
    LlmFailureKind.HTTP_ERROR_STATUS,
    Some(400),
    Some("invalid_request_error"),
    Some("messages.0.content: text content blocks must be non-empty")
  )

  /** A permanent provider failure: the request was sent and counted, no usage, $0. */
  val failureLine: LlmSpendLedgerLine = LlmSpendLedgerLine(
    SchemaVersions.LlmSpendLedger,
    "p09-test-run",
    3L,
    "2026-11-19T12:00:09Z",
    LlmProvider.ANTHROPIC,
    LlmModelId,
    LlmOperation.MESSAGES,
    "planner",
    Some(P9UnplannedQuery),
    0L,
    0L,
    PriceTier.STANDARD,
    0.0,
    3L,
    0.00275,
    LlmCallStatus.PERMANENT_FAILURE,
    Some(http400Failure)
  )

  /** A planner abstention on a provider error (answer-response-v2 with LLM_PROVIDER_ERROR). */
  val providerErrorAbstention: AnswerResponse = plannerAbstention.copy(
    abstentionReasons = Vector(AbstentionReason.LLM_PROVIDER_ERROR),
    uncertaintyNotes = Vector(
      "the planner request failed with a provider error (HTTP 400, invalid_request_error); no " +
        "retry was made"
    )
  )

  /** The planner's permanent failure as the audit records it (same detail as `failureLine`). */
  val plannerFailure: LlmCallFailure =
    LlmCallFailure("planner", LlmCallStatus.PERMANENT_FAILURE, http400Failure)

  /** The audit of `providerErrorAbstention` (query-audit-v3, unplanned, LLM_PROVIDER_ERROR): one
    * planner request sent and failed with no usage, named in `llmFailures`.
    */
  val providerErrorAudit: QueryAuditRecord = QueryAuditRecord.unplanned(
    P9UnplannedQuery,
    P9UnplannedRequestHash,
    Some(P9UnplannedQuestionHash),
    Map("graphPolicyVersion" -> GraphPolicy),
    GraphRunIdValue,
    Map("planner" -> "planner-v2", "synthesis" -> "not-used"),
    Map(
      "QueryPlan" -> "query-plan-v3",
      "PlanProposal" -> "plan-proposal-v2",
      "QueryAudit" -> "query-audit-v4"
    ),
    Map("planner" -> LlmModelId, "synthesis" -> "not-used", "embedding" -> "not-used"),
    Vector(StageTokens("planner", 1, 0L, 0L)),
    Map("planner" -> 240L),
    Vector(AbstentionReason.LLM_PROVIDER_ERROR),
    P9ProviderErrorAnswerHash,
    "2026-11-20T09:31:00Z",
    Vector(plannerFailure),
    Vector(LlmCallOutcome("planner", LlmCallStatus.PERMANENT_FAILURE, None, None))
  )

  /** The redacted parser rejection reasons of the two truncated synthesis replies. */
  val TruncatedReason7 = "answer draft is not complete JSON: the input ended inside claims[7]"
  val TruncatedReason5 = "answer draft is not complete JSON: the input ended inside claims[5]"

  /** A synthesis reply cut off at the 8,000-token output limit (llm-spend-ledger-v3). */
  val truncatedLine: LlmSpendLedgerLine = new LlmSpendLedgerLine(
    SchemaVersions.LlmSpendLedger,
    "p09-test-run",
    4L,
    "2026-11-19T12:00:20Z",
    LlmProvider.ANTHROPIC,
    LlmModelId,
    LlmOperation.MESSAGES,
    "synthesis",
    Some(P9Query),
    12000L,
    8000L,
    PriceTier.STANDARD,
    0.0052,
    4L,
    0.00795,
    LlmCallStatus.MALFORMED_OUTPUT,
    None,
    Some(LlmCallOutcome.MaxTokens),
    Some(TruncatedReason7)
  )

  /** A synthesis abstention on truncation (answer-response-v2 with SYNTHESIS_TRUNCATED). */
  val truncatedAbstention: AnswerResponse = response.copy(
    answerText = "",
    verifiedClaims = Vector.empty,
    removedClaims = Vector.empty,
    abstained = true,
    abstentionReasons = Vector(AbstentionReason.SYNTHESIS_TRUNCATED),
    uncertaintyNotes = Vector(
      "the answer writer reply was cut off at its output limit after the allowed retry; no " +
        "claim is shown"
    ),
    promptVersions = Map("planner" -> "planner-v1", "synthesis" -> "synthesis-v4")
  )

  /** The audit of `truncatedAbstention` (query-audit-v4, planned, SYNTHESIS_TRUNCATED). */
  val truncatedAudit: QueryAuditRecord = audit.copy(
    promptVersions = Map("planner" -> "planner-v1", "synthesis" -> "synthesis-v4"),
    tokenCounts =
      Vector(StageTokens("planner", 1, 2000L, 200L), StageTokens("synthesis", 2, 24000L, 16000L)),
    stageLatenciesMs =
      Map("plan" -> 812L, "retrieve" -> 140L, "synthesize" -> 41800L, "verify" -> 0L),
    verificationCounts = VerificationCounts(0, 0, 0, 0),
    abstained = true,
    abstentionReasons = Vector(AbstentionReason.SYNTHESIS_TRUNCATED),
    llmCalls = Vector(
      LlmCallOutcome("planner", LlmCallStatus.SUCCEEDED, Some("end_turn"), None),
      LlmCallOutcome(
        "synthesis",
        LlmCallStatus.MALFORMED_OUTPUT,
        Some(LlmCallOutcome.MaxTokens),
        Some(TruncatedReason7)
      ),
      LlmCallOutcome(
        "synthesis",
        LlmCallStatus.MALFORMED_OUTPUT,
        Some(LlmCallOutcome.MaxTokens),
        Some(TruncatedReason5)
      )
    ),
    answerHash = P9TruncatedAnswerHash,
    recordedAt = "2026-11-21T10:00:00Z"
  )

  /** The W3C trace-id of the Phase 10 Session B repair 02 examples (the step 8 review's failing
    * input: `traceparent: 00-0af7651916cd43dd8448eb211c80319c-...`).
    */
  val P10TraceId: String = "0af7651916cd43dd8448eb211c80319c"

  /** `audit` written by a run with trace ID [[P10TraceId]] (query-audit-v5, planned), built through
    * the factory's trailing `traceId` parameter.
    */
  val tracedAudit: QueryAuditRecord = QueryAuditRecord.planned(
    audit.queryId,
    audit.requestHash,
    audit.questionHash,
    plan,
    audit.resolvedResearcherIds,
    audit.evidenceBundleId,
    audit.evidenceIds,
    audit.metricVersions,
    audit.graphRunId,
    audit.promptVersions,
    audit.schemaVersions,
    audit.modelVersions,
    audit.tokenCounts,
    audit.stageLatenciesMs,
    audit.verificationCounts,
    audit.abstained,
    audit.abstentionReasons,
    audit.answerHash,
    audit.recordedAt,
    audit.llmFailures,
    audit.llmCalls,
    traceId = Some(P10TraceId)
  )

  /** `unplannedAudit` written by a run with trace ID [[P10TraceId]] (query-audit-v5, unplanned):
    * the workflow records the audit version it writes under `QueryAudit` in `schemaVersions`
    * (`QueryAuditRecord.schemaVersionFor`).
    */
  val tracedUnplannedAudit: QueryAuditRecord = unplannedAudit
    .withTraceId(Some(P10TraceId))
    .copy(schemaVersions =
      unplannedAudit.schemaVersions + ("QueryAudit" -> QueryAuditRecord.schemaVersionFor(
        Some(P10TraceId)
      ))
    )

  /** Every drafted claim was removed by the verifier: NO_VERIFIED_CLAIMS (answer-response-v2). */
  val noVerifiedClaimsAbstention: AnswerResponse = response.copy(
    answerText = "",
    verifiedClaims = Vector.empty,
    labelledClaims = Vector.empty,
    removedClaims = Vector(removedClaim),
    abstained = true,
    abstentionReasons = Vector(AbstentionReason.NO_VERIFIED_CLAIMS),
    uncertaintyNotes = Vector("no drafted claim passed verification, so no claim is shown")
  )

  /** A retrieval stage timed out: RETRIEVAL_STAGE_UNAVAILABLE (retryable, answer-response-v2). No
    * evidence bundle was assembled and the synthesis stage was not reached.
    */
  val retrievalStageUnavailableAbstention: AnswerResponse = response.copy(
    answerText = "",
    verifiedClaims = Vector.empty,
    labelledClaims = Vector.empty,
    removedClaims = Vector.empty,
    abstained = true,
    abstentionReasons = Vector(AbstentionReason.RETRIEVAL_STAGE_UNAVAILABLE),
    uncertaintyNotes = Vector(
      "the metrics retrieval stage failed with TIMEOUT (retryable); no evidence was gathered, so " +
        "no claim is shown"
    ),
    evidenceBundleId = None,
    promptVersions = Map("planner" -> "planner-v1")
  )

  /** A retrieval stage's query was rejected: RETRIEVAL_STAGE_FAILED (not retryable). */
  val retrievalStageFailedAbstention: AnswerResponse = retrievalStageUnavailableAbstention.copy(
    abstentionReasons = Vector(AbstentionReason.RETRIEVAL_STAGE_FAILED),
    uncertaintyNotes = Vector(
      "the path retrieval stage failed with BAD_QUERY (not retryable); no evidence was gathered, " +
        "so no claim is shown"
    )
  )

  val subset: VectorSubsetManifest = VectorSubsetManifest(
    SchemaVersions.VectorSubset,
    EmbeddingRunIdValue,
    ParquetSha,
    GraphRunIdValue,
    ModelVersion,
    4,
    "float32-le",
    "s3-vectors-metadata-v2",
    "vector-subset-selection-v1",
    P9SelectionHash,
    10,
    3L,
    Vector(
      SubsetIndex(
        "collaboration-path-v1",
        VectorDocumentType.COLLABORATION_PATH,
        2L,
        SubsetFile("collaboration-path-v1/vectors.f32", StableHash.plainSha256("vectors-a"), 32L),
        SubsetFile(
          "collaboration-path-v1/metadata.jsonl",
          StableHash.plainSha256("metadata-a"),
          900L
        )
      ),
      SubsetIndex(
        "researcher-profile-v1",
        VectorDocumentType.RESEARCHER_PROFILE,
        1L,
        SubsetFile("researcher-profile-v1/vectors.f32", StableHash.plainSha256("vectors-b"), 16L),
        SubsetFile(
          "researcher-profile-v1/metadata.jsonl",
          StableHash.plainSha256("metadata-b"),
          450L
        )
      )
    ),
    "2026-11-19T12:00:00Z"
  )
