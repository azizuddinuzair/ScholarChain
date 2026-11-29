package scholarchain.core.wire

/** Current schema version of every wire record. A wire change (field added, removed, renamed,
  * retyped, or an enum case renamed) requires a new version here, an entry in `supported`, and
  * updated frozen contract fixtures under `modules/core/src/test/resources/wire/`.
  *
  * Version history:
  *   - v1 (Phase 3): first contract.
  *   - v2 (Phase 3 repair 01, human decision 5): `Provenance` replaced its single `sourceDataset`,
  *     `sourceRecordId`, and `snapshot` fields with a non-empty `sources` list of `SourceRef`
  *     values. Every record that carries provenance moved to v2 (EvidenceBundle also embeds
  *     EvidenceItem). QueryPlan, AnswerClaim, AnswerResponse, and RunManifest carry no provenance
  *     and stay at v1.
  *   - Phase 4 step 3d (repair 03): mention-level contracts for the pipeline before entity
  *     resolution. New records at v1: AuthorPaperRecord (`author-paper-v1`), MentionTeam
  *     (`mention-team-v1`), MentionPairCandidate (`mention-pair-candidate-v1`), SourceAuthorProfile
  *     (`source-author-profile-v1`), WorkText (`work-text-v1`), and RejectRecord (`reject-v1`, no
  *     provenance). MatchCandidate moved to v3: it added typed endpoint kinds `sourceKind` and
  *     `targetKind` (MatchRefKind), so mentions and source author profiles can be candidates;
  *     `match-candidate-v1` and `match-candidate-v2` are retired. The researcher-level records are
  *     unchanged.
  *   - Phase 5 Session B: MatchCandidate moved to v4. It adds a required `featureSetVersion` (the
  *     deterministic feature set, which Phase 4 wrote into `provenance.modelVersion`; that field is
  *     now free for a model such as the LLM adjudicator), and `score` became `Option[Double]` (null
  *     on the wire when the primary feature is missing, finding D1-new). `match-candidate-v3` is
  *     retired.
  *   - Phase 5 Session B step 3b (human ruling, repair 03): MatchDecision moved to v3. It adds a
  *     required `featureSetVersion`, so the feature set is recorded on the decision while
  *     `provenance.modelVersion` holds the LLM adjudication model. `match-decision-v1` and
  *     `match-decision-v2` are retired.
  *   - Phase 5 Session B step 5a (human ruling, repair 04): MatchDecision moved to v4. It adds
  *     typed endpoint kinds `sourceKind` and `targetKind` (MatchRefKind), validated exactly like
  *     MatchCandidate's, so a researcher decision between two mentions or two source author
  *     profiles is valid, and a required `matchPath` (MatchPath: EXACT_ID,
  *     DETERMINISTIC_BIBLIOGRAPHIC, PROBABILISTIC, LLM_ADJUDICATED) that replaces the
  *     `MATCH_PATH:<path>` entry in `rulesFired` (now rejected). `match-decision-v3` is retired.
  *   - Phase 6 step 1 (graph contracts): CanonicalResearcher moved to v3 (DBLP person names,
  *     external IDs, merge status, cluster size, identity-uncertainty counts); CoauthorEdge moved
  *     to v3 (`windowId` and the support pointer `supportRowCount`); ResearcherMetrics moved to v3
  *     (`windowId`, `maximumTeamWorkCount`, `inLargestComponent`, `communitySize`,
  *     `distinctOtherCommunityCount`, `bridgeScore`; T_r and M_r count distinct canonical
  *     researchers). Their v2 versions are retired. New records at v1: MentionResolution,
  *     CoauthorEdgeSupport, ComponentSummary, CommunityRecord (`community-v1`), CommunityLink,
  *     PathEvidence, DistanceEstimate, TemporalTrendRow, ResearcherTemporalDelta, ResearcherFact,
  *     CommunityFact, PathFact, WorkFact, GraphRunManifest and LoadManifest (both without
  *     provenance).
  *   - Phase 6 repair 01 (human rulings H1 and H2): MergeStatus gained REJECTED_ID_CONFLICT and
  *     REJECTED_HOMONYM. CanonicalResearcher (`canonical-researcher-v3`) and MentionResolution
  *     (`mention-resolution-v1`) keep their versions: both were introduced in Phase 6 step 1 and
  *     had not been ratified or committed when the enum was extended, so no released wire format
  *     changed. The existing frozen fixtures are unchanged; a frozen fixture per new value was
  *     added.
  *   - Phase 7 step 1 (storage contracts): new operational record LoadFilesManifest
  *     (`load-files-manifest-v1`, no provenance), the manifest of the Phase 7 load files. The
  *     storage contracts themselves (Neptune CSV, DynamoDB items, S3 layout, S3 Vectors metadata)
  *     are versioned in `scholarchain.core.storage.StorageContractVersions`. No existing wire
  *     format changed.
  *   - Phase 8 step 1 (semantic-context and embedding contracts, repair 01 rulings H1 and H2): new
  *     records at v1: the fact-file rows (`fact-file-v1`, one row type per document type, each with
  *     provenance), FactFilesManifest (`fact-files-manifest-v1`, no provenance), SemanticDocument
  *     (`semantic-document-v1`, with provenance), EmbeddingRunManifest
  *     (`embedding-run-manifest-v1`, no provenance), and SpendLedgerLine (`spend-ledger-v1`, no
  *     provenance). No existing wire format changed.
  *   - Phase 9 step 1 (runtime collaboration-analysis contracts, package
  *     `scholarchain.core.runtime`): QueryPlan moved to v2 (closed 12-operation allowlist, typed
  *     parameters only, window by configured window ID), AnswerClaim moved to v2 (claim type,
  *     assertions, four verifier statuses), and AnswerResponse moved to v2 (verified, labelled, and
  *     removed claims, abstention, ambiguous-name candidates); their v1 versions are retired. The
  *     enums QueryOperation and VerificationStatus moved with them and changed their cases. New
  *     records at v1: ResolutionResult (`resolution-result-v1`, no provenance), QueryEvidence
  *     (`query-evidence-v1`, with provenance), QueryEvidenceBundle (`query-evidence-bundle-v1`,
  *     with provenance), AnswerDraft (`answer-draft-v1`, the LLM output schema, no provenance),
  *     QueryAuditRecord (`query-audit-v1`, no provenance), LlmSpendLedgerLine
  *     (`llm-spend-ledger-v1`, no provenance), and VectorSubsetManifest (`vector-subset-v1`, no
  *     provenance). EvidenceItem and EvidenceBundle (evidence-v2) are unchanged: they remain the
  *     Phase 7 DynamoDB EvidenceBundle item contract.
  *   - Phase 9 pre-emptive routing before step 4b (human decision, Item 2): QueryPlan moved to v3.
  *     It keeps one primary ranking metric and adds the course spec's `/v1/query` analysis flags
  *     (includeTeamSize, includeBridgeMetrics, includeCommunities, includePaths) and a bounded list
  *     of allowlisted secondary-ordering metrics; query-plan-v2 is retired. The query-audit-v1
  *     record embeds the plan with the plan's own schemaVersion, so its own fields are unchanged.
  *   - Phase 9 pre-emptive routing before step 5 (human decision 1): QueryAuditRecord moved to
  *     `query-audit-v2`. The plan is optional, so an abstention before or during planning still
  *     gets an audit record, and every record carries `requestHash` (QueryRequestHash) and an
  *     optional `questionHash` (QuestionHash); the raw question is never stored. query-audit-v1 is
  *     retired (it was never committed). The dynamodb-query-audit-v1 item layout is unchanged: its
  *     `auditSchemaVersion` attribute now carries `query-audit-v2`.
  *   - Phase 9 repair 04, part 1 (human ruling 2026-11-21, failure reporting): LlmSpendLedgerLine
  *     moved to `llm-spend-ledger-v2`. It adds `failure` (an optional LlmFailureDetail: failure
  *     kind, HTTP status, provider error type, redacted provider message), allowed only on a
  *     TRANSIENT_FAILURE or PERMANENT_FAILURE line; `llm-spend-ledger-v1` is retired.
  *     AbstentionReason gained LLM_PROVIDER_ERROR (also a planning abstention reason).
  *     AnswerResponse keeps `answer-response-v2`, as MergeStatus did in Phase 6 repair 01: adding
  *     an enum case is not a field change, answer-response-v2 was introduced in this unratified,
  *     uncommitted phase, and every existing v2 payload still decodes; a frozen fixture for the new
  *     value was added. QueryAuditRecord stays at `query-audit-v2` in this step; its move to
  *     `query-audit-v3` (an `llmFailures` list of LlmCallFailure) waits on a test change outside
  *     core.
  *   - Phase 9 repair 04, part 2 (same ruling): QueryAuditRecord moved to `query-audit-v3`. It adds
  *     `llmFailures` (after `abstentionReasons`): at most 8 LlmCallFailure entries (stage, status,
  *     and the redacted LlmFailureDetail of each provider request that got no usable response),
  *     required non-empty when `abstentionReasons` holds LLM_PROVIDER_ERROR. `query-audit-v2` is
  *     retired (never committed). The dynamodb-query-audit-v1 item layout is unchanged: its
  *     `auditSchemaVersion` attribute now carries `query-audit-v3`, and a query-audit-v2 item is
  *     rejected.
  *   - Phase 9 repair 05 (human ruling 2026-11-21, truncation evidence): LlmSpendLedgerLine moved
  *     to `llm-spend-ledger-v3`. It adds `stopReason` (the provider's stop reason, a snake_case
  *     token; never on a COUNT_TOKENS or REFUSED_BY_CAP line) and `rejectionReason` (the redacted
  *     parser rejection reason, at most 300 characters, refused when key-shaped; only on a
  *     MALFORMED_OUTPUT line), both after `failure`; `llm-spend-ledger-v2` is retired.
  *     QueryAuditRecord moved to `query-audit-v4`. It adds `llmCalls` (after `llmFailures`): at
  *     most 16 LlmCallOutcome entries (stage, status, stop reason, rejection reason, same rules);
  *     `query-audit-v3` is retired. Both were introduced in this unratified, uncommitted phase, but
  *     a field was added, so each gets a new version (a field change always does). AbstentionReason
  *     gained SYNTHESIS_TRUNCATED and NO_VERIFIED_CLAIMS; AnswerResponse keeps `answer-response-v2`
  *     by the repair 04 rule (an added enum case is not a field change, the version is unratified,
  *     and every existing v2 payload still decodes); a frozen fixture per new value was added. The
  *     dynamodb-query-audit-v1 item layout is unchanged: its `auditSchemaVersion` attribute now
  *     carries `query-audit-v4`, and a query-audit-v3 item is rejected.
  *   - Phase 10 step 1 (REST API contracts, package `scholarchain.core.api`): new records at v1,
  *     none with provenance except EvidenceView (which shows a query-evidence-v1 item and its
  *     provenance): QueryRequest (`query-request-v1`, the `POST /v1/query` body; distinct from the
  *     Phase 9 question-file format `query-requests-v1`), QueryAccepted (`query-accepted-v1`),
  *     QueryAnswer (`query-answer-v1`), JobRecord (`job-record-v1`), JobMessage (`job-message-v1`,
  *     the job queue message), EvidenceView (`evidence-view-v1`), EvidenceList
  *     (`evidence-list-v1`), ExplainView (`explain-view-v1`), GraphNodeView (`graph-node-view-v1`),
  *     NeighborsPage (`neighbors-page-v1`), ApiError (`api-error-v1`), and IdempotencyRecord
  *     (`idempotency-record-v1`). No existing wire format changed.
  *   - Phase 10 Session B repair 02 (human ruling R1, trace IDs reach the audit): new version
  *     `query-audit-v5` (QueryAuditTraced) = query-audit-v4 plus a required, non-null `traceId`
  *     (the request's trace ID). The ruling requires backward compatibility for existing audit
  *     records, so query-audit-v4 is NOT retired: it stays the version of an audit without a trace
  *     ID (Phase 9 CLI and batch runs), its wire form is unchanged (no `traceId` key), and every
  *     existing v4 record still decodes. The record's version follows from whether it has a trace
  *     ID (`QueryAuditRecord.schemaVersionFor`); both versions are accepted on read
  *     ([[supported]]). The dynamodb-query-audit-v1 item layout is unchanged: its
  *     `auditSchemaVersion` attribute carries either version. ExplainView moved to
  *     `explain-view-v2`: it adds `traceId` (the audit's, null when the audit has none);
  *     `explain-view-v1` is retired (introduced in this unratified, uncommitted phase, but a field
  *     was added, so it gets a new version). ApiError keeps `api-error-v1`: ruling R2 makes the 409
  *     codes IDEMPOTENCY_IN_PROGRESS and JOB_NOT_FINISHED non-retryable, which changes the value
  *     their `retryable` field must have, not a field or an enum case, and api-error-v1 is
  *     unratified; its frozen fixture is unchanged.
  *   - Phase 14 retrieval repair (work order step 3 item 2: a stage failure gets its own typed
  *     reason, retryable where appropriate): AbstentionReason gained RETRIEVAL_STAGE_FAILED (not
  *     retryable) and RETRIEVAL_STAGE_UNAVAILABLE (retryable: timeout, throttling, unavailable).
  *     AnswerResponse keeps `answer-response-v2`: an added enum case is not a field change, every
  *     existing v2 payload (each frozen fixture) still decodes to the same value, and the writers
  *     and readers of answers ship in one build. Unlike the repair 04 and repair 05 additions,
  *     answer-response-v2 is already committed, so this keep is a domain-engineer decision that the
  *     phase gate must ratify; a bump to `answer-response-v3` would also move every record that
  *     embeds an answer. A frozen fixture per new value was added. QueryAuditRecord keeps
  *     `query-audit-v4` and `query-audit-v5`: reasons are stored by name, both new reasons are
  *     post-planning reasons (not in PlanningAbstentionReasons, so an unplanned audit refuses
  *     them), and every existing audit still decodes.
  *
  * Old-version policy: reject, never migrate. Decoding a payload whose `schemaVersion` is not the
  * current version fails with `UnsupportedSchemaVersion` before the record is read. Every v1 data
  * record must be regenerated by rerunning its pipeline, which also yields the full source list
  * that a v1 payload cannot supply. One ratified exception (repair 02 ruling R1): the query audit
  * has two current versions, query-audit-v4 (untraced) and query-audit-v5 (traced); neither is a
  * migration of the other, and both are read and written.
  */
