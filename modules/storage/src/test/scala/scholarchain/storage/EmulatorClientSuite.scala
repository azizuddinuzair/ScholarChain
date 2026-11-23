package scholarchain.storage

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.Base64
import javax.net.ssl.{TrustManagerFactory, X509TrustManager}

import software.amazon.awssdk.http.{
  ExecutableHttpRequest,
  HttpExecuteRequest,
  SdkHttpClient,
  SdkHttpConfigurationOption,
  SdkHttpService
}
import software.amazon.awssdk.utils.AttributeMap

import scholarchain.core.config.{
  AwsService,
  ConfigLoader,
  EmulatorConfig,
  EmulatorEndpoints,
  ScholarChainConfig
}
import scholarchain.storage.aws.AwsClients
import scholarchain.storage.graph.SdkNeptuneDataClient
import scholarchain.storage.keyvalue.LiveDynamoBackend
import scholarchain.storage.objectstore.S3ObjectBackend
import scholarchain.storage.service.{ServiceStores, SqsJobQueue}
import scholarchain.storage.vector.S3VectorsBackend

/** Emulator readiness (Phase 10 step 3): every AWS adapter (S3, DynamoDB, S3 Vectors, Neptune data,
  * SQS) honours the emulator endpoint override and trust store when the emulator profile is active,
  * and nothing changes when it is not. Only client configuration is tested: clients are built (no
  * network call) and inspected, then closed. The emulator suite itself runs in Phase 11.
  */
