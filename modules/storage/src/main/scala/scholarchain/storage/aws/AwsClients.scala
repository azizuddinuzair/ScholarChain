package scholarchain.storage.aws

import java.io.{ByteArrayInputStream, IOException}
import java.net.URI
import java.nio.file.{Files, Path, Paths}
import java.security.KeyStore
import java.security.cert.{CertificateFactory, X509Certificate}
import java.time.Duration
import java.util.ServiceLoader
import javax.net.ssl.{TrustManager, TrustManagerFactory}

import scala.jdk.CollectionConverters.*
import scala.util.Try

import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.builder.SdkSyncClientBuilder
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.http.{
  SdkHttpClient,
  SdkHttpConfigurationOption,
  SdkHttpService,
  TlsTrustManagersProvider
}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.utils.AttributeMap

import scholarchain.core.config.{AwsService, ConfigError, ConfigKey, ConfigKeys, EmulatorConfig}

/** How one AWS SDK client of a storage adapter is built: Region, optional endpoint override,
  * optional trust store, and the API call timeout. SDK retries are always off (the configured
  * [[scholarchain.core.config.RetryPolicy]] is the only retry).
  *
  * @param endpoint
  *   the emulator endpoint when the emulator profile is active; otherwise the adapter's own
  *   endpoint (only Neptune has one: `https://<neptune endpoint>:<port>`), or None for the SDK's
  *   default AWS endpoint.
  * @param trustStore
  *   the emulator trust store; only ever set while the emulator profile is active.
  */
final case class AwsClientSettings(
    service: AwsService,
    region: String,
    endpoint: Option[URI],
    trustStore: Option[Path],
    apiCallTimeoutMs: Long,
    emulator: Boolean
)

/** Emulator-aware construction of the storage adapters' AWS SDK clients (Phase 10 step 3).
  *
  * Rules:
  *   - Emulator profile inactive (every environment except `emulator`): no endpoint override other
  *     than the adapter's own (Neptune), no trust store, exactly the pre-Phase-10 clients.
  *   - Emulator profile active: the service's endpoint override is REQUIRED. A missing override is
  *     refused (Left, naming the environment variable), so an emulator run can never fall through
  *     to a real AWS endpoint. A configured trust store is loaded and handed to the SDK's HTTP
  *     client; an unreadable trust store, or one with no trusted certificate, is refused.
  *
  * Nothing here creates, deletes, or reconfigures a cloud resource, and no network call is made
  * while a client is built.
  */
