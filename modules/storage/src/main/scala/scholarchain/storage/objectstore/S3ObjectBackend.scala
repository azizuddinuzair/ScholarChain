package scholarchain.storage.objectstore

import java.io.{IOException, UncheckedIOException}

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException,
  SdkServiceException
}
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.{
  GetObjectRequest,
  HeadObjectRequest,
  ListObjectsV2Request,
  NoSuchKeyException,
  PutObjectRequest,
  S3Exception
}

import scholarchain.core.config.{
  AwsService,
  ConfigError,
  EmulatorConfig,
  LiveStore,
  RetryPolicy,
  StorageConfig
}
import scholarchain.core.storage.{BucketRole, S3Location}
import scholarchain.storage.{Retrier, TransientStorageException}
import scholarchain.storage.aws.AwsClients

/** Live S3 backend (AWS SDK for Java 2.x). Bucket names and the Region come only from configuration
  * ([[StorageConfig.targets]], environment-only). The SDK's own retries are off so that the
  * configured [[scholarchain.core.config.RetryPolicy]] is the only retry and every retry is
  * counted. Every call has the configured API call timeout. The backend never creates, deletes, or
  * reconfigures buckets, and never deletes objects.
  */
final class S3ObjectBackend private (client: S3Client, buckets: Map[BucketRole, String])
    extends ObjectBackend
    with AutoCloseable:

  private def bucket(role: BucketRole): String =
    buckets.getOrElse(
      role,
      throw IllegalArgumentException(s"no bucket is configured for role $role in this backend")
    )

  private def classify[A](what: String)(op: => A): A =
    try op
    catch
      case e: SdkServiceException
          if e.statusCode == 429 || e.statusCode >= 500 || e.isThrottlingException ||
            e.statusCode == 409 =>
        throw TransientStorageException(s"S3 $what: transient ${e.statusCode}", e)
      case e @ (_: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException) =>
        throw TransientStorageException(s"S3 $what: timeout", e)
      case e: SdkClientException if S3ObjectBackend.transientClientFailure(e) =>
        throw TransientStorageException(s"S3 $what: client failure", e)

  private def notFound(e: S3Exception): Boolean = e.statusCode == 404

  def head(location: S3Location): Option[(Long, Map[String, String])] = classify("HeadObject") {
    try
      val r = client.headObject(
        HeadObjectRequest.builder().bucket(bucket(location.role)).key(location.key).build()
      )
      Some((r.contentLength().longValue, r.metadata().asScala.toMap))
    catch
      case _: NoSuchKeyException         => None
      case e: S3Exception if notFound(e) => None
  }

  def putIfAbsent(
      location: S3Location,
      bytes: Array[Byte],
      metadata: Map[String, String],
      sha256Base64: String
  ): Boolean = classify("PutObject") {
    try
      client.putObject(
        PutObjectRequest
          .builder()
          .bucket(bucket(location.role))
          .key(location.key)
          .ifNoneMatch("*")
          .checksumSHA256(sha256Base64)
          .metadata(metadata.asJava)
          .contentLength(bytes.length.toLong)
          .build(),
        RequestBody.fromBytes(bytes)
      )
      true
    catch case e: S3Exception if e.statusCode == 412 => false
  }

  def get(location: S3Location): Option[(Array[Byte], Map[String, String])] =
    classify("GetObject") {
      try
        val r = client.getObjectAsBytes(
          GetObjectRequest.builder().bucket(bucket(location.role)).key(location.key).build()
        )
        Some((r.asByteArray(), r.response().metadata().asScala.toMap))
      catch
        case _: NoSuchKeyException         => None
        case e: S3Exception if notFound(e) => None
    }

  def list(prefix: S3Location, maxKeys: Int): Vector[ObjectInfo] = classify("ListObjectsV2") {
    val out = Vector.newBuilder[ObjectInfo]
    var count = 0
    var token: Option[String] = None
    var more = true
    while more && count < maxKeys do
      val b = ListObjectsV2Request
        .builder()
        .bucket(bucket(prefix.role))
        .prefix(prefix.key)
        .maxKeys(math.min(1000, maxKeys - count))
      token.foreach(b.continuationToken)
      val r = client.listObjectsV2(b.build())
      r.contents().asScala.foreach { o =>
        if count < maxKeys then
          out += ObjectInfo(S3Location(prefix.role, o.key()), o.size().longValue)
          count += 1
      }
      token = Option(r.nextContinuationToken())
      more = r.isTruncated() && token.isDefined
    out.result()
  }

  def close(): Unit = client.close()

