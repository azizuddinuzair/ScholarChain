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
  *
  * Old-version policy: reject, never migrate. Decoding a payload whose `schemaVersion` is not the
  * current version fails with `UnsupportedSchemaVersion` before the record is read. Every v1 data
  * record must be regenerated by rerunning its pipeline, which also yields the full source list
  * that a v1 payload cannot supply.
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
  val QueryPlan = "query-plan-v1"
  val AnswerClaim = "answer-claim-v1"
  val AnswerResponse = "answer-response-v1"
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
  ) ++ graph ++ (LoadFilesManifest +: semantic)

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
      (MatchDecision -> Set("match-decision-v1", "match-decision-v2", "match-decision-v3"))

  /** Versions accepted when reading a record whose current version is `current`. Every record type
    * accepts only its current version.
    */
  def supported(current: String): Set[String] = Set(current)