object AwsClients:

  /** The configuration key of the emulator endpoint override of `service`. */
  def endpointKey(service: AwsService): ConfigKey = service match
    case AwsService.S3         => ConfigKeys.EmulatorS3Endpoint
    case AwsService.DYNAMODB   => ConfigKeys.EmulatorDynamoDbEndpoint
    case AwsService.S3_VECTORS => ConfigKeys.EmulatorS3VectorsEndpoint
    case AwsService.NEPTUNE    => ConfigKeys.EmulatorNeptuneEndpoint
    case AwsService.SQS        => ConfigKeys.EmulatorSqsEndpoint

  /** An inactive emulator profile (tests and tools that never use the emulator). */
  val NoEmulator: EmulatorConfig =
    EmulatorConfig(
      false,
      scholarchain.core.config.EmulatorEndpoints(None, None, None, None, None),
      None
    )

  private def parseEndpoint(service: AwsService, raw: String): Either[ConfigError, URI] =
    val key = endpointKey(service)
    Try(URI.create(raw.trim)).toOption
      .filter(u =>
        (u.getScheme == "http" || u.getScheme == "https") && u.getHost != null &&
          u.getUserInfo == null && u.getQuery == null && u.getFragment == null
      )
      .toRight(
        ConfigError(
          key.path,
          key.envVar,
          s"The emulator endpoint '${key.path}' must be an http or https URL with a host."
        )
      )

  /** The client settings of `service`.
    *
    * @param ownEndpoint
    *   the adapter's endpoint outside the emulator profile (Neptune only).
    */
  def settings(
      service: AwsService,
      region: String,
      apiCallTimeoutMs: Long,
      emulator: EmulatorConfig,
      ownEndpoint: Option[URI] = None
  ): Either[ConfigError, AwsClientSettings] =
    if !emulator.active then
      Right(AwsClientSettings(service, region, ownEndpoint, None, apiCallTimeoutMs, false))
    else
      val key = endpointKey(service)
      emulator.endpointFor(service) match
        case None =>
          Left(
            ConfigError(
              key.path,
              key.envVar,
              s"The emulator profile is active but '${key.path}' is not set: the $service " +
                s"adapter refuses to start rather than reach a real AWS endpoint. Set " +
                s"environment variable ${key.envVar.getOrElse("(none)")}."
            )
          )
        case Some(raw) =>
          parseEndpoint(service, raw).map(uri =>
            AwsClientSettings(
              service,
              region,
              Some(uri),
              emulator.activeTrustStorePath.map(p => Paths.get(p)),
              apiCallTimeoutMs,
              true
            )
          )

  /** Trust managers from a trust store file: a JKS or PKCS12 key store read without a password
    * (trusted-certificate entries only), or a PEM or DER file of X.509 certificates. Refused when
    * the file is unreadable or holds no certificate. Errors name the configuration key, never file
    * contents.
    */
  def trustManagers(path: Path): Either[String, Array[TrustManager]] =
    val key = ConfigKeys.EmulatorTrustStorePath
    def fail(why: String) = Left(s"The emulator trust store ('${key.path}') $why.")
    if !Files.isRegularFile(path) then fail("is not a readable file")
    else
      val fromKeyStore: Option[KeyStore] =
        Try(KeyStore.getInstance(path.toFile, null: Array[Char])).toOption
      val store: Either[String, KeyStore] = fromKeyStore match
        case Some(ks) => Right(ks)
        case None     =>
          try
            val certs = CertificateFactory
              .getInstance("X.509")
              .generateCertificates(ByteArrayInputStream(Files.readAllBytes(path)))
              .asScala
              .collect { case c: X509Certificate => c }
              .toVector
            val ks = KeyStore.getInstance(KeyStore.getDefaultType)
            ks.load(null, null)
            certs.zipWithIndex.foreach((c, i) => ks.setCertificateEntry(s"emulator-$i", c))
            Right(ks)
          catch
            case _: IOException | _: java.security.GeneralSecurityException =>
              Left(s"The emulator trust store ('${key.path}') is neither a key store nor X.509.")
      store.flatMap { ks =>
        val trusted = ks.aliases.asScala.count(ks.isCertificateEntry)
        if trusted == 0 then
          fail(
            "holds no readable trusted certificate (a password-protected PKCS12 store hides " +
              "its certificates; use a PEM file or a store created without certificate protection)"
          )
        else
          try
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
            tmf.init(ks)
            Right(tmf.getTrustManagers)
          catch case _: java.security.GeneralSecurityException => fail("cannot be used")
      }

  /** The synchronous HTTP client implementation on the classpath (the one the SDK would pick: the
    * `software.amazon.awssdk.http.service.impl` system property when set, else the first by class
    * name, so the choice is deterministic).
    */
  def httpService(): Either[String, SdkHttpService] =
    val found = ServiceLoader.load(classOf[SdkHttpService]).iterator.asScala.toVector
    val named = Option(System.getProperty("software.amazon.awssdk.http.service.impl"))
    named
      .flatMap(n => found.find(_.getClass.getName == n))
      .orElse(found.sortBy(_.getClass.getName).headOption)
      .toRight("no AWS SDK synchronous HTTP client implementation is on the classpath")

  /** An HTTP client builder that adds the trust managers to whatever defaults the SDK passes in.
    * The SDK client owns (and closes) the HTTP client it builds from this builder.
    */
  final class TrustStoreHttpClientBuilder(service: SdkHttpService, managers: Array[TrustManager])
      extends SdkHttpClient.Builder[TrustStoreHttpClientBuilder]:
    val provider: TlsTrustManagersProvider = () => managers.clone()
    override def buildWithDefaults(defaults: AttributeMap): SdkHttpClient =
      service
        .createHttpClientBuilder()
        .buildWithDefaults(
          AttributeMap
            .builder()
            .put(SdkHttpConfigurationOption.TLS_TRUST_MANAGERS_PROVIDER, provider)
            .build()
            .merge(defaults)
        )

  /** The HTTP client builder for `s`: None without a trust store (the SDK default client). */
  def httpClientBuilder(
      s: AwsClientSettings,
      service: => Either[String, SdkHttpService] = httpService()
  ): Either[String, Option[TrustStoreHttpClientBuilder]] =
    s.trustStore match
      case None       => Right(None)
      case Some(path) =>
        for
          tms <- trustManagers(path)
          svc <- service
        yield Some(TrustStoreHttpClientBuilder(svc, tms))

  /** The override configuration every adapter client uses: no SDK retries, the API call timeout. */
  def overrideConfiguration(apiCallTimeoutMs: Long): ClientOverrideConfiguration =
    ClientOverrideConfiguration
      .builder()
      .retryStrategy(AwsRetryStrategy.doNotRetry())
      .apiCallTimeout(Duration.ofMillis(apiCallTimeoutMs))
      .build()

  /** Applies `s` to an SDK client builder: Region, endpoint override, override configuration, and
    * the trust-store HTTP client builder when one is configured.
    */
  def configure[B <: AwsClientBuilder[B, C] & SdkSyncClientBuilder[B, C], C](
      builder: B,
      s: AwsClientSettings
  ): Either[String, B] =
    httpClientBuilder(s).map { http =>
      builder.region(Region.of(s.region))
      s.endpoint.foreach(builder.endpointOverride)
      builder.overrideConfiguration(overrideConfiguration(s.apiCallTimeoutMs))
      http.foreach(h => builder.httpClientBuilder(h))
      builder
    }

  /** [[settings]] then [[configure]], with every failure as a [[ConfigError]]. */
  def build[B <: AwsClientBuilder[B, C] & SdkSyncClientBuilder[B, C], C, R](
      builder: B,
      service: AwsService,
      region: String,
      apiCallTimeoutMs: Long,
      emulator: EmulatorConfig,
      ownEndpoint: Option[URI] = None
  )(finish: B => R): Either[Vector[ConfigError], R] =
    settings(service, region, apiCallTimeoutMs, emulator, ownEndpoint).left
      .map(Vector(_))
      .flatMap(s =>
        configure(builder, s).left.map { e =>
          val k = ConfigKeys.EmulatorTrustStorePath
          Vector(ConfigError(k.path, k.envVar, e))
        }
      )
      .map(finish)
