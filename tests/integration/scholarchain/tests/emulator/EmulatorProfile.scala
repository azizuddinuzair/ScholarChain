package scholarchain.tests.emulator

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.SecureRandom
import java.util.Properties

import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.client.builder.SdkSyncClientBuilder
import software.amazon.awssdk.core.exception.SdkServiceException
import software.amazon.awssdk.services.s3.S3Client

import scholarchain.core.config.{AwsService, ConfigLoader, ScholarChainConfig}
import scholarchain.storage.aws.AwsClients
import scholarchain.tests.runtime.RtFixtures

/** The AWS Emulator test profile (Phase 11 step 2).
  *
  * Safety rules, all enforced here:
  *   - Enabled only when the test JVM runs with SCHOLARCHAIN_ENVIRONMENT=emulator; otherwise the
  *     suites that use it are ignored and nothing here is evaluated.
  *   - The configuration comes from the project's own loader with the emulator profile (an endpoint
  *     override per service and the emulator trust store), so the adapters are built exactly as the
  *     services build them. The loader itself refuses the profile outside the emulator environment
  *     and refuses non-loopback, dotted endpoint hosts.
  *   - Credentials are static dummy values. Fixture clients get a static provider explicitly. The
  *     adapters' own factories set no provider (they use the SDK default chain), so the suite puts
  *     the dummy values in the `aws.accessKeyId` / `aws.secretAccessKey` system properties, which
  *     the default chain reads first, and asserts that every adapter client resolves the dummy key.
  *     No environment variable, profile, or credential file is consulted.
  *   - Every resource name carries a fresh run tag; nothing is deleted (emulator state is in memory
  *     and is wiped when the emulator stops).
  */
