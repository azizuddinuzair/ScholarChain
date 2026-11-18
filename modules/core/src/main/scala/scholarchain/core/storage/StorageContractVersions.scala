package scholarchain.core.storage

/** Versions of the Phase 7 storage contracts. Each contract is frozen by tests in
  * `modules/core/src/test`; changing a header, column, type, key, attribute, key layout, or
  * metadata field needs a new version here and updated contract tests.
  *
  *   - `neptune-load-v1`: Neptune openCypher bulk-load CSV ([[NeptuneLoadContract]]).
  *   - `dynamodb-items-v1`: DynamoDB tables, keys, and items ([[DynamoContract]]).
  *   - `s3-layout-v1`: ordinary S3 key layout ([[S3Layout]]) and the local load-file layout
  *     ([[LoadFilesLayout]]).
  *   - `s3-vectors-metadata-v1`: S3 Vectors keys and metadata ([[VectorMetadataContract]]).
  *   - `name-key-v1`: the name normalization behind `Researcher.nameKeys`
  *     ([[scholarchain.core.ids.NameKey]]).
  */
object StorageContractVersions:
  val NeptuneLoad: String = "neptune-load-v1"
  val DynamoDbItems: String = "dynamodb-items-v1"
  val S3Layout: String = "s3-layout-v1"
  val S3VectorsMetadata: String = "s3-vectors-metadata-v1"
  val NameKey: String = scholarchain.core.ids.NameKey.Version

  /** Contract name -> version, as recorded in `load-files-manifest.json` (`contractVersions`). */
  val all: Map[String, String] = Map(
    "neptune-load" -> NeptuneLoad,
    "dynamodb-items" -> DynamoDbItems,
    "s3-layout" -> S3Layout,
    "s3-vectors-metadata" -> S3VectorsMetadata,
    "name-key" -> NameKey
  )