class EmulatorClientSuite extends munit.FunSuite:
  private val Endpoint = "http://localhost:4566"

  private def tmp(): Path = Files.createTempDirectory("emulator-client")

  /** One public CA certificate from the JDK's default trust store (no secret material). */
  private lazy val ca: X509Certificate =
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    tmf.init(null: KeyStore)
    tmf.getTrustManagers.collect { case x: X509TrustManager => x }.head.getAcceptedIssuers.head

  private def pemFile(): Path =
    val f = tmp().resolve("ca-bundle.crt")
    val b64 = Base64
      .getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
      .encodeToString(ca.getEncoded)
    Files.writeString(f, s"-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n")
    f

  private def keyStoreFile(withCert: Boolean): Path =
    val f = tmp().resolve("trust-store-a")
    val ks = KeyStore.getInstance("JKS")
    ks.load(null, null)
    if withCert then ks.setCertificateEntry("emulator-ca", ca)
    val out = Files.newOutputStream(f)
    try ks.store(out, "test-only".toCharArray)
    finally out.close()
    f

  private def emulator(trust: Option[Path] = None, sqs: Boolean = true): EmulatorConfig =
    EmulatorConfig(
      true,
      EmulatorEndpoints(
        Some(Endpoint),
        Some(Endpoint),
        Some(Endpoint),
        Some("https://neptune:8182"),
        Option.when(sqs)(Endpoint)
      ),
      trust.map(_.toString)
    )

  /** A configuration through the real loader with every live target set. */
  private def liveConfig(extra: Map[String, String]): ScholarChainConfig =
    val env = Fixtures.MinimalEnv ++ Map(
      "AWS_REGION" -> "eu-west-1",
      "SCHOLARCHAIN_RAW_BUCKET" -> "t-raw",
      "SCHOLARCHAIN_CURATED_BUCKET" -> "t-curated",
      "SCHOLARCHAIN_GRAPH_BUCKET" -> "t-graph",
      "SCHOLARCHAIN_RAG_BUCKET" -> "t-rag",
      "SCHOLARCHAIN_VECTOR_BUCKET" -> "t-vectors",
      "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "graph.example.internal",
      "SCHOLARCHAIN_DYNAMODB_IDEMPOTENCY_TABLE" -> "t-idem",
      "SCHOLARCHAIN_DYNAMODB_JOBS_TABLE" -> "t-jobs",
      "SCHOLARCHAIN_JOBS_QUEUE_NAME" -> "t-jobs-queue",
      "SCHOLARCHAIN_JOBS_DEAD_LETTER_QUEUE_NAME" -> "t-jobs-dlq"
    ) ++ extra
    ConfigLoader
      .load(env, Fixtures.repoRoot)
      .fold(es => fail(es.map(_.message).mkString("; ")), identity)

  private def ok[A](e: Either[Vector[scholarchain.core.config.ConfigError], A]): A =
    e.fold(es => fail(es.map(_.message).mkString("; ")), identity)

  test("settings: inactive profile adds no override and no trust store (Neptune keeps its own)") {
    val s =
      AwsClients.settings(AwsService.S3, "eu-west-1", 1000L, AwsClients.NoEmulator).toOption.get
    assertEquals((s.endpoint, s.trustStore, s.emulator), (None, None, false))
    val own = URI.create("https://graph.example.internal:8182")
    val n =
      AwsClients.settings(AwsService.NEPTUNE, "eu-west-1", 1000L, AwsClients.NoEmulator, Some(own))
    assertEquals(n.map(_.endpoint), Right(Some(own)))
    // Configured emulator values are ignored when the profile is not active.
    val inactive = emulator(Some(Path.of("/nowhere"))).copy(active = false)
    val i = AwsClients.settings(AwsService.SQS, "eu-west-1", 1000L, inactive).toOption.get
    assertEquals((i.endpoint, i.trustStore), (None, None))
  }

  test("settings: active profile uses the override and trust store of each of the five services") {
    val trust = Path.of("/tmp/trust")
    for service <- AwsService.values do
      val s = AwsClients
        .settings(
          service,
          "eu-west-1",
          1000L,
          emulator(Some(trust)),
          Some(URI.create("https://real:8182"))
        )
        .toOption
        .get
      val expected = if service == AwsService.NEPTUNE then "https://neptune:8182" else Endpoint
      assertEquals(s.endpoint, Some(URI.create(expected)), service.toString)
      assertEquals(s.trustStore, Some(trust))
  }

  test("settings: active profile without a service override is refused, never real AWS") {
    val e = AwsClients
      .settings(AwsService.SQS, "eu-west-1", 1000L, emulator(sqs = false))
      .left
      .toOption
      .get
    assertEquals(e.envVar, Some("SCHOLARCHAIN_EMULATOR_SQS_ENDPOINT"))
    assert(e.message.contains("refuses to start"), e.message)
  }

  test("trust store: JKS and PEM files load; empty, garbage, and missing files are refused") {
    def issuers(p: Path) =
      AwsClients
        .trustManagers(p)
        .toOption
        .get
        .collect { case x: X509TrustManager => x }
        .head
        .getAcceptedIssuers
        .toVector
    assertEquals(issuers(keyStoreFile(withCert = true)), Vector(ca))
    assertEquals(issuers(pemFile()), Vector(ca))
    assert(
      AwsClients
        .trustManagers(keyStoreFile(withCert = false))
        .left
        .exists(_.contains("no readable"))
    )
    val garbage = tmp().resolve("garbage")
    Files.writeString(garbage, "not a certificate")
    assert(AwsClients.trustManagers(garbage).isLeft)
    assert(
      AwsClients
        .trustManagers(tmp().resolve("absent"))
        .left
        .exists(_.contains("not a readable file"))
    )
  }

  /** Captures the attributes the SDK would pass to the HTTP client implementation. */
  private final class CapturingService extends SdkHttpService:
    var captured: Option[AttributeMap] = None
    final class B extends SdkHttpClient.Builder[B]:
      override def buildWithDefaults(m: AttributeMap): SdkHttpClient =
        captured = Some(m)
        new SdkHttpClient:
          override def prepareRequest(r: HttpExecuteRequest): ExecutableHttpRequest =
            throw UnsupportedOperationException()
          override def close(): Unit = ()
    override def createHttpClientBuilder(): SdkHttpClient.Builder[?] = B()

  test("trust store: the HTTP client gets the trust managers on top of the SDK defaults") {
    val s = AwsClients
      .settings(AwsService.DYNAMODB, "eu-west-1", 1000L, emulator(Some(pemFile())))
      .toOption
      .get
    val svc = CapturingService()
    val builder = AwsClients.httpClientBuilder(s, Right(svc)).toOption.get.get
    builder.buildWithDefaults(
      AttributeMap
        .builder()
        .put(SdkHttpConfigurationOption.CONNECTION_TIMEOUT, Duration.ofSeconds(7))
        .build()
    )
    val got = svc.captured.get
    assertEquals(got.get(SdkHttpConfigurationOption.CONNECTION_TIMEOUT), Duration.ofSeconds(7))
    val provider = got.get(SdkHttpConfigurationOption.TLS_TRUST_MANAGERS_PROVIDER)
    assert(provider != null)
    assertEquals(
      provider
        .trustManagers()
        .collect { case x: X509TrustManager => x }
        .head
        .getAcceptedIssuers
        .toVector,
      Vector(ca)
    )
    // No trust store: the SDK's default HTTP client, untouched.
    val plain =
      AwsClients.settings(AwsService.DYNAMODB, "eu-west-1", 1000L, emulator()).toOption.get
    assertEquals(AwsClients.httpClientBuilder(plain, Left("unused")), Right(None))
  }

  test("adapters: inactive profile builds the same clients as before (no endpoint override)") {
    val cfg = liveConfig(Map.empty)
    assert(!cfg.emulator.active)
    val s3 = ok(S3ObjectBackend.client(cfg.storage, cfg.emulator))
    val ddb = ok(LiveDynamoBackend.client(cfg.storage, cfg.emulator))
    val vec = ok(S3VectorsBackend.client(cfg.storage, cfg.emulator))
    val sqs = ok(SqsJobQueue.client(cfg))
    val nep = ok(
      SdkNeptuneDataClient.sdkClient(
        "eu-west-1",
        Some("graph.example.internal"),
        8182,
        1000L,
        cfg.emulator
      )
    )
    try
      assert(s3.serviceClientConfiguration().endpointOverride().isEmpty)
      assert(ddb.serviceClientConfiguration().endpointOverride().isEmpty)
      assert(vec.serviceClientConfiguration().endpointOverride().isEmpty)
      assert(sqs.serviceClientConfiguration().endpointOverride().isEmpty)
      assertEquals(
        nep.serviceClientConfiguration().endpointOverride().get,
        URI.create("https://graph.example.internal:8182")
      )
      assertEquals(ddb.serviceClientConfiguration().region().id(), "eu-west-1")
    finally Vector(s3, ddb, vec, sqs, nep).foreach(_.close())
  }

  test("adapters: emulator profile from the loader points every client at its override") {
    val trust = pemFile()
    val cfg = liveConfig(
      Map(
        "SCHOLARCHAIN_ENVIRONMENT" -> "emulator",
        "SCHOLARCHAIN_EMULATOR_S3_ENDPOINT" -> "http://localhost:4566",
        "SCHOLARCHAIN_EMULATOR_DYNAMODB_ENDPOINT" -> "http://localhost:8000",
        "SCHOLARCHAIN_EMULATOR_S3_VECTORS_ENDPOINT" -> "http://localhost:4567",
        "SCHOLARCHAIN_EMULATOR_NEPTUNE_ENDPOINT" -> "https://neptune:8182",
        "SCHOLARCHAIN_EMULATOR_SQS_ENDPOINT" -> "http://localhost:9324",
        "SCHOLARCHAIN_EMULATOR_TRUST_STORE_PATH" -> trust.toString
      )
    )
    assert(cfg.emulator.active)
    val s3 = ok(S3ObjectBackend.client(cfg.storage, cfg.emulator))
    val ddb = ok(LiveDynamoBackend.client(cfg.storage, cfg.emulator))
    val vec = ok(S3VectorsBackend.client(cfg.storage, cfg.emulator))
    val sqs = ok(SqsJobQueue.client(cfg))
    val nep = ok(SdkNeptuneDataClient.sdkClient("eu-west-1", None, 8182, 1000L, cfg.emulator))
    try
      assertEquals(
        s3.serviceClientConfiguration().endpointOverride().get,
        URI.create("http://localhost:4566")
      )
      assertEquals(
        ddb.serviceClientConfiguration().endpointOverride().get,
        URI.create("http://localhost:8000")
      )
      assertEquals(
        vec.serviceClientConfiguration().endpointOverride().get,
        URI.create("http://localhost:4567")
      )
      assertEquals(
        sqs.serviceClientConfiguration().endpointOverride().get,
        URI.create("http://localhost:9324")
      )
      assertEquals(
        nep.serviceClientConfiguration().endpointOverride().get,
        URI.create("https://neptune:8182")
      )
    finally Vector(s3, ddb, vec, sqs, nep).foreach(_.close())
    // The DynamoDB service stores build over the emulator client (no call is made here).
    val stores = ok(ServiceStores.aws(cfg))
    stores.close()
  }

  test("adapters: emulator profile with an unusable trust store or a missing override is refused") {
    val badTrust = tmp().resolve("absent-trust")
    val e = EmulatorConfig(true, emulator().endpoints, Some(badTrust.toString))
    val cfg = liveConfig(Map.empty)
    val refused = LiveDynamoBackend.client(cfg.storage, e).left.toOption.get
    assertEquals(refused.flatMap(_.envVar), Vector("SCHOLARCHAIN_EMULATOR_TRUST_STORE_PATH"))
    val noSqs = cfg.copy(emulator = emulator(sqs = false))
    assertEquals(
      SqsJobQueue.client(noSqs).left.toOption.get.flatMap(_.envVar),
      Vector("SCHOLARCHAIN_EMULATOR_SQS_ENDPOINT")
    )
  }

  test("Neptune: under the emulator profile the override replaces the Neptune endpoint setting") {
    val cfg = Fixtures.config
    val storage = cfg.storage.copy(targets = cfg.storage.targets.copy(region = Some("eu-west-1")))
    val store = scholarchain.storage.graph.NeptuneGraphStore.create(
      storage,
      scholarchain.storage.graph.GraphAccess.READ,
      emulator()
    )
    assert(store.isRight, store.left.toOption.toString)
    val refused = scholarchain.storage.graph.NeptuneGraphStore.create(
      storage,
      scholarchain.storage.graph.GraphAccess.READ,
      AwsClients.NoEmulator
    )
    assertEquals(
      refused.left.toOption.get.flatMap(_.envVar),
      Vector("SCHOLARCHAIN_NEPTUNE_ENDPOINT")
    )
  }