object SchemaVersions:
  val Work = "work-v2"
  val CanonicalResearcher = "canonical-researcher-v3"
  val Authorship = "authorship-v2"
  val PublicationTeam = "publication-team-v2"
  val CoauthorPairCandidate = "coauthor-pair-candidate-v2"
  val CoauthorEdge = "coauthor-edge-v3"
  val ResearcherMetrics = "researcher-metrics-v3"
  val Venue = "venue-v2"
  val Institution = "institution-v2"
  val Topic = "topic-v2"
  val MatchCandidate = "match-candidate-v4"
  val MatchDecision = "match-decision-v4"
  val GraphNode = "graph-node-v2"
  val GraphEdge = "graph-edge-v2"
  val EvidenceItem = "evidence-v2"
  val EvidenceBundle = "evidence-bundle-v2"
  val QueryPlan = "query-plan-v3"
  val AnswerClaim = "answer-claim-v2"
  val AnswerResponse = "answer-response-v2"
  val RunManifest = "run-manifest-v1"
  val AuthorPaper = "author-paper-v1"
  val MentionTeam = "mention-team-v1"
  val MentionPairCandidate = "mention-pair-candidate-v1"
  val SourceAuthorProfile = "source-author-profile-v1"
  val WorkText = "work-text-v1"
  val Reject = "reject-v1"

  // Phase 6 graph contracts.
  val MentionResolution = "mention-resolution-v1"
  val CoauthorEdgeSupport = "coauthor-edge-support-v1"
  val ComponentSummary = "component-summary-v1"
  val Community = "community-v1"
  val CommunityLink = "community-link-v1"
  val PathEvidence = "path-evidence-v1"
  val DistanceEstimate = "distance-estimate-v1"
  val TemporalTrend = "temporal-trend-v1"
  val ResearcherTemporalDelta = "researcher-temporal-delta-v1"
  val ResearcherFact = "researcher-fact-v1"
  val CommunityFact = "community-fact-v1"
  val PathFact = "path-fact-v1"
  val WorkFact = "work-fact-v1"
  val GraphRunManifest = "graph-run-manifest-v1"
  val LoadManifest = "load-manifest-v1"

  // Phase 7 storage contracts.
  val LoadFilesManifest = "load-files-manifest-v1"

  // Phase 8 semantic-context and embedding contracts.
  val FactFile = "fact-file-v1"
  val FactFilesManifest = "fact-files-manifest-v1"
  val SemanticDocument = "semantic-document-v1"
  val EmbeddingRunManifest = "embedding-run-manifest-v1"
  val SpendLedger = "spend-ledger-v1"

  /** The Phase 8 record versions, in declaration order. */
  val semantic: Vector[String] =
    Vector(FactFile, FactFilesManifest, SemanticDocument, EmbeddingRunManifest, SpendLedger)

  // Phase 9 runtime contracts (new record types; QueryPlan, AnswerClaim, and AnswerResponse moved
  // to v2 above).
  val ResolutionResult = "resolution-result-v1"
  val QueryEvidence = "query-evidence-v1"
  val QueryEvidenceBundle = "query-evidence-bundle-v1"
  val AnswerDraft = "answer-draft-v1"

  /** The query audit without a trace ID (see the repair 02 entry above). */
  val QueryAudit = "query-audit-v4"
  val LlmSpendLedger = "llm-spend-ledger-v3"
  val VectorSubset = "vector-subset-v1"

  /** The query audit with a trace ID (Phase 10 Session B repair 02, ruling R1). */
  val QueryAuditTraced = "query-audit-v5"

  /** The new Phase 9 record versions, in declaration order, then the traced audit version. */
  val runtime: Vector[String] = Vector(
    ResolutionResult,
    QueryEvidence,
    QueryEvidenceBundle,
    AnswerDraft,
    QueryAudit,
    LlmSpendLedger,
    VectorSubset,
    QueryAuditTraced
  )

  // Phase 10 REST API contracts.
  val QueryRequest = "query-request-v1"
  val QueryAccepted = "query-accepted-v1"
  val QueryAnswer = "query-answer-v1"
  val JobRecord = "job-record-v1"
  val JobMessage = "job-message-v1"
  val EvidenceView = "evidence-view-v1"
  val EvidenceList = "evidence-list-v1"
  val ExplainView = "explain-view-v2"
  val GraphNodeView = "graph-node-view-v1"
  val NeighborsPage = "neighbors-page-v1"
  val ApiError = "api-error-v1"
  val IdempotencyRecord = "idempotency-record-v1"

  /** The Phase 10 API record versions, in declaration order. */
  val api: Vector[String] = Vector(
    QueryRequest,
    QueryAccepted,
    QueryAnswer,
    JobRecord,
    JobMessage,
    EvidenceView,
    EvidenceList,
    ExplainView,
    GraphNodeView,
    NeighborsPage,
    ApiError,
    IdempotencyRecord
  )

  /** The Phase 6 graph record versions, in declaration order. */
  val graph: Vector[String] = Vector(
    MentionResolution,
    CoauthorEdgeSupport,
    ComponentSummary,
    Community,
    CommunityLink,
    PathEvidence,
    DistanceEstimate,
    TemporalTrend,
    ResearcherTemporalDelta,
    ResearcherFact,
    CommunityFact,
    PathFact,
    WorkFact,
    GraphRunManifest,
    LoadManifest
  )

  val all: Vector[String] = Vector(
    Work,
    CanonicalResearcher,
    Authorship,
    PublicationTeam,
    CoauthorPairCandidate,
    CoauthorEdge,
    ResearcherMetrics,
    Venue,
    Institution,
    Topic,
    MatchCandidate,
    MatchDecision,
    GraphNode,
    GraphEdge,
    EvidenceItem,
    EvidenceBundle,
    QueryPlan,
    AnswerClaim,
    AnswerResponse,
    RunManifest,
    AuthorPaper,
    MentionTeam,
    MentionPairCandidate,
    SourceAuthorProfile,
    WorkText,
    Reject
  ) ++ graph ++ (LoadFilesManifest +: semantic) ++ runtime ++ api

  /** Retired versions, by record type's current version. Payloads with these versions are rejected
    * (see the old-version policy above); the list exists so tests can prove it. Records that are
    * still at v1 have no retired versions and no entry.
    */
  val retired: Map[String, Set[String]] =
    Vector(
      Work,
      Authorship,
      PublicationTeam,
      CoauthorPairCandidate,
      Venue,
      Institution,
      Topic,
      GraphNode,
      GraphEdge,
      EvidenceItem,
      EvidenceBundle
    ).map(v => v -> Set(v.stripSuffix("-v2") + "-v1")).toMap +
      (CanonicalResearcher -> Set("canonical-researcher-v1", "canonical-researcher-v2")) +
      (CoauthorEdge -> Set("coauthor-edge-v1", "coauthor-edge-v2")) +
      (ResearcherMetrics -> Set("researcher-metrics-v1", "researcher-metrics-v2")) +
      (MatchCandidate -> Set("match-candidate-v1", "match-candidate-v2", "match-candidate-v3")) +
      (MatchDecision -> Set("match-decision-v1", "match-decision-v2", "match-decision-v3")) +
      (QueryPlan -> Set("query-plan-v1", "query-plan-v2")) +
      (AnswerClaim -> Set("answer-claim-v1")) +
      (AnswerResponse -> Set("answer-response-v1")) +
      (QueryAudit -> Set("query-audit-v1", "query-audit-v2", "query-audit-v3")) +
      (LlmSpendLedger -> Set("llm-spend-ledger-v1", "llm-spend-ledger-v2")) +
      (ExplainView -> Set("explain-view-v1"))

  /** Versions accepted when reading a record whose current version is `current`. Every record type
    * accepts only its current version, except the query audit, which accepts both of its current
    * versions, query-audit-v4 and query-audit-v5 (repair 02 ruling R1).
    */
  def supported(current: String): Set[String] =
    if current == QueryAudit || current == QueryAuditTraced then Set(QueryAudit, QueryAuditTraced)
    else Set(current)