object EmulatorProfile:
  val DummyAccessKeyId: String = "scholarchain-emulator-dummy-key"
  val DummySecret: String = "scholarchain-emulator-dummy-secret"

  /** True only when the test JVM runs under the emulator environment. */
  def enabled: Boolean = sys.env.get("SCHOLARCHAIN_ENVIRONMENT").contains("emulator")

  val ProfileFile: String = "tests/integration/emulator/emulator-profile.properties"

  lazy val props: Map[String, String] =
    val p = Properties()
    val in =
      Files.newBufferedReader(RtFixtures.repoRoot.resolve(ProfileFile), StandardCharsets.UTF_8)
    try p.load(in)
    finally in.close()
    import scala.jdk.CollectionConverters.*
    p.stringPropertyNames.asScala.map(k => k -> p.getProperty(k).trim).toMap

  def endpoint: String = props("endpoint")
  def region: String = props("region")
  def trustStore: String = props("trustStore")

  /** A short tag unique to this JVM (lower-case letters and digits). */
  lazy val runTag: String =
    val r = SecureRandom()
    val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
    "p11" + (1 to 8).map(_ => chars(r.nextInt(chars.length))).mkString

  def name(kind: String): String = s"sc-$kind-$runTag"

  /** Resource names of this run. */
  object Names:
    val rawBucket: String = name("raw")
    val curatedBucket: String = name("curated")
    val graphBucket: String = name("graph")
    val ragBucket: String = name("rag")
    val vectorBucket: String = name("vectors")
    val runLedger: String = name("runledger")
    val entityLinkCache: String = name("entitylinkcache")
    val querySession: String = name("querysession")
    val evidenceBundle: String = name("evidencebundle")
    val artifactRegistry: String = name("artifactregistry")
    val idempotency: String = name("idempotency")
    val jobs: String = name("jobs")
    val jobsQueue: String = name("jobs-queue")
    val deadLetterQueue: String = name("jobs-dlq")

  /** Puts the dummy credentials where the SDK default chain looks first. Idempotent. */
  def installDummyCredentials(): Unit =
    System.setProperty("aws.accessKeyId", DummyAccessKeyId)
    System.setProperty("aws.secretAccessKey", DummySecret)
    System.clearProperty("aws.sessionToken")

  val staticCredentials: StaticCredentialsProvider =
    StaticCredentialsProvider.create(AwsBasicCredentials.create(DummyAccessKeyId, DummySecret))

  /** The environment map handed to the project's configuration loader. */
  def env: Map[String, String] =
    val e = endpoint
    RtFixtures.MinimalEnv ++ Map(
      "SCHOLARCHAIN_ENVIRONMENT" -> "emulator",
      "AWS_REGION" -> region,
      "SCHOLARCHAIN_EMULATOR_S3_ENDPOINT" -> e,
      "SCHOLARCHAIN_EMULATOR_DYNAMODB_ENDPOINT" -> e,
      "SCHOLARCHAIN_EMULATOR_S3_VECTORS_ENDPOINT" -> e,
      "SCHOLARCHAIN_EMULATOR_NEPTUNE_ENDPOINT" -> e,
      "SCHOLARCHAIN_EMULATOR_SQS_ENDPOINT" -> e,
      "SCHOLARCHAIN_EMULATOR_TRUST_STORE_PATH" -> trustStore,
      "SCHOLARCHAIN_RAW_BUCKET" -> Names.rawBucket,
      "SCHOLARCHAIN_CURATED_BUCKET" -> Names.curatedBucket,
      "SCHOLARCHAIN_GRAPH_BUCKET" -> Names.graphBucket,
      "SCHOLARCHAIN_RAG_BUCKET" -> Names.ragBucket,
      "SCHOLARCHAIN_VECTOR_BUCKET" -> Names.vectorBucket,
      "SCHOLARCHAIN_DYNAMODB_RUN_LEDGER_TABLE" -> Names.runLedger,
      "SCHOLARCHAIN_DYNAMODB_ENTITY_LINK_CACHE_TABLE" -> Names.entityLinkCache,
      "SCHOLARCHAIN_DYNAMODB_QUERY_SESSION_TABLE" -> Names.querySession,
      "SCHOLARCHAIN_DYNAMODB_EVIDENCE_BUNDLE_TABLE" -> Names.evidenceBundle,
      "SCHOLARCHAIN_DYNAMODB_ARTIFACT_REGISTRY_TABLE" -> Names.artifactRegistry,
      "SCHOLARCHAIN_DYNAMODB_IDEMPOTENCY_TABLE" -> Names.idempotency,
      "SCHOLARCHAIN_DYNAMODB_JOBS_TABLE" -> Names.jobs,
      "SCHOLARCHAIN_JOBS_QUEUE_NAME" -> Names.jobsQueue,
      "SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME" -> Names.deadLetterQueue,
      // A short retry budget so that an unsupported (5xx) operation is reported quickly.
      "SCHOLARCHAIN_STORAGE_RETRY_MAX_ATTEMPTS" -> "3",
      "SCHOLARCHAIN_STORAGE_RETRY_BASE_BACKOFF_MS" -> "50",
      "SCHOLARCHAIN_STORAGE_RETRY_MAX_BACKOFF_MS" -> "400",
      "SCHOLARCHAIN_STORAGE_API_CALL_TIMEOUT_MS" -> "20000"
    )

  /** The configuration through the project's loader (fails the suite when refused). */
  lazy val config: ScholarChainConfig =
    ConfigLoader
      .load(env, RtFixtures.repoRoot)
      .fold(
        es => throw IllegalStateException(es.map(_.message).mkString("; ")),
        identity
      )

  /** A fixture client: the project's emulator client settings (endpoint override, trust store,
    * Region, no SDK retries, API call timeout) plus the static dummy credentials.
    */
  def fixtureClient[B <: AwsClientBuilder[B, C] & SdkSyncClientBuilder[B, C], C](
      builder: B,
      service: AwsService
  ): C =
    val s = AwsClients
      .settings(service, region, 20000L, config.emulator)
      .fold(e => throw IllegalStateException(e.message), identity)
    AwsClients
      .configure(builder, s)
      .fold(e => throw IllegalStateException(e), identity)
      .credentialsProvider(staticCredentials)
      .build()

  def fixtureS3(): S3Client =
    val s = AwsClients
      .settings(AwsService.S3, region, 20000L, config.emulator)
      .fold(e => throw IllegalStateException(e.message), identity)
    AwsClients
      .configure(S3Client.builder(), s)
      .fold(e => throw IllegalStateException(e), identity)
      .forcePathStyle(true)
      .credentialsProvider(staticCredentials)
      .build()

