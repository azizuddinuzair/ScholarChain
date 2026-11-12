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

  // Shaded Hadoop client (Hadoop Java API). Supplied by the EMR cluster at run time.
  val hadoopClientApi: ModuleID = "org.apache.hadoop" % "hadoop-client-api" % Versions.hadoop
  val hadoopClientRuntime: ModuleID =
    "org.apache.hadoop" % "hadoop-client-runtime" % Versions.hadoop

  // Spark is published for Scala 2.13 only; Scala 3 consumes the _2.13 artifacts.
  private def spark(name: String): ModuleID =
    ("org.apache.spark" %% name % Versions.spark).cross(CrossVersion.for3Use2_13)

  val sparkCore: ModuleID = spark("spark-core")
  val sparkSql: ModuleID = spark("spark-sql")

  // ---- Scoped groups -----------------------------------------------------------------------

  val testFramework: Seq[ModuleID] = Seq(munit % Test)

  val hadoopProvided: Seq[ModuleID] =
    Seq(hadoopClientApi, hadoopClientRuntime).map(_ % Provided)

  val sparkProvided: Seq[ModuleID] = Seq(sparkCore, sparkSql).map(_ % Provided)

  // Provided scope does not propagate across dependsOn, so the cross-module tests project
  // declares the cluster libraries explicitly on its Test classpath.
  val clusterOnTest: Seq[ModuleID] =
    Seq(sparkCore, sparkSql, hadoopClientApi, hadoopClientRuntime).map(_ % Test)

  val loggingRuntime: Seq[ModuleID] = Seq(logbackClassic % Runtime)

  // ---- Module wiring -----------------------------------------------------------------------

  val core: Seq[ModuleID] = Seq(upickle) ++ testFramework

  // Pure blocking-key and match-feature functions; no Hadoop, Spark, AWS, or LLM client here.
  val entityResolution: Seq[ModuleID] = testFramework

  // MapReduce jobs: Hadoop is Provided; no logging backend (the cluster supplies one).
  val hadoop: Seq[ModuleID] = hadoopProvided ++ testFramework

  // Spark analytics: Spark (and the Hadoop it brings) is Provided; no logging backend.
  val sparkAnalytics: Seq[ModuleID] = sparkProvided ++ testFramework

  val storage: Seq[ModuleID] = loggingRuntime ++ testFramework

  val rag: Seq[ModuleID] = loggingRuntime ++ testFramework

  val services: Seq[ModuleID] = loggingRuntime ++ testFramework

  val tests: Seq[ModuleID] = clusterOnTest ++ testFramework
}
