package scholarchain.core.config

import scholarchain.core.model.TimeWindow

// Typed configuration. Every value comes from environment variables or versioned HOCON files
// (config/scholarchain.conf and files that include it); none is hardcoded in code.

final case class ApplicationConfig(environment: String, region: String)

final case class StorageConfig(
    rawBucket: String,
    curatedBucket: String,
    graphBucket: String,
    ragBucket: String
)

final case class NeptuneConfig(endpoint: String, port: Int, queryTimeoutMs: Long)

final case class DynamoDbConfig(metricsTable: String, evidenceTable: String)

final case class S3VectorsConfig(
    vectorBucket: String,
    researcherIndex: String,
    communityIndex: String,
    abstractIndex: String,
    pathIndex: String,
    topicInstitutionIndex: String
)

/** `researcherIdentityVersion` is the version in `sc:researcher:<version>:<hash>` IDs. */
final case class IdentityConfig(researcherIdentityVersion: String)

/** Entity-resolution thresholds. Invariant (checked at load):
  * `0 <= rejectThreshold <= llmBandMin <= llmBandMax <= acceptThreshold <= 1`.
  */
final case class EntityResolutionConfig(
    policyVersion: String,
    acceptThreshold: Double,
    rejectThreshold: Double,
    llmBandMin: Double,
    llmBandMax: Double
)

/** Graph windows and community and bridge algorithm parameters. */
final case class GraphConfig(
    policyVersion: String,
    windows: Vector[TimeWindow],
    maxRepresentativeWorkIds: Int,
    communityAlgorithm: String,
    communityMaxIterations: Int,
    bridgeAlgorithm: String,
    bridgeSampleSize: Int,
    bridgeRandomSeed: Long
)

final case class RetrievalConfig(
    graphLimit: Int,
    vectorLimit: Int,
    maxPathDepth: Int,
    contextTokenBudget: Int,
    fusionPolicyVersion: String
)

final case class ModelsConfig(
    embeddingModel: String,
    synthesisModel: String,
    verificationModel: String,
    adjudicationModel: String
)

final case class OperationsConfig(
    synchronousDeadlineMs: Long,
    maxWorkflowRetries: Int,
    maxConcurrentLlmCalls: Int
)

/** Secret references only: AWS Secrets Manager secret names or ARNs, never secret values. The
  * runtime fetches values from Secrets Manager; configuration never holds them.
  */
final case class SecretsConfig(apiAuthSecretId: Option[String])

final case class ScholarChainConfig(
    configVersion: String,
    application: ApplicationConfig,
    storage: StorageConfig,
    neptune: NeptuneConfig,
    dynamodb: DynamoDbConfig,
    s3Vectors: S3VectorsConfig,
    identity: IdentityConfig,
    entityResolution: EntityResolutionConfig,
    graph: GraphConfig,
    retrieval: RetrievalConfig,
    models: ModelsConfig,
    operations: OperationsConfig,
    secrets: SecretsConfig
)

/** A configuration problem. `message` names the path and, when one exists, the variable. */
final case class ConfigError(path: String, envVar: Option[String], message: String)