/** Signals an operation the emulator does not implement (a result, not a suite failure). */
final class Unsupported(val detail: String) extends RuntimeException(detail)

object Unsupported:
  private val Codes = Set(
    "NotImplemented",
    "NotImplementedException",
    "UnknownOperation",
    "UnknownOperationException",
    "UnsupportedOperation",
    "UnsupportedOperationException",
    "InvalidAction",
    "UnknownService"
  )

  private def chain(t: Throwable): Iterator[Throwable] =
    Iterator.iterate(t)(_.getCause).takeWhile(_ != null).take(10)

  /** The emulator's "not implemented" signal in `t` or its causes, if any. */
  def detail(t: Throwable): Option[String] =
    chain(t).collectFirst {
      case e: AwsServiceException
          if e.statusCode == 501 || (e.awsErrorDetails != null &&
            Codes.contains(Option(e.awsErrorDetails.errorCode).getOrElse(""))) =>
        s"HTTP ${e.statusCode} ${Option(e.awsErrorDetails).map(_.errorCode).getOrElse("")}".trim
      case e: SdkServiceException if e.statusCode == 501 => s"HTTP 501"
    }

  /** The same signal in an adapter's Left message (adapters report "transient <status>"). */
  def detail(message: String): Option[String] =
    if message == null then None
    else if message.contains("transient 501") then Some("HTTP 501 (through the adapter)")
    else Codes.find(c => message.contains(c)).map(c => s"$c (through the adapter)")

  /** Throws [[Unsupported]] when `t` carries the signal; otherwise rethrows `t`. */
  def rethrow(t: Throwable): Nothing = detail(t) match
    case Some(d) => throw Unsupported(d)
    case None    => throw t

/** The emulator's request-authentication refusal (HTTP 403 for a request signed with credentials it
  * does not know). Not an unsupported operation: the operation was never evaluated.
  */
object AuthRejected:
  private val Phrases = Vector(
    "Sign the request with the emulator credentials",
    "The AWS Access Key Id you provided does not exist",
    "The security token included in the request is invalid",
    "InvalidClientTokenId",
    "SignatureDoesNotMatch"
  )

  def detail(message: String): Option[String] =
    Option(message).flatMap(m => Phrases.find(m.contains)).map(p => s"HTTP 403: $p")

  def detail(t: Throwable): Option[String] =
    Iterator
      .iterate(t)(_.getCause)
      .takeWhile(_ != null)
      .take(10)
      .collectFirst {
        case e: AwsServiceException if e.statusCode == 403 && detail(e.getMessage).isDefined =>
          detail(e.getMessage).get
      }
      .orElse(detail(t.getMessage))

/** One row of the per-operation table. */
final case class OpRow(
    service: String,
    operation: String,
    adapterMethod: String,
    result: String,
    notes: String
)

/** Collects the per-operation table of one suite run and writes it under `tests/target/`. */
final class OpTable:
  private val rows = ArrayBuffer.empty[OpRow]

  def add(r: OpRow): Unit = synchronized { rows += r }
  def all: Vector[OpRow] = synchronized(rows.toVector)

  def markdown: String =
    val header =
      "| Service | Operation | Adapter method | Result | Notes |\n|---|---|---|---|---|\n"
    header + all
      .map(r =>
        s"| ${r.service} | ${r.operation} | ${r.adapterMethod} | ${r.result} | " +
          s"${r.notes.replace("|", "/").replace("\n", " ")} |"
      )
      .mkString("\n") + "\n"

  def write(path: Path): Unit =
    try
      Files.createDirectories(path.getParent)
      Files.writeString(path, markdown, StandardCharsets.UTF_8)
    catch case NonFatal(_) => ()
