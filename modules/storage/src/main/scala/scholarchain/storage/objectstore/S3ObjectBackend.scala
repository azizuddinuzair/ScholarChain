package scholarchain.storage.objectstore

import java.time.Duration

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException,
  SdkServiceException
}
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.{
  GetObjectRequest,
  HeadObjectRequest,
  ListObjectsV2Request,
  NoSuchKeyException,
  PutObjectRequest,
  S3Exception
}

import scholarchain.core.config.{ConfigError, LiveStore, StorageConfig}
import scholarchain.core.storage.{BucketRole, S3Location}
import scholarchain.storage.{Retrier, TransientStorageException}

/** Live S3 backend (AWS SDK for Java 2.x). Bucket names and the Region come only from configuration
  * ([[StorageConfig.targets]], environment-only). The SDK's own retries are off so that the
  * configured [[scholarchain.core.config.RetryPolicy]] is the only retry and every retry is
  * counted. Every call has the configured API call timeout. The backend never creates, deletes, or
  * reconfigures buckets, and never deletes objects.
  */
final class S3ObjectBackend private (client: S3Client, buckets: Map[BucketRole, String])
    extends ObjectBackend
    with AutoCloseable:

  private def bucket(role: BucketRole): String = buckets(role)

  private def classify[A](what: String)(op: => A): A =
    try op
    catch
      case e: SdkServiceException
          if e.statusCode == 429 || e.statusCode >= 500 || e.isThrottlingException ||
            e.statusCode == 409 =>
        throw TransientStorageException(s"S3 $what: transient ${e.statusCode}", e)
      case e @ (_: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException) =>
        throw TransientStorageException(s"S3 $what: timeout", e)
      case e: SdkClientException if e.retryable() =>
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

  /** Refuses to start (Left, naming each missing environment variable) unless the Region and all
    * four bucket names are configured. Credentials come from the default provider chain; none is
    * read or held here.
    */
  def create(config: StorageConfig): Either[Vector[ConfigError], S3ObjectBackend] =
    config.liveCheck(LiveStore.S3).map { _ =>
      val t = config.targets
      val client = S3Client
        .builder()
        .region(Region.of(t.region.get))
        .overrideConfiguration(
          ClientOverrideConfiguration
            .builder()
            .retryStrategy(AwsRetryStrategy.doNotRetry())
            .apiCallTimeout(Duration.ofMillis(config.apiCallTimeoutMs))
            .build()
        )
        .build()
      S3ObjectBackend(
        client,
        Map(
          BucketRole.RAW -> t.rawBucket.get,
          BucketRole.CURATED -> t.curatedBucket.get,
          BucketRole.GRAPH -> t.graphBucket.get,
          BucketRole.RAG -> t.ragBucket.get
        )
      )
    }

  /** The live object store: [[HashCheckedObjectStore]] over S3 with the configured retry policy. */
  def store(config: StorageConfig): Either[Vector[ConfigError], ObjectStore] =
    create(config).map(b => HashCheckedObjectStore(b, Retrier.system(config.retry)))
