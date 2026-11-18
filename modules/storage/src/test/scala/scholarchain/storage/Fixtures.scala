package scholarchain.storage

import java.nio.file.{Files, Path, Paths}

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.config.{ConfigLoader, RetryPolicy, ScholarChainConfig, StorageConfig}
import scholarchain.core.ids.EvidenceBundleId
import scholarchain.core.model.*
import scholarchain.core.storage.*
import scholarchain.core.wire.SchemaVersions

/** Shared test data. IDs follow the core stable-ID formats; configuration comes from the versioned
  * `config/scholarchain.conf` with only the variables config-v5 requires (no live targets).
  */
object Fixtures:

  lazy val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p =>
        Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("config"))
      )
      .getOrElse(throw IllegalStateException("repository root not found"))

  /** The variables config-v5 requires; no storage target is set. */
  val MinimalEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test-env",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "x",
    "SCHOLARCHAIN_SYNTHESIS_MODEL_ID" -> "y",
    "SCHOLARCHAIN_VERIFICATION_MODEL_ID" -> "z"
  )

  lazy val config: ScholarChainConfig =
    ConfigLoader
      .load(MinimalEnv, repoRoot)
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), identity)

  def storage: StorageConfig = config.storage

  /** A retrier that records its delays instead of sleeping; jitter draws `draw` in [0, 1). */
  def recordingRetrier(
      policy: RetryPolicy = storage.retry,
      draw: Double = 0.5
  ): (Retrier, ArrayBuffer[Long]) =
    val sleeps = ArrayBuffer.empty[Long]
    (Retrier(policy, ms => sleeps += ms, () => draw), sleeps)

  // ---- IDs ---------------------------------------------------------------------------------------

  val GraphRunId = "sc:run:f78720f646636bb16d2c0aec8e0b5d90f94e4effc54623dd5d6a99d4db995b5c"
  val GraphHex: String = GraphRunId.stripPrefix("sc:run:")
  val OtherRunId = "sc:run:bf9cd6761c921a331f355f02b02fd166fcafbebd6b3421cb3961c845bc8f1d9f"
  val R1 = "orcid:0000-0002-1825-0097"
  val R2 = "sc:researcher:sc-id-v1:9435783c9590f2849354057bd528ab44f282ee787f2450c0fbf12b9866862ffb"
  val WorkDoi = "doi:10.5555/scholarchain.test.0001"
  val Sha = "c66a0a194d56d0e7a50b44bb9500fa2e8afc3604ed10e4e48ec044df20a6fba6"
  val At = "2026-11-17T12:00:00Z"
  val TestBucket = "scholarchain-test-graph"

  def mentionId(i: Int): String = "sc:mention:" + Digests.sha256Hex(s"mention-$i")

  def linkItem(i: Int, researcher: String = R1, run: String = GraphRunId): EntityLinkCacheItem =
    EntityLinkCacheItem(
      mentionId(i),
      researcher,
      WorkDoi,
      i % 7,
      s"Josiah Carberry ${"%04d".format(i % 3 + 1)}",
      ResolutionPath.ACCEPTED_LINK_MERGE,
      MergeStatus.MERGED,
      MatchOutcome.ACCEPTED,
      0.97,
      Vector(MatchPath.EXACT_ID),
      2,
      0,
      0,
      1,
      "graph-v1",
      run
    )

  def ledgerManifest(detail: String = """{"kind":"test"}""", at: String = At): RunLedgerItem =
    RunLedgerItem(
      GraphRunId,
      LedgerEntryKey.Manifest,
      LedgerStatus.RECORDED,
      detail,
      Some(1),
      0,
      0,
      at
    )

  def ledgerStep(n: Int, status: LedgerStatus): RunLedgerItem =
    RunLedgerItem(GraphRunId, LedgerEntryKey.Step(n), status, "{}", None, 0, 0, At)

  def artifact(
      path: String = "dynamodb/EntityLinkCache.jsonl",
      sha: String = Sha
  ): ArtifactRegistryItem =
    ArtifactRegistryItem(
      ArtifactKind.LOAD_FILE,
      s"run=$GraphHex/$path",
      s"s3://$TestBucket/load-files/run_id=$GraphHex/$path",
      sha,
      StorageContractVersions.DynamoDbItems,
      GraphRunId,
      700,
      Some(1)
    )

  def session(queryId: String = "qry-test-1"): QuerySessionItem =
    QuerySessionItem
      .create(
        queryId,
        QuerySessionStatus.PLANNED,
        1_800_000_000L,
        storage.dynamodb.querySessionTtlSeconds,
        None,
        Some("{}")
      )
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), identity)

  // ---- Evidence (the core contract-test example, rebuilt here) ------------------------------------

  private val ExcerptText = "Example excerpt for contract tests."
  private val ExcerptHash =
    "sha256:8c5535f1acae030e7c328e9edca5b9e60f8e19ec29f2e93d61d23c2bb223a627"
  private val ChunkIdValue =
    "sc:chunk:8c036c7f4b682cd06f3ef50896dd7ea8d5f27c89020d6a150144c6cc8b514c95"
  private val EvidenceIdValue =
    "sc:evidence:a5a8613d48e901bde2dc09db662519b15b3f532469c6cbe580ebd99c3dd7cc1b"

  private def prov(
      schemaVersion: String,
      policy: Option[String] = None,
      source: String = "conf/example/Example2023"
  ) =
    Provenance(
      Vector(SourceRef(SourceType.DBLP, source, "2026-11-01")),
      OtherRunId,
      policy,
      None,
      None,
      schemaVersion
    )

  val QueryId = "qry-test-1"

  lazy val evidenceBundle: EvidenceBundle = EvidenceBundle(
    SchemaVersions.EvidenceBundle,
    EvidenceBundleId.of(QueryId, Vector(EvidenceIdValue)),
    QueryId,
    Vector(
      EvidenceItem(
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
    ),
    prov(SchemaVersions.EvidenceBundle, Some("fusion-v1"), QueryId)
  )

  lazy val evidenceRow: EvidenceBundleItem =
    EvidenceBundleItem
      .fromBundle(evidenceBundle, At)
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), _.head)
