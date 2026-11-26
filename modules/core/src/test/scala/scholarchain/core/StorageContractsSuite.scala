package scholarchain.core

import scala.io.Source

import scholarchain.core.TestData.*
import scholarchain.core.model.*
import scholarchain.core.storage.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.wire.{SchemaVersions, Wire, WireContract}

/** dynamodb-items-v1, s3-layout-v1, s3-vectors-metadata-v1, and load-files-manifest-v1. */
class StorageContractsSuite extends munit.FunSuite:

  private def ok[A](e: Either[Vector[ValidationError], A]): A =
    e.fold(es => fail(es.map(_.message).mkString("; ")), identity)

  private val Hex = GraphRunIdValue.stripPrefix("sc:run:")
  private val RunHex = RunIdValue.stripPrefix("sc:run:")
  private val At = "2026-11-17T12:00:00Z"

  // ---- DynamoDB tables -----------------------------------------------------------------------------

  test("DynamoDB tables: keys, TTL, and access patterns are frozen") {
    assertEquals(DynamoContract.Version, "dynamodb-items-v1")
    assertEquals(
      DynamoTable.values.toVector.map(t =>
        (t.logicalName, t.partitionKey, t.sortKey, t.ttlAttribute)
      ),
      Vector(
        ("RunLedger", "runId", "entryKey", None),
        ("EntityLinkCache", "mentionId", "researcherId", None),
        ("QuerySession", "queryId", "sessionKey", Some("expiresAt")),
        ("EvidenceBundle", "queryId", "evidenceId", None),
        ("ArtifactRegistry", "artifactKind", "artifactId", None)
      )
    )
    DynamoTable.values.foreach(t => assert(t.accessPatterns.nonEmpty, t.logicalName))
    assertEquals(DynamoContract.MaxBatchWriteItems, 25)
  }

  // ---- EntityLinkCache -----------------------------------------------------------------------------

  test("EntityLinkCache: frozen JSONL line for a MERGED mention, and a lossless round trip") {
    val item = ok(EntityLinkCacheItem.from(mentionResolution))
    val line = DynamoContract.itemLine(ok(EntityLinkCacheItem.encode(item)))
    assertEquals(
      line,
      """{"Item":{"acceptedDecisionCount":{"N":"2"},""" +
        """"acceptedMatchPaths":{"L":[{"S":"EXACT_ID"},{"S":"PROBABILISTIC"}]},""" +
        """"authorPosition":{"N":"0"},"confidence":{"N":"1.0"},"conflictDecisionCount":{"N":"0"},""" +
        """"contractVersion":{"S":"dynamodb-items-v1"},"dblpPersonName":{"S":"Josiah Carberry"},""" +
        s""""graphRunId":{"S":"$GraphRunIdValue"},"mentionId":{"S":"$Mention0"},""" +
        """"mergeStatus":{"S":"MERGED"},"policyVersion":{"S":"graph-v1"},""" +
        s""""rejectedDecisionCount":{"N":"1"},"researcherId":{"S":"$R1"},""" +
        """"resolutionPath":{"S":"ACCEPTED_LINK_MERGE"},"resolutionStatus":{"S":"ACCEPTED"},""" +
        s""""unresolvedDecisionCount":{"N":"0"},"workId":{"S":"$WorkDoi"}}}"""
    )
    val back = ok(DynamoContract.parseItemLine(line).flatMap(EntityLinkCacheItem.fromItem))
    assertEquals(back, item)
    assertEquals(item.putCondition, PutCondition.UNCONDITIONAL)
  }

  test("EntityLinkCache holds exactly the mentions whose researcher is not UNMERGED") {
    val unmerged = mentionResolution.copy(
      mergeStatus = MergeStatus.UNMERGED,
      resolutionPath = ResolutionPath.DBLP_PERSON_NAME
    )
    assert(!EntityLinkCacheItem.include(unmerged))
    assert(EntityLinkCacheItem.from(unmerged).isLeft)
    MergeStatus.values.filter(_ != MergeStatus.UNMERGED).foreach { s =>
      assert(EntityLinkCacheItem.include(mentionResolution.copy(mergeStatus = s)), s.toString)
    }
    val homonym = ok(EntityLinkCacheItem.from(homonymMentionResolution))
    assertEquals(homonym.mergeStatus, MergeStatus.REJECTED_HOMONYM)
    assertEquals(homonym.dblpPersonName, "Josiah Carberry 0001")
  }

  // ---- RunLedger -----------------------------------------------------------------------------------

  private val manifestRow = RunLedgerItem(
    GraphRunIdValue,
    LedgerEntryKey.Manifest,
    LedgerStatus.RECORDED,
    s"""{"loadFilesManifestSha256":"$ParquetSha"}""",
    None,
    0,
    0,
    At
  )

  test("RunLedger: entry keys, manifest written only if absent, steps and loads overwritable") {
    assertEquals(LedgerEntryKey.Manifest.render, "manifest")
    assertEquals(LedgerEntryKey.Step(7).render, "step#007")
    assertEquals(LedgerEntryKey.Load(LoadTarget.S3_VECTORS).render, "load#s3_vectors")
    Vector(LedgerEntryKey.Manifest, LedgerEntryKey.Step(0), LedgerEntryKey.Step(999))
      .++(LoadTarget.values.map(LedgerEntryKey.Load(_)))
      .foreach(k => assertEquals(LedgerEntryKey.parse(k.render), Right(k)))
    Vector("step#7", "step#1000", "load#opensearch", "Manifest", "").foreach { bad =>
      assert(LedgerEntryKey.parse(bad).isLeft, bad)
    }
    assertEquals(manifestRow.putCondition, PutCondition.IF_NOT_EXISTS)
    val step = manifestRow.copy(
      entryKey = LedgerEntryKey.Step(1),
      status = LedgerStatus.SUCCEEDED,
      itemCount = Some(5)
    )
    assertEquals(step.putCondition, PutCondition.UNCONDITIONAL)
    Vector(manifestRow, step).foreach { r =>
      val line = DynamoContract.itemLine(ok(RunLedgerItem.encode(r)))
      assertEquals(ok(DynamoContract.parseItemLine(line).flatMap(RunLedgerItem.fromItem)), r)
    }
  }

  test("RunLedger rejects inconsistent rows") {
    def errs(r: RunLedgerItem) = RunLedgerItem.validate(r).map(_.message)
    assert(errs(manifestRow.copy(status = LedgerStatus.STARTED)).exists(_.contains("RECORDED")))
    assert(errs(manifestRow.copy(entryKey = LedgerEntryKey.Step(2))).exists(_.contains("RECORDED")))
    assert(
      errs(
        manifestRow.copy(entryKey = LedgerEntryKey.Step(1000), status = LedgerStatus.FAILED)
      ).nonEmpty
    )
    assert(errs(manifestRow.copy(detailJson = "[1]")).exists(_.contains("JSON object")))
    assert(errs(manifestRow.copy(recordedAt = "yesterday")).exists(_.contains("ISO-8601")))
    assert(errs(manifestRow.copy(runId = "run-1")).nonEmpty)
    assert(errs(manifestRow.copy(retryCount = -1)).nonEmpty)
  }

  // ---- QuerySession --------------------------------------------------------------------------------

  test("QuerySession: TTL attribute is createdAt plus the configured TTL; no user text") {
    val s = ok(
      QuerySessionItem.create(
        QueryId,
        QuerySessionStatus.PLANNED,
        1_800_000_000L,
        604800L,
        Some(ExcerptHash),
        None
      )
    )
    assertEquals(s.expiresAtEpochSeconds, 1_800_604_800L)
    val item = ok(QuerySessionItem.encode(s))
    assertEquals(item("sessionKey"), AttributeValue.S("session"))
    assertEquals(item("expiresAt"), AttributeValue.N("1800604800"))
    assertEquals(ok(QuerySessionItem.fromItem(item)), s)
    assert(QuerySessionItem.create(QueryId, QuerySessionStatus.RECEIVED, 0L, 0L, None, None).isLeft)
    assert(
      QuerySessionItem
        .create(QueryId, QuerySessionStatus.RECEIVED, 0L, 60L, Some("plain text"), None)
        .isLeft
    )
    assert(QuerySessionItem.fromItem(item + ("sessionKey" -> AttributeValue.S("other"))).isLeft)
  }

  // ---- EvidenceBundle ------------------------------------------------------------------------------

  test("EvidenceBundle: one audit row per evidence item, written only if absent, validated JSON") {
    val rows = ok(EvidenceBundleItem.fromBundle(evidenceBundle, At))
    assertEquals(rows.map(_.evidenceId), Vector(EvidenceIdValue))
    val row = rows.head
    assertEquals(row.putCondition, PutCondition.IF_NOT_EXISTS)
    assertEquals(Wire.decode[EvidenceItem](row.itemJson), Right(evidenceItem))
    val item = ok(EvidenceBundleItem.encode(row))
    assertEquals(ok(EvidenceBundleItem.fromItem(item)), row)
    // A row whose embedded item names another evidence ID is rejected.
    val other = "sc:evidence:" + "0" * 64
    assert(
      EvidenceBundleItem
        .validate(row.copy(evidenceId = other))
        .exists(_.message.contains("sort key"))
    )
    assert(EvidenceBundleItem.validate(row.copy(itemJson = "{}")).nonEmpty)
  }

  // ---- ArtifactRegistry ----------------------------------------------------------------------------

  private val artifact = ArtifactRegistryItem(
    ArtifactKind.LOAD_FILE,
    s"run=$Hex/neptune/nodes/Researcher/part-00000.csv",
    s"s3://example-graph-bucket/load-files/run_id=$Hex/neptune/nodes/Researcher/part-00000.csv",
    ParquetSha,
    "neptune-load-v1",
    GraphRunIdValue,
    512,
    Some(2)
  )

  test("ArtifactRegistry: immutable rows keyed by kind and run-relative ID") {
    assertEquals(artifact.putCondition, PutCondition.IF_NOT_EXISTS)
    val item = ok(ArtifactRegistryItem.encode(artifact))
    assertEquals(item("artifactKind"), AttributeValue.S("LOAD_FILE"))
    assertEquals(ok(ArtifactRegistryItem.fromItem(item)), artifact)
    def errs(a: ArtifactRegistryItem) = ArtifactRegistryItem.validate(a).map(_.message)
    assert(
      errs(artifact.copy(artifactId = "run=" + "0" * 64 + "/x.csv"))
        .exists(_.contains("artifactId"))
    )
    assert(errs(artifact.copy(artifactId = s"run=$Hex/../x")).exists(_.contains("artifactId")))
    assert(errs(artifact.copy(s3Uri = "https://example.com/x")).exists(_.contains("s3Uri")))
    assert(errs(artifact.copy(sha256 = "ABC")).nonEmpty)
    assert(errs(artifact.copy(bytes = -1)).nonEmpty)
  }

  // ---- malformed items and limits ------------------------------------------------------------------

  test("malformed items and lines are rejected with a reason") {
    val good = ok(EntityLinkCacheItem.encode(ok(EntityLinkCacheItem.from(mentionResolution))))
    val missing = EntityLinkCacheItem.fromItem(good - "workId")
    assertEquals(missing.left.map(_.collect { case BlankField(f) => f }), Left(Vector("workId")))
    val wrongType = EntityLinkCacheItem.fromItem(good + ("workId" -> AttributeValue.N("1")))
    assert(wrongType.left.exists(_.exists(_.message.contains("must be a string"))), wrongType)
    val badEnum = EntityLinkCacheItem.fromItem(good + ("mergeStatus" -> AttributeValue.S("MAYBE")))
    assert(badEnum.left.exists(_.exists(_.message.contains("not a known value"))), badEnum)
    val oldVersion = EntityLinkCacheItem.fromItem(
      good + ("contractVersion" -> AttributeValue.S("dynamodb-items-v0"))
    )
    assert(oldVersion.left.exists(_.exists(_.isInstanceOf[UnsupportedSchemaVersion])), oldVersion)
    val badConfidence =
      EntityLinkCacheItem.fromItem(good + ("confidence" -> AttributeValue.N("1.5")))
    assert(badConfidence.left.exists(_.exists(_.isInstanceOf[ConfidenceOutOfRange])), badConfidence)
    Vector(
      "not json",
      """{"Items":{}}""",
      """{"Item":[]}""",
      """{"Item":{"a":{"SS":["x"]}}}""",
      """{"Item":{"a":{"N":"1e3"}}}""",
      """{"Item":{"a":{"S":"x","N":"1"}}}"""
    ).foreach(bad => assert(DynamoContract.parseItemLine(bad).isLeft, bad))
  }

  test("key and item size limits are enforced") {
    val longId = s"run=$Hex/" + "a" * 1100
    val tooLong = ArtifactRegistryItem.encode(
      artifact.copy(artifactId = longId, s3Uri = "s3://example-graph-bucket/x")
    )
    assert(tooLong.left.exists(_.exists(_.message.contains("1024 bytes"))), tooLong)
    val big =
      Map("runId" -> AttributeValue.S(GraphRunIdValue), "x" -> AttributeValue.S("y" * (401 * 1024)))
    assert(
      DynamoContract
        .checkLimits(DynamoTable.RUN_LEDGER, big)
        .exists(_.message.contains("item must be"))
    )
  }

  // ---- S3 layout -----------------------------------------------------------------------------------

  test("graph table files: the manifest's table path and window, then run_id, then the file") {
    def key(table: String, file: String) =
      ok(S3Layout.graphFileKey(s"run=$Hex/$table", s"run=$Hex/$table/$file"))
    assertEquals(
      key("metrics/type=researcher", "window=all-years/part-00000-x.c000.snappy.parquet"),
      S3Location(
        BucketRole.GRAPH,
        s"metrics/type=researcher/window=all-years/run_id=$Hex/part-00000-x.c000.snappy.parquet"
      )
    )
    assertEquals(
      key("nodes/type=researcher", "part-00001.snappy.parquet").key,
      s"nodes/type=researcher/run_id=$Hex/part-00001.snappy.parquet"
    )
    assertEquals(
      key("path-evidence", "window=all-years/part-00000.parquet").key,
      s"path-evidence/window=all-years/run_id=$Hex/part-00000.parquet"
    )
    assert(
      S3Layout.graphFileKey(s"run=$Hex/nodes/type=work", s"run=$Hex/nodes/type=researcher/p").isLeft
    )
    assert(S3Layout.graphFileKey("nodes/type=work", "nodes/type=work/p").isLeft)
  }

  test("curated, raw, manifest, load-file, report, and semantic-text keys") {
    assertEquals(
      ok(S3Layout.curatedPrefix(CuratedTable.WORKS, Snapshot, RunIdValue)).key,
      s"works/snapshot=$Snapshot/run_id=$RunHex/"
    )
    assertEquals(
      ok(S3Layout.curatedPrefix(CuratedTable.MATCH_DECISIONS, "er-v1", RunIdValue)).key,
      s"match-decisions/policy=er-v1/run_id=$RunHex/"
    )
    assertEquals(
      ok(S3Layout.rawPrefix("dblp", "2026-11-01")),
      S3Location(BucketRole.RAW, "dblp/snapshot_date=2026-11-01/")
    )
    assertEquals(
      ok(S3Layout.graphRunManifestKey(GraphRunIdValue)).key,
      s"manifests/run_id=$Hex/graph-run-manifest.json"
    )
    assertEquals(
      ok(S3Layout.loadManifestKey(GraphRunIdValue, LoadTarget.S3_VECTORS)).key,
      s"manifests/run_id=$Hex/load-manifests/s3_vectors.json"
    )
    assertEquals(
      ok(S3Layout.loadFileKey(s"run=$Hex/neptune/nodes/Researcher/part-00000.csv")).key,
      s"load-files/run_id=$Hex/neptune/nodes/Researcher/part-00000.csv"
    )
    assertEquals(
      ok(S3Layout.neptuneNodesPrefix(GraphRunIdValue)).key,
      s"load-files/run_id=$Hex/neptune/nodes/"
    )
    assertEquals(
      ok(S3Layout.neptuneEdgesPrefix(GraphRunIdValue)).key,
      s"load-files/run_id=$Hex/neptune/edges/"
    )
    assertEquals(
      ok(S3Layout.reportKey(RunIdValue, "phase-07/preflight.json")).key,
      s"reports/run_id=$RunHex/phase-07/preflight.json"
    )
    assertEquals(ok(S3Layout.logKey(RunIdValue, "load.log")).role, BucketRole.CURATED)
    val text = ok(S3Layout.semanticTextKey("researcher-profile-v1", RunIdValue, ExcerptHash))
    assertEquals(text.role, BucketRole.RAG)
    assertEquals(
      text.key,
      s"texts/researcher-profile-v1/run_id=$RunHex/${ExcerptHash.stripPrefix("sha256:")}.json"
    )
    // The longest text URI (63-character bucket, longest index name) fits the metadata string cap.
    val longest =
      ok(S3Layout.semanticTextKey("topic-institution-summary-v1", RunIdValue, ExcerptHash))
    assert(longest.uri("b" * 63).length <= VectorMetadataContract.MaxMetadataStringChars, longest)
    assertEquals(text.uri("example-rag"), s"s3://example-rag/${text.key}")
    // Local load-file layout.
    assertEquals(LoadFilesLayout.runDir(GraphRunIdValue), Right(s"run=$Hex"))
    assertEquals(LoadFilesLayout.nodeDir(NeptuneLabel.Researcher), "neptune/nodes/Researcher")
    assertEquals(
      LoadFilesLayout.edgeDir(NeptuneRelType.COAUTHORED_WITH),
      "neptune/edges/COAUTHORED_WITH"
    )
    assertEquals(LoadFilesLayout.EntityLinkCacheFile, "dynamodb/EntityLinkCache.jsonl")
  }

  test("every derived key carries a run ID; malformed keys and inputs are rejected") {
    Vector("../x", "a//b", "/a", "a b", "a/./b", "a/é", "x" * 1025).foreach { bad =>
      assert(S3Layout.validateKey(bad).nonEmpty, bad)
    }
    assert(S3Layout.validateKey("a/b/").isEmpty)
    assert(S3Layout.curatedPrefix(CuratedTable.WORKS, "2026/11", RunIdValue).isLeft)
    assert(S3Layout.curatedPrefix(CuratedTable.WORKS, Snapshot, "run-1").isLeft)
    assert(S3Layout.rawPrefix("DBLP", "2026-11-01").isLeft)
    assert(S3Layout.reportKey(RunIdValue, "../escape").isLeft)
    assert(S3Layout.loadFileKey("neptune/nodes/x.csv").isLeft)
    val derived = Vector(
      ok(S3Layout.curatedPrefix(CuratedTable.AUTHORSHIP, Snapshot, RunIdValue)),
      ok(S3Layout.graphRunManifestKey(GraphRunIdValue)),
      ok(S3Layout.loadFileKey(s"run=$Hex/load-files-manifest.json")),
      ok(S3Layout.semanticTextKey("paper-abstract-v1", RunIdValue, ExcerptHash))
    )
    derived.foreach(l => assert(l.key.contains("run_id="), l))
  }

  // ---- S3 Vectors metadata -------------------------------------------------------------------------

  private val vectorMeta = VectorMetadata(
    R1,
    WindowId,
    VectorDocumentType.RESEARCHER_PROFILE,
    SourceType.DBLP,
    "test-embedding-v1",
    ExcerptHash,
    s"s3://example-rag/texts/researcher-profile-v1/run_id=$RunHex/${ExcerptHash.stripPrefix("sha256:")}.json",
    RunIdValue
  )

  test("vector metadata: declared keys, compact values, content-addressed key") {
    assertEquals(VectorMetadataContract.Version, "s3-vectors-metadata-v1")
    assertEquals(vectorMeta.filterable.map(_._1), VectorMetadataContract.FilterableKeys)
    assertEquals(vectorMeta.nonFilterable.map(_._1), VectorMetadataContract.NonFilterableKeys)
    assert(
      VectorMetadataContract.NonFilterableKeys.size <= VectorMetadataContract.MaxNonFilterableKeys
    )
    assertEquals(VectorMetadataContract.validate(vectorMeta), Vector.empty)
    val key = VectorMetadataContract.keyOf(vectorMeta).fold(e => fail(e.message), identity)
    assertEquals(key, "sc:vector:8c9ba3544fbf21533191e71e472866f2a60a0ebaa3112dca8b1f53ce2115a1f1")
    assertEquals(VectorMetadataContract.validateRecord(key, vectorMeta, 1024), Vector.empty)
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
  }

  test("vector metadata limits: long text, filterable size, missing and malformed values") {
    val long = vectorMeta.copy(embeddingModelVersion = "m" * 257)
    assert(
      VectorMetadataContract.validate(long).exists(_.message.contains("at most 256 characters"))
    )
    // Invariant: with every value capped at 256 characters (at most 3 UTF-8 bytes each) and the ID
    // forms of windowId, documentType, and sourceDataset, the worst-case filterable metadata still
    // fits the 2 KB service limit; the size check is a second guard.
    val wide = vectorMeta.copy(embeddingModelVersion = "漢" * 256, entityId = "x:" + "漢" * 254)
    assertEquals(VectorMetadataContract.validate(wide), Vector.empty)
    assert(
      VectorMetadataContract.jsonBytes(wide.filterable) <=
        VectorMetadataContract.MaxFilterableMetadataBytes,
      VectorMetadataContract.jsonBytes(wide.filterable)
    )
    assert(VectorMetadataContract.jsonBytes(Vector("k" -> "漢" * 700)) > 2048)
    // ASCII values at the per-value cap still fit the filterable budget.
    val asciiMax = vectorMeta.filterable.map((k, _) => k -> "a" * 256)
    assert(
      VectorMetadataContract.jsonBytes(
        asciiMax
      ) <= VectorMetadataContract.MaxFilterableMetadataBytes
    )
    assertEquals(
      VectorMetadataContract.validate(vectorMeta.copy(textHash = null)),
      Vector(BlankField("textHash"))
    )
    assert(VectorMetadataContract.validate(vectorMeta.copy(textS3Uri = "texts/x.json")).nonEmpty)
    assert(VectorMetadataContract.validate(vectorMeta.copy(runId = "run-1")).nonEmpty)
    assert(VectorMetadataContract.validate(vectorMeta.copy(windowId = "All Years")).nonEmpty)
    assert(VectorMetadataContract.validateDimension(0).nonEmpty)
    assert(VectorMetadataContract.validateDimension(4097).nonEmpty)
    assertEquals(VectorMetadataContract.validateDimension(4096), Vector.empty)
    val wrongKey = "sc:vector:" + "0" * 64
    assert(
      VectorMetadataContract
        .validateRecord(wrongKey, vectorMeta, 8)
        .exists(_.isInstanceOf[StableIdMismatch])
    )
  }

  // ---- load-files manifest -------------------------------------------------------------------------

  private def fixture(name: String): String =
    val stream = getClass.getResourceAsStream(s"/wire/$name")
    assert(stream != null, s"missing test resource /wire/$name")
    val src = Source.fromInputStream(stream, "UTF-8")
    try src.mkString
    finally src.close()

  private val loadFilesManifest = LoadFilesManifest(
    SchemaVersions.LoadFilesManifest,
    GraphRunIdValue,
    StorageContractVersions.all,
    Vector(
      LoadFileEntry(
        s"run=$Hex/neptune/nodes/Researcher/part-00000.csv",
        LoadTarget.NEPTUNE,
        "Researcher",
        2,
        512,
        ParquetSha
      ),
      LoadFileEntry(
        s"run=$Hex/neptune/edges/COAUTHORED_WITH/part-00000.csv",
        LoadTarget.NEPTUNE,
        "COAUTHORED_WITH",
        1,
        300,
        ParquetSha
      ),
      LoadFileEntry(
        s"run=$Hex/dynamodb/EntityLinkCache.jsonl",
        LoadTarget.DYNAMODB,
        "EntityLinkCache",
        1,
        700,
        ParquetSha
      )
    )
  )

  test("frozen wire example: LoadFilesManifest (load-files-manifest-v1, no provenance)") {
    val text = fixture("load-files-manifest-v1.json")
    assertEquals(Wire.decode[LoadFilesManifest](text), Right(loadFilesManifest))
    val encoded: String = ok(Wire.encode(loadFilesManifest))
    assertEquals(ujson.read(encoded), ujson.read(text))
    val c = summon[WireContract[LoadFilesManifest]]
    assertEquals((c.schemaVersion, c.hasProvenance), ("load-files-manifest-v1", false))
    assert(SchemaVersions.all.contains(SchemaVersions.LoadFilesManifest))
    assert(!SchemaVersions.graph.contains(SchemaVersions.LoadFilesManifest))
  }

  test("LoadFilesManifest validation rejects unsafe or inconsistent manifests") {
    def errs(m: LoadFilesManifest) = LoadFilesManifest.validate(m).map(_.message)
    val f0 = loadFilesManifest.files.head
    assert(
      errs(loadFilesManifest.copy(contractVersions = Map.empty)).exists(_.contains("neptune-load"))
    )
    // Window repair 05: manifests of neptune-load-v1 files (nameKeys:String[]) are refused.
    assertEquals(StorageContractVersions.NeptuneLoad, "neptune-load-v2")
    assert(
      errs(
        loadFilesManifest.copy(contractVersions =
          StorageContractVersions.all.updated("neptune-load", "neptune-load-v1")
        )
      ).exists(_.contains("contractVersions.neptune-load")),
      "a neptune-load-v1 manifest must be refused"
    )
    assert(
      Wire
        .decode[LoadFilesManifest](
          fixture("load-files-manifest-v1.json")
            .replace("\"neptune-load-v2\"", "\"neptune-load-v1\"")
        )
        .isLeft
    )
    assert(
      errs(loadFilesManifest.copy(files = Vector(f0.copy(element = "Person"))))
        .exists(_.contains("element"))
    )
    assert(
      errs(loadFilesManifest.copy(files = Vector(f0.copy(target = LoadTarget.DYNAMODB))))
        .exists(_.contains("element"))
    )
    assert(
      errs(loadFilesManifest.copy(files = Vector(f0.copy(path = "neptune/x.csv"))))
        .exists(_.contains("path"))
    )
    assert(
      errs(loadFilesManifest.copy(files = Vector(f0.copy(path = s"run=$Hex/../x"))))
        .exists(_.contains("path"))
    )
    assert(errs(loadFilesManifest.copy(files = Vector(f0, f0))).exists(_.contains("distinct")))
    assert(errs(loadFilesManifest.copy(files = Vector(f0.copy(sha256 = "x")))).nonEmpty)
    assert(errs(loadFilesManifest.copy(files = Vector.empty)).nonEmpty)
    assert(
      Wire
        .decode[LoadFilesManifest](
          fixture("load-files-manifest-v1.json")
            .replace("-v1\",\n  \"graphRunId", "-v0\",\n  \"graphRunId")
        )
        .isLeft
    )
  }