object S3ObjectBackend:

  /** Whether a client-side SDK failure is transient: the SDK marks it retryable, or an I/O failure
    * caused it (a closed or reset socket, a broken pipe, a read timeout). `SdkClientException`
    * itself never reports `retryable()`, so without the cause check a lost connection on a large
    * put was permanent. Every S3 call of this backend is idempotent (reads and a create-only
    * conditional put: a put that reached S3 before the connection broke is retried as a failed
    * precondition and then compared by SHA-256), so retrying these is safe.
    */
  def transientClientFailure(e: SdkClientException): Boolean =
    e.retryable() ||
      Iterator
        .iterate[Throwable](e.getCause)(_.getCause)
        .takeWhile(_ != null)
        .take(16)
        .exists {
          case _: IOException | _: UncheckedIOException => true
          case _                                        => false
        }

  /** A live object store over the RAG bucket only (the subset uploader's target): the bucket and
    * Region are given (from the uploader's arguments), SDK retries are off, the API call timeout
    * and retry policy come from configuration, and the emulator profile is honored as in
    * [[client]]. Any other bucket role is refused by the backend. Builds the client only (no
    * network call); credentials come from the default provider chain, none is read or held here.
    */
  def ragStore(
      bucket: String,
      region: String,
      apiCallTimeoutMs: Long,
      retry: RetryPolicy,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], (ObjectStore, AutoCloseable)] =
    AwsClients
      .build(S3Client.builder(), AwsService.S3, region, apiCallTimeoutMs, emulator) { b =>
        if emulator.active then b.forcePathStyle(true)
        b.build()
      }
      .map { c =>
        val backend = S3ObjectBackend(c, Map(BucketRole.RAG -> bucket))
        (HashCheckedObjectStore(backend, Retrier.system(retry)), backend)
      }

  /** The S3 client of the live backend (no network call): Region, SDK retries off, the API call
    * timeout, and, under the emulator profile, the S3 endpoint override with path-style access and
    * the emulator trust store ([[AwsClients]]). Refused like [[create]].
    */
  def client(
      config: StorageConfig,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], S3Client] =
    config.liveCheck(LiveStore.S3).flatMap { _ =>
      AwsClients.build(
        S3Client.builder(),
        AwsService.S3,
        config.targets.region.get,
        config.apiCallTimeoutMs,
        emulator
      ) { b =>
        // Emulators serve buckets by path, not by virtual host.
        if emulator.active then b.forcePathStyle(true)
        b.build()
      }
    }

  /** Refuses to start (Left, naming each missing environment variable) unless the Region and all
    * four bucket names are configured, and, under the emulator profile, the S3 endpoint override.
    * Credentials come from the default provider chain; none is read or held here.
    */
  def create(
      config: StorageConfig,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], S3ObjectBackend] =
    client(config, emulator).map { c =>
      val t = config.targets
      S3ObjectBackend(
        c,
        Map(
          BucketRole.RAW -> t.rawBucket.get,
          BucketRole.CURATED -> t.curatedBucket.get,
          BucketRole.GRAPH -> t.graphBucket.get,
          BucketRole.RAG -> t.ragBucket.get
        )
      )
    }

  /** The live object store: [[HashCheckedObjectStore]] over S3 with the configured retry policy. */
  def store(
      config: StorageConfig,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], ObjectStore] =
    create(config, emulator).map(b => HashCheckedObjectStore(b, Retrier.system(config.retry)))
