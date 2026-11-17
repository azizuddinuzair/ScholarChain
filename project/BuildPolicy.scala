import sbt._
import sbt.Keys._

// Build-wide policy values that are not library versions.
object BuildPolicy {

  // ---- Environment-variable input surface ---------------------------------------------------
  // These are the only environment variables the build definition reads. Both are read once,
  // when sbt loads the build.
  //
  // 1. SCHOLARCHAIN_AWS_LIVE_TESTS: tests tagged with the MUnit tag `AwsLive` need live AWS. They
  //    are excluded from every test run, including `sbt check`, unless this variable is set to
  //    exactly "1" when sbt starts.
  // 2. SCHOLARCHAIN_SPARK_DRIVER_MEMORY: maximum heap (-Xmx) of the forked JVM that
  //    `sparkAnalytics/run` and `sparkAnalytics/runMain` start. In Spark local mode the driver is
  //    that JVM, so this bounds driver memory. Format: a whole number followed by m or g (for
  //    example 3g or 1536m). Default: sparkRunDriverMemoryDefault. Any other value makes
  //    sparkAnalytics run/runMain fail with a message naming the variable (other tasks are not
  //    affected). It does not affect tests (see sparkTestHeap).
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

  // ---- Driver memory for local Spark ------------------------------------------------------
  // Fixed heap of forked Spark test JVMs. Not overridable, so `sbt check` behaves the same on
  // every machine; the hand-checkable fixtures need far less.
  val sparkTestHeap = "2g"

  val SparkDriverMemoryEnv = "SCHOLARCHAIN_SPARK_DRIVER_MEMORY"
  // Default heap of the forked sparkAnalytics run/runMain JVM (local[*] driver).
  val sparkRunDriverMemoryDefault = "4g"
  private val heapSize = "[1-9][0-9]{0,5}[mMgG]".r

  // Resolved heap for sparkAnalytics run/runMain: the environment variable if set, else the
  // default. Only a plain size is accepted, so the variable cannot inject other JVM options.
  def sparkRunDriverMemory: String =
    sys.env.get(SparkDriverMemoryEnv).map(_.trim) match {
      case None | Some("")                                  => sparkRunDriverMemoryDefault
      case Some(v) if heapSize.pattern.matcher(v).matches() => v
      case Some(v)                                          =>
        sys.error(
          s"$SparkDriverMemoryEnv must be a whole number followed by m or g (for example 3g), " +
            s"got '$v'"
        )
    }

  // ---- Temporary directory of forked Spark test JVMs (Phase 6 repair 01, finding m3) --------
  // Forked Spark test JVMs use <repo>/target/test-tmp as java.io.tmpdir, so
  // Files.createTempDirectory and Spark's default local dir (which follows java.io.tmpdir when
  // spark.local.dir and SPARK_LOCAL_DIRS are unset) write under build output instead of the
  // RAM-backed /tmp. The path is relative to the build root, not the project, so sparkAnalytics
  // and tests share one directory (temp names are unique per JVM call). sbt does not clean it;
  // `sbt clean` of the root project or removing target/ does.
  val sparkTestTmpDirName = "test-tmp"

  val sparkTestTmpDir =
    taskKey[File]("Creates <repo>/target/test-tmp, the java.io.tmpdir of forked Spark test JVMs")

  // Settings for projects whose tests start a local Spark session. Test/javaOptions depends on
  // sparkTestTmpDir, so the directory exists before any forked test JVM starts.
  val sparkTestSettings: Seq[Setting[_]] = Seq(
    Test / fork := true,
    sparkTestTmpDir := {
      val dir = (ThisBuild / baseDirectory).value / "target" / sparkTestTmpDirName
      IO.createDirectory(dir)
      dir
    },
    Test / javaOptions ++= sparkJava17Options ++ Seq(
      s"-Xmx$sparkTestHeap",
      s"-Djava.io.tmpdir=${sparkTestTmpDir.value.getAbsolutePath}"
    ),
    Test / parallelExecution := false
  )

  // Settings that let `sparkAnalytics/run` and `sparkAnalytics/runMain` start a local
  // SparkSession on Java 17. They fork a JVM with the Spark module options and a bounded heap.
  // The JVM runs from the repository root, so the relative `target/...` defaults in
  // config/scholarchain.conf resolve as documented, and it inherits the environment (the config
  // loader's SCHOLARCHAIN_* overrides). Its classpath is Compile/fullClasspath, which includes the
  // Provided Spark and Hadoop jars. The default run classpath (Runtime) leaves them out. This
  // affects local runs only: packageJobs still leaves Spark and Hadoop out of the assembly.
  val sparkRunSettings: Seq[Setting[_]] = Seq(
    Compile / run / fork := true,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value,
    Compile / run / connectInput := false,
    Compile / run / javaOptions ++=
      sparkJava17Options ++ Seq(s"-Xmx$sparkRunDriverMemory", "-Dfile.encoding=UTF-8"),
    Compile / run := Defaults
      .runTask(Compile / fullClasspath, Compile / run / mainClass, Compile / run / runner)
      .evaluated,
    Compile / runMain := Defaults
      .runMainTask(Compile / fullClasspath, Compile / run / runner)
      .evaluated
  )
}
