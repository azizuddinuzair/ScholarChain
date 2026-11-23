package scholarchain.storage.vector

import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException,
  SdkServiceException
}
import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.s3vectors.model.{
  GetIndexRequest,
  GetVectorsRequest,
  NotFoundException,
  PutInputVector,
  PutVectorsRequest,
  QueryVectorsRequest,
  VectorData
}

import scholarchain.core.config.{AwsService, ConfigError, EmulatorConfig, LiveStore, StorageConfig}
import scholarchain.storage.{Retrier, TransientStorageException}
import scholarchain.storage.aws.AwsClients

/** Live S3 Vectors backend (AWS SDK for Java 2.x). The vector bucket and the Region come only from
  * configuration (environment-only). The SDK's own retries are off, so the configured retry policy
  * is the only retry; every call has the configured API call timeout. The backend never creates,
  * deletes, or reconfigures vector buckets or indexes and never deletes vectors. Index dimensions
  * are read with GetIndex and cached.
  */
final class S3VectorsBackend private (client: S3VectorsClient, vectorBucket: String)
    extends VectorBackend
    with AutoCloseable:

  private val dimensions = TrieMap.empty[String, Int]

  private def classify[A](what: String)(op: => A): A =
    try op
    catch
      case e: SdkServiceException
          if e.statusCode == 429 || e.statusCode >= 500 || e.isThrottlingException =>
        throw TransientStorageException(s"S3 Vectors $what: transient ${e.statusCode}", e)
      case e @ (_: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException) =>
        throw TransientStorageException(s"S3 Vectors $what: timeout", e)
      case e: SdkClientException if e.retryable() =>
        throw TransientStorageException(s"S3 Vectors $what: client failure", e)

  def dimension(index: String): Option[Int] =
    dimensions.get(index).orElse {
      classify("GetIndex") {
        try
          val i = client
            .getIndex(
              GetIndexRequest.builder().vectorBucketName(vectorBucket).indexName(index).build()
            )
            .index()
          val d = Option(i).flatMap(x => Option(x.dimension())).map(_.intValue)
          d.foreach(dimensions.put(index, _))
          d
        catch case _: NotFoundException => None
      }
    }

  private def metadataDoc(m: Map[String, String]): Document =
    val out = new java.util.LinkedHashMap[String, Document]()
    m.toVector.sortBy(_._1).foreach((k, v) => out.put(k, Document.fromString(v)))
    Document.fromMap(out)

  private def metadataMap(d: Document): Map[String, String] =
    if d == null || !d.isMap then Map.empty
    else
      d.asMap.asScala.toMap.collect {
        case (k, v) if v != null && v.isString => k -> v.asString
        case (k, v) if v != null && !v.isNull  => k -> v.toString
      }

  private def floats(v: Vector[Float]): VectorData =
    VectorData.builder().float32(v.map(java.lang.Float.valueOf).asJava).build()

  private def data(d: VectorData): Vector[Float] =
    Option(d)
      .filter(_.hasFloat32)
      .map(_.float32.asScala.map(_.floatValue).toVector)
      .getOrElse(Vector.empty)

  def get(index: String, keys: Vector[String]): Vector[RawVector] =
    if keys.isEmpty then Vector.empty
    else
      classify("GetVectors") {
        client
          .getVectors(
            GetVectorsRequest
              .builder()
              .vectorBucketName(vectorBucket)
              .indexName(index)
              .keys(keys.asJava)
              .returnData(true)
              .returnMetadata(true)
              .build()
          )
          .vectors()
          .asScala
          .toVector
          .map(v => RawVector(v.key(), data(v.data()), metadataMap(v.metadata())))
      }

  override def getMetadata(
      index: String,
      keys: Vector[String]
  ): Vector[(String, Map[String, String])] =
    if keys.isEmpty then Vector.empty
    else
      classify("GetVectors") {
        client
          .getVectors(
            GetVectorsRequest
              .builder()
              .vectorBucketName(vectorBucket)
              .indexName(index)
              .keys(keys.asJava)
              .returnData(false)
              .returnMetadata(true)
              .build()
          )
          .vectors()
          .asScala
          .toVector
          .map(v => v.key() -> metadataMap(v.metadata()))
      }

  def put(index: String, vectors: Vector[RawVector]): Unit =
    if vectors.nonEmpty then
      classify("PutVectors") {
        client.putVectors(
          PutVectorsRequest
            .builder()
            .vectorBucketName(vectorBucket)
            .indexName(index)
            .vectors(
              vectors
                .map(v =>
                  PutInputVector
                    .builder()
                    .key(v.key)
                    .data(floats(v.data))
                    .metadata(metadataDoc(v.metadata))
                    .build()
                )
                .asJava
            )
            .build()
        )
        ()
      }

  def query(
      index: String,
      vector: Vector[Float],
      topK: Int,
      filter: Map[String, String]
  ): Vector[(RawVector, Double)] = classify("QueryVectors") {
    val b = QueryVectorsRequest
      .builder()
      .vectorBucketName(vectorBucket)
      .indexName(index)
      .topK(topK)
      .queryVector(floats(vector))
      .returnMetadata(true)
      .returnDistance(true)
    S3VectorsBackend.filterDocument(filter).foreach(b.filter)
    client
      .queryVectors(b.build())
      .vectors()
      .asScala
      .toVector
      .map(v =>
        (
          RawVector(v.key(), Vector.empty, metadataMap(v.metadata())),
          Option(v.distance()).fold(Double.NaN)(_.doubleValue)
        )
      )
  }

  def close(): Unit = client.close()

