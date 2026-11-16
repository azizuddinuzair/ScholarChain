package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.SchemaVersions

/** Valid sample records. Identifiers are synthetic: DOI prefix 10.5555 (a test prefix), the DBLP
  * key `conf/example/...`, and ORCID iD 0000-0002-1825-0097 (ORCID's documented fictitious test
  * record). Hash values marked GOLDEN were computed by an independent Python implementation of the
  * documented formulas, not by the code under test: `python3 -I
  * modules/core/src/test/resources/golden/ids.py` (run from the repository root) prints them.
  */
object TestData:
  val Snapshot = "2026-11-01"
  val DblpKey = "conf/example/Example2023"
  val WorkDoi = "doi:10.5555/scholarchain.test.0001"
  val WorkDblp2024 = "dblp:conf/example/Example2024"
  val R1 = "orcid:0000-0002-1825-0097"
  // GOLDEN: ResearcherId.scholarChainIdentity("sc-id-v1", "dblp:homepages/example/1")
  val R2 = "sc:researcher:sc-id-v1:9435783c9590f2849354057bd528ab44f282ee787f2450c0fbf12b9866862ffb"
  val Window = TimeWindow(2021, 2025)
  val GraphPolicy = "graph-v1"

  // GOLDEN
  val ConfigHash = "sha256:bb89a169c32b72a61a9202b2791579d2f02d47c58de6a87a47e626134b69fbe5"
  val RunIdValue = "sc:run:bf9cd6761c921a331f355f02b02fd166fcafbebd6b3421cb3961c845bc8f1d9f"
  val Mention0 = "sc:mention:54bb0543c80a83b39a76721b9e996db7ef67d7a8e2a60f6a128681709f323369"
  val Mention1 = "sc:mention:e64425a7a3a2044176c55d5bec641d37454d6e2afefa4e396a54213aafb769df"
  val Mention2 = "sc:mention:8c9fd1cffa00aa2502ab0a31fe898e3021c5dc6445b0daa8a3e1237a7161a10f"
  val EdgeId =
    "sc:coauthor-edge:c82a4a25d2f937dbee6abdf6ce4661d260dc997ee3e910e41351d23775fe50b4"
  val ExcerptText = "Example excerpt for contract tests."
  val ExcerptHash = "sha256:8c5535f1acae030e7c328e9edca5b9e60f8e19ec29f2e93d61d23c2bb223a627"
  val ChunkIdValue = "sc:chunk:8c036c7f4b682cd06f3ef50896dd7ea8d5f27c89020d6a150144c6cc8b514c95"
  val ChunkIdNoOrdinal =
    "sc:chunk:a633da70088ed622d4a6368a6ff89377ca025924199164a917c412f283d4afc3"
  val EvidenceIdValue =
    "sc:evidence:a5a8613d48e901bde2dc09db662519b15b3f532469c6cbe580ebd99c3dd7cc1b"
  val GraphEdgeIdValue =
    "sc:graph-edge:f8b16c9d4d0d579812d8d6b2acf0d9db234079cbcff4fc6e1acd5a752a64c13c"
  val EvidenceBundleIdValue =
    "sc:evidence-bundle:b19a596840d53671d6333e4d3fe52de4432abd81d69c9e3df43cea36d5fe7701"
  val RunIdAttempt2 = "sc:run:371dfe967e3e1bf3513c258c368e9401edcc20a36a27907af226b49ac01c70bf"

  val OrcidSnapshot = "2026-10-13"

  def prov(
      schemaVersion: String,
      policyVersion: Option[String] = None,
      sourceRecordId: String = DblpKey
  ): Provenance =
    Provenance(
      Vector(SourceRef(SourceType.DBLP, sourceRecordId, Snapshot)),
      RunIdValue,
      policyVersion,
      None,
      None,
      schemaVersion
    )

  val runInputs: RunInputs = RunInputs(
    SchemaVersions.RunManifest,
    "hadoop-ingest-dblp",
    "4812d682ff6843cd813cc9983bf114b5460f31a3",
    ConfigHash,
    Map("dblp" -> Snapshot),
    Map("er" -> "er-v1"),
    Map("sample" -> "true")
  )

  val runManifest: RunManifest = RunManifest(
    SchemaVersions.RunManifest,
    RunIdValue,
    "hadoop-ingest-dblp",
    "4812d682ff6843cd813cc9983bf114b5460f31a3",
    ConfigHash,
    Map("dblp" -> Snapshot),
    Map("er" -> "er-v1"),
    Map("sample" -> "true"),
    1
  )

  val work: WorkRecord = WorkRecord(
    SchemaVersions.Work,
    WorkDoi,
    SourceType.DBLP,
    DblpKey,
    "An Example Work for Contract Tests",
    "an example work for contract tests",
    Some(2023),
    Some("dblp-venue:conf/example"),
    Some("10.5555/scholarchain.test.0001"),
    None,
    Some("inproceedings"),
    Vector(
      AuthorMention(
        Mention0,
        0,
        "Josiah Carberry",
        "josiah carberry",
        Some("0000-0002-1825-0097"),
        None,
        None
      ),
      AuthorMention(
        Mention1,
        1,
        "Example Author One",
        "example author one",
        None,
        Some("homepages/example/1"),
        None
      ),
      AuthorMention(Mention2, 2, "Example Author Two", "example author two", None, None, None)
    ),
    Vector.empty,
    None,
    prov(SchemaVersions.Work)
  )

  val canonicalResearcher: CanonicalResearcher = CanonicalResearcher(
    SchemaVersions.CanonicalResearcher,
    R1,
    "Josiah Carberry",
    Some("0000-0002-1825-0097"),
    None,
    None,
    Vector(Mention0),
    Vector("ror:example-institution"),
    0.99,
    MatchOutcome.ACCEPTED,
    // Merged from a DBLP person record and an ORCID record: provenance lists both sources.
    Provenance(
      Vector(
        SourceRef(SourceType.DBLP, "homepages/example/carberry", Snapshot),
        SourceRef(SourceType.ORCID, "0000-0002-1825-0097", OrcidSnapshot)
      ),
      RunIdValue,
      Some("er-v1"),
      None,
      None,
      SchemaVersions.CanonicalResearcher
    )
  )

  val authorship: AuthorshipRecord = AuthorshipRecord(
    SchemaVersions.Authorship,
    WorkDoi,
    Mention0,
    R1,
    0,
    0.99,
    MatchOutcome.ACCEPTED,
    prov(SchemaVersions.Authorship, Some("er-v1"))
  )

  val publicationTeam: PublicationTeam = PublicationTeam(
    SchemaVersions.PublicationTeam,
    WorkDoi,
    Some(2023),
    3,
    Vector(R1, R2),
    prov(SchemaVersions.PublicationTeam, Some("er-v1"))
  )

  val pairCandidate: CoauthorPairCandidate = CoauthorPairCandidate(
    SchemaVersions.CoauthorPairCandidate,
    R1,
    R2,
    WorkDoi,
    Some(2023),
    3,
    prov(SchemaVersions.CoauthorPairCandidate, Some(GraphPolicy))
  )

  val coauthorEdge: CoauthorEdge = CoauthorEdge(
    SchemaVersions.CoauthorEdge,
    EdgeId,
    R1,
    R2,
    Window,
    2,
    2023,
    2024,
    Vector(WorkDoi, WorkDblp2024),
    prov(SchemaVersions.CoauthorEdge, Some(GraphPolicy), EdgeId)
  )

  val metrics: ResearcherMetrics = ResearcherMetrics(
    SchemaVersions.ResearcherMetrics,
    R1,
    Window,
    publicationCount = 2,
    distinctCoauthorCount = 2,
    totalCoauthorOccurrences = 4,
    averageCoauthorsPerPaper = 2.0,
    maximumCoauthorsOnOnePaper = 2,
    maximumTeamWorkIds = Vector(WorkDoi),
    weightedDegree = 3,
    componentId = "cc-1",
    componentSize = 3,
    communityId = Some("community-17"),
    approximateBetweenness = Some(0.5),
    crossCommunityDegree = Some(1),
    participationCoefficient = Some(0.5),
    coreness = Some(2),
    provenance = prov(SchemaVersions.ResearcherMetrics, Some(GraphPolicy), R1)
  )

  val venue: Venue = Venue(
    SchemaVersions.Venue,
    "dblp-venue:conf/example",
    "Example Conference",
    "example conference",
    Some("conference"),
    Vector.empty,
    prov(SchemaVersions.Venue, sourceRecordId = "conf/example")
  )

  val institution: Institution = Institution(
    SchemaVersions.Institution,
    "ror:example-institution",
    "Example Institution",
    Some("example-institution"),
    Some("US"),
    prov(SchemaVersions.Institution, sourceRecordId = "example-institution")
  )

  val topic: Topic = Topic(
    SchemaVersions.Topic,
    "openalex:T10001",
    "Distributed Systems",
    None,
    prov(SchemaVersions.Topic, sourceRecordId = "T10001")
  )

  val matchCandidate: MatchCandidate = MatchCandidate(
    SchemaVersions.MatchCandidate,
    MatchEntityKind.RESEARCHER,
    MatchRefKind.MENTION,
    Mention0,
    MatchRefKind.RESEARCHER,
    R1,
    "carberry|j",
    "mf-v2",
    Map("nameSimilarity" -> 0.97),
    Some(0.8),
    prov(SchemaVersions.MatchCandidate, Some("er-v1"))
  )

  // ---- Phase 4 step 3d: mention-level contracts ----------------------------------------------

  val DblpKey2024 = "conf/example/Example2024"
  val OrcidId = "0000-0002-1825-0097"
  val OpenAlexAuthor = "A5023888391"
  val OpenAlexWorkRecord = "W1000001"
  val AbstractText = "An example abstract for contract tests."
  val RejectRaw = "<inproceedings key=\"conf/example/Broken2023\"><author>Example</author>"

  // GOLDEN
  val Mention2024_0 =
    "sc:mention:eee0406c9325d194e7934a334a3e07734295696760acf0f4257cad350cb8ee03"
  val ProfileOrcid =
    "sc:source-author-profile:ab13e1eaffee72c5bc2b882f49d44d5ad7a6b90365d268ff3248cd2a22311ed0"
  val ProfileOpenAlex =
    "sc:source-author-profile:9ce796048b122bc273ddf18794f4efa5c9f35426feeafadd197eee588644796f"
  val AbstractHash = "sha256:508c700417b777de18134f3054c2d3dff818067bc06323a2679e29fe9a78bda0"
  val WorkTextIdValue =
    "sc:work-text:a4cf3fe43eb7f2b20fef0bd33f70c13c02ca7a9974a52048ea2e7eb82ef98ac6"
  val RejectRawHash = "sha256:29e5692ac039763f4f13ec95f4a4bfca394a366719271cc529f8c8aa37f1a166"

  /** J06 sample: a mention-to-mention candidate across two works, in canonical order. */
  val mentionMatchCandidate: MatchCandidate = MatchCandidate(
    SchemaVersions.MatchCandidate,
    MatchEntityKind.RESEARCHER,
    MatchRefKind.MENTION,
    Mention0,
    MatchRefKind.MENTION,
    Mention2024_0,
    "RN|carberry|j",
    "mf-v2",
    Map("nameSimilarity" -> 0.97),
    Some(0.8),
    prov(SchemaVersions.MatchCandidate, Some("er-v1"))
  )

  /** A candidate whose primary feature could not be computed: no score, distinct from 0.0. */
  val unscoredMatchCandidate: MatchCandidate = mentionMatchCandidate.copy(
    features = Map("orcidEqual" -> 0.0),
    score = None
  )

  /** A mention-to-source-author-profile candidate (J04 style). */
  val profileMatchCandidate: MatchCandidate = mentionMatchCandidate.copy(
    targetKind = MatchRefKind.SOURCE_AUTHOR_PROFILE,
    targetId = ProfileOrcid,
    blockingKey = "RO|0000-0002-1825-0097"
  )

  val authorPaper: AuthorPaperRecord = AuthorPaperRecord(
    SchemaVersions.AuthorPaper,
    Mention1,
    WorkDoi,
    1,
    "Example Author One",
    "example author one",
    Some(2023),
    3,
    None,
    Some("homepages/example/1"),
    None,
    prov(SchemaVersions.AuthorPaper)
  )

  val mentionTeam: MentionTeam = MentionTeam(
    SchemaVersions.MentionTeam,
    WorkDoi,
    Some(2023),
    Vector(Mention0, Mention1, Mention2),
    3,
    prov(SchemaVersions.MentionTeam)
  )

  /** Mention2 < Mention1 lexicographically, so positionA (2) is larger than positionB (1). */
  val mentionPair: MentionPairCandidate = MentionPairCandidate(
    SchemaVersions.MentionPairCandidate,
    WorkDoi,
    Some(2023),
    3,
    Mention2,
    2,
    Mention1,
    1,
    prov(SchemaVersions.MentionPairCandidate)
  )

  val orcidProfile: SourceAuthorProfile = SourceAuthorProfile(
    SchemaVersions.SourceAuthorProfile,
    ProfileOrcid,
    SourceType.ORCID,
    OrcidId,
    Some("Josiah Carberry"),
    Some("Josiah"),
    Some("Carberry"),
    Vector("J. S. Carberry"),
    Some(OrcidId),
    None,
    Vector(
      ProfileAffiliation(
        AffiliationKind.EMPLOYMENT,
        "Example Institution",
        Some("ror:example-institution"),
        Some("Department of Example Studies"),
        Some("Professor"),
        Some(2015),
        None
      ),
      ProfileAffiliation(
        AffiliationKind.EDUCATION,
        "Example University",
        None,
        None,
        Some("PhD"),
        Some(2008),
        Some(2013)
      )
    ),
    Vector(ExternalId("Scopus Author ID", "0000000001")),
    Provenance(
      Vector(SourceRef(SourceType.ORCID, OrcidId, OrcidSnapshot)),
      RunIdValue,
      None,
      None,
      None,
      SchemaVersions.SourceAuthorProfile
    )
  )

  val openAlexProfile: SourceAuthorProfile = SourceAuthorProfile(
    SchemaVersions.SourceAuthorProfile,
    ProfileOpenAlex,
    SourceType.OPENALEX,
    OpenAlexAuthor,
    Some("Josiah Carberry"),
    None,
    None,
    Vector.empty,
    Some(OrcidId),
    Some(OpenAlexAuthor),
    Vector(
      ProfileAffiliation(
        AffiliationKind.UNSPECIFIED,
        "Example Institution",
        Some("ror:example-institution"),
        None,
        None,
        None,
        None
      )
    ),
    Vector.empty,
    Provenance(
      Vector(SourceRef(SourceType.OPENALEX, OpenAlexAuthor, Snapshot)),
      RunIdValue,
      None,
      None,
      None,
      SchemaVersions.SourceAuthorProfile
    )
  )

  val workText: WorkText = WorkText(
    SchemaVersions.WorkText,
    WorkTextIdValue,
    WorkDoi,
    WorkTextType.ABSTRACT,
    AbstractText,
    AbstractHash,
    SourceType.OPENALEX,
    OpenAlexWorkRecord,
    false,
    "synthetic contract-test value; no reuse decision recorded",
    Provenance(
      Vector(SourceRef(SourceType.OPENALEX, OpenAlexWorkRecord, Snapshot)),
      RunIdValue,
      None,
      None,
      None,
      SchemaVersions.WorkText
    )
  )

  val reject: RejectRecord = RejectRecord(
    SchemaVersions.Reject,
    "J01-dblp-works",
    SourceType.DBLP,
    Some("conf/example/Broken2023"),
    Some("dblp-sample.xml"),
    Some(1048576L),
    RejectReason.MISSING_REQUIRED_FIELD,
    "title is missing",
    Some(RejectRaw.take(48)),
    Some(RejectRawHash),
    RunIdValue,
    Snapshot
  )

  val matchDecision: MatchDecision = MatchDecision(
    SchemaVersions.MatchDecision,
    MatchEntityKind.RESEARCHER,
    MatchRefKind.MENTION,
    Mention0,
    MatchRefKind.RESEARCHER,
    R1,
    "mf-v2",
    Map("orcidExact" -> 1.0, "nameSimilarity" -> 0.97),
    Vector("ORCID_EXACT"),
    MatchPath.EXACT_ID,
    MatchOutcome.ACCEPTED,
    0.99,
    Vector("ORCID_MATCH"),
    "2026-11-12T18:00:00Z",
    prov(SchemaVersions.MatchDecision, Some("er-v1"))
  )

  /** A researcher decision between two mentions (J06 style), in canonical order, decided by an LLM
    * adjudication response: provenance names the model and prompt versions.
    */
  val mentionMatchDecision: MatchDecision = MatchDecision(
    SchemaVersions.MatchDecision,
    MatchEntityKind.RESEARCHER,
    MatchRefKind.MENTION,
    Mention0,
    MatchRefKind.MENTION,
    Mention2024_0,
    "mf-v3",
    Map("name_jaro_winkler" -> 0.97, "decision_score" -> 0.81),
    Vector.empty,
    MatchPath.LLM_ADJUDICATED,
    MatchOutcome.ACCEPTED,
    0.85,
    Vector("CONSISTENT_NAME_AND_CONTEXT"),
    "2026-11-15T12:00:00Z",
    prov(SchemaVersions.MatchDecision, Some("er-v1")).copy(
      modelVersion = Some("qwen2.5:3b@sha256-test"),
      promptVersion = Some("adjudicate-v1")
    )
  )

  val graphNode: GraphNode = GraphNode(
    SchemaVersions.GraphNode,
    R1,
    NodeType.RESEARCHER,
    Map("displayName" -> "Josiah Carberry"),
    prov(SchemaVersions.GraphNode, Some("er-v1"), R1)
  )

  val graphEdge: GraphEdge = GraphEdge(
    SchemaVersions.GraphEdge,
    GraphEdgeIdValue,
    EdgeType.COAUTHORED_WITH,
    R1,
    R2,
    Vector(WorkDoi, "dblp:conf/example/Example2023"),
    Map("jointPublicationCount" -> "2"),
    prov(SchemaVersions.GraphEdge, Some(GraphPolicy), EdgeId)
  )

  val evidenceItem: EvidenceItem = EvidenceItem(
    SchemaVersions.EvidenceItem,
    EvidenceIdValue,
    EvidenceType.TEXT_CHUNK,
    Some(WorkDoi),
    Vector(R1),
    Vector.empty,
    "https://doi.org/10.5555/scholarchain.test.0001",
    Some(ChunkIdValue),
    None,
    None,
    0.842,
    Some(ExcerptText),
    Some(ExcerptHash),
    prov(SchemaVersions.EvidenceItem)
  )

  val QueryId = "qry-test-1"

  val evidenceBundle: EvidenceBundle = EvidenceBundle(
    SchemaVersions.EvidenceBundle,
    EvidenceBundleId.of(QueryId, Vector(EvidenceIdValue)),
    QueryId,
    Vector(evidenceItem),
    prov(SchemaVersions.EvidenceBundle, Some("fusion-v1"), QueryId)
  )

  val queryPlan: QueryPlan = QueryPlan(
    SchemaVersions.QueryPlan,
    QueryId,
    Vector(QueryOperation.RANK_RESEARCHERS, QueryOperation.BRIDGE_ANALYSIS),
    Window,
    Some(CollaborationMetric.DISTINCT_COAUTHOR_COUNT),
    Vector.empty,
    Vector("distributed systems"),
    Vector.empty,
    Vector.empty,
    100,
    30,
    6,
    Some("query-planner-v1"),
    None
  )

  val answerClaim: AnswerClaim = AnswerClaim(
    SchemaVersions.AnswerClaim,
    "claim-1",
    "The researcher has 2 distinct coauthors in the 2021 to 2025 window.",
    Vector(EvidenceIdValue),
    VerificationStatus.VERIFIED,
    None
  )

  val answerResponse: AnswerResponse = AnswerResponse(
    SchemaVersions.AnswerResponse,
    QueryId,
    "Example summary.",
    Window,
    Vector(
      RankedResearcher(
        1,
        R1,
        "Josiah Carberry",
        2,
        2,
        3,
        2.0,
        2,
        Vector(WorkDoi),
        Some("cc-1"),
        Some("community-17"),
        Some(MetricValue(CollaborationMetric.APPROXIMATE_BETWEENNESS, 0.5, R1, Window)),
        Vector("claim-1")
      )
    ),
    Vector(answerClaim),
    evidenceBundle.bundleId,
    Map("synthesis" -> "answer-synthesis-v1"),
    Map("synthesis" -> "PLACEHOLDER_SYNTHESIS_MODEL_ID"),
    Map("dblp" -> Snapshot)
  )
