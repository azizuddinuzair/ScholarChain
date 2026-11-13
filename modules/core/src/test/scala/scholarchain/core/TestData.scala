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
    Mention0,
    R1,
    "carberry|j",
    Map("nameSimilarity" -> 0.97),
    0.8,
    prov(SchemaVersions.MatchCandidate, Some("er-v1"))
  )

  val matchDecision: MatchDecision = MatchDecision(
    SchemaVersions.MatchDecision,
    MatchEntityKind.RESEARCHER,
    Mention0,
    R1,
    Map("orcidExact" -> 1.0, "nameSimilarity" -> 0.97),
    Vector("ORCID_EXACT"),
    MatchOutcome.ACCEPTED,
    0.99,
    Vector("ORCID_MATCH"),
    "2026-11-12T18:00:00Z",
    prov(SchemaVersions.MatchDecision, Some("er-v1"))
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
