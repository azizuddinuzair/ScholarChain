package scholarchain.core

import scala.io.Source

import scholarchain.core.SemanticTestData.*
import scholarchain.core.TestData.*
import scholarchain.core.config.{
  EmbeddingConfig,
  EmbeddingDtype,
  EmbeddingProvider,
  VectorIndexNames
}
import scholarchain.core.embedding.*
import scholarchain.core.ids.{EmbeddingRunId, TextHash, VectorKey}
import scholarchain.core.model.*
import scholarchain.core.semantic.*
import scholarchain.core.storage.{BucketRole, VectorDocumentType, VectorMetadataContract}
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.wire.{SchemaVersions, Wire, WireContract}

/** Phase 8 contracts: fact-file-v1, fact-files-manifest-v1, semantic-document-v1,
  * embedding-run-manifest-v1, spend-ledger-v1, the Embedder port, and the embedding run ID.
  */
class SemanticContractsSuite extends munit.FunSuite:

  private def fixture(name: String): String =
    val stream = getClass.getResourceAsStream(s"/wire/$name")
    assert(stream != null, s"missing test resource /wire/$name")
    val src = Source.fromInputStream(stream, "UTF-8")
    try src.mkString
    finally src.close()

  /** Frozen fixture: decoding gives the sample, and encoding the sample gives the fixture. */
  private def frozen[T](name: String, value: T)(using c: WireContract[T]): Unit =
    val text = fixture(name)
    assertEquals(Wire.decode[T](text), Right(value), s"decode $name")
    val encoded = Wire.encode(value).fold(es => fail(es.map(_.message).mkString("; ")), identity)
    assertEquals(ujson.read(encoded), ujson.read(text), s"encode $name")

  private def messages[T](value: T)(using c: WireContract[T]): Vector[String] =
    c.validate(value).map(_.message)

  private def rejects[T](value: T, fragment: String)(using c: WireContract[T]): Unit =
    val m = messages(value)
    assert(m.exists(_.contains(fragment)), s"expected an error containing '$fragment', got $m")

  // ---- versions --------------------------------------------------------------------------------

  test("Phase 8 schema versions are distinct v1 versions with the right provenance flag") {
    assertEquals(
      SchemaVersions.semantic,
      Vector(
        "fact-file-v1",
        "fact-files-manifest-v1",
        "semantic-document-v1",
        "embedding-run-manifest-v1",
        "spend-ledger-v1"
      )
    )
    SchemaVersions.semantic.foreach { v =>
      assert(SchemaVersions.all.contains(v), v)
      assert(!SchemaVersions.retired.contains(v), v)
    }
    assertEquals(SchemaVersions.all.distinct.size, SchemaVersions.all.size)
    val flags = Vector(
      summon[WireContract[ResearcherFactRow]],
      summon[WireContract[CommunityFactRow]],
      summon[WireContract[WorkFactRow]],
      summon[WireContract[PathFactRow]],
      summon[WireContract[TopicInstitutionFactRow]],
      summon[WireContract[FactFilesManifest]],
      summon[WireContract[SemanticDocument]],
      summon[WireContract[EmbeddingRunManifest]],
      summon[WireContract[SpendLedgerLine]]
    ).map(c => (c.recordType, c.schemaVersion, c.hasProvenance))
    assertEquals(
      flags,
      Vector(
        ("ResearcherFactRow", "fact-file-v1", true),
        ("CommunityFactRow", "fact-file-v1", true),
        ("WorkFactRow", "fact-file-v1", true),
        ("PathFactRow", "fact-file-v1", true),
        ("TopicInstitutionFactRow", "fact-file-v1", true),
        ("FactFilesManifest", "fact-files-manifest-v1", false),
        ("SemanticDocument", "semantic-document-v1", true),
        ("EmbeddingRunManifest", "embedding-run-manifest-v1", false),
        ("SpendLedgerLine", "spend-ledger-v1", false)
      )
    )
  }

  // ---- frozen wire examples ----------------------------------------------------------------------

  test("frozen fact-file-v1 rows: one per document type") {
    frozen("fact-file-v1-researcher-profile.json", researcherRow)
    frozen("fact-file-v1-collaboration-community.json", communityRow)
    frozen("fact-file-v1-paper-abstract.json", workRow)
    frozen("fact-file-v1-collaboration-path.json", pathRow)
    frozen("fact-file-v1-topic-institution-summary.json", institutionRow)
  }

  test("frozen fact-files-manifest-v1, semantic-document-v1, run manifest, and ledger line") {
    frozen("fact-files-manifest-v1.json", factFilesManifest)
    frozen("semantic-document-v1.json", semanticDocument)
    frozen("embedding-run-manifest-v1.json", embeddingRunManifest)
    frozen("spend-ledger-v1.json", ledger(1))
  }

  test("every sample round-trips, including the topic row, and document types use wire names") {
    def rt[T](v: T)(using c: WireContract[T]): Unit =
      val json = Wire.encode(v).fold(es => fail(es.map(_.message).mkString), identity)
      assertEquals(Wire.decode[T](json), Right(v), c.recordType)
    rt(topicRow)
    ledger.foreach(rt(_))
    val json = ujson.read(Wire.encode(researcherRow).toOption.get)
    assertEquals(json("documentType").str, "researcher-profile")
    assertEquals(
      VectorDocumentType.values.toVector.map(_.wireName),
      Vector(
        "researcher-profile",
        "collaboration-community",
        "paper-abstract",
        "collaboration-path",
        "topic-institution-summary"
      )
    )
    val bad = fixture("fact-file-v1-researcher-profile.json")
      .replace("\"documentType\": \"researcher-profile\"", "\"documentType\": \"researcher\"")
    assert(Wire.decode[ResearcherFactRow](bad).isLeft)
  }

  test("old or unknown versions, missing provenance, and unknown keys are rejected") {
    val text = fixture("fact-file-v1-researcher-profile.json")
    val v0 = text.replaceFirst(
      "\"schemaVersion\": \"fact-file-v1\"",
      "\"schemaVersion\": \"fact-file-v0\""
    )
    assert(
      Wire
        .decode[ResearcherFactRow](v0)
        .left
        .exists(_.exists(_.isInstanceOf[UnsupportedSchemaVersion]))
    )
    val obj = ujson.read(text).obj
    obj.remove("provenance")
    assert(
      Wire
        .decode[ResearcherFactRow](ujson.write(obj))
        .left
        .exists(_.contains(MissingProvenance("ResearcherFactRow")))
    )
    val extra = ujson.read(fixture("semantic-document-v1.json")).obj
    extra("abstract") = ujson.Str("free text")
    assert(Wire.decode[SemanticDocument](ujson.write(extra)).isLeft)
    val manifest = fixture("embedding-run-manifest-v1.json")
      .replace("embedding-run-manifest-v1", "embedding-run-manifest-v2")
    assert(Wire.decode[EmbeddingRunManifest](manifest).isLeft)
  }

  // ---- fact-file-v1 rows ---------------------------------------------------------------------------

  test("researcher rows: entity and window match the fact; identity facts are consistent") {
    assertEquals(messages(researcherRow), Vector.empty)
    rejects(researcherRow.copy(entityId = R2), "fact.researcherId")
    rejects(researcherRow.copy(windowId = AllYears), "fact.windowId")
    rejects(researcherRow.copy(documentType = VectorDocumentType.PAPER_ABSTRACT), "documentType")
    rejects(
      researcherRow.copy(identity = researcherRow.identity.copy(identityConfidence = 1.5)),
      "confidence"
    )
    rejects(
      researcherRow.copy(identity =
        researcherRow.identity.copy(mergeStatus = MergeStatus.UNMERGED)
      ),
      "mergeClusterSize"
    )
    rejects(
      researcherRow.copy(identity = researcherRow.identity.copy(mergeClusterSize = 1)),
      "mergeClusterSize"
    )
    rejects(
      researcherRow.copy(identity =
        researcherRow.identity.copy(identityStatus = MatchOutcome.REJECTED)
      ),
      "REJECTED"
    )
    // The embedded fact is validated with its own validator.
    rejects(
      researcherRow.copy(fact = researcherFact.copy(publicationCount = 0)),
      "publicationCount"
    )
  }

  test("rows are tied to the embedded record's graph run and sources") {
    rejects(
      researcherRow.copy(provenance = researcherRow.provenance.copy(runId = RunIdValue)),
      "same graph run"
    )
    val otherSource = researcherRow.provenance.copy(
      sources = Vector(SourceRef(SourceType.DBLP, "conf/other/X", Snapshot))
    )
    rejects(researcherRow.copy(provenance = otherSource), "every source of the embedded record")
    // Sources of joined records may be added.
    val joined = researcherRow.provenance.copy(
      sources = SourceRef.canonical(
        researcherRow.provenance.sources :+ SourceRef(
          SourceType.ORCID,
          "0000-0002-1825-0097",
          OrcidSnapshot
        )
      )
    )
    assertEquals(messages(researcherRow.copy(provenance = joined)), Vector.empty)
    rejects(
      researcherRow.copy(provenance = researcherRow.provenance.copy(policyVersion = None)),
      "policyVersion"
    )
    rejects(
      researcherRow.copy(provenance =
        researcherRow.provenance.copy(schemaVersion = "researcher-fact-v1")
      ),
      "schema"
    )
  }

  test("identity uncertainty: only MERGED or UNMERGED with ACCEPTED status is fully resolved") {
    val i = ResearcherIdentityFacts(MergeStatus.UNMERGED, MatchOutcome.ACCEPTED, 1, 1.0)
    assert(i.fullyResolved)
    assert(i.copy(mergeStatus = MergeStatus.MERGED, mergeClusterSize = 2).fullyResolved)
    assert(!researcherRow.identity.fullyResolved) // MERGED but UNRESOLVED
    MergeStatus.values.filter(_.toString.startsWith("REJECTED")).foreach { s =>
      assert(!i.copy(mergeStatus = s, mergeClusterSize = 2).fullyResolved, s.toString)
    }
    assert(!i.copy(identityStatus = MatchOutcome.CONFLICT).fullyResolved)
  }

  test("community rows: venue names follow fact.topVenues") {
    assertEquals(messages(communityRow), Vector.empty)
    assertEquals(messages(communityRow.copy(venueNames = Vector.empty)), Vector.empty)
    rejects(
      communityRow.copy(venueNames = Vector(VenueName("dblp-venue:conf/other", "Other"))),
      "fact.topVenues"
    )
    rejects(
      communityRow.copy(venueNames = communityRow.venueNames ++ communityRow.venueNames),
      "at most once"
    )
    rejects(
      communityRow.copy(venueNames = Vector(VenueName("dblp-venue:conf/example", " "))),
      "venueNames.name"
    )
    rejects(communityRow.copy(entityId = CommunityId3), "fact.communityId")
  }

  test("paper rows: the first 25 authors in order, the total count, and the venue name") {
    assertEquals(messages(workRow), Vector.empty)
    rejects(workRow.copy(authors = workRow.authors.reverse), "first 25")
    rejects(workRow.copy(authors = workRow.authors.take(2)), "first 25")
    rejects(workRow.copy(authorCount = 2), "fact.teamSize")
    rejects(workRow.copy(fact = workFact.copy(venueId = None)), "fact.venueId")
    assertEquals(messages(workRow.copy(venueName = None)), Vector.empty)
    rejects(workRow.copy(authors = workRow.authors.updated(0, AuthorName(R1, ""))), "displayName")
    // A team of 30 keeps exactly the first 25 names and the count 30.
    val many = (1 to 30).toVector.map(i => f"sc:researcher:sc-id-v1:${i}%064x")
    val bigFact = workFact.copy(authorResearcherIds = many, teamSize = 30)
    val big = workRow.copy(
      fact = bigFact,
      authors = many.take(25).map(AuthorName(_, "Name")),
      authorCount = 30
    )
    assertEquals(messages(big), Vector.empty)
    assertEquals(FactFileContract.MaxAuthorNames, 25)
    rejects(big.copy(authors = many.take(26).map(AuthorName(_, "Name"))), "first 25")
  }

  test("path rows: hops join the path's researchers and agree with its totals") {
    assertEquals(messages(pathRow), Vector.empty)
    rejects(pathRow.copy(hops = pathRow.hops.take(1)), "consecutive")
    rejects(pathRow.copy(hops = pathRow.hops.reverse), "consecutive")
    val h0 = pathRow.hops.head
    rejects(pathRow.copy(hops = pathRow.hops.updated(0, h0.copy(jointPublicationCount = 5))), "sum")
    rejects(
      pathRow.copy(hops = pathRow.hops.updated(0, h0.copy(firstCollaborationYear = 2022))),
      "span"
    )
    rejects(
      pathRow.copy(hops = pathRow.hops.updated(0, h0.copy(lastCollaborationYear = 2030))),
      "window"
    )
    rejects(pathRow.copy(hops = pathRow.hops.updated(0, h0.copy(edgeId = "x"))), "coauthor edge")
    val notConnected = pathFact.copy(
      status = PathStatus.NOT_CONNECTED_WITHIN_MAX_DEPTH,
      hopCount = None,
      researcherIds = Vector.empty,
      displayNames = Vector.empty,
      totalJointPublicationCount = 0,
      firstCollaborationYear = None,
      lastCollaborationYear = None,
      representativeWorkIds = Vector.empty
    )
    assertEquals(messages(pathRow.copy(fact = notConnected, hops = Vector.empty)), Vector.empty)
    rejects(pathRow.copy(fact = notConnected), "not connected")
  }

  test("topic-institution rows hold exactly one subject record matching entityId") {
    assertEquals(messages(institutionRow), Vector.empty)
    assertEquals(messages(topicRow), Vector.empty)
    rejects(institutionRow.copy(topic = Some(graphTopic)), "only subject")
    rejects(institutionRow.copy(subject = SummarySubject.TOPIC), "only subject")
    rejects(institutionRow.copy(entityId = "ror:other"), "institution ID")
    rejects(topicRow.copy(entityId = "openalex:T2"), "topic ID")
    // The institution as read from the source (another run) cannot be embedded in this run's row.
    rejects(institutionRow.copy(institution = Some(institution)), "same graph run")
  }

  // ---- fact-files manifest -------------------------------------------------------------------------

  test("fact-files manifest: layout, one file per type, field sources, and source tables") {
    assertEquals(messages(factFilesManifest), Vector.empty)
    assertEquals(
      FactFilesLayout.filePath(GraphRunIdValue, VectorDocumentType.PAPER_ABSTRACT),
      s"run=$Hex/paper-abstract.jsonl"
    )
    assertEquals(
      FactFilesLayout.manifestPath(GraphRunIdValue),
      s"run=$Hex/fact-files-manifest.json"
    )
    val f = factFilesManifest.files
    rejects(factFilesManifest.copy(files = f.tail), "one file per document type")
    rejects(factFilesManifest.copy(files = f.reverse), "one file per document type")
    rejects(factFilesManifest.copy(files = f.updated(0, f(0).copy(path = "x.jsonl"))), "path")
    rejects(factFilesManifest.copy(files = f.updated(0, f(0).copy(sha256 = "x"))), "SHA-256")
    rejects(factFilesManifest.copy(files = f.updated(0, f(0).copy(bytes = 0))), "rows exist")
    assertEquals(
      messages(factFilesManifest.copy(files = f.updated(4, f(4).copy(rowCount = 0, bytes = 0)))),
      Vector.empty
    )
    rejects(
      factFilesManifest.copy(fieldSources = factFilesManifest.fieldSources.tail),
      "field sources"
    )
    val t = factFilesManifest.sourceTables
    rejects(factFilesManifest.copy(sourceTables = t.tail), "each source table")
    rejects(
      factFilesManifest.copy(sourceTables =
        t.updated(0, t(0).copy(schemaVersion = "researcher-fact-v2"))
      ),
      "schema version"
    )
    rejects(
      factFilesManifest.copy(sourceTables =
        t.updated(1, t(1).copy(path = "nodes/type=researcher"))
      ),
      "under run="
    )
    val badFile = t(0).files.head.copy(path = s"run=$Hex/nodes/type=researcher/part-00000.parquet")
    rejects(
      factFilesManifest.copy(sourceTables = t.updated(0, t(0).copy(files = Vector(badFile)))),
      "under the table path"
    )
    rejects(factFilesManifest.copy(graphRunId = "sc:run:x"), "run ID")
  }

  test("required field sources: every ruling H2 copy names its table and schema version") {
    val bySource = FactFileContract.RequiredFieldSources.map(s =>
      (s.documentType.wireName, s.field, s.tableName, s.sourceSchemaVersion, s.sourceField)
    )
    assert(
      bySource.contains(
        (
          "researcher-profile",
          "identity.mergeStatus",
          "researcher",
          "canonical-researcher-v3",
          "mergeStatus"
        )
      )
    )
    assert(
      bySource.contains(
        (
          "researcher-profile",
          "identity.identityStatus",
          "researcher",
          "canonical-researcher-v3",
          "identityStatus"
        )
      )
    )
    assert(
      bySource.contains(
        (
          "researcher-profile",
          "identity.mergeClusterSize",
          "researcher",
          "canonical-researcher-v3",
          "mergeClusterSize"
        )
      )
    )
    assert(
      bySource.contains(
        (
          "researcher-profile",
          "identity.identityConfidence",
          "researcher",
          "canonical-researcher-v3",
          "identityConfidence"
        )
      )
    )
    assert(
      bySource.contains(
        (
          "paper-abstract",
          "authors.displayName",
          "researcher",
          "canonical-researcher-v3",
          "displayName"
        )
      )
    )
    assert(bySource.contains(("paper-abstract", "venueName", "venue", "venue-v2", "name")))
    assert(
      bySource.contains(("collaboration-path", "hops", "path-evidence", "path-evidence-v1", "hops"))
    )
    assert(
      bySource.contains(("collaboration-community", "venueNames.name", "venue", "venue-v2", "name"))
    )
    // Every source table is a table of the same graph run, never of another run.
    assertEquals(
      FactFileContract.RequiredFieldSources.map(_.tableName).distinct.toSet,
      Set(
        "researcher-fact",
        "researcher",
        "community-fact",
        "venue",
        "work-fact",
        "path-fact",
        "path-evidence",
        "institution",
        "topic"
      )
    )
  }

  // ---- semantic-document-v1 ------------------------------------------------------------------------

  test("semantic documents: text hash, vector key (golden), and provenance") {
    assertEquals(TextHash.of(SemanticText), SemanticTextHash)
    assertEquals(
      VectorKey.of("researcher-profile", R1, WindowId, ModelVersion, SemanticTextHash),
      Right(SemanticVectorKey)
    )
    assertEquals(messages(semanticDocument), Vector.empty)
    val created = SemanticDocumentContract.create(
      "researcher-profile-v1",
      VectorDocumentType.RESEARCHER_PROFILE,
      R1,
      WindowId,
      SourceType.DBLP,
      Vector(R1),
      TemplateVersion,
      SemanticText,
      GraphRunIdValue,
      ModelVersion,
      semanticProv
    )
    assertEquals(created, Right(semanticDocument))
  }

  test("a changed text cannot keep its vector key, and a changed model changes the key") {
    // Same key, different text: the text hash no longer matches.
    rejects(
      semanticDocument.copy(renderedText = SemanticText + " Extra."),
      "SHA-256 of renderedText"
    )
    // Text and hash changed consistently, key kept: the key no longer matches.
    val t2 = SemanticText + " Extra."
    val forged = semanticDocument.copy(renderedText = t2, textHash = TextHash.of(t2))
    assert(
      SemanticDocumentContract.validate(forged).exists(_.isInstanceOf[StableIdMismatch]),
      SemanticDocumentContract.validate(forged)
    )
    val otherModel =
      VectorKey.of("researcher-profile", R1, WindowId, "fake:voyage-4/1024/float", SemanticTextHash)
    assertNotEquals(otherModel, Right(SemanticVectorKey))
    val otherWindow =
      VectorKey.of("researcher-profile", R1, AllYears, ModelVersion, SemanticTextHash)
    assertNotEquals(otherWindow, Right(SemanticVectorKey))
  }

  test("semantic document validation: IDs, source records, provenance links") {
    rejects(semanticDocument.copy(sourceRecordIds = Vector(R2, R1)), "start with entityId")
    rejects(semanticDocument.copy(sourceRecordIds = Vector(R1, R1)), "distinct")
    rejects(semanticDocument.copy(sourceRecordIds = Vector(R1, "not an id")), "sourceRecordIds")
    rejects(semanticDocument.copy(index = "Researcher_Profile"), "index")
    rejects(semanticDocument.copy(renderedText = " ", textHash = TextHash.of(" ")), "renderedText")
    rejects(semanticDocument.copy(provenance = semanticProv.copy(runId = RunIdValue)), "graphRunId")
    rejects(
      semanticDocument.copy(provenance = semanticProv.copy(promptVersion = None)),
      "templateVersion"
    )
    rejects(
      semanticDocument.copy(provenance = semanticProv.copy(modelVersion = Some("other"))),
      "embeddingModelVersion"
    )
    rejects(semanticDocument.copy(sourceDataset = SourceType.ORCID), "provenance.sources")
    rejects(semanticDocument.copy(templateVersion = "Templates V1"), "templateVersion")
    rejects(semanticDocument.copy(embeddingModelVersion = "m" * 257), "256")
  }

  private val indexNames = VectorIndexNames(
    "researcher-profile-v1",
    "collaboration-community-v1",
    "paper-abstract-v1",
    "collaboration-path-v1",
    "topic-institution-summary-v1"
  )

  test("configured checks: text length and the document type's configured index") {
    assertEquals(
      SemanticDocumentContract.checkConfigured(semanticDocument, 2000, indexNames),
      Vector.empty
    )
    val limit = SemanticText.length
    assertEquals(
      SemanticDocumentContract.checkConfigured(semanticDocument, limit, indexNames),
      Vector.empty
    )
    assert(
      SemanticDocumentContract
        .checkConfigured(semanticDocument, limit - 1, indexNames)
        .exists(_.message.contains("renderedText"))
    )
    val wrongIndex = semanticDocument.copy(index = "paper-abstract-v1")
    assert(
      SemanticDocumentContract
        .checkConfigured(wrongIndex, 2000, indexNames)
        .exists(_.message.contains("index"))
    )
    VectorDocumentType.values.foreach(t =>
      assert(indexNames.all.contains(SemanticDocumentContract.indexFor(t, indexNames)), t.toString)
    )
  }

  test("text location (s3-layout-v1) and vector metadata (s3-vectors-metadata-v1)") {
    val loc =
      SemanticDocumentContract.textLocation(semanticDocument).fold(e => fail(e.toString), identity)
    assertEquals(loc.role, BucketRole.RAG)
    assertEquals(
      loc.key,
      s"texts/researcher-profile-v1/run_id=$Hex/${SemanticTextHash.stripPrefix("sha256:")}.json"
    )
    val meta = SemanticDocumentContract
      .vectorMetadata(semanticDocument, "example-rag", EmbeddingRunIdValue)
      .fold(e => fail(e.toString), identity)
    assertEquals(meta.textS3Uri, s"s3://example-rag/${loc.key}")
    assertEquals(meta.runId, EmbeddingRunIdValue)
    assertEquals(meta.embeddingModelVersion, ModelVersion)
    assertEquals(VectorMetadataContract.keyOf(meta), Right(SemanticVectorKey))
    // Long text never enters metadata: every value is short.
    assert(meta.all.forall(_._2.length <= VectorMetadataContract.MaxMetadataStringChars))
    assert(!meta.all.exists(_._2.contains("Josiah")))
    assert(SemanticDocumentContract.vectorMetadata(semanticDocument, "example-rag", "run-1").isLeft)
  }

  // ---- embedding run ID ----------------------------------------------------------------------------

  test("embedding run ID: golden value, deterministic, and every input matters") {
    val id = EmbeddingRunId.of(GraphRunIdValue, ParquetSha, TemplateVersion, ModelVersion)
    assertEquals(id, Right(EmbeddingRunIdValue))
    assertEquals(EmbeddingRunId.of(GraphRunIdValue, ParquetSha, TemplateVersion, ModelVersion), id)
    Vector(
      EmbeddingRunId.of(RunIdValue, ParquetSha, TemplateVersion, ModelVersion),
      EmbeddingRunId.of(GraphRunIdValue, "0" * 64, TemplateVersion, ModelVersion),
      EmbeddingRunId.of(GraphRunIdValue, ParquetSha, "semantic-templates-v2", ModelVersion),
      EmbeddingRunId.of(GraphRunIdValue, ParquetSha, TemplateVersion, "fake:voyage-4/1024/float")
    ).foreach(other => assertNotEquals(other, id))
    assert(EmbeddingRunId.of("run", ParquetSha, TemplateVersion, ModelVersion).isLeft)
    assert(EmbeddingRunId.of(GraphRunIdValue, "XYZ", TemplateVersion, ModelVersion).isLeft)
    assert(EmbeddingRunId.of(GraphRunIdValue, ParquetSha, "Bad Version", ModelVersion).isLeft)
    assert(EmbeddingRunId.of(GraphRunIdValue, ParquetSha, TemplateVersion, " ").isLeft)
  }

  // ---- embedding run manifest and spend ledger ------------------------------------------------------

  test("run manifest: model version rule, run ID, counts, cap, dollars, times") {
    assertEquals(messages(embeddingRunManifest), Vector.empty)
    assertEquals(
      EmbeddingConfig
        .modelVersion(EmbeddingProvider.VOYAGE, "voyage-4", 1024, EmbeddingDtype.FLOAT),
      "voyage-4/1024/float"
    )
    rejects(embeddingRunManifest.copy(embeddingModelVersion = "voyage-4"), "embeddingModelVersion")
    rejects(embeddingRunManifest.copy(dimension = 512), "embeddingModelVersion")
    assert(
      EmbeddingRecords
        .validateManifest(embeddingRunManifest.copy(templateVersion = "semantic-templates-v2"))
        .exists(_.isInstanceOf[StableIdMismatch])
    )
    rejects(embeddingRunManifest.copy(totalTokens = embeddingRunManifest.tokenCap + 1), "tokenCap")
    rejects(embeddingRunManifest.copy(failures = 4), "failures")
    val c0 = embeddingRunManifest.inputCounts.head
    rejects(
      embeddingRunManifest.copy(inputCounts = Vector(c0.copy(embedded = 3))),
      "at most documents"
    )
    rejects(embeddingRunManifest.copy(inputCounts = Vector(c0.copy(embedded = 1))), "COMPLETED")
    assertEquals(
      messages(
        embeddingRunManifest.copy(
          inputCounts = Vector(c0.copy(embedded = 1)),
          status = EmbeddingRunStatus.STOPPED_AT_CAP
        )
      ),
      Vector.empty
    )
    rejects(embeddingRunManifest.copy(inputCounts = Vector(c0, c0)), "distinct")
    rejects(embeddingRunManifest.copy(actualDollars = 0.5), "actualDollars")
    rejects(embeddingRunManifest.copy(estimatedDollars = -1.0), "estimatedDollars")
    rejects(embeddingRunManifest.copy(endedAt = "2026-11-18T09:00:00Z"), "before startedAt")
    rejects(embeddingRunManifest.copy(startedAt = "yesterday"), "ISO-8601")
  }

  test("cost: tokens beyond the free allowance at the price per million") {
    assertEquals(EmbeddingCost.dollars(0L, 200000000L, 0.06), 0.0)
    assertEquals(EmbeddingCost.dollars(200000000L, 200000000L, 0.06), 0.0)
    assertEqualsDouble(EmbeddingCost.dollars(250000000L, 200000000L, 0.06), 3.0, 1e-12)
    assertEqualsDouble(EmbeddingCost.dollars(1000000L, 0L, 0.06), 0.06, 1e-12)
    val over = embeddingRunManifest.copy(
      totalTokens = 150000000L,
      freeAllowanceTokens = 100000000L,
      actualDollars = 3.0,
      estimatedDollars = 0.0,
      estimatedTokens = 0
    )
    assertEquals(messages(over), Vector.empty)
  }

  test("spend ledger: lines carry no text; sequence, running sums, and dollars are checked") {
    assertEquals(EmbeddingRecords.validateLedger(ledger, 200000000L, 0.06), Vector.empty)
    assertEquals(EmbeddingRecords.totals(ledger), LedgerTotals(3, 120, 1, 1))
    assertEquals(
      EmbeddingRecords.manifestAgreesWithLedger(embeddingRunManifest, ledger),
      Vector.empty
    )
    val keys = ujson.read(Wire.encode(ledger(1)).toOption.get).obj.keySet
    assertEquals(
      keys.toSet,
      Set(
        "schemaVersion",
        "embeddingRunId",
        "sequence",
        "time",
        "inputType",
        "index",
        "documents",
        "attempt",
        "outcome",
        "tokens",
        "cumulativeTokens",
        "cumulativeEstimatedDollars"
      )
    )
    def errs(ls: Vector[SpendLedgerLine]) = EmbeddingRecords.validateLedger(ls, 200000000L, 0.06)
    assert(errs(ledger.updated(2, ledger(2).copy(cumulativeTokens = 121))).nonEmpty)
    assert(errs(ledger.updated(2, ledger(2).copy(sequence = 4))).nonEmpty)
    assert(errs(ledger.updated(0, ledger(0).copy(time = "2026-11-18T10:04:00Z"))).nonEmpty)
    assert(errs(ledger.updated(2, ledger(2).copy(embeddingRunId = RunIdValue))).nonEmpty)
    assert(errs(ledger.updated(2, ledger(2).copy(cumulativeEstimatedDollars = 1.0))).nonEmpty)
    // Past the free allowance, cumulative dollars follow the cost rule.
    assertEquals(
      EmbeddingRecords.validateLedger(
        ledger.map(l =>
          l.copy(cumulativeEstimatedDollars = EmbeddingCost.dollars(l.cumulativeTokens, 100L, 0.06))
        ),
        100L,
        0.06
      ),
      Vector.empty
    )
    rejects(ledger(0).copy(tokens = 5, cumulativeTokens = 5), "failed request")
    rejects(ledger(1).copy(index = None), "document embeddings")
    rejects(ledger(1).copy(documents = 0), "documents")
    rejects(ledger(1).copy(attempt = 0), "attempt")
    assert(
      EmbeddingRecords
        .manifestAgreesWithLedger(embeddingRunManifest.copy(totalTokens = 119), ledger)
        .nonEmpty
    )
    assert(
      EmbeddingRecords
        .manifestAgreesWithLedger(embeddingRunManifest.copy(retries = 0), ledger)
        .nonEmpty
    )
  }

  // ---- Embedder port --------------------------------------------------------------------------------

  test("the fake embedder is deterministic, unit-length, and keyed apart from real vectors") {
    val e = HashingEmbedder("fake:voyage-4/1024/float", 1024, 4)
    val a = e
      .embed(Vector("alpha", "beta"), EmbeddingInputType.DOCUMENT)
      .fold(f => fail(f.message), identity)
    val b = e.embed(Vector("alpha"), EmbeddingInputType.QUERY).fold(f => fail(f.message), identity)
    assertEquals(a.vectors.size, 2)
    assert(a.vectors(0).sameElements(b.vectors(0)))
    assert(!a.vectors(0).sameElements(a.vectors(1)))
    assertEqualsDouble(math.sqrt(a.vectors(0).map(x => x.toDouble * x).sum), 1.0, 1e-5)
    assertEquals(a.totalTokens, 2L + 1L) // ceil(5/4) + ceil(4/4)
    assertEquals(Embedder.checkBatch(2, 1024, a), Right(a))
    assert(e.embed(Vector.empty, EmbeddingInputType.DOCUMENT).isLeft)
    assert(e.embed(Vector(""), EmbeddingInputType.DOCUMENT).isLeft)
    intercept[IllegalArgumentException](HashingEmbedder("voyage-4/1024/float", 1024, 4))
    assertEquals(EmbeddingInputType.values.toVector.map(_.apiName), Vector("document", "query"))
  }

  test("checkBatch: wrong count, dimension, non-finite values, or usage are permanent failures") {
    val v = IArray.fill(4)(0.5f)
    val ok = EmbeddingBatch(Vector(v, v), 10)
    assertEquals(Embedder.checkBatch(2, 4, ok), Right(ok))
    val cases = Vector(
      Embedder.checkBatch(3, 4, ok),
      Embedder.checkBatch(2, 8, ok),
      Embedder.checkBatch(2, 4, ok.copy(totalTokens = -1)),
      Embedder.checkBatch(2, 4, ok.copy(vectors = Vector(v, IArray(0.1f, Float.NaN, 0f, 0f))))
    )
    cases.foreach { r =>
      assert(r.left.exists(!_.isTransient), r)
    }
    assert(EmbeddingFailure.Transient("HTTP 429", Some(1000L)).isTransient)
    assertEquals(EmbeddingFailure.Permanent("HTTP 400").message, "HTTP 400")
  }
