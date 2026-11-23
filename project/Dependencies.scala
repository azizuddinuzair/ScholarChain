import sbt._

// Library coordinates and per-module wiring (docs/agents.md section 5, decision 1).
// Owned by build-engineer. Every version comes from project/Versions.scala; this file never
// contains a version literal.
object Dependencies {

  // ---- Coordinates -------------------------------------------------------------------------

  // The single JSON library.
  val upickle: ModuleID = "com.lihaoyi" %% "upickle" % Versions.upickle

  // The single test framework.
  val munit: ModuleID = "org.scalameta" %% "munit" % Versions.munit

  // Logging implementation for runtime projects.
  val logbackClassic: ModuleID = "ch.qos.logback" % "logback-classic" % Versions.logback

  // Typesafe Config (HOCON configuration with environment-variable overrides; Phase 3 human
  // decision). Wired into core in Compile scope as typesafeConfig(Versions.typesafeConfig).
  // No version literal here.
  def typesafeConfig(version: String): ModuleID = "com.typesafe" % "config" % version

  // Shaded Hadoop client (Hadoop Java API). Supplied by the EMR cluster at run time.
  val hadoopClientApi: ModuleID = "org.apache.hadoop" % "hadoop-client-api" % Versions.hadoop
  val hadoopClientRuntime: ModuleID =
    "org.apache.hadoop" % "hadoop-client-runtime" % Versions.hadoop

  // Spark is published for Scala 2.13 only; Scala 3 consumes the _2.13 artifacts.
  private def spark(name: String): ModuleID =
    ("org.apache.spark" %% name % Versions.spark).cross(CrossVersion.for3Use2_13)

  val sparkCore: ModuleID = spark("spark-core")
  val sparkSql: ModuleID = spark("spark-sql")

  // AWS SDK for Java 2.x service clients (plain Java artifacts), all under one version key
  // (Phase 7 step 3). Wired into storage only; no batch project may depend on storage, and
  // verifyHadoopClasspath fails if any software.amazon artifact reaches entityResolution or
  // hadoop.
  private def awsSdkV2(name: String): ModuleID =
    "software.amazon.awssdk" % name % Versions.awsSdkV2

  val awsS3: ModuleID = awsSdkV2("s3")
  val awsDynamoDb: ModuleID = awsSdkV2("dynamodb")
  val awsNeptuneData: ModuleID = awsSdkV2("neptunedata")
  val awsS3Vectors: ModuleID = awsSdkV2("s3vectors")
  // Amazon SQS client for the job queue adapter (Phase 10 step 2). Same version key; storage only.
  val awsSqs: ModuleID = awsSdkV2("sqs")

  // Amazon Bedrock Runtime (Converse API) client, Phase 9 step 2. Same version key as the other
  // AWS SDK v2 clients. Wired into rag only (switches.llmProvider = bedrock); rag is a runtime
  // project that no batch project depends on, and verifyHadoopClasspath forbids it on hadoop.
  val awsBedrockRuntime: ModuleID = awsSdkV2("bedrockruntime")

  // ---- Scoped groups -----------------------------------------------------------------------

  // Decision 22, Test configuration only (Phase 3 repair 01, m8). munit 1.3.6 and munit-diff
  // 1.3.6 depend on scala3-library_3 3.3.8 (which brings scala-library 2.13.18); unexcluded, that
  // evicts the compiler pin (Versions.scala3) on every Test classpath. The exclusion applies to
  // this Test-scoped edge only, so Test classpaths get scala3-library_3 from scalaVersion, and a
  // Compile or Runtime library that pulls a different scala3-library_3 is not corrected: it
  // fails verifyPlatformPin.
  val testFramework: Seq[ModuleID] =
    Seq((munit % Test).exclude("org.scala-lang", "scala3-library_3"))

  val hadoopProvided: Seq[ModuleID] =
    Seq(hadoopClientApi, hadoopClientRuntime).map(_ % Provided)

  val sparkProvided: Seq[ModuleID] = Seq(sparkCore, sparkSql).map(_ % Provided)

  // Provided scope does not propagate across dependsOn, so the cross-module tests project
  // declares the cluster libraries explicitly on its Test classpath.
  val clusterOnTest: Seq[ModuleID] =
    Seq(sparkCore, sparkSql, hadoopClientApi, hadoopClientRuntime).map(_ % Test)

  val loggingRuntime: Seq[ModuleID] = Seq(logbackClassic % Runtime)

  // Compile scope (sbt's default). storage only.
  val awsStorageClients: Seq[ModuleID] =
    Seq(awsS3, awsDynamoDb, awsNeptuneData, awsS3Vectors, awsSqs)

  // ---- Module wiring -----------------------------------------------------------------------

  val core: Seq[ModuleID] = Seq(upickle, typesafeConfig(Versions.typesafeConfig)) ++ testFramework

  // Pure blocking-key and match-feature functions; no Hadoop, Spark, AWS, or LLM client here.
  val entityResolution: Seq[ModuleID] = testFramework

  // LLM adjudication adapters, cache store, and batch runner (decision 23). No new library: the
  // LLM network client is the JDK java.net.http client, and JSON is the single JSON library.
  val entityResolutionLlm: Seq[ModuleID] = Seq(upickle) ++ testFramework

  // MapReduce jobs: Hadoop is Provided; no logging backend (the cluster supplies one).
  val hadoop: Seq[ModuleID] = hadoopProvided ++ testFramework

  // Spark analytics: Spark (and the Hadoop it brings) is Provided; no logging backend.
  val sparkAnalytics: Seq[ModuleID] = sparkProvided ++ testFramework

  // Storage adapters (Phase 7): S3, DynamoDB, Neptune (neptunedata), and S3 Vectors clients;
  // SQS for the job queue (Phase 10).
  val storage: Seq[ModuleID] = awsStorageClients ++ loggingRuntime ++ testFramework

  // Runtime agents (Phase 9): the Bedrock Runtime client is the only library added for rag.
  val rag: Seq[ModuleID] = Seq(awsBedrockRuntime) ++ loggingRuntime ++ testFramework

  val services: Seq[ModuleID] = loggingRuntime ++ testFramework

  val tests: Seq[ModuleID] = clusterOnTest ++ testFramework
}