object S3VectorsBackend:
  /** The S3 Vectors metadata filter of an equality filter: `{k: {"$eq": v}}` for one key,
    * `{"$and": [...]}` for several (keys sorted); None when empty. Values are document values,
    * never query text.
    */
  def filterDocument(filter: Map[String, String]): Option[Document] =
    def eq(k: String, v: String): Document =
      val inner = new java.util.LinkedHashMap[String, Document]()
      inner.put("$eq", Document.fromString(v))
      val outer = new java.util.LinkedHashMap[String, Document]()
      outer.put(k, Document.fromMap(inner))
      Document.fromMap(outer)
    filter.toVector.sortBy(_._1) match
      case Vector()       => None
      case Vector((k, v)) => Some(eq(k, v))
      case many           =>
        val and = new java.util.LinkedHashMap[String, Document]()
        and.put("$and", Document.fromList(many.map((k, v) => eq(k, v)).asJava))
        Some(Document.fromMap(and))

  /** Refuses to start (Left, naming each missing environment variable) unless the Region and the
    * vector bucket are configured. No client is built before the check passes.
    */
  def create(
      config: StorageConfig,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], S3VectorsBackend] =
    client(config, emulator).map(c => S3VectorsBackend(c, config.targets.vectorBucket.get))

  /** The S3 Vectors client (no network call): Region, SDK retries off, the API call timeout, and,
    * under the emulator profile, the S3 Vectors endpoint override and trust store ([[AwsClients]]).
    * Refused like [[create]].
    */
  def client(
      config: StorageConfig,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], S3VectorsClient] =
    config.liveCheck(LiveStore.S3_VECTORS).flatMap { _ =>
      AwsClients.build(
        S3VectorsClient.builder(),
        AwsService.S3_VECTORS,
        config.targets.region.get,
        config.apiCallTimeoutMs,
        emulator
      )(_.build())
    }

  /** The live vector store: [[CheckedVectorStore]] over S3 Vectors with the configured indexes,
    * batch size, top-K bound, and retry policy.
    */
  def store(
      config: StorageConfig,
      emulator: EmulatorConfig
  ): Either[Vector[ConfigError], CheckedVectorStore] =
    create(config, emulator).map(b =>
      CheckedVectorStore(
        b,
        Retrier.system(config.retry),
        config.s3Vectors.indexes.all.toSet,
        config.s3Vectors.batchSize,
        config.s3Vectors.maxTopK
      )
    )
