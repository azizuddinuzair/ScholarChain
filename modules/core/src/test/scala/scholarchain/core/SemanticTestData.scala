package scholarchain.core

import scholarchain.core.TestData.*
import scholarchain.core.config.{EmbeddingDtype, EmbeddingProvider}
import scholarchain.core.embedding.*
import scholarchain.core.model.*
import scholarchain.core.semantic.*
import scholarchain.core.storage.VectorDocumentType
import scholarchain.core.wire.SchemaVersions

/** Valid Phase 8 sample records (fact-file-v1, fact-files-manifest-v1, semantic-document-v1,
  * embedding-run-manifest-v1, spend-ledger-v1). Values marked GOLDEN come from the independent
  * Python generator: `python3 -I modules/core/src/test/resources/golden/ids.py`.
  */
object SemanticTestData:
  val Hex: String = GraphRunIdValue.stripPrefix("sc:run:")
  val AllYears = "all-years"
  val TemplateVersion = "semantic-templates-v1"
  val ModelVersion = "voyage-4/1024/float"

  // GOLDEN: EmbeddingRunId.of(GraphRunIdValue, ParquetSha, TemplateVersion, ModelVersion)
  val EmbeddingRunIdValue =
    "sc:run:1a1e1dd7276a49b3384c3f8f574d4036e3cd10937cc7abb8c38812731c235d59"
  val SemanticText: String =
    "Researcher profile: Josiah Carberry (ORCID 0000-0002-1825-0097), 2021-2025. " +
      "2 publications, 2 distinct coauthors. Identity not fully resolved: this name may cover " +
      "more than one person."
  // GOLDEN
  val SemanticTextHash = "sha256:07c8b78463bc64029068e6fb658a0bc83df2159f3aaee33a3c820f8a0384e2c9"
  // GOLDEN: VectorKey.of("researcher-profile", R1, WindowId, ModelVersion, SemanticTextHash)
  val SemanticVectorKey =
    "sc:vector:48ffd2e7d2ac579e02bac717f8779445af562ae8f05350096520a19018edc6c8"

  def rowProv(key: String): Provenance = graphProv(SchemaVersions.FactFile, key)

  val researcherRow: ResearcherFactRow = ResearcherFactRow(
    SchemaVersions.FactFile,
    VectorDocumentType.RESEARCHER_PROFILE,
    R1,
    WindowId,
    researcherFact,
    ResearcherIdentityFacts(MergeStatus.MERGED, MatchOutcome.UNRESOLVED, 2, 0.99),
    rowProv(R1)
  )

  val communityRow: CommunityFactRow = CommunityFactRow(
    SchemaVersions.FactFile,
    VectorDocumentType.COLLABORATION_COMMUNITY,
    CommunityIdValue,
    WindowId,
    communityFact,
    Vector(VenueName("dblp-venue:conf/example", "Example Conference")),
    rowProv(CommunityIdValue)
  )

  val workRow: WorkFactRow = WorkFactRow(
    SchemaVersions.FactFile,
    VectorDocumentType.PAPER_ABSTRACT,
    WorkDoi,
    WindowId,
    workFact,
    Vector(
      AuthorName(R1, "Josiah Carberry"),
      AuthorName(R2, "Example Author One"),
      AuthorName(R3, "Example Author Two")
    ),
    3,
    Some("Example Conference"),
    rowProv(WorkDoi)
  )

  val pathRow: PathFactRow = PathFactRow(
    SchemaVersions.FactFile,
    VectorDocumentType.COLLABORATION_PATH,
    PathEvidenceIdValue,
    WindowId,
    pathFact,
    pathEvidence.hops,
    rowProv(PathEvidenceIdValue)
  )

  /** The sample institution as the graph run restamps it (graph run ID, graph policy). */
  val graphInstitution: Institution =
    institution.copy(provenance = graphProv(SchemaVersions.Institution, "example-institution"))

  val graphTopic: Topic = topic.copy(provenance = graphProv(SchemaVersions.Topic, "T10001"))

  val institutionRow: TopicInstitutionFactRow = TopicInstitutionFactRow(
    SchemaVersions.FactFile,
    VectorDocumentType.TOPIC_INSTITUTION_SUMMARY,
    "ror:example-institution",
    AllYears,
    SummarySubject.INSTITUTION,
    Some(graphInstitution),
    None,
    rowProv("example-institution")
  )

  val topicRow: TopicInstitutionFactRow = TopicInstitutionFactRow(
    SchemaVersions.FactFile,
    VectorDocumentType.TOPIC_INSTITUTION_SUMMARY,
    "openalex:T10001",
    AllYears,
    SummarySubject.TOPIC,
    None,
    Some(graphTopic),
    rowProv("T10001")
  )

  private def table(name: String, path: String, version: String, rows: Long): FactSourceTable =
    FactSourceTable(
      name,
      s"run=$Hex/$path",
      version,
      rows,
      Vector(LoadFile(s"run=$Hex/$path/part-00000.parquet", ParquetSha, 4096))
    )

  val factFilesManifest: FactFilesManifest = FactFilesManifest(
    SchemaVersions.FactFilesManifest,
    GraphRunIdValue,
    AllYears,
    Vector(
      (VectorDocumentType.RESEARCHER_PROFILE, 1L, 2048L),
      (VectorDocumentType.COLLABORATION_COMMUNITY, 1L, 1024L),
      (VectorDocumentType.PAPER_ABSTRACT, 1L, 1536L),
      (VectorDocumentType.COLLABORATION_PATH, 1L, 900L),
      (VectorDocumentType.TOPIC_INSTITUTION_SUMMARY, 2L, 700L)
    ).map((t, rows, bytes) =>
      FactFileEntry(FactFilesLayout.filePath(GraphRunIdValue, t), t, rows, bytes, ParquetSha)
    ),
    Vector(
      table("researcher-fact", "semantic-summaries/type=researcher-fact", "researcher-fact-v1", 4),
      table("researcher", "nodes/type=researcher", "canonical-researcher-v3", 3),
      table("community-fact", "semantic-summaries/type=community-fact", "community-fact-v1", 2),
      table("venue", "nodes/type=venue", "venue-v2", 1),
      table("work-fact", "semantic-summaries/type=work-fact", "work-fact-v1", 2),
      table("path-fact", "semantic-summaries/type=path-fact", "path-fact-v1", 1),
      table("path-evidence", "path-evidence", "path-evidence-v1", 1),
      table("institution", "nodes/type=institution", "institution-v2", 1),
      table("topic", "nodes/type=topic", "topic-v2", 1)
    ),
    FactFileContract.RequiredFieldSources
  )

  val semanticProv: Provenance = Provenance(
    Vector(SourceRef(SourceType.DBLP, R1, Snapshot)),
    GraphRunIdValue,
    Some(GraphPolicy),
    Some(ModelVersion),
    Some(TemplateVersion),
    SchemaVersions.SemanticDocument
  )

  val semanticDocument: SemanticDocument = SemanticDocument(
    SchemaVersions.SemanticDocument,
    "researcher-profile-v1",
    VectorDocumentType.RESEARCHER_PROFILE,
    R1,
    WindowId,
    SourceType.DBLP,
    Vector(R1),
    TemplateVersion,
    SemanticText,
    SemanticTextHash,
    GraphRunIdValue,
    ModelVersion,
    SemanticVectorKey,
    semanticProv
  )

  val embeddingRunManifest: EmbeddingRunManifest = EmbeddingRunManifest(
    SchemaVersions.EmbeddingRunManifest,
    EmbeddingRunIdValue,
    GraphRunIdValue,
    ParquetSha,
    TemplateVersion,
    EmbeddingProvider.VOYAGE,
    "voyage-4",
    1024,
    EmbeddingDtype.FLOAT,
    ModelVersion,
    Vector(
      IndexInputCount("researcher-profile-v1", VectorDocumentType.RESEARCHER_PROFILE, 3, 1, 2, 0)
    ),
    requests = 3,
    totalTokens = 120,
    retries = 1,
    failures = 1,
    tokenCap = 150000000L,
    freeAllowanceTokens = 200000000L,
    pricePerMillionTokensUsd = 0.06,
    estimatedTokens = 150,
    estimatedDollars = 0.0,
    actualDollars = 0.0,
    startedAt = "2026-11-18T10:00:00Z",
    endedAt = "2026-11-18T10:05:00Z",
    status = EmbeddingRunStatus.COMPLETED,
    outputRoots = EmbeddingOutputRoots(
      s"target/embeddings/run=$Hex/objects",
      s"target/embeddings/run=$Hex/vectors",
      s"target/embeddings/run=$Hex/spend-ledger.jsonl"
    )
  )

  /** A transient failure, its successful retry, and one query request. */
  val ledger: Vector[SpendLedgerLine] = Vector(
    SpendLedgerLine(
      SchemaVersions.SpendLedger,
      EmbeddingRunIdValue,
      1,
      "2026-11-18T10:01:00Z",
      EmbeddingInputType.DOCUMENT,
      Some("researcher-profile-v1"),
      2,
      1,
      EmbeddingRequestOutcome.TRANSIENT_FAILURE,
      0,
      0,
      0.0
    ),
    SpendLedgerLine(
      SchemaVersions.SpendLedger,
      EmbeddingRunIdValue,
      2,
      "2026-11-18T10:02:00Z",
      EmbeddingInputType.DOCUMENT,
      Some("researcher-profile-v1"),
      2,
      2,
      EmbeddingRequestOutcome.SUCCEEDED,
      80,
      80,
      0.0
    ),
    SpendLedgerLine(
      SchemaVersions.SpendLedger,
      EmbeddingRunIdValue,
      3,
      "2026-11-18T10:03:00Z",
      EmbeddingInputType.QUERY,
      None,
      1,
      1,
      EmbeddingRequestOutcome.SUCCEEDED,
      40,
      120,
      0.0
    )
  )
