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
