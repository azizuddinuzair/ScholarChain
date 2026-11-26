package scholarchain.core.storage

/** Versions of the Phase 7 storage contracts. Each contract is frozen by tests in
  * `modules/core/src/test`; changing a header, column, type, key, attribute, key layout, or
  * metadata field needs a new version here and updated contract tests.
  *
  *   - `neptune-load-v2`: Neptune openCypher bulk-load CSV ([[NeptuneLoadContract]]). v1 typed
  *     `Researcher.nameKeys` as `String[]`, which the openCypher loader rejects; v2 stores it as a
  *     `;`-delimited `String` (Phase 14 window repair 05). v1 load files and manifests are no
  *     longer accepted ([[LoadFilesManifest.validate]] requires the current version).
  *   - `dynamodb-items-v1`: DynamoDB tables, keys, and items ([[DynamoContract]]).
  *   - `s3-layout-v1`: ordinary S3 key layout ([[S3Layout]]) and the local load-file layout
  *     ([[LoadFilesLayout]]).
  *   - `s3-vectors-metadata-v1`: S3 Vectors keys and metadata ([[VectorMetadataContract]]).
  *   - `name-key-v1`: the name normalization behind `Researcher.nameKeys`
  *     ([[scholarchain.core.ids.NameKey]]).
  *   - Phase 9: `s3-vectors-metadata-v2` ([[VectorMetadataV2Contract]]) and
  *     `dynamodb-query-audit-v1` ([[QueryAuditContract]]), both outside [[all]].
  */
object StorageContractVersions:
  val NeptuneLoad: String = "neptune-load-v2"
  val DynamoDbItems: String = "dynamodb-items-v1"
  val S3Layout: String = "s3-layout-v1"
  val S3VectorsMetadata: String = "s3-vectors-metadata-v1"
  val NameKey: String = scholarchain.core.ids.NameKey.Version

  /** Phase 9: vector metadata with a text object key instead of an S3 URI
    * ([[VectorMetadataV2Contract]]). Deliberately not in [[all]]: `all` is the contract set
    * recorded in load-file manifests, and vector metadata is not part of the load files. v1 stays
    * readable. (Its only change since Phase 7 is `neptune-load-v2`, window repair 05.)
    */
  val S3VectorsMetadataV2: String = "s3-vectors-metadata-v2"

  /** Phase 9 (pre-emptive routing before step 4b): the query-audit items stored in the QuerySession
    * and EvidenceBundle tables ([[QueryAuditContract]]): the query-audit record (query-audit-v4
    * since Phase 9 repair 05; same item layout) and the query-evidence-bundle-v1 bundle. A separate
    * contract beside `dynamodb-items-v1`, whose five item types and their readers stay unchanged.
    * Deliberately not in [[all]], for the same reason as [[S3VectorsMetadataV2]]: Phase 7 load
    * files do not contain these items.
    */
  val DynamoDbQueryAudit: String = "dynamodb-query-audit-v1"

  /** Contract name -> version, as recorded in `load-files-manifest.json` (`contractVersions`). */
  val all: Map[String, String] = Map(
    "neptune-load" -> NeptuneLoad,
    "dynamodb-items" -> DynamoDbItems,
    "s3-layout" -> S3Layout,
    "s3-vectors-metadata" -> S3VectorsMetadata,
    "name-key" -> NameKey
  )
