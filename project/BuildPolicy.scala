import sbt._
import sbt.Keys._

// Build-wide policy values that are not library versions.
object BuildPolicy {

  // ---- Environment-variable input surface ---------------------------------------------------
  // This is the only environment variable the build definition reads.
  // Tests tagged with the MUnit tag `AwsLive` need live AWS. They are excluded from every test
  // run, including `sbt check`, unless this variable is set to exactly "1" when sbt starts.
  val AwsLiveTestsEnv = "SCHOLARCHAIN_AWS_LIVE_TESTS"
  val AwsLiveTag = "AwsLive"

  def awsLiveTestsEnabled: Boolean = sys.env.get(AwsLiveTestsEnv).contains("1")

  def awsLiveTestOptions: Seq[TestOption] =
    if (awsLiveTestsEnabled) Nil
    else Seq(Tests.Argument(TestFrameworks.MUnit, s"--exclude-tags=$AwsLiveTag"))

  // ---- Target platform pin (docs/agents.md section 5, decision 22) -------------------------
  // Target runtime: Amazon EMR release emr-spark-8.1.0, which provides Spark 4.1.x,
  // scala-library 2.13.17, Hadoop 3.4.x, and Java 17. verifyPlatformPin (PlatformPinGuard)
  // checks the resolved classpaths against these policy constants. They are policy, not library
  // versions: the pinned versions themselves live in project/Versions.scala (dependency-updater).
  // Changing them follows a human-ratified change of the target EMR release.
  val targetEmrRelease = "emr-spark-8.1.0"
  // Newest scala-library the target cluster provides (the ceiling for resolved scala-library).
  val clusterScalaLibraryCeiling = "2.13.17"
  // Required major.minor of every resolved Spark (org.apache.spark) artifact.
  val sparkMajorMinor = "4.1"
  // Required major.minor of every resolved Hadoop (org.apache.hadoop) artifact.
  val hadoopMajorMinor = "3.4"
  // Decision 22, Scala: Versions.scala3 must be a Scala 3.3.x LTS patch, written as a plain
  // MAJOR.MINOR.PATCH release (no RC or other suffix). This also rules out 3.4 to 3.7 and 3.8+.
  val scala3LtsMajorMinor = "3.3"
  // Decision 22, Spark and Hadoop: resolved artifacts must not exceed the versions the target
  // release provides. Ceilings as set by the human in Phase 3 repair 01 (finding m7).
  val sparkVersionCeiling = "4.1.1"
  val hadoopVersionCeiling = "3.4.2"

  // ---- Spark on Java 17 -------------------------------------------------------------------
  // JVM options for forked Spark tests on Java 17. They mirror the module options that Spark
  // 4.1.1 passes to its own JVMs (org.apache.spark.launcher.JavaModuleOptions), plus an explicit
  // --add-exports for sun.nio.ch. Spark's
  // -Dio.netty.handler.ssl.defaultEndpointVerificationAlgorithm=NONE is deliberately omitted: it
  // relaxes TLS hostname verification and is not a module-access option.
  val sparkJava17Options: Seq[String] = Seq(
    "-XX:+IgnoreUnrecognizedVMOptions",
    "--add-modules=jdk.incubator.vector",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.net=ALL-UNNAMED",
    "--add-opens=java.base/java.nio=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED",
    "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
    "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
    "--add-opens=java.base/jdk.internal.ref=ALL-UNNAMED",
    "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-opens=java.base/sun.nio.cs=ALL-UNNAMED",
    "--add-opens=java.base/sun.security.action=ALL-UNNAMED",
    "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED",
    "--add-opens=java.security.jgss/sun.security.krb5=ALL-UNNAMED",
    "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
    "--enable-native-access=ALL-UNNAMED",
    "-Djdk.reflect.useDirectMethodHandle=false",
    "-Dio.netty.tryReflectionSetAccessible=true",
    "-Dio.netty.allocator.type=pooled"
  )

  // Settings for projects whose tests start a local Spark session.
  val sparkTestSettings: Seq[Setting[_]] = Seq(
    Test / fork := true,
    Test / javaOptions ++= sparkJava17Options,
    Test / parallelExecution := false
  )
}
